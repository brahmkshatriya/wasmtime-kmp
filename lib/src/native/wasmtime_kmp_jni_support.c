#include "wasmtime_kmp_jni_internal.h"

#if defined(__ANDROID__) || defined(WASMTIME_KMP_JNI)

typedef struct wasmtime_kmp_jni_http_state {
    JavaVM *vm;
    jobject bridge;
    atomic_int refs;
} wasmtime_kmp_jni_http_state_t;

static int jni_get_env(JavaVM *vm, JNIEnv **env_out, int *attached_out) {
    *attached_out = 0;
    if ((*vm)->GetEnv(vm, (void **) env_out, JNI_VERSION_1_6) == JNI_OK) return 1;
#ifdef __ANDROID__
    if ((*vm)->AttachCurrentThread(vm, env_out, NULL) != JNI_OK) return 0;
#else
    if ((*vm)->AttachCurrentThread(vm, (void **) env_out, NULL) != JNI_OK) return 0;
#endif
    *attached_out = 1;
    return 1;
}

typedef struct wasmtime_kmp_jni_http_operation {
    wasmtime_kmp_jni_http_state_t *state;
    uint8_t *request_metadata;
    size_t request_metadata_len;
    uint8_t *request_body;
    size_t request_body_len;
    uint8_t *response_metadata;
    size_t response_metadata_len;
    uint8_t *response_body;
    size_t response_body_len;
    atomic_int status;
    atomic_int cancelled;
    atomic_int refs;
} wasmtime_kmp_jni_http_operation_t;

static void jni_http_state_release(wasmtime_kmp_jni_http_state_t *state);

static void jni_http_operation_release(wasmtime_kmp_jni_http_operation_t *operation) {
    if (operation == NULL) return;
    if (atomic_fetch_sub_explicit(&operation->refs, 1, memory_order_acq_rel) != 1) return;
    free(operation->request_metadata);
    free(operation->request_body);
    free(operation->response_metadata);
    free(operation->response_body);
    free(operation);
}

static int jni_copy_response(
    JNIEnv *env,
    jobject response,
    wasmtime_kmp_jni_http_operation_t *operation
) {
    jclass response_class = NULL;
    jbyteArray metadata_array = NULL;
    jbyteArray body_array = NULL;
    uint8_t *metadata_copy = NULL;
    uint8_t *body_copy = NULL;
    int ok = 0;

    response_class = (*env)->GetObjectClass(env, response);
    if (response_class == NULL) goto done;
    jmethodID get_metadata = (*env)->GetMethodID(env, response_class, "getMetadata", "()[B");
    jmethodID get_body = (*env)->GetMethodID(env, response_class, "getBody", "()[B");
    if (get_metadata == NULL || get_body == NULL) goto done;

    metadata_array = (jbyteArray) (*env)->CallObjectMethod(env, response, get_metadata);
    body_array = (jbyteArray) (*env)->CallObjectMethod(env, response, get_body);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        goto done;
    }
    if (metadata_array == NULL || body_array == NULL) goto done;

    jsize metadata_len = (*env)->GetArrayLength(env, metadata_array);
    jsize body_len = (*env)->GetArrayLength(env, body_array);
    if (metadata_len <= 0) goto done;

    metadata_copy = malloc((size_t) metadata_len);
    if (metadata_copy == NULL) goto done;
    (*env)->GetByteArrayRegion(env, metadata_array, 0, metadata_len, (jbyte *) metadata_copy);
    if (body_len > 0) {
        body_copy = malloc((size_t) body_len);
        if (body_copy == NULL) goto done;
        (*env)->GetByteArrayRegion(env, body_array, 0, body_len, (jbyte *) body_copy);
    }
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        goto done;
    }

    operation->response_metadata = metadata_copy;
    operation->response_metadata_len = (size_t) metadata_len;
    operation->response_body = body_copy;
    operation->response_body_len = (size_t) body_len;
    metadata_copy = NULL;
    body_copy = NULL;
    ok = 1;

done:
    free(metadata_copy);
    free(body_copy);
    if (body_array != NULL) (*env)->DeleteLocalRef(env, body_array);
    if (metadata_array != NULL) (*env)->DeleteLocalRef(env, metadata_array);
    if (response_class != NULL) (*env)->DeleteLocalRef(env, response_class);
    return ok;
}

static void *jni_http_worker(void *data) {
    wasmtime_kmp_jni_http_operation_t *operation = data;
    wasmtime_kmp_jni_http_state_t *state = operation->state;
    JNIEnv *env = NULL;
    int attached = 0;
    jobject java_operation = NULL;
    jobject java_operation_global = NULL;
    jclass bridge_class = NULL;
    jclass operation_class = NULL;
    jbyteArray metadata_array = NULL;
    jbyteArray body_array = NULL;
    int status = -1;

    if (atomic_load_explicit(&operation->cancelled, memory_order_acquire)) goto done;
    if (!jni_get_env(state->vm, &env, &attached)) goto done;
    bridge_class = (*env)->GetObjectClass(env, state->bridge);
    if (bridge_class == NULL) goto done;
    jmethodID start = (*env)->GetMethodID(
        env,
        bridge_class,
        "start",
        "([B[B)Ldev/brahmkshatriya/wasmtime/internal/JniHttpOperation;"
    );
    if (start == NULL) goto done;

    metadata_array = (*env)->NewByteArray(env, (jsize) operation->request_metadata_len);
    body_array = (*env)->NewByteArray(env, (jsize) operation->request_body_len);
    if (metadata_array == NULL || body_array == NULL) goto done;
    if (operation->request_metadata_len > 0) {
        (*env)->SetByteArrayRegion(
            env, metadata_array, 0, (jsize) operation->request_metadata_len,
            (const jbyte *) operation->request_metadata
        );
    }
    if (operation->request_body_len > 0) {
        (*env)->SetByteArrayRegion(
            env, body_array, 0, (jsize) operation->request_body_len,
            (const jbyte *) operation->request_body
        );
    }
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        goto done;
    }

    if (atomic_load_explicit(&operation->cancelled, memory_order_acquire)) goto done;
    java_operation = (*env)->CallObjectMethod(env, state->bridge, start, metadata_array, body_array);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        goto done;
    }
    if (java_operation == NULL) goto done;
    java_operation_global = (*env)->NewGlobalRef(env, java_operation);
    if (java_operation_global == NULL) goto done;

    operation_class = (*env)->GetObjectClass(env, java_operation_global);
    if (operation_class == NULL) goto done;
    jmethodID is_completed = (*env)->GetMethodID(env, operation_class, "isCompleted", "()Z");
    jmethodID get_response = (*env)->GetMethodID(
        env,
        operation_class,
        "getResponse",
        "()Ldev/brahmkshatriya/wasmtime/internal/JniHttpResponse;"
    );
    jmethodID cancel = (*env)->GetMethodID(env, operation_class, "cancel", "()V");
    if (is_completed == NULL || get_response == NULL || cancel == NULL) goto done;

    for (;;) {
        if (atomic_load_explicit(&operation->cancelled, memory_order_acquire)) {
            (*env)->CallVoidMethod(env, java_operation_global, cancel);
            if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
            goto done;
        }
        jboolean completed = (*env)->CallBooleanMethod(env, java_operation_global, is_completed);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
            goto done;
        }
        if (completed) break;
        poll(NULL, 0, 1);
    }

    jobject response = (*env)->CallObjectMethod(env, java_operation_global, get_response);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        if (response != NULL) (*env)->DeleteLocalRef(env, response);
        goto done;
    }
    if (response != NULL) {
        status = jni_copy_response(env, response, operation) ? 1 : -1;
        (*env)->DeleteLocalRef(env, response);
    }

done:
    if (java_operation_global != NULL) (*env)->DeleteGlobalRef(env, java_operation_global);
    if (java_operation != NULL) (*env)->DeleteLocalRef(env, java_operation);
    if (body_array != NULL) (*env)->DeleteLocalRef(env, body_array);
    if (metadata_array != NULL) (*env)->DeleteLocalRef(env, metadata_array);
    if (operation_class != NULL) (*env)->DeleteLocalRef(env, operation_class);
    if (bridge_class != NULL) (*env)->DeleteLocalRef(env, bridge_class);
    if (env != NULL && attached) (*state->vm)->DetachCurrentThread(state->vm);
    atomic_store_explicit(&operation->status, status, memory_order_release);
    jni_http_state_release(state);
    jni_http_operation_release(operation);
    return NULL;
}

static void *jni_http_execute_start(
    void *user_data,
    const uint8_t *request_metadata,
    size_t request_metadata_len,
    const uint8_t *request_body,
    size_t request_body_len
) {
    wasmtime_kmp_jni_http_state_t *state = user_data;
    if (state == NULL || state->bridge == NULL) return NULL;

    wasmtime_kmp_jni_http_operation_t *operation = calloc(1, sizeof(*operation));
    if (operation == NULL) return NULL;
    operation->state = state;
    atomic_init(&operation->status, 0);
    atomic_init(&operation->cancelled, 0);
    atomic_init(&operation->refs, 2);

    if (request_metadata_len > 0) {
        operation->request_metadata = malloc(request_metadata_len);
        if (operation->request_metadata == NULL) goto fail;
        memcpy(operation->request_metadata, request_metadata, request_metadata_len);
        operation->request_metadata_len = request_metadata_len;
    }
    if (request_body_len > 0) {
        operation->request_body = malloc(request_body_len);
        if (operation->request_body == NULL) goto fail;
        memcpy(operation->request_body, request_body, request_body_len);
        operation->request_body_len = request_body_len;
    }

    atomic_fetch_add_explicit(&state->refs, 1, memory_order_relaxed);
    pthread_t worker;
    if (pthread_create(&worker, NULL, jni_http_worker, operation) != 0) {
        jni_http_state_release(state);
        goto fail;
    }
    pthread_detach(worker);
    return operation;

fail:
    atomic_store_explicit(&operation->status, -1, memory_order_release);
    /* No worker was created, so release its reference before returning. */
    jni_http_operation_release(operation);
    return operation;
}

static int jni_http_execute_poll(
    void *user_data,
    void *operation_ptr,
    uint8_t **response_metadata_out,
    size_t *response_metadata_len_out,
    uint8_t **response_body_out,
    size_t *response_body_len_out
) {
    (void) user_data;
    wasmtime_kmp_jni_http_operation_t *operation = operation_ptr;
    if (operation == NULL) return -1;
    int status = atomic_load_explicit(&operation->status, memory_order_acquire);
    if (status <= 0) return status;

    *response_metadata_out = operation->response_metadata;
    *response_metadata_len_out = operation->response_metadata_len;
    *response_body_out = operation->response_body;
    *response_body_len_out = operation->response_body_len;
    operation->response_metadata = NULL;
    operation->response_metadata_len = 0;
    operation->response_body = NULL;
    operation->response_body_len = 0;
    return 1;
}

static void jni_http_execute_dispose(void *user_data, void *operation_ptr) {
    (void) user_data;
    wasmtime_kmp_jni_http_operation_t *operation = operation_ptr;
    if (operation == NULL) return;
    atomic_store_explicit(&operation->cancelled, 1, memory_order_release);
    jni_http_operation_release(operation);
}

static void jni_http_free_buffer(void *user_data, uint8_t *buffer, size_t buffer_len) {
    (void) user_data;
    (void) buffer_len;
    free(buffer);
}

static void jni_http_state_release(wasmtime_kmp_jni_http_state_t *state) {
    if (state == NULL) return;
    if (atomic_fetch_sub_explicit(&state->refs, 1, memory_order_acq_rel) != 1) return;
    JNIEnv *env = NULL;
    int attached = 0;
    if (jni_get_env(state->vm, &env, &attached)) {
        if (state->bridge != NULL) {
            jclass bridge_class = (*env)->GetObjectClass(env, state->bridge);
            if (bridge_class != NULL) {
                jmethodID close = (*env)->GetMethodID(env, bridge_class, "close", "()V");
                if (close != NULL) {
                    (*env)->CallVoidMethod(env, state->bridge, close);
                    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
                }
                (*env)->DeleteLocalRef(env, bridge_class);
            }
            (*env)->DeleteGlobalRef(env, state->bridge);
        }
        if (attached) (*state->vm)->DetachCurrentThread(state->vm);
    }
    free(state);
}

static void jni_http_dispose(void *user_data) {
    jni_http_state_release((wasmtime_kmp_jni_http_state_t *) user_data);
}

int wkmp_jni_http_handler_create(
    JNIEnv *env,
    jobject bridge,
    wasmtime_kmp_http_handler_t *handler_out
) {
    memset(handler_out, 0, sizeof(*handler_out));
    if (bridge == NULL) return 1;

    wasmtime_kmp_jni_http_state_t *state = calloc(1, sizeof(*state));
    if (state == NULL) return 0;
    if ((*env)->GetJavaVM(env, &state->vm) != JNI_OK) {
        free(state);
        return 0;
    }
    state->bridge = (*env)->NewGlobalRef(env, bridge);
    atomic_init(&state->refs, 1);
    if (state->bridge == NULL) {
        free(state);
        return 0;
    }

    handler_out->user_data = state;
    handler_out->execute_start = jni_http_execute_start;
    handler_out->execute_poll = jni_http_execute_poll;
    handler_out->execute_dispose = jni_http_execute_dispose;
    handler_out->free_buffer = jni_http_free_buffer;
    handler_out->dispose = jni_http_dispose;
    return 1;
}

void wkmp_jni_throw_illegal_state(JNIEnv *env, const char *message) {
    jclass cls = (*env)->FindClass(env, "java/lang/IllegalStateException");
    if (cls != NULL) {
        (*env)->ThrowNew(env, cls, message == NULL ? "unknown Wasmtime error" : message);
    }
}


void wkmp_jni_runtime_modules_dispose(
    JNIEnv *env,
    wasmtime_kmp_jni_runtime_modules_t *runtime
) {
    if (runtime == NULL) return;
    for (jsize index = 0; index < runtime->count; index++) {
        if (runtime->wasm_bytes != NULL && runtime->wasm_bytes[index] != NULL) {
            (*env)->ReleaseByteArrayElements(
                env,
                runtime->wasm_arrays[index],
                runtime->wasm_bytes[index],
                JNI_ABORT
            );
        }
        if (runtime->name_chars != NULL && runtime->name_chars[index] != NULL) {
            (*env)->ReleaseStringUTFChars(
                env,
                runtime->names[index],
                runtime->name_chars[index]
            );
        }
        if (runtime->wasm_arrays != NULL && runtime->wasm_arrays[index] != NULL) {
            (*env)->DeleteLocalRef(env, runtime->wasm_arrays[index]);
        }
        if (runtime->names != NULL && runtime->names[index] != NULL) {
            (*env)->DeleteLocalRef(env, runtime->names[index]);
        }
    }
    free(runtime->modules);
    free(runtime->names);
    free(runtime->name_chars);
    free(runtime->wasm_arrays);
    free(runtime->wasm_bytes);
    memset(runtime, 0, sizeof(*runtime));
}

int wkmp_jni_runtime_modules_create(
    JNIEnv *env,
    jobjectArray names,
    jobjectArray wasm_arrays,
    wasmtime_kmp_jni_runtime_modules_t *runtime
) {
    memset(runtime, 0, sizeof(*runtime));
    if (names == NULL || wasm_arrays == NULL) return 0;
    jsize count = (*env)->GetArrayLength(env, names);
    if ((*env)->GetArrayLength(env, wasm_arrays) != count) return 0;
    runtime->count = count;
    if (count == 0) return 1;

    runtime->modules = calloc((size_t) count, sizeof(*runtime->modules));
    runtime->names = calloc((size_t) count, sizeof(*runtime->names));
    runtime->name_chars = calloc((size_t) count, sizeof(*runtime->name_chars));
    runtime->wasm_arrays = calloc((size_t) count, sizeof(*runtime->wasm_arrays));
    runtime->wasm_bytes = calloc((size_t) count, sizeof(*runtime->wasm_bytes));
    if (runtime->modules == NULL || runtime->names == NULL || runtime->name_chars == NULL
        || runtime->wasm_arrays == NULL || runtime->wasm_bytes == NULL) {
        wkmp_jni_runtime_modules_dispose(env, runtime);
        return 0;
    }

    for (jsize index = 0; index < count; index++) {
        runtime->names[index] = (jstring) (*env)->GetObjectArrayElement(env, names, index);
        runtime->wasm_arrays[index] =
            (jbyteArray) (*env)->GetObjectArrayElement(env, wasm_arrays, index);
        if (runtime->names[index] == NULL || runtime->wasm_arrays[index] == NULL) {
            wkmp_jni_runtime_modules_dispose(env, runtime);
            return 0;
        }
        runtime->name_chars[index] =
            (*env)->GetStringUTFChars(env, runtime->names[index], NULL);
        runtime->wasm_bytes[index] =
            (*env)->GetByteArrayElements(env, runtime->wasm_arrays[index], NULL);
        if (runtime->name_chars[index] == NULL || runtime->wasm_bytes[index] == NULL) {
            wkmp_jni_runtime_modules_dispose(env, runtime);
            return 0;
        }
        runtime->modules[index].name = runtime->name_chars[index];
        runtime->modules[index].wasm = (const uint8_t *) runtime->wasm_bytes[index];
        runtime->modules[index].wasm_len =
            (size_t) (*env)->GetArrayLength(env, runtime->wasm_arrays[index]);
    }
    return 1;
}



void wkmp_jni_host_functions_dispose(wasmtime_kmp_jni_host_functions_t *host) {
    if (host == NULL) return;
    for (jsize index = 0; index < host->count; index++) {
        free(host->modules == NULL ? NULL : host->modules[index]);
        free(host->names == NULL ? NULL : host->names[index]);
        free(host->parameter_kinds == NULL ? NULL : host->parameter_kinds[index]);
        free(host->result_kinds == NULL ? NULL : host->result_kinds[index]);
    }
    free(host->functions);
    free(host->modules);
    free(host->names);
    free(host->parameter_kinds);
    free(host->result_kinds);
    memset(host, 0, sizeof(*host));
}

static char *jni_copy_string(JNIEnv *env, jstring value) {
    if (value == NULL) return NULL;
    const char *chars = (*env)->GetStringUTFChars(env, value, NULL);
    if (chars == NULL) return NULL;
    char *copy = wkmp_copy_cstr(chars);
    (*env)->ReleaseStringUTFChars(env, value, chars);
    return copy;
}

static int32_t *jni_copy_int_array(
    JNIEnv *env,
    jintArray array,
    size_t *count_out
) {
    if (array == NULL) return NULL;
    jsize count = (*env)->GetArrayLength(env, array);
    *count_out = (size_t) count;
    if (count == 0) return NULL;
    int32_t *copy = malloc((size_t) count * sizeof(*copy));
    if (copy == NULL) return NULL;
    (*env)->GetIntArrayRegion(env, array, 0, count, (jint *) copy);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        free(copy);
        return NULL;
    }
    return copy;
}

int wkmp_jni_host_functions_create(
    JNIEnv *env,
    jobjectArray modules,
    jobjectArray names,
    jobjectArray parameter_kinds,
    jobjectArray result_kinds,
    wasmtime_kmp_jni_host_functions_t *host
) {
    memset(host, 0, sizeof(*host));
    if (modules == NULL || names == NULL || parameter_kinds == NULL || result_kinds == NULL) return 0;
    jsize count = (*env)->GetArrayLength(env, modules);
    if ((*env)->GetArrayLength(env, names) != count
        || (*env)->GetArrayLength(env, parameter_kinds) != count
        || (*env)->GetArrayLength(env, result_kinds) != count) {
        return 0;
    }
    host->count = count;
    if (count == 0) return 1;

    host->functions = calloc((size_t) count, sizeof(*host->functions));
    host->modules = calloc((size_t) count, sizeof(*host->modules));
    host->names = calloc((size_t) count, sizeof(*host->names));
    host->parameter_kinds = calloc((size_t) count, sizeof(*host->parameter_kinds));
    host->result_kinds = calloc((size_t) count, sizeof(*host->result_kinds));
    if (host->functions == NULL || host->modules == NULL || host->names == NULL
        || host->parameter_kinds == NULL || host->result_kinds == NULL) {
        wkmp_jni_host_functions_dispose(host);
        return 0;
    }

    for (jsize index = 0; index < count; index++) {
        jstring module = (jstring) (*env)->GetObjectArrayElement(env, modules, index);
        jstring name = (jstring) (*env)->GetObjectArrayElement(env, names, index);
        jintArray params = (jintArray) (*env)->GetObjectArrayElement(env, parameter_kinds, index);
        jintArray results = (jintArray) (*env)->GetObjectArrayElement(env, result_kinds, index);
        if (module == NULL || name == NULL || params == NULL || results == NULL) {
            if (module != NULL) (*env)->DeleteLocalRef(env, module);
            if (name != NULL) (*env)->DeleteLocalRef(env, name);
            if (params != NULL) (*env)->DeleteLocalRef(env, params);
            if (results != NULL) (*env)->DeleteLocalRef(env, results);
            wkmp_jni_host_functions_dispose(host);
            return 0;
        }

        host->modules[index] = jni_copy_string(env, module);
        host->names[index] = jni_copy_string(env, name);
        size_t param_count = 0;
        size_t result_count = 0;
        host->parameter_kinds[index] = jni_copy_int_array(env, params, &param_count);
        host->result_kinds[index] = jni_copy_int_array(env, results, &result_count);

        (*env)->DeleteLocalRef(env, module);
        (*env)->DeleteLocalRef(env, name);
        (*env)->DeleteLocalRef(env, params);
        (*env)->DeleteLocalRef(env, results);

        if (host->modules[index] == NULL || host->names[index] == NULL
            || (param_count > 0 && host->parameter_kinds[index] == NULL)
            || (result_count > 0 && host->result_kinds[index] == NULL)) {
            wkmp_jni_host_functions_dispose(host);
            return 0;
        }

        host->functions[index].module = host->modules[index];
        host->functions[index].name = host->names[index];
        host->functions[index].parameter_kinds = host->parameter_kinds[index];
        host->functions[index].parameter_count = param_count;
        host->functions[index].result_kinds = host->result_kinds[index];
        host->functions[index].result_count = result_count;
        host->functions[index].function_index = (size_t) index;
    }
    return 1;
}

typedef struct wasmtime_kmp_jni_import_state {
    JavaVM *vm;
    jobject bridge;
} wasmtime_kmp_jni_import_state_t;

static int jni_import_invoke(
    void *user_data,
    size_t function_index,
    wasmtime_kmp_caller_t *caller,
    const wasmtime_kmp_value_t *arguments,
    size_t argument_count,
    wasmtime_kmp_value_t *results,
    size_t result_count,
    char **error_out
) {
    wasmtime_kmp_jni_import_state_t *state = user_data;
    JNIEnv *env = NULL;
    int attached = 0;
    jclass bridge_class = NULL;
    jlongArray java_arguments = NULL;
    jlongArray java_results = NULL;
    jstring java_error = NULL;
    int ok = 0;

    if (error_out != NULL) *error_out = NULL;
    if (state == NULL || state->bridge == NULL || !jni_get_env(state->vm, &env, &attached)) {
        wkmp_set_error(error_out, wkmp_copy_cstr("JNI host import bridge is unavailable"));
        goto done;
    }

    bridge_class = (*env)->GetObjectClass(env, state->bridge);
    if (bridge_class == NULL) goto java_failure;
    jmethodID invoke = (*env)->GetMethodID(env, bridge_class, "invoke", "(IJ[J)[J");
    jmethodID consume_error = (*env)->GetMethodID(
        env, bridge_class, "consumeError", "()Ljava/lang/String;"
    );
    if (invoke == NULL || consume_error == NULL) goto java_failure;

    java_arguments = (*env)->NewLongArray(env, (jsize) argument_count);
    if (java_arguments == NULL) goto java_failure;
    if (argument_count > 0) {
        jlong *bits = malloc(argument_count * sizeof(*bits));
        if (bits == NULL) {
            wkmp_set_error(error_out, wkmp_copy_cstr("out of memory"));
            goto done;
        }
        for (size_t index = 0; index < argument_count; index++) {
            bits[index] = (jlong) arguments[index].bits;
        }
        (*env)->SetLongArrayRegion(env, java_arguments, 0, (jsize) argument_count, bits);
        free(bits);
        if ((*env)->ExceptionCheck(env)) goto java_failure;
    }

    java_results = (jlongArray) (*env)->CallObjectMethod(
        env,
        state->bridge,
        invoke,
        (jint) function_index,
        (jlong) (intptr_t) caller,
        java_arguments
    );
    if ((*env)->ExceptionCheck(env)) goto java_failure;

    if (java_results == NULL) {
        java_error = (jstring) (*env)->CallObjectMethod(env, state->bridge, consume_error);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
        } else if (java_error != NULL) {
            const char *chars = (*env)->GetStringUTFChars(env, java_error, NULL);
            if (chars != NULL) {
                wkmp_set_error(error_out, wkmp_copy_cstr(chars));
                (*env)->ReleaseStringUTFChars(env, java_error, chars);
            }
        }
        if (error_out != NULL && *error_out == NULL) {
            wkmp_set_error(error_out, wkmp_copy_cstr("host import callback failed"));
        }
        goto done;
    }

    if ((*env)->GetArrayLength(env, java_results) != (jsize) result_count) {
        wkmp_set_error(error_out, wkmp_copy_cstr("host import result count mismatch"));
        goto done;
    }
    if (result_count > 0) {
        jlong *bits = malloc(result_count * sizeof(*bits));
        if (bits == NULL) {
            wkmp_set_error(error_out, wkmp_copy_cstr("out of memory"));
            goto done;
        }
        (*env)->GetLongArrayRegion(env, java_results, 0, (jsize) result_count, bits);
        if ((*env)->ExceptionCheck(env)) {
            free(bits);
            goto java_failure;
        }
        for (size_t index = 0; index < result_count; index++) {
            results[index].bits = (uint64_t) bits[index];
        }
        free(bits);
    }
    ok = 1;
    goto done;

java_failure:
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    wkmp_set_error(error_out, wkmp_copy_cstr("JNI host import callback failed"));

done:
    if (java_error != NULL) (*env)->DeleteLocalRef(env, java_error);
    if (java_results != NULL) (*env)->DeleteLocalRef(env, java_results);
    if (java_arguments != NULL) (*env)->DeleteLocalRef(env, java_arguments);
    if (bridge_class != NULL) (*env)->DeleteLocalRef(env, bridge_class);
    if (env != NULL && attached) (*state->vm)->DetachCurrentThread(state->vm);
    return ok;
}

static void jni_import_dispose(void *user_data) {
    wasmtime_kmp_jni_import_state_t *state = user_data;
    if (state == NULL) return;
    JNIEnv *env = NULL;
    int attached = 0;
    if (jni_get_env(state->vm, &env, &attached)) {
        if (state->bridge != NULL) (*env)->DeleteGlobalRef(env, state->bridge);
        if (attached) (*state->vm)->DetachCurrentThread(state->vm);
    }
    free(state);
}

int wkmp_jni_import_handler_create(
    JNIEnv *env,
    jobject bridge,
    wasmtime_kmp_host_imports_t *imports_out
) {
    memset(imports_out, 0, sizeof(*imports_out));
    if (bridge == NULL) return 1;

    wasmtime_kmp_jni_import_state_t *state = calloc(1, sizeof(*state));
    if (state == NULL) return 0;
    if ((*env)->GetJavaVM(env, &state->vm) != JNI_OK) {
        free(state);
        return 0;
    }
    state->bridge = (*env)->NewGlobalRef(env, bridge);
    if (state->bridge == NULL) {
        free(state);
        return 0;
    }
    imports_out->user_data = state;
    imports_out->invoke = jni_import_invoke;
    imports_out->dispose = jni_import_dispose;
    return 1;
}


#endif
