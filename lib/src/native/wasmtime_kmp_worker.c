#if !defined(_WIN32)
#define _GNU_SOURCE
#endif

#include <errno.h>
#include <limits.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#if defined(_WIN32)
#define WIN32_LEAN_AND_MEAN
#include <winsock2.h>
#include <ws2tcpip.h>
#include <windows.h>
#include <process.h>
#else
#include <arpa/inet.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <pthread.h>
#include <sched.h>
#include <signal.h>
#include <sys/socket.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>
#if defined(__linux__)
#include <sys/prctl.h>
#if defined(__GLIBC__)
#include <malloc.h>
#endif
#endif
#endif

#include "wasmtime_kmp.h"

/* ---------- Platform portability layer ---------- */

#if defined(_WIN32)
typedef SOCKET wkw_sock_t;
#define WKW_INVALID_SOCK INVALID_SOCKET
typedef CRITICAL_SECTION wkw_mutex_t;
typedef CONDITION_VARIABLE wkw_cond_t;
typedef HANDLE wkw_thread_t;

static void wkw_mutex_init(wkw_mutex_t *m) { InitializeCriticalSection(m); }
static void wkw_mutex_destroy(wkw_mutex_t *m) { DeleteCriticalSection(m); }
static void wkw_mutex_lock(wkw_mutex_t *m) { EnterCriticalSection(m); }
static void wkw_mutex_unlock(wkw_mutex_t *m) { LeaveCriticalSection(m); }
static void wkw_cond_init(wkw_cond_t *c) { InitializeConditionVariable(c); }
static void wkw_cond_destroy(wkw_cond_t *c) { (void)c; }
static void wkw_cond_signal(wkw_cond_t *c) { WakeConditionVariable(c); }
static void wkw_cond_broadcast(wkw_cond_t *c) { WakeAllConditionVariable(c); }
static void wkw_cond_wait(wkw_cond_t *c, wkw_mutex_t *m) {
    SleepConditionVariableCS(c, m, INFINITE);
}
static void wkw_cond_timedwait_ms(wkw_cond_t *c, wkw_mutex_t *m, uint32_t ms) {
    SleepConditionVariableCS(c, m, (DWORD)ms);
}
static void wkw_yield(void) { SwitchToThread(); }
static uint64_t monotonic_ms(void) { return (uint64_t)GetTickCount64(); }
static void wkw_close_sock(wkw_sock_t fd) {
    if (fd != INVALID_SOCKET) closesocket(fd);
}
static void wkw_setenv(const char *k, const char *v) { _putenv_s(k, v ? v : ""); }
static char *wkw_strdup(const char *s) { return _strdup(s); }
#else
typedef int wkw_sock_t;
#define WKW_INVALID_SOCK (-1)
typedef pthread_mutex_t wkw_mutex_t;
typedef pthread_cond_t wkw_cond_t;
typedef pthread_t wkw_thread_t;

static void wkw_mutex_init(wkw_mutex_t *m) { pthread_mutex_init(m, NULL); }
static void wkw_mutex_destroy(wkw_mutex_t *m) { pthread_mutex_destroy(m); }
static void wkw_mutex_lock(wkw_mutex_t *m) { pthread_mutex_lock(m); }
static void wkw_mutex_unlock(wkw_mutex_t *m) { pthread_mutex_unlock(m); }
static void wkw_cond_init(wkw_cond_t *c) { pthread_cond_init(c, NULL); }
static void wkw_cond_destroy(wkw_cond_t *c) { pthread_cond_destroy(c); }
static void wkw_cond_signal(wkw_cond_t *c) { pthread_cond_signal(c); }
static void wkw_cond_broadcast(wkw_cond_t *c) { pthread_cond_broadcast(c); }
static void wkw_cond_wait(wkw_cond_t *c, wkw_mutex_t *m) { pthread_cond_wait(c, m); }
static void wkw_cond_timedwait_ms(wkw_cond_t *c, wkw_mutex_t *m, uint32_t ms) {
    struct timespec ts;
    clock_gettime(CLOCK_REALTIME, &ts);
    ts.tv_sec += (time_t)(ms / 1000U);
    ts.tv_nsec += (long)(ms % 1000U) * 1000000L;
    if (ts.tv_nsec >= 1000000000L) {
        ts.tv_sec += 1;
        ts.tv_nsec -= 1000000000L;
    }
    pthread_cond_timedwait(c, m, &ts);
}
static void wkw_yield(void) { sched_yield(); }
static uint64_t monotonic_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000ULL + (uint64_t)(ts.tv_nsec / 1000000L);
}
static void wkw_close_sock(wkw_sock_t fd) {
    if (fd >= 0) close(fd);
}
static void wkw_setenv(const char *k, const char *v) {
    if (v) setenv(k, v, 1);
    else unsetenv(k);
}
static char *wkw_strdup(const char *s) { return strdup(s); }
#endif

/* Frame types matching WasmtimeWorkerProtocol.kt */
#define WORKER_FRAME_AUTH               1
#define WORKER_FRAME_INIT               2
#define WORKER_FRAME_INIT_OK            3
#define WORKER_FRAME_INIT_ERROR         4
#define WORKER_FRAME_GUEST_INVOKE       5
#define WORKER_FRAME_GUEST_INVOKE_OK    6
#define WORKER_FRAME_GUEST_INVOKE_ERROR 7
#define WORKER_FRAME_HOST_HTTP          8
#define WORKER_FRAME_HOST_HTTP_OK       9
#define WORKER_FRAME_HOST_HTTP_ERROR   10
#define WORKER_FRAME_SHUTDOWN          11
#define WORKER_FRAME_SHUTDOWN_OK       12
#define WORKER_FRAME_ZYGOTE_SPAWN      13
#define WORKER_FRAME_ZYGOTE_SPAWN_OK   14
#define WORKER_FRAME_ZYGOTE_SPAWN_ERR  15
#define WORKER_FRAME_DEADLINE_PAUSE    16
#define WORKER_FRAME_DEADLINE_RESUME   17

#define FRAME_HEADER_BYTES        9
#define MAX_FRAME_PAYLOAD_BYTES   (64 * 1024 * 1024)
#define MAX_RESULT_BYTES          (16 * 1024 * 1024)
#define BULK_WINDOW_BYTES         (256 * 1024)

/* WasmtimeExtensionProtocol states */
#define EXT_STATE_PENDING   0
#define EXT_STATE_SUCCESS   1
#define EXT_STATE_FAILURE   2
#define EXT_STATE_CANCELLED 3

typedef struct {
    int req_id;
    int state; /* 0 = pending, 1 = ok, -1 = error */
    uint8_t *resp_meta;
    size_t resp_meta_len;
    uint8_t *resp_body;
    size_t resp_body_len;
} pending_http_t;

typedef struct job_node {
    uint8_t type;
    int32_t req_id;
    uint8_t *payload;
    size_t payload_len;
    struct job_node *next;
} job_node_t;

typedef struct {
    wasmtime_kmp_instance_t *instance;
    wasmtime_kmp_func_i32_2_t *fn_arg_prepare;
    wasmtime_kmp_func_i32_2_t *fn_arg_window;
    wasmtime_kmp_func_i32_2_t *fn_arg_commit;
    wasmtime_kmp_func_i32_2_t *fn_start;
    wasmtime_kmp_func_i32_2_t *fn_poll;
    wasmtime_kmp_func_i32_2_t *fn_next_wake;
    wasmtime_kmp_func_i32_2_t *fn_cancel;
    wasmtime_kmp_func_i32_2_t *fn_res_len;
    wasmtime_kmp_func_i32_2_t *fn_res_win;
    wasmtime_kmp_func_i32_2_t *fn_err_len;
    wasmtime_kmp_func_i32_2_t *fn_err_win;
    int64_t max_execution_millis;
    int32_t max_host_call_bytes;
    int32_t max_result_bytes;
} wasm_ext_t;

typedef struct {
    wkw_sock_t sock_fd;
    const char *runtime_dir;
    wkw_mutex_t write_mu;

    wkw_mutex_t state_mu;
    wkw_cond_t job_cond;
    wkw_cond_t http_cond;
    job_node_t *job_head;
    job_node_t *job_tail;
    int shutting_down;

    int next_http_req_id;
    pending_http_t **pending_http;
    size_t pending_http_count;
    size_t pending_http_cap;

    int deadline_pause_depth;
    uint64_t deadline_pause_started_ms;
    uint64_t deadline_paused_total_ms;

    wasm_ext_t ext;
} worker_ctx_t;

/* ---------- Big-endian & binary helpers ---------- */

static uint32_t read_u32_be(const uint8_t *p) {
    return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) |
           ((uint32_t)p[2] << 8) | (uint32_t)p[3];
}

static int32_t read_i32_be(const uint8_t *p) {
    return (int32_t)read_u32_be(p);
}

static int64_t read_i64_be(const uint8_t *p) {
    uint64_t hi = read_u32_be(p);
    uint64_t lo = read_u32_be(p + 4);
    return (int64_t)((hi << 32) | lo);
}

static uint32_t read_u32_le(const uint8_t *p) {
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8) |
           ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}

static void write_u32_be(uint8_t *p, uint32_t v) {
    p[0] = (uint8_t)(v >> 24);
    p[1] = (uint8_t)(v >> 16);
    p[2] = (uint8_t)(v >> 8);
    p[3] = (uint8_t)v;
}

#if defined(__linux__)
static void write_i64_be(uint8_t *p, int64_t v) {
    uint64_t u = (uint64_t)v;
    write_u32_be(p, (uint32_t)(u >> 32));
    write_u32_be(p + 4, (uint32_t)(u & 0xFFFFFFFFULL));
}
#endif

typedef struct {
    const uint8_t *data;
    size_t len;
    size_t pos;
} bin_reader_t;

static int br_u8(bin_reader_t *r, uint8_t *out) {
    if (r->pos + 1 > r->len) return 0;
    *out = r->data[r->pos++];
    return 1;
}

static int br_i32(bin_reader_t *r, int32_t *out) {
    if (r->pos + 4 > r->len) return 0;
    *out = read_i32_be(r->data + r->pos);
    r->pos += 4;
    return 1;
}

static int br_i64(bin_reader_t *r, int64_t *out) {
    if (r->pos + 8 > r->len) return 0;
    *out = read_i64_be(r->data + r->pos);
    r->pos += 8;
    return 1;
}

static int br_bytes(bin_reader_t *r, const uint8_t **ptr_out, size_t *len_out) {
    int32_t n = 0;
    if (!br_i32(r, &n) || n < 0 || r->pos + (size_t)n > r->len) return 0;
    *ptr_out = r->data + r->pos;
    *len_out = (size_t)n;
    r->pos += (size_t)n;
    return 1;
}

static void trim_heap_now(void) {
#if defined(__linux__) && defined(__GLIBC__)
    malloc_trim(0);
#endif
}

/* ---------- Socket I/O ---------- */

static int read_exact(wkw_sock_t fd, uint8_t *buf, size_t len) {
    size_t got = 0;
    while (got < len) {
#if defined(_WIN32)
        int chunk = (len - got) > (size_t)INT_MAX ? INT_MAX : (int)(len - got);
        int n = recv(fd, (char *)(buf + got), chunk, 0);
        if (n <= 0) return 0;
        got += (size_t)n;
#else
        ssize_t n = recv(fd, buf + got, len - got, 0);
        if (n < 0) {
            if (errno == EINTR) continue;
            return 0;
        }
        if (n == 0) return 0;
        got += (size_t)n;
#endif
    }
    return 1;
}

static int write_exact(wkw_sock_t fd, const uint8_t *buf, size_t len) {
    size_t sent = 0;
    while (sent < len) {
#if defined(_WIN32)
        int chunk = (len - sent) > (size_t)INT_MAX ? INT_MAX : (int)(len - sent);
        int n = send(fd, (const char *)(buf + sent), chunk, 0);
        if (n <= 0) return 0;
        sent += (size_t)n;
#else
        int flags = 0;
#if defined(MSG_NOSIGNAL)
        flags = MSG_NOSIGNAL;
#endif
        ssize_t n = send(fd, buf + sent, len - sent, flags);
        if (n < 0) {
            if (errno == EINTR) continue;
            return 0;
        }
        if (n == 0) return 0;
        sent += (size_t)n;
#endif
    }
    return 1;
}

static int send_frame(worker_ctx_t *ctx, uint8_t type, int32_t req_id, const uint8_t *payload, size_t len) {
    if (len > MAX_FRAME_PAYLOAD_BYTES) return 0;
    uint8_t hdr[FRAME_HEADER_BYTES];
    hdr[0] = type;
    write_u32_be(hdr + 1, (uint32_t)req_id);
    write_u32_be(hdr + 5, (uint32_t)len);

    wkw_mutex_lock(&ctx->write_mu);
    int ok = write_exact(ctx->sock_fd, hdr, sizeof(hdr));
    if (ok && len > 0) {
        ok = write_exact(ctx->sock_fd, payload, len);
    }
    wkw_mutex_unlock(&ctx->write_mu);
    return ok;
}

static void send_invoke_error(
    worker_ctx_t *ctx,
    int32_t req_id,
    const char *remote_type,
    const char *message,
    const char *stack_trace
) {
    if (!remote_type || !remote_type[0]) remote_type = "Throwable";
    if (!message) message = "";
    size_t tlen = strlen(remote_type);
    size_t mlen = strlen(message);
    size_t slen = (stack_trace && stack_trace[0]) ? strlen(stack_trace) : 0;
    size_t total = 4 + tlen + 4 + mlen + 1 + (slen > 0 ? 4 + slen : 0);
    uint8_t *buf = (uint8_t *)malloc(total);
    if (!buf) return;
    size_t pos = 0;
    write_u32_be(buf + pos, (uint32_t)tlen); pos += 4;
    memcpy(buf + pos, remote_type, tlen); pos += tlen;
    write_u32_be(buf + pos, (uint32_t)mlen); pos += 4;
    memcpy(buf + pos, message, mlen); pos += mlen;
    if (slen == 0) {
        buf[pos++] = 0;
    } else {
        buf[pos++] = 1;
        write_u32_be(buf + pos, (uint32_t)slen); pos += 4;
        memcpy(buf + pos, stack_trace, slen); pos += slen;
    }
    send_frame(ctx, WORKER_FRAME_GUEST_INVOKE_ERROR, req_id, buf, total);
    free(buf);
}

/* ---------- Host HTTP bridge ---------- */

static uint8_t *encode_host_http_frame(
    const uint8_t *meta,
    size_t meta_len,
    const uint8_t *body,
    size_t body_len,
    size_t *out_len
) {
    const uint8_t *fields[512];
    size_t flens[512];
    size_t nfields = 0;
    size_t start = 0;
    for (size_t i = 0; i < meta_len; i++) {
        if (meta[i] == 0) {
            if (nfields >= 512) return NULL;
            fields[nfields] = meta + start;
            flens[nfields] = i - start;
            nfields++;
            start = i + 1;
        }
    }
    if (start != meta_len || nfields < 2 || ((nfields - 2) % 2) != 0) return NULL;

    size_t header_count = (nfields - 2) / 2;
    size_t total = 4 + flens[0] + 4 + flens[1] + 4 + 4 + body_len;
    for (size_t i = 2; i < nfields; i++) total += 4 + flens[i];

    uint8_t *buf = (uint8_t *)malloc(total);
    if (!buf) return NULL;
    size_t pos = 0;
    write_u32_be(buf + pos, (uint32_t)flens[0]); pos += 4;
    memcpy(buf + pos, fields[0], flens[0]); pos += flens[0];
    write_u32_be(buf + pos, (uint32_t)flens[1]); pos += 4;
    memcpy(buf + pos, fields[1], flens[1]); pos += flens[1];
    write_u32_be(buf + pos, (uint32_t)header_count); pos += 4;
    for (size_t i = 2; i < nfields; i++) {
        write_u32_be(buf + pos, (uint32_t)flens[i]); pos += 4;
        memcpy(buf + pos, fields[i], flens[i]); pos += flens[i];
    }
    write_u32_be(buf + pos, (uint32_t)body_len); pos += 4;
    if (body_len > 0) memcpy(buf + pos, body, body_len);
    *out_len = total;
    return buf;
}

static void *http_execute_start(
    void *user_data,
    const uint8_t *req_meta,
    size_t req_meta_len,
    const uint8_t *req_body,
    size_t req_body_len
) {
    worker_ctx_t *ctx = (worker_ctx_t *)user_data;
    size_t payload_len = 0;
    uint8_t *payload = encode_host_http_frame(req_meta, req_meta_len, req_body, req_body_len, &payload_len);
    if (!payload) return NULL;

    pending_http_t *op = (pending_http_t *)calloc(1, sizeof(pending_http_t));
    if (!op) {
        free(payload);
        return NULL;
    }

    wkw_mutex_lock(&ctx->state_mu);
    if (ctx->shutting_down) {
        wkw_mutex_unlock(&ctx->state_mu);
        free(payload);
        free(op);
        return NULL;
    }
    int req_id = ++ctx->next_http_req_id;
    op->req_id = req_id;
    if (ctx->pending_http_count == ctx->pending_http_cap) {
        size_t new_cap = ctx->pending_http_cap ? ctx->pending_http_cap * 2 : 8;
        pending_http_t **grown = (pending_http_t **)realloc(ctx->pending_http, new_cap * sizeof(pending_http_t *));
        if (!grown) {
            wkw_mutex_unlock(&ctx->state_mu);
            free(payload);
            free(op);
            return NULL;
        }
        ctx->pending_http = grown;
        ctx->pending_http_cap = new_cap;
    }
    ctx->pending_http[ctx->pending_http_count++] = op;
    wkw_mutex_unlock(&ctx->state_mu);

    int sent = send_frame(ctx, WORKER_FRAME_HOST_HTTP, req_id, payload, payload_len);
    free(payload);
    if (!sent) {
        wkw_mutex_lock(&ctx->state_mu);
        op->state = -1;
        wkw_cond_broadcast(&ctx->http_cond);
        wkw_mutex_unlock(&ctx->state_mu);
    }
    return op;
}

static int http_execute_poll(
    void *user_data,
    void *operation,
    uint8_t **resp_meta_out,
    size_t *resp_meta_len_out,
    uint8_t **resp_body_out,
    size_t *resp_body_len_out
) {
    worker_ctx_t *ctx = (worker_ctx_t *)user_data;
    pending_http_t *op = (pending_http_t *)operation;
    if (!op) return -1;

    wkw_mutex_lock(&ctx->state_mu);
    int st = op->state;
    if (st == 1) {
        *resp_meta_out = op->resp_meta;
        *resp_meta_len_out = op->resp_meta_len;
        *resp_body_out = op->resp_body;
        *resp_body_len_out = op->resp_body_len;
        op->resp_meta = NULL;
        op->resp_meta_len = 0;
        op->resp_body = NULL;
        op->resp_body_len = 0;
    }
    wkw_mutex_unlock(&ctx->state_mu);
    return st;
}

static void http_execute_dispose(void *user_data, void *operation) {
    worker_ctx_t *ctx = (worker_ctx_t *)user_data;
    pending_http_t *op = (pending_http_t *)operation;
    if (!op) return;

    wkw_mutex_lock(&ctx->state_mu);
    for (size_t i = 0; i < ctx->pending_http_count; i++) {
        if (ctx->pending_http[i] == op) {
            ctx->pending_http[i] = ctx->pending_http[ctx->pending_http_count - 1];
            ctx->pending_http_count--;
            break;
        }
    }
    wkw_mutex_unlock(&ctx->state_mu);

    free(op->resp_meta);
    free(op->resp_body);
    free(op);
}

static void http_free_buffer(void *user_data, uint8_t *buffer, size_t buffer_len) {
    (void)user_data;
    (void)buffer_len;
    free(buffer);
}

static int decode_http_ok_into_op(const uint8_t *payload, size_t len, pending_http_t *op) {
    bin_reader_t r = {payload, len, 0};
    int32_t status = 0;
    int32_t hcount = 0;
    if (!br_i32(&r, &status) || !br_i32(&r, &hcount) || hcount < 0 || hcount > 4096) return 0;

    char status_str[32];
    int slen = snprintf(status_str, sizeof(status_str), "%d", status);
    if (slen <= 0) return 0;

    size_t meta_cap = (size_t)slen + 1 + 256;
    uint8_t *meta = (uint8_t *)malloc(meta_cap);
    if (!meta) return 0;
    size_t meta_len = (size_t)slen + 1;
    memcpy(meta, status_str, meta_len);

    for (int32_t i = 0; i < hcount; i++) {
        const uint8_t *k = NULL, *v = NULL;
        size_t klen = 0, vlen = 0;
        if (!br_bytes(&r, &k, &klen) || !br_bytes(&r, &v, &vlen)) {
            free(meta);
            return 0;
        }
        size_t need = meta_len + klen + 1 + vlen + 1;
        if (need > meta_cap) {
            while (meta_cap < need) meta_cap *= 2;
            uint8_t *grown = (uint8_t *)realloc(meta, meta_cap);
            if (!grown) {
                free(meta);
                return 0;
            }
            meta = grown;
        }
        memcpy(meta + meta_len, k, klen); meta_len += klen; meta[meta_len++] = 0;
        memcpy(meta + meta_len, v, vlen); meta_len += vlen; meta[meta_len++] = 0;
    }

    const uint8_t *body_ptr = NULL;
    size_t body_len = 0;
    if (!br_bytes(&r, &body_ptr, &body_len)) {
        free(meta);
        return 0;
    }
    uint8_t *body_copy = NULL;
    if (body_len > 0) {
        body_copy = (uint8_t *)malloc(body_len);
        if (!body_copy) {
            free(meta);
            return 0;
        }
        memcpy(body_copy, body_ptr, body_len);
    }

    op->resp_meta = meta;
    op->resp_meta_len = meta_len;
    op->resp_body = body_copy;
    op->resp_body_len = body_len;
    return 1;
}

static void complete_pending_http(worker_ctx_t *ctx, int32_t req_id, int ok, const uint8_t *payload, size_t len) {
    wkw_mutex_lock(&ctx->state_mu);
    for (size_t i = 0; i < ctx->pending_http_count; i++) {
        pending_http_t *op = ctx->pending_http[i];
        if (op->req_id == req_id) {
            if (ok && decode_http_ok_into_op(payload, len, op)) {
                op->state = 1;
            } else {
                op->state = -1;
            }
            wkw_cond_broadcast(&ctx->http_cond);
            break;
        }
    }
    wkw_mutex_unlock(&ctx->state_mu);
}

/* ---------- Wasmtime extension lifecycle & calls ---------- */

static void set_worker_deadline_paused(worker_ctx_t *ctx, int paused) {
    wkw_mutex_lock(&ctx->state_mu);
    if (paused) {
        if (ctx->deadline_pause_depth == 0) {
            ctx->deadline_pause_started_ms = monotonic_ms();
        }
        ctx->deadline_pause_depth++;
        if (ctx->ext.instance) {
            wasmtime_kmp_instance_set_deadline_paused(ctx->ext.instance, 1);
        }
    } else if (ctx->deadline_pause_depth > 0) {
        ctx->deadline_pause_depth--;
        if (ctx->deadline_pause_depth == 0) {
            uint64_t now = monotonic_ms();
            if (now >= ctx->deadline_pause_started_ms) {
                ctx->deadline_paused_total_ms += now - ctx->deadline_pause_started_ms;
            }
            ctx->deadline_pause_started_ms = 0;
        }
        if (ctx->ext.instance) {
            wasmtime_kmp_instance_set_deadline_paused(ctx->ext.instance, 0);
        }
    }
    wkw_mutex_unlock(&ctx->state_mu);
}

static uint64_t worker_paused_ms_now(worker_ctx_t *ctx, int *is_paused_out) {
    wkw_mutex_lock(&ctx->state_mu);
    int is_paused = ctx->deadline_pause_depth > 0;
    uint64_t total = ctx->deadline_paused_total_ms;
    if (is_paused) {
        uint64_t now = monotonic_ms();
        if (now >= ctx->deadline_pause_started_ms) {
            total += now - ctx->deadline_pause_started_ms;
        }
    }
    wkw_mutex_unlock(&ctx->state_mu);
    if (is_paused_out) *is_paused_out = is_paused;
    return total;
}

static void close_wasm_ext(worker_ctx_t *ctx) {
    wasm_ext_t *ext = &ctx->ext;
    wasmtime_kmp_instance_t *inst = NULL;
    wkw_mutex_lock(&ctx->state_mu);
    inst = ext->instance;
    ext->instance = NULL;
    wkw_mutex_unlock(&ctx->state_mu);

    if (ext->fn_arg_prepare) wasmtime_kmp_func_i32_2_close(ext->fn_arg_prepare);
    if (ext->fn_arg_window) wasmtime_kmp_func_i32_2_close(ext->fn_arg_window);
    if (ext->fn_arg_commit) wasmtime_kmp_func_i32_2_close(ext->fn_arg_commit);
    if (ext->fn_start) wasmtime_kmp_func_i32_2_close(ext->fn_start);
    if (ext->fn_poll) wasmtime_kmp_func_i32_2_close(ext->fn_poll);
    if (ext->fn_next_wake) wasmtime_kmp_func_i32_2_close(ext->fn_next_wake);
    if (ext->fn_cancel) wasmtime_kmp_func_i32_2_close(ext->fn_cancel);
    if (ext->fn_res_len) wasmtime_kmp_func_i32_2_close(ext->fn_res_len);
    if (ext->fn_res_win) wasmtime_kmp_func_i32_2_close(ext->fn_res_win);
    if (ext->fn_err_len) wasmtime_kmp_func_i32_2_close(ext->fn_err_len);
    if (ext->fn_err_win) wasmtime_kmp_func_i32_2_close(ext->fn_err_win);
    if (inst) wasmtime_kmp_close(inst);
    memset(ext, 0, sizeof(*ext));
}

static uint8_t *read_entire_file(const char *path, size_t *len_out) {
    FILE *f = fopen(path, "rb");
    if (!f) return NULL;
    if (fseek(f, 0, SEEK_END) != 0) { fclose(f); return NULL; }
    long sz = ftell(f);
    if (sz < 0) { fclose(f); return NULL; }
    if (fseek(f, 0, SEEK_SET) != 0) { fclose(f); return NULL; }
    uint8_t *buf = (uint8_t *)malloc((size_t)sz + 1);
    if (!buf) { fclose(f); return NULL; }
    size_t got = (sz > 0) ? fread(buf, 1, (size_t)sz, f) : 0;
    fclose(f);
    if (got != (size_t)sz) { free(buf); return NULL; }
    buf[sz] = 0;
    *len_out = (size_t)sz;
    return buf;
}

static int load_runtime_modules(
    const char *runtime_dir,
    wasmtime_kmp_linked_module_t **mods_out,
    size_t *count_out,
    char *err_buf,
    size_t err_buf_len
) {
    char tsv_path[4096];
    snprintf(tsv_path, sizeof(tsv_path), "%s/runtime.tsv", runtime_dir);
    FILE *tsv = fopen(tsv_path, "r");
    if (!tsv) {
        snprintf(err_buf, err_buf_len, "failed to open %.240s: %.120s", tsv_path, strerror(errno));
        return 0;
    }

    size_t cap = 32;
    size_t count = 0;
    wasmtime_kmp_linked_module_t *mods = (wasmtime_kmp_linked_module_t *)calloc(cap, sizeof(wasmtime_kmp_linked_module_t));
    if (!mods) { fclose(tsv); return 0; }

    char line[1024];
    while (fgets(line, sizeof(line), tsv)) {
        char *tab = strchr(line, '\t');
        if (!tab) continue;
        *tab = '\0';
        char *fname = tab + 1;
        char *end = strpbrk(fname, "\r\n\t");
        if (end) *end = '\0';
        if (!line[0] || !fname[0]) continue;

        char full[4096];
        snprintf(full, sizeof(full), "%s/%s", runtime_dir, fname);
        size_t flen = 0;
        uint8_t *bytes = read_entire_file(full, &flen);
        if (!bytes) {
            snprintf(err_buf, err_buf_len, "failed to read runtime module %.240s", full);
            for (size_t i = 0; i < count; i++) {
                free((void *)mods[i].name);
                free((void *)mods[i].wasm);
            }
            free(mods);
            fclose(tsv);
            return 0;
        }
        if (count == cap) {
            cap *= 2;
            wasmtime_kmp_linked_module_t *grown = (wasmtime_kmp_linked_module_t *)realloc(
                mods, cap * sizeof(wasmtime_kmp_linked_module_t)
            );
            if (!grown) {
                free(bytes);
                for (size_t i = 0; i < count; i++) {
                    free((void *)mods[i].name);
                    free((void *)mods[i].wasm);
                }
                free(mods);
                fclose(tsv);
                return 0;
            }
            mods = grown;
        }
        mods[count].name = wkw_strdup(line);
        mods[count].wasm = bytes;
        mods[count].wasm_len = flen;
        count++;
    }
    fclose(tsv);
    *mods_out = mods;
    *count_out = count;
    return 1;
}

static int resolve_all_protocol_fns(wasm_ext_t *ext, char **err_out) {
    struct { const char *name; wasmtime_kmp_func_i32_2_t **slot; } specs[] = {
        {"__wasmtime_extension_argument_prepare", &ext->fn_arg_prepare},
        {"__wasmtime_extension_argument_window",  &ext->fn_arg_window},
        {"__wasmtime_extension_argument_commit",  &ext->fn_arg_commit},
        {"__wasmtime_extension_start",            &ext->fn_start},
        {"__wasmtime_extension_poll",             &ext->fn_poll},
        {"__wasmtime_extension_next_wake_millis", &ext->fn_next_wake},
        {"__wasmtime_extension_cancel",           &ext->fn_cancel},
        {"__wasmtime_extension_result_length",    &ext->fn_res_len},
        {"__wasmtime_extension_result_window",    &ext->fn_res_win},
        {"__wasmtime_extension_error_length",     &ext->fn_err_len},
        {"__wasmtime_extension_error_window",     &ext->fn_err_win},
    };
    for (size_t i = 0; i < sizeof(specs) / sizeof(specs[0]); i++) {
        *specs[i].slot = wasmtime_kmp_resolve_i32_2(ext->instance, specs[i].name, err_out);
        if (!*specs[i].slot) return 0;
    }
    return 1;
}

static void handle_init_job(worker_ctx_t *ctx, int32_t req_id, const uint8_t *payload, size_t len) {
    bin_reader_t r = {payload, len, 0};
    int64_t max_mem = 0, fuel = 0, max_exec_ms = 0;
    int64_t max_table = 0, max_output = 0, max_wasi_poll = 0;
    int32_t max_mod = 0, max_host = 0, max_http_resp = 0, max_result = 0;
    uint8_t has_http = 0, has_storage = 0;
    if (!br_i64(&r, &max_mem) || !br_i64(&r, &fuel) || !br_i64(&r, &max_exec_ms) ||
        !br_i64(&r, &max_table) || !br_i32(&r, &max_host) || !br_i64(&r, &max_output) ||
        !br_i32(&r, &max_http_resp) || !br_i64(&r, &max_wasi_poll) ||
        !br_i32(&r, &max_mod) || !br_i32(&r, &max_result) ||
        !br_u8(&r, &has_http) || !br_u8(&r, &has_storage)) {
        const char *msg = "invalid INIT payload";
        send_frame(ctx, WORKER_FRAME_INIT_ERROR, req_id, (const uint8_t *)msg, strlen(msg));
        return;
    }

    char *backing_path = NULL;
    char *guest_path = NULL;
    wasmtime_kmp_storage_t storage_cfg;
    const wasmtime_kmp_storage_t *storage_ptr = NULL;
    if (has_storage) {
        const uint8_t *bp = NULL, *gp = NULL;
        size_t bp_len = 0, gp_len = 0;
        uint8_t read_only = 0;
        int64_t s_max_bytes = 0, s_max_file_bytes = 0;
        int32_t s_max_entries = 0;
        if (!br_bytes(&r, &bp, &bp_len) || !br_bytes(&r, &gp, &gp_len) ||
            !br_u8(&r, &read_only) || !br_i64(&r, &s_max_bytes) ||
            !br_i32(&r, &s_max_entries) || !br_i64(&r, &s_max_file_bytes)) {
            const char *msg = "invalid INIT storage payload";
            send_frame(ctx, WORKER_FRAME_INIT_ERROR, req_id, (const uint8_t *)msg, strlen(msg));
            return;
        }
        backing_path = (char *)malloc(bp_len + 1);
        guest_path = (char *)malloc(gp_len + 1);
        if (!backing_path || !guest_path) {
            free(backing_path);
            free(guest_path);
            const char *msg = "out of memory decoding storage config";
            send_frame(ctx, WORKER_FRAME_INIT_ERROR, req_id, (const uint8_t *)msg, strlen(msg));
            return;
        }
        if (bp_len > 0) memcpy(backing_path, bp, bp_len);
        backing_path[bp_len] = '\0';
        if (gp_len > 0) memcpy(guest_path, gp, gp_len);
        guest_path[gp_len] = '\0';
        memset(&storage_cfg, 0, sizeof(storage_cfg));
        storage_cfg.backing_path = backing_path;
        storage_cfg.guest_path = guest_path;
        storage_cfg.read_only = read_only != 0;
        storage_cfg.max_bytes = s_max_bytes;
        storage_cfg.max_entries = s_max_entries;
        storage_cfg.max_file_bytes = s_max_file_bytes;
        storage_ptr = &storage_cfg;
    }

    const uint8_t *wasm_ptr = NULL;
    size_t wasm_len = 0;
    if (!br_bytes(&r, &wasm_ptr, &wasm_len)) {
        free(backing_path);
        free(guest_path);
        const char *msg = "invalid INIT wasm payload";
        send_frame(ctx, WORKER_FRAME_INIT_ERROR, req_id, (const uint8_t *)msg, strlen(msg));
        return;
    }
    if (max_mod > 0 && wasm_len > (size_t)max_mod) {
        free(backing_path);
        free(guest_path);
        const char *msg = "wasm module exceeds maxModuleBytes";
        send_frame(ctx, WORKER_FRAME_INIT_ERROR, req_id, (const uint8_t *)msg, strlen(msg));
        return;
    }

    wasmtime_kmp_limits_t limits;
    memset(&limits, 0, sizeof(limits));
    limits.max_memory_bytes = max_mem;
    limits.fuel = fuel > 0 ? (uint64_t)fuel : 0;
    limits.max_execution_millis = max_exec_ms;
    limits.max_table_elements = max_table;
    limits.max_host_call_bytes = max_host;
    limits.max_output_bytes = max_output;
    limits.max_http_response_bytes = max_http_resp;
    limits.max_wasi_poll_millis = max_wasi_poll;

    wasmtime_kmp_http_handler_t http;
    memset(&http, 0, sizeof(http));
    http.user_data = ctx;
    http.execute_start = http_execute_start;
    http.execute_poll = http_execute_poll;
    http.execute_dispose = http_execute_dispose;
    http.free_buffer = http_free_buffer;
    const wasmtime_kmp_http_handler_t *http_ptr = has_http ? &http : NULL;

    char *werr = NULL;
    wasmtime_kmp_instance_t *inst = NULL;
    if (ctx->runtime_dir && ctx->runtime_dir[0]) {
        char err_buf[512] = "";
        wasmtime_kmp_linked_module_t *mods = NULL;
        size_t mod_count = 0;
        if (!load_runtime_modules(ctx->runtime_dir, &mods, &mod_count, err_buf, sizeof(err_buf))) {
            free(backing_path);
            free(guest_path);
            send_frame(ctx, WORKER_FRAME_INIT_ERROR, req_id, (const uint8_t *)err_buf, strlen(err_buf));
            return;
        }
        inst = wasmtime_kmp_load_with_runtime(
            wasm_ptr, wasm_len, mods, mod_count, &limits, http_ptr, storage_ptr, &werr
        );
        for (size_t i = 0; i < mod_count; i++) {
            free((void *)mods[i].name);
            free((void *)mods[i].wasm);
        }
        free(mods);
    } else {
        inst = wasmtime_kmp_load_with_capabilities(
            wasm_ptr, wasm_len, &limits, http_ptr, storage_ptr, &werr
        );
    }
    free(backing_path);
    free(guest_path);

    if (!inst) {
        const char *msg = werr ? werr : "failed to load Wasm module";
        send_frame(ctx, WORKER_FRAME_INIT_ERROR, req_id, (const uint8_t *)msg, strlen(msg));
        wasmtime_kmp_string_free(werr);
        trim_heap_now();
        return;
    }

    char *start_err = NULL;
    wasmtime_kmp_func_t *start_fn = wasmtime_kmp_resolve_func(inst, "_start", NULL, 0, NULL, 0, &start_err);
    if (start_fn) {
        char *call_err = NULL;
        int ok = wasmtime_kmp_func_call(start_fn, NULL, 0, NULL, 0, &call_err);
        wasmtime_kmp_func_close(start_fn);
        if (!ok) {
            const char *msg = call_err ? call_err : "_start failed";
            send_frame(ctx, WORKER_FRAME_INIT_ERROR, req_id, (const uint8_t *)msg, strlen(msg));
            wasmtime_kmp_string_free(call_err);
            wasmtime_kmp_close(inst);
            trim_heap_now();
            return;
        }
    } else if (start_err) {
        int not_found = strncmp(start_err, "export not found", 16) == 0;
        if (!not_found) {
            send_frame(ctx, WORKER_FRAME_INIT_ERROR, req_id, (const uint8_t *)start_err, strlen(start_err));
            wasmtime_kmp_string_free(start_err);
            wasmtime_kmp_close(inst);
            trim_heap_now();
            return;
        }
        wasmtime_kmp_string_free(start_err);
    }

    wkw_mutex_lock(&ctx->state_mu);
    ctx->ext.instance = inst;
    for (int i = 0; i < ctx->deadline_pause_depth; i++) {
        wasmtime_kmp_instance_set_deadline_paused(inst, 1);
    }
    wkw_mutex_unlock(&ctx->state_mu);
    ctx->ext.max_execution_millis = max_exec_ms;
    ctx->ext.max_host_call_bytes = max_host;
    ctx->ext.max_result_bytes = max_result > 0 ? max_result : MAX_RESULT_BYTES;
    char *fn_err = NULL;
    if (!resolve_all_protocol_fns(&ctx->ext, &fn_err)) {
        const char *msg = fn_err ? fn_err : "failed to resolve extension protocol exports";
        send_frame(ctx, WORKER_FRAME_INIT_ERROR, req_id, (const uint8_t *)msg, strlen(msg));
        wasmtime_kmp_string_free(fn_err);
        close_wasm_ext(ctx);
        trim_heap_now();
        return;
    }

    trim_heap_now();
    send_frame(ctx, WORKER_FRAME_INIT_OK, req_id, NULL, 0);
}

static int call_i32_async(
    worker_ctx_t *ctx,
    wasmtime_kmp_func_i32_2_t *fn,
    int32_t a,
    int32_t b,
    int32_t *res_out,
    char **err_out
) {
    wasmtime_kmp_func_i32_2_future_t *fut = wasmtime_kmp_func_i32_2_call_async_start(fn, a, b, err_out);
    if (!fut) return 0;

    int rc = 0;
    while (1) {
        rc = wasmtime_kmp_func_i32_2_call_async_poll(fut, res_out, err_out);
        if (rc != 0) break;

        wkw_mutex_lock(&ctx->state_mu);
        if (ctx->shutting_down) {
            wkw_mutex_unlock(&ctx->state_mu);
            wasmtime_kmp_func_i32_2_call_async_close(fut);
            *err_out = wkw_strdup("worker shutting down");
            return 0;
        }
        wkw_cond_timedwait_ms(&ctx->http_cond, &ctx->state_mu, 5);
        wkw_mutex_unlock(&ctx->state_mu);
    }
    wasmtime_kmp_func_i32_2_call_async_close(fut);
    return rc > 0;
}

static uint8_t *read_ext_bytes(
    wasm_ext_t *ext,
    wasmtime_kmp_func_i32_2_t *fn_len,
    wasmtime_kmp_func_i32_2_t *fn_win,
    size_t *out_len,
    char **err_out
) {
    int32_t total = 0;
    if (!wasmtime_kmp_func_i32_2_call(fn_len, 0, 0, &total, err_out)) return NULL;
    int32_t max_res = ext->max_result_bytes > 0 ? ext->max_result_bytes : MAX_RESULT_BYTES;
    if (total < 0 || total > max_res) {
        *err_out = wkw_strdup("invalid extension payload length");
        return NULL;
    }
    *out_len = (size_t)total;
    if (total == 0) return (uint8_t *)calloc(1, 1);

    uint8_t *buf = (uint8_t *)malloc((size_t)total);
    if (!buf) { *err_out = wkw_strdup("out of memory"); return NULL; }

    size_t offset = 0;
    while (offset < (size_t)total) {
        size_t chunk = (size_t)total - offset;
        if (chunk > BULK_WINDOW_BYTES) chunk = BULK_WINDOW_BYTES;
        int32_t ptr = 0;
        if (!wasmtime_kmp_func_i32_2_call(fn_win, (int32_t)offset, (int32_t)chunk, &ptr, err_out) || ptr < 0) {
            free(buf);
            if (!*err_out) *err_out = wkw_strdup("extension rejected result window");
            return NULL;
        }
        if (!wasmtime_kmp_memory_read(ext->instance, "memory", (size_t)ptr, buf + offset, chunk, err_out)) {
            free(buf);
            return NULL;
        }
        offset += chunk;
    }
    return buf;
}

static void send_decoded_wex_error(worker_ctx_t *ctx, int32_t req_id, const uint8_t *bytes, size_t len) {
    if (len >= 4 && bytes[0] == 'W' && bytes[1] == 'E' && bytes[2] == 'X') {
        size_t off = 4;
        char *parts[3] = {NULL, NULL, NULL};
        for (int i = 0; i < 3; i++) {
            if (off + 4 > len) break;
            uint32_t flen = read_u32_le(bytes + off);
            off += 4;
            if (off + flen > len) break;
            parts[i] = (char *)malloc(flen + 1);
            if (parts[i]) {
                memcpy(parts[i], bytes + off, flen);
                parts[i][flen] = '\0';
            }
            off += flen;
        }
        send_invoke_error(
            ctx,
            req_id,
            (parts[0] && parts[0][0]) ? parts[0] : "Throwable",
            (parts[1] && parts[1][0]) ? parts[1] : "extension call failed",
            parts[2]
        );
        free(parts[0]); free(parts[1]); free(parts[2]);
        return;
    }
    char *raw = (char *)malloc(len + 1);
    if (raw) {
        memcpy(raw, bytes, len);
        raw[len] = '\0';
    }
    send_invoke_error(ctx, req_id, "Throwable", (raw && raw[0]) ? raw : "unknown extension error", NULL);
    free(raw);
}

static void sleep_interruptible_ms(worker_ctx_t *ctx, int32_t ms) {
    if (ms <= 0) {
        wkw_yield();
        return;
    }
    wkw_mutex_lock(&ctx->state_mu);
    if (!ctx->shutting_down) {
        wkw_cond_timedwait_ms(&ctx->http_cond, &ctx->state_mu, (uint32_t)ms);
    }
    wkw_mutex_unlock(&ctx->state_mu);
}

static int invoke_deadline_expired(
    worker_ctx_t *ctx,
    const wasm_ext_t *ext,
    uint64_t call_start,
    uint64_t call_start_paused_ms
) {
    if (ext->max_execution_millis <= 0) return 0;
    int is_paused = 0;
    uint64_t paused_now = worker_paused_ms_now(ctx, &is_paused);
    if (is_paused) return 0;
    uint64_t now_ms = monotonic_ms();
    uint64_t total_elapsed = now_ms >= call_start ? now_ms - call_start : 0;
    uint64_t call_paused = paused_now >= call_start_paused_ms
        ? paused_now - call_start_paused_ms : 0;
    uint64_t active_elapsed = total_elapsed > call_paused
        ? total_elapsed - call_paused : 0;
    return active_elapsed > (uint64_t)ext->max_execution_millis;
}

static void handle_invoke_job(worker_ctx_t *ctx, int32_t req_id, const uint8_t *payload, size_t len) {
    wasm_ext_t *ext = &ctx->ext;
    if (!ext->instance) {
        send_invoke_error(ctx, req_id, "IllegalStateException", "Worker not initialized", NULL);
        return;
    }
    bin_reader_t r = {payload, len, 0};
    int32_t method_id = 0;
    const uint8_t *args = NULL;
    size_t args_len = 0;
    if (!br_i32(&r, &method_id) || !br_bytes(&r, &args, &args_len)) {
        send_invoke_error(ctx, req_id, "IllegalArgumentException", "Invalid GUEST_INVOKE payload", NULL);
        return;
    }

    char *werr = NULL;
    int32_t ret = 0;
    if (!wasmtime_kmp_func_i32_2_call(ext->fn_arg_prepare, (int32_t)args_len, 0, &ret, &werr) || ret != 0) {
        send_invoke_error(ctx, req_id, "IllegalStateException", werr ? werr : "argument_prepare rejected", NULL);
        wasmtime_kmp_string_free(werr);
        return;
    }
    size_t off = 0;
    while (off < args_len) {
        size_t chunk = args_len - off;
        if (chunk > BULK_WINDOW_BYTES) chunk = BULK_WINDOW_BYTES;
        int32_t ptr = 0;
        if (!wasmtime_kmp_func_i32_2_call(ext->fn_arg_window, (int32_t)chunk, 0, &ptr, &werr) || ptr < 0) {
            send_invoke_error(ctx, req_id, "IllegalStateException", werr ? werr : "argument_window rejected", NULL);
            wasmtime_kmp_string_free(werr);
            return;
        }
        if (!wasmtime_kmp_memory_write(ext->instance, "memory", (size_t)ptr, args + off, chunk, &werr)) {
            send_invoke_error(ctx, req_id, "IllegalStateException", werr ? werr : "memory_write failed", NULL);
            wasmtime_kmp_string_free(werr);
            return;
        }
        if (!wasmtime_kmp_func_i32_2_call(ext->fn_arg_commit, (int32_t)off, (int32_t)chunk, &ret, &werr) || ret != 0) {
            send_invoke_error(ctx, req_id, "IllegalStateException", werr ? werr : "argument_commit rejected", NULL);
            wasmtime_kmp_string_free(werr);
            return;
        }
        off += chunk;
    }

    uint64_t call_start = monotonic_ms();
    int start_paused = 0;
    uint64_t call_start_paused_ms = worker_paused_ms_now(ctx, &start_paused);
    int32_t state = EXT_STATE_PENDING;
    if (!call_i32_async(ctx, ext->fn_start, method_id, 0, &state, &werr)) {
        send_invoke_error(ctx, req_id, "RuntimeException", werr ? werr : "extension start failed", NULL);
        wasmtime_kmp_string_free(werr);
        return;
    }

    uint64_t last_poll = monotonic_ms();
    while (state == EXT_STATE_PENDING) {
        if (invoke_deadline_expired(ctx, ext, call_start, call_start_paused_ms)) {
            int32_t dummy = 0;
            char *cerr = NULL;
            call_i32_async(ctx, ext->fn_cancel, 0, 0, &dummy, &cerr);
            wasmtime_kmp_string_free(cerr);
            send_invoke_error(ctx, req_id, "WasmtimeTimeoutException", "extension call timed out", NULL);
            return;
        }

        int32_t wake_ms = 1;
        if (!wasmtime_kmp_func_i32_2_call(ext->fn_next_wake, 0, 0, &wake_ms, &werr)) {
            send_invoke_error(ctx, req_id, "RuntimeException", werr ? werr : "next_wake_millis failed", NULL);
            wasmtime_kmp_string_free(werr);
            return;
        }
        if (wake_ms < 0) wake_ms = 1;
        sleep_interruptible_ms(ctx, wake_ms);

        uint64_t now = monotonic_ms();
        int32_t elapsed = (now >= last_poll) ? (int32_t)(now - last_poll) : 0;
        last_poll = now;
        if (!call_i32_async(ctx, ext->fn_poll, elapsed, 0, &state, &werr)) {
            send_invoke_error(ctx, req_id, "RuntimeException", werr ? werr : "extension poll failed", NULL);
            wasmtime_kmp_string_free(werr);
            return;
        }
    }

    if (state == EXT_STATE_SUCCESS) {
        size_t rlen = 0;
        uint8_t *rbuf = read_ext_bytes(ext, ext->fn_res_len, ext->fn_res_win, &rlen, &werr);
        if (!rbuf) {
            send_invoke_error(ctx, req_id, "RuntimeException", werr ? werr : "failed to read result", NULL);
            wasmtime_kmp_string_free(werr);
            return;
        }
        send_frame(ctx, WORKER_FRAME_GUEST_INVOKE_OK, req_id, rbuf, rlen);
        free(rbuf);
    } else if (state == EXT_STATE_FAILURE || state == EXT_STATE_CANCELLED) {
        size_t elen = 0;
        uint8_t *ebuf = read_ext_bytes(ext, ext->fn_err_len, ext->fn_err_win, &elen, &werr);
        if (!ebuf) {
            send_invoke_error(ctx, req_id, "RuntimeException", werr ? werr : "extension call failed", NULL);
            wasmtime_kmp_string_free(werr);
            return;
        }
        send_decoded_wex_error(ctx, req_id, ebuf, elen);
        free(ebuf);
    } else {
        send_invoke_error(ctx, req_id, "IllegalStateException", "invalid extension call state", NULL);
    }
}

/* ---------- Worker exec thread ---------- */

static void exec_thread_body(worker_ctx_t *ctx) {
    while (1) {
        wkw_mutex_lock(&ctx->state_mu);
        while (!ctx->job_head && !ctx->shutting_down) {
            wkw_cond_wait(&ctx->job_cond, &ctx->state_mu);
        }
        if (ctx->shutting_down) {
            wkw_mutex_unlock(&ctx->state_mu);
            break;
        }
        job_node_t *job = ctx->job_head;
        ctx->job_head = job->next;
        if (!ctx->job_head) ctx->job_tail = NULL;
        wkw_mutex_unlock(&ctx->state_mu);

        if (job->type == WORKER_FRAME_INIT) {
            handle_init_job(ctx, job->req_id, job->payload, job->payload_len);
        } else if (job->type == WORKER_FRAME_GUEST_INVOKE) {
            handle_invoke_job(ctx, job->req_id, job->payload, job->payload_len);
        }
        free(job->payload);
        free(job);
    }
    close_wasm_ext(ctx);
}

#if defined(_WIN32)
static unsigned __stdcall exec_thread_entry(void *arg) {
    exec_thread_body((worker_ctx_t *)arg);
    return 0;
}
#else
static void *exec_thread_entry(void *arg) {
    exec_thread_body((worker_ctx_t *)arg);
    return NULL;
}
#endif

static int start_exec_thread(wkw_thread_t *thread_out, worker_ctx_t *ctx) {
#if defined(_WIN32)
    uintptr_t handle = _beginthreadex(NULL, 0, exec_thread_entry, ctx, 0, NULL);
    if (handle == 0) return 0;
    *thread_out = (HANDLE)handle;
    return 1;
#else
    return pthread_create(thread_out, NULL, exec_thread_entry, ctx) == 0;
#endif
}

static void join_exec_thread(wkw_thread_t thread) {
#if defined(_WIN32)
    WaitForSingleObject(thread, INFINITE);
    CloseHandle(thread);
#else
    pthread_join(thread, NULL);
#endif
}

static void enqueue_job(worker_ctx_t *ctx, uint8_t type, int32_t req_id, uint8_t *payload, size_t len) {
    job_node_t *node = (job_node_t *)calloc(1, sizeof(job_node_t));
    if (!node) { free(payload); return; }
    node->type = type;
    node->req_id = req_id;
    node->payload = payload;
    node->payload_len = len;

    wkw_mutex_lock(&ctx->state_mu);
    if (ctx->job_tail) {
        ctx->job_tail->next = node;
    } else {
        ctx->job_head = node;
    }
    ctx->job_tail = node;
    wkw_cond_signal(&ctx->job_cond);
    wkw_mutex_unlock(&ctx->state_mu);
}

/* ---------- Process naming, watchdog, and session loop ---------- */

static void set_worker_comm_name(const char *prefix, const char *ext_name, const char *ext_id) {
#if defined(__linux__)
    const char *src = (ext_name && ext_name[0]) ? ext_name : ((ext_id && ext_id[0]) ? ext_id : "wasm");
    const char *pfx = prefix ? prefix : "";
    char buf[32];
    size_t pos = 0;
    while (*pfx && pos < 15) buf[pos++] = *pfx++;
    for (const char *p = src; *p && pos < 15; p++) {
        if (*p == ' ' || *p == '\t' || *p == '\n') continue;
        buf[pos++] = *p;
    }
    buf[pos] = '\0';
    if (pos > 0) prctl(PR_SET_NAME, buf, 0, 0, 0);
#else
    (void)prefix; (void)ext_name; (void)ext_id;
#endif
}

#if defined(__linux__)
static void overwrite_argv_title(
    char *argv0,
    size_t argv_span,
    const char *prefix,
    const char *ext_name,
    const char *ext_id
) {
    if (!argv0 || argv_span < 2) return;
    const char *src = (ext_name && ext_name[0]) ? ext_name : ((ext_id && ext_id[0]) ? ext_id : "wasm");
    const char *pfx = prefix ? prefix : "";
    memset(argv0, 0, argv_span);
    snprintf(argv0, argv_span, "%s%s", pfx, src);
}
#endif

#if defined(_WIN32)
static unsigned __stdcall win_parent_watchdog(void *arg) {
    HANDLE parent = (HANDLE)arg;
    WaitForSingleObject(parent, INFINITE);
    CloseHandle(parent);
    ExitProcess(0);
    return 0;
}

static void start_parent_watchdog(long parent_pid) {
    if (parent_pid <= 0) return;
    HANDLE parent = OpenProcess(SYNCHRONIZE, FALSE, (DWORD)parent_pid);
    if (!parent) {
        ExitProcess(0);
    }
    uintptr_t h = _beginthreadex(NULL, 0, win_parent_watchdog, parent, 0, NULL);
    if (h != 0) CloseHandle((HANDLE)h);
    else CloseHandle(parent);
}
#elif defined(__APPLE__)
static void *apple_parent_watchdog(void *arg) {
    pid_t expected = (pid_t)(intptr_t)arg;
    while (1) {
        if (getppid() != expected) _exit(0);
        usleep(250 * 1000);
    }
    return NULL;
}

static void start_parent_watchdog(long parent_pid) {
    if (parent_pid <= 0) return;
    if ((long)getppid() != parent_pid) _exit(0);
    pthread_t th;
    if (pthread_create(&th, NULL, apple_parent_watchdog, (void *)(intptr_t)parent_pid) == 0) {
        pthread_detach(th);
    }
}
#endif

static wkw_sock_t connect_loopback(int port) {
    wkw_sock_t fd = socket(AF_INET, SOCK_STREAM, 0);
    if (fd == WKW_INVALID_SOCK) return WKW_INVALID_SOCK;
    int one = 1;
    setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, (const char *)&one, sizeof(one));

    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_port = htons((uint16_t)port);
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    if (connect(fd, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
        wkw_close_sock(fd);
        return WKW_INVALID_SOCK;
    }
    return fd;
}

static int run_worker_session(int port, const char *token, const char *runtime_dir) {
    wkw_sock_t fd = connect_loopback(port);
    if (fd == WKW_INVALID_SOCK) return 1;

    worker_ctx_t ctx;
    memset(&ctx, 0, sizeof(ctx));
    ctx.sock_fd = fd;
    ctx.runtime_dir = runtime_dir;
    wkw_mutex_init(&ctx.write_mu);
    wkw_mutex_init(&ctx.state_mu);
    wkw_cond_init(&ctx.job_cond);
    wkw_cond_init(&ctx.http_cond);

    if (!send_frame(&ctx, WORKER_FRAME_AUTH, 0, (const uint8_t *)token, strlen(token))) {
        wkw_close_sock(fd);
        return 1;
    }

    wkw_thread_t exec_thread;
    if (!start_exec_thread(&exec_thread, &ctx)) {
        wkw_close_sock(fd);
        return 1;
    }

    int32_t shutdown_req_id = -1;
    uint8_t hdr[FRAME_HEADER_BYTES];
    while (read_exact(fd, hdr, sizeof(hdr))) {
        uint8_t type = hdr[0];
        int32_t req_id = read_i32_be(hdr + 1);
        uint32_t plen = read_u32_be(hdr + 5);
        if (plen > MAX_FRAME_PAYLOAD_BYTES) break;

        uint8_t *payload = NULL;
        if (plen > 0) {
            payload = (uint8_t *)malloc(plen);
            if (!payload) break;
            if (!read_exact(fd, payload, plen)) {
                free(payload);
                break;
            }
        }

        if (type == WORKER_FRAME_INIT || type == WORKER_FRAME_GUEST_INVOKE) {
            enqueue_job(&ctx, type, req_id, payload, plen);
        } else if (type == WORKER_FRAME_HOST_HTTP_OK) {
            complete_pending_http(&ctx, req_id, 1, payload, plen);
            free(payload);
        } else if (type == WORKER_FRAME_HOST_HTTP_ERROR) {
            complete_pending_http(&ctx, req_id, 0, payload, plen);
            free(payload);
        } else if (type == WORKER_FRAME_DEADLINE_PAUSE) {
            set_worker_deadline_paused(&ctx, 1);
            free(payload);
        } else if (type == WORKER_FRAME_DEADLINE_RESUME) {
            set_worker_deadline_paused(&ctx, 0);
            free(payload);
        } else if (type == WORKER_FRAME_SHUTDOWN) {
            shutdown_req_id = req_id;
            free(payload);
            break;
        } else {
            free(payload);
        }
    }

    wkw_mutex_lock(&ctx.state_mu);
    ctx.shutting_down = 1;
    for (size_t i = 0; i < ctx.pending_http_count; i++) {
        ctx.pending_http[i]->state = -1;
    }
    wkw_cond_broadcast(&ctx.http_cond);
    wkw_cond_broadcast(&ctx.job_cond);
    wkw_mutex_unlock(&ctx.state_mu);

    join_exec_thread(exec_thread);

    if (shutdown_req_id >= 0) {
        send_frame(&ctx, WORKER_FRAME_SHUTDOWN_OK, shutdown_req_id, NULL, 0);
    }

    while (ctx.job_head) {
        job_node_t *j = ctx.job_head;
        ctx.job_head = j->next;
        free(j->payload);
        free(j);
    }
    free(ctx.pending_http);
    wkw_close_sock(fd);
    wkw_cond_destroy(&ctx.http_cond);
    wkw_cond_destroy(&ctx.job_cond);
    wkw_mutex_destroy(&ctx.state_mu);
    wkw_mutex_destroy(&ctx.write_mu);
    return 0;
}

#if defined(__linux__)
static int send_raw_frame(wkw_sock_t fd, uint8_t type, int32_t req_id, const uint8_t *payload, size_t len) {
    uint8_t hdr[FRAME_HEADER_BYTES];
    hdr[0] = type;
    write_u32_be(hdr + 1, (uint32_t)req_id);
    write_u32_be(hdr + 5, (uint32_t)len);
    if (!write_exact(fd, hdr, sizeof(hdr))) return 0;
    return len == 0 || write_exact(fd, payload, len);
}

static int preload_zygote_runtime(const char *runtime_dir) {
    if (!runtime_dir || !runtime_dir[0]) return 1;
    char err_buf[512] = "";
    wasmtime_kmp_linked_module_t *mods = NULL;
    size_t mod_count = 0;
    if (!load_runtime_modules(runtime_dir, &mods, &mod_count, err_buf, sizeof(err_buf))) {
        return 0;
    }

    /* Compile missing .cwasm files in a short-lived child so Cranelift's rayon
     * thread pool is never initialized inside the single-threaded zygote. */
    if (!wasmtime_kmp_runtime_modules_cached(mods, mod_count, 1)) {
        pid_t pre = fork();
        if (pre == 0) {
            char *cerr = NULL;
            int ok = wasmtime_kmp_preload_runtime_modules(mods, mod_count, 1, &cerr);
            wasmtime_kmp_string_free(cerr);
            _exit(ok ? 0 : 1);
        }
        if (pre > 0) {
            int status = 0;
            while (waitpid(pre, &status, 0) < 0 && errno == EINTR) {}
        }
    }

    char *werr = NULL;
    int ok = wasmtime_kmp_preload_runtime_modules(mods, mod_count, 1, &werr);
    wasmtime_kmp_string_free(werr);

    for (size_t i = 0; i < mod_count; i++) {
        free((void *)mods[i].name);
        free((void *)mods[i].wasm);
    }
    free(mods);
    trim_heap_now();
    return ok;
}

static char *dup_slice(const uint8_t *ptr, size_t len) {
    char *out = (char *)malloc(len + 1);
    if (!out) return NULL;
    if (len > 0) memcpy(out, ptr, len);
    out[len] = '\0';
    return out;
}

static int run_zygote_server(
    int port,
    const char *token,
    const char *runtime_dir,
    const char *process_prefix,
    const char *zygote_name,
    char *argv0,
    size_t argv_span
) {
    wkw_setenv("WASMTIME_KMP_DISABLE_LINKED_CACHE", NULL);
#if defined(__linux__)
    char zbuf[16];
    const char *zname = (zygote_name && zygote_name[0]) ? zygote_name : "wasmtime-zygote";
    snprintf(zbuf, sizeof(zbuf), "%.15s", zname);
    prctl(PR_SET_NAME, zbuf, 0, 0, 0);
#else
    (void)zygote_name;
#endif
    if (!preload_zygote_runtime(runtime_dir)) {
        return 1;
    }

    signal(SIGCHLD, SIG_IGN);

    wkw_sock_t ctrl_fd = connect_loopback(port);
    if (ctrl_fd == WKW_INVALID_SOCK) return 1;
    if (!send_raw_frame(ctrl_fd, WORKER_FRAME_AUTH, 0, (const uint8_t *)token, strlen(token))) {
        wkw_close_sock(ctrl_fd);
        return 1;
    }

    uint8_t hdr[FRAME_HEADER_BYTES];
    while (read_exact(ctrl_fd, hdr, sizeof(hdr))) {
        uint8_t type = hdr[0];
        int32_t req_id = read_i32_be(hdr + 1);
        uint32_t plen = read_u32_be(hdr + 5);
        if (plen > MAX_FRAME_PAYLOAD_BYTES) break;

        uint8_t *payload = NULL;
        if (plen > 0) {
            payload = (uint8_t *)malloc(plen);
            if (!payload) break;
            if (!read_exact(ctrl_fd, payload, plen)) {
                free(payload);
                break;
            }
        }

        if (type == WORKER_FRAME_ZYGOTE_SPAWN) {
            bin_reader_t r = {payload, plen, 0};
            int32_t worker_port = 0;
            const uint8_t *tok_p = NULL, *name_p = NULL, *id_p = NULL;
            size_t tok_l = 0, name_l = 0, id_l = 0;
            if (!br_i32(&r, &worker_port) || worker_port <= 0 ||
                !br_bytes(&r, &tok_p, &tok_l) || tok_l == 0 ||
                !br_bytes(&r, &name_p, &name_l) ||
                !br_bytes(&r, &id_p, &id_l)) {
                const char *msg = "invalid ZYGOTE_SPAWN payload";
                send_raw_frame(ctrl_fd, WORKER_FRAME_ZYGOTE_SPAWN_ERR, req_id, (const uint8_t *)msg, strlen(msg));
                free(payload);
                continue;
            }
            char *w_tok = dup_slice(tok_p, tok_l);
            char *w_name = dup_slice(name_p, name_l);
            char *w_id = dup_slice(id_p, id_l);
            free(payload);
            if (!w_tok || !w_name || !w_id) {
                free(w_tok); free(w_name); free(w_id);
                const char *msg = "out of memory";
                send_raw_frame(ctrl_fd, WORKER_FRAME_ZYGOTE_SPAWN_ERR, req_id, (const uint8_t *)msg, strlen(msg));
                continue;
            }

            pid_t zygote_pid = getpid();
            pid_t child = fork();
            if (child < 0) {
                free(w_tok); free(w_name); free(w_id);
                const char *msg = "fork failed";
                send_raw_frame(ctrl_fd, WORKER_FRAME_ZYGOTE_SPAWN_ERR, req_id, (const uint8_t *)msg, strlen(msg));
                continue;
            }
            if (child == 0) {
                signal(SIGCHLD, SIG_DFL);
#if defined(__linux__)
                prctl(PR_SET_PDEATHSIG, SIGTERM, 0, 0, 0);
                if (getppid() != zygote_pid) _exit(0);
#elif defined(__APPLE__)
                start_parent_watchdog((long)zygote_pid);
#else
                (void)zygote_pid;
#endif
                wkw_close_sock(ctrl_fd);
                set_worker_comm_name(process_prefix, w_name, w_id);
                overwrite_argv_title(argv0, argv_span, process_prefix, w_name, w_id);
                int rc = run_worker_session(worker_port, w_tok, runtime_dir);
                free(w_tok); free(w_name); free(w_id);
                _exit(rc);
            }
            free(w_tok); free(w_name); free(w_id);
            uint8_t pid_buf[8];
            write_i64_be(pid_buf, (int64_t)child);
            send_raw_frame(ctrl_fd, WORKER_FRAME_ZYGOTE_SPAWN_OK, req_id, pid_buf, sizeof(pid_buf));
        } else if (type == WORKER_FRAME_SHUTDOWN) {
            free(payload);
            send_raw_frame(ctrl_fd, WORKER_FRAME_SHUTDOWN_OK, req_id, NULL, 0);
            break;
        } else {
            free(payload);
        }
    }

    wkw_close_sock(ctrl_fd);
    return 0;
}
#endif

int main(int argc, char **argv) {
#if defined(_WIN32)
    WSADATA wsa;
    if (WSAStartup(MAKEWORD(2, 2), &wsa) != 0) return 1;
#else
#if defined(__linux__) && defined(__GLIBC__)
    mallopt(M_ARENA_MAX, 2);
    mallopt(M_MMAP_THRESHOLD, 128 * 1024);
    mallopt(M_TRIM_THRESHOLD, 128 * 1024);
#endif
    signal(SIGPIPE, SIG_IGN);
#endif

    size_t argv_span = 0;
    if (argc > 0 && argv[0]) {
        const char *end = argv[argc - 1] + strlen(argv[argc - 1]) + 1;
        if (end > argv[0] && (size_t)(end - argv[0]) < 65536) {
            argv_span = (size_t)(end - argv[0]);
        }
    }
    (void)argv_span;

    int is_zygote = 0;
    int port = 0;
    char *owned_token = NULL;
    long parent_pid = 0;
    const char *ext_name = "";
    const char *ext_id = "";
    const char *runtime_dir = "";
    const char *process_prefix = "wasmtime-";
    const char *zygote_name = "";

    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--wasm-worker") == 0) continue;
        if (strcmp(argv[i], "--zygote") == 0) { is_zygote = 1; continue; }
        if (i + 1 >= argc) break;
        const char *k = argv[i];
        char *v = argv[++i];
        if (strcmp(k, "--port") == 0) port = atoi(v);
        else if (strcmp(k, "--token") == 0) {
            free(owned_token);
            owned_token = wkw_strdup(v);
            memset(v, 0, strlen(v));
        }
        else if (strcmp(k, "--parent-pid") == 0) parent_pid = atol(v);
        else if (strcmp(k, "--name") == 0) ext_name = v;
        else if (strcmp(k, "--id") == 0) ext_id = v;
        else if (strcmp(k, "--runtime-dir") == 0) runtime_dir = v;
        else if (strcmp(k, "--process-prefix") == 0) process_prefix = v;
        else if (strcmp(k, "--zygote-name") == 0) zygote_name = v;
    }

    if (port <= 0 || !owned_token || !owned_token[0]) {
        free(owned_token);
        return 2;
    }

#if defined(__linux__)
    prctl(PR_SET_PDEATHSIG, SIGTERM, 0, 0, 0);
    if (parent_pid > 0 && (long)getppid() != parent_pid) {
        free(owned_token);
        return 0;
    }
#elif defined(__APPLE__) || defined(_WIN32)
    start_parent_watchdog(parent_pid);
#endif

    if (is_zygote) {
#if !defined(__linux__)
        (void)zygote_name;
        free(owned_token);
#if defined(_WIN32)
        WSACleanup();
#endif
        return 3;
#else
        char *owned_runtime_dir = wkw_strdup(runtime_dir);
        char *owned_prefix = wkw_strdup(process_prefix);
        char *owned_zygote_name = wkw_strdup(zygote_name);
        if (!owned_runtime_dir || !owned_prefix || !owned_zygote_name) {
            free(owned_runtime_dir);
            free(owned_prefix);
            free(owned_zygote_name);
            free(owned_token);
            return 1;
        }
        int rc = run_zygote_server(
            port,
            owned_token,
            owned_runtime_dir,
            owned_prefix,
            owned_zygote_name,
            argc > 0 ? argv[0] : NULL,
            argv_span
        );
        free(owned_runtime_dir);
        free(owned_prefix);
        free(owned_zygote_name);
        free(owned_token);
        return rc;
#endif
    }

    wkw_setenv("WASMTIME_KMP_DISABLE_LINKED_CACHE", "1");
    set_worker_comm_name(process_prefix, ext_name, ext_id);
    int rc = run_worker_session(port, owned_token, runtime_dir);
    free(owned_token);
#if defined(_WIN32)
    WSACleanup();
#endif
    return rc;
}
