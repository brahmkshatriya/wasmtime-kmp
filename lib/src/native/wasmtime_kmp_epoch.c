#include "wasmtime_kmp_internal.h"


#define WASMTIME_KMP_EPOCH_TICK_MILLIS UINT64_C(10)

static uint64_t monotonic_now_ns(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) return 0;
    return (uint64_t) ts.tv_sec * UINT64_C(1000000000) + (uint64_t) ts.tv_nsec;
}

static void realtime_after_millis(uint64_t millis, struct timespec *out) {
    clock_gettime(CLOCK_REALTIME, out);
    uint64_t add_ns = (millis % 1000) * UINT64_C(1000000);
    uint64_t ns = (uint64_t) out->tv_nsec + add_ns;
    out->tv_sec += (time_t) (millis / 1000 + ns / UINT64_C(1000000000));
    out->tv_nsec = (long) (ns % UINT64_C(1000000000));
}

static void *wasmtime_kmp_epoch_thread_main(void *data) {
    wasmtime_kmp_module_t *module = data;
    pthread_mutex_lock(&module->epoch_mutex);
    while (!module->epoch_stop) {
        while (!module->epoch_stop && module->timed_instances == 0) {
            pthread_cond_wait(&module->epoch_cond, &module->epoch_mutex);
        }
        if (module->epoch_stop) break;
        struct timespec deadline;
        realtime_after_millis(WASMTIME_KMP_EPOCH_TICK_MILLIS, &deadline);
        int rc = pthread_cond_timedwait(&module->epoch_cond, &module->epoch_mutex, &deadline);
        if (rc == ETIMEDOUT && !module->epoch_stop && module->timed_instances > 0) {
            wasm_engine_t *engine = module->engine;
            pthread_mutex_unlock(&module->epoch_mutex);
            wasmtime_engine_increment_epoch(engine);
            pthread_mutex_lock(&module->epoch_mutex);
        }
    }
    pthread_mutex_unlock(&module->epoch_mutex);
    return NULL;
}

int wasmtime_kmp_module_try_retain(wasmtime_kmp_module_t *module) {
    if (module == NULL || atomic_load_explicit(&module->closing, memory_order_acquire)) return 0;
    if (!wkmp_atomic_ref_try_retain(&module->refs)) return 0;
    if (atomic_load_explicit(&module->closing, memory_order_acquire)) {
        wasmtime_kmp_module_release(module);
        return 0;
    }
    return 1;
}

int wasmtime_kmp_module_enable_ticker(wasmtime_kmp_module_t *module) {
    pthread_mutex_lock(&module->epoch_mutex);
    if (!module->epoch_thread_started) {
        module->epoch_stop = 0;
        if (pthread_create(&module->epoch_thread, NULL, wasmtime_kmp_epoch_thread_main, module) != 0) {
            pthread_mutex_unlock(&module->epoch_mutex);
            return 0;
        }
        module->epoch_thread_started = 1;
    }
    module->timed_instances++;
    pthread_cond_signal(&module->epoch_cond);
    pthread_mutex_unlock(&module->epoch_mutex);
    return 1;
}

void wasmtime_kmp_module_disable_ticker(wasmtime_kmp_module_t *module) {
    pthread_mutex_lock(&module->epoch_mutex);
    if (module->timed_instances > 0) module->timed_instances--;
    pthread_cond_signal(&module->epoch_cond);
    pthread_mutex_unlock(&module->epoch_mutex);
}

static uint64_t execution_deadline_ticks(uint64_t millis) {
    if (millis == 0) return 0;
    uint64_t ticks = millis / WASMTIME_KMP_EPOCH_TICK_MILLIS;
    if (millis % WASMTIME_KMP_EPOCH_TICK_MILLIS != 0) ticks++;
    return ticks == 0 ? 1 : ticks;
}

uint64_t wkmp_execution_deadline_ns(uint64_t millis) {
    if (millis == 0) return 0;
    uint64_t now = monotonic_now_ns();
    uint64_t add = millis > UINT64_MAX / UINT64_C(1000000)
        ? UINT64_MAX : millis * UINT64_C(1000000);
    return UINT64_MAX - now < add ? UINT64_MAX : now + add;
}

int wkmp_execution_deadline_expired(uint64_t deadline_ns) {
    return deadline_ns != 0 && monotonic_now_ns() >= deadline_ns;
}

void wkmp_reset_execution_deadline(wasmtime_kmp_instance_t *instance) {
    if (instance == NULL || instance->module_owner == NULL
        || !instance->module_owner->epoch_interruption_enabled) return;
    /* With epoch interruption enabled Wasmtime stores start at deadline 0,
     * which means immediate interruption. A zero SDK limit means disabled, so
     * explicitly place that deadline effectively out of reach. */
    uint64_t ticks = instance->max_execution_millis == 0
        ? UINT64_MAX / UINT64_C(2)
        : execution_deadline_ticks(instance->max_execution_millis);
    wasmtime_context_set_epoch_deadline(wasmtime_store_context(instance->store), ticks);
}

