#define _GNU_SOURCE
#include "runtime_write_review.h"
#include "runtime_protocol.h"

#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <linux/magic.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#ifndef STATX_TYPE
#include <linux/stat.h>
#endif
#include <sys/statfs.h>
#include <sys/statvfs.h>
#include <sys/syscall.h>
#include <sys/xattr.h>
#include <unistd.h>

#define REVIEW_NAME_MAX 255U
#define REVIEW_WRITE_MAX 65536U
#define REVIEW_WAIT_MAX_MS 120000
#define ANCHOR_FLAGS (O_PATH | O_NOFOLLOW | O_CLOEXEC)

struct ajiu_pending_write {
    int parent, anchor;
    struct statx directory, original;
    enum ajiu_review_op op;
    int64_t offset, requested_ms, deadline_ms;
    size_t length;
    char name[REVIEW_NAME_MAX + 1];
    unsigned char bytes[];
};

static int fail(int error) { errno = error; return -1; }

static void release(struct ajiu_pending_write *p)
{
    if (!p) return;
    if (p->parent >= 0) close(p->parent);
    if (p->anchor >= 0) close(p->anchor);
    free(p);
}

static int report_and_release(struct ajiu_pending_write *p, int error)
{
    release(p);
    return fail(error);
}

static int component(const char *name)
{
    if (!name) return 0;
    size_t n = strnlen(name, REVIEW_NAME_MAX + 1);
    return ajiu_validate_write_component((const unsigned char *)name, n) == 0;
}

static int snapshot(int fd, struct statx *s)
{
    unsigned int required = STATX_TYPE | STATX_MODE | STATX_NLINK | STATX_UID | STATX_GID |
        STATX_INO | STATX_SIZE | STATX_MTIME | STATX_CTIME | STATX_MNT_ID;
    if (syscall(SYS_statx, fd, "", AT_EMPTY_PATH | AT_SYMLINK_NOFOLLOW, required, s) < 0) return -1;
    return (s->stx_mask & required) == required ? 0 : fail(EOPNOTSUPP);
}

static int same_time(struct statx_timestamp a, struct statx_timestamp b)
{
    return a.tv_sec == b.tv_sec && a.tv_nsec == b.tv_nsec;
}

static int unchanged(const struct statx *a, const struct statx *b)
{
    return a->stx_mnt_id == b->stx_mnt_id && a->stx_dev_major == b->stx_dev_major &&
        a->stx_dev_minor == b->stx_dev_minor && a->stx_ino == b->stx_ino && a->stx_mode == b->stx_mode &&
        a->stx_nlink == b->stx_nlink && a->stx_uid == b->stx_uid && a->stx_gid == b->stx_gid &&
        a->stx_size == b->stx_size && same_time(a->stx_mtime, b->stx_mtime) && same_time(a->stx_ctime, b->stx_ctime);
}

/* Proc/sysfs control files may report S_IFREG; they do not have ordinary file write semantics. */
static int storage(int fd)
{
    struct statfs fs;
    if (fstatfs(fd, &fs) < 0) return -1;
    if (fs.f_flags & ST_RDONLY) return fail(EROFS);
    switch ((unsigned long)fs.f_type) {
    case EXT4_SUPER_MAGIC: case F2FS_SUPER_MAGIC: case TMPFS_MAGIC:
    case BTRFS_SUPER_MAGIC: case XFS_SUPER_MAGIC: case OVERLAYFS_SUPER_MAGIC: return 0;
    default: return fail(EOPNOTSUPP);
    }
}

static int live_name(const struct ajiu_pending_write *p)
{
    struct statx parent, current;
    if (snapshot(p->parent, &parent) < 0) return -1;
    if (!unchanged(&parent, &p->directory)) return fail(ESTALE);
    int fd = openat(p->parent, p->name, ANCHOR_FLAGS);
    if (fd < 0) return errno == ENOENT ? fail(ESTALE) : -1;
    int rc = snapshot(fd, &current), saved = errno;
    close(fd);
    if (rc < 0) return fail(saved);
    return unchanged(&p->original, &current) ? 0 : fail(ESTALE);
}

static int writable_description(int fd)
{
    int flags = fcntl(fd, F_GETFL);
    if (flags < 0) return -1;
    int access = flags & O_ACCMODE;
    if ((access != O_WRONLY && access != O_RDWR) || (flags & (O_PATH | O_APPEND | O_DIRECT))) return fail(EACCES);
    ssize_t capability = fgetxattr(fd, "security.capability", NULL, 0);
    if (capability >= 0) return fail(EOPNOTSUPP);
    if (errno != ENODATA && errno != ENOTSUP) return -1;
    return 0;
}

void ajiu_review_init(struct ajiu_review_gate *g)
{
    *g = (struct ajiu_review_gate){0};
}

int ajiu_review_begin_fd(struct ajiu_review_gate *g, int parentfd, const char *name, int authorized_fd,
                         enum ajiu_review_op op, int64_t offset, const void *bytes, size_t length,
                         int64_t now_ms, int64_t deadline_ms, uint64_t *id)
{
    if (g->revoked) return fail(ECANCELED);
    if (g->pending) return fail(EBUSY);
    if (parentfd < 0 || !id || !component(name) || offset < 0 || now_ms < 0 || deadline_ms <= now_ms ||
        deadline_ms - now_ms > REVIEW_WAIT_MAX_MS || length > REVIEW_WRITE_MAX ||
        offset > INT64_MAX - (int64_t)length ||
        !(op == AJIU_REVIEW_PWRITE ? bytes && length : op == AJIU_REVIEW_TRUNCATE && !bytes && !length))
        return fail(EINVAL);
    if (g->last_id >= INT64_MAX) return fail(EOVERFLOW);
    struct ajiu_pending_write *p = calloc(1, sizeof(*p) + length);
    if (!p) return -1;
    p->anchor = -1;
    p->parent = fcntl(parentfd, F_DUPFD_CLOEXEC, 3);
    if (p->parent < 0 || snapshot(p->parent, &p->directory) < 0 || storage(p->parent) < 0)
        return report_and_release(p, errno);
    if (!S_ISDIR(p->directory.stx_mode) || (p->directory.stx_mode & (S_IWGRP | S_IWOTH)))
        return report_and_release(p, EPERM);
    p->anchor = fcntl(authorized_fd, F_DUPFD_CLOEXEC, 3);
    if (p->anchor < 0 || writable_description(p->anchor) < 0 || snapshot(p->anchor, &p->original) < 0)
        return report_and_release(p, errno);
    if (!S_ISREG(p->original.stx_mode) || p->original.stx_nlink != 1 ||
        (p->original.stx_mode & (S_ISUID | S_ISGID)) || p->original.stx_mnt_id != p->directory.stx_mnt_id)
        return report_and_release(p, EPERM);
    memcpy(p->name, name, strlen(name) + 1);
    if (live_name(p) < 0) return report_and_release(p, errno);
    p->op = op; p->offset = offset; p->length = length;
    p->requested_ms = now_ms; p->deadline_ms = deadline_ms;
    if (length) memcpy(p->bytes, bytes, length);
    g->pending = p;
    *id = ++g->last_id;
    return 0;
}

int ajiu_review_expire(struct ajiu_review_gate *g, int64_t now_ms)
{
    struct ajiu_pending_write *p = g->pending;
    if (g->revoked) return fail(ECANCELED);
    if (!p || (now_ms >= p->requested_ms && now_ms < p->deadline_ms)) return 0;
    g->pending = NULL;
    return report_and_release(p, ETIMEDOUT);
}

int ajiu_review_decide(struct ajiu_review_gate *g, uint64_t id, int allow_once, int64_t now_ms)
{
    if (ajiu_review_expire(g, now_ms) < 0) return -1;
    struct ajiu_pending_write *p = g->pending;
    if (!p || !id || id != g->last_id) return fail(ESTALE);
    g->pending = NULL;
    if (allow_once != 1) return report_and_release(p, allow_once == 0 ? EACCES : EPROTO);
    if (writable_description(p->anchor) < 0 || live_name(p) < 0) return report_and_release(p, errno);
    /* One decision authorizes one syscall on the original description, including a possible short write. */
    int rc = p->op == AJIU_REVIEW_PWRITE ? (int)pwrite(p->anchor, p->bytes, p->length, p->offset) :
        ftruncate(p->anchor, p->offset);
    int saved = errno;
    release(p);
    if (rc < 0) return fail(saved);
    return rc;
}

void ajiu_review_revoke(struct ajiu_review_gate *g)
{
    g->revoked = 1;
    release(g->pending);
    g->pending = NULL;
}
