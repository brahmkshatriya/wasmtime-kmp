#include "wasmtime_kmp_internal.h"

void wkmp_http_handler_dispose_value(const wasmtime_kmp_http_handler_t *handler) {
    if (handler != NULL && handler->dispose != NULL) {
        handler->dispose(handler->user_data);
    }
}

void wkmp_host_imports_dispose_value(const wasmtime_kmp_host_imports_t *imports) {
    if (imports != NULL && imports->dispose != NULL) {
        imports->dispose(imports->user_data);
    }
}

static void http_free_response_buffer(
    wasmtime_kmp_instance_t *instance,
    uint8_t *buffer,
    size_t size
) {
    if (buffer == NULL) return;
    if (instance->http_handler.free_buffer != NULL) {
        instance->http_handler.free_buffer(instance->http_handler.user_data, buffer, size);
    } else {
        free(buffer);
    }
}

void wkmp_http_request_reset(wasmtime_kmp_instance_t *instance) {
    wasmtime_kmp_http_request_t *request = &instance->http_request;
    free(request->request_metadata);
    free(request->request_body);
    http_free_response_buffer(instance, request->response_metadata, request->response_metadata_len);
    http_free_response_buffer(instance, request->response_body, request->response_body_len);
    memset(request, 0, sizeof(*request));
}

static void host_result_i32(wasmtime_val_t *results, int32_t value) {
    results[0].kind = WASMTIME_I32;
    results[0].of.i32 = value;
}

static int http_caller_memory_range(
    wasmtime_caller_t *caller,
    int32_t pointer,
    int32_t length,
    uint8_t **out
) {
    if (caller == NULL || pointer < 0 || length < 0) return 0;
    wasmtime_extern_t item;
    if (!wasmtime_caller_export_get(caller, "memory", 6, &item)
        || item.kind != WASMTIME_EXTERN_MEMORY) {
        return 0;
    }
    wasmtime_context_t *context = wasmtime_caller_context(caller);
    uint8_t *data = wasmtime_memory_data(context, &item.of.memory);
    size_t size = wasmtime_memory_data_size(context, &item.of.memory);
    if (data == NULL || (uint64_t) (uint32_t) pointer + (uint32_t) length > size) return 0;
    *out = data + (uint32_t) pointer;
    return 1;
}

static int http_request_is_valid(wasmtime_kmp_instance_t *instance, int32_t handle) {
    return instance != NULL && handle == 1 && instance->http_request.active;
}

static wasm_trap_t *http_request_create_callback(
    void *env, wasmtime_caller_t *caller, const wasmtime_val_t *args, size_t nargs,
    wasmtime_val_t *results, size_t nresults
) {
    (void) caller; (void) nargs; (void) nresults;
    wasmtime_kmp_instance_t *instance = env;
    int32_t metadata_len = args[0].of.i32;
    int32_t body_len = args[1].of.i32;
    if (instance == NULL || instance->http_handler.execute_start == NULL || instance->http_request.active
        || metadata_len <= 0 || metadata_len > 65536 || body_len < 0
        || (instance->max_host_call_bytes > 0 && (size_t) body_len > instance->max_host_call_bytes)) {
        host_result_i32(results, -1);
        return NULL;
    }

    uint8_t *metadata = calloc((size_t) metadata_len, 1);
    uint8_t *body = body_len == 0 ? NULL : calloc((size_t) body_len, 1);
    if (metadata == NULL || (body_len > 0 && body == NULL)) {
        free(metadata); free(body);
        host_result_i32(results, -1);
        return NULL;
    }

    instance->http_request.active = 1;
    instance->http_request.request_metadata = metadata;
    instance->http_request.request_metadata_len = (size_t) metadata_len;
    instance->http_request.request_body = body;
    instance->http_request.request_body_len = (size_t) body_len;
    host_result_i32(results, 1);
    return NULL;
}

static wasm_trap_t *http_request_metadata_byte_callback(
    void *env, wasmtime_caller_t *caller, const wasmtime_val_t *args, size_t nargs,
    wasmtime_val_t *results, size_t nresults
) {
    (void) caller; (void) nargs; (void) nresults;
    wasmtime_kmp_instance_t *instance = env;
    int32_t handle = args[0].of.i32, index = args[1].of.i32, value = args[2].of.i32;
    if (!http_request_is_valid(instance, handle) || index < 0
        || (size_t) index >= instance->http_request.request_metadata_len || value < 0 || value > 255) {
        host_result_i32(results, -1); return NULL;
    }
    instance->http_request.request_metadata[index] = (uint8_t) value;
    host_result_i32(results, 0);
    return NULL;
}

static wasm_trap_t *http_request_body_byte_callback(
    void *env, wasmtime_caller_t *caller, const wasmtime_val_t *args, size_t nargs,
    wasmtime_val_t *results, size_t nresults
) {
    (void) caller; (void) nargs; (void) nresults;
    wasmtime_kmp_instance_t *instance = env;
    int32_t handle = args[0].of.i32, index = args[1].of.i32, value = args[2].of.i32;
    if (!http_request_is_valid(instance, handle) || index < 0
        || (size_t) index >= instance->http_request.request_body_len || value < 0 || value > 255) {
        host_result_i32(results, -1); return NULL;
    }
    instance->http_request.request_body[index] = (uint8_t) value;
    host_result_i32(results, 0);
    return NULL;
}

static wasm_trap_t *http_request_metadata_copy_callback(
    void *env, wasmtime_caller_t *caller, const wasmtime_val_t *args, size_t nargs,
    wasmtime_val_t *results, size_t nresults
) {
    (void) nargs; (void) nresults;
    wasmtime_kmp_instance_t *instance = env;
    int32_t handle = args[0].of.i32, pointer = args[1].of.i32, length = args[2].of.i32;
    uint8_t *source = NULL;
    if (!http_request_is_valid(instance, handle) || length < 0
        || (size_t) length != instance->http_request.request_metadata_len
        || (length > 0 && !http_caller_memory_range(caller, pointer, length, &source))) {
        host_result_i32(results, -1); return NULL;
    }
    if (length > 0) memcpy(instance->http_request.request_metadata, source, (size_t) length);
    host_result_i32(results, 0);
    return NULL;
}

static wasm_trap_t *http_request_body_copy_callback(
    void *env, wasmtime_caller_t *caller, const wasmtime_val_t *args, size_t nargs,
    wasmtime_val_t *results, size_t nresults
) {
    (void) nargs; (void) nresults;
    wasmtime_kmp_instance_t *instance = env;
    int32_t handle = args[0].of.i32, pointer = args[1].of.i32, length = args[2].of.i32;
    uint8_t *source = NULL;
    if (!http_request_is_valid(instance, handle) || length < 0
        || (size_t) length != instance->http_request.request_body_len
        || (length > 0 && !http_caller_memory_range(caller, pointer, length, &source))) {
        host_result_i32(results, -1); return NULL;
    }
    if (length > 0) memcpy(instance->http_request.request_body, source, (size_t) length);
    host_result_i32(results, 0);
    return NULL;
}

typedef struct wasmtime_kmp_http_async_call {
    wasmtime_kmp_instance_t *instance;
    void *operation;
    wasmtime_val_t *results;
} wasmtime_kmp_http_async_call_t;

static void http_async_call_finish(
    wasmtime_kmp_http_async_call_t *call,
    int status
) {
    if (call == NULL || call->results == NULL) return;
    host_result_i32(call->results, status == 1 ? 0 : -1);
}

static bool http_request_execute_continuation(void *env) {
    wasmtime_kmp_http_async_call_t *call = env;
    if (call == NULL || call->instance == NULL || call->operation == NULL) return true;

    wasmtime_kmp_instance_t *instance = call->instance;
    wasmtime_kmp_http_request_t *request = &instance->http_request;
    int status = instance->http_handler.execute_poll(
        instance->http_handler.user_data,
        call->operation,
        &request->response_metadata,
        &request->response_metadata_len,
        &request->response_body,
        &request->response_body_len
    );
    if (status == 0) return false;

    if (status != 1 || request->response_metadata == NULL || request->response_metadata_len == 0
        || request->response_metadata_len > 65536
        || (request->response_body_len > 0 && request->response_body == NULL)
        || (instance->max_http_response_bytes > 0
            && request->response_body_len > instance->max_http_response_bytes)) {
        http_free_response_buffer(instance, request->response_metadata, request->response_metadata_len);
        http_free_response_buffer(instance, request->response_body, request->response_body_len);
        request->response_metadata = NULL; request->response_metadata_len = 0;
        request->response_body = NULL; request->response_body_len = 0;
        http_async_call_finish(call, -1);
        return true;
    }

    http_async_call_finish(call, 1);
    return true;
}

static void http_request_execute_continuation_dispose(void *env) {
    wasmtime_kmp_http_async_call_t *call = env;
    if (call == NULL) return;
    if (call->instance != NULL && call->operation != NULL
        && call->instance->http_handler.execute_dispose != NULL) {
        call->instance->http_handler.execute_dispose(
            call->instance->http_handler.user_data,
            call->operation
        );
    }
    free(call);
}

static void http_request_execute_async_callback(
    void *env,
    wasmtime_caller_t *caller,
    const wasmtime_val_t *args,
    size_t nargs,
    wasmtime_val_t *results,
    size_t nresults,
    wasm_trap_t **trap_ret,
    wasmtime_async_continuation_t *continuation_ret
) {
    (void) caller; (void) nargs; (void) nresults; (void) trap_ret;
    wasmtime_kmp_instance_t *instance = env;
    int32_t handle = args[0].of.i32;

    wasmtime_kmp_http_async_call_t *call = calloc(1, sizeof(*call));
    if (call == NULL) {
        host_result_i32(results, -1);
        continuation_ret->callback = http_request_execute_continuation;
        continuation_ret->env = NULL;
        continuation_ret->finalizer = NULL;
        return;
    }
    call->instance = instance;
    call->results = results;

    if (!http_request_is_valid(instance, handle)
        || instance->http_handler.execute_start == NULL
        || instance->http_handler.execute_poll == NULL) {
        host_result_i32(results, -1);
        continuation_ret->callback = http_request_execute_continuation;
        continuation_ret->env = call;
        continuation_ret->finalizer = http_request_execute_continuation_dispose;
        return;
    }

    wasmtime_kmp_http_request_t *request = &instance->http_request;
    http_free_response_buffer(instance, request->response_metadata, request->response_metadata_len);
    http_free_response_buffer(instance, request->response_body, request->response_body_len);
    request->response_metadata = NULL; request->response_metadata_len = 0;
    request->response_body = NULL; request->response_body_len = 0;

    call->operation = instance->http_handler.execute_start(
        instance->http_handler.user_data,
        request->request_metadata,
        request->request_metadata_len,
        request->request_body,
        request->request_body_len
    );
    if (call->operation == NULL) {
        host_result_i32(results, -1);
    }

    continuation_ret->callback = http_request_execute_continuation;
    continuation_ret->env = call;
    continuation_ret->finalizer = http_request_execute_continuation_dispose;
}

static wasm_trap_t *http_response_metadata_length_callback(
    void *env, wasmtime_caller_t *caller, const wasmtime_val_t *args, size_t nargs,
    wasmtime_val_t *results, size_t nresults
) {
    (void) caller; (void) nargs; (void) nresults;
    wasmtime_kmp_instance_t *instance = env; int32_t handle = args[0].of.i32;
    if (!http_request_is_valid(instance, handle) || instance->http_request.response_metadata_len > INT32_MAX) {
        host_result_i32(results, -1); return NULL;
    }
    host_result_i32(results, (int32_t) instance->http_request.response_metadata_len); return NULL;
}

static wasm_trap_t *http_response_metadata_byte_callback(
    void *env, wasmtime_caller_t *caller, const wasmtime_val_t *args, size_t nargs,
    wasmtime_val_t *results, size_t nresults
) {
    (void) caller; (void) nargs; (void) nresults;
    wasmtime_kmp_instance_t *instance = env; int32_t handle = args[0].of.i32, index = args[1].of.i32;
    if (!http_request_is_valid(instance, handle) || index < 0
        || (size_t) index >= instance->http_request.response_metadata_len) {
        host_result_i32(results, -1); return NULL;
    }
    host_result_i32(results, instance->http_request.response_metadata[index]); return NULL;
}

static wasm_trap_t *http_response_body_length_callback(
    void *env, wasmtime_caller_t *caller, const wasmtime_val_t *args, size_t nargs,
    wasmtime_val_t *results, size_t nresults
) {
    (void) caller; (void) nargs; (void) nresults;
    wasmtime_kmp_instance_t *instance = env; int32_t handle = args[0].of.i32;
    if (!http_request_is_valid(instance, handle) || instance->http_request.response_body_len > INT32_MAX) {
        host_result_i32(results, -1); return NULL;
    }
    host_result_i32(results, (int32_t) instance->http_request.response_body_len); return NULL;
}

static wasm_trap_t *http_response_body_byte_callback(
    void *env, wasmtime_caller_t *caller, const wasmtime_val_t *args, size_t nargs,
    wasmtime_val_t *results, size_t nresults
) {
    (void) caller; (void) nargs; (void) nresults;
    wasmtime_kmp_instance_t *instance = env; int32_t handle = args[0].of.i32, index = args[1].of.i32;
    if (!http_request_is_valid(instance, handle) || index < 0
        || (size_t) index >= instance->http_request.response_body_len) {
        host_result_i32(results, -1); return NULL;
    }
    host_result_i32(results, instance->http_request.response_body[index]); return NULL;
}

static wasm_trap_t *http_response_metadata_copy_callback(
    void *env, wasmtime_caller_t *caller, const wasmtime_val_t *args, size_t nargs,
    wasmtime_val_t *results, size_t nresults
) {
    (void) nargs; (void) nresults;
    wasmtime_kmp_instance_t *instance = env;
    int32_t handle = args[0].of.i32, pointer = args[1].of.i32, length = args[2].of.i32;
    uint8_t *target = NULL;
    if (!http_request_is_valid(instance, handle) || length < 0
        || (size_t) length != instance->http_request.response_metadata_len
        || (length > 0 && !http_caller_memory_range(caller, pointer, length, &target))) {
        host_result_i32(results, -1); return NULL;
    }
    if (length > 0) memcpy(target, instance->http_request.response_metadata, (size_t) length);
    host_result_i32(results, 0);
    return NULL;
}

static wasm_trap_t *http_response_body_copy_callback(
    void *env, wasmtime_caller_t *caller, const wasmtime_val_t *args, size_t nargs,
    wasmtime_val_t *results, size_t nresults
) {
    (void) nargs; (void) nresults;
    wasmtime_kmp_instance_t *instance = env;
    int32_t handle = args[0].of.i32, pointer = args[1].of.i32, length = args[2].of.i32;
    uint8_t *target = NULL;
    if (!http_request_is_valid(instance, handle) || length < 0
        || (size_t) length != instance->http_request.response_body_len
        || (length > 0 && !http_caller_memory_range(caller, pointer, length, &target))) {
        host_result_i32(results, -1); return NULL;
    }
    if (length > 0) memcpy(target, instance->http_request.response_body, (size_t) length);
    host_result_i32(results, 0);
    return NULL;
}

static wasm_trap_t *http_request_close_callback(
    void *env, wasmtime_caller_t *caller, const wasmtime_val_t *args, size_t nargs,
    wasmtime_val_t *results, size_t nresults
) {
    (void) caller; (void) nargs; (void) nresults;
    wasmtime_kmp_instance_t *instance = env; int32_t handle = args[0].of.i32;
    if (!http_request_is_valid(instance, handle)) { host_result_i32(results, -1); return NULL; }
    wkmp_http_request_reset(instance); host_result_i32(results, 0); return NULL;
}

static wasmtime_error_t *define_http_import(
    wasmtime_linker_t *linker, wasmtime_kmp_instance_t *instance, const char *name,
    int params, wasmtime_func_callback_t callback
) {
    wasm_functype_t *type = NULL;
    if (params == 1) type = wasm_functype_new_1_1(wasm_valtype_new_i32(), wasm_valtype_new_i32());
    else if (params == 2) type = wasm_functype_new_2_1(wasm_valtype_new_i32(), wasm_valtype_new_i32(), wasm_valtype_new_i32());
    else if (params == 3) type = wasm_functype_new_3_1(wasm_valtype_new_i32(), wasm_valtype_new_i32(), wasm_valtype_new_i32(), wasm_valtype_new_i32());
    if (type == NULL) return NULL;
    wasmtime_error_t *error = wasmtime_linker_define_func(
        linker, "ktor_wasi", strlen("ktor_wasi"), name, strlen(name), type, callback, instance, NULL
    );
    wasm_functype_delete(type); return error;
}


static wasmtime_error_t *define_http_async_import(
    wasmtime_linker_t *linker,
    wasmtime_kmp_instance_t *instance,
    const char *name,
    int params,
    wasmtime_func_async_callback_t callback
) {
    wasm_functype_t *type = NULL;
    if (params == 1) type = wasm_functype_new_1_1(wasm_valtype_new_i32(), wasm_valtype_new_i32());
    else if (params == 2) type = wasm_functype_new_2_1(wasm_valtype_new_i32(), wasm_valtype_new_i32(), wasm_valtype_new_i32());
    else if (params == 3) type = wasm_functype_new_3_1(wasm_valtype_new_i32(), wasm_valtype_new_i32(), wasm_valtype_new_i32(), wasm_valtype_new_i32());
    if (type == NULL) return NULL;
    wasmtime_error_t *error = wasmtime_linker_define_async_func(
        linker, "ktor_wasi", strlen("ktor_wasi"), name, strlen(name), type, callback, instance, NULL
    );
    wasm_functype_delete(type);
    return error;
}

wasmtime_error_t *wkmp_define_http_imports(wasmtime_linker_t *linker, wasmtime_kmp_instance_t *instance) {
    if (instance->http_handler.execute_start == NULL) return NULL;
    if (instance->http_handler.execute_poll == NULL || instance->http_handler.execute_dispose == NULL) {
        return NULL;
    }
    wasmtime_error_t *error = define_http_import(linker, instance, "request_create", 2, http_request_create_callback);
    if (error != NULL) return error;
    error = define_http_import(linker, instance, "request_metadata_byte", 3, http_request_metadata_byte_callback);
    if (error != NULL) return error;
    error = define_http_import(linker, instance, "request_body_byte", 3, http_request_body_byte_callback);
    if (error != NULL) return error;
    error = define_http_import(linker, instance, "request_metadata_copy", 3, http_request_metadata_copy_callback);
    if (error != NULL) return error;
    error = define_http_import(linker, instance, "request_body_copy", 3, http_request_body_copy_callback);
    if (error != NULL) return error;
    error = define_http_async_import(linker, instance, "request_execute", 1, http_request_execute_async_callback);
    if (error != NULL) return error;
    error = define_http_import(linker, instance, "response_metadata_length", 1, http_response_metadata_length_callback);
    if (error != NULL) return error;
    error = define_http_import(linker, instance, "response_metadata_byte", 2, http_response_metadata_byte_callback);
    if (error != NULL) return error;
    error = define_http_import(linker, instance, "response_body_length", 1, http_response_body_length_callback);
    if (error != NULL) return error;
    error = define_http_import(linker, instance, "response_body_byte", 2, http_response_body_byte_callback);
    if (error != NULL) return error;
    error = define_http_import(linker, instance, "response_metadata_copy", 3, http_response_metadata_copy_callback);
    if (error != NULL) return error;
    error = define_http_import(linker, instance, "response_body_copy", 3, http_response_body_copy_callback);
    if (error != NULL) return error;
    return define_http_import(linker, instance, "request_close", 1, http_request_close_callback);
}

