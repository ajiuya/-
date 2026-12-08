#define _GNU_SOURCE
#define _FILE_OFFSET_BITS 64
#include "runtime_review_view.h"
#include "runtime_write_review.h"
#include "runtime_host_view.h"

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/magic.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#ifndef STATX_TYPE
#include <linux/stat.h>
#endif
#include <sys/statfs.h>
#include <sys/syscall.h>
#include <unistd.h>

enum { FILE_NODE = 2, PROFILE_MINOR = 23, HANDLE_LIMIT = 32, CAN_READ = 1, CAN_WRITE = 2 };
struct handle { uint64_t id, node; int rights; };
struct waiting {
    uint64_t id, unique, fh;
    int64_t deadline;
    enum ajiu_review_op op;
    struct handle *open_slot;
    int open_rights;
};
struct ajiu_review_view {
    struct ajiu_host_view *directory;
    int parent, fd, rights, initialized, atomic_trunc;
    int64_t timeout, clock;
    uint64_t last_handle;
    struct handle handles[HANDLE_LIMIT];
    struct waiting wait;
    struct ajiu_review_gate gate;
    struct ajiu_review_view_io io;
    char name[AJIU_WRITE_COMPONENT_MAX_BYTES + 1], path[AJIU_WRITE_PATH_MAX_BYTES + 1];
    unsigned char buffer[AJIU_WRITE_MAX_SIZE];
};

static int fail(int error) { errno = error; return -1; }

static int component(const char *s, size_t n)
{
    if (!n || n > AJIU_WRITE_COMPONENT_MAX_BYTES || (n == 1 && s[0] == '.') ||
        (n == 2 && !memcmp(s, "..", 2))) return 0;
    for (size_t i = 0; i < n; ++i) {
        char c = s[i];
        if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') ||
              c == '.' || c == ' ' || c == '-' || c == '_')) return 0;
    }
    return 1;
}

static int valid_label(const char *name, const char *path)
{
    if (!name || !path || *path != '/' || strnlen(path, AJIU_WRITE_PATH_MAX_BYTES + 1) > AJIU_WRITE_PATH_MAX_BYTES ||
        !component(name, strnlen(name, AJIU_WRITE_COMPONENT_MAX_BYTES + 1))) return 0;
    for (const char *s = path + 1;;) {
        size_t n = strcspn(s, "/");
        if (!component(s, n)) return 0;
        if (!s[n]) return !strcmp(s, name);
        s += n + 1;
    }
}

static int rights(unsigned int flags)
{
    if (flags & O_PATH) return 0;
    switch (flags & O_ACCMODE) {
    case O_RDONLY: return CAN_READ;
    case O_WRONLY: return CAN_WRITE;
    case O_RDWR: return CAN_READ | CAN_WRITE;
    default: return 0;
    }
}

#ifndef EROFS_SUPER_MAGIC_V1
#define EROFS_SUPER_MAGIC_V1 0xE0F5E1E2U
#endif

static int ordinary_storage(int fd, int access)
{
    struct statfs fs;
    if (fstatfs(fd, &fs) < 0) return -1;
    switch ((unsigned long)fs.f_type) {
    case EXT4_SUPER_MAGIC: case F2FS_SUPER_MAGIC: case TMPFS_MAGIC:
    case BTRFS_SUPER_MAGIC: case XFS_SUPER_MAGIC: case OVERLAYFS_SUPER_MAGIC: return 0;
    case EROFS_SUPER_MAGIC_V1: case SQUASHFS_MAGIC: return access == CAN_READ ? 0 : fail(EROFS);
    default: return fail(EOPNOTSUPP);
    }
}

static int inspect(int fd, const char *name, struct statx *s)
{
    unsigned int mask = STATX_TYPE | STATX_MODE | STATX_NLINK | STATX_INO | STATX_SIZE | STATX_MNT_ID;
    if (syscall(SYS_statx, fd, name, AT_EMPTY_PATH | AT_SYMLINK_NOFOLLOW | AT_NO_AUTOMOUNT, mask, s) < 0)
        return -1;
    return (s->stx_mask & mask) == mask ? 0 : fail(EOPNOTSUPP);
}

static int bound_file(const struct ajiu_review_view *v, struct statx *file)
{
    struct statx parent, named;
    if (inspect(v->parent, "", &parent) < 0 || inspect(v->fd, "", file) < 0) return -1;
    if (!S_ISDIR(parent.stx_mode) || (parent.stx_mode & (S_IWGRP | S_IWOTH)) ||
        !S_ISREG(file->stx_mode) || file->stx_nlink != 1 || (file->stx_mode & (S_ISUID | S_ISGID)) ||
        file->stx_mnt_id != parent.stx_mnt_id) return fail(EPERM);
    if (inspect(v->parent, v->name, &named) < 0) return errno == ENOENT ? fail(ESTALE) : -1;
    return S_ISREG(named.stx_mode) && named.stx_mnt_id == file->stx_mnt_id && named.stx_ino == file->stx_ino &&
        named.stx_dev_major == file->stx_dev_major && named.stx_dev_minor == file->stx_dev_minor ? 0 : fail(ESTALE);
}

static void invalidate(struct ajiu_review_view *v)
{
    ajiu_review_revoke(&v->gate);
    v->wait = (struct waiting){0};
    if (v->fd >= 0) close(v->fd);
    if (v->parent >= 0) close(v->parent);
    v->fd = v->parent = -1;
}

struct ajiu_review_view *ajiu_review_view_create(int parentfd, const char *name, int authorized_fd,
        const char *display_path, int64_t timeout_ms, const struct ajiu_review_view_io *io)
{
    if (!io || !io->reply || !io->review || !valid_label(name, display_path) || timeout_ms <= 0 || timeout_ms > 120000) {
        errno = EINVAL; return NULL;
    }
    struct ajiu_review_view *v = calloc(1, sizeof(*v));
    if (!v) return NULL;
    ajiu_review_init(&v->gate);
    v->fd = -1;
    v->parent = fcntl(parentfd, F_DUPFD_CLOEXEC, 3);
    if (v->parent < 0 || (v->fd = fcntl(authorized_fd, F_DUPFD_CLOEXEC, 3)) < 0) goto bad;
    int flags = fcntl(v->fd, F_GETFL);
    if (flags < 0) goto bad;
    v->rights = rights((unsigned int)flags);
    if (!v->rights || (flags & (O_APPEND | O_DIRECT))) { errno = EACCES; goto bad; }
    v->io = *io;
    v->timeout = timeout_ms;
    memcpy(v->name, name, strlen(name) + 1);
    memcpy(v->path, display_path, strlen(display_path) + 1);
    struct statx file;
    if (ordinary_storage(v->parent, v->rights) < 0 || bound_file(v, &file) < 0) goto bad;
    return v;
bad: {
        int saved = errno; invalidate(v); free(v); errno = saved; return NULL;
    }
}

struct ajiu_review_view *ajiu_review_view_create_directory(int host_root_fd,
        int64_t timeout_ms, const struct ajiu_review_view_io *io)
{
    struct ajiu_review_view *v = calloc(1, sizeof(*v));
    if (!v) return NULL;
    v->fd = v->parent = -1;
    v->directory = ajiu_host_view_create(host_root_fd, timeout_ms, io);
    if (!v->directory) { int saved = errno; free(v); errno = saved; return NULL; }
    return v;
}

static int answer(struct ajiu_review_view *v, uint64_t unique, int error, const void *data, size_t n)
{
    struct fuse_out_header h = { .len = (uint32_t)(sizeof(h) + n), .error = -error, .unique = unique };
    if (v->io.reply(v->io.context, &h, data, n) == 0) return 0;
    invalidate(v);
    return fail(EPIPE);
}

int ajiu_review_view_revoke(struct ajiu_review_view *v)
{
    if (!v) return fail(EINVAL);
    if (v->directory) return ajiu_host_view_revoke(v->directory);
    uint64_t unique = v->wait.unique;
    invalidate(v);
    return unique ? answer(v, unique, ECANCELED, NULL, 0) : 0;
}

void ajiu_review_view_destroy(struct ajiu_review_view *v)
{
    if (v) {
        if (v->directory) ajiu_host_view_destroy(v->directory);
        else invalidate(v);
        free(v);
    }
}

uint64_t ajiu_review_view_pending(const struct ajiu_review_view *v, int64_t *deadline_ms)
{
    if (v && v->directory) return ajiu_host_view_pending(v->directory, deadline_ms);
    if (deadline_ms) *deadline_ms = v ? v->wait.deadline : 0;
    return v ? v->wait.id : 0;
}

int ajiu_review_view_tick(struct ajiu_review_view *v, int64_t now_ms)
{
    if (!v) return fail(EINVAL);
    if (v->directory) return ajiu_host_view_tick(v->directory, now_ms);
    if (v->fd < 0) return fail(ECANCELED);
    if (now_ms < v->clock) {
        if (ajiu_review_view_revoke(v) < 0) return -1;
        return fail(EINVAL);
    }
    v->clock = now_ms;
    if (ajiu_review_expire(&v->gate, now_ms) == 0) return 0;
    int error = errno;
    uint64_t unique = v->wait.unique;
    v->wait = (struct waiting){0};
    return answer(v, unique, error, NULL, 0);
}

static struct fuse_attr attributes(const struct ajiu_review_view *v, uint64_t node, const struct statx *file)
{
    struct fuse_attr a = { .ino = node, .blksize = 4096, .mode = S_IFDIR | 0555, .nlink = 2 };
    if (node == FILE_NODE) {
        a.mode = S_IFREG | ((v->rights & CAN_READ) ? 0444 : 0) | ((v->rights & CAN_WRITE) ? 0222 : 0);
        a.nlink = 1; a.size = file->stx_size;
    }
    return a;
}

static int publish_open(struct ajiu_review_view *v, uint64_t unique, uint64_t node, struct handle *slot,
                        uint64_t fh, int access)
{
    struct fuse_open_out out = { .fh = fh, .open_flags = node == FILE_NODE ? FOPEN_DIRECT_IO : 0 };
    *slot = (struct handle){ fh, node, access };
    return answer(v, unique, 0, &out, sizeof(out));
}

int ajiu_review_view_decide(struct ajiu_review_view *v, uint64_t id, int allow_once, int64_t now_ms)
{
    if (v && v->directory) return ajiu_host_view_decide(v->directory, id, allow_once, now_ms);
    if (ajiu_review_view_tick(v, now_ms) < 0) return -1;
    struct waiting w = v->wait;
    if (!id || id != w.id) return fail(ESTALE);
    v->wait = (struct waiting){0};
    int rc = ajiu_review_decide(&v->gate, id, allow_once, now_ms);
    if (rc < 0) {
        int error = errno;
        if (error == ESTALE) invalidate(v);
        return answer(v, w.unique, error, NULL, 0);
    }
    if (w.op == AJIU_REVIEW_PWRITE) {
        struct fuse_write_out out = { .size = (uint32_t)rc };
        return answer(v, w.unique, 0, &out, sizeof(out));
    }
    struct statx file;
    if (bound_file(v, &file) < 0) {
        int error = errno; invalidate(v); return answer(v, w.unique, error, NULL, 0);
    }
    if (w.open_slot) return publish_open(v, w.unique, FILE_NODE, w.open_slot, w.fh, w.open_rights);
    struct fuse_attr_out out = { .attr = attributes(v, FILE_NODE, &file) };
    return answer(v, w.unique, 0, &out, sizeof(out));
}

static int begin(struct ajiu_review_view *v, struct waiting w, uint64_t offset, const void *bytes, uint32_t size)
{
    if (!(v->rights & CAN_WRITE)) return answer(v, w.unique, EACCES, NULL, 0);
    if (offset > (uint64_t)INT64_MAX - size || v->clock > INT64_MAX - v->timeout)
        return answer(v, w.unique, EOVERFLOW, NULL, 0);
    w.deadline = v->clock + v->timeout;
    if (ajiu_review_begin_fd(&v->gate, v->parent, v->name, v->fd, w.op, (int64_t)offset, bytes, size,
                             v->clock, w.deadline, &w.id) < 0) return answer(v, w.unique, errno, NULL, 0);
    v->wait = w;
    struct ajiu_write_review review = {
        .id = w.id, .op = w.op == AJIU_REVIEW_PWRITE ? AJIU_WRITE_PWRITE : AJIU_WRITE_TRUNCATE,
        .offset = offset, .size = size, .path = (const unsigned char *)v->path, .path_length = strlen(v->path)
    };
    if (v->io.review(v->io.context, &review, w.deadline) == 0) return 0;
    (void)ajiu_review_view_revoke(v);
    return fail(EPIPE);
}

static int interrupt_wait(struct ajiu_review_view *v)
{
    struct waiting w = v->wait;
    (void)ajiu_review_decide(&v->gate, w.id, 0, v->clock);
    v->wait = (struct waiting){0};
    return answer(v, w.unique, EINTR, NULL, 0);
}

static struct handle *find_handle(struct ajiu_review_view *v, uint64_t node, uint64_t id)
{
    for (size_t i = 0; id && i < HANDLE_LIMIT; ++i)
        if (v->handles[i].id == id && v->handles[i].node == node) return &v->handles[i];
    return NULL;
}

/* Some 64-bit libcs spell O_LARGEFILE as zero, but FUSE carries kernel flags. */
#if O_LARGEFILE == 0 && defined(__aarch64__)
#define KERNEL_LARGEFILE 0400000U
#elif O_LARGEFILE == 0 && defined(__x86_64__)
#define KERNEL_LARGEFILE 0100000U
#else
#define KERNEL_LARGEFILE O_LARGEFILE
#endif

static int plain_flags(uint32_t flags, int dir)
{
    uint32_t mask = O_ACCMODE | KERNEL_LARGEFILE | O_CLOEXEC | O_NONBLOCK | O_NOFOLLOW | (dir ? O_DIRECTORY : 0);
    return !(flags & ~mask) && rights(flags) != 0;
}

static int open_handle(struct ajiu_review_view *v, uint64_t unique, uint64_t node, uint32_t flags)
{
    int dir = node == FUSE_ROOT_ID, access = rights(flags), trunc = (flags & O_TRUNC) != 0;
    if (!plain_flags(dir ? flags : flags & ~(O_CREAT | O_TRUNC), dir) || (trunc && !v->atomic_trunc))
        return answer(v, unique, EOPNOTSUPP, NULL, 0);
    if ((dir ? access != CAN_READ : (access & v->rights) != access) || (trunc && !(access & CAN_WRITE)))
        return answer(v, unique, EACCES, NULL, 0);
    if (trunc && v->wait.id) return answer(v, unique, EBUSY, NULL, 0);
    for (size_t i = 0; i < HANDLE_LIMIT; ++i) {
        struct handle *slot = &v->handles[i];
        if (slot->id || slot == v->wait.open_slot) continue;
        if (v->last_handle == UINT64_MAX) return answer(v, unique, EOVERFLOW, NULL, 0);
        uint64_t fh = ++v->last_handle;
        if (trunc) {
            /* Reserve capacity before truncate, but keep the slot invisible to handle lookup. */
            struct waiting w = { .unique = unique, .op = AJIU_REVIEW_TRUNCATE, .fh = fh,
                                 .open_slot = slot, .open_rights = access };
            return begin(v, w, 0, NULL, 0);
        }
        return publish_open(v, unique, node, slot, fh, access);
    }
    return answer(v, unique, EMFILE, NULL, 0);
}

static size_t directory(struct ajiu_review_view *v, uint64_t offset, uint32_t capacity)
{
    const char *names[] = { ".", "..", v->name };
    size_t used = 0;
    for (uint64_t i = offset; i < 3; ++i) {
        struct fuse_dirent d = { .ino = i == 2 ? FILE_NODE : FUSE_ROOT_ID, .off = i + 1,
            .namelen = (uint32_t)strlen(names[i]), .type = i == 2 ? DT_REG : DT_DIR };
        size_t n = FUSE_DIRENT_SIZE(&d);
        if (n > capacity - used) break;
        memset(v->buffer + used, 0, n);
        memcpy(v->buffer + used, &d, FUSE_NAME_OFFSET);
        memcpy(v->buffer + used + FUSE_NAME_OFFSET, names[i], d.namelen);
        used += n;
    }
    return used;
}

static int negotiate(struct ajiu_review_view *v, uint64_t unique, const unsigned char *body, size_t n)
{
    struct fuse_init_in in = {0};
    struct fuse_init_out out = { .major = 7, .minor = PROFILE_MINOR };
    if (v->initialized || n < 8) return answer(v, unique, EPROTO, NULL, 0);
    memcpy(&in, body, n < sizeof(in) ? n : sizeof(in));
    if (in.major > out.major) return answer(v, unique, 0, &out, FUSE_COMPAT_INIT_OUT_SIZE);
    if (in.major != out.major || in.minor < out.minor || (n != 16 && n != 64))
        return answer(v, unique, EPROTO, NULL, 0);
    out.flags = in.flags & (FUSE_BIG_WRITES | FUSE_ATOMIC_O_TRUNC);
    v->atomic_trunc = (out.flags & FUSE_ATOMIC_O_TRUNC) != 0;
    out.max_write = AJIU_WRITE_MAX_SIZE;
    out.time_gran = 1;
    v->initialized = 1;
    return answer(v, unique, 0, &out, sizeof(out));
}

#define REJECT(error) answer(v, h.unique, (error), NULL, 0)
#define DECODE(type, var) \
    struct type var; \
    if (n != sizeof(var)) return REJECT(EINVAL); \
    memcpy(&var, body, sizeof(var))

int ajiu_review_view_request(struct ajiu_review_view *v, const void *message, size_t length, int64_t now_ms)
{
    if (v && v->directory) return ajiu_host_view_request(v->directory, message, length, now_ms);
    if (ajiu_review_view_tick(v, now_ms) < 0) return -1;
    struct fuse_in_header h;
    if (!message || length < sizeof(h)) { invalidate(v); return fail(EPROTO); }
    memcpy(&h, message, sizeof(h));
    const unsigned char *body = (const unsigned char *)message + sizeof(h);
    size_t n = length - sizeof(h);
    /* Last four bytes were padding at 7.23. No header extensions were negotiated. */
    uint32_t extensions;
    memcpy(&extensions, body - sizeof(extensions), sizeof(extensions));
    if (h.len != length || extensions) { invalidate(v); return fail(EPROTO); }
    /* Nothing to unpin. No-reply messages need not carry a usable reply ID. */
    if (h.opcode == FUSE_FORGET || h.opcode == FUSE_BATCH_FORGET || h.opcode == FUSE_NOTIFY_REPLY) return 0;
    if (!h.unique || h.unique == v->wait.unique) { invalidate(v); return fail(EPROTO); }
    if (h.opcode == FUSE_INIT) return negotiate(v, h.unique, body, n);
    if (!v->initialized) return REJECT(EPROTO);
    struct statx file;
    if ((h.nodeid == FILE_NODE || h.opcode == FUSE_LOOKUP || h.opcode == FUSE_READDIR) && bound_file(v, &file) < 0) {
        int error = errno;
        if (ajiu_review_view_revoke(v) < 0) return -1;
        return REJECT(error);
    }
    switch (h.opcode) {
    case FUSE_LOOKUP: {
        if (h.nodeid != FUSE_ROOT_ID) return REJECT(ENOTDIR);
        if (n != strlen(v->name) + 1 || memcmp(body, v->name, n)) return REJECT(ENOENT);
        struct fuse_entry_out out = { .nodeid = FILE_NODE, .generation = 1, .attr = attributes(v, FILE_NODE, &file) };
        return answer(v, h.unique, 0, &out, sizeof(out));
    }
    case FUSE_GETATTR: {
        DECODE(fuse_getattr_in, in);
        if (h.nodeid != FILE_NODE && h.nodeid != FUSE_ROOT_ID) return REJECT(ENOENT);
        if (in.getattr_flags & ~FUSE_GETATTR_FH) return REJECT(EOPNOTSUPP);
        if ((in.getattr_flags & FUSE_GETATTR_FH) && !find_handle(v, h.nodeid, in.fh)) return REJECT(EBADF);
        struct fuse_attr_out out = { .attr = attributes(v, h.nodeid, &file) };
        return answer(v, h.unique, 0, &out, sizeof(out));
    }
    case FUSE_ACCESS: {
        DECODE(fuse_access_in, in);
        if (h.nodeid != FILE_NODE && h.nodeid != FUSE_ROOT_ID) return REJECT(ENOENT);
        uint32_t mask = h.nodeid == FUSE_ROOT_ID ? R_OK | X_OK :
            ((v->rights & CAN_READ) ? R_OK : 0) | ((v->rights & CAN_WRITE) ? W_OK : 0);
        return REJECT((in.mask & ~mask) ? EACCES : 0);
    }
    case FUSE_OPEN: case FUSE_OPENDIR: {
        DECODE(fuse_open_in, in);
        if (h.nodeid != (h.opcode == FUSE_OPEN ? FILE_NODE : FUSE_ROOT_ID)) return REJECT(ENOENT);
        uint32_t open_flags;
        memcpy(&open_flags, body + sizeof(in.flags), sizeof(open_flags));
        if (open_flags) return REJECT(EOPNOTSUPP);
        return open_handle(v, h.unique, h.nodeid, in.flags);
    }
    case FUSE_READ: case FUSE_READDIR: {
        DECODE(fuse_read_in, in);
        int dir = h.opcode == FUSE_READDIR;
        struct handle *f = find_handle(v, h.nodeid, in.fh);
        if (h.nodeid != (dir ? FUSE_ROOT_ID : FILE_NODE) || !f) return REJECT(EBADF);
        if (!(f->rights & CAN_READ)) return REJECT(EACCES);
        if (in.size > sizeof(v->buffer) || in.offset > (uint64_t)INT64_MAX - in.size) return REJECT(EINVAL);
        if ((in.read_flags & ~FUSE_READ_LOCKOWNER) || !plain_flags(in.flags, dir)) return REJECT(EOPNOTSUPP);
        if (dir) return answer(v, h.unique, 0, v->buffer, directory(v, in.offset, in.size));
        ssize_t count = pread(v->fd, v->buffer, in.size, (off_t)in.offset);
        return count < 0 ? REJECT(errno) : answer(v, h.unique, 0, v->buffer, (size_t)count);
    }
    case FUSE_WRITE: {
        struct fuse_write_in in;
        if (n < sizeof(in)) return REJECT(EINVAL);
        memcpy(&in, body, sizeof(in));
        if (!in.size || in.size > AJIU_WRITE_MAX_SIZE || n - sizeof(in) != in.size) return REJECT(EINVAL);
        struct handle *f = find_handle(v, FILE_NODE, in.fh);
        if (h.nodeid != FILE_NODE || !f) return REJECT(EBADF);
        if (!(f->rights & CAN_WRITE)) return REJECT(EACCES);
        if ((in.write_flags & ~FUSE_WRITE_LOCKOWNER) || !plain_flags(in.flags, 0)) return REJECT(EOPNOTSUPP);
        struct waiting w = { .unique = h.unique, .fh = in.fh, .op = AJIU_REVIEW_PWRITE };
        return begin(v, w, in.offset, body + sizeof(in), in.size);
    }
    case FUSE_SETATTR: {
        DECODE(fuse_setattr_in, in);
        if (h.nodeid != FILE_NODE || !(in.valid & FATTR_SIZE) || (in.valid & ~(FATTR_SIZE | FATTR_FH | FATTR_LOCKOWNER)))
            return REJECT(EOPNOTSUPP);
        if (in.valid & FATTR_FH) {
            struct handle *f = find_handle(v, FILE_NODE, in.fh);
            if (!f) return REJECT(EBADF);
            if (!(f->rights & CAN_WRITE)) return REJECT(EACCES);
        } else if (in.fh) return REJECT(EINVAL);
        struct waiting w = { .unique = h.unique, .fh = in.fh, .op = AJIU_REVIEW_TRUNCATE };
        return begin(v, w, in.size, NULL, 0);
    }
    case FUSE_RELEASE: case FUSE_RELEASEDIR: {
        DECODE(fuse_release_in, in);
        struct handle *f = find_handle(v, h.nodeid, in.fh);
        if (h.nodeid != (h.opcode == FUSE_RELEASE ? FILE_NODE : FUSE_ROOT_ID) || !f) return REJECT(EBADF);
        f->id = 0;
        if (v->wait.id && v->wait.fh == in.fh && interrupt_wait(v) < 0) return -1;
        return REJECT(0);
    }
    case FUSE_FLUSH: {
        DECODE(fuse_flush_in, in);
        return REJECT(h.nodeid == FILE_NODE && find_handle(v, FILE_NODE, in.fh) ? 0 : EBADF);
    }
    case FUSE_INTERRUPT: {
        DECODE(fuse_interrupt_in, in);
        if (!v->wait.id || v->wait.unique != in.unique) return REJECT(EAGAIN);
        return interrupt_wait(v); /* Only the interrupted request gets a reply. */
    }
    case FUSE_DESTROY:
        if (ajiu_review_view_revoke(v) < 0) return -1;
        return REJECT(n ? EINVAL : 0);
    default: return REJECT(EOPNOTSUPP);
    }
}
