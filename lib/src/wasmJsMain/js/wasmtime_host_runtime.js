(module, runtimeModules, customImports, storagePath, guestPath, storageReadOnly, maxHostCallBytes, maxOutputBytes, maxWasiPollMillis, storageMaxBytes, storageMaxEntries, storageMaxFileBytes, invokeHost, executeHttp) => {
        const rt = {
            instance: null,
            linkedInstances: [],
            reqMeta: null,
            reqBody: null,
            resMeta: null,
            resBody: null,
            storagePath,
            guestPath,
            storageReadOnly,
            maxHostCallBytes,
            maxOutputBytes,
            outputBytes: 0,
            maxWasiPollMillis,
            storageMaxBytes,
            storageMaxEntries,
            storageMaxFileBytes,
            storageBytes: 0,
            storageEntries: 0,
            storageRootPromise: null,
            fds: new Map(),
            nextFd: 4,
            memory: null,
        };
        const memory = () => {
            if (rt.memory === null) throw new Error('Kotlin/Wasm shared memory is not initialized');
            return rt.memory;
        };
        const dataView = () => new DataView(memory().buffer);
        const u8 = () => new Uint8Array(memory().buffer);
        const errno2big = 1;
        const errnoBadf = 8;
        const errnoExist = 20;
        const errnoInval = 28;
        const errnoIo = 29;
        const errnoNoent = 44;
        const errnoNospc = 51;
        const errnoNosys = 52;
        const errnoNotcapable = 76;
        const preopenFd = 3;
        const decoder = new TextDecoder();
        const encoder = new TextEncoder();

        const storageEnabled = () => rt.storagePath.length > 0;
        const safeParts = (path) => {
            if (encoder.encode(path).length > 4096) throw new Error('path is too long');
            const parts = path.split('/').filter(part => part.length > 0 && part !== '.');
            if (path.startsWith('/') || parts.some(part => part === '..' || part.includes('\0'))) {
                throw new Error('path escapes sandbox');
            }
            return parts;
        };
        const quotaCanAdd = (bytes, entries) =>
            (rt.storageMaxBytes <= 0 || rt.storageBytes + bytes <= rt.storageMaxBytes) &&
            (rt.storageMaxEntries <= 0 || rt.storageEntries + entries <= rt.storageMaxEntries);
        const quotaAdd = (bytes, entries) => {
            rt.storageBytes += bytes;
            rt.storageEntries += entries;
        };
        const quotaRemove = (bytes, entries) => {
            rt.storageBytes = Math.max(0, rt.storageBytes - bytes);
            rt.storageEntries = Math.max(0, rt.storageEntries - entries);
        };
        const scanStorage = async (dir, depth = 0) => {
            if (depth > 64) throw new Error('storage nesting is too deep');
            let bytes = 0;
            let entries = 0;
            for await (const handle of dir.values()) {
                entries++;
                if (handle.kind === 'file') {
                    const file = await handle.getFile();
                    if (rt.storageMaxFileBytes > 0 && file.size > rt.storageMaxFileBytes) {
                        throw new Error('existing storage file exceeds quota');
                    }
                    bytes += file.size;
                } else if (handle.kind === 'directory') {
                    const nested = await scanStorage(handle, depth + 1);
                    bytes += nested.bytes;
                    entries += nested.entries;
                } else {
                    throw new Error('unsupported OPFS entry type');
                }
                if ((rt.storageMaxBytes > 0 && bytes > rt.storageMaxBytes) ||
                    (rt.storageMaxEntries > 0 && entries > rt.storageMaxEntries)) {
                    throw new Error('existing storage exceeds quota');
                }
            }
            return { bytes, entries };
        };
        const storageRoot = async () => {
            if (!storageEnabled()) throw new Error('storage capability is unavailable');
            if (!navigator.storage || typeof navigator.storage.getDirectory !== 'function') {
                throw new Error('OPFS is unavailable');
            }
            if (rt.storageRootPromise === null) {
                rt.storageRootPromise = (async () => {
                    let dir = await navigator.storage.getDirectory();
                    for (const part of safeParts(rt.storagePath)) {
                        dir = await dir.getDirectoryHandle(part, { create: true });
                    }
                    const usage = await scanStorage(dir);
                    rt.storageBytes = usage.bytes;
                    rt.storageEntries = usage.entries;
                    return dir;
                })().catch((error) => {
                    rt.storageRootPromise = null;
                    throw error;
                });
            }
            return rt.storageRootPromise;
        };
        const readPath = (ptr, len) => {
            if (len < 0 || len > 4096) throw new Error('invalid path length');
            const bytes = new Uint8Array(memory().buffer, ptr, len);
            const effectiveLength = len > 0 && bytes[len - 1] === 0 ? len - 1 : len;
            if (effectiveLength === 0) throw new Error('invalid empty path');
            const pathBytes = bytes.subarray(0, effectiveLength);
            if (pathBytes.includes(0)) throw new Error('embedded NUL in path');
            return decoder.decode(pathBytes);
        };
        const iovecTotal = (iovs, iovsLen) => {
            if (iovsLen < 0 || iovsLen > 1024) throw new Error('too many iovecs');
            const view = dataView();
            let total = 0;
            for (let i = 0; i < iovsLen; i++) {
                const base = iovs + i * 8;
                const ptr = view.getUint32(base, true);
                const len = view.getUint32(base + 4, true);
                new Uint8Array(memory().buffer, ptr, len);
                total += len;
                if (!Number.isSafeInteger(total) || (rt.maxHostCallBytes > 0 && total > rt.maxHostCallBytes)) {
                    throw new Error('host call is too large');
                }
            }
            return total;
        };
        const gatherIovecs = (iovs, iovsLen) => {
            const view = dataView();
            const total = iovecTotal(iovs, iovsLen);
            const merged = new Uint8Array(total);
            let offset = 0;
            for (let i = 0; i < iovsLen; i++) {
                const base = iovs + i * 8;
                const ptr = view.getUint32(base, true);
                const len = view.getUint32(base + 4, true);
                merged.set(new Uint8Array(memory().buffer, ptr, len), offset);
                offset += len;
            }
            return merged;
        };
        const sanitizeOutput = (bytes) => {
            const copy = bytes.slice();
            for (let i = 0; i < copy.length; i++) {
                const value = copy[i];
                if (value !== 10 && value !== 13 && value !== 9 && (value < 0x20 || value > 0x7e)) copy[i] = 63;
            }
            return copy;
        };

        const fd_write_impl = async (fd, iovs, iovsLen, nwritten) => {
            try {
                const bytes = gatherIovecs(iovs, iovsLen);
                if (fd === 1 || fd === 2) {
                    if (rt.maxOutputBytes > 0 && rt.outputBytes + bytes.length > rt.maxOutputBytes) {
                        return errnoNotcapable;
                    }
                    const safeBytes = sanitizeOutput(bytes);
                    dataView().setUint32(nwritten, safeBytes.length, true);
                    const text = decoder.decode(safeBytes);
                    if (text.length) {
                        if (fd === 2) console.error(text.replace(/\n$/, ''));
                        else console.log(text.replace(/\n$/, ''));
                    }
                    rt.outputBytes += safeBytes.length;
                    return 0;
                }
                const entry = rt.fds.get(fd);
                if (!entry || entry.kind !== 'file') return errnoBadf;
                if (rt.storageReadOnly || !entry.write) return errnoNotcapable;
                const oldFile = await entry.handle.getFile();
                const oldSize = oldFile.size;
                const projected = Math.max(oldSize, entry.offset + bytes.length);
                const growth = projected - oldSize;
                if ((rt.storageMaxFileBytes > 0 && projected > rt.storageMaxFileBytes) ||
                    !quotaCanAdd(growth, 0)) {
                    return errnoNospc;
                }
                const writable = await entry.handle.createWritable({ keepExistingData: true });
                await writable.seek(entry.offset);
                await writable.write(bytes);
                await writable.close();
                entry.offset += bytes.length;
                quotaAdd(growth, 0);
                dataView().setUint32(nwritten, bytes.length, true);
                return 0;
            } catch (_) { return errnoIo; }
        };

        const fd_read_impl = async (fd, iovs, iovsLen, nread) => {
            try {
                const requested = iovecTotal(iovs, iovsLen);
                const entry = rt.fds.get(fd);
                if (!entry || entry.kind !== 'file' || !entry.read) return errnoBadf;
                const file = await entry.handle.getFile();
                if (rt.storageMaxFileBytes > 0 && file.size > rt.storageMaxFileBytes) return errnoNospc;
                const end = Math.min(file.size, entry.offset + requested);
                const bytes = new Uint8Array(await file.slice(entry.offset, end).arrayBuffer());
                const view = dataView();
                let copied = 0;
                for (let i = 0; i < iovsLen && copied < bytes.length; i++) {
                    const base = iovs + i * 8;
                    const ptr = view.getUint32(base, true);
                    const len = view.getUint32(base + 4, true);
                    const count = Math.min(len, bytes.length - copied);
                    new Uint8Array(memory().buffer, ptr, count).set(bytes.subarray(copied, copied + count));
                    copied += count;
                }
                entry.offset += copied;
                view.setUint32(nread, copied, true);
                return 0;
            } catch (_) { return errnoIo; }
        };

        const fd_close_impl = async (fd) => {
            if (!rt.fds.has(fd)) return errnoBadf;
            rt.fds.delete(fd);
            return 0;
        };

        const fd_prestat_get = (fd, prestatPtr) => {
            if (!storageEnabled() || fd !== preopenFd) return errnoBadf;
            const view = dataView();
            view.setUint8(prestatPtr, 0);
            view.setUint32(prestatPtr + 4, encoder.encode(rt.guestPath).length, true);
            return 0;
        };
        const fd_prestat_dir_name = (fd, pathPtr, pathLen) => {
            if (!storageEnabled() || fd !== preopenFd) return errnoBadf;
            const bytes = encoder.encode(rt.guestPath);
            if (pathLen < bytes.length) return errnoInval;
            new Uint8Array(memory().buffer, pathPtr, bytes.length).set(bytes);
            return 0;
        };

        const path_filestat_get_impl = async (fd, _flags, pathPtr, pathLen, statPtr) => {
            try {
                if (!storageEnabled() || fd !== preopenFd) return errnoBadf;
                const parts = safeParts(readPath(pathPtr, pathLen));
                let handle = await storageRoot();
                let isDirectory = true;
                if (parts.length > 0) {
                    for (let i = 0; i < parts.length - 1; i++) {
                        handle = await handle.getDirectoryHandle(parts[i], { create: false });
                    }
                    const name = parts[parts.length - 1];
                    try {
                        handle = await handle.getFileHandle(name, { create: false });
                        isDirectory = false;
                    } catch (fileError) {
                        handle = await handle.getDirectoryHandle(name, { create: false });
                        isDirectory = true;
                    }
                }
                const view = dataView();
                for (let i = 0; i < 64; i++) view.setUint8(statPtr + i, 0);
                view.setUint8(statPtr + 16, isDirectory ? 3 : 4);
                view.setBigUint64(statPtr + 24, 1n, true);
                if (!isDirectory) {
                    const file = await handle.getFile();
                    view.setBigUint64(statPtr + 32, BigInt(file.size), true);
                    const ns = BigInt(Math.floor(file.lastModified)) * 1000000n;
                    view.setBigUint64(statPtr + 40, ns, true);
                    view.setBigUint64(statPtr + 48, ns, true);
                    view.setBigUint64(statPtr + 56, ns, true);
                }
                return 0;
            } catch (error) {
                if (error && error.name === 'NotFoundError') return errnoNoent;
                return errnoIo;
            }
        };

        const path_open_impl = async (
            fd, _dirflags, pathPtr, pathLen, oflags,
            rightsBase, _rightsInheriting, fdflags, openedFdPtr
        ) => {
            try {
                if (!storageEnabled() || fd !== preopenFd) return errnoBadf;
                const parts = safeParts(readPath(pathPtr, pathLen));
                if (parts.length === 0) return errnoInval;
                const create = (oflags & 1) !== 0;
                const directory = (oflags & 2) !== 0;
                const exclusive = (oflags & 4) !== 0;
                const truncate = (oflags & 8) !== 0;
                const wantsRead = (rightsBase & 2n) !== 0n;
                const wantsWrite = (rightsBase & 64n) !== 0n || create || truncate;
                if (rt.storageReadOnly && wantsWrite) return errnoNotcapable;

                let parent = await storageRoot();
                for (let i = 0; i < parts.length - 1; i++) {
                    parent = await parent.getDirectoryHandle(parts[i], { create: false });
                }
                const name = parts[parts.length - 1];
                let existed = false;
                let oldSize = 0;
                try {
                    if (directory) {
                        await parent.getDirectoryHandle(name, { create: false });
                    } else {
                        const existing = await parent.getFileHandle(name, { create: false });
                        oldSize = (await existing.getFile()).size;
                    }
                    existed = true;
                } catch (error) {
                    if (!error || error.name !== 'NotFoundError') throw error;
                }
                if (exclusive && create && existed) return errnoExist;
                if (!existed && create && !quotaCanAdd(0, 1)) return errnoNospc;

                let handle;
                if (directory) {
                    handle = await parent.getDirectoryHandle(name, { create });
                } else {
                    handle = await parent.getFileHandle(name, { create });
                    if (rt.storageMaxFileBytes > 0 && oldSize > rt.storageMaxFileBytes) return errnoNospc;
                    if (truncate) {
                        const writable = await handle.createWritable({ keepExistingData: false });
                        await writable.close();
                        if (oldSize > 0) quotaRemove(oldSize, 0);
                        oldSize = 0;
                    }
                }
                if (!existed) quotaAdd(0, 1);

                const newFd = rt.nextFd++;
                let offset = 0;
                if (!directory && (fdflags & 1) !== 0) {
                    offset = (await handle.getFile()).size;
                }
                rt.fds.set(newFd, {
                    kind: directory ? 'dir' : 'file',
                    handle,
                    offset,
                    read: wantsRead,
                    write: wantsWrite,
                });
                dataView().setUint32(openedFdPtr, newFd, true);
                return 0;
            } catch (error) {
                if (error && error.name === 'NotFoundError') return errnoNoent;
                return errnoIo;
            }
        };

        const random_get = (ptr, len) => {
            try {
                if (len < 0 || (rt.maxHostCallBytes > 0 && len > rt.maxHostCallBytes)) return errno2big;
                let offset = 0;
                while (offset < len) {
                    const chunk = Math.min(65536, len - offset);
                    crypto.getRandomValues(new Uint8Array(memory().buffer, ptr + offset, chunk));
                    offset += chunk;
                }
                return 0;
            } catch (_) { return errnoIo; }
        };

        const clock_time_get = (clockId, _precision, resultPtr) => {
            try {
                let ns;
                if (clockId === 1 && typeof performance !== 'undefined') {
                    ns = BigInt(Math.floor(performance.now() * 1000000));
                } else {
                    ns = BigInt(Date.now()) * 1000000n;
                }
                dataView().setBigUint64(resultPtr, ns, true);
                return 0;
            } catch (_) { return 29; }
        };

        const pollImpl = async (subscriptions, events, nsubscriptions, nevents) => {
            try {
                if (nsubscriptions <= 0) {
                    dataView().setUint32(nevents, 0, true);
                    return 0;
                }
                if (nsubscriptions > 64) return errno2big;
                const view = dataView();
                let best = null;
                for (let i = 0; i < nsubscriptions; i++) {
                    const base = subscriptions + i * 48;
                    const type = view.getUint8(base + 8);
                    if (type !== 0) continue;
                    const clockId = view.getUint32(base + 16, true);
                    const timeout = view.getBigUint64(base + 24, true);
                    const flags = view.getUint16(base + 40, true);
                    let delayNs = timeout;
                    if ((flags & 1) !== 0) {
                        let now;
                        if (clockId === 1 && typeof performance !== 'undefined') {
                            now = BigInt(Math.floor(performance.now() * 1000000));
                        } else {
                            now = BigInt(Date.now()) * 1000000n;
                        }
                        delayNs = timeout > now ? timeout - now : 0n;
                    }
                    if (best === null || delayNs < best.delayNs) {
                        best = { base, delayNs };
                    }
                }
                if (best === null) return errnoNosys;
                const delayMs = Number(best.delayNs) / 1000000;
                if (rt.maxWasiPollMillis > 0 && delayMs > rt.maxWasiPollMillis) return errnoNotcapable;
                if (delayMs > 0) await new Promise(resolve => setTimeout(resolve, delayMs));
                const userdata = view.getBigUint64(best.base, true);
                view.setBigUint64(events, userdata, true);
                view.setUint16(events + 8, 0, true);
                view.setUint8(events + 10, 0);
                for (let i = 11; i < 32; i++) view.setUint8(events + i, 0);
                view.setUint32(nevents, 1, true);
                return 0;
            } catch (_) { return 29; }
        };

        const request_create = (metadataLen, bodyLen) => {
            if (rt.reqMeta !== null || metadataLen <= 0 || metadataLen > 65536
                || bodyLen < 0 || (rt.maxHostCallBytes > 0 && bodyLen > rt.maxHostCallBytes)) return -1;
            rt.reqMeta = new Uint8Array(metadataLen);
            rt.reqBody = new Uint8Array(bodyLen);
            rt.resMeta = null;
            rt.resBody = null;
            return 1;
        };
        const request_metadata_byte = (handle, index, value) => {
            if (handle !== 1 || rt.reqMeta === null || index < 0 || index >= rt.reqMeta.length) return -1;
            rt.reqMeta[index] = value & 255;
            return 0;
        };
        const request_body_byte = (handle, index, value) => {
            if (handle !== 1 || rt.reqBody === null || index < 0 || index >= rt.reqBody.length) return -1;
            rt.reqBody[index] = value & 255;
            return 0;
        };
        const request_metadata_copy = (handle, ptr, len) => {
            if (handle !== 1 || rt.reqMeta === null || len !== rt.reqMeta.length || ptr < 0) return -1;
            if (len > 0) rt.reqMeta.set(new Uint8Array(memory().buffer, ptr, len));
            return 0;
        };
        const request_body_copy = (handle, ptr, len) => {
            if (handle !== 1 || rt.reqBody === null || len !== rt.reqBody.length || ptr < 0) return -1;
            if (len > 0) rt.reqBody.set(new Uint8Array(memory().buffer, ptr, len));
            return 0;
        };
        const requestExecuteImpl = async (handle) => {
            if (handle !== 1 || rt.reqMeta === null || rt.reqBody === null) return -1;
            try {
                const response = await executeHttp(rt.reqMeta, rt.reqBody);
                rt.resMeta = response.metadata;
                rt.resBody = response.body;
                return 0;
            } catch (_) {
                rt.resMeta = null;
                rt.resBody = null;
                return -1;
            }
        };
        const response_metadata_length = (handle) => handle === 1 && rt.resMeta !== null ? rt.resMeta.length : -1;
        const response_metadata_byte = (handle, index) => handle === 1 && rt.resMeta !== null && index >= 0 && index < rt.resMeta.length ? rt.resMeta[index] : -1;
        const response_body_length = (handle) => handle === 1 && rt.resBody !== null ? rt.resBody.length : -1;
        const response_body_byte = (handle, index) => handle === 1 && rt.resBody !== null && index >= 0 && index < rt.resBody.length ? rt.resBody[index] : -1;
        const response_metadata_copy = (handle, ptr, len) => {
            if (handle !== 1 || rt.resMeta === null || len !== rt.resMeta.length || ptr < 0) return -1;
            if (len > 0) new Uint8Array(memory().buffer, ptr, len).set(rt.resMeta);
            return 0;
        };
        const response_body_copy = (handle, ptr, len) => {
            if (handle !== 1 || rt.resBody === null || len !== rt.resBody.length || ptr < 0) return -1;
            if (len > 0) new Uint8Array(memory().buffer, ptr, len).set(rt.resBody);
            return 0;
        };
        const request_close = (handle) => {
            if (handle !== 1 || rt.reqMeta === null) return -1;
            rt.reqMeta = rt.reqBody = rt.resMeta = rt.resBody = null;
            return 0;
        };

        const hasJspi = typeof WebAssembly.Suspending === 'function' && typeof WebAssembly.promising === 'function';
        const imports = {
            wasi_snapshot_preview1: {
                fd_write: hasJspi ? new WebAssembly.Suspending(fd_write_impl) : (() => errnoNosys),
                fd_read: hasJspi ? new WebAssembly.Suspending(fd_read_impl) : (() => errnoNosys),
                fd_close: hasJspi ? new WebAssembly.Suspending(fd_close_impl) : (() => errnoNosys),
                fd_prestat_get,
                fd_prestat_dir_name,
                fd_readdir: () => errnoNosys,
                fd_sync: () => errnoNosys,
                path_open: hasJspi ? new WebAssembly.Suspending(path_open_impl) : (() => errnoNosys),
                path_filestat_get: hasJspi ? new WebAssembly.Suspending(path_filestat_get_impl) : (() => errnoNosys),
                path_create_directory: () => errnoNosys,
                path_readlink: () => errnoNosys,
                path_remove_directory: () => errnoNosys,
                path_rename: () => errnoNosys,
                path_symlink: () => errnoNosys,
                path_unlink_file: () => errnoNosys,
                random_get,
                clock_time_get,
                poll_oneoff: hasJspi ? new WebAssembly.Suspending(pollImpl) : (() => errnoNosys),
                proc_exit: (code) => { throw new Error('WASI proc_exit(' + code + ')'); },
            },
            ktor_wasi: {
                request_create,
                request_metadata_byte,
                request_body_byte,
                request_metadata_copy,
                request_body_copy,
                request_execute: hasJspi ? new WebAssembly.Suspending(requestExecuteImpl) : (() => -1),
                response_metadata_length,
                response_metadata_byte,
                response_body_length,
                response_body_byte,
                response_metadata_copy,
                response_body_copy,
                request_close,
            },
        };
        const scalarBuffer = new ArrayBuffer(8);
        const scalarView = new DataView(scalarBuffer);
        const parseKinds = (csv) => csv.length === 0 ? [] : csv.split(',').map(Number);
        const scalarToBits = (kind, value) => {
            switch (kind) {
                case 0: return BigInt.asUintN(32, BigInt(value | 0)).toString(16);
                case 1: return BigInt.asUintN(64, value).toString(16);
                case 2:
                    scalarView.setFloat32(0, value, true);
                    return scalarView.getUint32(0, true).toString(16);
                case 3:
                    scalarView.setFloat64(0, value, true);
                    return scalarView.getBigUint64(0, true).toString(16);
                default: throw new Error('unsupported Wasm scalar type');
            }
        };
        const bitsToScalar = (kind, encoded) => {
            const bits = BigInt('0x' + (encoded.length === 0 ? '0' : encoded));
            switch (kind) {
                case 0: return Number(BigInt.asIntN(32, bits));
                case 1: return BigInt.asIntN(64, bits);
                case 2:
                    scalarView.setUint32(0, Number(BigInt.asUintN(32, bits)), true);
                    return scalarView.getFloat32(0, true);
                case 3:
                    scalarView.setBigUint64(0, BigInt.asUintN(64, bits), true);
                    return scalarView.getFloat64(0, true);
                default: throw new Error('unsupported Wasm scalar type');
            }
        };
        for (const spec of customImports) {
            const params = parseKinds(spec.params);
            const results = parseKinds(spec.results);
            if (!imports[spec.module]) imports[spec.module] = {};
            if (imports[spec.module][spec.name] !== undefined) {
                throw new Error('duplicate host import: ' + spec.module + '.' + spec.name);
            }
            imports[spec.module][spec.name] = (...args) => {
                if (args.length !== params.length) {
                    throw new Error('host import argument count mismatch');
                }
                const encodedArgs = args.map((value, index) =>
                    scalarToBits(params[index], value)
                ).join(',');
                const encodedResults = invokeHost(spec.index, encodedArgs);
                const tokens = results.length === 0 ? [] : encodedResults.split(',');
                if (tokens.length !== results.length) {
                    throw new Error('host import result count mismatch');
                }
                const values = results.map((kind, index) =>
                    bitsToScalar(kind, tokens[index])
                );
                if (values.length === 0) return undefined;
                if (values.length === 1) return values[0];
                return values;
            };
        }

        for (const linked of runtimeModules) {
            const linkedModule = new WebAssembly.Module(linked.bytes);
            const linkedInstance = new WebAssembly.Instance(linkedModule, imports);
            rt.linkedInstances.push(linkedInstance);
            imports[linked.name] = linkedInstance.exports;
            if (linked.name === '<kotlin>') {
                rt.memory = linkedInstance.exports.memory;
                if (!(rt.memory instanceof WebAssembly.Memory)) {
                    throw new Error('<kotlin> runtime module does not export memory');
                }
            }
        }

        rt.instance = new WebAssembly.Instance(module, imports);
        if (rt.memory === null) rt.memory = rt.instance.exports.memory;
        if (!(rt.memory instanceof WebAssembly.Memory)) {
            throw new Error('Wasm module does not provide shared memory');
        }
        return rt;
    }
