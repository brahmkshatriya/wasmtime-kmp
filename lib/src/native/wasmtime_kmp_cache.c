#include "wasmtime_kmp_internal.h"

static char *wasmtime_kmp_platform_cache_root = NULL;

#define WASMTIME_KMP_CACHE_MAX_BYTES (UINT64_C(128) * 1024 * 1024)
#define WASMTIME_KMP_CACHE_MAX_ENTRIES 128
#define WASMTIME_KMP_CACHE_MAX_FILE_BYTES (UINT64_C(64) * 1024 * 1024)

int wkmp_ensure_directory_tree(const char *path) {
    if (path == NULL || path[0] == '\0') return 0;
    char *copy = wkmp_copy_cstr(path);
    if (copy == NULL) return 0;

    size_t len = strlen(copy);
    while (len > 1 && copy[len - 1] == '/') copy[--len] = '\0';
    for (char *cursor = copy + 1; *cursor != '\0'; cursor++) {
        if (*cursor != '/' && *cursor != '\\') continue;
#ifdef _WIN32
        /* Do not attempt to create the drive prefix in C:\... paths. */
        if (cursor == copy + 2 && copy[1] == ':') continue;
#endif
        char separator = *cursor;
        *cursor = '\0';
        if (copy[0] != '\0' && mkdir(copy, 0700) != 0 && errno != EEXIST) {
            free(copy);
            return 0;
        }
        *cursor = separator;
    }
    int ok = mkdir(copy, 0700) == 0 || errno == EEXIST;
    free(copy);
    return ok;
}

static int cache_directory_trusted(const char *path) {
    struct stat st;
    if (path == NULL || lstat(path, &st) != 0) return 0;
    if (!S_ISDIR(st.st_mode) || st.st_uid != geteuid()) return 0;
    return (st.st_mode & (S_IWGRP | S_IWOTH)) == 0;
}

static char *cache_path_join(const char *base, const char *suffix) {
    size_t n = strlen(base) + 1 + strlen(suffix) + 1;
    char *out = malloc(n);
    if (out == NULL) return NULL;
    snprintf(out, n, "%s/%s", base, suffix);
    return out;
}

void wkmp_set_platform_cache_root(const char *path) {
    free(wasmtime_kmp_platform_cache_root);
    wasmtime_kmp_platform_cache_root = NULL;
    if (path != NULL && path[0] == '/') wasmtime_kmp_platform_cache_root = wkmp_copy_cstr(path);
}

static char *trusted_cache_dir(char *path) {
    if (path != NULL && wkmp_ensure_directory_tree(path) && cache_directory_trusted(path)) return path;
    free(path);
    return NULL;
}

char *wkmp_default_module_cache_dir(void) {
#ifdef _WIN32
    /* Serialized modules are native-code-equivalent trusted data. Keep the cache
     * disabled until Windows ACL validation is as strict as the POSIX owner/mode path. */
    return NULL;
#else
    const char *override = getenv("WASMTIME_KMP_CACHE_DIR");
    if (override != NULL && override[0] != '\0') {
        if (strcmp(override, "0") == 0 || strcmp(override, "off") == 0 || strcmp(override, "false") == 0) {
            return NULL;
        }
        if (override[0] != '/') return NULL;
        return trusted_cache_dir(cache_path_join(override, "modules-v1"));
    }
    if (wasmtime_kmp_platform_cache_root != NULL) {
        char *path = trusted_cache_dir(cache_path_join(wasmtime_kmp_platform_cache_root, "modules-v1"));
        if (path != NULL) return path;
    }
    const char *root = getenv("XDG_CACHE_HOME");
    char *base = NULL;
    if (root != NULL && root[0] == '/') base = cache_path_join(root, "wasmtime-kmp");
#ifdef __ANDROID__
    if (base == NULL) {
        root = getenv("TMPDIR");
        if (root != NULL && root[0] == '/') base = cache_path_join(root, "wasmtime-kmp");
    }
#endif
    if (base == NULL) {
        root = getenv("HOME");
        if (root != NULL && root[0] == '/') {
#ifdef __ANDROID__
            base = cache_path_join(root, "cache/wasmtime-kmp");
#else
            base = cache_path_join(root, ".cache/wasmtime-kmp");
#endif
        }
    }
    if (base == NULL) return NULL;
    char *path = cache_path_join(base, "modules-v1");
    free(base);
    return trusted_cache_dir(path);
#endif
}

static int path_is_same_or_child(const char *path, const char *parent) {
    size_t parent_len = strlen(parent);
    if (strncmp(path, parent, parent_len) != 0) return 0;
    return path[parent_len] == '\0' || (parent_len > 0 && parent[parent_len - 1] == '/') || path[parent_len] == '/';
}

int wkmp_paths_overlap(const char *left, const char *right) {
    if (left == NULL || right == NULL) return 0;
    char *left_real = realpath(left, NULL);
    char *right_real = realpath(right, NULL);
    if (left_real == NULL || right_real == NULL) {
        free(left_real);
        free(right_real);
        return 0;
    }
    int overlap = path_is_same_or_child(left_real, right_real) || path_is_same_or_child(right_real, left_real);
    free(left_real);
    free(right_real);
    return overlap;
}

static char *module_cache_file(
    const char *cache_dir,
    const uint8_t *wasm,
    size_t wasm_len,
    int epoch_interruption_enabled
) {
    if (cache_dir == NULL) return NULL;
    char hash[65];
    wkmp_sha256_hex(wasm, wasm_len, hash);
    char file[84];
#ifdef WASMTIME_KMP_FORCE_PULLEY
    const char backend = 'p';
#else
    const char backend = 'n';
#endif
    snprintf(file, sizeof(file), "%s-%c-%c-1.cwasm", hash, backend, epoch_interruption_enabled ? 'e' : 'f');
    return cache_path_join(cache_dir, file);
}

typedef struct module_cache_entry {
    char *path;
    uint64_t size;
    time_t mtime;
} module_cache_entry_t;

static int module_cache_entry_compare(const void *left, const void *right) {
    const module_cache_entry_t *a = left;
    const module_cache_entry_t *b = right;
    if (a->mtime < b->mtime) return -1;
    if (a->mtime > b->mtime) return 1;
    return strcmp(a->path, b->path);
}

void wkmp_module_cache_prune(const char *cache_dir) {
    if (!cache_directory_trusted(cache_dir)) return;
    DIR *dir = opendir(cache_dir);
    if (dir == NULL) return;
    module_cache_entry_t *entries = NULL;
    size_t count = 0, capacity = 0;
    uint64_t total = 0;
    struct dirent *item;
    while ((item = readdir(dir)) != NULL) {
        size_t name_len = strlen(item->d_name);
        if (name_len < 7 || strcmp(item->d_name + name_len - 6, ".cwasm") != 0) continue;
        char *path = cache_path_join(cache_dir, item->d_name);
        if (path == NULL) continue;
        struct stat st;
        if (lstat(path, &st) != 0 || !S_ISREG(st.st_mode) || st.st_uid != geteuid()
            || (st.st_mode & (S_IWGRP | S_IWOTH)) != 0 || st.st_size < 0) {
            free(path);
            continue;
        }
        if (count == capacity) {
            size_t next = capacity == 0 ? 32 : capacity * 2;
            module_cache_entry_t *grown = realloc(entries, next * sizeof(*entries));
            if (grown == NULL) { free(path); break; }
            entries = grown;
            capacity = next;
        }
        entries[count++] = (module_cache_entry_t) {
            .path = path,
            .size = (uint64_t) st.st_size,
            .mtime = st.st_mtime,
        };
        total += (uint64_t) st.st_size;
    }
    closedir(dir);
    qsort(entries, count, sizeof(*entries), module_cache_entry_compare);
    size_t first = 0;
    while (first < count && (count - first > WASMTIME_KMP_CACHE_MAX_ENTRIES || total > WASMTIME_KMP_CACHE_MAX_BYTES)) {
        if (unlink(entries[first].path) == 0) total -= entries[first].size;
        first++;
    }
    for (size_t i = 0; i < count; i++) free(entries[i].path);
    free(entries);
}

static int module_cache_read(
    wasm_engine_t *engine,
    const char *path,
    wasmtime_module_t **out
) {
    if (path == NULL) return 0;
    int fd = open(path, O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) return 0;
    struct stat before;
    if (fstat(fd, &before) != 0 || !S_ISREG(before.st_mode) || before.st_uid != geteuid()
        || (before.st_mode & (S_IWGRP | S_IWOTH)) != 0 || before.st_size <= 0
        || (uint64_t) before.st_size > WASMTIME_KMP_CACHE_MAX_FILE_BYTES) {
        close(fd);
        return 0;
    }

    /* Keep Wasmtime on the already-open, O_NOFOLLOW-validated inode instead of
     * reopening the attacker-controlled pathname. Linux/Android procfs exposes
     * that descriptor as a stable path and lets Wasmtime use its optimized file
     * deserializer without an extra ~55 MiB graph-wide heap copy. */
    char fd_path[64];
    snprintf(fd_path, sizeof(fd_path), "/proc/self/fd/%d", fd);
    wasmtime_error_t *file_error = wasmtime_module_deserialize_file(engine, fd_path, out);
    if (file_error == NULL) {
        struct stat after;
        int stable = fstat(fd, &after) == 0
            && before.st_dev == after.st_dev && before.st_ino == after.st_ino
            && before.st_size == after.st_size && before.st_mtime == after.st_mtime;
        close(fd);
        if (stable) return 1;
        wasmtime_module_delete(*out);
        *out = NULL;
        unlink(path);
        return 0;
    }
    wasmtime_error_delete(file_error);

    /* Conservative fallback for environments where /proc/self/fd is unavailable:
     * copy the exact validated descriptor contents and deserialize from memory. */
    if (lseek(fd, 0, SEEK_SET) < 0) { close(fd); return 0; }
    size_t size = (size_t) before.st_size;
    uint8_t *bytes = malloc(size);
    if (bytes == NULL) { close(fd); return 0; }
    size_t offset = 0;
    while (offset < size) {
        ssize_t n = read(fd, bytes + offset, size - offset);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) break;
        offset += (size_t) n;
    }
    struct stat after;
    int stable = fstat(fd, &after) == 0
        && before.st_dev == after.st_dev && before.st_ino == after.st_ino
        && before.st_size == after.st_size && before.st_mtime == after.st_mtime;
    close(fd);
    if (offset != size || !stable) { free(bytes); return 0; }
    wasmtime_error_t *error = wasmtime_module_deserialize(engine, bytes, size, out);
    free(bytes);
    if (error != NULL) {
        wasmtime_error_delete(error);
        unlink(path);
        return 0;
    }
    return 1;
}

static void module_cache_write(const char *path, const wasmtime_module_t *module) {
    if (path == NULL || module == NULL) return;
    wasm_byte_vec_t serialized;
    wasmtime_error_t *error = wasmtime_module_serialize(module, &serialized);
    if (error != NULL) { wasmtime_error_delete(error); return; }
    if (serialized.size > WASMTIME_KMP_CACHE_MAX_FILE_BYTES) {
        wasm_byte_vec_delete(&serialized);
        return;
    }
    size_t template_size = strlen(path) + strlen(".tmp.XXXXXX") + 1;
    char *temporary = malloc(template_size);
    if (temporary == NULL) { wasm_byte_vec_delete(&serialized); return; }
    snprintf(temporary, template_size, "%s.tmp.XXXXXX", path);
    int fd = mkstemp(temporary);
    if (fd >= 0) {
        (void) fchmod(fd, 0600);
        size_t written = 0;
        while (written < serialized.size) {
            ssize_t n = write(fd, serialized.data + written, serialized.size - written);
            if (n < 0 && errno == EINTR) continue;
            if (n <= 0) break;
            written += (size_t) n;
        }
        int write_ok = written == serialized.size;
        int close_ok = close(fd) == 0;
        if (write_ok && close_ok) {
            if (rename(temporary, path) != 0) unlink(temporary);
        } else {
            unlink(temporary);
        }
    }
    free(temporary);
    wasm_byte_vec_delete(&serialized);
}

wasmtime_error_t *wkmp_module_load_or_compile(
    wasm_engine_t *engine,
    const uint8_t *wasm,
    size_t wasm_len,
    const char *cache_dir,
    int epoch_interruption_enabled,
    int prune_after_write,
    int *wrote_cache_out,
    wasmtime_module_t **out
) {
    char *path = module_cache_file(cache_dir, wasm, wasm_len, epoch_interruption_enabled);
    if (path != NULL && module_cache_read(engine, path, out)) {
        free(path);
        return NULL;
    }
    wasmtime_error_t *error = wasmtime_module_new(engine, wasm, wasm_len, out);
    if (error == NULL && path != NULL) {
        module_cache_write(path, *out);
        if (wrote_cache_out != NULL) *wrote_cache_out = 1;
        if (prune_after_write) wkmp_module_cache_prune(cache_dir);
    }
    free(path);
    return error;
}

