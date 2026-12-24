#include "wasmtime_kmp_internal.h"

static char *copy_message(const char *data, size_t size) {
    char *out = (char *) malloc(size + 1);
    if (out == NULL) return NULL;
    memcpy(out, data, size);
    out[size] = '\0';
    return out;
}

char *wkmp_copy_cstr(const char *data) {
    return copy_message(data, strlen(data));
}


char *wkmp_error_message(wasmtime_error_t *error) {
    wasm_name_t message;
    wasmtime_error_message(error, &message);
    char *out = copy_message(message.data, message.size);
    wasm_name_delete(&message);
    wasmtime_error_delete(error);
    return out;
}

char *wkmp_trap_message(wasm_trap_t *trap) {
    wasm_name_t message;
    wasm_trap_message(trap, &message);
    char *out = copy_message(message.data, message.size);
    wasm_name_delete(&message);
    wasm_trap_delete(trap);
    return out;
}

void wkmp_set_error(char **error_out, char *message) {
    if (error_out != NULL) {
        *error_out = message;
    } else {
        free(message);
    }
}

int wkmp_atomic_ref_try_retain(atomic_uint *refs) {
    unsigned current = atomic_load_explicit(refs, memory_order_acquire);
    while (current != 0) {
        if (current == UINT_MAX) return 0;
        if (atomic_compare_exchange_weak_explicit(
                refs, &current, current + 1,
                memory_order_acq_rel, memory_order_acquire
            )) return 1;
    }
    return 0;
}

int wasmtime_kmp_instance_try_retain(wasmtime_kmp_instance_t *instance) {
    if (instance == NULL || atomic_load_explicit(&instance->closing, memory_order_acquire)) return 0;
    if (!wkmp_atomic_ref_try_retain(&instance->refs)) return 0;
    if (atomic_load_explicit(&instance->closing, memory_order_acquire)) {
        wasmtime_kmp_instance_release(instance);
        return 0;
    }
    return 1;
}

int wasmtime_kmp_instance_enter(wasmtime_kmp_instance_t *instance, char **error_out) {
    if (!wasmtime_kmp_instance_try_retain(instance)) {
        wkmp_set_error(error_out, wkmp_copy_cstr("Wasmtime instance is closed"));
        return 0;
    }
    int expected = 0;
    if (!atomic_compare_exchange_strong_explicit(
            &instance->busy, &expected, 1,
            memory_order_acq_rel, memory_order_acquire
        )) {
        wasmtime_kmp_instance_release(instance);
        wkmp_set_error(error_out, wkmp_copy_cstr("Wasmtime instance is already executing"));
        return 0;
    }
    return 1;
}

void wasmtime_kmp_instance_leave(wasmtime_kmp_instance_t *instance) {
    atomic_store_explicit(&instance->busy, 0, memory_order_release);
    wasmtime_kmp_instance_release(instance);
}

/*
 * Resolved functions retain their owning instance for the lifetime of the
 * function handle. Calls therefore do not need a second instance refcount
 * round-trip on the hot path; they only need the single-store concurrency
 * guard. Resolution itself still uses the fully retained enter/leave helpers
 * above because no function handle exists yet.
 */
int wasmtime_kmp_instance_enter_borrowed(
    wasmtime_kmp_instance_t *instance,
    char **error_out
) {
    if (instance == NULL || atomic_load_explicit(&instance->closing, memory_order_acquire)) {
        wkmp_set_error(error_out, wkmp_copy_cstr("Wasmtime instance is closed"));
        return 0;
    }
    int expected = 0;
    if (!atomic_compare_exchange_strong_explicit(
            &instance->busy, &expected, 1,
            memory_order_acq_rel, memory_order_acquire
        )) {
        wkmp_set_error(error_out, wkmp_copy_cstr("Wasmtime instance is already executing"));
        return 0;
    }
    if (atomic_load_explicit(&instance->closing, memory_order_acquire)) {
        atomic_store_explicit(&instance->busy, 0, memory_order_release);
        wkmp_set_error(error_out, wkmp_copy_cstr("Wasmtime instance is closed"));
        return 0;
    }
    return 1;
}

void wasmtime_kmp_instance_leave_borrowed(wasmtime_kmp_instance_t *instance) {
    atomic_store_explicit(&instance->busy, 0, memory_order_release);
}

int wasmtime_kmp_function_try_retain(wasmtime_kmp_func_i32_2_t *function) {
    if (function == NULL || atomic_load_explicit(&function->closed, memory_order_acquire)) return 0;
    if (!wkmp_atomic_ref_try_retain(&function->refs)) return 0;
    if (atomic_load_explicit(&function->closed, memory_order_acquire)) {
        wasmtime_kmp_function_release(function);
        return 0;
    }
    return 1;
}



static wasmtime_kmp_module_t *wasmtime_kmp_compile_internal(
    const uint8_t *wasm,
    size_t wasm_len,
    int epoch_interruption_enabled,
    char **error_out
) {
    if (error_out != NULL) *error_out = NULL;

    wasm_config_t *config = wasm_config_new();
    if (config == NULL) {
        wkmp_set_error(error_out, wkmp_copy_cstr("failed to create Wasmtime config"));
        return NULL;
    }

    wasmtime_config_wasm_gc_set(config, true);
    /* Kotlin/Wasm needs GC and the core exception proposal. Shared-memory threads
     * remain disabled in the compact build. Epoch instrumentation is selected only
     * when execution cannot already be bounded by finite fuel. */
    wasmtime_config_wasm_exceptions_set(config, true);
    wasmtime_config_consume_fuel_set(config, true);
    wasmtime_config_epoch_interruption_set(config, epoch_interruption_enabled != 0);
    /* Favor fast cold-compile over heavy Cranelift optimization passes:
     * host-bound extensions spend their time in I/O and host calls, and
     * OptLevel::None cuts first-run compilation while keeping backtracking
     * regalloc so large Kotlin/Wasm functions keep compact stack frames. */
    wasmtime_config_cranelift_opt_level_set(config, WASMTIME_OPT_LEVEL_NONE);
#ifdef WASMTIME_KMP_FORCE_PULLEY
    wasmtime_error_t *target_error = wasmtime_config_target_set(config, "pulley64");
    if (target_error != NULL) {
        wkmp_set_error(error_out, wkmp_error_message(target_error));
        wasm_config_delete(config);
        return NULL;
    }
#endif

    wasm_engine_t *engine = wasm_engine_new_with_config(config);
    if (engine == NULL) {
        wkmp_set_error(error_out, wkmp_copy_cstr("failed to create Wasmtime engine"));
        return NULL;
    }

    wasmtime_kmp_module_t *out = calloc(1, sizeof(wasmtime_kmp_module_t));
    if (out == NULL) {
        wasm_engine_delete(engine);
        wkmp_set_error(error_out, wkmp_copy_cstr("out of memory"));
        return NULL;
    }
    atomic_init(&out->refs, 1);
    atomic_init(&out->closing, 0);
    if (pthread_mutex_init(&out->epoch_mutex, NULL) != 0) {
        wasm_engine_delete(engine);
        free(out);
        wkmp_set_error(error_out, wkmp_copy_cstr("failed to initialize Wasmtime epoch mutex"));
        return NULL;
    }
    if (pthread_cond_init(&out->epoch_cond, NULL) != 0) {
        pthread_mutex_destroy(&out->epoch_mutex);
        wasm_engine_delete(engine);
        free(out);
        wkmp_set_error(error_out, wkmp_copy_cstr("failed to initialize Wasmtime epoch condition"));
        return NULL;
    }
    out->epoch_sync_initialized = 1;
    out->epoch_interruption_enabled = epoch_interruption_enabled != 0;
    out->engine = engine;
    out->cache_dir = wkmp_default_module_cache_dir();
    if (out->cache_dir != NULL) wkmp_module_cache_prune(out->cache_dir);

    wasmtime_error_t *error = wkmp_module_load_or_compile(
        engine, wasm, wasm_len, out->cache_dir, out->epoch_interruption_enabled, 1, NULL, &out->module
    );
    if (error != NULL) {
        wkmp_set_error(error_out, wkmp_error_message(error));
        wasmtime_kmp_module_close(out);
        return NULL;
    }

    wasm_importtype_vec_t imports;
    wasmtime_module_imports(out->module, &imports);
    out->has_imports = imports.size > 0;
    wasm_importtype_vec_delete(&imports);

    return out;
}

wasmtime_kmp_module_t *wasmtime_kmp_compile(
    const uint8_t *wasm,
    size_t wasm_len,
    char **error_out
) {
    /* The reusable compiled-module API preserves strict deadline support because
     * instantiate-time limits are not known at compile time. Direct load paths
     * below can select the faster fuel-bounded engine when appropriate. */
    return wasmtime_kmp_compile_internal(wasm, wasm_len, 1, error_out);
}

static int instantiate_linked_module(
    wasm_engine_t *engine,
    wasmtime_kmp_instance_t *instance,
    wasmtime_context_t *context,
    const wasmtime_kmp_linked_module_t *linked,
    const char *cache_dir,
    int *wrote_cache_out,
    char **error_out
) {
    if (linked == NULL || linked->name == NULL || linked->wasm == NULL || linked->wasm_len == 0) {
        wkmp_set_error(error_out, wkmp_copy_cstr("invalid linked runtime module"));
        return 0;
    }

    wasmtime_module_t *compiled = NULL;
    wasmtime_error_t *error = wkmp_module_load_or_compile(
        engine,
        linked->wasm,
        linked->wasm_len,
        cache_dir,
        instance->module_owner->epoch_interruption_enabled,
        0,
        wrote_cache_out,
        &compiled
    );
    if (error != NULL) {
        wkmp_set_error(error_out, wkmp_error_message(error));
        return 0;
    }

    wasmtime_instance_t runtime_instance;
    wasm_trap_t *trap = NULL;
    wkmp_reset_execution_deadline(instance);
    if (instance->has_async_http) {
        wasmtime_call_future_t *future = wasmtime_linker_instantiate_async(
            instance->linker,
            context,
            compiled,
            &runtime_instance,
            &trap,
            &error
        );
        if (future == NULL) {
            wasmtime_module_delete(compiled);
            wkmp_set_error(error_out, wkmp_copy_cstr("failed to create async runtime instantiate future"));
            return 0;
        }
        while (!wasmtime_call_future_poll(future)) {
            sched_yield();
        }
        wasmtime_call_future_delete(future);
    } else {
        error = wasmtime_linker_instantiate(
            instance->linker,
            context,
            compiled,
            &runtime_instance,
            &trap
        );
    }
    wasmtime_module_delete(compiled);

    if (error != NULL) {
        wkmp_set_error(error_out, wkmp_error_message(error));
        return 0;
    }
    if (trap != NULL) {
        wkmp_set_error(error_out, wkmp_trap_message(trap));
        return 0;
    }

    error = wasmtime_linker_define_instance(
        instance->linker,
        context,
        linked->name,
        strlen(linked->name),
        &runtime_instance
    );
    if (error != NULL) {
        wkmp_set_error(error_out, wkmp_error_message(error));
        return 0;
    }
    if (instance->linked_instances != NULL
        && instance->linked_instance_count < instance->linked_instance_capacity) {
        instance->linked_instances[instance->linked_instance_count++] = runtime_instance;
    }
    return 1;
}

wasmtime_kmp_instance_t *wasmtime_kmp_instantiate_with_runtime_and_imports(
    wasmtime_kmp_module_t *module,
    const wasmtime_kmp_linked_module_t *runtime_modules,
    size_t runtime_module_count,
    const wasmtime_kmp_host_function_t *host_functions,
    size_t host_function_count,
    const wasmtime_kmp_host_imports_t *host_imports,
    const wasmtime_kmp_limits_t *limits,
    const wasmtime_kmp_http_handler_t *http_handler,
    const wasmtime_kmp_storage_t *storage,
    char **error_out
) {
    if (error_out != NULL) *error_out = NULL;
    if (module == NULL) {
        wkmp_http_handler_dispose_value(http_handler);
        wkmp_host_imports_dispose_value(host_imports);
        wkmp_set_error(error_out, wkmp_copy_cstr("module must not be null"));
        return NULL;
    }
    if (limits == NULL) {
        wkmp_http_handler_dispose_value(http_handler);
        wkmp_host_imports_dispose_value(host_imports);
        wkmp_set_error(error_out, wkmp_copy_cstr("limits must not be null"));
        return NULL;
    }
    if (!wasmtime_kmp_module_try_retain(module)) {
        wkmp_http_handler_dispose_value(http_handler);
        wkmp_host_imports_dispose_value(host_imports);
        wkmp_set_error(error_out, wkmp_copy_cstr("Wasmtime module is closed"));
        return NULL;
    }

    wasmtime_kmp_instance_t *out = calloc(1, sizeof(wasmtime_kmp_instance_t));
    if (out == NULL) {
        wasmtime_kmp_module_release(module);
        wkmp_http_handler_dispose_value(http_handler);
        wkmp_host_imports_dispose_value(host_imports);
        wkmp_set_error(error_out, wkmp_copy_cstr("out of memory"));
        return NULL;
    }
    atomic_init(&out->refs, 1);
    atomic_init(&out->closing, 0);
    atomic_init(&out->busy, 0);
    out->module_owner = module;
    out->max_execution_millis = limits->max_execution_millis > 0
        ? (uint64_t) limits->max_execution_millis : 0;
    if (out->max_execution_millis > 0 && module->epoch_interruption_enabled) {
        if (!wasmtime_kmp_module_enable_ticker(module)) {
            wkmp_set_error(error_out, wkmp_copy_cstr("failed to start Wasmtime execution deadline ticker"));
            wasmtime_kmp_close(out);
            return NULL;
        }
        out->ticker_enabled = 1;
    }
    if (http_handler != NULL) {
        out->http_handler = *http_handler;
        out->has_async_http = http_handler->execute_start != NULL;
    }
    if (host_imports != NULL) {
        out->host_imports = *host_imports;
    }
    out->max_host_call_bytes = limits->max_host_call_bytes > 0
        ? (size_t) limits->max_host_call_bytes : 0;
    out->max_http_response_bytes = limits->max_http_response_bytes > 0
        ? (size_t) limits->max_http_response_bytes : 0;

    out->store = wasmtime_store_new(module->engine, NULL, NULL);
    if (out->store == NULL) {
        wkmp_set_error(error_out, wkmp_copy_cstr("failed to create Wasmtime store"));
        wasmtime_kmp_close(out);
        return NULL;
    }

    if (limits->max_memory_bytes > 0 || limits->max_table_elements > 0) {
        wasmtime_store_limiter(
            out->store,
            limits->max_memory_bytes > 0 ? limits->max_memory_bytes : -1,
            limits->max_table_elements > 0 ? limits->max_table_elements : -1,
            32,
            32,
            32
        );
    }

    wasmtime_context_t *context = wasmtime_store_context(out->store);
    wasmtime_error_t *error = NULL;
    uint64_t initial_fuel = limits->fuel > 0 ? limits->fuel : UINT64_MAX;
    error = wasmtime_context_set_fuel(context, initial_fuel);
    if (error != NULL) {
        wkmp_set_error(error_out, wkmp_error_message(error));
        wasmtime_kmp_close(out);
        return NULL;
    }
    wkmp_reset_execution_deadline(out);

    if (storage != NULL) {
        if (storage->backing_path == NULL || storage->guest_path == NULL) {
            wkmp_set_error(error_out, wkmp_copy_cstr("storage paths must not be null"));
            wasmtime_kmp_close(out);
            return NULL;
        }
        if (!wkmp_ensure_directory_tree(storage->backing_path)) {
            wkmp_set_error(error_out, wkmp_copy_cstr("failed to create sandbox storage directory"));
            wasmtime_kmp_close(out);
            return NULL;
        }
        if (module->cache_dir != NULL && wkmp_paths_overlap(storage->backing_path, module->cache_dir)) {
            wkmp_set_error(error_out, wkmp_copy_cstr("sandbox storage must not overlap the compiled-module cache"));
            wasmtime_kmp_close(out);
            return NULL;
        }
    }

    if (module->has_imports || storage != NULL) {
        out->wasi = wasmtime_kmp_wasi_lite_new(storage, limits, error_out);
        if (out->wasi == NULL) {
            wasmtime_kmp_close(out);
            return NULL;
        }
    }

    if (!module->has_imports) {
        wasm_trap_t *trap = NULL;
        wkmp_reset_execution_deadline(out);
        error = wasmtime_instance_new(
            context,
            module->module,
            NULL,
            0,
            &out->instance,
            &trap
        );
        if (error != NULL) {
            wkmp_set_error(error_out, wkmp_error_message(error));
            wasmtime_kmp_close(out);
            return NULL;
        }
        if (trap != NULL) {
            wkmp_set_error(error_out, wkmp_trap_message(trap));
            wasmtime_kmp_close(out);
            return NULL;
        }
        return out;
    }

    out->linker = wasmtime_linker_new(module->engine);
    if (out->linker == NULL) {
        wkmp_set_error(error_out, wkmp_copy_cstr("failed to create Wasmtime linker"));
        wasmtime_kmp_close(out);
        return NULL;
    }

    error = wasmtime_kmp_wasi_lite_define(out->linker, out->wasi);
    if (error != NULL) {
        wkmp_set_error(error_out, wkmp_error_message(error));
        wasmtime_kmp_close(out);
        return NULL;
    }

    error = wkmp_define_http_imports(out->linker, out);
    if (error != NULL) {
        wkmp_set_error(error_out, wkmp_error_message(error));
        wasmtime_kmp_close(out);
        return NULL;
    }

    error = wkmp_define_custom_host_imports(
        out->linker,
        out,
        host_functions,
        host_function_count
    );
    if (error != NULL) {
        wkmp_set_error(error_out, wkmp_error_message(error));
        wasmtime_kmp_close(out);
        return NULL;
    }

    /*
     * Open-world Kotlin/Wasm runtime bundles may deliberately shadow host
     * modules with a memory-forwarding adapter after the <kotlin> module has
     * been instantiated. Ordinary monolithic loads never add linked modules,
     * so this does not change their name resolution.
     */
    if (runtime_module_count > 0) {
        wasmtime_linker_allow_shadowing(out->linker, true);
        out->linked_instances = calloc(runtime_module_count, sizeof(wasmtime_instance_t));
        if (out->linked_instances == NULL) {
            wkmp_set_error(error_out, wkmp_copy_cstr("out of memory"));
            wasmtime_kmp_close(out);
            return NULL;
        }
        out->linked_instance_capacity = runtime_module_count;
    }

    int wrote_linked_cache = 0;
    for (size_t index = 0; index < runtime_module_count; index++) {
        if (!instantiate_linked_module(
                module->engine,
                out,
                context,
                &runtime_modules[index],
                module->cache_dir,
                &wrote_linked_cache,
                error_out
            )) {
            if (wrote_linked_cache && module->cache_dir != NULL) {
                wkmp_module_cache_prune(module->cache_dir);
            }
            wasmtime_kmp_close(out);
            return NULL;
        }
    }
    if (wrote_linked_cache && module->cache_dir != NULL) {
        wkmp_module_cache_prune(module->cache_dir);
    }

    wasm_trap_t *trap = NULL;
    wkmp_reset_execution_deadline(out);
    if (out->has_async_http) {
        wasmtime_call_future_t *future = wasmtime_linker_instantiate_async(
            out->linker, context, module->module, &out->instance, &trap, &error
        );
        if (future == NULL) {
            wkmp_set_error(error_out, wkmp_copy_cstr("failed to create async Wasmtime instantiate future"));
            wasmtime_kmp_close(out);
            return NULL;
        }
        while (!wasmtime_call_future_poll(future)) {
            sched_yield();
        }
        wasmtime_call_future_delete(future);
    } else {
        error = wasmtime_linker_instantiate(
            out->linker, context, module->module, &out->instance, &trap
        );
    }
    if (error != NULL) {
        wkmp_set_error(error_out, wkmp_error_message(error));
        wasmtime_kmp_close(out);
        return NULL;
    }
    if (trap != NULL) {
        wkmp_set_error(error_out, wkmp_trap_message(trap));
        wasmtime_kmp_close(out);
        return NULL;
    }

    return out;
}

wasmtime_kmp_instance_t *wasmtime_kmp_instantiate_with_runtime(
    wasmtime_kmp_module_t *module,
    const wasmtime_kmp_linked_module_t *runtime_modules,
    size_t runtime_module_count,
    const wasmtime_kmp_limits_t *limits,
    const wasmtime_kmp_http_handler_t *http_handler,
    const wasmtime_kmp_storage_t *storage,
    char **error_out
) {
    return wasmtime_kmp_instantiate_with_runtime_and_imports(
        module,
        runtime_modules,
        runtime_module_count,
        NULL,
        0,
        NULL,
        limits,
        http_handler,
        storage,
        error_out
    );
}

wasmtime_kmp_instance_t *wasmtime_kmp_instantiate_with_capabilities(
    wasmtime_kmp_module_t *module,
    const wasmtime_kmp_limits_t *limits,
    const wasmtime_kmp_http_handler_t *http_handler,
    const wasmtime_kmp_storage_t *storage,
    char **error_out
) {
    return wasmtime_kmp_instantiate_with_runtime(
        module,
        NULL,
        0,
        limits,
        http_handler,
        storage,
        error_out
    );
}

wasmtime_kmp_instance_t *wasmtime_kmp_instantiate_with_http(
    wasmtime_kmp_module_t *module,
    const wasmtime_kmp_limits_t *limits,
    const wasmtime_kmp_http_handler_t *http_handler,
    char **error_out
) {
    return wasmtime_kmp_instantiate_with_capabilities(
        module, limits, http_handler, NULL, error_out
    );
}

wasmtime_kmp_instance_t *wasmtime_kmp_instantiate(
    wasmtime_kmp_module_t *module,
    const wasmtime_kmp_limits_t *limits,
    char **error_out
) {
    return wasmtime_kmp_instantiate_with_capabilities(module, limits, NULL, NULL, error_out);
}

wasmtime_kmp_instance_t *wasmtime_kmp_load_with_capabilities(
    const uint8_t *wasm,
    size_t wasm_len,
    const wasmtime_kmp_limits_t *limits,
    const wasmtime_kmp_http_handler_t *http_handler,
    const wasmtime_kmp_storage_t *storage,
    char **error_out
) {
    char *compile_error = NULL;
    int strict_epoch = limits != NULL && limits->max_execution_millis > 0 && limits->fuel <= 0;
    wasmtime_kmp_module_t *module = wasmtime_kmp_compile_internal(
        wasm, wasm_len, strict_epoch, &compile_error
    );
    if (module == NULL) {
        wkmp_http_handler_dispose_value(http_handler);
        wkmp_set_error(error_out, compile_error);
        return NULL;
    }

    char *instantiate_error = NULL;
    wasmtime_kmp_instance_t *instance = wasmtime_kmp_instantiate_with_capabilities(
        module, limits, http_handler, storage, &instantiate_error
    );
    if (instance == NULL) {
        wasmtime_kmp_module_close(module);
        wkmp_set_error(error_out, instantiate_error);
        return NULL;
    }
    wasmtime_kmp_module_close(module);
    return instance;
}

wasmtime_kmp_instance_t *wasmtime_kmp_load_with_runtime_and_imports(
    const uint8_t *wasm,
    size_t wasm_len,
    const wasmtime_kmp_linked_module_t *runtime_modules,
    size_t runtime_module_count,
    const wasmtime_kmp_host_function_t *host_functions,
    size_t host_function_count,
    const wasmtime_kmp_host_imports_t *host_imports,
    const wasmtime_kmp_limits_t *limits,
    const wasmtime_kmp_http_handler_t *http_handler,
    const wasmtime_kmp_storage_t *storage,
    char **error_out
) {
    char *compile_error = NULL;
    int strict_epoch = limits != NULL && limits->max_execution_millis > 0 && limits->fuel <= 0;
    wasmtime_kmp_module_t *module = wasmtime_kmp_compile_internal(
        wasm, wasm_len, strict_epoch, &compile_error
    );
    if (module == NULL) {
        wkmp_http_handler_dispose_value(http_handler);
        wkmp_host_imports_dispose_value(host_imports);
        wkmp_set_error(error_out, compile_error);
        return NULL;
    }

    char *instantiate_error = NULL;
    wasmtime_kmp_instance_t *instance = wasmtime_kmp_instantiate_with_runtime_and_imports(
        module,
        runtime_modules,
        runtime_module_count,
        host_functions,
        host_function_count,
        host_imports,
        limits,
        http_handler,
        storage,
        &instantiate_error
    );
    if (instance == NULL) {
        wasmtime_kmp_module_close(module);
        wkmp_set_error(error_out, instantiate_error);
        return NULL;
    }
    wasmtime_kmp_module_close(module);
    return instance;
}

wasmtime_kmp_instance_t *wasmtime_kmp_load_with_runtime(
    const uint8_t *wasm,
    size_t wasm_len,
    const wasmtime_kmp_linked_module_t *runtime_modules,
    size_t runtime_module_count,
    const wasmtime_kmp_limits_t *limits,
    const wasmtime_kmp_http_handler_t *http_handler,
    const wasmtime_kmp_storage_t *storage,
    char **error_out
) {
    return wasmtime_kmp_load_with_runtime_and_imports(
        wasm,
        wasm_len,
        runtime_modules,
        runtime_module_count,
        NULL,
        0,
        NULL,
        limits,
        http_handler,
        storage,
        error_out
    );
}

wasmtime_kmp_instance_t *wasmtime_kmp_load_with_http(
    const uint8_t *wasm,
    size_t wasm_len,
    const wasmtime_kmp_limits_t *limits,
    const wasmtime_kmp_http_handler_t *http_handler,
    char **error_out
) {
    return wasmtime_kmp_load_with_capabilities(
        wasm, wasm_len, limits, http_handler, NULL, error_out
    );
}

wasmtime_kmp_instance_t *wasmtime_kmp_load(
    const uint8_t *wasm,
    size_t wasm_len,
    const wasmtime_kmp_limits_t *limits,
    char **error_out
) {
    return wasmtime_kmp_load_with_capabilities(wasm, wasm_len, limits, NULL, NULL, error_out);
}


static void wasmtime_kmp_instance_destroy(wasmtime_kmp_instance_t *instance) {
    wkmp_http_request_reset(instance);
    if (instance->http_handler.dispose != NULL) {
        instance->http_handler.dispose(instance->http_handler.user_data);
        instance->http_handler.dispose = NULL;
        instance->http_handler.user_data = NULL;
    }
    if (instance->linker != NULL) wasmtime_linker_delete(instance->linker);
    free(instance->linked_instances);
    instance->linked_instances = NULL;
    instance->linked_instance_count = 0;
    instance->linked_instance_capacity = 0;
    if (instance->host_function_envs != NULL) {
        for (size_t index = 0; index < instance->host_function_env_count; index++) {
            wkmp_host_function_env_delete(instance->host_function_envs[index]);
        }
        free(instance->host_function_envs);
    }
    if (instance->host_imports.dispose != NULL) {
        instance->host_imports.dispose(instance->host_imports.user_data);
        instance->host_imports.dispose = NULL;
        instance->host_imports.user_data = NULL;
    }
    if (instance->wasi != NULL) wasmtime_kmp_wasi_lite_delete(instance->wasi);
    if (instance->store != NULL) wasmtime_store_delete(instance->store);
    if (instance->module_owner != NULL) {
        if (instance->ticker_enabled) {
            wasmtime_kmp_module_disable_ticker(instance->module_owner);
        }
        wasmtime_kmp_module_release(instance->module_owner);
    }
    free(instance);
}

void wasmtime_kmp_instance_release(wasmtime_kmp_instance_t *instance) {
    if (instance == NULL) return;
    if (atomic_fetch_sub_explicit(&instance->refs, 1, memory_order_acq_rel) == 1) {
        wasmtime_kmp_instance_destroy(instance);
    }
}

void wasmtime_kmp_close(wasmtime_kmp_instance_t *instance) {
    if (instance == NULL) return;
    int expected = 0;
    if (atomic_compare_exchange_strong_explicit(
            &instance->closing, &expected, 1,
            memory_order_acq_rel, memory_order_acquire
        )) {
        wasmtime_kmp_instance_release(instance);
    }
}

static void wasmtime_kmp_module_destroy(wasmtime_kmp_module_t *module) {
    if (module->epoch_sync_initialized) {
        pthread_mutex_lock(&module->epoch_mutex);
        module->epoch_stop = 1;
        pthread_cond_broadcast(&module->epoch_cond);
        pthread_mutex_unlock(&module->epoch_mutex);
        if (module->epoch_thread_started) pthread_join(module->epoch_thread, NULL);
        pthread_cond_destroy(&module->epoch_cond);
        pthread_mutex_destroy(&module->epoch_mutex);
    }
    if (module->module != NULL) wasmtime_module_delete(module->module);
    if (module->engine != NULL) wasm_engine_delete(module->engine);
    free(module->cache_dir);
    free(module);
}

void wasmtime_kmp_module_release(wasmtime_kmp_module_t *module) {
    if (module == NULL) return;
    if (atomic_fetch_sub_explicit(&module->refs, 1, memory_order_acq_rel) == 1) {
        wasmtime_kmp_module_destroy(module);
    }
}

void wasmtime_kmp_module_close(wasmtime_kmp_module_t *module) {
    if (module == NULL) return;
    int expected = 0;
    if (atomic_compare_exchange_strong_explicit(
            &module->closing, &expected, 1,
            memory_order_acq_rel, memory_order_acquire
        )) {
        wasmtime_kmp_module_release(module);
    }
}

void wasmtime_kmp_string_free(char *string) {
    free(string);
}

