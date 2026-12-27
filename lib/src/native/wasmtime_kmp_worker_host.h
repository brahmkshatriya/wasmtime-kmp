#ifndef WASMTIME_KMP_WORKER_HOST_H
#define WASMTIME_KMP_WORKER_HOST_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct wasmtime_kmp_ipc_server wasmtime_kmp_ipc_server_t;
typedef struct wasmtime_kmp_ipc_conn wasmtime_kmp_ipc_conn_t;

int wasmtime_kmp_worker_supports_zygote(void);
int wasmtime_kmp_worker_default_cache_dir(char *out_buf, size_t out_cap);
int wasmtime_kmp_worker_sibling_path(const char *sibling_name, char *out_buf, size_t out_cap);
int wasmtime_kmp_worker_materialize(
    const char *cache_dir_override,
    char *out_path,
    size_t out_cap,
    char *err_buf,
    size_t err_cap
);
int wasmtime_kmp_worker_mkdirs(const char *dir_path);
int wasmtime_kmp_worker_write_file_atomic(
    const char *path,
    const uint8_t *data,
    size_t len,
    int executable
);
int wasmtime_kmp_worker_file_readable(const char *path);

wasmtime_kmp_ipc_server_t *wasmtime_kmp_ipc_server_create(int32_t *port_out);
wasmtime_kmp_ipc_conn_t *wasmtime_kmp_ipc_server_accept(
    wasmtime_kmp_ipc_server_t *server,
    int32_t timeout_ms
);
void wasmtime_kmp_ipc_server_close(wasmtime_kmp_ipc_server_t *server);

int wasmtime_kmp_ipc_send_frame(
    wasmtime_kmp_ipc_conn_t *conn,
    uint8_t frame_type,
    int32_t req_id,
    const uint8_t *payload,
    size_t payload_len
);

/* Returns 1 on frame, 0 on timeout, -1 on EOF/error. */
int wasmtime_kmp_ipc_recv_frame(
    wasmtime_kmp_ipc_conn_t *conn,
    int32_t timeout_ms,
    uint8_t *type_out,
    int32_t *req_id_out,
    uint8_t **payload_out,
    size_t *len_out
);

void wasmtime_kmp_ipc_conn_shutdown(wasmtime_kmp_ipc_conn_t *conn);
void wasmtime_kmp_ipc_conn_close(wasmtime_kmp_ipc_conn_t *conn);

int64_t wasmtime_kmp_proc_spawn(
    const char *exe_path,
    const char *display_argv0,
    const char *const *args,
    int32_t arg_count
);
int wasmtime_kmp_proc_is_alive(int64_t pid);
void wasmtime_kmp_proc_terminate(int64_t pid, int force);
int64_t wasmtime_kmp_proc_current_pid(void);

int wasmtime_kmp_random_hex(char *out_buf, size_t byte_count);
void wasmtime_kmp_worker_free(void *ptr);

#ifdef __cplusplus
}
#endif

#endif
