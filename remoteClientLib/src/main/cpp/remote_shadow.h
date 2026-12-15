#ifndef FOLD_REMOTE_SHADOW_H
#define FOLD_REMOTE_SHADOW_H

#include <stddef.h>
#include <winpr/wtypes.h>
#include <freerdp/freerdp.h>

/** SHADOW_REQUEST_RESPONSE values returned by RpcShadow2 ([MS-TSTS] 2.2.2.16.3) */
typedef enum {
    REMOTE_SHADOW_RESPONSE_ALLOW = 0,
    REMOTE_SHADOW_RESPONSE_DECLINE = 1,
    REMOTE_SHADOW_RESPONSE_POLICY_PERMISSION_REQUIRED = 2,
    REMOTE_SHADOW_RESPONSE_POLICY_DISABLED = 3,
    REMOTE_SHADOW_RESPONSE_POLICY_VIEW_ONLY = 4,
    REMOTE_SHADOW_RESPONSE_POLICY_VIEW_ONLY_PERMISSION_REQUIRED = 5,
    REMOTE_SHADOW_RESPONSE_SESSION_ALREADY_CONTROLLED = 6
} REMOTE_SHADOW_RESPONSE;

enum {
    SHADOW_FAILURE_OTHER = 0,
    SHADOW_FAILURE_NETWORK = 1,
    SHADOW_FAILURE_CREDENTIALS = 2
};

BOOL remote_shadow_prepare_connect(rdpContext* context, UINT32 session_id, BOOL control,
                                   BOOL no_consent_prompt, char** out_cert_fp,
                                   char* error_buf, size_t error_buf_len, int* out_reason);

BOOL remote_shadow_rpc_shadow2(rdpContext* context, UINT32 session_id, BOOL control,
                               BOOL no_consent_prompt, UINT32 timeout_ms,
                               UINT16* permission, UINT32* hresult, char** invitation,
                               char* peer_ip, size_t peer_ip_len,
                               char* error_buf, size_t error_buf_len, int* out_reason);

#endif /* FOLD_REMOTE_SHADOW_H */
