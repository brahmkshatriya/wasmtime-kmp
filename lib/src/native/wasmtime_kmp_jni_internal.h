#ifndef WASMTIME_KMP_JNI_INTERNAL_H
#define WASMTIME_KMP_JNI_INTERNAL_H

#include "wasmtime_kmp_internal.h"

#if defined(__ANDROID__) || defined(WASMTIME_KMP_JNI)
#include <jni.h>
#include <poll.h>

typedef struct wasmtime_kmp_jni_runtime_modules {
    jsize count;
    wasmtime_kmp_linked_module_t *modules;
    jstring *names;
    const char **name_chars;
    jbyteArray *wasm_arrays;
    jbyte **wasm_bytes;
} wasmtime_kmp_jni_runtime_modules_t;

typedef struct wasmtime_kmp_jni_host_functions {
    jsize count;
    wasmtime_kmp_host_function_t *functions;
    char **modules;
    char **names;
    int32_t **parameter_kinds;
    int32_t **result_kinds;
} wasmtime_kmp_jni_host_functions_t;

int wkmp_jni_http_handler_create(
    JNIEnv *env,
    jobject bridge,
    wasmtime_kmp_http_handler_t *handler_out
);
void wkmp_jni_throw_illegal_state(JNIEnv *env, const char *message);
void wkmp_jni_runtime_modules_dispose(
    JNIEnv *env,
    wasmtime_kmp_jni_runtime_modules_t *runtime
);
int wkmp_jni_runtime_modules_create(
    JNIEnv *env,
    jobjectArray names,
    jobjectArray wasm_arrays,
    wasmtime_kmp_jni_runtime_modules_t *runtime
);
void wkmp_jni_host_functions_dispose(wasmtime_kmp_jni_host_functions_t *host);
int wkmp_jni_host_functions_create(
    JNIEnv *env,
    jobjectArray modules,
    jobjectArray names,
    jobjectArray parameter_kinds,
    jobjectArray result_kinds,
    wasmtime_kmp_jni_host_functions_t *host
);
int wkmp_jni_import_handler_create(
    JNIEnv *env,
    jobject bridge,
    wasmtime_kmp_host_imports_t *imports_out
);
#endif

#endif
