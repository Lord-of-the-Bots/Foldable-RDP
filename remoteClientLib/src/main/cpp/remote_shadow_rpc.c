/**
 * Remote session shadowing: RpcShadow2 over SMB2 (\pipe\SessEnvPublicRpc) with NTLM PKT_PRIVACY.
 * Derived from FreeRDP PR #14271 (Apache License 2.0) and adapted for FreeRDP 2.11.7 WinPR SSPI.
 */

#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <poll.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>

#include <winpr/sspi.h>
#include <winpr/stream.h>
#include <winpr/sysinfo.h>
#include <winpr/wlog.h>

#include <freerdp/error.h>
#include <freerdp/freerdp.h>
#include <freerdp/log.h>
#include <freerdp/settings.h>

#include <smb2/smb2.h>
#include <smb2/libsmb2.h>

#include "remote_shadow.h"

#define TAG "fold.shadow"

#define SHADOW_PIPE "SessEnvPublicRpc"
#define SHADOW_SMB2_SEC_NTLMSSP 1
#define SHADOW_READ_SIZE 8192
#define SHADOW_POLL_MS 100
#define SHADOW_CLOSE_TIMEOUT_MS 2000

#define RPC_VERSION 5
#define RPC_PTYPE_REQUEST 0
#define RPC_PTYPE_RESPONSE 2
#define RPC_PTYPE_FAULT 3
#define RPC_PTYPE_BIND 11
#define RPC_PTYPE_BIND_ACK 12
#define RPC_PTYPE_BIND_NAK 13
#define RPC_PTYPE_AUTH3 16
#define RPC_PFC_FIRST_FRAG 0x01u
#define RPC_PFC_LAST_FRAG 0x02u
#define RPC_HEADER_LENGTH 16
#define RPC_REQUEST_HEADER_LENGTH 24
#define RPC_SEC_TRAILER_LENGTH 8
#define RPC_MAX_FRAG 4280
#define RPC_C_AUTHN_WINNT 10
#define RPC_C_AUTHN_LEVEL_PKT_PRIVACY 6
#define RPC_AUTH_CONTEXT_ID 1
#define RPC_SHADOW2_OPNUM 0
#define RPC_SIGNED_ONLY ((ULONG)SECBUFFER_DATA | (ULONG)SECBUFFER_READONLY_WITH_CHECKSUM)

/* SessEnvPublicRpc {1257B580-CE2F-4109-82D6-A9459D0BF6BC} v1.0, wire order */
static const BYTE SessEnvPublicRpcUuid[16] = {
    0x80, 0xB5, 0x57, 0x12, 0x2F, 0xCE, 0x09, 0x41,
    0x82, 0xD6, 0xA9, 0x45, 0x9D, 0x0B, 0xF6, 0xBC
};
/* NDR transfer syntax {8a885d04-1ceb-11c9-9fe8-08002b104860} v2, wire order */
static const BYTE NdrTransferSyntaxUuid[16] = {
    0x04, 0x5D, 0x88, 0x8A, 0xEB, 0x1C, 0xC9, 0x11,
    0x9F, 0xE8, 0x08, 0x00, 0x2B, 0x10, 0x48, 0x60
};

BOOL remote_shadow_write_stub(wStream* s, UINT32 session_id, BOOL control, BOOL no_consent_prompt);
BOOL remote_shadow_read_stub(wLog* log, wStream* s, UINT16* permission, UINT32* hresult,
                             char** invitation);

typedef struct {
    BOOL done;
    int status;
    void* data;
} ShadowSmbCall;

typedef struct {
    wLog* log;
    rdpContext* context;
    UINT64 deadline;
    BOOL broken;
    ShadowSmbCall call;
    struct smb2_context* smb2;
    struct smb2fh* fh;
    SecurityFunctionTableA* table;
    CredHandle cred;
    CtxtHandle sec_ctx;
    BOOL has_cred;
    BOOL has_sec_ctx;
    ULONG cbMaxToken;
    ULONG cbMaxSignature;
    ULONG fContextReq;
    char* spn;
    BYTE* outToken;
    ULONG outTokenLen;
    UINT32 callId;
    ULONG sendSeq;
    ULONG recvSeq;
    wStream* s;
    char* error_buf;
    size_t error_buf_len;
} ShadowRpc;

typedef struct {
    BYTE ptype;
    BYTE flags;
    UINT16 fragLength;
    UINT16 authLength;
} ShadowRpcHeader;

static void record_rpc_error(ShadowRpc* rpc, const char* msg) {
    if (rpc->error_buf && rpc->error_buf_len > 0 && msg && !*rpc->error_buf) {
        snprintf(rpc->error_buf, rpc->error_buf_len, "%s", msg);
    }
}

static void smb_call_done(struct smb2_context* smb2, int status, void* command_data,
                          void* private_data) {
    (void)smb2;
    ShadowSmbCall* call = private_data;
    call->done = TRUE;
    call->status = status;
    call->data = command_data;
}

static ShadowSmbCall* smb_call_start(ShadowRpc* rpc) {
    memset(&rpc->call, 0, sizeof(rpc->call));
    return &rpc->call;
}

static BOOL smb_call_queued(ShadowRpc* rpc, int rc, const char* what) {
    if (rc >= 0) return TRUE;
    WLog_Print(rpc->log, WLOG_ERROR, "%s failed to start: %s", what, smb2_get_error(rpc->smb2));
    return FALSE;
}

static BOOL smb_call_wait(ShadowRpc* rpc, const char* what) {
    while (!rpc->call.done) {
        if (freerdp_shall_disconnect(rpc->context->instance)) {
            WLog_Print(rpc->log, WLOG_DEBUG, "%s aborted", what);
            rpc->broken = TRUE;
            return FALSE;
        }
        if (GetTickCount64() >= rpc->deadline) {
            WLog_Print(rpc->log, WLOG_ERROR, "%s timed out", what);
            char msg[256];
            snprintf(msg, sizeof(msg), "Timed out while %s.", what);
            record_rpc_error(rpc, msg);
            rpc->broken = TRUE;
            return FALSE;
        }

        struct pollfd pfd = {
            .fd = smb2_get_fd(rpc->smb2),
            .events = (short)smb2_which_events(rpc->smb2)
        };
        int rc = poll(&pfd, 1, SHADOW_POLL_MS);
        if (rc < 0) {
            if (errno == EINTR) continue;
            WLog_Print(rpc->log, WLOG_ERROR, "%s: poll failed", what);
            rpc->broken = TRUE;
            return FALSE;
        }
        if (rc == 0 || pfd.revents == 0) continue;
        if (smb2_service(rpc->smb2, pfd.revents) < 0) {
            rpc->broken = TRUE;
            if (rpc->call.done) break;
            WLog_Print(rpc->log, WLOG_ERROR, "%s failed: %s", what, smb2_get_error(rpc->smb2));
            return FALSE;
        }
    }
    return TRUE;
}

static BOOL pipe_write(ShadowRpc* rpc, const BYTE* data, size_t length) {
    ShadowSmbCall* call = smb_call_start(rpc);
    if (!smb_call_queued(rpc, smb2_write_async(rpc->smb2, rpc->fh, data, (uint32_t)length,
                                               smb_call_done, call),
                         "writing to \\pipe\\" SHADOW_PIPE) ||
        !smb_call_wait(rpc, "writing to \\pipe\\" SHADOW_PIPE)) {
        return FALSE;
    }
    if (call->status < 0 || (size_t)call->status != length) {
        WLog_Print(rpc->log, WLOG_ERROR, "writing to \\pipe\\" SHADOW_PIPE " failed: %s",
                   smb2_get_error(rpc->smb2));
        return FALSE;
    }
    return TRUE;
}

static BOOL pipe_read(ShadowRpc* rpc) {
    Stream_SetPosition(rpc->s, 0);
    if (!Stream_EnsureCapacity(rpc->s, SHADOW_READ_SIZE)) return FALSE;
    ShadowSmbCall* call = smb_call_start(rpc);
    if (!smb_call_queued(rpc, smb2_read_async(rpc->smb2, rpc->fh, Stream_Buffer(rpc->s),
                                              SHADOW_READ_SIZE, smb_call_done, call),
                         "waiting for shadow response") ||
        !smb_call_wait(rpc, "waiting for shadow response")) {
        return FALSE;
    }
    int rc = call->status;
    if (rc <= 0) {
        WLog_Print(rpc->log, WLOG_ERROR, "reading from \\pipe\\" SHADOW_PIPE " failed: %s",
                   rc < 0 ? smb2_get_error(rpc->smb2) : "no data");
        return FALSE;
    }
    Stream_SetLength(rpc->s, (size_t)rc);
    return TRUE;
}

static void rpc_write_header(wStream* s, BYTE ptype, UINT16 fragLength, UINT16 authLength,
                             UINT32 callId) {
    Stream_Write_UINT8(s, RPC_VERSION);
    Stream_Write_UINT8(s, 0);
    Stream_Write_UINT8(s, ptype);
    Stream_Write_UINT8(s, RPC_PFC_FIRST_FRAG | RPC_PFC_LAST_FRAG);
    Stream_Write_UINT8(s, 0x10); /* little endian, ASCII, IEEE */
    Stream_Write_UINT8(s, 0);
    Stream_Write_UINT8(s, 0);
    Stream_Write_UINT8(s, 0);
    Stream_Write_UINT16(s, fragLength);
    Stream_Write_UINT16(s, authLength);
    Stream_Write_UINT32(s, callId);
}

static void rpc_write_sec_trailer(wStream* s, BYTE padLength) {
    Stream_Write_UINT8(s, RPC_C_AUTHN_WINNT);
    Stream_Write_UINT8(s, RPC_C_AUTHN_LEVEL_PKT_PRIVACY);
    Stream_Write_UINT8(s, padLength);
    Stream_Write_UINT8(s, 0);
    Stream_Write_UINT32(s, RPC_AUTH_CONTEXT_ID);
}

static BOOL rpc_read_header(ShadowRpc* rpc, ShadowRpcHeader* header) {
    wStream* s = rpc->s;
    if (Stream_GetRemainingLength(s) < RPC_HEADER_LENGTH) return FALSE;

    BYTE version = 0, drep = 0;
    Stream_Read_UINT8(s, version);
    Stream_Seek_UINT8(s);
    Stream_Read_UINT8(s, header->ptype);
    Stream_Read_UINT8(s, header->flags);
    Stream_Read_UINT8(s, drep);
    Stream_Seek(s, 3);
    Stream_Read_UINT16(s, header->fragLength);
    Stream_Read_UINT16(s, header->authLength);
    Stream_Seek_UINT32(s);

    if (version != RPC_VERSION || (drep & 0xF0u) != 0x10u) {
        WLog_Print(rpc->log, WLOG_ERROR, "unexpected DCE/RPC header version=%u drep=0x%02x",
                   version, drep);
        return FALSE;
    }
    if (header->fragLength != Stream_Length(s) ||
        header->fragLength < RPC_HEADER_LENGTH + header->authLength) {
        WLog_Print(rpc->log, WLOG_ERROR, "invalid DCE/RPC PDU frag=%u auth=%u len=%zu",
                   header->fragLength, header->authLength, Stream_Length(s));
        return FALSE;
    }
    return TRUE;
}

static BOOL rpc_auth_step(ShadowRpc* rpc, const BYTE* in_token, size_t in_len) {
    if (!rpc->outToken) {
        rpc->outToken = malloc(rpc->cbMaxToken);
        if (!rpc->outToken) return FALSE;
    }

    SecBuffer out_buf = {
        .cbBuffer = rpc->cbMaxToken,
        .BufferType = SECBUFFER_TOKEN,
        .pvBuffer = rpc->outToken
    };
    SecBufferDesc out_desc = { SECBUFFER_VERSION, 1, &out_buf };

    SecBuffer in_buf = {
        .cbBuffer = (ULONG)in_len,
        .BufferType = SECBUFFER_TOKEN,
        .pvBuffer = (void*)in_token
    };
    SecBufferDesc in_desc = { SECBUFFER_VERSION, 1, &in_buf };

    ULONG attrs = 0;
    TimeStamp expiry = {0};
    SECURITY_STATUS st = rpc->table->InitializeSecurityContextA(
        &rpc->cred,
        rpc->has_sec_ctx ? &rpc->sec_ctx : NULL,
        rpc->spn,
        rpc->fContextReq,
        0,
        SECURITY_NATIVE_DREP,
        in_token ? &in_desc : NULL,
        0,
        &rpc->sec_ctx,
        &out_desc,
        &attrs,
        &expiry);

    if (st != SEC_E_OK && st != SEC_I_CONTINUE_NEEDED) {
        WLog_Print(rpc->log, WLOG_ERROR, "InitializeSecurityContextA failed: %s [0x%08x]",
                   GetSecurityStatusString(st), (UINT32)st);
        return FALSE;
    }

    rpc->has_sec_ctx = TRUE;
    rpc->outTokenLen = out_buf.cbBuffer;

    if (st == SEC_E_OK) {
        SecPkgContext_Sizes sizes = {0};
        st = rpc->table->QueryContextAttributesA(&rpc->sec_ctx, SECPKG_ATTR_SIZES, &sizes);
        if (st != SEC_E_OK || sizes.cbMaxSignature == 0) {
            WLog_Print(rpc->log, WLOG_ERROR, "QueryContextAttributesA(SIZES) failed: 0x%08x",
                       (UINT32)st);
            return FALSE;
        }
        rpc->cbMaxSignature = sizes.cbMaxSignature;
    }
    return TRUE;
}

static BOOL rpc_auth_setup(ShadowRpc* rpc, rdpContext* context) {
    rdpSettings* settings = context->settings;
    const char* host = settings->ServerHostname;
    const char* user = settings->Username;
    const char* domain = settings->Domain ? settings->Domain : "";
    const char* password = settings->Password;

    rpc->table = InitSecurityInterfaceExA(0);
    if (!rpc->table) return FALSE;

    PSecPkgInfoA pkg_info = NULL;
    SECURITY_STATUS st = rpc->table->QuerySecurityPackageInfoA("NTLM", &pkg_info);
    if (st != SEC_E_OK || !pkg_info) {
        WLog_Print(rpc->log, WLOG_ERROR, "QuerySecurityPackageInfoA(NTLM) failed: 0x%08x",
                   (UINT32)st);
        return FALSE;
    }
    rpc->cbMaxToken = pkg_info->cbMaxToken;
    rpc->table->FreeContextBuffer(pkg_info);

    SEC_WINNT_AUTH_IDENTITY identity = {0};
    if (sspi_SetAuthIdentity(&identity, user, domain, password) < 0) {
        free(identity.User);
        free(identity.Domain);
        free(identity.Password);
        return FALSE;
    }

    TimeStamp expiry = {0};
    st = rpc->table->AcquireCredentialsHandleA(NULL, "NTLM", SECPKG_CRED_OUTBOUND, NULL,
                                              &identity, NULL, NULL, &rpc->cred, &expiry);
    if (identity.Password) memset(identity.Password, 0, identity.PasswordLength * sizeof(UINT16));
    free(identity.User);
    free(identity.Domain);
    free(identity.Password);
    if (st != SEC_E_OK) {
        WLog_Print(rpc->log, WLOG_ERROR, "AcquireCredentialsHandleA failed: 0x%08x", (UINT32)st);
        return FALSE;
    }
    rpc->has_cred = TRUE;

    size_t spn_len = strlen("host/") + strlen(host) + 1;
    rpc->spn = malloc(spn_len);
    if (!rpc->spn) return FALSE;
    snprintf(rpc->spn, spn_len, "host/%s", host);

    rpc->fContextReq = (ULONG)ISC_REQ_USE_DCE_STYLE | (ULONG)ISC_REQ_CONFIDENTIALITY |
                       (ULONG)ISC_REQ_INTEGRITY | (ULONG)ISC_REQ_REPLAY_DETECT |
                       (ULONG)ISC_REQ_SEQUENCE_DETECT;

    return rpc_auth_step(rpc, NULL, 0);
}

static BOOL rpc_bind(ShadowRpc* rpc) {
    if (!rpc->outToken || rpc->outTokenLen == 0 || rpc->outTokenLen > UINT16_MAX - 128)
        return FALSE;

    UINT16 body_len = RPC_HEADER_LENGTH + 8 + 4 + 4 + 20 + 20;
    UINT16 auth_len = (UINT16)rpc->outTokenLen;
    UINT16 length = body_len + RPC_SEC_TRAILER_LENGTH + auth_len;
    wStream* s = rpc->s;

    Stream_SetPosition(s, 0);
    if (!Stream_EnsureCapacity(s, length)) return FALSE;

    rpc_write_header(s, RPC_PTYPE_BIND, length, auth_len, rpc->callId++);
    Stream_Write_UINT16(s, RPC_MAX_FRAG);
    Stream_Write_UINT16(s, RPC_MAX_FRAG);
    Stream_Write_UINT32(s, 0);
    Stream_Write_UINT8(s, 1);
    Stream_Write_UINT8(s, 0);
    Stream_Write_UINT16(s, 0);
    Stream_Write_UINT16(s, 0);
    Stream_Write_UINT8(s, 1);
    Stream_Write_UINT8(s, 0);
    Stream_Write(s, SessEnvPublicRpcUuid, sizeof(SessEnvPublicRpcUuid));
    Stream_Write_UINT16(s, 1);
    Stream_Write_UINT16(s, 0);
    Stream_Write(s, NdrTransferSyntaxUuid, sizeof(NdrTransferSyntaxUuid));
    Stream_Write_UINT32(s, 2);
    rpc_write_sec_trailer(s, 0);
    Stream_Write(s, rpc->outToken, rpc->outTokenLen);

    return pipe_write(rpc, Stream_Buffer(s), Stream_GetPosition(s));
}

static BOOL rpc_read_bind_ack(ShadowRpc* rpc) {
    ShadowRpcHeader header = {0};
    wStream* s = rpc->s;

    if (!pipe_read(rpc) || !rpc_read_header(rpc, &header)) return FALSE;
    if (header.ptype == RPC_PTYPE_BIND_NAK) {
        WLog_Print(rpc->log, WLOG_ERROR, "server rejected SessEnvPublicRpc bind");
        return FALSE;
    }
    if (header.ptype != RPC_PTYPE_BIND_ACK) {
        WLog_Print(rpc->log, WLOG_ERROR, "expected bind_ack, got PDU %u", header.ptype);
        return FALSE;
    }
    if (Stream_GetRemainingLength(s) < 10) return FALSE;
    Stream_Seek(s, 8);
    UINT16 sec_addr_len = 0;
    Stream_Read_UINT16(s, sec_addr_len);
    if (Stream_GetRemainingLength(s) < sec_addr_len) return FALSE;
    Stream_Seek(s, sec_addr_len);

    size_t pad = (4 - (Stream_GetPosition(s) % 4)) % 4;
    if (Stream_GetRemainingLength(s) < pad + 6) return FALSE;
    Stream_Seek(s, pad);
    BYTE results = 0;
    UINT16 result = 0;
    Stream_Read_UINT8(s, results);
    Stream_Seek(s, 3);
    Stream_Read_UINT16(s, result);
    if (results < 1 || result != 0) {
        WLog_Print(rpc->log, WLOG_ERROR, "server rejected NDR transfer syntax (%u)", result);
        return FALSE;
    }
    if (header.authLength == 0) {
        WLog_Print(rpc->log, WLOG_ERROR, "bind_ack missing NTLM challenge");
        return FALSE;
    }

    const BYTE* challenge = Stream_Buffer(s) + header.fragLength - header.authLength;
    return rpc_auth_step(rpc, challenge, header.authLength);
}

static BOOL rpc_auth3(ShadowRpc* rpc) {
    if (!rpc->outToken || rpc->outTokenLen == 0 || rpc->outTokenLen > UINT16_MAX - 128)
        return FALSE;

    UINT16 auth_len = (UINT16)rpc->outTokenLen;
    UINT16 length = RPC_HEADER_LENGTH + 4 + RPC_SEC_TRAILER_LENGTH + auth_len;
    wStream* s = rpc->s;

    Stream_SetPosition(s, 0);
    if (!Stream_EnsureCapacity(s, length)) return FALSE;

    rpc_write_header(s, RPC_PTYPE_AUTH3, length, auth_len, rpc->callId++);
    Stream_Write_UINT16(s, RPC_MAX_FRAG);
    Stream_Write_UINT16(s, RPC_MAX_FRAG);
    rpc_write_sec_trailer(s, 0);
    Stream_Write(s, rpc->outToken, rpc->outTokenLen);

    return pipe_write(rpc, Stream_Buffer(s), Stream_GetPosition(s));
}

static BOOL rpc_seal(ShadowRpc* rpc, BYTE* pdu, size_t stub_len, size_t trailer_offset,
                     size_t sig_len, BOOL encrypt) {
    SecBuffer buffers[4] = {
        { RPC_REQUEST_HEADER_LENGTH, RPC_SIGNED_ONLY, pdu },
        { (ULONG)stub_len, SECBUFFER_DATA, pdu + RPC_REQUEST_HEADER_LENGTH },
        { RPC_SEC_TRAILER_LENGTH, RPC_SIGNED_ONLY, pdu + trailer_offset },
        { (ULONG)sig_len, SECBUFFER_TOKEN, pdu + trailer_offset + RPC_SEC_TRAILER_LENGTH }
    };
    SecBufferDesc desc = { SECBUFFER_VERSION, 4, buffers };

    SECURITY_STATUS st;
    if (encrypt) {
        st = rpc->table->EncryptMessage(&rpc->sec_ctx, 0, &desc, rpc->sendSeq++);
    } else {
        st = rpc->table->DecryptMessage(&rpc->sec_ctx, &desc, rpc->recvSeq++, NULL);
    }
    if (st != SEC_E_OK) {
        WLog_Print(rpc->log, WLOG_ERROR, "%s failed: %s [0x%08x]",
                   encrypt ? "EncryptMessage" : "DecryptMessage",
                   GetSecurityStatusString(st), (UINT32)st);
        return FALSE;
    }
    return TRUE;
}

static BOOL rpc_request(ShadowRpc* rpc, UINT16 opnum, const BYTE* stub, size_t stub_len) {
    size_t sig_len = rpc->cbMaxSignature;
    size_t pad = (4 - ((RPC_REQUEST_HEADER_LENGTH + stub_len) % 4)) % 4;
    size_t trailer_offset = RPC_REQUEST_HEADER_LENGTH + stub_len + pad;
    size_t length = trailer_offset + RPC_SEC_TRAILER_LENGTH + sig_len;
    wStream* s = rpc->s;

    if (length > RPC_MAX_FRAG || sig_len == 0) return FALSE;

    Stream_SetPosition(s, 0);
    if (!Stream_EnsureCapacity(s, length)) return FALSE;
    memset(Stream_Buffer(s), 0, length);
    Stream_SetPosition(s, 0);

    rpc_write_header(s, RPC_PTYPE_REQUEST, (UINT16)length, (UINT16)sig_len, rpc->callId++);
    Stream_Write_UINT32(s, (UINT32)stub_len);
    Stream_Write_UINT16(s, 0);
    Stream_Write_UINT16(s, opnum);
    Stream_Write(s, stub, stub_len);
    Stream_Seek(s, pad);
    rpc_write_sec_trailer(s, (BYTE)pad);

    if (!rpc_seal(rpc, Stream_Buffer(s), stub_len + pad, trailer_offset, sig_len, TRUE))
        return FALSE;
    return pipe_write(rpc, Stream_Buffer(s), length);
}

static BOOL rpc_read_response(ShadowRpc* rpc, wStream* stub) {
    Stream_SetPosition(stub, 0);

    for (UINT32 frag = 0; frag < 16; frag++) {
        ShadowRpcHeader header = {0};
        if (!pipe_read(rpc) || !rpc_read_header(rpc, &header)) return FALSE;

        if (header.ptype == RPC_PTYPE_FAULT) {
            UINT32 fault = 0;
            if (Stream_GetRemainingLength(rpc->s) >= 12) {
                Stream_Seek(rpc->s, 8);
                Stream_Read_UINT32(rpc->s, fault);
            }
            WLog_Print(rpc->log, WLOG_ERROR, "RpcShadow2 fault 0x%08x", fault);
            char msg[128];
            snprintf(msg, sizeof(msg), "RpcShadow2 RPC fault (0x%08X).", fault);
            record_rpc_error(rpc, msg);
            return FALSE;
        }
        if (header.ptype != RPC_PTYPE_RESPONSE) {
            WLog_Print(rpc->log, WLOG_ERROR, "expected response PDU, got %u", header.ptype);
            return FALSE;
        }

        size_t sig_len = rpc->cbMaxSignature;
        if (header.authLength != sig_len ||
            header.fragLength < RPC_REQUEST_HEADER_LENGTH + RPC_SEC_TRAILER_LENGTH + sig_len) {
            WLog_Print(rpc->log, WLOG_ERROR, "invalid RpcShadow2 response auth=%u", header.authLength);
            return FALSE;
        }

        BYTE* pdu = Stream_Buffer(rpc->s);
        size_t trailer_offset = header.fragLength - sig_len - RPC_SEC_TRAILER_LENGTH;
        size_t sealed_len = trailer_offset - RPC_REQUEST_HEADER_LENGTH;
        BYTE auth_type = pdu[trailer_offset];
        BYTE auth_level = pdu[trailer_offset + 1];
        BYTE pad_len = pdu[trailer_offset + 2];
        if (auth_type != RPC_C_AUTHN_WINNT || auth_level != RPC_C_AUTHN_LEVEL_PKT_PRIVACY ||
            pad_len > sealed_len) {
            WLog_Print(rpc->log, WLOG_ERROR, "unexpected RpcShadow2 security trailer");
            return FALSE;
        }

        if (!rpc_seal(rpc, pdu, sealed_len, trailer_offset, sig_len, FALSE)) return FALSE;

        size_t stub_len = sealed_len - pad_len;
        if (!Stream_EnsureRemainingCapacity(stub, stub_len)) return FALSE;
        Stream_Write(stub, pdu + RPC_REQUEST_HEADER_LENGTH, stub_len);

        if (header.flags & RPC_PFC_LAST_FRAG) return TRUE;
    }

    WLog_Print(rpc->log, WLOG_ERROR, "RpcShadow2 response exceeded fragment limit");
    return FALSE;
}

static void capture_smb_peer_ip(struct smb2_context* smb2, char* peer_ip, size_t peer_ip_len) {
    if (!peer_ip || peer_ip_len == 0) return;
    peer_ip[0] = '\0';
    int fd = smb2_get_fd(smb2);
    if (fd < 0) return;
    struct sockaddr_storage ss = {0};
    socklen_t slen = sizeof(ss);
    if (getpeername(fd, (struct sockaddr*)&ss, &slen) != 0) return;
    if (ss.ss_family == AF_INET) {
        const struct sockaddr_in* in4 = (const struct sockaddr_in*)&ss;
        inet_ntop(AF_INET, &in4->sin_addr, peer_ip, (socklen_t)peer_ip_len);
    } else if (ss.ss_family == AF_INET6) {
        const struct sockaddr_in6* in6 = (const struct sockaddr_in6*)&ss;
        if (IN6_IS_ADDR_V4MAPPED(&in6->sin6_addr)) {
            inet_ntop(AF_INET, &in6->sin6_addr.s6_addr[12], peer_ip, (socklen_t)peer_ip_len);
        } else {
            inet_ntop(AF_INET6, &in6->sin6_addr, peer_ip, (socklen_t)peer_ip_len);
        }
    }
}

BOOL remote_shadow_rpc_shadow2(rdpContext* context, UINT32 session_id, BOOL control,
                               BOOL no_consent_prompt, UINT32 timeout_ms,
                               UINT16* permission, UINT32* hresult, char** invitation,
                               char* peer_ip, size_t peer_ip_len,
                               char* error_buf, size_t error_buf_len, int* out_reason) {
    BOOL rc = FALSE;
    BOOL connected = FALSE;
    ShadowRpc rpc = {
        .log = WLog_Get(TAG),
        .context = context,
        .deadline = GetTickCount64() + timeout_ms,
        .callId = 1,
        .error_buf = error_buf,
        .error_buf_len = error_buf_len
    };
    wStream* stub = Stream_New(NULL, SHADOW_READ_SIZE);
    wStream* request = Stream_New(NULL, 64);
    rdpSettings* settings = context->settings;

    *invitation = NULL;
    if (peer_ip && peer_ip_len > 0) peer_ip[0] = '\0';

    const char* host = settings->ServerHostname;
    const char* user = settings->Username;
    const char* domain = settings->Domain;
    const char* password = settings->Password;

    rpc.s = Stream_New(NULL, SHADOW_READ_SIZE);
    rpc.smb2 = smb2_init_context();
    if (!host || !rpc.s || !stub || !request || !rpc.smb2) goto out;

    smb2_set_security_mode(rpc.smb2, SMB2_NEGOTIATE_SIGNING_ENABLED);
    smb2_set_authentication(rpc.smb2, SHADOW_SMB2_SEC_NTLMSSP);
    if (user) smb2_set_user(rpc.smb2, user);
    if (domain && *domain) smb2_set_domain(rpc.smb2, domain);
    if (password) smb2_set_password(rpc.smb2, password);

    ShadowSmbCall* call = smb_call_start(&rpc);
    if (smb2_connect_share_async(rpc.smb2, host, "IPC$", user, smb_call_done, call) < 0 ||
        !smb_call_wait(&rpc, "connecting to SMB IPC$") || call->status < 0) {
        const char* err = smb2_get_error(rpc.smb2);
        WLog_Print(rpc.log, WLOG_ERROR, "SMB connection to \\\\%s\\IPC$ failed: %s", host,
                   err ? err : "unknown error");
        if (err && (strstr(err, "STATUS_LOGON_FAILURE") || strstr(err, "WRONG_PASSWORD"))) {
            *out_reason = SHADOW_FAILURE_CREDENTIALS;
            freerdp_set_last_error_log(context, FREERDP_ERROR_CONNECT_LOGON_FAILURE);
            record_rpc_error(&rpc, "SMB authentication failed for session shadowing.");
        } else if (err && strstr(err, "ACCOUNT_LOCKED_OUT")) {
            freerdp_set_last_error_log(context, FREERDP_ERROR_CONNECT_ACCOUNT_LOCKED_OUT);
            record_rpc_error(&rpc, "Windows reports that the account is locked.");
        } else {
            char msg[256];
            snprintf(msg, sizeof(msg),
                     "Could not open SMB \\\\pipe\\SessEnvPublicRpc on %s (port 445): %s.",
                     host, err ? err : "connection failed");
            record_rpc_error(&rpc, msg);
        }
        goto out;
    }
    connected = TRUE;
    capture_smb_peer_ip(rpc.smb2, peer_ip, peer_ip_len);

    call = smb_call_start(&rpc);
    if (!smb_call_queued(&rpc, smb2_open_async(rpc.smb2, SHADOW_PIPE, O_RDWR, smb_call_done, call),
                         "opening \\pipe\\" SHADOW_PIPE) ||
        !smb_call_wait(&rpc, "opening \\pipe\\" SHADOW_PIPE)) {
        goto out;
    }
    if (call->status < 0 || !call->data) {
        const char* err = smb2_get_error(rpc.smb2);
        WLog_Print(rpc.log, WLOG_ERROR, "opening \\pipe\\" SHADOW_PIPE " failed: %s",
                   err ? err : "unknown error");
        char msg[256];
        snprintf(msg, sizeof(msg), "Could not open \\\\pipe\\" SHADOW_PIPE " on %s: %s.",
                 host, err ? err : "open failed");
        record_rpc_error(&rpc, msg);
        goto out;
    }
    rpc.fh = call->data;

    if (!rpc_auth_setup(&rpc, context) || !rpc_bind(&rpc) || !rpc_read_bind_ack(&rpc) ||
        !rpc_auth3(&rpc)) {
        WLog_Print(rpc.log, WLOG_ERROR, "SessEnvPublicRpc authenticated bind failed");
        record_rpc_error(&rpc, "Authenticated RPC bind to SessEnvPublicRpc failed.");
        goto out;
    }

    if (!remote_shadow_write_stub(request, session_id, control, no_consent_prompt)) goto out;

    if (!rpc_request(&rpc, RPC_SHADOW2_OPNUM, Stream_Buffer(request), Stream_GetPosition(request)) ||
        !rpc_read_response(&rpc, stub)) {
        record_rpc_error(&rpc, "RpcShadow2 call failed.");
        goto out;
    }

    Stream_SealLength(stub);
    Stream_SetPosition(stub, 0);
    rc = remote_shadow_read_stub(rpc.log, stub, permission, hresult, invitation);
    if (!rc) {
        record_rpc_error(&rpc, "Failed to decode RpcShadow2 response from server.");
    }

out:
    rpc.deadline = GetTickCount64() + SHADOW_CLOSE_TIMEOUT_MS;
    if (rpc.fh && !rpc.broken) {
        call = smb_call_start(&rpc);
        if (smb2_close_async(rpc.smb2, rpc.fh, smb_call_done, call) == 0) {
            (void)smb_call_wait(&rpc, "closing \\pipe\\" SHADOW_PIPE);
        }
    }
    if (connected && !rpc.broken) {
        call = smb_call_start(&rpc);
        if (smb2_disconnect_share_async(rpc.smb2, smb_call_done, call) == 0) {
            (void)smb_call_wait(&rpc, "disconnecting from IPC$");
        }
    }
    if (rpc.smb2) smb2_destroy_context(rpc.smb2);
    if (rpc.has_sec_ctx) rpc.table->DeleteSecurityContext(&rpc.sec_ctx);
    if (rpc.has_cred) rpc.table->FreeCredentialsHandle(&rpc.cred);
    free(rpc.outToken);
    free(rpc.spn);
    Stream_Free(rpc.s, TRUE);
    Stream_Free(request, TRUE);
    Stream_Free(stub, TRUE);
    return rc;
}
