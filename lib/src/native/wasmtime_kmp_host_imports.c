#include "wasmtime_kmp_internal.h"

static int kmp_kind_to_wasm_kind(int32_t kind, wasm_valkind_t *out) {
    switch (kind) {
        case WASMTIME_KMP_I32: *out = WASM_I32; return 1;
        case WASMTIME_KMP_I64: *out = WASM_I64; return 1;
        case WASMTIME_KMP_F32: *out = WASM_F32; return 1;
        case WASMTIME_KMP_F64: *out = WASM_F64; return 1;
        default: return 0;
    }
}

static wasm_valtype_t *kmp_new_valtype(int32_t kind) {
    switch (kind) {
        case WASMTIME_KMP_I32: return wasm_valtype_new_i32();
        case WASMTIME_KMP_I64: return wasm_valtype_new_i64();
        case WASMTIME_KMP_F32: return wasm_valtype_new_f32();
        case WASMTIME_KMP_F64: return wasm_valtype_new_f64();
        default: return NULL;
    }
}

static wasm_functype_t *kmp_new_functype(
    const int32_t *parameter_kinds,
    size_t parameter_count,
    const int32_t *result_kinds,
    size_t result_count
) {
    wasm_valtype_vec_t params;
    wasm_valtype_vec_t results;
    wasm_valtype_vec_new_uninitialized(&params, parameter_count);
    wasm_valtype_vec_new_uninitialized(&results, result_count);
    if ((parameter_count > 0 && params.data == NULL)
        || (result_count > 0 && results.data == NULL)) {
        wasm_valtype_vec_delete(&params);
        wasm_valtype_vec_delete(&results);
        return NULL;
    }
    for (size_t index = 0; index < parameter_count; index++) {
        params.data[index] = kmp_new_valtype(parameter_kinds[index]);
        if (params.data[index] == NULL) {
            wasm_valtype_vec_delete(&params);
            wasm_valtype_vec_delete(&results);
            return NULL;
        }
    }
    for (size_t index = 0; index < result_count; index++) {
        results.data[index] = kmp_new_valtype(result_kinds[index]);
        if (results.data[index] == NULL) {
            wasm_valtype_vec_delete(&params);
            wasm_valtype_vec_delete(&results);
            return NULL;
        }
    }
    return wasm_functype_new(&params, &results);
}

int wkmp_function_type_matches(
    const wasm_functype_t *type,
    const int32_t *parameter_kinds,
    size_t parameter_count,
    const int32_t *result_kinds,
    size_t result_count
) {
    const wasm_valtype_vec_t *params = wasm_functype_params(type);
    const wasm_valtype_vec_t *results = wasm_functype_results(type);
    if (params->size != parameter_count || results->size != result_count) return 0;
    for (size_t index = 0; index < parameter_count; index++) {
        wasm_valkind_t expected;
        if (!kmp_kind_to_wasm_kind(parameter_kinds[index], &expected)
            || wasm_valtype_kind(params->data[index]) != expected) return 0;
    }
    for (size_t index = 0; index < result_count; index++) {
        wasm_valkind_t expected;
        if (!kmp_kind_to_wasm_kind(result_kinds[index], &expected)
            || wasm_valtype_kind(results->data[index]) != expected) return 0;
    }
    return 1;
}

int wkmp_value_from_wasmtime(
    const wasmtime_val_t *source,
    wasmtime_kmp_value_t *target
) {
    target->kind = (int32_t) source->kind;
    switch (source->kind) {
        case WASMTIME_I32:
            target->bits = (uint32_t) source->of.i32;
            return 1;
        case WASMTIME_I64:
            target->bits = (uint64_t) source->of.i64;
            return 1;
        case WASMTIME_F32: {
            uint32_t bits = 0;
            memcpy(&bits, &source->of.f32, sizeof(bits));
            target->bits = bits;
            return 1;
        }
        case WASMTIME_F64: {
            uint64_t bits = 0;
            memcpy(&bits, &source->of.f64, sizeof(bits));
            target->bits = bits;
            return 1;
        }
        default:
            return 0;
    }
}

int wkmp_value_to_wasmtime(
    const wasmtime_kmp_value_t *source,
    int32_t expected_kind,
    wasmtime_val_t *target
) {
    if (source->kind != expected_kind) return 0;
    target->kind = (wasmtime_valkind_t) expected_kind;
    switch (expected_kind) {
        case WASMTIME_KMP_I32:
            target->of.i32 = (int32_t) (uint32_t) source->bits;
            return 1;
        case WASMTIME_KMP_I64:
            target->of.i64 = (int64_t) source->bits;
            return 1;
        case WASMTIME_KMP_F32: {
            uint32_t bits = (uint32_t) source->bits;
            memcpy(&target->of.f32, &bits, sizeof(bits));
            return 1;
        }
        case WASMTIME_KMP_F64:
            memcpy(&target->of.f64, &source->bits, sizeof(source->bits));
            return 1;
        default:
            return 0;
    }
}

void wkmp_host_function_env_delete(wasmtime_kmp_host_function_env_t *env) {
    if (env == NULL) return;
    free(env->result_kinds);
    free(env);
}

static wasm_trap_t *custom_host_function_callback(
    void *env_ptr,
    wasmtime_caller_t *caller,
    const wasmtime_val_t *arguments,
    size_t argument_count,
    wasmtime_val_t *results,
    size_t result_count
) {
    wasmtime_kmp_host_function_env_t *env = env_ptr;
    if (env == NULL || env->imports == NULL || env->imports->invoke == NULL) {
        return wasmtime_trap_new("host import callback is unavailable", 35);
    }

    wasmtime_kmp_value_t *converted_arguments = argument_count > 0
        ? calloc(argument_count, sizeof(*converted_arguments)) : NULL;
    wasmtime_kmp_value_t *converted_results = result_count > 0
        ? calloc(result_count, sizeof(*converted_results)) : NULL;
    if ((argument_count > 0 && converted_arguments == NULL)
        || (result_count > 0 && converted_results == NULL)) {
        free(converted_arguments);
        free(converted_results);
        return wasmtime_trap_new("out of memory", 13);
    }

    for (size_t index = 0; index < argument_count; index++) {
        if (!wkmp_value_from_wasmtime(&arguments[index], &converted_arguments[index])) {
            free(converted_arguments);
            free(converted_results);
            return wasmtime_trap_new("unsupported host import argument type", 37);
        }
    }
    for (size_t index = 0; index < result_count; index++) {
        converted_results[index].kind = env->result_kinds[index];
    }

    wasmtime_kmp_caller_t wrapped = { .value = caller };
    char *callback_error = NULL;
    int ok = env->imports->invoke(
        env->imports->user_data,
        env->function_index,
        &wrapped,
        converted_arguments,
        argument_count,
        converted_results,
        result_count,
        &callback_error
    );
    if (!ok) {
        const char *message = callback_error != NULL ? callback_error : "host import failed";
        wasm_trap_t *trap = wasmtime_trap_new(message, strlen(message));
        free(callback_error);
        free(converted_arguments);
        free(converted_results);
        return trap;
    }

    for (size_t index = 0; index < result_count; index++) {
        if (!wkmp_value_to_wasmtime(
                &converted_results[index],
                env->result_kinds[index],
                &results[index]
            )) {
            free(converted_arguments);
            free(converted_results);
            return wasmtime_trap_new("host import returned an invalid result type", 43);
        }
    }

    free(callback_error);
    free(converted_arguments);
    free(converted_results);
    return NULL;
}

wasmtime_error_t *wkmp_define_custom_host_imports(
    wasmtime_linker_t *linker,
    wasmtime_kmp_instance_t *instance,
    const wasmtime_kmp_host_function_t *functions,
    size_t function_count
) {
    if (function_count == 0) return NULL;
    if (functions == NULL || instance->host_imports.invoke == NULL) {
        return wasmtime_error_new("host import definitions require a callback");
    }

    instance->host_function_envs = calloc(
        function_count,
        sizeof(*instance->host_function_envs)
    );
    if (instance->host_function_envs == NULL) {
        return wasmtime_error_new("out of memory");
    }
    instance->host_function_env_count = function_count;

    for (size_t index = 0; index < function_count; index++) {
        const wasmtime_kmp_host_function_t *function = &functions[index];
        if (function->module == NULL || function->name == NULL) {
            return wasmtime_error_new("host import name must not be null");
        }
        wasm_functype_t *type = kmp_new_functype(
            function->parameter_kinds,
            function->parameter_count,
            function->result_kinds,
            function->result_count
        );
        if (type == NULL) {
            return wasmtime_error_new("invalid host import function type");
        }

        wasmtime_kmp_host_function_env_t *env = calloc(1, sizeof(*env));
        if (env == NULL) {
            wasm_functype_delete(type);
            return wasmtime_error_new("out of memory");
        }
        env->imports = &instance->host_imports;
        env->function_index = function->function_index;
        env->result_count = function->result_count;
        if (function->result_count > 0) {
            env->result_kinds = malloc(function->result_count * sizeof(int32_t));
            if (env->result_kinds == NULL) {
                wkmp_host_function_env_delete(env);
                wasm_functype_delete(type);
                return wasmtime_error_new("out of memory");
            }
            memcpy(
                env->result_kinds,
                function->result_kinds,
                function->result_count * sizeof(int32_t)
            );
        }
        instance->host_function_envs[index] = env;

        wasmtime_error_t *error = wasmtime_linker_define_func(
            linker,
            function->module,
            strlen(function->module),
            function->name,
            strlen(function->name),
            type,
            custom_host_function_callback,
            env,
            NULL
        );
        wasm_functype_delete(type);
        if (error != NULL) return error;
    }
    return NULL;
}


