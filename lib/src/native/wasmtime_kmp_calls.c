#include "wasmtime_kmp_internal.h"

int wasmtime_kmp_call_i32_2(
    wasmtime_kmp_instance_t *instance,
    const char *export_name,
    int32_t first,
    int32_t second,
    int32_t *result_out,
    char **error_out
) {
    if (error_out != NULL) *error_out = NULL;
    wasmtime_kmp_func_i32_2_t *function = wasmtime_kmp_resolve_i32_2(
        instance, export_name, error_out
    );
    if (function == NULL) return 0;
    int ok = wasmtime_kmp_func_i32_2_call(
        function, first, second, result_out, error_out
    );
    wasmtime_kmp_func_i32_2_close(function);
    return ok;
}

wasmtime_kmp_func_i32_2_t *wasmtime_kmp_resolve_i32_2(
    wasmtime_kmp_instance_t *instance,
    const char *export_name,
    char **error_out
) {
    if (error_out != NULL) *error_out = NULL;
    if (instance == NULL || export_name == NULL) {
        wkmp_set_error(error_out, wkmp_copy_cstr("invalid resolve arguments"));
        return NULL;
    }
    if (!wasmtime_kmp_instance_enter(instance, error_out)) return NULL;

    wasmtime_context_t *context = wasmtime_store_context(instance->store);
    wasmtime_extern_t item;
    size_t export_name_len = strlen(export_name);
    int found = wasmtime_instance_export_get(
        context,
        &instance->instance,
        export_name,
        export_name_len,
        &item
    );
    if (!found && strncmp(export_name, "__wasmtime_extension_", 21) == 0) {
        for (size_t i = instance->linked_instance_count; i > 0; i--) {
            if (wasmtime_instance_export_get(
                    context,
                    &instance->linked_instances[i - 1],
                    export_name,
                    export_name_len,
                    &item
                )) {
                found = 1;
                break;
            }
        }
    }
    if (!found) {
        wasmtime_kmp_instance_leave(instance);
        wkmp_set_error(error_out, wkmp_copy_cstr("export not found"));
        return NULL;
    }
    if (item.kind != WASMTIME_EXTERN_FUNC) {
        wasmtime_extern_delete(&item);
        wasmtime_kmp_instance_leave(instance);
        wkmp_set_error(error_out, wkmp_copy_cstr("export is not a function"));
        return NULL;
    }

    wasm_functype_t *type = wasmtime_func_type(context, &item.of.func);
    if (type == NULL) {
        wasmtime_extern_delete(&item);
        wasmtime_kmp_instance_leave(instance);
        wkmp_set_error(error_out, wkmp_copy_cstr("failed to inspect function type"));
        return NULL;
    }
    const wasm_valtype_vec_t *params = wasm_functype_params(type);
    const wasm_valtype_vec_t *results = wasm_functype_results(type);
    int valid = params->size == 2
        && results->size == 1
        && wasm_valtype_kind(params->data[0]) == WASM_I32
        && wasm_valtype_kind(params->data[1]) == WASM_I32
        && wasm_valtype_kind(results->data[0]) == WASM_I32;
    wasm_functype_delete(type);
    if (!valid) {
        wasmtime_extern_delete(&item);
        wasmtime_kmp_instance_leave(instance);
        wkmp_set_error(error_out, wkmp_copy_cstr("function must have signature (i32, i32) -> i32"));
        return NULL;
    }

    wasmtime_kmp_func_i32_2_t *out = malloc(sizeof(wasmtime_kmp_func_i32_2_t));
    if (out == NULL) {
        wasmtime_extern_delete(&item);
        wasmtime_kmp_instance_leave(instance);
        wkmp_set_error(error_out, wkmp_copy_cstr("out of memory"));
        return NULL;
    }
    if (!wasmtime_kmp_instance_try_retain(instance)) {
        free(out);
        wasmtime_extern_delete(&item);
        wasmtime_kmp_instance_leave(instance);
        wkmp_set_error(error_out, wkmp_copy_cstr("Wasmtime instance is closed"));
        return NULL;
    }
    atomic_init(&out->refs, 1);
    atomic_init(&out->closed, 0);
    out->instance = instance;
    out->function = item.of.func;
    wasmtime_extern_delete(&item);
    wasmtime_kmp_instance_leave(instance);
    return out;
}

static int wasmtime_kmp_func_i32_2_call_locked(
    wasmtime_kmp_func_i32_2_t *function,
    int32_t first,
    int32_t second,
    int32_t *result_out,
    char **error_out
) {
    wkmp_reset_execution_deadline(function->instance);
    wasmtime_val_raw_t values[2] = {0};
    values[0].i32 = first;
    values[1].i32 = second;
    wasm_trap_t *trap = NULL;
    wasmtime_error_t *error = wasmtime_func_call_unchecked(
        wasmtime_store_context(function->instance->store),
        &function->function,
        values,
        2,
        &trap
    );
    if (error != NULL) {
        wkmp_http_request_reset(function->instance);
        wkmp_set_error(error_out, wkmp_error_message(error));
        return 0;
    }
    if (trap != NULL) {
        wkmp_http_request_reset(function->instance);
        wkmp_set_error(error_out, wkmp_trap_message(trap));
        return 0;
    }
    *result_out = values[0].i32;
    return 1;
}

wasmtime_kmp_func_i32_2_future_t *wasmtime_kmp_func_i32_2_call_async_start(
    wasmtime_kmp_func_i32_2_t *function,
    int32_t first,
    int32_t second,
    char **error_out
) {
    if (error_out != NULL) *error_out = NULL;
    if (function == NULL || !wasmtime_kmp_function_try_retain(function)) {
        wkmp_set_error(error_out, wkmp_copy_cstr("Wasmtime function is closed"));
        return NULL;
    }
    wasmtime_kmp_instance_t *instance = function->instance;
    if (!wasmtime_kmp_instance_enter_borrowed(instance, error_out)) {
        wasmtime_kmp_function_release(function);
        return NULL;
    }

    wasmtime_kmp_func_i32_2_future_t *out = calloc(1, sizeof(*out));
    if (out == NULL) {
        wasmtime_kmp_instance_leave_borrowed(instance);
        wasmtime_kmp_function_release(function);
        wkmp_set_error(error_out, wkmp_copy_cstr("out of memory"));
        return NULL;
    }
    out->function = function;
    out->instance = instance;
    int is_paused = 0;
    out->start_paused_total_ns = wkmp_instance_paused_ns_now(instance, &is_paused);
    out->applied_paused_ns = 0;
    out->epoch_unlimited = is_paused || instance->max_execution_millis == 0;
    if (out->epoch_unlimited) {
        wkmp_set_execution_deadline_unlimited(instance);
    } else {
        wkmp_set_execution_deadline_millis(instance, instance->max_execution_millis);
    }
    out->deadline_ns = wkmp_execution_deadline_ns(instance->max_execution_millis);

    if (!instance->has_async_http) {
        int32_t value = 0;
        if (!wasmtime_kmp_func_i32_2_call_locked(function, first, second, &value, error_out)) {
            wasmtime_kmp_instance_leave_borrowed(instance);
            wasmtime_kmp_function_release(function);
            free(out);
            return NULL;
        }
        out->result.kind = WASMTIME_I32;
        out->result.of.i32 = value;
        out->completed = 1;
        return out;
    }

    out->args[0].kind = WASMTIME_I32;
    out->args[0].of.i32 = first;
    out->args[1].kind = WASMTIME_I32;
    out->args[1].of.i32 = second;
    out->future = wasmtime_func_call_async(
        wasmtime_store_context(instance->store),
        &function->function,
        out->args,
        2,
        &out->result,
        1,
        &out->trap,
        &out->error
    );
    if (out->future == NULL) {
        wasmtime_kmp_instance_leave_borrowed(instance);
        wasmtime_kmp_function_release(function);
        free(out);
        wkmp_set_error(error_out, wkmp_copy_cstr("failed to create async Wasmtime call future"));
        return NULL;
    }
    return out;
}

static int wkmp_future_sync_deadline(
    wasmtime_kmp_func_i32_2_future_t *future,
    char **error_out
) {
    if (future->deadline_ns == 0 || future->instance == NULL) return 1;
    int is_paused = 0;
    uint64_t paused_now = wkmp_instance_paused_ns_now(future->instance, &is_paused);
    uint64_t call_paused = paused_now >= future->start_paused_total_ns
        ? paused_now - future->start_paused_total_ns : 0;
    if (is_paused) {
        if (!future->epoch_unlimited) {
            wkmp_set_execution_deadline_unlimited(future->instance);
            future->epoch_unlimited = 1;
        }
        return 1;
    }
    uint64_t effective_deadline = UINT64_MAX - future->deadline_ns < call_paused
        ? UINT64_MAX : future->deadline_ns + call_paused;
    uint64_t now = wkmp_monotonic_now_ns();
    if (now >= effective_deadline) {
        if (future->future != NULL) {
            wasmtime_call_future_delete(future->future);
            future->future = NULL;
            wkmp_http_request_reset(future->instance);
        }
        future->completed = 1;
        wkmp_set_error(error_out, wkmp_copy_cstr("Wasmtime execution deadline exceeded"));
        return 0;
    }
    if (future->epoch_unlimited || call_paused != future->applied_paused_ns) {
        uint64_t remaining_ns = effective_deadline - now;
        uint64_t remaining_ms =
            (remaining_ns + UINT64_C(999999)) / UINT64_C(1000000);
        if (remaining_ms == 0) remaining_ms = 1;
        wkmp_set_execution_deadline_millis(future->instance, remaining_ms);
        future->applied_paused_ns = call_paused;
        future->epoch_unlimited = 0;
    }
    return 1;
}

int wasmtime_kmp_func_i32_2_call_async_poll(
    wasmtime_kmp_func_i32_2_future_t *future,
    int32_t *result_out,
    char **error_out
) {
    if (error_out != NULL) *error_out = NULL;
    if (future == NULL || result_out == NULL) {
        wkmp_set_error(error_out, wkmp_copy_cstr("invalid async call poll arguments"));
        return -1;
    }

    if (!future->completed) {
        if (!wkmp_future_sync_deadline(future, error_out)) {
            return -1;
        }
        if (future->future == NULL || !wasmtime_call_future_poll(future->future)) {
            return 0;
        }
        future->completed = 1;
        wasmtime_call_future_delete(future->future);
        future->future = NULL;
    }

    if (future->error != NULL) {
        if (future->instance != NULL) wkmp_http_request_reset(future->instance);
        wkmp_set_error(error_out, wkmp_error_message(future->error));
        future->error = NULL;
        return -1;
    }
    if (future->trap != NULL) {
        if (future->instance != NULL) wkmp_http_request_reset(future->instance);
        wkmp_set_error(error_out, wkmp_trap_message(future->trap));
        future->trap = NULL;
        return -1;
    }
    if (future->result.kind != WASMTIME_I32) {
        wkmp_set_error(error_out, wkmp_copy_cstr("function did not return i32"));
        return -1;
    }

    if (future->instance != NULL && future->instance->store != NULL) {
        uint32_t calls = ++future->instance->completed_calls;
        if (calls == 2 || (calls % 16) == 0) {
            wkmp_run_gc(wasmtime_store_context(future->instance->store));
        }
    }
    *result_out = future->result.of.i32;
    return 1;
}

void wasmtime_kmp_func_i32_2_call_async_close(
    wasmtime_kmp_func_i32_2_future_t *future
) {
    if (future == NULL) return;
    if (future->future != NULL) {
        wasmtime_call_future_delete(future->future);
        future->future = NULL;
        if (future->instance != NULL) wkmp_http_request_reset(future->instance);
    }
    if (future->error != NULL) wasmtime_error_delete(future->error);
    if (future->trap != NULL) wasm_trap_delete(future->trap);
    if (future->completed && future->result.kind != 0) {
        wasmtime_val_unroot(&future->result);
    }
    if (future->instance != NULL) wasmtime_kmp_instance_leave_borrowed(future->instance);
    if (future->function != NULL) wasmtime_kmp_function_release(future->function);
    free(future);
}

int wasmtime_kmp_func_i32_2_call_managed(
    wasmtime_kmp_func_i32_2_t *function,
    int32_t first,
    int32_t second,
    int32_t *result_out,
    char **error_out
) {
    if (error_out != NULL) *error_out = NULL;
    if (function == NULL || result_out == NULL
        || atomic_load_explicit(&function->closed, memory_order_acquire)) {
        wkmp_set_error(error_out, wkmp_copy_cstr("Wasmtime function is closed"));
        return 0;
    }
    wasmtime_kmp_instance_t *instance = function->instance;
    if (!wasmtime_kmp_instance_enter_borrowed(instance, error_out)) return 0;
    int ok = wasmtime_kmp_func_i32_2_call_locked(function, first, second, result_out, error_out);
    wasmtime_kmp_instance_leave_borrowed(instance);
    return ok;
}

int wasmtime_kmp_func_i32_2_call(
    wasmtime_kmp_func_i32_2_t *function,
    int32_t first,
    int32_t second,
    int32_t *result_out,
    char **error_out
) {
    if (error_out != NULL) *error_out = NULL;
    if (function == NULL || result_out == NULL || !wasmtime_kmp_function_try_retain(function)) {
        wkmp_set_error(error_out, wkmp_copy_cstr("Wasmtime function is closed"));
        return 0;
    }
    wasmtime_kmp_instance_t *instance = function->instance;

    if (instance->has_async_http) {
        wasmtime_kmp_func_i32_2_future_t *future =
            wasmtime_kmp_func_i32_2_call_async_start(function, first, second, error_out);
        wasmtime_kmp_function_release(function);
        if (future == NULL) return 0;
        int status;
        do {
            status = wasmtime_kmp_func_i32_2_call_async_poll(future, result_out, error_out);
            if (status == 0) sched_yield();
        } while (status == 0);
        wasmtime_kmp_func_i32_2_call_async_close(future);
        return status == 1;
    }

    if (!wasmtime_kmp_instance_enter_borrowed(instance, error_out)) {
        wasmtime_kmp_function_release(function);
        return 0;
    }
    int ok = wasmtime_kmp_func_i32_2_call_locked(function, first, second, result_out, error_out);
    wasmtime_kmp_instance_leave_borrowed(instance);
    wasmtime_kmp_function_release(function);
    return ok;
}

void wasmtime_kmp_function_release(wasmtime_kmp_func_i32_2_t *function) {
    if (function == NULL) return;
    if (atomic_fetch_sub_explicit(&function->refs, 1, memory_order_acq_rel) != 1) return;
    if (function->instance != NULL) wasmtime_kmp_instance_release(function->instance);
    free(function);
}

void wasmtime_kmp_func_i32_2_close(wasmtime_kmp_func_i32_2_t *function) {
    if (function == NULL) return;
    int expected = 0;
    if (atomic_compare_exchange_strong_explicit(
            &function->closed, &expected, 1,
            memory_order_acq_rel, memory_order_acquire
        )) {
        wasmtime_kmp_function_release(function);
    }
}


static int wasmtime_kmp_generic_function_try_retain(wasmtime_kmp_func_t *function) {
    if (function == NULL || atomic_load_explicit(&function->closed, memory_order_acquire)) return 0;
    if (!wkmp_atomic_ref_try_retain(&function->refs)) return 0;
    if (atomic_load_explicit(&function->closed, memory_order_acquire)) {
        wasmtime_kmp_generic_function_release(function);
        return 0;
    }
    return 1;
}

wasmtime_kmp_func_t *wasmtime_kmp_resolve_func(
    wasmtime_kmp_instance_t *instance,
    const char *export_name,
    const int32_t *parameter_kinds,
    size_t parameter_count,
    const int32_t *result_kinds,
    size_t result_count,
    char **error_out
) {
    if (error_out != NULL) *error_out = NULL;
    if (instance == NULL || export_name == NULL
        || (parameter_count > 0 && parameter_kinds == NULL)
        || (result_count > 0 && result_kinds == NULL)) {
        wkmp_set_error(error_out, wkmp_copy_cstr("invalid resolve arguments"));
        return NULL;
    }
    if (!wasmtime_kmp_instance_enter(instance, error_out)) return NULL;

    wasmtime_context_t *context = wasmtime_store_context(instance->store);
    wasmtime_extern_t item;
    if (!wasmtime_instance_export_get(
            context, &instance->instance, export_name, strlen(export_name), &item
        )) {
        wasmtime_kmp_instance_leave(instance);
        wkmp_set_error(error_out, wkmp_copy_cstr("export not found"));
        return NULL;
    }
    if (item.kind != WASMTIME_EXTERN_FUNC) {
        wasmtime_extern_delete(&item);
        wasmtime_kmp_instance_leave(instance);
        wkmp_set_error(error_out, wkmp_copy_cstr("export is not a function"));
        return NULL;
    }

    wasm_functype_t *type = wasmtime_func_type(context, &item.of.func);
    if (type == NULL) {
        wasmtime_extern_delete(&item);
        wasmtime_kmp_instance_leave(instance);
        wkmp_set_error(error_out, wkmp_copy_cstr("failed to inspect function type"));
        return NULL;
    }
    int valid = wkmp_function_type_matches(
        type,
        parameter_kinds,
        parameter_count,
        result_kinds,
        result_count
    );
    wasm_functype_delete(type);
    if (!valid) {
        wasmtime_extern_delete(&item);
        wasmtime_kmp_instance_leave(instance);
        wkmp_set_error(error_out, wkmp_copy_cstr("function signature does not match the requested type"));
        return NULL;
    }

    wasmtime_kmp_func_t *out = calloc(1, sizeof(*out));
    if (out == NULL) {
        wasmtime_extern_delete(&item);
        wasmtime_kmp_instance_leave(instance);
        wkmp_set_error(error_out, wkmp_copy_cstr("out of memory"));
        return NULL;
    }
    if (parameter_count > 0) {
        out->parameter_kinds = malloc(parameter_count * sizeof(int32_t));
        if (out->parameter_kinds == NULL) {
            free(out);
            wasmtime_extern_delete(&item);
            wasmtime_kmp_instance_leave(instance);
            wkmp_set_error(error_out, wkmp_copy_cstr("out of memory"));
            return NULL;
        }
        memcpy(out->parameter_kinds, parameter_kinds, parameter_count * sizeof(int32_t));
    }
    if (result_count > 0) {
        out->result_kinds = malloc(result_count * sizeof(int32_t));
        if (out->result_kinds == NULL) {
            free(out->parameter_kinds);
            free(out);
            wasmtime_extern_delete(&item);
            wasmtime_kmp_instance_leave(instance);
            wkmp_set_error(error_out, wkmp_copy_cstr("out of memory"));
            return NULL;
        }
        memcpy(out->result_kinds, result_kinds, result_count * sizeof(int32_t));
    }
    if (!wasmtime_kmp_instance_try_retain(instance)) {
        free(out->parameter_kinds);
        free(out->result_kinds);
        free(out);
        wasmtime_extern_delete(&item);
        wasmtime_kmp_instance_leave(instance);
        wkmp_set_error(error_out, wkmp_copy_cstr("Wasmtime instance is closed"));
        return NULL;
    }

    atomic_init(&out->refs, 1);
    atomic_init(&out->closed, 0);
    out->instance = instance;
    out->function = item.of.func;
    out->parameter_count = parameter_count;
    out->result_count = result_count;
    wasmtime_extern_delete(&item);
    wasmtime_kmp_instance_leave(instance);
    return out;
}

int wasmtime_kmp_func_call(
    wasmtime_kmp_func_t *function,
    const wasmtime_kmp_value_t *arguments,
    size_t argument_count,
    wasmtime_kmp_value_t *results,
    size_t result_count,
    char **error_out
) {
    if (error_out != NULL) *error_out = NULL;
    if (!wasmtime_kmp_generic_function_try_retain(function)) {
        wkmp_set_error(error_out, wkmp_copy_cstr("Wasmtime function is closed"));
        return 0;
    }
    if (argument_count != function->parameter_count
        || result_count != function->result_count
        || (argument_count > 0 && arguments == NULL)
        || (result_count > 0 && results == NULL)) {
        wasmtime_kmp_generic_function_release(function);
        wkmp_set_error(error_out, wkmp_copy_cstr("function argument/result count mismatch"));
        return 0;
    }

    wasmtime_kmp_instance_t *instance = function->instance;
    if (!wasmtime_kmp_instance_enter_borrowed(instance, error_out)) {
        wasmtime_kmp_generic_function_release(function);
        return 0;
    }

    wasmtime_val_t *wasm_arguments = argument_count > 0
        ? calloc(argument_count, sizeof(*wasm_arguments)) : NULL;
    wasmtime_val_t *wasm_results = result_count > 0
        ? calloc(result_count, sizeof(*wasm_results)) : NULL;
    if ((argument_count > 0 && wasm_arguments == NULL)
        || (result_count > 0 && wasm_results == NULL)) {
        free(wasm_arguments);
        free(wasm_results);
        wasmtime_kmp_instance_leave_borrowed(instance);
        wasmtime_kmp_generic_function_release(function);
        wkmp_set_error(error_out, wkmp_copy_cstr("out of memory"));
        return 0;
    }

    for (size_t index = 0; index < argument_count; index++) {
        if (!wkmp_value_to_wasmtime(
                &arguments[index], function->parameter_kinds[index], &wasm_arguments[index]
            )) {
            free(wasm_arguments);
            free(wasm_results);
            wasmtime_kmp_instance_leave_borrowed(instance);
            wasmtime_kmp_generic_function_release(function);
            wkmp_set_error(error_out, wkmp_copy_cstr("function argument type mismatch"));
            return 0;
        }
    }

    wkmp_reset_execution_deadline(instance);
    wasmtime_context_t *context = wasmtime_store_context(instance->store);
    wasm_trap_t *trap = NULL;
    wasmtime_error_t *error = NULL;
    if (instance->has_async_http) {
        wasmtime_call_future_t *future = wasmtime_func_call_async(
            context,
            &function->function,
            wasm_arguments,
            argument_count,
            wasm_results,
            result_count,
            &trap,
            &error
        );
        if (future == NULL) {
            error = wasmtime_error_new("failed to create async Wasmtime function call future");
        } else {
            while (!wasmtime_call_future_poll(future)) {
                sched_yield();
            }
            wasmtime_call_future_delete(future);
        }
    } else {
        error = wasmtime_func_call(
            context,
            &function->function,
            wasm_arguments,
            argument_count,
            wasm_results,
            result_count,
            &trap
        );
    }

    int ok = 1;
    if (error != NULL) {
        wkmp_set_error(error_out, wkmp_error_message(error));
        ok = 0;
    } else if (trap != NULL) {
        wkmp_set_error(error_out, wkmp_trap_message(trap));
        ok = 0;
    } else {
        for (size_t index = 0; index < result_count; index++) {
            if (!wkmp_value_from_wasmtime(&wasm_results[index], &results[index])
                || results[index].kind != function->result_kinds[index]) {
                wkmp_set_error(error_out, wkmp_copy_cstr("function returned an unexpected result type"));
                ok = 0;
                break;
            }
        }
    }

    free(wasm_arguments);
    free(wasm_results);
    wasmtime_kmp_instance_leave_borrowed(instance);
    wasmtime_kmp_generic_function_release(function);
    return ok;
}

void wasmtime_kmp_generic_function_release(wasmtime_kmp_func_t *function) {
    if (function == NULL) return;
    if (atomic_fetch_sub_explicit(&function->refs, 1, memory_order_acq_rel) != 1) return;
    if (function->instance != NULL) wasmtime_kmp_instance_release(function->instance);
    free(function->parameter_kinds);
    free(function->result_kinds);
    free(function);
}

void wasmtime_kmp_func_close(wasmtime_kmp_func_t *function) {
    if (function == NULL) return;
    int expected = 0;
    if (atomic_compare_exchange_strong_explicit(
            &function->closed, &expected, 1,
            memory_order_acq_rel, memory_order_acquire
        )) {
        wasmtime_kmp_generic_function_release(function);
    }
}

int wkmp_instance_export_memory(
    wasmtime_kmp_instance_t *instance,
    const char *export_name,
    wasmtime_context_t **context_out,
    wasmtime_memory_t *memory_out,
    char **error_out
) {
    wasmtime_context_t *context = wasmtime_store_context(instance->store);
    wasmtime_extern_t item;
    if (!wasmtime_instance_export_get(
            context, &instance->instance, export_name, strlen(export_name), &item
        )) {
        if (strcmp(export_name, "memory") == 0 && instance->has_kotlin_memory) {
            *memory_out = instance->kotlin_memory;
            *context_out = context;
            return 1;
        }
        if (strcmp(export_name, "memory") != 0
            || instance->linker == NULL
            || !wasmtime_linker_get(instance->linker, context, "<kotlin>", 8, "memory", 6, &item)) {
            wkmp_set_error(error_out, wkmp_copy_cstr("memory export not found"));
            return 0;
        }
    }
    if (item.kind != WASMTIME_EXTERN_MEMORY) {
        wasmtime_extern_delete(&item);
        wkmp_set_error(error_out, wkmp_copy_cstr("export is not a memory"));
        return 0;
    }
    *memory_out = item.of.memory;
    *context_out = context;
    wasmtime_extern_delete(&item);
    return 1;
}

static int caller_export_memory(
    wasmtime_kmp_caller_t *caller,
    const char *export_name,
    wasmtime_context_t **context_out,
    wasmtime_memory_t *memory_out,
    char **error_out
) {
    if (caller == NULL || caller->value == NULL) {
        wkmp_set_error(error_out, wkmp_copy_cstr("Wasm caller is unavailable"));
        return 0;
    }
    wasmtime_extern_t item;
    if (!wasmtime_caller_export_get(
            caller->value, export_name, strlen(export_name), &item
        )) {
        wkmp_set_error(error_out, wkmp_copy_cstr("caller memory export not found"));
        return 0;
    }
    if (item.kind != WASMTIME_EXTERN_MEMORY) {
        wasmtime_extern_delete(&item);
        wkmp_set_error(error_out, wkmp_copy_cstr("caller export is not a memory"));
        return 0;
    }
    *memory_out = item.of.memory;
    *context_out = wasmtime_caller_context(caller->value);
    wasmtime_extern_delete(&item);
    return 1;
}

int wkmp_memory_range(
    wasmtime_context_t *context,
    wasmtime_memory_t *memory,
    size_t offset,
    size_t length,
    uint8_t **data_out,
    char **error_out
) {
    size_t size = wasmtime_memory_data_size(context, memory);
    if (offset > size || length > size - offset) {
        wkmp_set_error(error_out, wkmp_copy_cstr("memory range is out of bounds"));
        return 0;
    }
    uint8_t *data = wasmtime_memory_data(context, memory);
    if (length > 0 && data == NULL) {
        wkmp_set_error(error_out, wkmp_copy_cstr("memory data is unavailable"));
        return 0;
    }
    *data_out = data + offset;
    return 1;
}

int wasmtime_kmp_memory_size(
    wasmtime_kmp_instance_t *instance,
    const char *export_name,
    size_t *size_out,
    char **error_out
) {
    if (error_out != NULL) *error_out = NULL;
    if (instance == NULL || export_name == NULL || size_out == NULL) {
        wkmp_set_error(error_out, wkmp_copy_cstr("invalid memory arguments"));
        return 0;
    }
    if (!wasmtime_kmp_instance_enter(instance, error_out)) return 0;
    wasmtime_context_t *context = NULL;
    wasmtime_memory_t memory;
    int ok = wkmp_instance_export_memory(instance, export_name, &context, &memory, error_out);
    if (ok) *size_out = wasmtime_memory_data_size(context, &memory);
    wasmtime_kmp_instance_leave(instance);
    return ok;
}

int wasmtime_kmp_memory_read(
    wasmtime_kmp_instance_t *instance,
    const char *export_name,
    size_t offset,
    uint8_t *target,
    size_t length,
    char **error_out
) {
    if (error_out != NULL) *error_out = NULL;
    if (instance == NULL || export_name == NULL || (length > 0 && target == NULL)) {
        wkmp_set_error(error_out, wkmp_copy_cstr("invalid memory arguments"));
        return 0;
    }
    if (!wasmtime_kmp_instance_enter(instance, error_out)) return 0;
    wasmtime_context_t *context = NULL;
    wasmtime_memory_t memory;
    uint8_t *data = NULL;
    int ok = wkmp_instance_export_memory(instance, export_name, &context, &memory, error_out)
        && wkmp_memory_range(context, &memory, offset, length, &data, error_out);
    if (ok && length > 0) memcpy(target, data, length);
    wasmtime_kmp_instance_leave(instance);
    return ok;
}

int wasmtime_kmp_memory_write(
    wasmtime_kmp_instance_t *instance,
    const char *export_name,
    size_t offset,
    const uint8_t *source,
    size_t length,
    char **error_out
) {
    if (error_out != NULL) *error_out = NULL;
    if (instance == NULL || export_name == NULL || (length > 0 && source == NULL)) {
        wkmp_set_error(error_out, wkmp_copy_cstr("invalid memory arguments"));
        return 0;
    }
    if (!wasmtime_kmp_instance_enter(instance, error_out)) return 0;
    wasmtime_context_t *context = NULL;
    wasmtime_memory_t memory;
    uint8_t *data = NULL;
    int ok = wkmp_instance_export_memory(instance, export_name, &context, &memory, error_out)
        && wkmp_memory_range(context, &memory, offset, length, &data, error_out);
    if (ok && length > 0) memcpy(data, source, length);
    wasmtime_kmp_instance_leave(instance);
    return ok;
}

int wasmtime_kmp_caller_memory_size(
    wasmtime_kmp_caller_t *caller,
    const char *export_name,
    size_t *size_out,
    char **error_out
) {
    if (error_out != NULL) *error_out = NULL;
    if (caller == NULL || export_name == NULL || size_out == NULL) {
        wkmp_set_error(error_out, wkmp_copy_cstr("invalid caller memory arguments"));
        return 0;
    }
    wasmtime_context_t *context = NULL;
    wasmtime_memory_t memory;
    int ok = caller_export_memory(caller, export_name, &context, &memory, error_out);
    if (ok) *size_out = wasmtime_memory_data_size(context, &memory);
    return ok;
}

int wasmtime_kmp_caller_memory_read(
    wasmtime_kmp_caller_t *caller,
    const char *export_name,
    size_t offset,
    uint8_t *target,
    size_t length,
    char **error_out
) {
    if (error_out != NULL) *error_out = NULL;
    if (caller == NULL || export_name == NULL || (length > 0 && target == NULL)) {
        wkmp_set_error(error_out, wkmp_copy_cstr("invalid caller memory arguments"));
        return 0;
    }
    wasmtime_context_t *context = NULL;
    wasmtime_memory_t memory;
    uint8_t *data = NULL;
    int ok = caller_export_memory(caller, export_name, &context, &memory, error_out)
        && wkmp_memory_range(context, &memory, offset, length, &data, error_out);
    if (ok && length > 0) memcpy(target, data, length);
    return ok;
}

int wasmtime_kmp_caller_memory_write(
    wasmtime_kmp_caller_t *caller,
    const char *export_name,
    size_t offset,
    const uint8_t *source,
    size_t length,
    char **error_out
) {
    if (error_out != NULL) *error_out = NULL;
    if (caller == NULL || export_name == NULL || (length > 0 && source == NULL)) {
        wkmp_set_error(error_out, wkmp_copy_cstr("invalid caller memory arguments"));
        return 0;
    }
    wasmtime_context_t *context = NULL;
    wasmtime_memory_t memory;
    uint8_t *data = NULL;
    int ok = caller_export_memory(caller, export_name, &context, &memory, error_out)
        && wkmp_memory_range(context, &memory, offset, length, &data, error_out);
    if (ok && length > 0) memcpy(data, source, length);
    return ok;
}

