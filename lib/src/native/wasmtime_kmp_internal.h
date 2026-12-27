#ifndef WASMTIME_KMP_INTERNAL_H
#define WASMTIME_KMP_INTERNAL_H

#ifndef _XOPEN_SOURCE
#define _XOPEN_SOURCE 700
#endif
#ifndef _POSIX_C_SOURCE
#define _POSIX_C_SOURCE 200809L
#endif

#include "wasmtime_kmp.h"
#include "wasi_lite.h"

#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include <sched.h>
#include <errno.h>
#include <fcntl.h>
#include <dirent.h>
#include <sys/stat.h>
#include <time.h>
#include <sys/types.h>
#include <unistd.h>
#include <stdatomic.h>
#include <limits.h>
#include <pthread.h>
#if defined(__GLIBC__)
#include <malloc.h>
#endif

#include "windows_compat.h"

#include <wasmtime.h>
#include <wasmtime/async.h>

#define WKMP_LINKED_MODULE_CACHE_MAX 64

typedef struct wkmp_cached_linked_module {
    char hash[65];
    wasmtime_module_t *module;
} wkmp_cached_linked_module_t;

typedef struct wkmp_shared_engine {
    unsigned refs;
    int epoch_interruption_enabled;
    wasm_engine_t *engine;
    pthread_mutex_t epoch_mutex;
    pthread_cond_t epoch_cond;
    pthread_t epoch_thread;
    int epoch_sync_initialized;
    int epoch_thread_started;
    int epoch_stop;
    unsigned timed_instances;
    pthread_mutex_t cache_mutex;
    int cache_mutex_initialized;
    wkmp_cached_linked_module_t linked_cache[WKMP_LINKED_MODULE_CACHE_MAX];
    size_t linked_cache_count;
} wkmp_shared_engine_t;

struct wasmtime_kmp_module {
    atomic_uint refs;
    atomic_int closing;
    wkmp_shared_engine_t *shared_engine;
    wasmtime_module_t *module;
    char *cache_dir;
    int has_imports;
    int epoch_interruption_enabled;
};

typedef struct wasmtime_kmp_http_request {
    int active;
    uint8_t *request_metadata;
    size_t request_metadata_len;
    uint8_t *request_body;
    size_t request_body_len;
    uint8_t *response_metadata;
    size_t response_metadata_len;
    uint8_t *response_body;
    size_t response_body_len;
} wasmtime_kmp_http_request_t;

typedef struct wasmtime_kmp_host_function_env {
    wasmtime_kmp_host_imports_t *imports;
    size_t function_index;
    int32_t *result_kinds;
    size_t result_count;
} wasmtime_kmp_host_function_env_t;

struct wasmtime_kmp_instance {
    atomic_uint refs;
    atomic_int closing;
    atomic_int busy;
    wasmtime_store_t *store;
    wasmtime_linker_t *linker;
    wasmtime_instance_t instance;
    wasmtime_memory_t kotlin_memory;
    int has_kotlin_memory;
    uint32_t completed_calls;
    wasmtime_instance_t *linked_instances;
    size_t linked_instance_count;
    size_t linked_instance_capacity;
    wasmtime_kmp_module_t *module_owner;
    uint64_t max_execution_millis;
    int ticker_enabled;
    atomic_int deadline_pause_lock;
    int deadline_pause_depth;
    uint64_t deadline_pause_started_ns;
    uint64_t deadline_paused_total_ns;
    wasmtime_kmp_http_handler_t http_handler;
    wasmtime_kmp_host_imports_t host_imports;
    wasmtime_kmp_host_function_env_t **host_function_envs;
    size_t host_function_env_count;
    wasmtime_kmp_http_request_t http_request;
    wasmtime_kmp_wasi_lite_t *wasi;
    size_t max_host_call_bytes;
    size_t max_http_response_bytes;
    int has_async_http;
};

struct wasmtime_kmp_caller {
    wasmtime_caller_t *value;
};

struct wasmtime_kmp_func {
    atomic_uint refs;
    atomic_int closed;
    wasmtime_kmp_instance_t *instance;
    wasmtime_func_t function;
    int32_t *parameter_kinds;
    size_t parameter_count;
    int32_t *result_kinds;
    size_t result_count;
};

struct wasmtime_kmp_func_i32_2 {
    atomic_uint refs;
    atomic_int closed;
    wasmtime_kmp_instance_t *instance;
    wasmtime_func_t function;
};

struct wasmtime_kmp_func_i32_2_future {
    wasmtime_kmp_func_i32_2_t *function;
    wasmtime_kmp_instance_t *instance;
    uint64_t deadline_ns;
    uint64_t start_paused_total_ns;
    uint64_t applied_paused_ns;
    int epoch_unlimited;
    wasmtime_call_future_t *future;
    wasmtime_val_t args[2];
    wasmtime_val_t result;
    wasm_trap_t *trap;
    wasmtime_error_t *error;
    int completed;
};


/* Runtime utilities and refcounting (wasmtime_kmp_runtime.c) */
char *wkmp_copy_cstr(const char *data);
void wkmp_run_gc(wasmtime_context_t *context);
char *wkmp_error_message(wasmtime_error_t *error);
char *wkmp_trap_message(wasm_trap_t *trap);
void wkmp_set_error(char **error_out, char *message);
int wkmp_atomic_ref_try_retain(atomic_uint *refs);
int wasmtime_kmp_instance_try_retain(wasmtime_kmp_instance_t *instance);
int wasmtime_kmp_instance_enter(wasmtime_kmp_instance_t *instance, char **error_out);
void wasmtime_kmp_instance_leave(wasmtime_kmp_instance_t *instance);
int wasmtime_kmp_instance_enter_borrowed(wasmtime_kmp_instance_t *instance, char **error_out);
void wasmtime_kmp_instance_leave_borrowed(wasmtime_kmp_instance_t *instance);
int wasmtime_kmp_function_try_retain(wasmtime_kmp_func_i32_2_t *function);
void wasmtime_kmp_instance_release(wasmtime_kmp_instance_t *instance);
void wasmtime_kmp_module_release(wasmtime_kmp_module_t *module);
void wkmp_trim_heap(void);

/* Host imports & Wasm value marshaling (wasmtime_kmp_host_imports.c) */
int wkmp_function_type_matches(
    const wasm_functype_t *type,
    const int32_t *parameter_kinds,
    size_t parameter_count,
    const int32_t *result_kinds,
    size_t result_count
);
int wkmp_value_from_wasmtime(const wasmtime_val_t *source, wasmtime_kmp_value_t *target);
int wkmp_value_to_wasmtime(
    const wasmtime_kmp_value_t *source,
    int32_t expected_kind,
    wasmtime_val_t *target
);
void wkmp_host_function_env_delete(wasmtime_kmp_host_function_env_t *env);
wasmtime_error_t *wkmp_define_custom_host_imports(
    wasmtime_linker_t *linker,
    wasmtime_kmp_instance_t *instance,
    const wasmtime_kmp_host_function_t *functions,
    size_t function_count
);

/* SHA-256 hashing (wasmtime_kmp_sha256.c) */
void wkmp_sha256_hex(const uint8_t *data, size_t size, char out[65]);

/* Epoch interruption & deadlines (wasmtime_kmp_epoch.c) */
int wasmtime_kmp_module_try_retain(wasmtime_kmp_module_t *module);
int wasmtime_kmp_module_enable_ticker(wasmtime_kmp_module_t *module);
void wasmtime_kmp_module_disable_ticker(wasmtime_kmp_module_t *module);
uint64_t wkmp_monotonic_now_ns(void);
uint64_t wkmp_execution_deadline_ns(uint64_t millis);
int wkmp_execution_deadline_expired(uint64_t deadline_ns);
uint64_t wkmp_instance_paused_ns_now(wasmtime_kmp_instance_t *instance, int *is_paused_out);
void wkmp_set_execution_deadline_unlimited(wasmtime_kmp_instance_t *instance);
void wkmp_set_execution_deadline_millis(wasmtime_kmp_instance_t *instance, uint64_t millis);
void wkmp_reset_execution_deadline(wasmtime_kmp_instance_t *instance);

/* Disk module cache & LRU pruning (wasmtime_kmp_cache.c) */
int wkmp_ensure_directory_tree(const char *path);
void wkmp_set_platform_cache_root(const char *path);
char *wkmp_default_module_cache_dir(void);
int wkmp_paths_overlap(const char *left, const char *right);
void wkmp_module_cache_prune(const char *cache_dir);
int wkmp_module_cache_exists(
    const char *cache_dir,
    const uint8_t *wasm,
    size_t wasm_len,
    int epoch_interruption_enabled
);
wasmtime_error_t *wkmp_module_load_or_compile(
    wasm_engine_t *engine,
    const uint8_t *wasm,
    size_t wasm_len,
    const char *cache_dir,
    int epoch_interruption_enabled,
    int prune_after_write,
    int *wrote_cache_out,
    wasmtime_module_t **out
);

/* HTTP continuation state machine & ktor_wasi host imports (wasmtime_kmp_http.c) */
void wkmp_http_handler_dispose_value(const wasmtime_kmp_http_handler_t *handler);
void wkmp_host_imports_dispose_value(const wasmtime_kmp_host_imports_t *imports);
void wkmp_http_request_reset(wasmtime_kmp_instance_t *instance);
wasmtime_error_t *wkmp_define_http_imports(
    wasmtime_linker_t *linker,
    wasmtime_kmp_instance_t *instance
);

/* Function invocation & exported memory helpers (wasmtime_kmp_calls.c) */
void wasmtime_kmp_function_release(wasmtime_kmp_func_i32_2_t *function);
void wasmtime_kmp_generic_function_release(wasmtime_kmp_func_t *function);
int wkmp_instance_export_memory(
    wasmtime_kmp_instance_t *instance,
    const char *export_name,
    wasmtime_context_t **context_out,
    wasmtime_memory_t *memory_out,
    char **error_out
);
int wkmp_memory_range(
    wasmtime_context_t *context,
    wasmtime_memory_t *memory,
    size_t offset,
    size_t length,
    uint8_t **data_out,
    char **error_out
);

#endif
