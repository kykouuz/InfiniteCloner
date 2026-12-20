#include <android/dlext.h>
#include <android/log.h>
#include <bytehook.h>
#include <dirent.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <jni.h>
#include <limits.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/statfs.h>
#include <sys/statvfs.h>
#include <sys/types.h>
#include <unistd.h>

#include <atomic>
#include <mutex>
#include <string>
#include <utility>
#include <vector>

#define LOG_TAG "IcIoHook"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

struct RedirectRule {
    std::string source_prefix;
    std::string target_prefix;
};

struct ExactRedirectRule {
    std::string exact_path;
    std::string target_path;
};

std::mutex g_init_mutex;
std::atomic<bool> g_hooks_installed{false};
std::atomic<bool> g_rules_ready{false};

std::vector<RedirectRule> g_prefix_rules;
std::vector<ExactRedirectRule> g_exact_rules;

bool normalize_posix_path(const char *input, char *out_buf, size_t out_cap) {
    if (input == nullptr || input[0] != '/') {
        return false;
    }

    size_t out_len = 0;
    const char *p = input;

    while (*p != '\0') {
        while (*p == '/') {
            ++p;
        }
        if (*p == '\0') {
            break;
        }
        const char *seg_start = p;
        while (*p != '\0' && *p != '/') {
            ++p;
        }
        size_t seg_len = static_cast<size_t>(p - seg_start);

        if (seg_len == 1 && seg_start[0] == '.') {
            continue;
        }
        if (seg_len == 2 && seg_start[0] == '.' && seg_start[1] == '.') {
            while (out_len > 0 && out_buf[out_len - 1] != '/') {
                --out_len;
            }
            if (out_len > 0) {
                --out_len;
            }
            continue;
        }

        if (out_len + 1 + seg_len + 1 > out_cap) {
            return false;
        }
        out_buf[out_len++] = '/';
        memcpy(out_buf + out_len, seg_start, seg_len);
        out_len += seg_len;
    }

    if (out_len == 0) {
        if (out_cap < 2) return false;
        out_buf[0] = '/';
        out_buf[1] = '\0';
    } else {
        out_buf[out_len] = '\0';
    }
    return true;
}

bool starts_with_path_prefix(const char *path, size_t path_len, const std::string &prefix) {
    size_t plen = prefix.size();
    if (path_len < plen) return false;
    if (memcmp(path, prefix.data(), plen) != 0) return false;
    return path_len == plen || path[plen] == '/';
}

struct RedirectMatch {
    const std::string *target;
    size_t suffix_offset;
    bool is_exact;
};

inline bool has_fast_bypass(const char *path) {
    if (path == nullptr || path[0] != '/' || !g_rules_ready.load(std::memory_order_acquire)) {
        return true;
    }
    // Genuine unmodified source APK & native libs stay read-only passthrough
    return strncmp(path, "/data/app/", 10) == 0;
}

// Returns true when `path` is already normalized (aside from an optional single trailing slash)
// and sets `norm_len` to the normalized length without allocating a stack buffer.
inline bool is_clean_absolute_path(const char *path, size_t &norm_len) {
    const char *p = path;
    while (*p != '\0') {
        if (*p == '/') {
            if (p[1] == '/') {
                return false;
            }
            if (p[1] == '.' &&
                (p[2] == '\0' || p[2] == '/' ||
                 (p[2] == '.' && (p[3] == '\0' || p[3] == '/')))) {
                return false;
            }
            if (p[1] == '\0') {
                size_t len = static_cast<size_t>(p - path);
                norm_len = (len == 0) ? 1 : len;
                return true;
            }
        }
        ++p;
    }
    norm_len = static_cast<size_t>(p - path);
    return true;
}

bool find_redirect_match(const char *norm, size_t norm_len, RedirectMatch &out) {
    for (const auto &exact : g_exact_rules) {
        if (norm_len == exact.exact_path.size() &&
            memcmp(norm, exact.exact_path.data(), norm_len) == 0) {
            out = RedirectMatch{&exact.target_path, 0, true};
            return true;
        }
    }

    for (const auto &rule : g_prefix_rules) {
        if (starts_with_path_prefix(norm, norm_len, rule.source_prefix)) {
            out = RedirectMatch{&rule.target_prefix, rule.source_prefix.size(), false};
            return true;
        }
    }

    return false;
}

const char *write_redirect_match(
    const char *orig_path,
    const char *norm,
    size_t norm_len,
    const RedirectMatch &match,
    char *out_buf,
    size_t out_cap
) {
    if (match.is_exact) {
        const std::string &target = *match.target;
        if (target.size() + 1 <= out_cap) {
            memcpy(out_buf, target.data(), target.size() + 1);
            return out_buf;
        }
        return orig_path;
    }

    const std::string &target_prefix = *match.target;
    size_t suffix_len = norm_len - match.suffix_offset;
    size_t total_len = target_prefix.size() + suffix_len;
    if (total_len + 1 > out_cap) {
        return orig_path;
    }
    memcpy(out_buf, target_prefix.data(), target_prefix.size());
    memcpy(out_buf + target_prefix.size(), norm + match.suffix_offset, suffix_len);
    out_buf[total_len] = '\0';
    return out_buf;
}

__attribute__((noinline)) const char *redirect_path_normalize_and_match(
    const char *path,
    char *out_buf,
    size_t out_cap
) {
    char normalized[PATH_MAX];
    if (!normalize_posix_path(path, normalized, sizeof(normalized))) {
        return path;
    }
    if (strncmp(normalized, "/data/app/", 10) == 0) {
        return path;
    }

    size_t norm_len = strlen(normalized);
    RedirectMatch match;
    if (!find_redirect_match(normalized, norm_len, match)) {
        return path;
    }
    return write_redirect_match(path, normalized, norm_len, match, out_buf, out_cap);
}

template <typename Fn>
__attribute__((noinline)) auto with_redirected_path_from_match(
    const char *orig_path,
    const char *norm,
    size_t norm_len,
    const RedirectMatch &match,
    Fn &&fn
) {
    char buf[PATH_MAX];
    const char *target = write_redirect_match(orig_path, norm, norm_len, match, buf, sizeof(buf));
    return fn(target);
}

template <typename Fn>
__attribute__((noinline)) auto with_redirected_path_normalize(const char *path, Fn &&fn) {
    char buf[PATH_MAX];
    const char *target = redirect_path_normalize_and_match(path, buf, sizeof(buf));
    return fn(target);
}

template <typename Fn>
inline auto with_redirected_path(const char *path, Fn &&fn) {
    if (has_fast_bypass(path)) {
        return fn(path);
    }

    size_t norm_len = 0;
    if (is_clean_absolute_path(path, norm_len)) {
        if (norm_len >= PATH_MAX) {
            return fn(path);
        }
        RedirectMatch match;
        if (!find_redirect_match(path, norm_len, match)) {
            return fn(path);
        }
        return with_redirected_path_from_match(path, path, norm_len, match, std::forward<Fn>(fn));
    }

    return with_redirected_path_normalize(path, std::forward<Fn>(fn));
}

template <typename Fn>
inline auto with_redirected_paths2(const char *path1, const char *path2, Fn &&fn) {
    return with_redirected_path(path1, [&](const char *t1) {
        return with_redirected_path(path2, [&](const char *t2) {
            return fn(t1, t2);
        });
    });
}

// ============================================================================
// POSIX / Bionic / Dynamic Loader Proxy Hooks (ByteHook C++ Automatic Mode)
// ============================================================================

int proxy_open(const char *pathname, int flags, ...) {
    BYTEHOOK_STACK_SCOPE();
    mode_t mode = 0;
    if ((flags & O_CREAT) != 0 || (flags & O_TMPFILE) == O_TMPFILE) {
        va_list ap;
        va_start(ap, flags);
        mode = static_cast<mode_t>(va_arg(ap, int));
        va_end(ap);
    }
    return with_redirected_path(pathname, [&](const char *target) {
        return BYTEHOOK_CALL_PREV(proxy_open, target, flags, mode);
    });
}

int proxy_open_2(const char *pathname, int flags) {
    BYTEHOOK_STACK_SCOPE();
    return with_redirected_path(pathname, [&](const char *target) {
        return BYTEHOOK_CALL_PREV(proxy_open_2, target, flags);
    });
}

int proxy_openat(int dirfd, const char *pathname, int flags, ...) {
    BYTEHOOK_STACK_SCOPE();
    mode_t mode = 0;
    if ((flags & O_CREAT) != 0 || (flags & O_TMPFILE) == O_TMPFILE) {
        va_list ap;
        va_start(ap, flags);
        mode = static_cast<mode_t>(va_arg(ap, int));
        va_end(ap);
    }
    return with_redirected_path(pathname, [&](const char *target) {
        return BYTEHOOK_CALL_PREV(proxy_openat, dirfd, target, flags, mode);
    });
}

int proxy_openat_2(int dirfd, const char *pathname, int flags) {
    BYTEHOOK_STACK_SCOPE();
    return with_redirected_path(pathname, [&](const char *target) {
        return BYTEHOOK_CALL_PREV(proxy_openat_2, dirfd, target, flags);
    });
}

int proxy_creat(const char *pathname, mode_t mode) {
    BYTEHOOK_STACK_SCOPE();
    return with_redirected_path(pathname, [&](const char *target) {
        return BYTEHOOK_CALL_PREV(proxy_creat, target, mode);
    });
}

FILE *proxy_fopen(const char *pathname, const char *mode) {
    BYTEHOOK_STACK_SCOPE();
    return with_redirected_path(pathname, [&](const char *target) {
        return BYTEHOOK_CALL_PREV(proxy_fopen, target, mode);
    });
}

FILE *proxy_freopen(const char *pathname, const char *mode, FILE *stream) {
    BYTEHOOK_STACK_SCOPE();
    return with_redirected_path(pathname, [&](const char *target) {
        return BYTEHOOK_CALL_PREV(proxy_freopen, target, mode, stream);
    });
}

DIR *proxy_opendir(const char *name) {
    BYTEHOOK_STACK_SCOPE();
    return with_redirected_path(name, [&](const char *target) {
        return BYTEHOOK_CALL_PREV(proxy_opendir, target);
    });
}

int proxy_stat(const char *pathname, struct stat *statbuf) {
    BYTEHOOK_STACK_SCOPE();
    return with_redirected_path(pathname, [&](const char *target) {
        return BYTEHOOK_CALL_PREV(proxy_stat, target, statbuf);
    });
}

int proxy_lstat(const char *pathname, struct stat *statbuf) {
    BYTEHOOK_STACK_SCOPE();
    return with_redirected_path(pathname, [&](const char *target) {
        return BYTEHOOK_CALL_PREV(proxy_lstat, target, statbuf);
    });
}

int proxy_fstatat(int dirfd, const char *pathname, struct stat *statbuf, int flags) {
    BYTEHOOK_STACK_SCOPE();
    return with_redirected_path(pathname, [&](const char *target) {
        return BYTEHOOK_CALL_PREV(proxy_fstatat, dirfd, target, statbuf, flags);
    });
}

int proxy_statx(int dirfd, const char *pathname, int flags, unsigned int mask, void *statxbuf) {
    BYTEHOOK_STACK_SCOPE();
    return with_redirected_path(pathname, [&](const char *target) {
        return BYTEHOOK_CALL_PREV(proxy_statx, dirfd, target, flags, mask, statxbuf);
    });
}

int proxy_access(const char *pathname, int mode) {
    BYTEHOOK_STACK_SCOPE();
    return with_redirected_path(pathname, [&](const char *target) {
        return BYTEHOOK_CALL_PREV(proxy_access, target, mode);
    });
}

int proxy_faccessat(int dirfd, const char *pathname, int mode, int flags) {
    BYTEHOOK_STACK_SCOPE();
    return with_redirected_path(pathname, [&](const char *target) {
        return BYTEHOOK_CALL_PREV(proxy_faccessat, dirfd, target, mode, flags);
    });
}

int proxy_mkdir(const char *pathname, mode_t mode) {
    BYTEHOOK_STACK_SCOPE();
    return with_redirected_path(pathname, [&](const char *target) {
        return BYTEHOOK_CALL_PREV(proxy_mkdir, target, mode);
    });
}

int proxy_mkdirat(int dirfd, const char *pathname, mode_t mode) {
    BYTEHOOK_STACK_SCOPE();
    return with_redirected_path(pathname, [&](const char *target) {
        return BYTEHOOK_CALL_PREV(proxy_mkdirat, dirfd, target, mode);
    });
}

int proxy_rmdir(const char *pathname) {
    BYTEHOOK_STACK_SCOPE();
    return with_redirected_path(pathname, [&](const char *target) {
        return BYTEHOOK_CALL_PREV(proxy_rmdir, target);
    });
}

int proxy_unlink(const char *pathname) {
    BYTEHOOK_STACK_SCOPE();
    return with_redirected_path(pathname, [&](const char *target) {
        return BYTEHOOK_CALL_PREV(proxy_unlink, target);
    });
}

int proxy_unlinkat(int dirfd, const char *pathname, int flags) {
    BYTEHOOK_STACK_SCOPE();
    return with_redirected_path(pathname, [&](const char *target) {
        return BYTEHOOK_CALL_PREV(proxy_unlinkat, dirfd, target, flags);
    });
}

int proxy_remove(const char *pathname) {
    BYTEHOOK_STACK_SCOPE();
    return with_redirected_path(pathname, [&](const char *target) {
        return BYTEHOOK_CALL_PREV(proxy_remove, target);
    });
}

int proxy_rename(const char *oldpath, const char *newpath) {
    BYTEHOOK_STACK_SCOPE();
    return with_redirected_paths2(oldpath, newpath, [&](const char *t_old, const char *t_new) {
        return BYTEHOOK_CALL_PREV(proxy_rename, t_old, t_new);
    });
}

int proxy_renameat(int olddirfd, const char *oldpath, int newdirfd, const char *newpath) {
    BYTEHOOK_STACK_SCOPE();
    return with_redirected_paths2(oldpath, newpath, [&](const char *t_old, const char *t_new) {
        return BYTEHOOK_CALL_PREV(proxy_renameat, olddirfd, t_old, newdirfd, t_new);
    });
}

int proxy_renameat2(int olddirfd, const char *oldpath, int newdirfd, const char *newpath, unsigned int flags) {
    BYTEHOOK_STACK_SCOPE();
    return with_redirected_paths2(oldpath, newpath, [&](const char *t_old, const char *t_new) {
        return BYTEHOOK_CALL_PREV(proxy_renameat2, olddirfd, t_old, newdirfd, t_new, flags);
    });
}

ssize_t proxy_readlink(const char *pathname, char *buf, size_t bufsiz) {
    BYTEHOOK_STACK_SCOPE();
    return with_redirected_path(pathname, [&](const char *target) {
        return BYTEHOOK_CALL_PREV(proxy_readlink, target, buf, bufsiz);
    });
}

ssize_t proxy_readlinkat(int dirfd, const char *pathname, char *buf, size_t bufsiz) {
    BYTEHOOK_STACK_SCOPE();
    return with_redirected_path(pathname, [&](const char *target) {
        return BYTEHOOK_CALL_PREV(proxy_readlinkat, dirfd, target, buf, bufsiz);
    });
}

int proxy_symlink(const char *target_path, const char *linkpath) {
    BYTEHOOK_STACK_SCOPE();
    return with_redirected_paths2(target_path, linkpath, [&](const char *t_target, const char *t_link) {
        return BYTEHOOK_CALL_PREV(proxy_symlink, t_target, t_link);
    });
}

int proxy_symlinkat(const char *target_path, int newdirfd, const char *linkpath) {
    BYTEHOOK_STACK_SCOPE();
    return with_redirected_paths2(target_path, linkpath, [&](const char *t_target, const char *t_link) {
        return BYTEHOOK_CALL_PREV(proxy_symlinkat, t_target, newdirfd, t_link);
    });
}

int proxy_link(const char *oldpath, const char *newpath) {
    BYTEHOOK_STACK_SCOPE();
    return with_redirected_paths2(oldpath, newpath, [&](const char *t_old, const char *t_new) {
        return BYTEHOOK_CALL_PREV(proxy_link, t_old, t_new);
    });
}

int proxy_linkat(int olddirfd, const char *oldpath, int newdirfd, const char *newpath, int flags) {
    BYTEHOOK_STACK_SCOPE();
    return with_redirected_paths2(oldpath, newpath, [&](const char *t_old, const char *t_new) {
        return BYTEHOOK_CALL_PREV(proxy_linkat, olddirfd, t_old, newdirfd, t_new, flags);
    });
}

int proxy_chmod(const char *pathname, mode_t mode) {
    BYTEHOOK_STACK_SCOPE();
    return with_redirected_path(pathname, [&](const char *target) {
        return BYTEHOOK_CALL_PREV(proxy_chmod, target, mode);
    });
}

int proxy_fchmodat(int dirfd, const char *pathname, mode_t mode, int flags) {
    BYTEHOOK_STACK_SCOPE();
    return with_redirected_path(pathname, [&](const char *target) {
        return BYTEHOOK_CALL_PREV(proxy_fchmodat, dirfd, target, mode, flags);
    });
}

int proxy_truncate(const char *pathname, off_t length) {
    BYTEHOOK_STACK_SCOPE();
    return with_redirected_path(pathname, [&](const char *target) {
        return BYTEHOOK_CALL_PREV(proxy_truncate, target, length);
    });
}

int proxy_chdir(const char *pathname) {
    BYTEHOOK_STACK_SCOPE();
    return with_redirected_path(pathname, [&](const char *target) {
        return BYTEHOOK_CALL_PREV(proxy_chdir, target);
    });
}

int proxy_statfs(const char *pathname, struct statfs *buf) {
    BYTEHOOK_STACK_SCOPE();
    return with_redirected_path(pathname, [&](const char *target) {
        return BYTEHOOK_CALL_PREV(proxy_statfs, target, buf);
    });
}

int proxy_statvfs(const char *pathname, struct statvfs *buf) {
    BYTEHOOK_STACK_SCOPE();
    return with_redirected_path(pathname, [&](const char *target) {
        return BYTEHOOK_CALL_PREV(proxy_statvfs, target, buf);
    });
}

int proxy_utimensat(int dirfd, const char *pathname, const struct timespec times[2], int flags) {
    BYTEHOOK_STACK_SCOPE();
    return with_redirected_path(pathname, [&](const char *target) {
        return BYTEHOOK_CALL_PREV(proxy_utimensat, dirfd, target, times, flags);
    });
}

char *proxy_realpath(const char *pathname, char *resolved_path) {
    BYTEHOOK_STACK_SCOPE();
    return with_redirected_path(pathname, [&](const char *target) {
        return BYTEHOOK_CALL_PREV(proxy_realpath, target, resolved_path);
    });
}

void *proxy_dlopen(const char *filename, int flag) {
    BYTEHOOK_STACK_SCOPE();
    return with_redirected_path(filename, [&](const char *target) {
        return BYTEHOOK_CALL_PREV(proxy_dlopen, target, flag);
    });
}

void *proxy_android_dlopen_ext(const char *filename, int flag, const android_dlextinfo *extinfo) {
    BYTEHOOK_STACK_SCOPE();
    return with_redirected_path(filename, [&](const char *target) {
        return BYTEHOOK_CALL_PREV(proxy_android_dlopen_ext, target, flag, extinfo);
    });
}

bool allow_fs_hook_caller(const char *caller_path_name, void * /* arg */) {
    if (caller_path_name == nullptr) return false;
    // Never touch vendor/HAL/GPU/gralloc/Vulkan/EGL libraries or our own hook libraries
    if (strncmp(caller_path_name, "/vendor/", 8) == 0 ||
        strncmp(caller_path_name, "/odm/", 5) == 0 ||
        strncmp(caller_path_name, "/apex/com.android.vndk", 22) == 0 ||
        strstr(caller_path_name, "libic_iohook.so") != nullptr ||
        strstr(caller_path_name, "libbytehook.so") != nullptr ||
        strstr(caller_path_name, "gralloc") != nullptr ||
        strstr(caller_path_name, "vulkan") != nullptr ||
        strstr(caller_path_name, "libEGL") != nullptr ||
        strstr(caller_path_name, "libGLES") != nullptr) {
        return false;
    }
    return true;
}

bool allow_dlopen_hook_caller(const char *caller_path_name, void * /* arg */) {
    if (caller_path_name == nullptr) return false;
    // Bionic dlopen uses the caller's return address to select the linker namespace (e.g. sphal/vendor).
    // Only hook dlopen inside app/clone native libraries under /data/ so system/vendor/apex namespaces stay intact.
    if (strstr(caller_path_name, "libic_iohook.so") != nullptr ||
        strstr(caller_path_name, "libbytehook.so") != nullptr) {
        return false;
    }
    return strncmp(caller_path_name, "/data/", 6) == 0;
}

void hook_fs_sym(const char *sym_name, void *proxy_fn) {
    bytehook_hook_partial(allow_fs_hook_caller, nullptr, nullptr, sym_name, proxy_fn, nullptr, nullptr);
}

void hook_dlopen_sym(const char *sym_name, void *proxy_fn) {
    bytehook_hook_partial(allow_dlopen_hook_caller, nullptr, nullptr, sym_name, proxy_fn, nullptr, nullptr);
}

bool install_all_bytehooks() {
    int rc = bytehook_init(BYTEHOOK_MODE_AUTOMATIC, false);
    if (rc != BYTEHOOK_STATUS_CODE_OK) {
        LOGE("bytehook_init failed with status=%d", rc);
        return false;
    }

    bytehook_add_ignore("libic_iohook.so");
    bytehook_add_ignore("libbytehook.so");

    hook_fs_sym("open", reinterpret_cast<void *>(proxy_open));
    hook_fs_sym("open64", reinterpret_cast<void *>(proxy_open));
    hook_fs_sym("__open_2", reinterpret_cast<void *>(proxy_open_2));
    hook_fs_sym("openat", reinterpret_cast<void *>(proxy_openat));
    hook_fs_sym("openat64", reinterpret_cast<void *>(proxy_openat));
    hook_fs_sym("__openat_2", reinterpret_cast<void *>(proxy_openat_2));
    hook_fs_sym("creat", reinterpret_cast<void *>(proxy_creat));
    hook_fs_sym("creat64", reinterpret_cast<void *>(proxy_creat));
    hook_fs_sym("fopen", reinterpret_cast<void *>(proxy_fopen));
    hook_fs_sym("fopen64", reinterpret_cast<void *>(proxy_fopen));
    hook_fs_sym("freopen", reinterpret_cast<void *>(proxy_freopen));
    hook_fs_sym("opendir", reinterpret_cast<void *>(proxy_opendir));
    hook_fs_sym("stat", reinterpret_cast<void *>(proxy_stat));
    hook_fs_sym("stat64", reinterpret_cast<void *>(proxy_stat));
    hook_fs_sym("lstat", reinterpret_cast<void *>(proxy_lstat));
    hook_fs_sym("lstat64", reinterpret_cast<void *>(proxy_lstat));
    hook_fs_sym("fstatat", reinterpret_cast<void *>(proxy_fstatat));
    hook_fs_sym("fstatat64", reinterpret_cast<void *>(proxy_fstatat));
    hook_fs_sym("statx", reinterpret_cast<void *>(proxy_statx));
    hook_fs_sym("access", reinterpret_cast<void *>(proxy_access));
    hook_fs_sym("faccessat", reinterpret_cast<void *>(proxy_faccessat));
    hook_fs_sym("mkdir", reinterpret_cast<void *>(proxy_mkdir));
    hook_fs_sym("mkdirat", reinterpret_cast<void *>(proxy_mkdirat));
    hook_fs_sym("rmdir", reinterpret_cast<void *>(proxy_rmdir));
    hook_fs_sym("unlink", reinterpret_cast<void *>(proxy_unlink));
    hook_fs_sym("unlinkat", reinterpret_cast<void *>(proxy_unlinkat));
    hook_fs_sym("remove", reinterpret_cast<void *>(proxy_remove));
    hook_fs_sym("rename", reinterpret_cast<void *>(proxy_rename));
    hook_fs_sym("renameat", reinterpret_cast<void *>(proxy_renameat));
    hook_fs_sym("renameat2", reinterpret_cast<void *>(proxy_renameat2));
    hook_fs_sym("readlink", reinterpret_cast<void *>(proxy_readlink));
    hook_fs_sym("readlinkat", reinterpret_cast<void *>(proxy_readlinkat));
    hook_fs_sym("symlink", reinterpret_cast<void *>(proxy_symlink));
    hook_fs_sym("symlinkat", reinterpret_cast<void *>(proxy_symlinkat));
    hook_fs_sym("link", reinterpret_cast<void *>(proxy_link));
    hook_fs_sym("linkat", reinterpret_cast<void *>(proxy_linkat));
    hook_fs_sym("chmod", reinterpret_cast<void *>(proxy_chmod));
    hook_fs_sym("fchmodat", reinterpret_cast<void *>(proxy_fchmodat));
    hook_fs_sym("truncate", reinterpret_cast<void *>(proxy_truncate));
    hook_fs_sym("truncate64", reinterpret_cast<void *>(proxy_truncate));
    hook_fs_sym("chdir", reinterpret_cast<void *>(proxy_chdir));
    hook_fs_sym("statfs", reinterpret_cast<void *>(proxy_statfs));
    hook_fs_sym("statfs64", reinterpret_cast<void *>(proxy_statfs));
    hook_fs_sym("statvfs", reinterpret_cast<void *>(proxy_statvfs));
    hook_fs_sym("utimensat", reinterpret_cast<void *>(proxy_utimensat));
    hook_fs_sym("realpath", reinterpret_cast<void *>(proxy_realpath));
    hook_dlopen_sym("dlopen", reinterpret_cast<void *>(proxy_dlopen));
    hook_dlopen_sym("android_dlopen_ext", reinterpret_cast<void *>(proxy_android_dlopen_ext));

    return true;
}

}  // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_com_infinitecloner_stub_NativeIoHook_nativeInstall(
    JNIEnv *env,
    jobject /* thiz */,
    jobjectArray source_prefixes,
    jobjectArray target_prefixes,
    jstring fake_cmdline_path
) {
    std::lock_guard<std::mutex> lock(g_init_mutex);
    if (g_hooks_installed.load(std::memory_order_acquire)) {
        return JNI_TRUE;
    }

    jsize count = env->GetArrayLength(source_prefixes);
    std::vector<RedirectRule> prefix_rules;
    prefix_rules.reserve(static_cast<size_t>(count));

    for (jsize i = 0; i < count; ++i) {
        auto jsrc = static_cast<jstring>(env->GetObjectArrayElement(source_prefixes, i));
        auto jdst = static_cast<jstring>(env->GetObjectArrayElement(target_prefixes, i));
        if (jsrc != nullptr && jdst != nullptr) {
            const char *csrc = env->GetStringUTFChars(jsrc, nullptr);
            const char *cdst = env->GetStringUTFChars(jdst, nullptr);
            if (csrc != nullptr && cdst != nullptr && csrc[0] == '/' && cdst[0] == '/') {
                prefix_rules.push_back(RedirectRule{csrc, cdst});
            }
            if (csrc != nullptr) env->ReleaseStringUTFChars(jsrc, csrc);
            if (cdst != nullptr) env->ReleaseStringUTFChars(jdst, cdst);
        }
        if (jsrc != nullptr) env->DeleteLocalRef(jsrc);
        if (jdst != nullptr) env->DeleteLocalRef(jdst);
    }

    std::vector<ExactRedirectRule> exact_rules;
    if (fake_cmdline_path != nullptr) {
        const char *cmdline_c = env->GetStringUTFChars(fake_cmdline_path, nullptr);
        if (cmdline_c != nullptr && cmdline_c[0] == '/') {
            std::string target_cmdline(cmdline_c);
            exact_rules.push_back(ExactRedirectRule{"/proc/self/cmdline", target_cmdline});
            exact_rules.push_back(ExactRedirectRule{"/proc/" + std::to_string(getpid()) + "/cmdline", target_cmdline});
        }
        if (cmdline_c != nullptr) env->ReleaseStringUTFChars(fake_cmdline_path, cmdline_c);
    }

    g_prefix_rules = std::move(prefix_rules);
    g_exact_rules = std::move(exact_rules);
    g_rules_ready.store(true, std::memory_order_release);

    bool ok = install_all_bytehooks();
    g_hooks_installed.store(ok, std::memory_order_release);
    LOGI("Installed native arm64-v8a I/O redirection: rules=%zu exact=%zu ok=%d",
         g_prefix_rules.size(), g_exact_rules.size(), ok ? 1 : 0);
    return ok ? JNI_TRUE : JNI_FALSE;
}
