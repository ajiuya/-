#define _GNU_SOURCE
#define _FILE_OFFSET_BITS 64
#include "runtime_host_view.h"
#include "runtime_write_review.h"

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/magic.h>
#include <linux/openat2.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#ifndef STATX_TYPE
#include <linux/stat.h>
#endif
#include <sys/statfs.h>
#include <sys/statvfs.h>
#include <sys/syscall.h>
#include <unistd.h>

#ifndef EROFS_SUPER_MAGIC_V1
#define EROFS_SUPER_MAGIC_V1 0xE0F5E1E2U
#endif

#if O_LARGEFILE == 0 && defined(__aarch64__)
#define HOST_LARGEFILE 0400000U
#elif O_LARGEFILE == 0 && defined(__x86_64__)
#define HOST_LARGEFILE 0100000U
#else
#define HOST_LARGEFILE O_LARGEFILE
#endif

#define HOST_RESOLVE (RESOLVE_BENEATH | RESOLVE_NO_SYMLINKS | RESOLVE_NO_MAGICLINKS)
#define HOST_ANCHOR (O_PATH | O_NOFOLLOW | O_CLOEXEC)
#define HOST_MOUNT "/run/ajiu-host"
enum { HOST_MINOR = 23, HOST_READ = 1, HOST_WRITE = 2 };

struct host_node {
    uint64_t id, lookups;
    struct host_node *parent;
    struct statx identity;
    unsigned int children, opens;
    int fd, virtual_node;
    char name[AJIU_WRITE_COMPONENT_MAX_BYTES + 1];
};
struct host_handle {
    uint64_t id;
    struct host_node *node;
    int fd, rights;
};
struct host_wait {
    uint64_t id, unique, fh, eof;
    int64_t deadline;
    enum ajiu_review_op op;
    struct host_node *node;
    struct host_handle *open_slot;
    int open_fd, open_rights, append;
};
struct ajiu_host_view {
    struct host_node nodes[AJIU_HOST_VIEW_NODE_LIMIT];
    struct host_handle handles[AJIU_HOST_VIEW_HANDLE_LIMIT];
    struct host_wait wait;
    struct ajiu_review_gate gate;
    struct ajiu_review_view_io io;
    uint64_t last_node, last_handle;
    int initialized, atomic_trunc, revoked;
    int64_t clock, timeout;
    unsigned char buffer[AJIU_WRITE_MAX_SIZE];
};

static const char *const system_trees[] = {
    "system", "system_ext", "vendor", "product", "odm", "oem", "apex", "metadata", "persist", "data"
};
static const char *const data_trees[] = { "system", "misc", "property" };

static int fail(int error) { errno = error; return -1; }

static int component(const char *s, size_t n)
{
    return ajiu_validate_write_component((const unsigned char *)s, n) == 0;
}

static int inspect(int fd, struct statx *s)
{
    unsigned int mask = STATX_TYPE | STATX_MODE | STATX_NLINK | STATX_UID | STATX_GID |
        STATX_INO | STATX_SIZE | STATX_BLOCKS | STATX_ATIME | STATX_MTIME | STATX_CTIME | STATX_MNT_ID;
    if (syscall(SYS_statx, fd, "", AT_EMPTY_PATH | AT_SYMLINK_NOFOLLOW | AT_NO_AUTOMOUNT, mask, s) < 0) return -1;
    /* EROFS may omit access time even when identity and mutation timestamps are available. */
    unsigned int required = mask & ~STATX_ATIME;
    return (s->stx_mask & required) == required ? 0 : fail(EOPNOTSUPP);
}

static int same(const struct statx *a, const struct statx *b)
{
    return a->stx_ino == b->stx_ino && a->stx_mnt_id == b->stx_mnt_id &&
        a->stx_dev_major == b->stx_dev_major && a->stx_dev_minor == b->stx_dev_minor &&
        (a->stx_mode & S_IFMT) == (b->stx_mode & S_IFMT);
}

static int storage(int fd, int writing)
{
    struct statfs fs;
    if (fstatfs(fd, &fs) < 0) return -1;
    switch ((unsigned long)fs.f_type) {
    case EXT4_SUPER_MAGIC: case F2FS_SUPER_MAGIC: case TMPFS_MAGIC:
    case BTRFS_SUPER_MAGIC: case XFS_SUPER_MAGIC: case OVERLAYFS_SUPER_MAGIC: break;
    case EROFS_SUPER_MAGIC_V1: case SQUASHFS_MAGIC: return writing ? fail(EROFS) : 0;
    default: return fail(EOPNOTSUPP);
    }
    return writing && (fs.f_flags & ST_RDONLY) ? fail(EROFS) : 0;
}

static int regular(const struct statx *s)
{
    return S_ISREG(s->stx_mode) && s->stx_nlink == 1 && !(s->stx_mode & (S_ISUID | S_ISGID));
}

static int open_beneath(int parent, const char *name, int flags)
{
    struct open_how how = { .flags = (uint64_t)(unsigned int)flags, .resolve = HOST_RESOLVE };
    return (int)syscall(SYS_openat2, parent, name, &how, sizeof(how));
}

static int listed(const char *name, const char *const *names, size_t count)
{
    for (size_t i = 0; i < count; ++i) if (!strcmp(name, names[i])) return 1;
    return 0;
}

static int below(const char *path, const char *base)
{
    size_t n = strlen(base);
    return !strncmp(path, base, n) && (!path[n] || path[n] == '/');
}

static int allowed_path(const char *path)
{
    static const char *const private_trees[] = {
        "/data/misc/keystore", "/data/misc/vold", "/data/misc/gatekeeper",
        "/data/misc/credstore", "/data/misc/keychain"
    };
    static const char *const private_files[] = {
        "/data/system/locksettings.db", "/data/system/locksettings.db-wal", "/data/system/locksettings.db-shm",
        "/data/system/password.key", "/data/system/gesture.key",
        "/data/system/gatekeeper.password.key", "/data/system/gatekeeper.pattern.key"
    };
    if (!strcmp(path, "/") || !strcmp(path, "/data")) return 1;
    if (below(path, "/data")) {
        if (!(below(path, "/data/system") || below(path, "/data/misc") || below(path, "/data/property"))) return 0;
        for (size_t i = 0; i < sizeof(private_trees) / sizeof(*private_trees); ++i)
            if (below(path, private_trees[i])) return 0;
        return !listed(path, private_files, sizeof(private_files) / sizeof(*private_files));
    }
    for (size_t i = 0; i < sizeof(system_trees) / sizeof(*system_trees); ++i) {
        size_t n = strlen(system_trees[i]);
        if (path[0] == '/' && !strncmp(path + 1, system_trees[i], n) && (!path[n + 1] || path[n + 1] == '/')) return 1;
    }
    return 0;
}

static int permitted(const struct host_node *parent, const char *name)
{
    if (parent->id == FUSE_ROOT_ID)
        return listed(name, system_trees, sizeof(system_trees) / sizeof(*system_trees));
    if (parent->virtual_node)
        return listed(name, data_trees, sizeof(data_trees) / sizeof(*data_trees));
    return 1;
}

static int node_path(const struct host_node *node, char path[AJIU_WRITE_PATH_MAX_BYTES + 1])
{
    const struct host_node *chain[AJIU_HOST_VIEW_NODE_LIMIT];
    size_t depth = 0, used = 0;
    for (const struct host_node *p = node; p && p->parent; p = p->parent) {
        if (depth == AJIU_HOST_VIEW_NODE_LIMIT) return fail(ELOOP);
        chain[depth++] = p;
    }
    while (depth) {
        const char *name = chain[--depth]->name;
        size_t n = strlen(name);
        if (n + 1 > AJIU_WRITE_PATH_MAX_BYTES - used) return fail(ENAMETOOLONG);
        path[used++] = '/'; memcpy(path + used, name, n); used += n;
    }
    if (!used) path[used++] = '/';
    path[used] = 0;
    return 0;
}

static struct host_node *find_node(struct ajiu_host_view *v, uint64_t id)
{
    for (size_t i = 0; id && i < AJIU_HOST_VIEW_NODE_LIMIT; ++i)
        if (v->nodes[i].id == id) return &v->nodes[i];
    return NULL;
}

static void collect(struct ajiu_host_view *v, struct host_node *node)
{
    while (node && node->parent && !node->lookups && !node->children && !node->opens && node != v->wait.node) {
        struct host_node *parent = node->parent;
        close(node->fd); *node = (struct host_node){0};
        --parent->children; node = parent;
    }
}

static void clear_wait(struct ajiu_host_view *v)
{
    struct host_wait w = v->wait;
    v->wait = (struct host_wait){ .open_fd = -1 };
    if (w.open_fd >= 0 && w.open_slot) close(w.open_fd);
    collect(v, w.node);
}

static void invalidate(struct ajiu_host_view *v)
{
    if (v->revoked) return;
    v->revoked = 1;
    ajiu_review_revoke(&v->gate);
    clear_wait(v);
    for (size_t i = 0; i < AJIU_HOST_VIEW_HANDLE_LIMIT; ++i) {
        if (v->handles[i].id && v->handles[i].fd >= 0) close(v->handles[i].fd);
        v->handles[i] = (struct host_handle){0};
    }
    for (size_t i = 0; i < AJIU_HOST_VIEW_NODE_LIMIT; ++i) {
        if (v->nodes[i].id) close(v->nodes[i].fd);
        v->nodes[i] = (struct host_node){0};
    }
}

static int answer(struct ajiu_host_view *v, uint64_t unique, int error, const void *body, size_t n)
{
    struct fuse_out_header h = { .len = (uint32_t)(sizeof(h) + n), .unique = unique, .error = -error };
    if (!v->io.reply(v->io.context, &h, body, n)) return 0;
    invalidate(v); return fail(EPIPE);
}

int ajiu_host_view_revoke(struct ajiu_host_view *v)
{
    if (!v) return fail(EINVAL);
    uint64_t unique = v->wait.unique;
    invalidate(v);
    return unique ? answer(v, unique, ECANCELED, NULL, 0) : 0;
}

void ajiu_host_view_destroy(struct ajiu_host_view *v)
{
    if (v) { invalidate(v); free(v); }
}

/* Resolve each edge again: a pinned descendant FD alone survives ancestor moves. */
static int bound(struct ajiu_host_view *v, struct host_node *node, struct statx *result)
{
    char path[AJIU_WRITE_PATH_MAX_BYTES + 1];
    if (node_path(node, path) < 0) return -1;
    if (!allowed_path(path)) return fail(EACCES);
    struct host_node *chain[AJIU_HOST_VIEW_NODE_LIMIT];
    size_t depth = 0;
    for (struct host_node *p = node; p; p = p->parent) {
        if (depth == AJIU_HOST_VIEW_NODE_LIMIT) return fail(ELOOP);
        chain[depth++] = p;
    }
    if (!depth || chain[depth - 1] != &v->nodes[0]) return fail(ESTALE);
    struct statx current;
    while (depth) {
        struct host_node *p = chain[--depth];
        if (inspect(p->fd, &current) < 0) return -1;
        if (!same(&current, &p->identity)) return fail(ESTALE);
        if (p->parent) {
            if (!permitted(p->parent, p->name)) return fail(EACCES);
            int fd = open_beneath(p->parent->fd, p->name, HOST_ANCHOR);
            if (fd < 0) return errno == ENOENT || errno == ELOOP || errno == ENOTDIR ? fail(ESTALE) : -1;
            struct statx named;
            int rc = inspect(fd, &named), saved = errno;
            close(fd);
            if (rc < 0) return fail(saved);
            if (!same(&named, &current)) return fail(ESTALE);
        }
        if (!(S_ISDIR(current.stx_mode) || S_ISLNK(current.stx_mode) || regular(&current))) return fail(EOPNOTSUPP);
        if (p->parent && !p->virtual_node && storage(p->fd, 0) < 0) return -1;
    }
    *result = current;
    return 0;
}

static int checked(struct ajiu_host_view *v, struct host_node *node, struct statx *result)
{
    if (bound(v, node, result) == 0) return 0;
    int error = errno;
    if (ajiu_host_view_revoke(v) < 0) return -1;
    return fail(error);
}

struct ajiu_host_view *ajiu_host_view_create(int host_root_fd, int64_t timeout_ms,
        const struct ajiu_review_view_io *io)
{
    if (!io || !io->reply || !io->review || timeout_ms <= 0 || timeout_ms > 120000) { errno = EINVAL; return NULL; }
    struct ajiu_host_view *v = calloc(1, sizeof(*v));
    if (!v) return NULL;
    v->io = *io; v->timeout = timeout_ms; v->wait.open_fd = -1;
    ajiu_review_init(&v->gate);
    struct host_node *root = &v->nodes[0];
    root->fd = fcntl(host_root_fd, F_DUPFD_CLOEXEC, 3);
    if (root->fd < 0) goto bad;
    root->id = v->last_node = FUSE_ROOT_ID;
    if (inspect(root->fd, &root->identity) < 0) goto bad;
    if (!S_ISDIR(root->identity.stx_mode)) { errno = ENOTDIR; goto bad; }
    int probe = open_beneath(root->fd, ".", HOST_ANCHOR | O_DIRECTORY);
    if (probe < 0) goto bad;
    struct statx named;
    int rc = inspect(probe, &named), saved = errno;
    close(probe);
    if (rc < 0) { errno = saved; goto bad; }
    if (!same(&named, &root->identity)) { errno = ESTALE; goto bad; }
    return v;
bad: {
        int saved_error = errno; invalidate(v); free(v); errno = saved_error; return NULL;
    }
}

uint64_t ajiu_host_view_pending(const struct ajiu_host_view *v, int64_t *deadline_ms)
{
    if (deadline_ms) *deadline_ms = v ? v->wait.deadline : 0;
    return v ? v->wait.id : 0;
}

int ajiu_host_view_tick(struct ajiu_host_view *v, int64_t now_ms)
{
    if (!v) return fail(EINVAL);
    if (v->revoked) return fail(ECANCELED);
    if (now_ms < v->clock) {
        if (ajiu_host_view_revoke(v) < 0) return -1;
        return fail(EINVAL);
    }
    v->clock = now_ms;
    if (ajiu_review_expire(&v->gate, now_ms) == 0) return 0;
    int error = errno;
    uint64_t unique = v->wait.unique;
    clear_wait(v);
    return answer(v, unique, error, NULL, 0);
}

static struct fuse_attr attributes(const struct host_node *node, const struct statx *s)
{
    struct fuse_attr attr = { .ino = node->id, .blksize = s->stx_blksize, .nlink = s->stx_nlink,
        .uid = s->stx_uid, .gid = s->stx_gid, .size = s->stx_size, .blocks = s->stx_blocks,
        .atime = (uint64_t)s->stx_atime.tv_sec, .atimensec = s->stx_atime.tv_nsec,
        .mtime = (uint64_t)s->stx_mtime.tv_sec, .mtimensec = s->stx_mtime.tv_nsec,
        .ctime = (uint64_t)s->stx_ctime.tv_sec, .ctimensec = s->stx_ctime.tv_nsec };
    attr.mode = s->stx_mode;
    if (node->id == FUSE_ROOT_ID || node->virtual_node) {
        attr = (struct fuse_attr){ .ino = node->id, .mode = S_IFDIR | 0555, .nlink = 2, .blksize = 4096 };
    } else if (S_ISDIR(attr.mode)) attr.mode &= ~0222U;
    return attr;
}

static int lookup(struct ajiu_host_view *v, uint64_t unique, struct host_node *parent, const char *name)
{
    if (!permitted(parent, name)) return answer(v, unique, ENOENT, NULL, 0);
    char path[AJIU_WRITE_PATH_MAX_BYTES + 1];
    if (node_path(parent, path) < 0) return answer(v, unique, errno, NULL, 0);
    size_t prefix = parent->id == FUSE_ROOT_ID ? 0 : strlen(path);
    if (prefix + 1 + strlen(name) > AJIU_WRITE_PATH_MAX_BYTES) return answer(v, unique, ENAMETOOLONG, NULL, 0);
    path[prefix] = '/'; memcpy(path + prefix + 1, name, strlen(name) + 1);
    if (!allowed_path(path)) return answer(v, unique, ENOENT, NULL, 0);
    int fd = open_beneath(parent->fd, name, HOST_ANCHOR);
    if (fd < 0) return answer(v, unique, errno, NULL, 0);
    struct statx s, ignored;
    int error = 0, virtual_node = parent->id == FUSE_ROOT_ID && !strcmp(name, "data");
    if (inspect(fd, &s) < 0 || (!virtual_node && storage(fd, 0) < 0)) error = errno;
    else if (!(S_ISDIR(s.stx_mode) || S_ISLNK(s.stx_mode) || regular(&s))) error = EOPNOTSUPP;
    else if (parent->id == FUSE_ROOT_ID && !strcmp(name, "data") && !S_ISDIR(s.stx_mode)) error = EOPNOTSUPP;
    if (error) { close(fd); return answer(v, unique, error, NULL, 0); }
    struct host_node *slot = NULL;
    for (size_t i = 1; i < AJIU_HOST_VIEW_NODE_LIMIT; ++i) {
        struct host_node *node = &v->nodes[i];
        if (node->id && node->parent == parent && !strcmp(node->name, name)) {
            close(fd);
            if (!same(&node->identity, &s)) {
                if (ajiu_host_view_revoke(v) < 0) return -1;
                return answer(v, unique, ESTALE, NULL, 0);
            }
            if (checked(v, node, &ignored) < 0) return errno == EPIPE ? -1 : answer(v, unique, errno, NULL, 0);
            if (node->lookups == UINT64_MAX) return answer(v, unique, EOVERFLOW, NULL, 0);
            ++node->lookups;
            struct fuse_entry_out out = { .nodeid = node->id, .generation = 1, .attr = attributes(node, &s) };
            return answer(v, unique, 0, &out, sizeof(out));
        }
        if (!node->id && !slot) slot = node;
    }
    if (!slot || v->last_node == UINT64_MAX) {
        close(fd); return answer(v, unique, slot ? EOVERFLOW : ENFILE, NULL, 0);
    }
    *slot = (struct host_node){ .id = ++v->last_node, .lookups = 1, .parent = parent, .fd = fd, .identity = s,
        .virtual_node = virtual_node };
    memcpy(slot->name, name, strlen(name) + 1); ++parent->children;
    if (checked(v, slot, &ignored) < 0) return v->revoked && errno == EPIPE ? -1 : answer(v, unique, errno, NULL, 0);
    struct fuse_entry_out out = { .nodeid = slot->id, .generation = 1, .attr = attributes(slot, &s) };
    return answer(v, unique, 0, &out, sizeof(out));
}

static int access_mode(uint32_t flags)
{
    switch (flags & O_ACCMODE) {
    case O_RDONLY: return HOST_READ;
    case O_WRONLY: return HOST_WRITE;
    case O_RDWR: return HOST_READ | HOST_WRITE;
    default: return 0;
    }
}

static int plain_flags(uint32_t flags, int directory)
{
    uint32_t mask = O_ACCMODE | HOST_LARGEFILE | O_CLOEXEC | O_NONBLOCK | O_NOFOLLOW |
        (directory ? O_DIRECTORY : O_APPEND);
    return !(flags & ~mask) && access_mode(flags);
}

static struct host_handle *find_handle(struct ajiu_host_view *v, struct host_node *node, uint64_t id)
{
    for (size_t i = 0; id && i < AJIU_HOST_VIEW_HANDLE_LIMIT; ++i)
        if (v->handles[i].id == id && v->handles[i].node == node) return &v->handles[i];
    return NULL;
}

static int publish_open(struct ajiu_host_view *v, uint64_t unique, struct host_node *node,
        struct host_handle *slot, uint64_t id, int fd, int rights)
{
    *slot = (struct host_handle){ .id = id, .node = node, .fd = fd, .rights = rights };
    ++node->opens;
    struct fuse_open_out out = { .fh = id, .open_flags = S_ISREG(node->identity.stx_mode) ? FOPEN_DIRECT_IO : 0 };
    return answer(v, unique, 0, &out, sizeof(out));
}

static int begin(struct ajiu_host_view *v, struct host_wait w, int fd, uint64_t offset,
        const void *bytes, uint32_t size)
{
    if (v->wait.id) { if (w.open_slot) close(fd); return answer(v, w.unique, EBUSY, NULL, 0); }
    struct statx s;
    if (checked(v, w.node, &s) < 0) {
        int error = errno; if (w.open_slot) close(fd);
        return error == EPIPE ? -1 : answer(v, w.unique, error, NULL, 0);
    }
    int error = 0;
    struct statx opened;
    if (inspect(fd, &opened) < 0 || storage(fd, 1) < 0) error = errno;
    else if (!same(&s, &opened) || !regular(&s)) error = ESTALE;
    if (error) { if (w.open_slot) close(fd); return answer(v, w.unique, error, NULL, 0); }
    if (w.append && w.op == AJIU_REVIEW_PWRITE) offset = w.eof = s.stx_size;
    if (offset > (uint64_t)INT64_MAX - size || v->clock > INT64_MAX - v->timeout) {
        if (w.open_slot) close(fd);
        return answer(v, w.unique, EOVERFLOW, NULL, 0);
    }
    char path[AJIU_WRITE_PATH_MAX_BYTES + 1];
    if (node_path(w.node, path) < 0) { if (w.open_slot) close(fd); return answer(v, w.unique, errno, NULL, 0); }
    w.deadline = v->clock + v->timeout;
    if (ajiu_review_begin_fd(&v->gate, w.node->parent->fd, w.node->name, fd, w.op,
            (int64_t)offset, bytes, size, v->clock, w.deadline, &w.id) < 0) {
        int saved = errno; if (w.open_slot) close(fd); return answer(v, w.unique, saved, NULL, 0);
    }
    w.open_fd = w.open_slot ? fd : -1;
    v->wait = w;
    struct ajiu_write_review review = { .id = w.id,
        .op = w.op == AJIU_REVIEW_PWRITE ? AJIU_WRITE_PWRITE : AJIU_WRITE_TRUNCATE,
        .offset = offset, .size = size, .path = (const unsigned char *)path, .path_length = strlen(path) };
    if (v->io.review(v->io.context, &review, w.deadline) == 0) return 0;
    (void)ajiu_host_view_revoke(v); return fail(EPIPE);
}

static int open_handle(struct ajiu_host_view *v, uint64_t unique, struct host_node *node, uint32_t flags, int dir)
{
    int rights = access_mode(flags), trunc = (flags & O_TRUNC) != 0;
    if (!plain_flags(dir ? flags : flags & ~(O_CREAT | O_TRUNC), dir) || (trunc && !v->atomic_trunc))
        return answer(v, unique, EOPNOTSUPP, NULL, 0);
    if ((dir && rights != HOST_READ) || (trunc && !(rights & HOST_WRITE))) return answer(v, unique, EACCES, NULL, 0);
    if (trunc && v->wait.id) return answer(v, unique, EBUSY, NULL, 0);
    struct host_handle *slot = NULL;
    for (size_t i = 0; i < AJIU_HOST_VIEW_HANDLE_LIMIT; ++i)
        if (!v->handles[i].id && &v->handles[i] != v->wait.open_slot) { slot = &v->handles[i]; break; }
    if (!slot || v->last_handle == UINT64_MAX) return answer(v, unique, slot ? EOVERFLOW : EMFILE, NULL, 0);
    int fd = -1;
    if (!(node->id == FUSE_ROOT_ID || node->virtual_node)) {
        if (storage(node->fd, (rights & HOST_WRITE) != 0) < 0) return answer(v, unique, errno, NULL, 0);
        fd = open_beneath(node->parent->fd, node->name, O_NOFOLLOW | O_CLOEXEC | O_NONBLOCK |
            (dir ? O_RDONLY | O_DIRECTORY : rights == HOST_READ ? O_RDONLY : rights == HOST_WRITE ? O_WRONLY : O_RDWR));
        if (fd < 0) return answer(v, unique, errno, NULL, 0);
        struct statx s;
        int error = 0;
        if (inspect(fd, &s) < 0 || storage(fd, (rights & HOST_WRITE) != 0) < 0) error = errno;
        else if (!same(&s, &node->identity)) error = ESTALE;
        if (error) { close(fd); return answer(v, unique, error, NULL, 0); }
        if ((!dir && !regular(&s)) || (dir && !S_ISDIR(s.stx_mode))) {
            close(fd); return answer(v, unique, EOPNOTSUPP, NULL, 0);
        }
        struct statx ignored;
        if (checked(v, node, &ignored) < 0) {
            int error = errno; close(fd); return error == EPIPE ? -1 : answer(v, unique, error, NULL, 0);
        }
    }
    uint64_t id = ++v->last_handle;
    if (trunc) {
        struct host_wait w = { .unique = unique, .node = node, .fh = id, .op = AJIU_REVIEW_TRUNCATE,
            .open_slot = slot, .open_fd = -1, .open_rights = rights };
        return begin(v, w, fd, 0, NULL, 0);
    }
    return publish_open(v, unique, node, slot, id, fd, rights);
}

int ajiu_host_view_decide(struct ajiu_host_view *v, uint64_t id, int allow_once, int64_t now_ms)
{
    if (ajiu_host_view_tick(v, now_ms) < 0) return -1;
    struct host_wait w = v->wait;
    if (!id || id != w.id) return fail(ESTALE);
    if (allow_once == 1) {
        struct statx s;
        if (bound(v, w.node, &s) < 0 || (w.append && w.op == AJIU_REVIEW_PWRITE && s.stx_size != w.eof)) {
            int error = errno;
            if (w.append && w.op == AJIU_REVIEW_PWRITE) error = ESTALE;
            invalidate(v); return answer(v, w.unique, error, NULL, 0);
        }
        if (storage(w.node->fd, 1) < 0) {
            int error = errno;
            (void)ajiu_review_decide(&v->gate, w.id, 0, now_ms);
            clear_wait(v); return answer(v, w.unique, error, NULL, 0);
        }
    }
    int rc = ajiu_review_decide(&v->gate, id, allow_once, now_ms);
    if (rc < 0) {
        int error = errno;
        clear_wait(v);
        if (error == ESTALE) invalidate(v);
        return answer(v, w.unique, error, NULL, 0);
    }
    if (w.op == AJIU_REVIEW_PWRITE) {
        clear_wait(v);
        struct fuse_write_out out = { .size = (uint32_t)rc };
        return answer(v, w.unique, 0, &out, sizeof(out));
    }
    struct statx s;
    if (bound(v, w.node, &s) < 0) { int error = errno; invalidate(v); return answer(v, w.unique, error, NULL, 0); }
    if (w.open_slot) {
        v->wait.open_fd = -1;
        int result = publish_open(v, w.unique, w.node, w.open_slot, w.fh, w.open_fd, w.open_rights);
        clear_wait(v); return result;
    }
    struct fuse_attr_out out = { .attr = attributes(w.node, &s) };
    clear_wait(v); return answer(v, w.unique, 0, &out, sizeof(out));
}

static int interrupt_wait(struct ajiu_host_view *v)
{
    uint64_t unique = v->wait.unique;
    (void)ajiu_review_decide(&v->gate, v->wait.id, 0, v->clock);
    clear_wait(v);
    return answer(v, unique, EINTR, NULL, 0);
}

static int dirent_add(struct ajiu_host_view *v, size_t *used, uint32_t capacity,
        const char *name, uint64_t ino, uint64_t offset, uint32_t type)
{
    struct fuse_dirent entry = { .ino = ino, .off = offset, .namelen = (uint32_t)strlen(name), .type = type };
    size_t n = FUSE_DIRENT_SIZE(&entry);
    if (n > capacity - *used) return 0;
    memset(v->buffer + *used, 0, n);
    memcpy(v->buffer + *used, &entry, FUSE_NAME_OFFSET);
    memcpy(v->buffer + *used + FUSE_NAME_OFFSET, name, entry.namelen);
    *used += n; return 1;
}

static int read_directory(struct ajiu_host_view *v, uint64_t unique, struct host_node *node,
        struct host_handle *handle, uint64_t offset, uint32_t capacity)
{
    size_t used = 0;
    if (node->id == FUSE_ROOT_ID || node->virtual_node) {
        const char *const *names = node->virtual_node ? data_trees : system_trees;
        size_t count = node->virtual_node ? sizeof(data_trees) / sizeof(*data_trees) : sizeof(system_trees) / sizeof(*system_trees);
        for (uint64_t i = offset; i < count + 2; ++i) {
            const char *name = i == 0 ? "." : i == 1 ? ".." : names[i - 2];
            uint64_t ino = i == 0 ? node->id : i == 1 ? (node->parent ? node->parent->id : node->id) : 0;
            if (!dirent_add(v, &used, capacity, name, ino, i + 1, DT_DIR)) break;
        }
        return answer(v, unique, 0, v->buffer, used);
    }
    if (offset > (uint64_t)INT64_MAX) return answer(v, unique, EINVAL, NULL, 0);
    char path[AJIU_WRITE_PATH_MAX_BYTES + 1];
    if (node_path(node, path) < 0) return answer(v, unique, errno, NULL, 0);
    size_t prefix = strlen(path);
    int copy = open_beneath(handle->fd, ".", O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
    if (copy < 0) return answer(v, unique, errno, NULL, 0);
    DIR *dir = fdopendir(copy);
    if (!dir) { int error = errno; close(copy); return answer(v, unique, error, NULL, 0); }
    seekdir(dir, (long)offset);
    struct dirent *entry;
    int error = 0;
    for (;;) {
        errno = 0; entry = readdir(dir);
        if (!entry) { error = errno; break; }
        const char *name = entry->d_name;
        size_t n = strlen(name);
        if (!strcmp(name, ".") || !strcmp(name, "..")) {
            uint64_t ino = !strcmp(name, ".") ? node->id : node->parent->id;
            if (!dirent_add(v, &used, capacity, name, ino, (uint64_t)entry->d_off, DT_DIR)) break;
            continue;
        }
        if (!component(name, n) || prefix + 1 + n > AJIU_WRITE_PATH_MAX_BYTES) continue;
        path[prefix] = '/'; memcpy(path + prefix + 1, name, n + 1);
        if (!allowed_path(path)) continue;
        int fd = open_beneath(node->fd, name, HOST_ANCHOR);
        if (fd < 0) { if (errno == ENOENT || errno == ELOOP) continue; error = errno; break; }
        struct statx s;
        int ok = inspect(fd, &s) == 0 && storage(fd, 0) == 0;
        close(fd);
        if (!ok || !(S_ISDIR(s.stx_mode) || S_ISLNK(s.stx_mode) || regular(&s))) continue;
        uint32_t type = S_ISDIR(s.stx_mode) ? DT_DIR : S_ISLNK(s.stx_mode) ? DT_LNK : DT_REG;
        if (!dirent_add(v, &used, capacity, name, 0, (uint64_t)entry->d_off, type)) break;
    }
    closedir(dir);
    struct statx ignored;
    if (!error && checked(v, node, &ignored) < 0) error = errno;
    if (error == EPIPE) return -1;
    return error ? answer(v, unique, error, NULL, 0) : answer(v, unique, 0, v->buffer, used);
}

static int safe_target(struct host_node *node, const char *target, size_t length)
{
    if (!length || length > AJIU_WRITE_PATH_MAX_BYTES) return 0;
    char resolved[AJIU_WRITE_PATH_MAX_BYTES + 1];
    size_t used;
    if (*target == '/') { resolved[0] = '/'; resolved[1] = 0; used = 1; }
    else { if (node_path(node->parent, resolved) < 0) return 0; used = strlen(resolved); }
    size_t pos = *target == '/' ? 1 : 0;
    while (pos < length) {
        size_t start = pos;
        while (pos < length && target[pos] != '/') ++pos;
        size_t n = pos - start;
        if (n > AJIU_WRITE_COMPONENT_MAX_BYTES) return 0;
        if (n == 2 && !memcmp(target + start, "..", 2)) {
            if (used <= 1) return 0;
            while (used > 1 && resolved[used - 1] != '/') --used;
            if (used > 1) --used;
            resolved[used] = 0;
        } else if (n && !(n == 1 && target[start] == '.')) {
            if (!component(target + start, n)) return 0;
            if (used + (used > 1 ? 1U : 0U) + n > AJIU_WRITE_PATH_MAX_BYTES) return 0;
            if (used > 1) resolved[used++] = '/';
            memcpy(resolved + used, target + start, n); used += n; resolved[used] = 0;
        }
        if (!allowed_path(resolved)) return 0;
        if (pos < length) ++pos;
    }
    return allowed_path(resolved);
}

static int read_link(struct ajiu_host_view *v, uint64_t unique, struct host_node *node)
{
    char target[AJIU_WRITE_PATH_MAX_BYTES + 2];
    ssize_t n = readlinkat(node->fd, "", target, sizeof(target));
    if (n < 0) return answer(v, unique, errno, NULL, 0);
    if ((size_t)n > AJIU_WRITE_PATH_MAX_BYTES) return answer(v, unique, ENAMETOOLONG, NULL, 0);
    if (!safe_target(node, target, (size_t)n)) return answer(v, unique, EACCES, NULL, 0);
    struct statx ignored;
    if (checked(v, node, &ignored) < 0) return errno == EPIPE ? -1 : answer(v, unique, errno, NULL, 0);
    size_t prefix = target[0] == '/' ? sizeof(HOST_MOUNT) - 1 : 0;
    if (prefix + (size_t)n > AJIU_WRITE_PATH_MAX_BYTES) return answer(v, unique, ENAMETOOLONG, NULL, 0);
    if (prefix) memcpy(v->buffer, HOST_MOUNT, prefix);
    memcpy(v->buffer + prefix, target, (size_t)n);
    return answer(v, unique, 0, v->buffer, prefix + (size_t)n);
}

static int negotiate(struct ajiu_host_view *v, uint64_t unique, const unsigned char *body, size_t n)
{
    struct fuse_init_in in = {0};
    struct fuse_init_out out = { .major = 7, .minor = HOST_MINOR };
    if (v->initialized || n < 8) return answer(v, unique, EPROTO, NULL, 0);
    memcpy(&in, body, n < sizeof(in) ? n : sizeof(in));
    if (in.major > out.major) return answer(v, unique, 0, &out, FUSE_COMPAT_INIT_OUT_SIZE);
    if (in.major != out.major || in.minor < out.minor || (n != 16 && n != 64)) return answer(v, unique, EPROTO, NULL, 0);
    out.flags = in.flags & (FUSE_BIG_WRITES | FUSE_ATOMIC_O_TRUNC);
    out.max_write = AJIU_WRITE_MAX_SIZE; out.time_gran = 1;
    v->initialized = 1; v->atomic_trunc = (out.flags & FUSE_ATOMIC_O_TRUNC) != 0;
    return answer(v, unique, 0, &out, sizeof(out));
}

static void forget(struct ajiu_host_view *v, uint64_t id, uint64_t count)
{
    struct host_node *node = find_node(v, id);
    if (!node || node->id == FUSE_ROOT_ID) return;
    node->lookups = count < node->lookups ? node->lookups - count : 0;
    collect(v, node);
}

#define REJECT(error) answer(v, h.unique, (error), NULL, 0)
#define DECODE(type, var) \
    struct type var; \
    if (n != sizeof(var)) return REJECT(EINVAL); \
    memcpy(&var, body, sizeof(var))

int ajiu_host_view_request(struct ajiu_host_view *v, const void *message, size_t length, int64_t now_ms)
{
    if (ajiu_host_view_tick(v, now_ms) < 0) return -1;
    struct fuse_in_header h;
    if (!message || length < sizeof(h)) { invalidate(v); return fail(EPROTO); }
    memcpy(&h, message, sizeof(h));
    const unsigned char *body = (const unsigned char *)message + sizeof(h);
    size_t n = length - sizeof(h);
    uint32_t extensions;
    memcpy(&extensions, body - sizeof(extensions), sizeof(extensions));
    if (h.len != length || extensions) { invalidate(v); return fail(EPROTO); }
    if (h.opcode == FUSE_FORGET) {
        struct fuse_forget_in in;
        if (n != sizeof(in)) { invalidate(v); return fail(EPROTO); }
        memcpy(&in, body, sizeof(in)); forget(v, h.nodeid, in.nlookup); return 0;
    }
    if (h.opcode == FUSE_BATCH_FORGET) {
        struct fuse_batch_forget_in in;
        if (n < sizeof(in)) { invalidate(v); return fail(EPROTO); }
        memcpy(&in, body, sizeof(in));
        if (in.count != (n - sizeof(in)) / sizeof(struct fuse_forget_one) ||
            (n - sizeof(in)) % sizeof(struct fuse_forget_one)) { invalidate(v); return fail(EPROTO); }
        for (size_t i = 0; i < in.count; ++i) {
            struct fuse_forget_one one;
            memcpy(&one, body + sizeof(in) + i * sizeof(one), sizeof(one)); forget(v, one.nodeid, one.nlookup);
        }
        return 0;
    }
    if (h.opcode == FUSE_NOTIFY_REPLY) return 0;
    if (!h.unique || h.unique == v->wait.unique) { invalidate(v); return fail(EPROTO); }
    if (h.opcode == FUSE_INIT) return negotiate(v, h.unique, body, n);
    if (!v->initialized) return REJECT(EPROTO);
    if (h.opcode == FUSE_INTERRUPT) {
        DECODE(fuse_interrupt_in, in);
        if (!v->wait.id || v->wait.unique != in.unique) return REJECT(EAGAIN);
        return interrupt_wait(v);
    }
    if (h.opcode == FUSE_DESTROY) {
        if (ajiu_host_view_revoke(v) < 0) return -1;
        return REJECT(n ? EINVAL : 0);
    }
    switch (h.opcode) {
    case FUSE_LOOKUP: case FUSE_GETATTR: case FUSE_ACCESS: case FUSE_READLINK:
    case FUSE_OPEN: case FUSE_OPENDIR: case FUSE_READ: case FUSE_READDIR: case FUSE_WRITE:
    case FUSE_SETATTR: case FUSE_RELEASE: case FUSE_RELEASEDIR: case FUSE_FLUSH: break;
    default: return REJECT(EOPNOTSUPP);
    }
    struct host_node *node = find_node(v, h.nodeid);
    if (!node) return REJECT(ENOENT);
    struct statx s;
    if (checked(v, node, &s) < 0) return errno == EPIPE ? -1 : REJECT(errno);
    int dir = S_ISDIR(s.stx_mode);
    switch (h.opcode) {
    case FUSE_LOOKUP: {
        if (!dir) return REJECT(ENOTDIR);
        if (!n || n > AJIU_WRITE_COMPONENT_MAX_BYTES + 1 || body[n - 1] ||
            memchr(body, 0, n - 1) || !component((const char *)body, n - 1)) return REJECT(EINVAL);
        char name[AJIU_WRITE_COMPONENT_MAX_BYTES + 1];
        memcpy(name, body, n);
        return lookup(v, h.unique, node, name);
    }
    case FUSE_GETATTR: {
        DECODE(fuse_getattr_in, in);
        if (in.getattr_flags & ~FUSE_GETATTR_FH) return REJECT(EOPNOTSUPP);
        if ((in.getattr_flags & FUSE_GETATTR_FH) && !find_handle(v, node, in.fh)) return REJECT(EBADF);
        struct fuse_attr_out out = { .attr = attributes(node, &s) };
        return answer(v, h.unique, 0, &out, sizeof(out));
    }
    case FUSE_ACCESS: {
        DECODE(fuse_access_in, in);
        if (in.mask & ~(R_OK | W_OK | X_OK)) return REJECT(EINVAL);
        if ((in.mask & X_OK) && !dir) return REJECT(EACCES);
        if (in.mask & W_OK) {
            if (dir) return REJECT(EACCES);
            if (!regular(&s)) return REJECT(EOPNOTSUPP);
            if (storage(node->fd, 1) < 0) return REJECT(errno);
        }
        return REJECT(0);
    }
    case FUSE_READLINK:
        if (n) return REJECT(EINVAL);
        if (!S_ISLNK(s.stx_mode)) return REJECT(EINVAL);
        return read_link(v, h.unique, node);
    case FUSE_OPEN: case FUSE_OPENDIR: {
        DECODE(fuse_open_in, in);
        if (S_ISLNK(s.stx_mode)) return REJECT(ELOOP);
        if ((h.opcode == FUSE_OPENDIR) != dir) return REJECT(dir ? EISDIR : ENOTDIR);
        uint32_t open_flags;
        memcpy(&open_flags, body + sizeof(in.flags), sizeof(open_flags));
        if (open_flags) return REJECT(EOPNOTSUPP);
        return open_handle(v, h.unique, node, in.flags, dir);
    }
    case FUSE_READ: case FUSE_READDIR: {
        DECODE(fuse_read_in, in);
        struct host_handle *handle = find_handle(v, node, in.fh);
        if (!handle || (h.opcode == FUSE_READDIR) != dir) return REJECT(EBADF);
        if (!(handle->rights & HOST_READ)) return REJECT(EACCES);
        if (in.size > sizeof(v->buffer) || in.offset > (uint64_t)INT64_MAX - in.size) return REJECT(EINVAL);
        if ((in.read_flags & ~FUSE_READ_LOCKOWNER) || !plain_flags(in.flags, dir)) return REJECT(EOPNOTSUPP);
        if (dir) return read_directory(v, h.unique, node, handle, in.offset, in.size);
        ssize_t count = pread(handle->fd, v->buffer, in.size, (off_t)in.offset);
        if (count < 0) return REJECT(errno);
        if (checked(v, node, &s) < 0) return errno == EPIPE ? -1 : REJECT(errno);
        return answer(v, h.unique, 0, v->buffer, (size_t)count);
    }
    case FUSE_WRITE: {
        struct fuse_write_in in;
        if (n < sizeof(in)) return REJECT(EINVAL);
        memcpy(&in, body, sizeof(in));
        if (!in.size || in.size > AJIU_WRITE_MAX_SIZE || n - sizeof(in) != in.size) return REJECT(EINVAL);
        struct host_handle *handle = find_handle(v, node, in.fh);
        if (!handle || dir) return REJECT(EBADF);
        if (!(handle->rights & HOST_WRITE)) return REJECT(EACCES);
        if ((in.write_flags & ~(FUSE_WRITE_LOCKOWNER | FUSE_WRITE_KILL_SUIDGID)) || !plain_flags(in.flags, 0))
            return REJECT(EOPNOTSUPP);
        /* F_SETFL can change O_APPEND after OPEN; freeze this WRITE's flags. */
        struct host_wait w = { .unique = h.unique, .node = node, .fh = in.fh,
            .op = AJIU_REVIEW_PWRITE, .open_fd = -1, .append = (in.flags & O_APPEND) != 0 };
        return begin(v, w, handle->fd, in.offset, body + sizeof(in), in.size);
    }
    case FUSE_SETATTR: {
        DECODE(fuse_setattr_in, in);
        if (!regular(&s) || !(in.valid & FATTR_SIZE) || (in.valid & ~(FATTR_SIZE | FATTR_FH | FATTR_LOCKOWNER)))
            return REJECT(EOPNOTSUPP);
        int fd, temporary = 0;
        if (in.valid & FATTR_FH) {
            struct host_handle *handle = find_handle(v, node, in.fh);
            if (!handle) return REJECT(EBADF);
            if (!(handle->rights & HOST_WRITE)) return REJECT(EACCES);
            fd = handle->fd;
        } else {
            if (in.fh) return REJECT(EINVAL);
            fd = open_beneath(node->parent->fd, node->name, O_WRONLY | O_NOFOLLOW | O_CLOEXEC | O_NONBLOCK);
            if (fd < 0) return REJECT(errno);
            temporary = 1;
        }
        struct host_wait w = { .unique = h.unique, .node = node, .fh = in.fh,
            .op = AJIU_REVIEW_TRUNCATE, .open_fd = -1 };
        int result = begin(v, w, fd, in.size, NULL, 0);
        if (temporary) close(fd);
        return result;
    }
    case FUSE_RELEASE: case FUSE_RELEASEDIR: {
        DECODE(fuse_release_in, in);
        struct host_handle *handle = find_handle(v, node, in.fh);
        if (!handle || (h.opcode == FUSE_RELEASEDIR) != dir) return REJECT(EBADF);
        if (v->wait.id && v->wait.fh == in.fh && interrupt_wait(v) < 0) return -1;
        if (handle->fd >= 0) close(handle->fd);
        *handle = (struct host_handle){0}; --node->opens; collect(v, node);
        return REJECT(0);
    }
    case FUSE_FLUSH: {
        DECODE(fuse_flush_in, in);
        return REJECT(!dir && find_handle(v, node, in.fh) ? 0 : EBADF);
    }
    default: return REJECT(EOPNOTSUPP);
    }
}
