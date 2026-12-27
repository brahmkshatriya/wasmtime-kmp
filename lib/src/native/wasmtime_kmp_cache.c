#ifdef _WIN32
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>
#include <aclapi.h>
#include <ctype.h>
#include <wctype.h>
#endif

#include "wasmtime_kmp_internal.h"

static char *wasmtime_kmp_platform_cache_root = NULL;

#define WASMTIME_KMP_CACHE_MAX_BYTES (UINT64_C(128) * 1024 * 1024)
#define WASMTIME_KMP_CACHE_MAX_ENTRIES 128
#define WASMTIME_KMP_CACHE_MAX_FILE_BYTES (UINT64_C(64) * 1024 * 1024)

static int is_absolute_cache_path(const char *path) {
    if (path == NULL) return 0;
#ifdef _WIN32
    return isalpha((unsigned char) path[0]) && path[1] == ':' &&
           (path[2] == '\\' || path[2] == '/');
#else
    return path[0] == '/';
#endif
}

static char *cache_path_join(const char *base, const char *suffix) {
    if (base == NULL || suffix == NULL) return NULL;
    size_t base_len = strlen(base);
#ifdef _WIN32
    while (base_len > 3 && (base[base_len - 1] == '\\' || base[base_len - 1] == '/')) {
        base_len--;
    }
    int has_sep = base_len > 0 && (base[base_len - 1] == '\\' || base[base_len - 1] == '/');
    size_t suffix_len = strlen(suffix);
    size_t total = base_len + (has_sep ? 0 : 1) + suffix_len + 1;
    char *out = malloc(total);
    if (out == NULL) return NULL;
    memcpy(out, base, base_len);
    size_t pos = base_len;
    if (!has_sep) out[pos++] = '\\';
    memcpy(out + pos, suffix, suffix_len + 1);
    return out;
#else
    size_t n = base_len + 1 + strlen(suffix) + 1;
    char *out = malloc(n);
    if (out == NULL) return NULL;
    snprintf(out, n, "%s/%s", base, suffix);
    return out;
#endif
}

void wkmp_set_platform_cache_root(const char *path) {
    free(wasmtime_kmp_platform_cache_root);
    wasmtime_kmp_platform_cache_root = NULL;
    if (is_absolute_cache_path(path)) {
        wasmtime_kmp_platform_cache_root = wkmp_copy_cstr(path);
    }
}

#ifdef _WIN32

static atomic_uint win_tmp_counter = 0;

static wchar_t *win_utf8_to_wide_raw(const char *utf8) {
    if (utf8 == NULL) return NULL;
    int needed = MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, utf8, -1, NULL, 0);
    if (needed <= 0) return NULL;
    wchar_t *out = calloc((size_t) needed, sizeof(wchar_t));
    if (out == NULL) return NULL;
    if (MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, utf8, -1, out, needed) <= 0) {
        free(out);
        return NULL;
    }
    return out;
}

static char *win_wide_to_utf8(const wchar_t *wide) {
    if (wide == NULL) return NULL;
    int needed = WideCharToMultiByte(CP_UTF8, 0, wide, -1, NULL, 0, NULL, NULL);
    if (needed <= 0) return NULL;
    char *out = malloc((size_t) needed);
    if (out == NULL) return NULL;
    if (WideCharToMultiByte(CP_UTF8, 0, wide, -1, out, needed, NULL, NULL) <= 0) {
        free(out);
        return NULL;
    }
    return out;
}

static wchar_t *win_utf8_to_wide_path(const char *utf8) {
    wchar_t *wide = win_utf8_to_wide_raw(utf8);
    if (wide == NULL) return NULL;
    for (wchar_t *cursor = wide; *cursor != L'\0'; cursor++) {
        if (*cursor == L'/') *cursor = L'\\';
    }
    size_t len = wcslen(wide);
    while (len > 3 && wide[len - 1] == L'\\') {
        wide[--len] = L'\0';
    }
    if (len >= 240 && iswalpha(wide[0]) && wide[1] == L':' && wide[2] == L'\\') {
        wchar_t *prefixed = calloc(len + 5, sizeof(wchar_t));
        if (prefixed == NULL) {
            free(wide);
            return NULL;
        }
        memcpy(prefixed, L"\\\\?\\", 4 * sizeof(wchar_t));
        memcpy(prefixed + 4, wide, (len + 1) * sizeof(wchar_t));
        free(wide);
        return prefixed;
    }
    return wide;
}

static char *win_getenv_utf8(const wchar_t *name) {
    DWORD needed = GetEnvironmentVariableW(name, NULL, 0);
    if (needed == 0) return NULL;
    wchar_t *wide = calloc((size_t) needed + 1, sizeof(wchar_t));
    if (wide == NULL) return NULL;
    DWORD written = GetEnvironmentVariableW(name, wide, needed + 1);
    if (written == 0 || written > needed) {
        free(wide);
        return NULL;
    }
    char *utf8 = win_wide_to_utf8(wide);
    free(wide);
    return utf8;
}

typedef struct win_trust_context {
    PSID user_sid;
    PSID owner_sid;
    BYTE system_sid[SECURITY_MAX_SID_SIZE];
    BYTE admin_sid[SECURITY_MAX_SID_SIZE];
    BYTE creator_sid[SECURITY_MAX_SID_SIZE];
    int has_system_sid;
    int has_admin_sid;
    int has_creator_sid;
    void *token_user_buf;
    void *token_owner_buf;
} win_trust_context_t;

static void win_trust_context_free(win_trust_context_t *ctx) {
    free(ctx->token_user_buf);
    free(ctx->token_owner_buf);
    memset(ctx, 0, sizeof(*ctx));
}

static void *win_query_token_info(HANDLE token, TOKEN_INFORMATION_CLASS info_class) {
    DWORD needed = 0;
    if (GetTokenInformation(token, info_class, NULL, 0, &needed) ||
        GetLastError() != ERROR_INSUFFICIENT_BUFFER || needed == 0) {
        return NULL;
    }
    void *buffer = calloc(1, needed);
    if (buffer == NULL) return NULL;
    if (!GetTokenInformation(token, info_class, buffer, needed, &needed)) {
        free(buffer);
        return NULL;
    }
    return buffer;
}

static int win_trust_context_init(win_trust_context_t *ctx) {
    memset(ctx, 0, sizeof(*ctx));
    HANDLE token = NULL;
    if (!OpenProcessToken(GetCurrentProcess(), TOKEN_QUERY, &token)) return 0;

    ctx->token_user_buf = win_query_token_info(token, TokenUser);
    ctx->token_owner_buf = win_query_token_info(token, TokenOwner);
    CloseHandle(token);

    if (ctx->token_user_buf == NULL) {
        win_trust_context_free(ctx);
        return 0;
    }
    ctx->user_sid = ((TOKEN_USER *) ctx->token_user_buf)->User.Sid;
    if (ctx->user_sid == NULL || !IsValidSid(ctx->user_sid)) {
        win_trust_context_free(ctx);
        return 0;
    }
    if (ctx->token_owner_buf != NULL) {
        PSID owner = ((TOKEN_OWNER *) ctx->token_owner_buf)->Owner;
        if (owner != NULL && IsValidSid(owner)) ctx->owner_sid = owner;
    }

    DWORD size = sizeof(ctx->system_sid);
    ctx->has_system_sid = CreateWellKnownSid(WinLocalSystemSid, NULL, ctx->system_sid, &size) != 0;
    size = sizeof(ctx->admin_sid);
    ctx->has_admin_sid = CreateWellKnownSid(WinBuiltinAdministratorsSid, NULL, ctx->admin_sid, &size) != 0;
    size = sizeof(ctx->creator_sid);
    ctx->has_creator_sid = CreateWellKnownSid(WinCreatorOwnerSid, NULL, ctx->creator_sid, &size) != 0;
    return 1;
}

static int win_sid_matches_owner(PSID sid, const win_trust_context_t *ctx) {
    if (sid == NULL || !IsValidSid(sid)) return 0;
    if (EqualSid(sid, ctx->user_sid)) return 1;
    if (ctx->owner_sid != NULL && EqualSid(sid, ctx->owner_sid)) return 1;
    if (ctx->has_system_sid && EqualSid(sid, (PSID) ctx->system_sid)) return 1;
    if (ctx->has_admin_sid && EqualSid(sid, (PSID) ctx->admin_sid)) return 1;
    return 0;
}

static int win_sid_is_trusted_writer(PSID sid, const win_trust_context_t *ctx) {
    if (win_sid_matches_owner(sid, ctx)) return 1;
    if (ctx->has_creator_sid && sid != NULL && IsValidSid(sid) &&
        EqualSid(sid, (PSID) ctx->creator_sid)) {
        return 1;
    }
    return 0;
}

typedef struct win_private_sd {
    SECURITY_DESCRIPTOR sd;
    SECURITY_ATTRIBUTES sa;
    PACL dacl;
    win_trust_context_t ctx;
} win_private_sd_t;

static void win_private_sd_free(win_private_sd_t *psd) {
    if (psd->dacl != NULL) LocalFree(psd->dacl);
    win_trust_context_free(&psd->ctx);
    memset(psd, 0, sizeof(*psd));
}

static void win_add_allow_entry(
    EXPLICIT_ACCESSW *entries,
    ULONG *count,
    PSID sid,
    DWORD inheritance
) {
    if (sid == NULL || !IsValidSid(sid)) return;
    for (ULONG i = 0; i < *count; i++) {
        if (EqualSid((PSID) entries[i].Trustee.ptstrName, sid)) return;
    }
    EXPLICIT_ACCESSW *ea = &entries[(*count)++];
    memset(ea, 0, sizeof(*ea));
    ea->grfAccessPermissions = FILE_ALL_ACCESS;
    ea->grfAccessMode = GRANT_ACCESS;
    ea->grfInheritance = inheritance;
    ea->Trustee.TrusteeForm = TRUSTEE_IS_SID;
    ea->Trustee.TrusteeType = TRUSTEE_IS_UNKNOWN;
    ea->Trustee.ptstrName = (LPWSTR) sid;
}

static int win_private_sd_init(win_private_sd_t *psd, int for_directory) {
    memset(psd, 0, sizeof(*psd));
    if (!win_trust_context_init(&psd->ctx)) return 0;

    DWORD inheritance = for_directory ? SUB_CONTAINERS_AND_OBJECTS_INHERIT : NO_INHERITANCE;
    EXPLICIT_ACCESSW entries[4];
    ULONG count = 0;
    win_add_allow_entry(entries, &count, psd->ctx.user_sid, inheritance);
    win_add_allow_entry(entries, &count, psd->ctx.owner_sid, inheritance);
    if (psd->ctx.has_system_sid) {
        win_add_allow_entry(entries, &count, (PSID) psd->ctx.system_sid, inheritance);
    }
    if (psd->ctx.has_admin_sid) {
        win_add_allow_entry(entries, &count, (PSID) psd->ctx.admin_sid, inheritance);
    }

    if (SetEntriesInAclW(count, entries, NULL, &psd->dacl) != ERROR_SUCCESS || psd->dacl == NULL) {
        win_private_sd_free(psd);
        return 0;
    }
    if (!InitializeSecurityDescriptor(&psd->sd, SECURITY_DESCRIPTOR_REVISION) ||
        !SetSecurityDescriptorDacl(&psd->sd, TRUE, psd->dacl, FALSE) ||
        !SetSecurityDescriptorControl(&psd->sd, SE_DACL_PROTECTED, SE_DACL_PROTECTED)) {
        win_private_sd_free(psd);
        return 0;
    }
    psd->sa.nLength = sizeof(psd->sa);
    psd->sa.lpSecurityDescriptor = &psd->sd;
    psd->sa.bInheritHandle = FALSE;
    return 1;
}

static int win_dacl_trusted(PACL dacl, const win_trust_context_t *ctx) {
    if (dacl == NULL) return 0;
    ACL_SIZE_INFORMATION info;
    if (!GetAclInformation(dacl, &info, sizeof(info), AclSizeInformation)) return 0;

    const DWORD write_rights =
        FILE_WRITE_DATA | FILE_APPEND_DATA | FILE_WRITE_EA | FILE_WRITE_ATTRIBUTES |
        FILE_DELETE_CHILD | DELETE | WRITE_DAC | WRITE_OWNER |
        GENERIC_WRITE | GENERIC_ALL | MAXIMUM_ALLOWED;

    for (DWORD i = 0; i < info.AceCount; i++) {
        LPVOID ace_ptr = NULL;
        if (!GetAce(dacl, i, &ace_ptr) || ace_ptr == NULL) return 0;
        ACE_HEADER *hdr = (ACE_HEADER *) ace_ptr;
        if (hdr->AceType == ACCESS_DENIED_ACE_TYPE) continue;
        if (hdr->AceType != ACCESS_ALLOWED_ACE_TYPE) return 0;
        ACCESS_ALLOWED_ACE *ace = (ACCESS_ALLOWED_ACE *) ace_ptr;
        if ((ace->Mask & write_rights) == 0) continue;
        if (!win_sid_is_trusted_writer((PSID) &ace->SidStart, ctx)) return 0;
    }
    return 1;
}

static int win_handle_trusted(HANDLE handle, int expect_dir) {
    FILE_ATTRIBUTE_TAG_INFO tag;
    if (!GetFileInformationByHandleEx(handle, FileAttributeTagInfo, &tag, sizeof(tag))) return 0;
    if ((tag.FileAttributes & FILE_ATTRIBUTE_REPARSE_POINT) != 0) return 0;
    int is_dir = (tag.FileAttributes & FILE_ATTRIBUTE_DIRECTORY) != 0;
    if (is_dir != (expect_dir != 0)) return 0;

    PSID owner_sid = NULL;
    PACL dacl = NULL;
    PSECURITY_DESCRIPTOR sd = NULL;
    DWORD sec_rc = GetSecurityInfo(
        handle,
        SE_FILE_OBJECT,
        OWNER_SECURITY_INFORMATION | DACL_SECURITY_INFORMATION,
        &owner_sid,
        NULL,
        &dacl,
        NULL,
        &sd
    );
    if (sec_rc != ERROR_SUCCESS || sd == NULL) {
        if (sd != NULL) LocalFree(sd);
        return 0;
    }

    SECURITY_DESCRIPTOR_CONTROL control = 0;
    DWORD revision = 0;
    int trusted = 0;
    win_trust_context_t ctx;
    if (GetSecurityDescriptorControl(sd, &control, &revision) &&
        (control & SE_DACL_PRESENT) != 0 &&
        win_trust_context_init(&ctx)) {
        trusted = win_sid_matches_owner(owner_sid, &ctx) && win_dacl_trusted(dacl, &ctx);
        win_trust_context_free(&ctx);
    }
    LocalFree(sd);
    return trusted;
}

static int win_ensure_directory_tree_internal(const char *path, SECURITY_ATTRIBUTES *sa) {
    if (path == NULL || path[0] == '\0') return 0;
    wchar_t *wide = win_utf8_to_wide_path(path);
    if (wide == NULL) return 0;

    size_t start = 0;
    if (wcsncmp(wide, L"\\\\?\\", 4) == 0) start = 4;
    if (iswalpha(wide[start]) && wide[start + 1] == L':' && wide[start + 2] == L'\\') {
        start += 3;
    } else if (wide[start] == L'\\') {
        start += 1;
    }

    for (wchar_t *cursor = wide + start; *cursor != L'\0'; cursor++) {
        if (*cursor != L'\\') continue;
        *cursor = L'\0';
        if (!CreateDirectoryW(wide, sa)) {
            DWORD err = GetLastError();
            if (err != ERROR_ALREADY_EXISTS) {
                free(wide);
                return 0;
            }
            DWORD attrs = GetFileAttributesW(wide);
            if (attrs == INVALID_FILE_ATTRIBUTES || (attrs & FILE_ATTRIBUTE_DIRECTORY) == 0) {
                free(wide);
                return 0;
            }
        }
        *cursor = L'\\';
    }

    int ok = 1;
    if (!CreateDirectoryW(wide, sa)) {
        DWORD err = GetLastError();
        if (err != ERROR_ALREADY_EXISTS) {
            ok = 0;
        } else {
            DWORD attrs = GetFileAttributesW(wide);
            ok = attrs != INVALID_FILE_ATTRIBUTES && (attrs & FILE_ATTRIBUTE_DIRECTORY) != 0;
        }
    }
    free(wide);
    return ok;
}

int wkmp_ensure_directory_tree(const char *path) {
    return win_ensure_directory_tree_internal(path, NULL);
}

static int cache_directory_trusted(const char *path) {
    if (path == NULL) return 0;
    wchar_t *wide = win_utf8_to_wide_path(path);
    if (wide == NULL) return 0;
    HANDLE handle = CreateFileW(
        wide,
        READ_CONTROL | FILE_READ_ATTRIBUTES,
        FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
        NULL,
        OPEN_EXISTING,
        FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT,
        NULL
    );
    free(wide);
    if (handle == INVALID_HANDLE_VALUE) return 0;
    int trusted = win_handle_trusted(handle, 1);
    CloseHandle(handle);
    return trusted;
}

static char *trusted_cache_dir(char *path) {
    if (path == NULL) return NULL;
    win_private_sd_t psd;
    int ensured = 0;
    if (win_private_sd_init(&psd, 1)) {
        ensured = win_ensure_directory_tree_internal(path, &psd.sa);
        win_private_sd_free(&psd);
    }
    if (ensured && cache_directory_trusted(path)) return path;
    free(path);
    return NULL;
}

char *wkmp_default_module_cache_dir(void) {
    char *override = win_getenv_utf8(L"WASMTIME_KMP_CACHE_DIR");
    if (override != NULL && override[0] != '\0') {
        if (strcmp(override, "0") == 0 || strcmp(override, "off") == 0 || strcmp(override, "false") == 0) {
            free(override);
            return NULL;
        }
        if (!is_absolute_cache_path(override)) {
            free(override);
            return NULL;
        }
        char *joined = cache_path_join(override, "modules-v1");
        free(override);
        return trusted_cache_dir(joined);
    }
    free(override);

    if (wasmtime_kmp_platform_cache_root != NULL) {
        char *path = trusted_cache_dir(cache_path_join(wasmtime_kmp_platform_cache_root, "modules-v1"));
        if (path != NULL) return path;
    }

    char *base = NULL;
    char *local_app_data = win_getenv_utf8(L"LOCALAPPDATA");
    if (is_absolute_cache_path(local_app_data)) {
        base = cache_path_join(local_app_data, "wasmtime-kmp");
    }
    free(local_app_data);

    if (base == NULL) {
        char *user_profile = win_getenv_utf8(L"USERPROFILE");
        if (is_absolute_cache_path(user_profile)) {
            base = cache_path_join(user_profile, "AppData\\Local\\wasmtime-kmp");
        }
        free(user_profile);
    }
    if (base == NULL) return NULL;
    char *path = cache_path_join(base, "modules-v1");
    free(base);
    return trusted_cache_dir(path);
}

static wchar_t *win_canonical_compare_path(const char *path) {
    wchar_t *wide = win_utf8_to_wide_path(path);
    if (wide == NULL) return NULL;

    wchar_t *resolved = NULL;
    HANDLE handle = CreateFileW(
        wide,
        0,
        FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
        NULL,
        OPEN_EXISTING,
        FILE_FLAG_BACKUP_SEMANTICS,
        NULL
    );
    if (handle != INVALID_HANDLE_VALUE) {
        DWORD needed = GetFinalPathNameByHandleW(handle, NULL, 0, FILE_NAME_NORMALIZED | VOLUME_NAME_DOS);
        if (needed > 0) {
            resolved = calloc((size_t) needed + 2, sizeof(wchar_t));
            if (resolved != NULL &&
                GetFinalPathNameByHandleW(handle, resolved, needed + 1, FILE_NAME_NORMALIZED | VOLUME_NAME_DOS) == 0) {
                free(resolved);
                resolved = NULL;
            }
        }
        CloseHandle(handle);
    }
    if (resolved == NULL) {
        resolved = _wfullpath(NULL, wide, 0);
    }
    free(wide);
    if (resolved == NULL) return NULL;

    wchar_t *normalized = resolved;
    if (wcsncmp(resolved, L"\\\\?\\UNC\\", 8) == 0) {
        size_t rest = wcslen(resolved + 8);
        normalized = calloc(rest + 3, sizeof(wchar_t));
        if (normalized != NULL) {
            normalized[0] = L'\\';
            normalized[1] = L'\\';
            memcpy(normalized + 2, resolved + 8, (rest + 1) * sizeof(wchar_t));
        }
        free(resolved);
    } else if (wcsncmp(resolved, L"\\\\?\\", 4) == 0) {
        size_t rest = wcslen(resolved + 4);
        normalized = calloc(rest + 1, sizeof(wchar_t));
        if (normalized != NULL) {
            memcpy(normalized, resolved + 4, (rest + 1) * sizeof(wchar_t));
        }
        free(resolved);
    }
    if (normalized == NULL) return NULL;

    for (wchar_t *c = normalized; *c != L'\0'; c++) {
        if (*c == L'/') *c = L'\\';
    }
    size_t len = wcslen(normalized);
    while (len > 3 && normalized[len - 1] == L'\\') {
        normalized[--len] = L'\0';
    }
    return normalized;
}

static int win_path_is_same_or_child(const wchar_t *path, const wchar_t *parent) {
    size_t parent_len = wcslen(parent);
    if (_wcsnicmp(path, parent, parent_len) != 0) return 0;
    return path[parent_len] == L'\0' ||
           (parent_len > 0 && parent[parent_len - 1] == L'\\') ||
           path[parent_len] == L'\\';
}

int wkmp_paths_overlap(const char *left, const char *right) {
    if (left == NULL || right == NULL) return 0;
    wchar_t *left_real = win_canonical_compare_path(left);
    wchar_t *right_real = win_canonical_compare_path(right);
    if (left_real == NULL || right_real == NULL) {
        free(left_real);
        free(right_real);
        return 0;
    }
    int overlap = win_path_is_same_or_child(left_real, right_real) ||
                  win_path_is_same_or_child(right_real, left_real);
    free(left_real);
    free(right_real);
    return overlap;
}

static uint64_t win_filetime_u64(FILETIME ft) {
    return ((uint64_t) ft.dwHighDateTime << 32) | (uint64_t) ft.dwLowDateTime;
}

typedef struct win_cache_entry {
    wchar_t *path;
    uint64_t size;
    uint64_t mtime;
} win_cache_entry_t;

static int win_cache_entry_compare(const void *left, const void *right) {
    const win_cache_entry_t *a = left;
    const win_cache_entry_t *b = right;
    if (a->mtime < b->mtime) return -1;
    if (a->mtime > b->mtime) return 1;
    return _wcsicmp(a->path, b->path);
}

void wkmp_module_cache_prune(const char *cache_dir) {
    if (!cache_directory_trusted(cache_dir)) return;
    char *pattern_utf8 = cache_path_join(cache_dir, "*.cwasm");
    if (pattern_utf8 == NULL) return;
    wchar_t *pattern = win_utf8_to_wide_path(pattern_utf8);
    free(pattern_utf8);
    if (pattern == NULL) return;

    WIN32_FIND_DATAW find_data;
    HANDLE finder = FindFirstFileW(pattern, &find_data);
    free(pattern);
    if (finder == INVALID_HANDLE_VALUE) return;

    win_cache_entry_t *entries = NULL;
    size_t count = 0;
    size_t capacity = 0;
    uint64_t total = 0;

    do {
        if ((find_data.dwFileAttributes & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT)) != 0) {
            continue;
        }
        char *name_utf8 = win_wide_to_utf8(find_data.cFileName);
        if (name_utf8 == NULL) continue;
        char *full_utf8 = cache_path_join(cache_dir, name_utf8);
        free(name_utf8);
        if (full_utf8 == NULL) continue;
        wchar_t *full_wide = win_utf8_to_wide_path(full_utf8);
        free(full_utf8);
        if (full_wide == NULL) continue;

        HANDLE h = CreateFileW(
            full_wide,
            FILE_READ_ATTRIBUTES | READ_CONTROL,
            FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
            NULL,
            OPEN_EXISTING,
            FILE_FLAG_OPEN_REPARSE_POINT,
            NULL
        );
        if (h == INVALID_HANDLE_VALUE) {
            free(full_wide);
            continue;
        }
        BY_HANDLE_FILE_INFORMATION info;
        int ok = win_handle_trusted(h, 0) && GetFileInformationByHandle(h, &info);
        CloseHandle(h);
        if (!ok) {
            free(full_wide);
            continue;
        }
        if (count == capacity) {
            size_t next = capacity == 0 ? 32 : capacity * 2;
            win_cache_entry_t *grown = realloc(entries, next * sizeof(*entries));
            if (grown == NULL) {
                free(full_wide);
                break;
            }
            entries = grown;
            capacity = next;
        }
        uint64_t size = ((uint64_t) info.nFileSizeHigh << 32) | (uint64_t) info.nFileSizeLow;
        entries[count++] = (win_cache_entry_t) {
            .path = full_wide,
            .size = size,
            .mtime = win_filetime_u64(info.ftLastWriteTime),
        };
        total += size;
    } while (FindNextFileW(finder, &find_data));
    FindClose(finder);

    qsort(entries, count, sizeof(*entries), win_cache_entry_compare);
    size_t first = 0;
    while (first < count &&
           (count - first > WASMTIME_KMP_CACHE_MAX_ENTRIES || total > WASMTIME_KMP_CACHE_MAX_BYTES)) {
        if (DeleteFileW(entries[first].path)) total -= entries[first].size;
        first++;
    }
    for (size_t i = 0; i < count; i++) free(entries[i].path);
    free(entries);
}

static int win_file_info_matches(
    const BY_HANDLE_FILE_INFORMATION *a,
    const BY_HANDLE_FILE_INFORMATION *b
) {
    return a->dwVolumeSerialNumber == b->dwVolumeSerialNumber &&
           a->nFileIndexHigh == b->nFileIndexHigh &&
           a->nFileIndexLow == b->nFileIndexLow &&
           a->nFileSizeHigh == b->nFileSizeHigh &&
           a->nFileSizeLow == b->nFileSizeLow &&
           a->ftLastWriteTime.dwHighDateTime == b->ftLastWriteTime.dwHighDateTime &&
           a->ftLastWriteTime.dwLowDateTime == b->ftLastWriteTime.dwLowDateTime;
}

static int module_cache_read(
    wasm_engine_t *engine,
    const char *path,
    wasmtime_module_t **out
) {
    if (path == NULL) return 0;
    wchar_t *wpath = win_utf8_to_wide_path(path);
    if (wpath == NULL) return 0;

    HANDLE handle = CreateFileW(
        wpath,
        GENERIC_READ | READ_CONTROL,
        FILE_SHARE_READ | FILE_SHARE_DELETE,
        NULL,
        OPEN_EXISTING,
        FILE_ATTRIBUTE_NORMAL | FILE_FLAG_OPEN_REPARSE_POINT,
        NULL
    );
    if (handle == INVALID_HANDLE_VALUE) {
        free(wpath);
        return 0;
    }

    BY_HANDLE_FILE_INFORMATION before;
    if (!win_handle_trusted(handle, 0) || !GetFileInformationByHandle(handle, &before)) {
        CloseHandle(handle);
        free(wpath);
        return 0;
    }
    uint64_t size64 = ((uint64_t) before.nFileSizeHigh << 32) | (uint64_t) before.nFileSizeLow;
    if (size64 == 0 || size64 > WASMTIME_KMP_CACHE_MAX_FILE_BYTES) {
        CloseHandle(handle);
        free(wpath);
        return 0;
    }

    size_t size = (size_t) size64;
    uint8_t *bytes = malloc(size);
    if (bytes == NULL) {
        CloseHandle(handle);
        free(wpath);
        return 0;
    }
    size_t offset = 0;
    while (offset < size) {
        size_t remaining = size - offset;
        DWORD chunk = remaining > 0x40000000u ? 0x40000000u : (DWORD) remaining;
        DWORD got = 0;
        if (!ReadFile(handle, bytes + offset, chunk, &got, NULL) || got == 0) break;
        offset += (size_t) got;
    }

    BY_HANDLE_FILE_INFORMATION after;
    int stable = offset == size &&
                 GetFileInformationByHandle(handle, &after) &&
                 win_file_info_matches(&before, &after);
    CloseHandle(handle);
    if (!stable) {
        free(bytes);
        free(wpath);
        return 0;
    }

    wasmtime_error_t *error = wasmtime_module_deserialize(engine, bytes, size, out);
    free(bytes);
    if (error != NULL) {
        wasmtime_error_delete(error);
        DeleteFileW(wpath);
        free(wpath);
        return 0;
    }
    free(wpath);
    return 1;
}

static void module_cache_write(const char *path, const wasmtime_module_t *module) {
    if (path == NULL || module == NULL) return;
    wasm_byte_vec_t serialized;
    wasmtime_error_t *error = wasmtime_module_serialize(module, &serialized);
    if (error != NULL) {
        wasmtime_error_delete(error);
        return;
    }
    if (serialized.size == 0 || serialized.size > WASMTIME_KMP_CACHE_MAX_FILE_BYTES) {
        wasm_byte_vec_delete(&serialized);
        return;
    }

    wchar_t *wpath = win_utf8_to_wide_path(path);
    if (wpath == NULL) {
        wasm_byte_vec_delete(&serialized);
        return;
    }

    win_private_sd_t psd;
    if (!win_private_sd_init(&psd, 0)) {
        free(wpath);
        wasm_byte_vec_delete(&serialized);
        return;
    }

    unsigned seq = atomic_fetch_add_explicit(&win_tmp_counter, 1, memory_order_relaxed);
    size_t temp_cap = wcslen(wpath) + 64;
    wchar_t *wtemp = calloc(temp_cap, sizeof(wchar_t));
    if (wtemp == NULL) {
        win_private_sd_free(&psd);
        free(wpath);
        wasm_byte_vec_delete(&serialized);
        return;
    }
    _snwprintf(
        wtemp,
        temp_cap - 1,
        L"%ls.tmp.%lu.%lu.%u",
        wpath,
        (unsigned long) GetCurrentProcessId(),
        (unsigned long) GetCurrentThreadId(),
        seq
    );

    HANDLE handle = CreateFileW(
        wtemp,
        GENERIC_WRITE,
        0,
        &psd.sa,
        CREATE_NEW,
        FILE_ATTRIBUTE_NORMAL,
        NULL
    );
    win_private_sd_free(&psd);

    if (handle != INVALID_HANDLE_VALUE) {
        size_t written = 0;
        while (written < serialized.size) {
            size_t remaining = serialized.size - written;
            DWORD chunk = remaining > 0x40000000u ? 0x40000000u : (DWORD) remaining;
            DWORD put = 0;
            if (!WriteFile(handle, serialized.data + written, chunk, &put, NULL) || put == 0) break;
            written += (size_t) put;
        }
        int ok = written == serialized.size;
        if (!CloseHandle(handle)) ok = 0;
        if (ok) {
            if (!MoveFileExW(wtemp, wpath, MOVEFILE_REPLACE_EXISTING)) {
                DeleteFileW(wtemp);
            }
        } else {
            DeleteFileW(wtemp);
        }
    }

    free(wtemp);
    free(wpath);
    wasm_byte_vec_delete(&serialized);
}

#else

int wkmp_ensure_directory_tree(const char *path) {
    if (path == NULL || path[0] == '\0') return 0;
    char *copy = wkmp_copy_cstr(path);
    if (copy == NULL) return 0;

    size_t len = strlen(copy);
    while (len > 1 && copy[len - 1] == '/') copy[--len] = '\0';
    for (char *cursor = copy + 1; *cursor != '\0'; cursor++) {
        if (*cursor != '/') continue;
        *cursor = '\0';
        if (copy[0] != '\0' && mkdir(copy, 0700) != 0 && errno != EEXIST) {
            free(copy);
            return 0;
        }
        *cursor = '/';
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

static char *trusted_cache_dir(char *path) {
    if (path != NULL && wkmp_ensure_directory_tree(path) && cache_directory_trusted(path)) return path;
    free(path);
    return NULL;
}

char *wkmp_default_module_cache_dir(void) {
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

#endif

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
    snprintf(file, sizeof(file), "%s-%c-%c-4.cwasm", hash, backend, epoch_interruption_enabled ? 'e' : 'f');
    return cache_path_join(cache_dir, file);
}

int wkmp_module_cache_exists(
    const char *cache_dir,
    const uint8_t *wasm,
    size_t wasm_len,
    int epoch_interruption_enabled
) {
    char *path = module_cache_file(cache_dir, wasm, wasm_len, epoch_interruption_enabled);
    if (path == NULL) return 0;
#ifdef _WIN32
    wchar_t *wide = win_utf8_to_wide_path(path);
    int exists = 0;
    if (wide != NULL) {
        DWORD attrs = GetFileAttributesW(wide);
        exists = attrs != INVALID_FILE_ATTRIBUTES && (attrs & FILE_ATTRIBUTE_DIRECTORY) == 0;
        free(wide);
    }
#else
    struct stat st;
    int exists = stat(path, &st) == 0 && S_ISREG(st.st_mode);
#endif
    free(path);
    return exists;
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
