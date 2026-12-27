#include "wasmtime_kmp_internal.h"


#define WASMTIME_KMP_EPOCH_TICK_MILLIS UINT64_C(10)

uint64_t wkmp_monotonic_now_ns(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) return 0;
    return (uint64_t) ts.tv_sec * UINT64_C(1000000000) + (uint64_t) ts.tv_nsec;
}

static void wkmp_deadline_pause_lock(wasmtime_kmp_instance_t *instance) {
    int expected = 0;
    while (!atomic_compare_exchange_weak_explicit(
        &instance->deadline_pause_lock,
        &expected,
        1,
        memory_order_acquire,
        memory_order_relaxed
    )) {
        expected = 0;
        sched_yield();
    }
}

static void wkmp_deadline_pause_unlock(wasmtime_kmp_instance_t *instance) {
    atomic_store_explicit(&instance->deadline_pause_lock, 0, memory_order_release);
}

static void realtime_after_millis(uint64_t millis, struct timespec *out) {
    clock_gettime(CLOCK_REALTIME, out);
    uint64_t add_ns = (millis % 1000) * UINT64_C(1000000);
    uint64_t ns = (uint64_t) out->tv_nsec + add_ns;
    out->tv_sec += (time_t) (millis / 1000 + ns / UINT64_C(1000000000));
    out->tv_nsec = (long) (ns % UINT64_C(1000000000));
}

static void *wasmtime_kmp_epoch_thread_main(void *data) {
    wkmp_shared_engine_t *shared = data;
    pthread_mutex_lock(&shared->epoch_mutex);
    while (!shared->epoch_stop) {
        while (!shared->epoch_stop && shared->timed_instances == 0) {
            pthread_cond_wait(&shared->epoch_cond, &shared->epoch_mutex);
        }
        if (shared->epoch_stop) break;
        struct timespec deadline;
        realtime_after_millis(WASMTIME_KMP_EPOCH_TICK_MILLIS, &deadline);
        int rc = pthread_cond_timedwait(&shared->epoch_cond, &shared->epoch_mutex, &deadline);
        if (rc == ETIMEDOUT && !shared->epoch_stop && shared->timed_instances > 0) {
            wasm_engine_t *engine = shared->engine;
            pthread_mutex_unlock(&shared->epoch_mutex);
            wasmtime_engine_increment_epoch(engine);
            pthread_mutex_lock(&shared->epoch_mutex);
        }
    }
    pthread_mutex_unlock(&shared->epoch_mutex);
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
    if (module == NULL || module->shared_engine == NULL) return 0;
    wkmp_shared_engine_t *shared = module->shared_engine;
    pthread_mutex_lock(&shared->epoch_mutex);
    if (!shared->epoch_thread_started) {
        shared->epoch_stop = 0;
        if (pthread_create(&shared->epoch_thread, NULL, wasmtime_kmp_epoch_thread_main, shared) != 0) {
            pthread_mutex_unlock(&shared->epoch_mutex);
            return 0;
        }
        shared->epoch_thread_started = 1;
    }
    shared->timed_instances++;
    pthread_cond_signal(&shared->epoch_cond);
    pthread_mutex_unlock(&shared->epoch_mutex);
    return 1;
}

void wasmtime_kmp_module_disable_ticker(wasmtime_kmp_module_t *module) {
    if (module == NULL || module->shared_engine == NULL) return;
    wkmp_shared_engine_t *shared = module->shared_engine;
    pthread_mutex_lock(&shared->epoch_mutex);
    if (shared->timed_instances > 0) shared->timed_instances--;
    pthread_cond_signal(&shared->epoch_cond);
    pthread_mutex_unlock(&shared->epoch_mutex);
}

static uint64_t execution_deadline_ticks(uint64_t millis) {
    if (millis == 0) return 0;
    uint64_t ticks = millis / WASMTIME_KMP_EPOCH_TICK_MILLIS;
    if (millis % WASMTIME_KMP_EPOCH_TICK_MILLIS != 0) ticks++;
    return ticks == 0 ? 1 : ticks;
}

uint64_t wkmp_execution_deadline_ns(uint64_t millis) {
    if (millis == 0) return 0;
    uint64_t now = wkmp_monotonic_now_ns();
    uint64_t add = millis > UINT64_MAX / UINT64_C(1000000)
        ? UINT64_MAX : millis * UINT64_C(1000000);
    return UINT64_MAX - now < add ? UINT64_MAX : now + add;
}

int wkmp_execution_deadline_expired(uint64_t deadline_ns) {
    return deadline_ns != 0 && wkmp_monotonic_now_ns() >= deadline_ns;
}

void wasmtime_kmp_instance_set_deadline_paused(
    wasmtime_kmp_instance_t *instance,
    int paused
) {
    if (instance == NULL) return;
    wkmp_deadline_pause_lock(instance);
    if (paused) {
        if (instance->deadline_pause_depth == 0) {
            instance->deadline_pause_started_ns = wkmp_monotonic_now_ns();
        }
        if (instance->deadline_pause_depth < INT_MAX) {
            instance->deadline_pause_depth++;
        }
    } else if (instance->deadline_pause_depth > 0) {
        instance->deadline_pause_depth--;
        if (instance->deadline_pause_depth == 0) {
            uint64_t now = wkmp_monotonic_now_ns();
            uint64_t elapsed = now >= instance->deadline_pause_started_ns
                ? now - instance->deadline_pause_started_ns : 0;
            instance->deadline_paused_total_ns =
                UINT64_MAX - instance->deadline_paused_total_ns < elapsed
                    ? UINT64_MAX : instance->deadline_paused_total_ns + elapsed;
            instance->deadline_pause_started_ns = 0;
        }
    }
    wkmp_deadline_pause_unlock(instance);
}

uint64_t wkmp_instance_paused_ns_now(
    wasmtime_kmp_instance_t *instance,
    int *is_paused_out
) {
    if (instance == NULL) {
        if (is_paused_out != NULL) *is_paused_out = 0;
        return 0;
    }
    wkmp_deadline_pause_lock(instance);
    int is_paused = instance->deadline_pause_depth > 0;
    uint64_t total = instance->deadline_paused_total_ns;
    if (is_paused) {
        uint64_t now = wkmp_monotonic_now_ns();
        uint64_t ongoing = now >= instance->deadline_pause_started_ns
            ? now - instance->deadline_pause_started_ns : 0;
        total = UINT64_MAX - total < ongoing ? UINT64_MAX : total + ongoing;
    }
    wkmp_deadline_pause_unlock(instance);
    if (is_paused_out != NULL) *is_paused_out = is_paused;
    return total;
}

void wkmp_set_execution_deadline_unlimited(wasmtime_kmp_instance_t *instance) {
    if (instance == NULL || instance->store == NULL || instance->module_owner == NULL
        || !instance->module_owner->epoch_interruption_enabled) return;
    wasmtime_context_set_epoch_deadline(
        wasmtime_store_context(instance->store),
        UINT64_MAX / UINT64_C(2)
    );
}

void wkmp_set_execution_deadline_millis(wasmtime_kmp_instance_t *instance, uint64_t millis) {
    if (instance == NULL || instance->store == NULL || instance->module_owner == NULL
        || !instance->module_owner->epoch_interruption_enabled) return;
    if (millis == 0) {
        wkmp_set_execution_deadline_unlimited(instance);
        return;
    }
    wasmtime_context_set_epoch_deadline(
        wasmtime_store_context(instance->store),
        execution_deadline_ticks(millis)
    );
}

void wkmp_reset_execution_deadline(wasmtime_kmp_instance_t *instance) {
    if (instance == NULL || instance->store == NULL || instance->module_owner == NULL
        || !instance->module_owner->epoch_interruption_enabled) return;
    /* With epoch interruption enabled Wasmtime stores start at deadline 0,
     * which means immediate interruption. A zero SDK limit or an active pause
     * disables the deadline, so explicitly place it effectively out of reach. */
    int is_paused = 0;
    wkmp_instance_paused_ns_now(instance, &is_paused);
    if (is_paused || instance->max_execution_millis == 0) {
        wkmp_set_execution_deadline_unlimited(instance);
    } else {
        wkmp_set_execution_deadline_millis(instance, instance->max_execution_millis);
    }
}

