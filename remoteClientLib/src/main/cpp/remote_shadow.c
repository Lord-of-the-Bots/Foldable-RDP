/**
 * Remote session shadowing ([MS-TSTS] RpcShadow2) for FreeRDP 2.x.
 * Derived from FreeRDP PR #14271 (Apache License 2.0) and adapted for FreeRDP 2.11.7 / WinPR SSPI.
 */

#include <ctype.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <freerdp/assistance.h>
#include <freerdp/crypto/crypto.h>
#include <freerdp/error.h>
#include <freerdp/log.h>
#include <freerdp/settings.h>
#include <winpr/stream.h>
#include <winpr/string.h>

#include "remote_shadow.h"

#define TAG "fold.shadow"
#define SHADOW2_MAX_INVITATION 8192

static void set_shadow_error(char* buf, size_t len, const char* msg) {
    if (buf && len > 0 && msg && !*buf) {
        snprintf(buf, len, "%s", msg);
    }
}

static BOOL write_shadow2_stub(wStream* s, UINT32 session_id, BOOL control, BOOL no_consent_prompt) {
    if (!Stream_EnsureRemainingCapacity(s, 12)) return FALSE;
    /* NDR enums are 16 bit on the wire */
    Stream_Write_UINT32(s, session_id);
    Stream_Write_UINT16(s, control ? 1 : 0);            /* SHADOW_CONTROL_REQUEST_TAKECONTROL */
    Stream_Write_UINT16(s, no_consent_prompt ? 0 : 1);  /* SHADOW_PERMISSION_REQUEST_SILENT */
    Stream_Write_UINT32(s, SHADOW2_MAX_INVITATION);     /* cchInvitation */
    return TRUE;
}

static BOOL read_shadow2_stub(wLog* log, wStream* s, UINT16* permission, UINT32* hresult,
                              char** invitation) {
    *invitation = NULL;
    if (Stream_GetRemainingLength(s) < 16) {
        WLog_Print(log, WLOG_ERROR, "RpcShadow2 response stub too short");
        return FALSE;
    }

    Stream_Read_UINT16(s, *permission);
    Stream_Seek_UINT16(s); /* alignment */
    UINT32 max_count = 0, offset = 0, actual_count = 0;
    Stream_Read_UINT32(s, max_count);
    Stream_Read_UINT32(s, offset);
    Stream_Read_UINT32(s, actual_count);

    if (offset != 0 || actual_count > max_count || max_count > SHADOW2_MAX_INVITATION) {
        WLog_Print(log, WLOG_ERROR, "invalid RpcShadow2 invitation: max %u, offset %u, actual %u",
                   max_count, offset, actual_count);
        return FALSE;
    }

    if (Stream_GetRemainingLength(s) < (size_t)actual_count * sizeof(WCHAR)) {
        WLog_Print(log, WLOG_ERROR, "truncated RpcShadow2 invitation");
        return FALSE;
    }

    if (actual_count > 0) {
        const WCHAR* wstr = (const WCHAR*)Stream_Pointer(s);
        int utf8_len = ConvertFromUnicode(CP_UTF8, 0, wstr, (int)actual_count, invitation, 0, NULL, NULL);
        if (utf8_len <= 0) {
            free(*invitation);
            *invitation = NULL;
            return FALSE;
        }
        Stream_Seek(s, (size_t)actual_count * sizeof(WCHAR));
    }

    size_t pad = (4 - (Stream_GetPosition(s) % 4)) % 4;
    if (Stream_GetRemainingLength(s) < pad + 4) {
        free(*invitation);
        *invitation = NULL;
        return FALSE;
    }
    Stream_Seek(s, pad);
    Stream_Read_UINT32(s, *hresult);
    return TRUE;
}

BOOL remote_shadow_write_stub(wStream* s, UINT32 session_id, BOOL control, BOOL no_consent_prompt) {
    return write_shadow2_stub(s, session_id, control, no_consent_prompt);
}

BOOL remote_shadow_read_stub(wLog* log, wStream* s, UINT16* permission, UINT32* hresult,
                             char** invitation) {
    return read_shadow2_stub(log, s, permission, hresult, invitation);
}

static const char* shadow_response_string(UINT16 permission) {
    switch (permission) {
        case REMOTE_SHADOW_RESPONSE_ALLOW:
            return "allowed";
        case REMOTE_SHADOW_RESPONSE_DECLINE:
            return "the session user declined the request";
        case REMOTE_SHADOW_RESPONSE_POLICY_PERMISSION_REQUIRED:
            return "the shadow policy requires the session user's consent";
        case REMOTE_SHADOW_RESPONSE_POLICY_DISABLED:
            return "shadowing is disabled by policy on the target computer";
        case REMOTE_SHADOW_RESPONSE_POLICY_VIEW_ONLY:
            return "the shadow policy allows view-only access";
        case REMOTE_SHADOW_RESPONSE_POLICY_VIEW_ONLY_PERMISSION_REQUIRED:
            return "the shadow policy allows view-only access with the session user's consent";
        case REMOTE_SHADOW_RESPONSE_SESSION_ALREADY_CONTROLLED:
            return "the session is already being shadowed";
        default:
            return "unknown server response";
    }
}

static BOOL is_link_local_ipv6(const char* addr) {
    return addr && strncasecmp(addr, "fe", 2) == 0 && addr[2] &&
           strchr("89abAB", addr[2]) != NULL && addr[3] && addr[4] == ':';
}

/* Drops IPv6 link-local addresses and puts the reachable SMB peer IP first so
 * FreeRDP 2.x's blocking connect_multi does not stall on unreachable virtual adapters. */
static BOOL prepare_target_addresses(rdpSettings* settings, const char* peer_ip,
                                     char* error_buf, size_t error_buf_len) {
    UINT32 count = settings->TargetNetAddressCount;
    char** addresses = calloc(count + 1, sizeof(char*));
    UINT32* ports = calloc(count + 1, sizeof(UINT32));
    UINT32 kept = 0;
    BOOL rc = FALSE;

    if (!addresses || !ports) goto out;

    /* Pass 1: put exact peer IP match first, Pass 2: remaining non-link-local entries. */
    for (int pass = 0; pass < 2; pass++) {
        for (UINT32 x = 0; x < count; x++) {
            const char* addr = settings->TargetNetAddresses ? settings->TargetNetAddresses[x] : NULL;
            UINT32 port = settings->TargetNetPorts ? settings->TargetNetPorts[x] : settings->ServerPort;
            if (!addr || is_link_local_ipv6(addr)) continue;
            BOOL matches_peer = peer_ip && *peer_ip && strcmp(addr, peer_ip) == 0;
            if ((pass == 0 && !matches_peer) || (pass == 1 && matches_peer)) continue;
            addresses[kept] = strdup(addr);
            if (!addresses[kept]) goto out;
            ports[kept++] = port;
        }
    }

    if (kept == 0) {
        set_shadow_error(error_buf, error_buf_len,
                         "The shadow invitation did not list a reachable listener address.");
        goto out;
    }

    freerdp_target_net_addresses_free(settings);
    settings->TargetNetAddresses = addresses;
    settings->TargetNetPorts = ports;
    settings->TargetNetAddressCount = kept;
    settings->ServerPort = ports[0];
    addresses = NULL;
    ports = NULL;
    rc = TRUE;

out:
    if (addresses) {
        for (UINT32 x = 0; x < count; x++) free(addresses[x]);
    }
    free(addresses);
    free(ports);
    return rc;
}

static BOOL extract_invitation_fingerprint(const char* invitation, char** out_fp) {
    *out_fp = NULL;
    const char* a = strstr(invitation, "<A ");
    const char* tag_end = a ? strchr(a, '>') : NULL;
    const char* ce = a ? strstr(a, " CE=\"") : NULL;
    const char* end = ce ? strchr(ce + 5, '"') : NULL;
    if (!ce || !end || !tag_end || end > tag_end) return TRUE;

    size_t raw_len = (size_t)(end - (ce + 5));
    char* der64 = calloc(raw_len + 1, sizeof(char));
    if (!der64) return FALSE;

    char* dst = der64;
    for (const char* cur = ce + 5; cur < end; cur++) {
        if (*cur == '&') {
            const char* semi = memchr(cur, ';', (size_t)(end - cur));
            if (!semi) break;
            cur = semi;
        } else if (!isspace((unsigned char)*cur)) {
            *dst++ = *cur;
        }
    }

    BYTE* der = NULL;
    int der_len = 0;
    crypto_base64_decode(der64, (int)strlen(der64), &der, &der_len);
    free(der64);
    if (!der || der_len <= 0) {
        free(der);
        return FALSE;
    }

    CryptoCert cert = crypto_cert_read(der, (UINT32)der_len);
    free(der);
    if (!cert || !cert->px509) {
        if (cert) crypto_cert_free(cert);
        return FALSE;
    }

    *out_fp = crypto_cert_fingerprint(cert->px509);
    crypto_cert_free(cert);
    return *out_fp != NULL;
}

static BOOL apply_invitation(rdpSettings* settings, const char* invitation, const char* peer_ip,
                             char** out_cert_fp, char* error_buf, size_t error_buf_len) {
    BOOL rc = FALSE;
    rdpAssistanceFile* file = freerdp_assistance_file_new();
    if (!file) return FALSE;

    if (freerdp_assistance_set_connection_string2(file, invitation, "") < 0) {
        set_shadow_error(error_buf, error_buf_len, "Failed to parse the shadow invitation from the server.");
        goto out;
    }

    char* host = settings->ServerHostname ? strdup(settings->ServerHostname) : NULL;
    BOOL populated = freerdp_assistance_populate_settings_from_assistance_file(file, settings);
    BOOL restored = !host || freerdp_settings_set_string(settings, FreeRDP_ServerHostname, host);
    free(host);
    if (!populated || !restored) {
        set_shadow_error(error_buf, error_buf_len, "The shadow invitation did not specify a listener.");
        goto out;
    }

    if (!prepare_target_addresses(settings, peer_ip, error_buf, error_buf_len)) goto out;
    if (!extract_invitation_fingerprint(invitation, out_cert_fp)) {
        set_shadow_error(error_buf, error_buf_len, "Failed to read the shadow listener certificate.");
        goto out;
    }

    settings->NlaSecurity = TRUE;
    settings->TlsSecurity = TRUE;
    free(settings->AlternateShell);
    settings->AlternateShell = NULL;
    rc = TRUE;

out:
    freerdp_assistance_file_free(file);
    return rc;
}

BOOL remote_shadow_prepare_connect(rdpContext* context, UINT32 session_id, BOOL control,
                                   BOOL no_consent_prompt, char** out_cert_fp,
                                   char* error_buf, size_t error_buf_len, int* out_reason) {
    if (!context || !context->settings || !context->instance) return FALSE;
    rdpSettings* settings = context->settings;
    *out_cert_fp = NULL;
    *out_reason = SHADOW_FAILURE_OTHER;
    if (error_buf && error_buf_len > 0) error_buf[0] = '\0';

    if (!settings->Username || !*settings->Username || !settings->Password || !*settings->Password) {
        if (context->instance->Authenticate) {
            context->instance->Authenticate(context->instance, &settings->Username,
                                            &settings->Domain, &settings->Password);
        }
    }
    if (!settings->Username || !*settings->Username || !settings->Password || !*settings->Password) {
        *out_reason = SHADOW_FAILURE_CREDENTIALS;
        freerdp_set_last_error_log(context, FREERDP_ERROR_CONNECT_NO_OR_MISSING_CREDENTIALS);
        set_shadow_error(error_buf, error_buf_len,
                         "Session shadowing requires a Windows username and password.");
        return FALSE;
    }

    UINT32 timeout_ms = settings->TcpConnectTimeout > 0 ? settings->TcpConnectTimeout : 15000;
    if (timeout_ms <= UINT32_MAX - 60000U) timeout_ms += 60000U;
    else timeout_ms = UINT32_MAX;

    UINT16 permission = 0;
    UINT32 hresult = 0;
    char* invitation = NULL;
    char peer_ip[64] = {0};

    if (!remote_shadow_rpc_shadow2(context, session_id, control, no_consent_prompt, timeout_ms,
                                   &permission, &hresult, &invitation, peer_ip, sizeof(peer_ip),
                                   error_buf, error_buf_len, out_reason)) {
        if (freerdp_shall_disconnect(context->instance)) {
            freerdp_set_last_error_log(context, FREERDP_ERROR_CONNECT_CANCELLED);
        } else {
            freerdp_set_last_error_if_not(context, FREERDP_ERROR_CONNECT_FAILED);
        }
        return FALSE;
    }

    BOOL rc = FALSE;
    if (hresult != 0) {
        char msg[256];
        snprintf(msg, sizeof(msg), "Shadowing session %u failed (HRESULT 0x%08X).",
                 session_id, hresult);
        set_shadow_error(error_buf, error_buf_len, msg);
    } else if (permission != REMOTE_SHADOW_RESPONSE_ALLOW) {
        char msg[256];
        snprintf(msg, sizeof(msg), "Shadowing session %u refused: %s.",
                 session_id, shadow_response_string(permission));
        set_shadow_error(error_buf, error_buf_len, msg);
    } else if (!invitation) {
        set_shadow_error(error_buf, error_buf_len, "The server returned an empty shadow invitation.");
    } else {
        rc = apply_invitation(settings, invitation, peer_ip, out_cert_fp, error_buf, error_buf_len);
    }

    free(invitation);
    if (!rc) {
        freerdp_set_last_error_if_not(context, FREERDP_ERROR_CONNECT_FAILED);
    }
    return rc;
}
