// Default plugin extraction only. Run inside the fresh staging directory, as
// the caller's uid. Keep ownership/mode choices in one place (functions.sh).
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <dirent.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

namespace {
bool set_defaults(int fd, const struct stat &st, uid_t uid, gid_t gid) {
    if ((st.st_uid != uid || st.st_gid != gid) && fchown(fd, uid, gid) != 0) return false;
    return (st.st_mode & 07777) == 0755 || fchmod(fd, 0755) == 0;
}

// Takes ownership of fd. No shell quoting or PATH_MAX buffers, and never
// follow a link when opening a child. Set directory permissions post-order.
bool visit(int fd, unsigned depth, uid_t uid, gid_t gid) {
    struct stat st{};
    if (depth > 128 || fstat(fd, &st) != 0) {
        close(fd);
        return false;
    }
    if (!S_ISDIR(st.st_mode)) {
        const bool ok = S_ISREG(st.st_mode) && st.st_nlink == 1 && set_defaults(fd, st, uid, gid);
        close(fd);
        return ok;
    }
    DIR *dir = fdopendir(fd);
    if (!dir) {
        close(fd);
        return false;
    }
    bool ok = true;
    for (;;) {
        errno = 0;
        const dirent *entry = readdir(dir);
        if (!entry) {
            ok = errno == 0;
            break;
        }
        const char *name = entry->d_name;
        if (!strcmp(name, ".") || !strcmp(name, "..")) continue;
        struct stat info{};
        if (fstatat(fd, name, &info, AT_SYMLINK_NOFOLLOW) != 0) {
            ok = false;
            break;
        }
        if (S_ISLNK(info.st_mode)) continue;
        if (!S_ISDIR(info.st_mode) && !S_ISREG(info.st_mode)) {
            ok = false;
            break;
        }
        const int child = openat(fd, name, O_RDONLY | O_NONBLOCK | O_NOFOLLOW | O_CLOEXEC);
        if (child < 0 || !visit(child, depth + 1, uid, gid)) {
            ok = false;
            break;
        }
    }
    ok = ok && set_defaults(fd, st, uid, gid);
    closedir(dir);
    return ok;
}
} // namespace

int install_permissions(uid_t uid, gid_t gid) {
    const int fd = open(".", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (fd >= 0 && visit(fd, 0, uid, gid)) return 0;
    fprintf(stderr, "Unable to set default plugin permissions\n");
    return 1;
}
