#include "wasmtime_kmp_jni_internal.h"

#if defined(__ANDROID__) || defined(WASMTIME_KMP_JNI)

JNIEXPORT void JNICALL
Java_dev_brahmkshatriya_wasmtime_internal_NativeWasmtime_nativeSetDefaultCacheDirectory(
    JNIEnv *env,
    jclass clazz,
    jstring directory
) {
    (void) clazz;
    if (getenv("WASMTIME_KMP_CACHE_DIR") != NULL) return;
    if (directory == NULL) {
        wkmp_set_platform_cache_root(NULL);
        return;
    }
    const char *path = (*env)->GetStringUTFChars(env, directory, NULL);
    if (path == NULL) return;
    wkmp_set_platform_cache_root(path);
    (*env)->ReleaseStringUTFChars(env, directory, path);
}

JNIEXPORT jlong JNICALL
Java_dev_brahmkshatriya_wasmtime_internal_NativeWasmtime_nativeCompile(
    JNIEnv *env,
    jclass clazz,
    jbyteArray wasm
) {
    (void) clazz;
    jsize size = (*env)->GetArrayLength(env, wasm);
    jbyte *bytes = (*env)->GetByteArrayElements(env, wasm, NULL);
    if (bytes == NULL) return 0;

    char *error = NULL;
    wasmtime_kmp_module_t *module = wasmtime_kmp_compile(
        (const uint8_t *) bytes,
        (size_t) size,
        &error
    );
    (*env)->ReleaseByteArrayElements(env, wasm, bytes, JNI_ABORT);

    if (module == NULL) {
        wkmp_jni_throw_illegal_state(env, error);
        wasmtime_kmp_string_free(error);
        return 0;
    }
    return (jlong) (intptr_t) module;
}

JNIEXPORT jlong JNICALL
Java_dev_brahmkshatriya_wasmtime_internal_NativeWasmtime_nativeInstantiate(
    JNIEnv *env,
    jclass clazz,
    jlong module_handle,
    jlong max_memory_bytes,
    jlong fuel,
    jlong max_execution_millis,
    jlong max_table_elements,
    jint max_host_call_bytes,
    jlong max_output_bytes,
    jint max_http_response_bytes,
    jlong max_wasi_poll_millis,
    jobject http_handler,
    jstring storage_backing_path,
    jstring storage_guest_path,
    jboolean storage_read_only,
    jlong storage_max_bytes,
    jint storage_max_entries,
    jlong storage_max_file_bytes
) {
    (void) clazz;
    char *error = NULL;
    wasmtime_kmp_limits_t limits = {
        .max_memory_bytes = (int64_t) max_memory_bytes,
        .fuel = (uint64_t) fuel,
        .max_execution_millis = (int64_t) max_execution_millis,
        .max_table_elements = (int64_t) max_table_elements,
        .max_host_call_bytes = (int64_t) max_host_call_bytes,
        .max_output_bytes = (int64_t) max_output_bytes,
        .max_http_response_bytes = (int64_t) max_http_response_bytes,
        .max_wasi_poll_millis = (int64_t) max_wasi_poll_millis,
    };
    wasmtime_kmp_http_handler_t native_http_handler = {0};
    if (!wkmp_jni_http_handler_create(env, http_handler, &native_http_handler)) {
        wkmp_jni_throw_illegal_state(env, "failed to create HTTP handler bridge");
        return 0;
    }
    const wasmtime_kmp_http_handler_t *http_handler_ptr =
        http_handler == NULL ? NULL : &native_http_handler;

    const char *storage_backing = storage_backing_path == NULL
        ? NULL : (*env)->GetStringUTFChars(env, storage_backing_path, NULL);
    const char *storage_guest = storage_guest_path == NULL
        ? NULL : (*env)->GetStringUTFChars(env, storage_guest_path, NULL);
    wasmtime_kmp_storage_t native_storage = {
        .backing_path = storage_backing,
        .guest_path = storage_guest,
        .read_only = storage_read_only == JNI_TRUE,
        .max_bytes = (int64_t) storage_max_bytes,
        .max_entries = (int64_t) storage_max_entries,
        .max_file_bytes = (int64_t) storage_max_file_bytes,
    };
    const wasmtime_kmp_storage_t *storage_ptr =
        storage_backing_path == NULL ? NULL : &native_storage;

    wasmtime_kmp_instance_t *instance = wasmtime_kmp_instantiate_with_capabilities(
        (wasmtime_kmp_module_t *) (intptr_t) module_handle,
        &limits,
        http_handler_ptr,
        storage_ptr,
        &error
    );
    if (storage_backing != NULL) {
        (*env)->ReleaseStringUTFChars(env, storage_backing_path, storage_backing);
    }
    if (storage_guest != NULL) {
        (*env)->ReleaseStringUTFChars(env, storage_guest_path, storage_guest);
    }
    if (instance == NULL) {
        wkmp_jni_throw_illegal_state(env, error);
        wasmtime_kmp_string_free(error);
        return 0;
    }
    return (jlong) (intptr_t) instance;
}

JNIEXPORT jlong JNICALL
Java_dev_brahmkshatriya_wasmtime_internal_NativeWasmtime_nativeInstantiateWithRuntime(
    JNIEnv *env,
    jclass clazz,
    jlong module_handle,
    jobjectArray runtime_module_names,
    jobjectArray runtime_modules,
    jlong max_memory_bytes,
    jlong fuel,
    jlong max_execution_millis,
    jlong max_table_elements,
    jint max_host_call_bytes,
    jlong max_output_bytes,
    jint max_http_response_bytes,
    jlong max_wasi_poll_millis,
    jobject http_handler,
    jstring storage_backing_path,
    jstring storage_guest_path,
    jboolean storage_read_only,
    jlong storage_max_bytes,
    jint storage_max_entries,
    jlong storage_max_file_bytes
) {
    (void) clazz;
    wasmtime_kmp_jni_runtime_modules_t native_runtime = {0};
    if (!wkmp_jni_runtime_modules_create(
            env,
            runtime_module_names,
            runtime_modules,
            &native_runtime
        )) {
        wkmp_jni_throw_illegal_state(env, "failed to create runtime module bridge");
        return 0;
    }

    char *error = NULL;
    wasmtime_kmp_limits_t limits = {
        .max_memory_bytes = (int64_t) max_memory_bytes,
        .fuel = (uint64_t) fuel,
        .max_execution_millis = (int64_t) max_execution_millis,
        .max_table_elements = (int64_t) max_table_elements,
        .max_host_call_bytes = (int64_t) max_host_call_bytes,
        .max_output_bytes = (int64_t) max_output_bytes,
        .max_http_response_bytes = (int64_t) max_http_response_bytes,
        .max_wasi_poll_millis = (int64_t) max_wasi_poll_millis,
    };
    wasmtime_kmp_http_handler_t native_http_handler = {0};
    if (!wkmp_jni_http_handler_create(env, http_handler, &native_http_handler)) {
        wkmp_jni_runtime_modules_dispose(env, &native_runtime);
        wkmp_jni_throw_illegal_state(env, "failed to create HTTP handler bridge");
        return 0;
    }
    const wasmtime_kmp_http_handler_t *http_handler_ptr =
        http_handler == NULL ? NULL : &native_http_handler;

    const char *storage_backing = storage_backing_path == NULL
        ? NULL : (*env)->GetStringUTFChars(env, storage_backing_path, NULL);
    const char *storage_guest = storage_guest_path == NULL
        ? NULL : (*env)->GetStringUTFChars(env, storage_guest_path, NULL);
    wasmtime_kmp_storage_t native_storage = {
        .backing_path = storage_backing,
        .guest_path = storage_guest,
        .read_only = storage_read_only == JNI_TRUE,
        .max_bytes = (int64_t) storage_max_bytes,
        .max_entries = (int64_t) storage_max_entries,
        .max_file_bytes = (int64_t) storage_max_file_bytes,
    };
    const wasmtime_kmp_storage_t *storage_ptr =
        storage_backing_path == NULL ? NULL : &native_storage;

    wasmtime_kmp_instance_t *instance = wasmtime_kmp_instantiate_with_runtime(
        (wasmtime_kmp_module_t *) (intptr_t) module_handle,
        native_runtime.modules,
        (size_t) native_runtime.count,
        &limits,
        http_handler_ptr,
        storage_ptr,
        &error
    );
    if (storage_backing != NULL) {
        (*env)->ReleaseStringUTFChars(env, storage_backing_path, storage_backing);
    }
    if (storage_guest != NULL) {
        (*env)->ReleaseStringUTFChars(env, storage_guest_path, storage_guest);
    }
    wkmp_jni_runtime_modules_dispose(env, &native_runtime);

    if (instance == NULL) {
        wkmp_jni_throw_illegal_state(env, error);
        wasmtime_kmp_string_free(error);
        return 0;
    }
    return (jlong) (intptr_t) instance;
}

JNIEXPORT void JNICALL
Java_dev_brahmkshatriya_wasmtime_internal_NativeWasmtime_nativeModuleClose(
    JNIEnv *env,
    jclass clazz,
    jlong module_handle
) {
    (void) env;
    (void) clazz;
    wasmtime_kmp_module_close((wasmtime_kmp_module_t *) (intptr_t) module_handle);
}

JNIEXPORT jlong JNICALL
Java_dev_brahmkshatriya_wasmtime_internal_NativeWasmtime_nativeLoad(
    JNIEnv *env,
    jclass clazz,
    jbyteArray wasm,
    jlong max_memory_bytes,
    jlong fuel,
    jlong max_execution_millis,
    jlong max_table_elements,
    jint max_host_call_bytes,
    jlong max_output_bytes,
    jint max_http_response_bytes,
    jlong max_wasi_poll_millis,
    jobject http_handler,
    jstring storage_backing_path,
    jstring storage_guest_path,
    jboolean storage_read_only,
    jlong storage_max_bytes,
    jint storage_max_entries,
    jlong storage_max_file_bytes
) {
    (void) clazz;
    jsize size = (*env)->GetArrayLength(env, wasm);
    jbyte *bytes = (*env)->GetByteArrayElements(env, wasm, NULL);
    if (bytes == NULL) return 0;

    char *error = NULL;
    wasmtime_kmp_limits_t limits = {
        .max_memory_bytes = (int64_t) max_memory_bytes,
        .fuel = (uint64_t) fuel,
        .max_execution_millis = (int64_t) max_execution_millis,
        .max_table_elements = (int64_t) max_table_elements,
        .max_host_call_bytes = (int64_t) max_host_call_bytes,
        .max_output_bytes = (int64_t) max_output_bytes,
        .max_http_response_bytes = (int64_t) max_http_response_bytes,
        .max_wasi_poll_millis = (int64_t) max_wasi_poll_millis,
    };
    wasmtime_kmp_http_handler_t native_http_handler = {0};
    if (!wkmp_jni_http_handler_create(env, http_handler, &native_http_handler)) {
        (*env)->ReleaseByteArrayElements(env, wasm, bytes, JNI_ABORT);
        wkmp_jni_throw_illegal_state(env, "failed to create HTTP handler bridge");
        return 0;
    }
    const wasmtime_kmp_http_handler_t *http_handler_ptr =
        http_handler == NULL ? NULL : &native_http_handler;

    const char *storage_backing = storage_backing_path == NULL
        ? NULL : (*env)->GetStringUTFChars(env, storage_backing_path, NULL);
    const char *storage_guest = storage_guest_path == NULL
        ? NULL : (*env)->GetStringUTFChars(env, storage_guest_path, NULL);
    wasmtime_kmp_storage_t native_storage = {
        .backing_path = storage_backing,
        .guest_path = storage_guest,
        .read_only = storage_read_only == JNI_TRUE,
        .max_bytes = (int64_t) storage_max_bytes,
        .max_entries = (int64_t) storage_max_entries,
        .max_file_bytes = (int64_t) storage_max_file_bytes,
    };
    const wasmtime_kmp_storage_t *storage_ptr =
        storage_backing_path == NULL ? NULL : &native_storage;

    wasmtime_kmp_instance_t *instance = wasmtime_kmp_load_with_capabilities(
        (const uint8_t *) bytes,
        (size_t) size,
        &limits,
        http_handler_ptr,
        storage_ptr,
        &error
    );
    if (storage_backing != NULL) {
        (*env)->ReleaseStringUTFChars(env, storage_backing_path, storage_backing);
    }
    if (storage_guest != NULL) {
        (*env)->ReleaseStringUTFChars(env, storage_guest_path, storage_guest);
    }
    (*env)->ReleaseByteArrayElements(env, wasm, bytes, JNI_ABORT);

    if (instance == NULL) {
        wkmp_jni_throw_illegal_state(env, error);
        wasmtime_kmp_string_free(error);
        return 0;
    }
    return (jlong) (intptr_t) instance;
}

JNIEXPORT jlong JNICALL
Java_dev_brahmkshatriya_wasmtime_internal_NativeWasmtime_nativeLoadWithRuntime(
    JNIEnv *env,
    jclass clazz,
    jbyteArray wasm,
    jobjectArray runtime_module_names,
    jobjectArray runtime_modules,
    jlong max_memory_bytes,
    jlong fuel,
    jlong max_execution_millis,
    jlong max_table_elements,
    jint max_host_call_bytes,
    jlong max_output_bytes,
    jint max_http_response_bytes,
    jlong max_wasi_poll_millis,
    jobject http_handler,
    jstring storage_backing_path,
    jstring storage_guest_path,
    jboolean storage_read_only,
    jlong storage_max_bytes,
    jint storage_max_entries,
    jlong storage_max_file_bytes
) {
    (void) clazz;
    jsize size = (*env)->GetArrayLength(env, wasm);
    jbyte *bytes = (*env)->GetByteArrayElements(env, wasm, NULL);
    if (bytes == NULL) return 0;

    wasmtime_kmp_jni_runtime_modules_t native_runtime = {0};
    if (!wkmp_jni_runtime_modules_create(
            env,
            runtime_module_names,
            runtime_modules,
            &native_runtime
        )) {
        (*env)->ReleaseByteArrayElements(env, wasm, bytes, JNI_ABORT);
        wkmp_jni_throw_illegal_state(env, "failed to create runtime module bridge");
        return 0;
    }

    char *error = NULL;
    wasmtime_kmp_limits_t limits = {
        .max_memory_bytes = (int64_t) max_memory_bytes,
        .fuel = (uint64_t) fuel,
        .max_execution_millis = (int64_t) max_execution_millis,
        .max_table_elements = (int64_t) max_table_elements,
        .max_host_call_bytes = (int64_t) max_host_call_bytes,
        .max_output_bytes = (int64_t) max_output_bytes,
        .max_http_response_bytes = (int64_t) max_http_response_bytes,
        .max_wasi_poll_millis = (int64_t) max_wasi_poll_millis,
    };
    wasmtime_kmp_http_handler_t native_http_handler = {0};
    if (!wkmp_jni_http_handler_create(env, http_handler, &native_http_handler)) {
        wkmp_jni_runtime_modules_dispose(env, &native_runtime);
        (*env)->ReleaseByteArrayElements(env, wasm, bytes, JNI_ABORT);
        wkmp_jni_throw_illegal_state(env, "failed to create HTTP handler bridge");
        return 0;
    }
    const wasmtime_kmp_http_handler_t *http_handler_ptr =
        http_handler == NULL ? NULL : &native_http_handler;

    const char *storage_backing = storage_backing_path == NULL
        ? NULL : (*env)->GetStringUTFChars(env, storage_backing_path, NULL);
    const char *storage_guest = storage_guest_path == NULL
        ? NULL : (*env)->GetStringUTFChars(env, storage_guest_path, NULL);
    wasmtime_kmp_storage_t native_storage = {
        .backing_path = storage_backing,
        .guest_path = storage_guest,
        .read_only = storage_read_only == JNI_TRUE,
        .max_bytes = (int64_t) storage_max_bytes,
        .max_entries = (int64_t) storage_max_entries,
        .max_file_bytes = (int64_t) storage_max_file_bytes,
    };
    const wasmtime_kmp_storage_t *storage_ptr =
        storage_backing_path == NULL ? NULL : &native_storage;

    wasmtime_kmp_instance_t *instance = wasmtime_kmp_load_with_runtime(
        (const uint8_t *) bytes,
        (size_t) size,
        native_runtime.modules,
        (size_t) native_runtime.count,
        &limits,
        http_handler_ptr,
        storage_ptr,
        &error
    );
    if (storage_backing != NULL) {
        (*env)->ReleaseStringUTFChars(env, storage_backing_path, storage_backing);
    }
    if (storage_guest != NULL) {
        (*env)->ReleaseStringUTFChars(env, storage_guest_path, storage_guest);
    }
    wkmp_jni_runtime_modules_dispose(env, &native_runtime);
    (*env)->ReleaseByteArrayElements(env, wasm, bytes, JNI_ABORT);

    if (instance == NULL) {
        wkmp_jni_throw_illegal_state(env, error);
        wasmtime_kmp_string_free(error);
        return 0;
    }
    return (jlong) (intptr_t) instance;
}


JNIEXPORT jlong JNICALL
Java_dev_brahmkshatriya_wasmtime_internal_NativeWasmtime_nativeInstantiateWithRuntimeAndImports(
    JNIEnv *env,
    jclass clazz,
    jlong module_handle,
    jobjectArray runtime_module_names,
    jobjectArray runtime_modules,
    jobjectArray import_modules,
    jobjectArray import_names,
    jobjectArray import_parameter_kinds,
    jobjectArray import_result_kinds,
    jobject imports_bridge,
    jlong max_memory_bytes,
    jlong fuel,
    jlong max_execution_millis,
    jlong max_table_elements,
    jint max_host_call_bytes,
    jlong max_output_bytes,
    jint max_http_response_bytes,
    jlong max_wasi_poll_millis,
    jobject http_handler,
    jstring storage_backing_path,
    jstring storage_guest_path,
    jboolean storage_read_only,
    jlong storage_max_bytes,
    jint storage_max_entries,
    jlong storage_max_file_bytes
) {
    (void) clazz;
    wasmtime_kmp_jni_runtime_modules_t native_runtime = {0};
    wasmtime_kmp_jni_host_functions_t native_host = {0};
    if (!wkmp_jni_runtime_modules_create(env, runtime_module_names, runtime_modules, &native_runtime)) {
        wkmp_jni_throw_illegal_state(env, "failed to create runtime module bridge");
        return 0;
    }
    if (!wkmp_jni_host_functions_create(
            env,
            import_modules,
            import_names,
            import_parameter_kinds,
            import_result_kinds,
            &native_host
        )) {
        wkmp_jni_runtime_modules_dispose(env, &native_runtime);
        wkmp_jni_throw_illegal_state(env, "failed to create host import descriptors");
        return 0;
    }

    wasmtime_kmp_http_handler_t native_http_handler = {0};
    if (!wkmp_jni_http_handler_create(env, http_handler, &native_http_handler)) {
        wkmp_jni_host_functions_dispose(&native_host);
        wkmp_jni_runtime_modules_dispose(env, &native_runtime);
        wkmp_jni_throw_illegal_state(env, "failed to create HTTP handler bridge");
        return 0;
    }
    wasmtime_kmp_host_imports_t native_imports = {0};
    if (!wkmp_jni_import_handler_create(env, imports_bridge, &native_imports)) {
        if (native_http_handler.dispose != NULL) {
            native_http_handler.dispose(native_http_handler.user_data);
        }
        wkmp_jni_host_functions_dispose(&native_host);
        wkmp_jni_runtime_modules_dispose(env, &native_runtime);
        wkmp_jni_throw_illegal_state(env, "failed to create host import bridge");
        return 0;
    }

    const char *storage_backing = storage_backing_path == NULL
        ? NULL : (*env)->GetStringUTFChars(env, storage_backing_path, NULL);
    const char *storage_guest = storage_guest_path == NULL
        ? NULL : (*env)->GetStringUTFChars(env, storage_guest_path, NULL);
    wasmtime_kmp_storage_t native_storage = {
        .backing_path = storage_backing,
        .guest_path = storage_guest,
        .read_only = storage_read_only == JNI_TRUE,
        .max_bytes = (int64_t) storage_max_bytes,
        .max_entries = (int64_t) storage_max_entries,
        .max_file_bytes = (int64_t) storage_max_file_bytes,
    };
    const wasmtime_kmp_storage_t *storage_ptr =
        storage_backing_path == NULL ? NULL : &native_storage;
    const wasmtime_kmp_http_handler_t *http_handler_ptr =
        http_handler == NULL ? NULL : &native_http_handler;
    const wasmtime_kmp_host_imports_t *imports_ptr =
        imports_bridge == NULL ? NULL : &native_imports;

    wasmtime_kmp_limits_t limits = {
        .max_memory_bytes = (int64_t) max_memory_bytes,
        .fuel = (uint64_t) fuel,
        .max_execution_millis = (int64_t) max_execution_millis,
        .max_table_elements = (int64_t) max_table_elements,
        .max_host_call_bytes = (int64_t) max_host_call_bytes,
        .max_output_bytes = (int64_t) max_output_bytes,
        .max_http_response_bytes = (int64_t) max_http_response_bytes,
        .max_wasi_poll_millis = (int64_t) max_wasi_poll_millis,
    };

    char *error = NULL;
    wasmtime_kmp_instance_t *instance = wasmtime_kmp_instantiate_with_runtime_and_imports(
        (wasmtime_kmp_module_t *) (intptr_t) module_handle,
        native_runtime.modules,
        (size_t) native_runtime.count,
        native_host.functions,
        (size_t) native_host.count,
        imports_ptr,
        &limits,
        http_handler_ptr,
        storage_ptr,
        &error
    );

    if (storage_backing != NULL) {
        (*env)->ReleaseStringUTFChars(env, storage_backing_path, storage_backing);
    }
    if (storage_guest != NULL) {
        (*env)->ReleaseStringUTFChars(env, storage_guest_path, storage_guest);
    }
    wkmp_jni_host_functions_dispose(&native_host);
    wkmp_jni_runtime_modules_dispose(env, &native_runtime);

    if (instance == NULL) {
        wkmp_jni_throw_illegal_state(env, error);
        wasmtime_kmp_string_free(error);
        return 0;
    }
    return (jlong) (intptr_t) instance;
}

JNIEXPORT jlong JNICALL
Java_dev_brahmkshatriya_wasmtime_internal_NativeWasmtime_nativeLoadWithRuntimeAndImports(
    JNIEnv *env,
    jclass clazz,
    jbyteArray wasm,
    jobjectArray runtime_module_names,
    jobjectArray runtime_modules,
    jobjectArray import_modules,
    jobjectArray import_names,
    jobjectArray import_parameter_kinds,
    jobjectArray import_result_kinds,
    jobject imports_bridge,
    jlong max_memory_bytes,
    jlong fuel,
    jlong max_execution_millis,
    jlong max_table_elements,
    jint max_host_call_bytes,
    jlong max_output_bytes,
    jint max_http_response_bytes,
    jlong max_wasi_poll_millis,
    jobject http_handler,
    jstring storage_backing_path,
    jstring storage_guest_path,
    jboolean storage_read_only,
    jlong storage_max_bytes,
    jint storage_max_entries,
    jlong storage_max_file_bytes
) {
    (void) clazz;
    jsize wasm_size = (*env)->GetArrayLength(env, wasm);
    jbyte *wasm_bytes = (*env)->GetByteArrayElements(env, wasm, NULL);
    if (wasm_bytes == NULL) return 0;

    wasmtime_kmp_jni_runtime_modules_t native_runtime = {0};
    wasmtime_kmp_jni_host_functions_t native_host = {0};
    if (!wkmp_jni_runtime_modules_create(env, runtime_module_names, runtime_modules, &native_runtime)) {
        (*env)->ReleaseByteArrayElements(env, wasm, wasm_bytes, JNI_ABORT);
        wkmp_jni_throw_illegal_state(env, "failed to create runtime module bridge");
        return 0;
    }
    if (!wkmp_jni_host_functions_create(
            env,
            import_modules,
            import_names,
            import_parameter_kinds,
            import_result_kinds,
            &native_host
        )) {
        wkmp_jni_runtime_modules_dispose(env, &native_runtime);
        (*env)->ReleaseByteArrayElements(env, wasm, wasm_bytes, JNI_ABORT);
        wkmp_jni_throw_illegal_state(env, "failed to create host import descriptors");
        return 0;
    }

    wasmtime_kmp_http_handler_t native_http_handler = {0};
    if (!wkmp_jni_http_handler_create(env, http_handler, &native_http_handler)) {
        wkmp_jni_host_functions_dispose(&native_host);
        wkmp_jni_runtime_modules_dispose(env, &native_runtime);
        (*env)->ReleaseByteArrayElements(env, wasm, wasm_bytes, JNI_ABORT);
        wkmp_jni_throw_illegal_state(env, "failed to create HTTP handler bridge");
        return 0;
    }
    wasmtime_kmp_host_imports_t native_imports = {0};
    if (!wkmp_jni_import_handler_create(env, imports_bridge, &native_imports)) {
        if (native_http_handler.dispose != NULL) {
            native_http_handler.dispose(native_http_handler.user_data);
        }
        wkmp_jni_host_functions_dispose(&native_host);
        wkmp_jni_runtime_modules_dispose(env, &native_runtime);
        (*env)->ReleaseByteArrayElements(env, wasm, wasm_bytes, JNI_ABORT);
        wkmp_jni_throw_illegal_state(env, "failed to create host import bridge");
        return 0;
    }

    const char *storage_backing = storage_backing_path == NULL
        ? NULL : (*env)->GetStringUTFChars(env, storage_backing_path, NULL);
    const char *storage_guest = storage_guest_path == NULL
        ? NULL : (*env)->GetStringUTFChars(env, storage_guest_path, NULL);
    wasmtime_kmp_storage_t native_storage = {
        .backing_path = storage_backing,
        .guest_path = storage_guest,
        .read_only = storage_read_only == JNI_TRUE,
        .max_bytes = (int64_t) storage_max_bytes,
        .max_entries = (int64_t) storage_max_entries,
        .max_file_bytes = (int64_t) storage_max_file_bytes,
    };
    const wasmtime_kmp_storage_t *storage_ptr =
        storage_backing_path == NULL ? NULL : &native_storage;
    const wasmtime_kmp_http_handler_t *http_handler_ptr =
        http_handler == NULL ? NULL : &native_http_handler;
    const wasmtime_kmp_host_imports_t *imports_ptr =
        imports_bridge == NULL ? NULL : &native_imports;

    wasmtime_kmp_limits_t limits = {
        .max_memory_bytes = (int64_t) max_memory_bytes,
        .fuel = (uint64_t) fuel,
        .max_execution_millis = (int64_t) max_execution_millis,
        .max_table_elements = (int64_t) max_table_elements,
        .max_host_call_bytes = (int64_t) max_host_call_bytes,
        .max_output_bytes = (int64_t) max_output_bytes,
        .max_http_response_bytes = (int64_t) max_http_response_bytes,
        .max_wasi_poll_millis = (int64_t) max_wasi_poll_millis,
    };

    char *error = NULL;
    wasmtime_kmp_instance_t *instance = wasmtime_kmp_load_with_runtime_and_imports(
        (const uint8_t *) wasm_bytes,
        (size_t) wasm_size,
        native_runtime.modules,
        (size_t) native_runtime.count,
        native_host.functions,
        (size_t) native_host.count,
        imports_ptr,
        &limits,
        http_handler_ptr,
        storage_ptr,
        &error
    );

    if (storage_backing != NULL) {
        (*env)->ReleaseStringUTFChars(env, storage_backing_path, storage_backing);
    }
    if (storage_guest != NULL) {
        (*env)->ReleaseStringUTFChars(env, storage_guest_path, storage_guest);
    }
    wkmp_jni_host_functions_dispose(&native_host);
    wkmp_jni_runtime_modules_dispose(env, &native_runtime);
    (*env)->ReleaseByteArrayElements(env, wasm, wasm_bytes, JNI_ABORT);

    if (instance == NULL) {
        wkmp_jni_throw_illegal_state(env, error);
        wasmtime_kmp_string_free(error);
        return 0;
    }
    return (jlong) (intptr_t) instance;
}


JNIEXPORT jlong JNICALL
Java_dev_brahmkshatriya_wasmtime_internal_NativeWasmtime_nativeResolveFunction(
    JNIEnv *env,
    jclass clazz,
    jlong instance_handle,
    jstring export_name,
    jintArray parameter_kinds,
    jintArray result_kinds
) {
    (void) clazz;
    const char *name = (*env)->GetStringUTFChars(env, export_name, NULL);
    if (name == NULL) return 0;

    jsize parameter_count = (*env)->GetArrayLength(env, parameter_kinds);
    jsize result_count = (*env)->GetArrayLength(env, result_kinds);
    jint *parameters = parameter_count > 0
        ? (*env)->GetIntArrayElements(env, parameter_kinds, NULL) : NULL;
    jint *results = result_count > 0
        ? (*env)->GetIntArrayElements(env, result_kinds, NULL) : NULL;
    if ((parameter_count > 0 && parameters == NULL)
        || (result_count > 0 && results == NULL)) {
        if (parameters != NULL) {
            (*env)->ReleaseIntArrayElements(env, parameter_kinds, parameters, JNI_ABORT);
        }
        if (results != NULL) {
            (*env)->ReleaseIntArrayElements(env, result_kinds, results, JNI_ABORT);
        }
        (*env)->ReleaseStringUTFChars(env, export_name, name);
        return 0;
    }

    char *error = NULL;
    wasmtime_kmp_func_t *function = wasmtime_kmp_resolve_func(
        (wasmtime_kmp_instance_t *) (intptr_t) instance_handle,
        name,
        (const int32_t *) parameters,
        (size_t) parameter_count,
        (const int32_t *) results,
        (size_t) result_count,
        &error
    );

    if (parameters != NULL) {
        (*env)->ReleaseIntArrayElements(env, parameter_kinds, parameters, JNI_ABORT);
    }
    if (results != NULL) {
        (*env)->ReleaseIntArrayElements(env, result_kinds, results, JNI_ABORT);
    }
    (*env)->ReleaseStringUTFChars(env, export_name, name);

    if (function == NULL) {
        wkmp_jni_throw_illegal_state(env, error);
        wasmtime_kmp_string_free(error);
        return 0;
    }
    return (jlong) (intptr_t) function;
}

JNIEXPORT jlongArray JNICALL
Java_dev_brahmkshatriya_wasmtime_internal_NativeWasmtime_nativeCallResolvedFunction(
    JNIEnv *env,
    jclass clazz,
    jlong function_handle,
    jlongArray argument_bits
) {
    (void) clazz;
    wasmtime_kmp_func_t *function =
        (wasmtime_kmp_func_t *) (intptr_t) function_handle;
    if (function == NULL) {
        wkmp_jni_throw_illegal_state(env, "Wasmtime function is closed");
        return NULL;
    }

    jsize argument_count = (*env)->GetArrayLength(env, argument_bits);
    if ((size_t) argument_count != function->parameter_count) {
        wkmp_jni_throw_illegal_state(env, "function argument count mismatch");
        return NULL;
    }

    wasmtime_kmp_value_t *arguments = argument_count > 0
        ? calloc((size_t) argument_count, sizeof(*arguments)) : NULL;
    wasmtime_kmp_value_t *results = function->result_count > 0
        ? calloc(function->result_count, sizeof(*results)) : NULL;
    if ((argument_count > 0 && arguments == NULL)
        || (function->result_count > 0 && results == NULL)) {
        free(arguments);
        free(results);
        wkmp_jni_throw_illegal_state(env, "out of memory");
        return NULL;
    }

    if (argument_count > 0) {
        jlong *bits = (*env)->GetLongArrayElements(env, argument_bits, NULL);
        if (bits == NULL) {
            free(arguments);
            free(results);
            return NULL;
        }
        for (jsize index = 0; index < argument_count; index++) {
            arguments[index].kind = function->parameter_kinds[index];
            arguments[index].bits = (uint64_t) bits[index];
        }
        (*env)->ReleaseLongArrayElements(env, argument_bits, bits, JNI_ABORT);
    }

    char *error = NULL;
    int ok = wasmtime_kmp_func_call(
        function,
        arguments,
        (size_t) argument_count,
        results,
        function->result_count,
        &error
    );
    free(arguments);
    if (!ok) {
        free(results);
        wkmp_jni_throw_illegal_state(env, error);
        wasmtime_kmp_string_free(error);
        return NULL;
    }

    jlongArray out = (*env)->NewLongArray(env, (jsize) function->result_count);
    if (out == NULL) {
        free(results);
        return NULL;
    }
    if (function->result_count > 0) {
        jlong *bits = malloc(function->result_count * sizeof(*bits));
        if (bits == NULL) {
            free(results);
            (*env)->DeleteLocalRef(env, out);
            wkmp_jni_throw_illegal_state(env, "out of memory");
            return NULL;
        }
        for (size_t index = 0; index < function->result_count; index++) {
            bits[index] = (jlong) results[index].bits;
        }
        (*env)->SetLongArrayRegion(env, out, 0, (jsize) function->result_count, bits);
        free(bits);
    }
    free(results);
    return out;
}

JNIEXPORT void JNICALL
Java_dev_brahmkshatriya_wasmtime_internal_NativeWasmtime_nativeGenericFunctionClose(
    JNIEnv *env,
    jclass clazz,
    jlong function_handle
) {
    (void) env;
    (void) clazz;
    wasmtime_kmp_func_close((wasmtime_kmp_func_t *) (intptr_t) function_handle);
}

static jint jni_memory_size(
    JNIEnv *env,
    wasmtime_kmp_instance_t *instance,
    const char *name
) {
    size_t size = 0;
    char *error = NULL;
    if (!wasmtime_kmp_memory_size(instance, name, &size, &error)) {
        wkmp_jni_throw_illegal_state(env, error);
        wasmtime_kmp_string_free(error);
        return 0;
    }
    if (size > INT32_MAX) {
        wkmp_jni_throw_illegal_state(env, "Wasm memory is too large for JVM ByteArray access");
        return 0;
    }
    return (jint) size;
}

JNIEXPORT jint JNICALL
Java_dev_brahmkshatriya_wasmtime_internal_NativeWasmtime_nativeMemorySize(
    JNIEnv *env,
    jclass clazz,
    jlong instance_handle,
    jstring export_name
) {
    (void) clazz;
    const char *name = (*env)->GetStringUTFChars(env, export_name, NULL);
    if (name == NULL) return 0;
    jint size = jni_memory_size(
        env,
        (wasmtime_kmp_instance_t *) (intptr_t) instance_handle,
        name
    );
    (*env)->ReleaseStringUTFChars(env, export_name, name);
    return size;
}

JNIEXPORT jbyteArray JNICALL
Java_dev_brahmkshatriya_wasmtime_internal_NativeWasmtime_nativeMemoryRead(
    JNIEnv *env,
    jclass clazz,
    jlong instance_handle,
    jstring export_name,
    jint offset,
    jint length
) {
    (void) clazz;
    if (offset < 0 || length < 0) {
        wkmp_jni_throw_illegal_state(env, "memory offset/length must be non-negative");
        return NULL;
    }
    const char *name = (*env)->GetStringUTFChars(env, export_name, NULL);
    if (name == NULL) return NULL;
    jbyteArray out = (*env)->NewByteArray(env, length);
    if (out == NULL) {
        (*env)->ReleaseStringUTFChars(env, export_name, name);
        return NULL;
    }

    jbyte *bytes = length > 0 ? (*env)->GetByteArrayElements(env, out, NULL) : NULL;
    if (length > 0 && bytes == NULL) {
        (*env)->ReleaseStringUTFChars(env, export_name, name);
        (*env)->DeleteLocalRef(env, out);
        return NULL;
    }

    char *error = NULL;
    int ok = wasmtime_kmp_memory_read(
        (wasmtime_kmp_instance_t *) (intptr_t) instance_handle,
        name,
        (size_t) offset,
        (uint8_t *) bytes,
        (size_t) length,
        &error
    );
    if (bytes != NULL) (*env)->ReleaseByteArrayElements(env, out, bytes, 0);
    (*env)->ReleaseStringUTFChars(env, export_name, name);
    if (!ok) {
        (*env)->DeleteLocalRef(env, out);
        wkmp_jni_throw_illegal_state(env, error);
        wasmtime_kmp_string_free(error);
        return NULL;
    }
    return out;
}

JNIEXPORT void JNICALL
Java_dev_brahmkshatriya_wasmtime_internal_NativeWasmtime_nativeMemoryWrite(
    JNIEnv *env,
    jclass clazz,
    jlong instance_handle,
    jstring export_name,
    jint offset,
    jbyteArray source
) {
    (void) clazz;
    if (offset < 0) {
        wkmp_jni_throw_illegal_state(env, "memory offset must be non-negative");
        return;
    }
    const char *name = (*env)->GetStringUTFChars(env, export_name, NULL);
    if (name == NULL) return;
    jsize length = (*env)->GetArrayLength(env, source);
    jbyte *bytes = length > 0 ? (*env)->GetByteArrayElements(env, source, NULL) : NULL;
    if (length > 0 && bytes == NULL) {
        (*env)->ReleaseStringUTFChars(env, export_name, name);
        return;
    }
    char *error = NULL;
    int ok = wasmtime_kmp_memory_write(
        (wasmtime_kmp_instance_t *) (intptr_t) instance_handle,
        name,
        (size_t) offset,
        (const uint8_t *) bytes,
        (size_t) length,
        &error
    );
    if (bytes != NULL) (*env)->ReleaseByteArrayElements(env, source, bytes, JNI_ABORT);
    (*env)->ReleaseStringUTFChars(env, export_name, name);
    if (!ok) {
        wkmp_jni_throw_illegal_state(env, error);
        wasmtime_kmp_string_free(error);
    }
}

JNIEXPORT void JNICALL
Java_dev_brahmkshatriya_wasmtime_internal_NativeWasmtime_nativeMemoryReadInto(
    JNIEnv *env,
    jclass clazz,
    jlong instance_handle,
    jstring export_name,
    jint offset,
    jbyteArray destination,
    jint destination_offset,
    jint length
) {
    (void) clazz;
    if (offset < 0 || destination_offset < 0 || length < 0) {
        wkmp_jni_throw_illegal_state(env, "memory offset/length must be non-negative");
        return;
    }
    jsize dst_len = (*env)->GetArrayLength(env, destination);
    if (destination_offset > dst_len || length > dst_len - destination_offset) {
        wkmp_jni_throw_illegal_state(env, "destination array range is out of bounds");
        return;
    }
    const char *name = (*env)->GetStringUTFChars(env, export_name, NULL);
    if (name == NULL) return;

    wasmtime_kmp_instance_t *instance = (wasmtime_kmp_instance_t *) (intptr_t) instance_handle;
    char *error = NULL;
    if (!wasmtime_kmp_instance_enter(instance, &error)) {
        (*env)->ReleaseStringUTFChars(env, export_name, name);
        wkmp_jni_throw_illegal_state(env, error);
        wasmtime_kmp_string_free(error);
        return;
    }
    wasmtime_context_t *context = NULL;
    wasmtime_memory_t memory;
    uint8_t *data = NULL;
    int ok = wkmp_instance_export_memory(instance, name, &context, &memory, &error)
        && wkmp_memory_range(context, &memory, (size_t) offset, (size_t) length, &data, &error);
    if (ok && length > 0) {
        (*env)->SetByteArrayRegion(env, destination, destination_offset, length, (const jbyte *) data);
    }
    wasmtime_kmp_instance_leave(instance);
    (*env)->ReleaseStringUTFChars(env, export_name, name);
    if (!ok) {
        wkmp_jni_throw_illegal_state(env, error);
        wasmtime_kmp_string_free(error);
    }
}

JNIEXPORT void JNICALL
Java_dev_brahmkshatriya_wasmtime_internal_NativeWasmtime_nativeMemoryWriteFrom(
    JNIEnv *env,
    jclass clazz,
    jlong instance_handle,
    jstring export_name,
    jint offset,
    jbyteArray source,
    jint source_offset,
    jint length
) {
    (void) clazz;
    if (offset < 0 || source_offset < 0 || length < 0) {
        wkmp_jni_throw_illegal_state(env, "memory offset/length must be non-negative");
        return;
    }
    jsize src_len = (*env)->GetArrayLength(env, source);
    if (source_offset > src_len || length > src_len - source_offset) {
        wkmp_jni_throw_illegal_state(env, "source array range is out of bounds");
        return;
    }
    const char *name = (*env)->GetStringUTFChars(env, export_name, NULL);
    if (name == NULL) return;

    wasmtime_kmp_instance_t *instance = (wasmtime_kmp_instance_t *) (intptr_t) instance_handle;
    char *error = NULL;
    if (!wasmtime_kmp_instance_enter(instance, &error)) {
        (*env)->ReleaseStringUTFChars(env, export_name, name);
        wkmp_jni_throw_illegal_state(env, error);
        wasmtime_kmp_string_free(error);
        return;
    }
    wasmtime_context_t *context = NULL;
    wasmtime_memory_t memory;
    uint8_t *data = NULL;
    int ok = wkmp_instance_export_memory(instance, name, &context, &memory, &error)
        && wkmp_memory_range(context, &memory, (size_t) offset, (size_t) length, &data, &error);
    if (ok && length > 0) {
        (*env)->GetByteArrayRegion(env, source, source_offset, length, (jbyte *) data);
    }
    wasmtime_kmp_instance_leave(instance);
    (*env)->ReleaseStringUTFChars(env, export_name, name);
    if (!ok) {
        wkmp_jni_throw_illegal_state(env, error);
        wasmtime_kmp_string_free(error);
    }
}

JNIEXPORT jint JNICALL
Java_dev_brahmkshatriya_wasmtime_internal_NativeWasmtime_nativeCallerMemorySize(
    JNIEnv *env,
    jclass clazz,
    jlong caller_handle,
    jstring export_name
) {
    (void) clazz;
    const char *name = (*env)->GetStringUTFChars(env, export_name, NULL);
    if (name == NULL) return 0;
    size_t size = 0;
    char *error = NULL;
    int ok = wasmtime_kmp_caller_memory_size(
        (wasmtime_kmp_caller_t *) (intptr_t) caller_handle,
        name,
        &size,
        &error
    );
    (*env)->ReleaseStringUTFChars(env, export_name, name);
    if (!ok) {
        wkmp_jni_throw_illegal_state(env, error);
        wasmtime_kmp_string_free(error);
        return 0;
    }
    if (size > INT32_MAX) {
        wkmp_jni_throw_illegal_state(env, "Wasm memory is too large for JVM ByteArray access");
        return 0;
    }
    return (jint) size;
}

JNIEXPORT jbyteArray JNICALL
Java_dev_brahmkshatriya_wasmtime_internal_NativeWasmtime_nativeCallerMemoryRead(
    JNIEnv *env,
    jclass clazz,
    jlong caller_handle,
    jstring export_name,
    jint offset,
    jint length
) {
    (void) clazz;
    if (offset < 0 || length < 0) {
        wkmp_jni_throw_illegal_state(env, "memory offset/length must be non-negative");
        return NULL;
    }
    const char *name = (*env)->GetStringUTFChars(env, export_name, NULL);
    if (name == NULL) return NULL;
    jbyteArray out = (*env)->NewByteArray(env, length);
    if (out == NULL) {
        (*env)->ReleaseStringUTFChars(env, export_name, name);
        return NULL;
    }
    jbyte *bytes = length > 0 ? (*env)->GetByteArrayElements(env, out, NULL) : NULL;
    if (length > 0 && bytes == NULL) {
        (*env)->ReleaseStringUTFChars(env, export_name, name);
        (*env)->DeleteLocalRef(env, out);
        return NULL;
    }
    char *error = NULL;
    int ok = wasmtime_kmp_caller_memory_read(
        (wasmtime_kmp_caller_t *) (intptr_t) caller_handle,
        name,
        (size_t) offset,
        (uint8_t *) bytes,
        (size_t) length,
        &error
    );
    if (bytes != NULL) (*env)->ReleaseByteArrayElements(env, out, bytes, 0);
    (*env)->ReleaseStringUTFChars(env, export_name, name);
    if (!ok) {
        (*env)->DeleteLocalRef(env, out);
        wkmp_jni_throw_illegal_state(env, error);
        wasmtime_kmp_string_free(error);
        return NULL;
    }
    return out;
}

JNIEXPORT void JNICALL
Java_dev_brahmkshatriya_wasmtime_internal_NativeWasmtime_nativeCallerMemoryWrite(
    JNIEnv *env,
    jclass clazz,
    jlong caller_handle,
    jstring export_name,
    jint offset,
    jbyteArray source
) {
    (void) clazz;
    if (offset < 0) {
        wkmp_jni_throw_illegal_state(env, "memory offset must be non-negative");
        return;
    }
    const char *name = (*env)->GetStringUTFChars(env, export_name, NULL);
    if (name == NULL) return;
    jsize length = (*env)->GetArrayLength(env, source);
    jbyte *bytes = length > 0 ? (*env)->GetByteArrayElements(env, source, NULL) : NULL;
    if (length > 0 && bytes == NULL) {
        (*env)->ReleaseStringUTFChars(env, export_name, name);
        return;
    }
    char *error = NULL;
    int ok = wasmtime_kmp_caller_memory_write(
        (wasmtime_kmp_caller_t *) (intptr_t) caller_handle,
        name,
        (size_t) offset,
        (const uint8_t *) bytes,
        (size_t) length,
        &error
    );
    if (bytes != NULL) (*env)->ReleaseByteArrayElements(env, source, bytes, JNI_ABORT);
    (*env)->ReleaseStringUTFChars(env, export_name, name);
    if (!ok) {
        wkmp_jni_throw_illegal_state(env, error);
        wasmtime_kmp_string_free(error);
    }
}

JNIEXPORT jint JNICALL
Java_dev_brahmkshatriya_wasmtime_internal_NativeWasmtime_nativeCallI32(
    JNIEnv *env,
    jclass clazz,
    jlong handle,
    jstring export_name,
    jint first,
    jint second
) {
    (void) clazz;
    const char *name = (*env)->GetStringUTFChars(env, export_name, NULL);
    if (name == NULL) return 0;

    int32_t result = 0;
    char *error = NULL;
    int ok = wasmtime_kmp_call_i32_2(
        (wasmtime_kmp_instance_t *) (intptr_t) handle,
        name,
        first,
        second,
        &result,
        &error
    );
    (*env)->ReleaseStringUTFChars(env, export_name, name);

    if (!ok) {
        wkmp_jni_throw_illegal_state(env, error);
        wasmtime_kmp_string_free(error);
        return 0;
    }
    return (jint) result;
}

JNIEXPORT jlong JNICALL
Java_dev_brahmkshatriya_wasmtime_internal_NativeWasmtime_nativeResolveI32(
    JNIEnv *env,
    jclass clazz,
    jlong handle,
    jstring export_name
) {
    (void) clazz;
    const char *name = (*env)->GetStringUTFChars(env, export_name, NULL);
    if (name == NULL) return 0;

    char *error = NULL;
    wasmtime_kmp_func_i32_2_t *function = wasmtime_kmp_resolve_i32_2(
        (wasmtime_kmp_instance_t *) (intptr_t) handle,
        name,
        &error
    );
    (*env)->ReleaseStringUTFChars(env, export_name, name);

    if (function == NULL) {
        wkmp_jni_throw_illegal_state(env, error);
        wasmtime_kmp_string_free(error);
        return 0;
    }
    return (jlong) (intptr_t) function;
}

JNIEXPORT jint JNICALL
Java_dev_brahmkshatriya_wasmtime_internal_NativeWasmtime_nativeCallResolvedI32(
    JNIEnv *env,
    jclass clazz,
    jlong function_handle,
    jint first,
    jint second
) {
    (void) clazz;
    int32_t result = 0;
    char *error = NULL;
    int ok = wasmtime_kmp_func_i32_2_call_managed(
        (wasmtime_kmp_func_i32_2_t *) (intptr_t) function_handle,
        first,
        second,
        &result,
        &error
    );
    if (!ok) {
        wkmp_jni_throw_illegal_state(env, error);
        wasmtime_kmp_string_free(error);
        return 0;
    }
    return (jint) result;
}

JNIEXPORT jlong JNICALL
Java_dev_brahmkshatriya_wasmtime_internal_NativeWasmtime_nativeCallResolvedI32AsyncStart(
    JNIEnv *env,
    jclass clazz,
    jlong function_handle,
    jint first,
    jint second
) {
    (void) clazz;
    char *error = NULL;
    wasmtime_kmp_func_i32_2_future_t *future =
        wasmtime_kmp_func_i32_2_call_async_start(
            (wasmtime_kmp_func_i32_2_t *) (intptr_t) function_handle,
            first,
            second,
            &error
        );
    if (future == NULL) {
        wkmp_jni_throw_illegal_state(env, error);
        wasmtime_kmp_string_free(error);
        return 0;
    }
    return (jlong) (intptr_t) future;
}

JNIEXPORT jlong JNICALL
Java_dev_brahmkshatriya_wasmtime_internal_NativeWasmtime_nativeCallResolvedI32AsyncPoll(
    JNIEnv *env,
    jclass clazz,
    jlong future_handle
) {
    (void) clazz;
    int32_t result = 0;
    char *error = NULL;
    int status = wasmtime_kmp_func_i32_2_call_async_poll(
        (wasmtime_kmp_func_i32_2_future_t *) (intptr_t) future_handle,
        &result,
        &error
    );
    if (status < 0) {
        wkmp_jni_throw_illegal_state(env, error);
        wasmtime_kmp_string_free(error);
        return 0;
    }
    if (status == 0) return INT64_MIN;
    return (jlong) result;
}

JNIEXPORT void JNICALL
Java_dev_brahmkshatriya_wasmtime_internal_NativeWasmtime_nativeCallResolvedI32AsyncClose(
    JNIEnv *env,
    jclass clazz,
    jlong future_handle
) {
    (void) env;
    (void) clazz;
    wasmtime_kmp_func_i32_2_call_async_close(
        (wasmtime_kmp_func_i32_2_future_t *) (intptr_t) future_handle
    );
}

JNIEXPORT void JNICALL
Java_dev_brahmkshatriya_wasmtime_internal_NativeWasmtime_nativeFunctionClose(
    JNIEnv *env,
    jclass clazz,
    jlong function_handle
) {
    (void) env;
    (void) clazz;
    wasmtime_kmp_func_i32_2_close(
        (wasmtime_kmp_func_i32_2_t *) (intptr_t) function_handle
    );
}

JNIEXPORT void JNICALL
Java_dev_brahmkshatriya_wasmtime_internal_NativeWasmtime_nativeSetDeadlinePaused(
    JNIEnv *env,
    jclass clazz,
    jlong handle,
    jboolean paused
) {
    (void) env;
    (void) clazz;
    wasmtime_kmp_instance_set_deadline_paused(
        (wasmtime_kmp_instance_t *) (intptr_t) handle,
        paused == JNI_TRUE ? 1 : 0
    );
}

JNIEXPORT void JNICALL
Java_dev_brahmkshatriya_wasmtime_internal_NativeWasmtime_nativeClose(
    JNIEnv *env,
    jclass clazz,
    jlong handle
) {
    (void) env;
    (void) clazz;
    wasmtime_kmp_close((wasmtime_kmp_instance_t *) (intptr_t) handle);
}

#endif
