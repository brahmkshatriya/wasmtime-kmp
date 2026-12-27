(instantiateSource, wasm, runtimeModules, storagePath, guestPath, storageReadOnly,
        maxMemoryBytes, maxTableElements, maxModuleBytes, maxHostCallBytes, maxOutputBytes,
        maxWasiPollMillis, storageMaxBytes, storageMaxEntries, storageMaxFileBytes, onClose, executeHttp) => {
        let worker = null;
        let objectUrl = null;
        let closed = false;
        let nextCallId = 1;
        const pending = new Map();
        let deadlinePauseDepth = 0;
        let readyResolve = null;
        let readyReject = null;

        const workerBody = String.raw`
const instantiate = (` + instantiateSource + String.raw`);
const PENDING = 0;
const SUCCESS = 1;
const FAILURE = 2;
const CANCELLED = 3;
const pendingHttp = new Map();
let nextHttpId = 1;
let runtimeState = null;
let config = null;
let activeCallId = null;
let cancelWake = null;
const cancelledCalls = new Set();
let callQueue = Promise.resolve();

const readU32 = (bytes, start) => {
    let value = 0;
    let shift = 0;
    let offset = start;
    for (let i = 0; i < 5; i++) {
        if (offset >= bytes.length) throw new Error('truncated Wasm LEB');
        const byte = bytes[offset++];
        value |= (byte & 0x7f) << shift;
        if ((byte & 0x80) === 0) return { value: value >>> 0, offset };
        shift += 7;
    }
    throw new Error('invalid Wasm LEB');
};
const encodeU32 = (value) => {
    const out = [];
    let current = value >>> 0;
    do {
        let byte = current & 0x7f;
        current >>>= 7;
        if (current !== 0) byte |= 0x80;
        out.push(byte);
    } while (current !== 0);
    return new Uint8Array(out);
};
const concatBytes = (parts) => {
    let total = 0;
    for (const part of parts) total += part.length;
    const out = new Uint8Array(total);
    let offset = 0;
    for (const part of parts) { out.set(part, offset); offset += part.length; }
    return out;
};
const MAX_WASM_TABLES = 4;
const MAX_WASM_MEMORIES = 1;

const transformModule = (input, maxMemoryBytes, maxTableElements, maxModuleBytes, storeCounters = null) => {
    const bytes = input instanceof Uint8Array ? input : new Uint8Array(input);
    if (maxModuleBytes > 0 && bytes.length > maxModuleBytes) {
        throw new Error('Wasm module exceeds configured size limit');
    }
    if (bytes.length < 8 || bytes[0] !== 0 || bytes[1] !== 0x61 || bytes[2] !== 0x73 || bytes[3] !== 0x6d) {
        throw new Error('invalid Wasm module');
    }
    const parts = [bytes.slice(0, 8)];
    let offset = 8;
    const maxPages = maxMemoryBytes > 0 ? Math.floor(maxMemoryBytes / 65536) : 0;
    while (offset < bytes.length) {
        const sectionStart = offset;
        const id = bytes[offset++];
        const sizeInfo = readU32(bytes, offset);
        const size = sizeInfo.value;
        offset = sizeInfo.offset;
        const payloadStart = offset;
        const payloadEnd = payloadStart + size;
        if (payloadEnd > bytes.length) throw new Error('truncated Wasm section');

        if (id === 4) {
            let cursor = payloadStart;
            const countInfo = readU32(bytes, cursor);
            cursor = countInfo.offset;
            if (countInfo.value > MAX_WASM_TABLES) {
                throw new Error('Wasm module exceeds maximum table count');
            }
            if (storeCounters !== null) {
                storeCounters.tables += countInfo.value;
                if (storeCounters.tables > MAX_WASM_TABLES) {
                    throw new Error('Wasm store exceeds maximum table count');
                }
            }
            if (maxTableElements <= 0) {
                parts.push(bytes.slice(sectionStart, payloadEnd));
                offset = payloadEnd;
                continue;
            }
            const payloadParts = [encodeU32(countInfo.value)];
            for (let index = 0; index < countInfo.value; index++) {
                if (cursor >= payloadEnd) throw new Error('truncated Wasm table section');
                const refType = bytes[cursor++];
                // Kotlin/Wasm and the core table proposal use funcref/externref here.
                // Typed references have a multi-byte encoding and are rejected rather
                // than being rewritten incorrectly.
                if (refType !== 0x70 && refType !== 0x6f) {
                    throw new Error('unsupported WebAssembly table reference type');
                }
                const flagsInfo = readU32(bytes, cursor);
                const flags = flagsInfo.value;
                cursor = flagsInfo.offset;
                if ((flags & ~1) !== 0) {
                    throw new Error('browser sandbox supports only standard 32-bit unshared Wasm tables');
                }
                const minInfo = readU32(bytes, cursor);
                const minimum = minInfo.value;
                cursor = minInfo.offset;
                let existingMaximum = null;
                if ((flags & 1) !== 0) {
                    const maxInfo = readU32(bytes, cursor);
                    existingMaximum = maxInfo.value;
                    cursor = maxInfo.offset;
                }
                if (minimum > maxTableElements) {
                    throw new Error('Wasm table minimum exceeds configured table limit');
                }
                const maximum = existingMaximum === null
                    ? maxTableElements
                    : Math.min(existingMaximum, maxTableElements);
                payloadParts.push(
                    new Uint8Array([refType]),
                    encodeU32(flags | 1),
                    encodeU32(minimum),
                    encodeU32(maximum),
                );
            }
            if (cursor !== payloadEnd) throw new Error('unsupported Wasm table section encoding');
            const payload = concatBytes(payloadParts);
            parts.push(new Uint8Array([id]), encodeU32(payload.length), payload);
        } else if (id === 5) {
            let cursor = payloadStart;
            const countInfo = readU32(bytes, cursor);
            cursor = countInfo.offset;
            if (countInfo.value > MAX_WASM_MEMORIES) {
                throw new Error('multi-memory WebAssembly modules are not permitted');
            }
            if (storeCounters !== null) {
                storeCounters.memories += countInfo.value;
                if (storeCounters.memories > MAX_WASM_MEMORIES) {
                    throw new Error('Wasm store exceeds maximum linear memory count');
                }
            }
            const payloadParts = [encodeU32(countInfo.value)];
            for (let index = 0; index < countInfo.value; index++) {
                const flagsInfo = readU32(bytes, cursor);
                const flags = flagsInfo.value;
                cursor = flagsInfo.offset;
                if ((flags & ~1) !== 0) {
                    throw new Error('browser sandbox supports only standard 32-bit unshared Wasm memory');
                }
                const minInfo = readU32(bytes, cursor);
                const minimum = minInfo.value;
                cursor = minInfo.offset;
                let existingMaximum = null;
                if ((flags & 1) !== 0) {
                    const maxInfo = readU32(bytes, cursor);
                    existingMaximum = maxInfo.value;
                    cursor = maxInfo.offset;
                }
                if (maxMemoryBytes > 0) {
                    if (maxPages <= 0) throw new Error('configured memory limit is below one Wasm page');
                    if (minimum > maxPages) {
                        throw new Error('Wasm memory minimum exceeds configured memory limit');
                    }
                    const maximum = existingMaximum === null ? maxPages : Math.min(existingMaximum, maxPages);
                    payloadParts.push(encodeU32(flags | 1), encodeU32(minimum), encodeU32(maximum));
                } else {
                    payloadParts.push(encodeU32(flags), encodeU32(minimum));
                    if (existingMaximum !== null) payloadParts.push(encodeU32(existingMaximum));
                }
            }
            if (cursor !== payloadEnd) throw new Error('unsupported Wasm memory section encoding');
            const payload = concatBytes(payloadParts);
            parts.push(new Uint8Array([id]), encodeU32(payload.length), payload);
        } else {
            parts.push(bytes.slice(sectionStart, payloadEnd));
        }
        offset = payloadEnd;
    }
    return concatBytes(parts);
};
const checkMemory = (runtime, maxBytes) => {
    if (maxBytes > 0 && runtime.memory.buffer.byteLength > maxBytes) {
        throw new Error('Wasm memory limit exceeded');
    }
};
const invokeAsync = async (fn, first, second) => {
    if (typeof fn !== 'function') throw new Error('required extension export is missing');
    if (typeof WebAssembly.promising === 'function') {
        return (await WebAssembly.promising(fn)(first, second)) | 0;
    }
    return fn(first, second) | 0;
};
const BULK_WINDOW_BYTES = 256 * 1024;
const resolveExtensionExport = (runtime, name) => {
    const direct = runtime.instance.exports[name];
    if (typeof direct === 'function') return direct;
    if (name.startsWith('__wasmtime_extension_') && Array.isArray(runtime.linkedInstances)) {
        for (let i = runtime.linkedInstances.length - 1; i >= 0; i--) {
            const candidate = runtime.linkedInstances[i].exports[name];
            if (typeof candidate === 'function') return candidate;
        }
    }
    return undefined;
};
const messageBytes = (runtime, lengthName, windowName, maxBytes) => {
    const lengthFn = resolveExtensionExport(runtime, lengthName);
    const windowFn = resolveExtensionExport(runtime, windowName);
    if (typeof lengthFn !== 'function' || typeof windowFn !== 'function') throw new Error('required extension export is missing');
    const length = lengthFn(0, 0) | 0;
    if (length === 0) return new Uint8Array(0);
    if (length < 0 || length > maxBytes) throw new Error('extension result/error exceeds configured size limit');
    const bytes = new Uint8Array(length);
    for (let offset = 0; offset < length; offset += BULK_WINDOW_BYTES) {
        const chunk = Math.min(BULK_WINDOW_BYTES, length - offset);
        const ptr = windowFn(offset, chunk) | 0;
        if (ptr < 0) throw new Error('extension rejected result window');
        bytes.set(new Uint8Array(runtime.memory.buffer, ptr, chunk), offset);
    }
    return bytes;
};
const decodeFailure = (bytes) => {
    if (bytes.length < 4 || bytes[0] !== 87 || bytes[1] !== 69 || bytes[2] !== 88 || bytes[3] !== 1) {
        return { type: 'Throwable', message: bytes.length === 0 ? 'unknown extension error' : new TextDecoder().decode(bytes), stack: '' };
    }
    let offset = 4;
    const readField = () => {
        if (offset + 4 > bytes.length) return '';
        const length = (bytes[offset]) |
            (bytes[offset + 1] << 8) |
            (bytes[offset + 2] << 16) |
            (bytes[offset + 3] << 24);
        offset += 4;
        if (length < 0 || offset + length > bytes.length) return '';
        const value = new TextDecoder().decode(bytes.slice(offset, offset + length));
        offset += length;
        return value;
    };
    return {
        type: readField() || 'Throwable',
        message: readField() || 'extension call failed',
        stack: readField(),
    };
};
const executeHttp = (metadata, body) => new Promise((resolve, reject) => {
    const id = nextHttpId++;
    pendingHttp.set(id, { resolve, reject });
    self.postMessage({ type: 'http', id, metadata, body });
});


const postWorkerError = (callId, error) => {
    self.postMessage({
        type: 'worker-error',
        callId,
        message: error && error.message ? String(error.message) : String(error),
    });
};

const initialize = async (msg) => {
    if (runtimeState !== null) throw new Error('extension worker is already initialized');
    const storeCounters = { memories: 0, tables: 0 };
    const rootBytes = transformModule(msg.wasm, msg.maxMemoryBytes, msg.maxTableElements, msg.maxModuleBytes, storeCounters);
    const linked = msg.runtimeModules.map((entry) => ({
        name: entry.name,
        bytes: transformModule(entry.bytes, msg.maxMemoryBytes, msg.maxTableElements, msg.maxModuleBytes, storeCounters),
    }));
    const module = new WebAssembly.Module(rootBytes);
    const runtime = instantiate(
        module,
        linked,
        [],
        msg.storagePath,
        msg.guestPath,
        msg.storageReadOnly,
        msg.maxHostCallBytes,
        msg.maxOutputBytes,
        msg.maxWasiPollMillis,
        msg.storageMaxBytes,
        msg.storageMaxEntries,
        msg.storageMaxFileBytes,
        () => { throw new Error('custom host imports are unavailable to extension workers'); },
        executeHttp,
    );
    checkMemory(runtime, msg.maxMemoryBytes);
    if (typeof runtime.instance.exports._start === 'function') {
        if (typeof WebAssembly.promising === 'function') {
            await WebAssembly.promising(runtime.instance.exports._start)();
        } else {
            runtime.instance.exports._start();
        }
        checkMemory(runtime, msg.maxMemoryBytes);
    }
    runtimeState = { runtime };
    config = {
        storagePath: msg.storagePath,
        storageReadOnly: msg.storageReadOnly,
        maxMemoryBytes: msg.maxMemoryBytes,
    };
};

const executeInvocation = async (msg) => {
    if (runtimeState === null || config === null) throw new Error('extension worker is not initialized');
    if (cancelledCalls.has(msg.callId)) {
        cancelledCalls.delete(msg.callId);
        self.postMessage({
            type: 'cancelled', callId: msg.callId,
            failure: { type: 'CancellationException', message: 'extension call cancelled', stack: '' },
        });
        return;
    }

    const runtime = runtimeState.runtime;
    const prepareArguments = resolveExtensionExport(runtime, '__wasmtime_extension_argument_prepare');
    const argumentWindow = resolveExtensionExport(runtime, '__wasmtime_extension_argument_window');
    const argumentCommit = resolveExtensionExport(runtime, '__wasmtime_extension_argument_commit');
    const start = resolveExtensionExport(runtime, '__wasmtime_extension_start');
    const poll = resolveExtensionExport(runtime, '__wasmtime_extension_poll');
    const nextWake = resolveExtensionExport(runtime, '__wasmtime_extension_next_wake_millis');
    const cancel = resolveExtensionExport(runtime, '__wasmtime_extension_cancel');

    if (msg.maxArgumentBytes > 0 && msg.arguments.length > msg.maxArgumentBytes) {
        throw new Error('extension argument payload exceeds configured size limit');
    }
    if (typeof prepareArguments !== 'function' || typeof argumentWindow !== 'function' || typeof argumentCommit !== 'function') {
        throw new Error('required extension argument exports are missing');
    }
    if ((prepareArguments(msg.arguments.length, 0) | 0) !== 0) throw new Error('extension rejected argument payload');
    for (let offset = 0; offset < msg.arguments.length; offset += BULK_WINDOW_BYTES) {
        const chunk = Math.min(BULK_WINDOW_BYTES, msg.arguments.length - offset);
        const ptr = argumentWindow(chunk, 0) | 0;
        if (ptr < 0) throw new Error('extension rejected argument window');
        new Uint8Array(runtime.memory.buffer, ptr, chunk).set(msg.arguments.subarray(offset, offset + chunk));
        if ((argumentCommit(offset, chunk) | 0) !== 0) throw new Error('extension rejected argument commit');
    }

    const sleepWake = (ms) => new Promise((resolve) => {
        const timer = setTimeout(() => {
            cancelWake = null;
            resolve();
        }, ms);
        cancelWake = () => {
            clearTimeout(timer);
            cancelWake = null;
            resolve();
        };
    });

    activeCallId = msg.callId;
    let state = PENDING;
    try {
        state = await invokeAsync(start, msg.methodId, 0);
        let lastPoll = performance.now();
        while (state === PENDING) {
            if (cancelledCalls.has(msg.callId) && typeof cancel === 'function') {
                state = await invokeAsync(cancel, 0, 0);
                if (state !== PENDING) break;
            }
            const wake = typeof nextWake === 'function' ? (nextWake(0, 0) | 0) : -1;
            if (wake > 0) await sleepWake(wake);
            else if (wake === 0) await Promise.resolve();
            else await sleepWake(1);

            if (cancelledCalls.has(msg.callId) && typeof cancel === 'function') {
                state = await invokeAsync(cancel, 0, 0);
            } else {
                const now = performance.now();
                const elapsed = Math.max(0, Math.min(2147483647, Math.floor(now - lastPoll)));
                state = await invokeAsync(poll, elapsed, 0);
                lastPoll = now;
            }
            checkMemory(runtime, config.maxMemoryBytes);
        }
    } finally {
        if (state === PENDING && typeof cancel === 'function') {
            try { state = await invokeAsync(cancel, 0, 0); } catch (_) {}
        }
        cancelWake = null;
        activeCallId = null;
        cancelledCalls.delete(msg.callId);
    }

    if (state === SUCCESS) {
        const bytes = messageBytes(runtime, '__wasmtime_extension_result_length', '__wasmtime_extension_result_window', msg.maxResultBytes);
        self.postMessage({ type: 'result', callId: msg.callId, bytes }, [bytes.buffer]);
    } else if (state === FAILURE) {
        const bytes = messageBytes(runtime, '__wasmtime_extension_error_length', '__wasmtime_extension_error_window', msg.maxResultBytes);
        self.postMessage({ type: 'failure', callId: msg.callId, failure: decodeFailure(bytes) });
    } else if (state === CANCELLED) {
        const bytes = messageBytes(runtime, '__wasmtime_extension_error_length', '__wasmtime_extension_error_window', msg.maxResultBytes);
        self.postMessage({ type: 'cancelled', callId: msg.callId, failure: decodeFailure(bytes) });
    } else {
        throw new Error('invalid extension call state: ' + state);
    }
};

const executeWithStorageLock = async (msg) => {
    if (config.storagePath && !config.storageReadOnly) {
        if (!self.navigator || !self.navigator.locks || typeof self.navigator.locks.request !== 'function') {
            throw new Error('Web Locks are required for writable sandbox storage');
        }
        let acquired = false;
        const lockName = 'wasmtime-kmp-storage:' + config.storagePath;
        await self.navigator.locks.request(lockName, { mode: 'exclusive', ifAvailable: true }, async (lock) => {
            if (lock === null) return;
            acquired = true;
            await executeInvocation(msg);
        });
        if (!acquired) throw new Error('sandbox storage is already in use');
    } else {
        await executeInvocation(msg);
    }
};

self.onmessage = (event) => {
    const msg = event.data;
    if (!msg) return;
    if (msg.type === 'http-response') {
        const pending = pendingHttp.get(msg.id);
        if (pending) { pendingHttp.delete(msg.id); pending.resolve({ metadata: msg.metadata, body: msg.body }); }
        return;
    }
    if (msg.type === 'http-error') {
        const pending = pendingHttp.get(msg.id);
        if (pending) { pendingHttp.delete(msg.id); pending.reject(new Error(msg.message || 'HTTP capability failed')); }
        return;
    }
    if (msg.type === 'cancel') {
        cancelledCalls.add(msg.callId);
        if (activeCallId === msg.callId) {
            if (cancelWake !== null) cancelWake();
            if (runtimeState !== null) {
                const cancel = resolveExtensionExport(runtimeState.runtime, '__wasmtime_extension_cancel');
                if (typeof cancel === 'function') invokeAsync(cancel, 0, 0).catch(() => {});
            }
        }
        return;
    }
    if (msg.type === 'init') {
        initialize(msg).then(
            () => self.postMessage({ type: 'ready' }),
            (error) => postWorkerError(null, error),
        );
        return;
    }
    if (msg.type !== 'invoke') return;

    const run = async () => {
        try {
            await executeWithStorageLock(msg);
        } catch (error) {
            postWorkerError(msg.callId, error);
        }
    };
    callQueue = callQueue.then(run, run);
};
`;

        const cleanup = () => {
            if (worker !== null) { worker.terminate(); worker = null; }
            if (objectUrl !== null) { URL.revokeObjectURL(objectUrl); objectUrl = null; }
        };
        const makeClosedError = (message) => {
            const error = new Error(message || 'extension worker is closed');
            error.name = 'WasmtimeExtensionClosed';
            return error;
        };
        const makeCancelError = (message) => {
            const error = new Error(message || 'extension execution cancelled');
            error.name = 'WasmtimeExtensionCancelled';
            return error;
        };
        const failAll = (error) => {
            if (closed) return;
            closed = true;
            cleanup();
            if (readyReject !== null) readyReject(error);
            readyResolve = null;
            readyReject = null;
            for (const entry of pending.values()) {
                if (entry.timer !== null) clearTimeout(entry.timer);
                if (entry.graceTimer !== null) clearTimeout(entry.graceTimer);
                entry.reject(error);
            }
            pending.clear();
            if (typeof onClose === 'function') {
                try { onClose(); } catch (_) {}
            }
        };

        const ready = new Promise((resolve, reject) => {
            readyResolve = resolve;
            readyReject = reject;
        });

        try {
            const blob = new Blob([workerBody], { type: 'text/javascript' });
            objectUrl = URL.createObjectURL(blob);
            worker = new Worker(objectUrl);
        } catch (error) {
            failAll(error);
        }

        if (worker !== null) {
            worker.onmessage = (event) => {
                const msg = event.data;
                if (!msg) return;
                if (msg.type === 'http') {
                    Promise.resolve(executeHttp(msg.metadata, msg.body)).then(
                        (response) => {
                            if (closed || worker === null) return;
                            worker.postMessage({ type: 'http-response', id: msg.id, metadata: response.metadata, body: response.body });
                        },
                        (error) => {
                            if (closed || worker === null) return;
                            worker.postMessage({ type: 'http-error', id: msg.id, message: error && error.message ? String(error.message) : String(error) });
                        },
                    );
                    return;
                }
                if (msg.type === 'ready') {
                    if (readyResolve !== null) readyResolve(true);
                    readyResolve = null;
                    readyReject = null;
                    return;
                }
                if (msg.type === 'worker-error' && msg.callId == null) {
                    failAll(new Error(msg.message || 'extension worker initialization failed'));
                    return;
                }
                if (msg.callId == null) return;
                const entry = pending.get(msg.callId);
                if (!entry) return;
                pending.delete(msg.callId);
                if (entry.timer !== null) clearTimeout(entry.timer);
                if (entry.graceTimer !== null) clearTimeout(entry.graceTimer);

                if (msg.type === 'result') {
                    entry.resolve(msg.bytes);
                } else if (msg.type === 'cancelled') {
                    const failure = msg.failure || {};
                    const error = new Error(failure.message || 'extension call cancelled');
                    error.name = 'WasmtimeExtensionCancelled';
                    error.remoteType = failure.type || 'CancellationException';
                    error.guestStack = failure.stack || '';
                    entry.reject(error);
                } else if (msg.type === 'failure') {
                    const failure = msg.failure || {};
                    const error = new Error(failure.message || 'extension call failed');
                    error.name = 'WasmtimeExtensionRemote';
                    error.remoteType = failure.type || 'Throwable';
                    error.guestStack = failure.stack || '';
                    entry.reject(error);
                } else if (msg.type === 'worker-error') {
                    entry.reject(new Error(msg.message || 'extension worker call failed'));
                }
            };
            worker.onerror = (event) => failAll(new Error(event.message || 'extension worker failed'));
            worker.postMessage({
                type: 'init', wasm, runtimeModules, storagePath, guestPath, storageReadOnly,
                maxMemoryBytes, maxTableElements, maxModuleBytes, maxHostCallBytes, maxOutputBytes,
                maxWasiPollMillis, storageMaxBytes, storageMaxEntries, storageMaxFileBytes,
            });
        }

        const armDeadlineTimer = (entry) => {
            if (closed || deadlinePauseDepth > 0 || entry.remainingMillis <= 0 || entry.timer !== null) {
                return;
            }
            entry.startedAt = performance.now();
            entry.timer = setTimeout(() => {
                entry.timer = null;
                const error = new Error('extension execution timed out after ' + entry.totalExecutionMillis + ' ms');
                error.name = 'WasmtimeExtensionTimeout';
                failAll(error);
            }, Math.max(0, entry.remainingMillis));
        };
        const pauseDeadlineEntry = (entry) => {
            if (entry.timer !== null) {
                clearTimeout(entry.timer);
                entry.timer = null;
            }
            if (entry.startedAt !== null) {
                const elapsed = Math.max(0, performance.now() - entry.startedAt);
                entry.remainingMillis = Math.max(0, entry.remainingMillis - elapsed);
                entry.startedAt = null;
            }
        };

        return {
            ready,
            get closed() { return closed; },
            pauseDeadline() {
                deadlinePauseDepth++;
                if (deadlinePauseDepth === 1) {
                    for (const entry of pending.values()) {
                        pauseDeadlineEntry(entry);
                    }
                }
            },
            resumeDeadline() {
                if (deadlinePauseDepth <= 0) return;
                deadlinePauseDepth--;
                if (deadlinePauseDepth === 0 && !closed) {
                    for (const entry of pending.values()) {
                        if (entry.graceTimer === null) armDeadlineTimer(entry);
                    }
                }
            },
            invoke(methodId, argumentBytes, maxArgumentBytes, maxResultBytes, maxExecutionMillis) {
                let callId = null;
                let cancelled = false;
                let rejectOuter = null;
                const promise = new Promise((resolve, reject) => {
                    rejectOuter = reject;
                    ready.then(() => {
                        if (cancelled) return;
                        if (closed || worker === null) {
                            reject(makeClosedError('extension worker is closed'));
                            return;
                        }
                        callId = nextCallId++;
                        const entry = {
                            resolve,
                            reject,
                            timer: null,
                            graceTimer: null,
                            totalExecutionMillis: maxExecutionMillis,
                            remainingMillis: maxExecutionMillis > 0 ? maxExecutionMillis : 0,
                            startedAt: null,
                        };
                        pending.set(callId, entry);
                        armDeadlineTimer(entry);
                        worker.postMessage({
                            type: 'invoke', callId, methodId, arguments: argumentBytes, maxArgumentBytes, maxResultBytes,
                        });
                    }, reject);
                });
                return {
                    promise,
                    cancel() {
                        if (cancelled) return;
                        cancelled = true;
                        const error = makeCancelError('extension execution cancelled');
                        if (rejectOuter !== null) rejectOuter(error);
                        if (callId === null || worker === null || closed) return;
                        const entry = pending.get(callId);
                        if (entry && entry.timer !== null) {
                            clearTimeout(entry.timer);
                            entry.timer = null;
                        }
                        worker.postMessage({ type: 'cancel', callId });
                        const graceMillis = maxExecutionMillis > 0 ? Math.min(250, maxExecutionMillis) : 250;
                        if (entry) {
                            entry.graceTimer = setTimeout(() => {
                                if (!pending.has(callId)) return;
                                pending.delete(callId);
                                failAll(makeClosedError('extension worker terminated after unresponsive cancellation'));
                            }, graceMillis);
                        }
                    },
                };
            },
            close() {
                if (closed) return;
                failAll(makeClosedError('extension worker closed'));
            },
        };
    }
