#define _GNU_SOURCE
#define _FILE_OFFSET_BITS 64
#include "runtime_host_view.h"

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <linux/magic.h>
#include <linux/openat2.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#ifndef STATX_TYPE
#include <linux/stat.h>
#endif
#include <sys/statfs.h>
#include <sys/syscall.h>
#include <unistd.h>

#define CHECK(e) do { if (!(e)) { fprintf(stderr, "%s:%d: %s (errno %d)\n", __func__, __LINE__, #e, errno); return -1; } } while (0)
#define BODY(f, value) do { CHECK((f)->last.len == sizeof((f)->last) + sizeof(value)); memcpy(&(value), (f)->body, sizeof(value)); } while (0)
#define IMAGE(fd, s) image((fd), (s), sizeof(s) - 1)
#define WAIT_MS 50
#define CHINESE "\xe4\xb8\xad\xe6\x96\x87.cfg"

#ifdef AJIU_HOST_VIEW_TEST_WRAPPERS
static int emulate_openat2, deny_openat2;
static unsigned int omitted_statx;
static unsigned long fake_filesystem;
extern long __real_syscall(long number, ...);
extern int __real_fstatfs(int fd, struct statfs *buf);
extern int __real_fstatfs64(int fd, struct statfs64 *buf);

/* Test-only single-component resolver for PRoot's ENOSYS; production never falls back. */
long __wrap_syscall(long number, ...)
{
    va_list args;
    va_start(args, number);
    long result;
    if (number == SYS_openat2) {
        int parent = va_arg(args, int);
        const char *name = va_arg(args, const char *);
        const struct open_how *how = va_arg(args, const struct open_how *);
        size_t size = va_arg(args, size_t);
        if (deny_openat2) { errno = ENOSYS; result = -1; }
        else if (!emulate_openat2) result = __real_syscall(number, parent, name, how, size);
        else if (size != sizeof(*how) || how->resolve != (RESOLVE_BENEATH | RESOLVE_NO_SYMLINKS | RESOLVE_NO_MAGICLINKS) ||
                 !name || !*name || strchr(name, '/') || !strcmp(name, "..") || !(how->flags & O_NOFOLLOW) ||
                 (how->flags & (O_CREAT | O_TRUNC | O_APPEND)) || how->mode) {
            errno = EINVAL; result = -1;
        } else result = openat(parent, name, (int)how->flags);
    } else if (number == SYS_statx) {
        int fd = va_arg(args, int);
        const char *name = va_arg(args, const char *);
        int flags = va_arg(args, int);
        unsigned int mask = va_arg(args, unsigned int);
        struct statx *buf = va_arg(args, struct statx *);
        result = __real_syscall(number, fd, name, flags, mask, buf);
        if (!result) buf->stx_mask &= ~omitted_statx;
    } else { errno = ENOSYS; result = -1; }
    va_end(args);
    return result;
}

int __wrap_fstatfs(int fd, struct statfs *buf)
{
    int rc = __real_fstatfs(fd, buf);
    if (!rc && fake_filesystem) buf->f_type = (long)fake_filesystem;
    return rc;
}

int __wrap_fstatfs64(int fd, struct statfs64 *buf)
{
    int rc = __real_fstatfs64(fd, buf);
    if (!rc && fake_filesystem) buf->f_type = (long)fake_filesystem;
    return rc;
}
#endif

struct fixture {
    struct ajiu_review_view *view;
    struct ajiu_review_view_io io;
    int root, system, data, file, sibling, chinese, fail_reply, fail_review;
    uint32_t write_flags;
    uint64_t seq, system_node, file_node, pending_unique;
    int64_t now, deadline;
    unsigned int replies, reviews;
    struct fuse_out_header last, previous;
    struct ajiu_write_review review;
    char label[AJIU_WRITE_PATH_MAX_BYTES + 1];
    unsigned char body[AJIU_WRITE_MAX_SIZE];
    unsigned char packet[1 + sizeof(struct fuse_in_header) + sizeof(struct fuse_write_in) + AJIU_WRITE_MAX_SIZE + 1];
};

static int reply(void *context, const struct fuse_out_header *h, const void *body, size_t length)
{
    struct fixture *f = context;
    CHECK(h->unique && length <= sizeof(f->body) && h->len == sizeof(*h) + length && (!h->error || !length));
    f->previous = f->last; f->last = *h; ++f->replies;
    if (length) memcpy(f->body, body, length);
    return f->fail_reply ? -1 : 0;
}

static int review(void *context, const struct ajiu_write_review *r, int64_t deadline)
{
    struct fixture *f = context;
    CHECK(r->id && r->path_length && r->path_length < sizeof(f->label));
    memcpy(f->label, r->path, r->path_length); f->label[r->path_length] = 0;
    f->review = *r; f->review.path = (const unsigned char *)f->label;
    f->deadline = deadline; ++f->reviews;
    unsigned char wire[AJIU_WRITE_REVIEW_FIXED_BYTES + AJIU_WRITE_PATH_MAX_BYTES];
    size_t length;
    struct ajiu_write_review decoded;
    CHECK(ajiu_encode_write_review(wire, sizeof(wire), &f->review, &length) == 0);
    CHECK(ajiu_decode_write_review(wire, length, &decoded) == 0 && decoded.id == r->id);
    return f->fail_review ? -1 : 0;
}

static int image(int fd, const void *data, size_t length)
{
    unsigned char bytes[64]; struct stat st;
    return length <= sizeof(bytes) && fstat(fd, &st) == 0 && st.st_size == (off_t)length &&
        pread(fd, bytes, length, 0) == (ssize_t)length && !memcmp(bytes, data, length);
}

static int deliver(struct fixture *f, uint32_t opcode, uint64_t node, const void *body, size_t length)
{
    struct fuse_in_header h = { .len = (uint32_t)(sizeof(h) + length), .opcode = opcode, .nodeid = node, .unique = ++f->seq };
    CHECK(sizeof(h) + length < sizeof(f->packet));
    unsigned char *bytes = f->packet + 1;
    memcpy(bytes, &h, sizeof(h));
    if (length) memcpy(bytes + sizeof(h), body, length);
    return ajiu_review_view_request(f->view, bytes, h.len, f->now);
}

static int expect(struct fixture *f, uint32_t opcode, uint64_t node, const void *body, size_t length, int error)
{
    unsigned int replies = f->replies, reviews = f->reviews;
    CHECK(deliver(f, opcode, node, body, length) == 0);
    if (f->replies != replies + 1 || f->last.unique != f->seq || f->last.error != -error || f->reviews != reviews) {
        fprintf(stderr, "opcode %u node %llu: error %d expected %d; replies +%u reviews +%u\n",
            opcode, (unsigned long long)node, f->last.error, -error, f->replies - replies, f->reviews - reviews);
        return -1;
    }
    return 0;
}

static int lookup(struct fixture *f, uint64_t parent, const char *name, uint64_t *node)
{
    CHECK(expect(f, FUSE_LOOKUP, parent, name, strlen(name) + 1, 0) == 0);
    struct fuse_entry_out out; BODY(f, out);
    CHECK(out.nodeid && out.nodeid != FUSE_ROOT_ID && out.attr.ino == out.nodeid &&
        !out.entry_valid && !out.attr_valid && !out.entry_valid_nsec && !out.attr_valid_nsec);
    *node = out.nodeid;
    return 0;
}

static int attach(struct fixture *f)
{
    ajiu_review_view_destroy(f->view); f->view = NULL;
    int private_root = fcntl(f->root, F_DUPFD_CLOEXEC, 3);
    CHECK(private_root >= 0);
    f->view = ajiu_review_view_create_directory(private_root, WAIT_MS, &f->io);
    int saved = errno;
    CHECK(dup2(f->sibling, private_root) == private_root);
    close(private_root); errno = saved;
    CHECK(f->view);
    return 0;
}

static int initialize(struct fixture *f, uint32_t offered)
{
    uint32_t init[16] = {7, 40, 1048576, offered, UINT32_MAX};
    CHECK(expect(f, FUSE_INIT, 0, init, sizeof(init), 0) == 0);
    struct fuse_init_out out; BODY(f, out);
    CHECK(out.major == 7 && out.minor == 23 && out.flags == (offered & (FUSE_BIG_WRITES | FUSE_ATOMIC_O_TRUNC)));
    CHECK(out.max_write == AJIU_WRITE_MAX_SIZE && !out.max_readahead);
    CHECK(lookup(f, FUSE_ROOT_ID, "system", &f->system_node) == 0);
    CHECK(lookup(f, f->system_node, "config", &f->file_node) == 0);
    return 0;
}

static int boot(struct fixture *f) { CHECK(attach(f) == 0); return initialize(f, UINT32_MAX); }

static int opened(struct fixture *f, uint64_t node, int dir, uint32_t flags, int error, uint64_t *fh)
{
    struct fuse_open_in in = { .flags = flags };
    CHECK(expect(f, dir ? FUSE_OPENDIR : FUSE_OPEN, node, &in, sizeof(in), error) == 0);
    if (!error) {
        struct fuse_open_out out; BODY(f, out);
        CHECK(out.fh && out.open_flags == (dir ? 0U : FOPEN_DIRECT_IO));
        *fh = out.fh;
        f->write_flags = flags & (O_ACCMODE | O_APPEND);
    }
    return 0;
}

static int awaited(struct fixture *f, uint32_t op, uint64_t node, const void *body, size_t length,
        uint64_t offset, uint32_t size, const char *path)
{
    unsigned int replies = f->replies, reviews = f->reviews;
    CHECK(deliver(f, op, node, body, length) == 0);
    CHECK(f->replies == replies && f->reviews == reviews + 1 && f->review.id);
    int64_t deadline;
    CHECK(ajiu_review_view_pending(f->view, &deadline) == f->review.id && deadline == f->deadline && deadline == f->now + WAIT_MS);
    CHECK(f->review.offset == offset && f->review.size == size && !strcmp(f->label, path));
    CHECK(f->review.op == (op == FUSE_WRITE ? AJIU_WRITE_PWRITE : AJIU_WRITE_TRUNCATE));
    f->pending_unique = f->seq;
    memset(f->packet, 0xed, sizeof(f->packet));
    return 0;
}

static int writing(struct fixture *f, uint64_t fh, uint64_t offset, uint32_t flags, int error, uint64_t shown)
{
    struct fuse_write_in in = { .fh = fh, .offset = offset, .size = 2, .write_flags = flags, .flags = f->write_flags };
    unsigned char body[sizeof(in) + 2];
    memcpy(body, &in, sizeof(in)); memcpy(body + sizeof(in), "X\0", 2);
    return error ? expect(f, FUSE_WRITE, f->file_node, body, sizeof(body), error) :
        awaited(f, FUSE_WRITE, f->file_node, body, sizeof(body), shown, 2, "/system/config");
}

static int finish(struct fixture *f, int allow, int error)
{
    unsigned int replies = f->replies;
    CHECK(ajiu_review_view_decide(f->view, f->review.id, allow, f->now) == 0);
    CHECK(f->replies == replies + 1 && f->last.unique == f->pending_unique && f->last.error == -error);
    CHECK(!ajiu_review_view_pending(f->view, NULL));
    return 0;
}

static int read_file(struct fixture *f, uint64_t node, uint64_t fh, const char *bytes, size_t length)
{
    struct fuse_read_in in = { .fh = fh, .size = 64 };
    CHECK(expect(f, FUSE_READ, node, &in, sizeof(in), 0) == 0);
    CHECK(f->last.len == sizeof(f->last) + length && !memcmp(f->body, bytes, length));
    return 0;
}

static int namespace_read(struct fixture *f)
{
    CHECK(attach(f) == 0);
    struct fuse_getattr_in get = {0};
    CHECK(expect(f, FUSE_GETATTR, FUSE_ROOT_ID, &get, sizeof(get), EPROTO) == 0);
    uint32_t init[4] = {8, 0, 0, 0};
    CHECK(expect(f, FUSE_INIT, 0, init, 8, 0) == 0 && f->last.len == sizeof(f->last) + 8);
    init[0] = 7; init[1] = 22;
    CHECK(expect(f, FUSE_INIT, 0, init, sizeof(init), EPROTO) == 0);
    CHECK(initialize(f, UINT32_MAX) == 0);
    CHECK(expect(f, FUSE_INIT, 0, init, sizeof(init), EPROTO) == 0);
    uint64_t node, same_node, fh;
    CHECK(lookup(f, f->system_node, CHINESE, &node) == 0);
    CHECK(lookup(f, f->system_node, CHINESE, &same_node) == 0 && same_node == node);
    CHECK(opened(f, node, 0, O_RDONLY, 0, &fh) == 0);
    CHECK(read_file(f, node, fh, "Chinese", 7) == 0 && f->reviews == 0);
    get.getattr_flags = FUSE_GETATTR_FH; get.fh = fh;
    CHECK(expect(f, FUSE_GETATTR, node, &get, sizeof(get), 0) == 0);
    struct fuse_attr_out out; BODY(f, out);
    CHECK(S_ISREG(out.attr.mode) && out.attr.size == 7 && out.attr.nlink == 1 && !out.attr_valid && out.attr.rdev == 0);
    struct fuse_access_in access = { .mask = R_OK | W_OK };
    CHECK(expect(f, FUSE_ACCESS, node, &access, sizeof(access), 0) == 0);
    access.mask = X_OK; CHECK(expect(f, FUSE_ACCESS, node, &access, sizeof(access), EACCES) == 0);
    access.mask = R_OK | X_OK; CHECK(expect(f, FUSE_ACCESS, FUSE_ROOT_ID, &access, sizeof(access), 0) == 0);
    const char *denied[] = {"proc", "sys", "dev", "etc", "sdcard", "storage", "mnt", "root", "secrets"};
    for (size_t i = 0; i < sizeof(denied)/sizeof(*denied); ++i)
        CHECK(expect(f, FUSE_LOOKUP, FUSE_ROOT_ID, denied[i], strlen(denied[i]) + 1, ENOENT) == 0);
    uint64_t data, system;
    CHECK(lookup(f, FUSE_ROOT_ID, "data", &data) == 0 && lookup(f, data, "system", &system) == 0);
    const char *private_names[] = {"user", "user_de", "data", "adb", "misc_ce", "app", "local", "credentials"};
    for (size_t i = 0; i < sizeof(private_names)/sizeof(*private_names); ++i)
        CHECK(expect(f, FUSE_LOOKUP, data, private_names[i], strlen(private_names[i]) + 1, ENOENT) == 0);
    CHECK(expect(f, FUSE_LOOKUP, node, "x", 2, ENOTDIR) == 0);
    const char *bad[] = {".", "..", "a/b", "", "\n", "\x7f", "\xc2\x80", "\xc1\xaf", "\xed\xa0\x80", "\xf4\x90\x80\x80", "\xe4\xb8"};
    for (size_t i = 0; i < sizeof(bad)/sizeof(*bad); ++i)
        CHECK(expect(f, FUSE_LOOKUP, f->system_node, bad[i], strlen(bad[i]) + 1, EINVAL) == 0);
    const char embedded[] = {'a', 0, 'b', 0};
    CHECK(expect(f, FUSE_LOOKUP, f->system_node, embedded, sizeof(embedded), EINVAL) == 0);
    return 0;
}

static int directory_io(struct fixture *f)
{
    CHECK(boot(f) == 0);
    uint64_t fh;
    CHECK(opened(f, FUSE_ROOT_ID, 1, O_RDONLY | O_DIRECTORY, 0, &fh) == 0);
    struct fuse_read_in read = { .fh = fh, .size = 4096 };
    CHECK(expect(f, FUSE_READDIR, FUSE_ROOT_ID, &read, sizeof(read), 0) == 0);
    const char *names[] = {".", "..", "system", "system_ext", "vendor", "product", "odm", "oem", "apex", "metadata", "persist", "data"};
    size_t pos = 0;
    for (size_t i = 0; i < sizeof(names)/sizeof(*names); ++i) {
        struct fuse_dirent d;
        CHECK(pos + FUSE_NAME_OFFSET <= f->last.len - sizeof(f->last));
        memcpy(&d, f->body + pos, FUSE_NAME_OFFSET);
        CHECK(d.off == i + 1 && d.namelen == strlen(names[i]) && d.type == DT_DIR);
        CHECK(!memcmp(f->body + pos + FUSE_NAME_OFFSET, names[i], d.namelen));
        pos += FUSE_DIRENT_SIZE(&d);
    }
    CHECK(f->last.len == sizeof(f->last) + pos);
    read.offset = 11; read.size = 8;
    CHECK(expect(f, FUSE_READDIR, FUSE_ROOT_ID, &read, sizeof(read), 0) == 0 && f->last.len == sizeof(f->last));
    read.size = 4096;
    CHECK(expect(f, FUSE_READDIR, FUSE_ROOT_ID, &read, sizeof(read), 0) == 0 && !memcmp(f->body + FUSE_NAME_OFFSET, "data", 4));
    uint64_t data;
    CHECK(lookup(f, FUSE_ROOT_ID, "data", &data) == 0 && opened(f, data, 1, O_RDONLY, 0, &fh) == 0);
    read.fh = fh; read.offset = 2;
    CHECK(expect(f, FUSE_READDIR, data, &read, sizeof(read), 0) == 0);
    CHECK(!memmem(f->body, f->last.len - sizeof(f->last), "user", 4));
    CHECK(opened(f, f->system_node, 1, O_RDONLY, 0, &fh) == 0);
    read = (struct fuse_read_in){ .fh = fh, .size = 4096 };
    CHECK(expect(f, FUSE_READDIR, f->system_node, &read, sizeof(read), 0) == 0);
    CHECK(memmem(f->body, f->last.len - sizeof(f->last), CHINESE, sizeof(CHINESE) - 1));
    CHECK(!memmem(f->body, f->last.len - sizeof(f->last), "pipe", 4));
    CHECK(!memmem(f->body, f->last.len - sizeof(f->last), "hardlinked", 10));
    uint64_t offset = 0; int found = 0;
    for (size_t i = 0; i < 16; ++i) {
        read.offset = offset; read.size = 40;
        CHECK(expect(f, FUSE_READDIR, f->system_node, &read, sizeof(read), 0) == 0);
        size_t n = f->last.len - sizeof(f->last);
        if (!n) break;
        struct fuse_dirent d;
        memcpy(&d, f->body, FUSE_NAME_OFFSET);
        CHECK(d.off != offset && n == FUSE_DIRENT_SIZE(&d));
        if (d.namelen == sizeof(CHINESE) - 1 && !memcmp(f->body + FUSE_NAME_OFFSET, CHINESE, d.namelen)) found = 1;
        offset = d.off;
    }
    CHECK(found && f->reviews == 0);
    struct fuse_release_in release = { .fh = fh };
    CHECK(expect(f, FUSE_RELEASEDIR, f->system_node, &release, sizeof(release), 0) == 0);
    CHECK(expect(f, FUSE_READDIR, f->system_node, &read, sizeof(read), EBADF) == 0);
    return 0;
}

static int decisions(struct fixture *f)
{
    CHECK(boot(f) == 0);
    uint64_t fh, other;
    CHECK(opened(f, f->file_node, 0, O_RDWR, 0, &fh) == 0);
    const uint32_t rejected[] = {FUSE_WRITE_CACHE, FUSE_WRITE_CACHE | FUSE_WRITE_LOCKOWNER | FUSE_WRITE_KILL_SUIDGID,
        1U << 3, 1U << 31};
    for (size_t i = 0; i < sizeof(rejected)/sizeof(*rejected); ++i)
        CHECK(writing(f, fh, 2, rejected[i], EOPNOTSUPP, 2) == 0 && IMAGE(f->file, "abcdef"));
    CHECK(writing(f, fh, 2, FUSE_WRITE_KILL_SUIDGID, 0, 2) == 0 && IMAGE(f->file, "abcdef"));
    uint64_t denied = f->review.id;
    CHECK(writing(f, fh, 0, 0, EBUSY, 0) == 0);
    CHECK(opened(f, f->file_node, 0, O_RDONLY, 0, &other) == 0);
    CHECK(read_file(f, f->file_node, other, "abcdef", 6) == 0);
    CHECK(ajiu_review_view_decide(f->view, denied + 1, 1, f->now) == -1 && errno == ESTALE);
    CHECK(ajiu_review_view_pending(f->view, NULL) == denied && finish(f, 0, EACCES) == 0 && IMAGE(f->file, "abcdef"));
    CHECK(writing(f, fh, 2, FUSE_WRITE_LOCKOWNER, 0, 2) == 0 && f->review.id != denied);
    CHECK(ajiu_review_view_decide(f->view, denied, 1, f->now) == -1 && errno == ESTALE);
    CHECK(finish(f, 1, 0) == 0 && IMAGE(f->file, "abX\0ef"));
    struct fuse_write_out out; BODY(f, out); CHECK(out.size == 2);
    CHECK(ajiu_review_view_decide(f->view, f->review.id, 1, f->now) == -1 && errno == ESTALE);
    f->write_flags = O_WRONLY | O_NOFOLLOW;
    CHECK(writing(f, fh, 4, FUSE_WRITE_LOCKOWNER | FUSE_WRITE_KILL_SUIDGID, 0, 4) == 0);
    CHECK(IMAGE(f->file, "abX\0ef") && finish(f, 1, 0) == 0 && IMAGE(f->file, "abX\0X\0"));
    BODY(f, out); CHECK(out.size == 2);
    CHECK(ajiu_review_view_decide(f->view, f->review.id, 1, f->now) == -1 && errno == ESTALE);
    CHECK(IMAGE(f->sibling, "sibling"));
    return 0;
}

static int truncate_open(struct fixture *f)
{
    CHECK(boot(f) == 0);
    uint64_t reader;
    CHECK(opened(f, f->file_node, 0, O_RDONLY, 0, &reader) == 0);
    struct fuse_open_in in = { .flags = O_CREAT | O_WRONLY | O_TRUNC };
    CHECK(awaited(f, FUSE_OPEN, f->file_node, &in, sizeof(in), 0, 0, "/system/config") == 0);
    CHECK(IMAGE(f->file, "abcdef") && read_file(f, f->file_node, reader, "abcdef", 6) == 0);
    CHECK(opened(f, f->file_node, 0, in.flags, EBUSY, NULL) == 0);
    CHECK(finish(f, 0, EACCES) == 0 && IMAGE(f->file, "abcdef"));
    CHECK(awaited(f, FUSE_OPEN, f->file_node, &in, sizeof(in), 0, 0, "/system/config") == 0);
    uint64_t id = f->review.id;
    CHECK(finish(f, 1, 0) == 0 && IMAGE(f->file, ""));
    struct fuse_open_out out; BODY(f, out);
    CHECK(out.open_flags == FOPEN_DIRECT_IO && out.fh && out.fh != reader);
    CHECK(writing(f, out.fh, 0, 0, 0, 0) == 0 && f->review.id != id && IMAGE(f->file, ""));
    CHECK(finish(f, 1, 0) == 0 && IMAGE(f->file, "X\0"));
    CHECK(ajiu_review_view_decide(f->view, id, 1, f->now) == -1 && errno == ESTALE);
    return 0;
}

static int truncate_setattr(struct fixture *f)
{
    CHECK(attach(f) == 0 && initialize(f, UINT32_MAX & ~FUSE_ATOMIC_O_TRUNC) == 0);
    CHECK(opened(f, f->file_node, 0, O_WRONLY | O_TRUNC, EOPNOTSUPP, NULL) == 0);
    uint64_t fh, reader;
    CHECK(opened(f, f->file_node, 0, O_WRONLY, 0, &fh) == 0 && opened(f, f->file_node, 0, O_RDONLY, 0, &reader) == 0);
    struct fuse_setattr_in set = { .valid = FATTR_SIZE | FATTR_FH, .fh = reader, .size = 3 };
    CHECK(expect(f, FUSE_SETATTR, f->file_node, &set, sizeof(set), EACCES) == 0);
    set.fh = fh;
    CHECK(awaited(f, FUSE_SETATTR, f->file_node, &set, sizeof(set), 3, 0, "/system/config") == 0);
    CHECK(finish(f, 0, EACCES) == 0 && IMAGE(f->file, "abcdef"));
    set.valid |= FATTR_LOCKOWNER;
    CHECK(awaited(f, FUSE_SETATTR, f->file_node, &set, sizeof(set), 3, 0, "/system/config") == 0);
    CHECK(finish(f, 1, 0) == 0 && IMAGE(f->file, "abc"));
    struct fuse_attr_out out; BODY(f, out); CHECK(out.attr.size == 3);
    set = (struct fuse_setattr_in){ .valid = FATTR_SIZE };
    CHECK(awaited(f, FUSE_SETATTR, f->file_node, &set, sizeof(set), 0, 0, "/system/config") == 0);
    CHECK(finish(f, 1, 0) == 0 && IMAGE(f->file, ""));
    return 0;
}

static int append_write(struct fixture *f)
{
    CHECK(boot(f) == 0);
    uint64_t fh;
    CHECK(opened(f, f->file_node, 0, O_WRONLY | O_APPEND, 0, &fh) == 0);
    CHECK(writing(f, fh, 0, 0, 0, 6) == 0 && IMAGE(f->file, "abcdef"));
    CHECK(finish(f, 0, EACCES) == 0 && IMAGE(f->file, "abcdef"));
    CHECK(writing(f, fh, 0, 0, 0, 6) == 0 && finish(f, 1, 0) == 0 && IMAGE(f->file, "abcdefX\0"));
    CHECK(writing(f, fh, INT64_MAX, 0, 0, 8) == 0 && finish(f, 1, 0) == 0 && IMAGE(f->file, "abcdefX\0X\0"));
    f->write_flags = O_WRONLY;
    CHECK(writing(f, fh, 0, 0, 0, 0) == 0 && finish(f, 1, 0) == 0 && IMAGE(f->file, "X\0cdefX\0X\0"));
    f->write_flags = O_WRONLY | O_APPEND;
    CHECK(writing(f, fh, 0, 0, 0, 10) == 0);
    CHECK(pwrite(f->file, "Z", 1, 10) == 1);
    CHECK(finish(f, 1, ESTALE) == 0 && IMAGE(f->file, "X\0cdefX\0X\0Z"));
    CHECK(ajiu_review_view_decide(f->view, f->review.id, 1, f->now) == -1 && errno == ECANCELED);
    return 0;
}

static int append_truncate_open(struct fixture *f)
{
    CHECK(boot(f) == 0);
    struct fuse_open_in in = { .flags = O_RDWR | O_APPEND | O_TRUNC };
    CHECK(awaited(f, FUSE_OPEN, f->file_node, &in, sizeof(in), 0, 0, "/system/config") == 0 && IMAGE(f->file, "abcdef"));
    CHECK(finish(f, 1, 0) == 0 && IMAGE(f->file, ""));
    struct fuse_open_out out; BODY(f, out);
    f->write_flags = O_RDWR | O_APPEND;
    CHECK(writing(f, out.fh, 999, 0, 0, 0) == 0 && finish(f, 1, 0) == 0 && IMAGE(f->file, "X\0"));
    CHECK(writing(f, out.fh, 0, FUSE_WRITE_CACHE, EOPNOTSUPP, 0) == 0 && IMAGE(f->file, "X\0"));
    return 0;
}

static int target_replacement(struct fixture *f)
{
    CHECK(boot(f) == 0);
    uint64_t fh;
    CHECK(opened(f, f->file_node, 0, O_RDWR, 0, &fh) == 0 && writing(f, fh, 0, 0, 0, 0) == 0);
    CHECK(renameat(f->system, "config", f->system, "old") == 0 && renameat(f->system, "sibling", f->system, "config") == 0);
    CHECK(finish(f, 1, ESTALE) == 0 && IMAGE(f->file, "abcdef") && IMAGE(f->sibling, "sibling"));
    CHECK(ajiu_review_view_tick(f->view, f->now) == -1 && errno == ECANCELED);
    return 0;
}

static int ancestor_replacement(struct fixture *f)
{
    CHECK(boot(f) == 0);
    struct fuse_open_in in = { .flags = O_WRONLY | O_TRUNC };
    CHECK(awaited(f, FUSE_OPEN, f->file_node, &in, sizeof(in), 0, 0, "/system/config") == 0);
    CHECK(renameat(f->root, "system", f->data, "moved") == 0 && mkdirat(f->root, "system", 0700) == 0);
    CHECK(finish(f, 1, ESTALE) == 0 && IMAGE(f->file, "abcdef") && IMAGE(f->sibling, "sibling"));
    return 0;
}

static int ancestor_read(struct fixture *f)
{
    CHECK(boot(f) == 0);
    uint64_t fh;
    CHECK(opened(f, f->file_node, 0, O_RDONLY, 0, &fh) == 0);
    CHECK(renameat(f->root, "system", f->root, "detached") == 0);
    struct fuse_read_in read = { .fh = fh, .size = 6 };
    CHECK(expect(f, FUSE_READ, f->file_node, &read, sizeof(read), ESTALE) == 0 && !f->reviews);
    CHECK(IMAGE(f->file, "abcdef"));
    return 0;
}

static int symlinks(struct fixture *f)
{
    CHECK(boot(f) == 0);
    const struct { const char *name, *target, *out; int error; } cases[] = {
        {"absolute", "/system/config", "/run/ajiu-host/system/config", 0},
        {"root-link", "/", "/run/ajiu-host/", 0},
        {"parent-link", "..", "..", 0},
        {"relative", "../system/" CHINESE, "../system/" CHINESE, 0},
        {"relative-file", "config", "config", 0},
        {"data-link", "/data/system/setting", "/run/ajiu-host/data/system/setting", 0},
        {"private", "/data/user/0/package/secret", NULL, EACCES},
        {"private-relative", "../data/data/package/secret", NULL, EACCES},
        {"root-escape", "../../system/config", NULL, EACCES},
        {"proc-link", "/proc/self/fd/0", NULL, EACCES},
        {"sys-link", "/sys/devices/x", NULL, EACCES},
        {"control", "bad\nname", NULL, EACCES},
        {"invalid-utf8", "\xc0\xaf", NULL, EACCES}
    };
    for (size_t i = 0; i < sizeof(cases)/sizeof(*cases); ++i) {
        CHECK(symlinkat(cases[i].target, f->system, cases[i].name) == 0);
        uint64_t node;
        CHECK(lookup(f, f->system_node, cases[i].name, &node) == 0);
        CHECK(expect(f, FUSE_READLINK, node, NULL, 0, cases[i].error) == 0);
        if (!cases[i].error) CHECK(f->last.len == sizeof(f->last) + strlen(cases[i].out) &&
            !memcmp(f->body, cases[i].out, strlen(cases[i].out)));
        CHECK(opened(f, node, 0, O_RDONLY, ELOOP, NULL) == 0);
    }
    CHECK(symlinkat("/data/user", f->system, "directory-link") == 0);
    uint64_t node;
    CHECK(lookup(f, f->system_node, "directory-link", &node) == 0);
    CHECK(expect(f, FUSE_LOOKUP, node, "secret", 7, ENOTDIR) == 0);
    CHECK(expect(f, FUSE_READLINK, node, NULL, 0, EACCES) == 0 && !f->reviews);
    return 0;
}

static int lifecycle(struct fixture *f)
{
    CHECK(boot(f) == 0);
    uint64_t fh;
    CHECK(opened(f, f->file_node, 0, O_RDWR, 0, &fh) == 0 && writing(f, fh, 0, 0, 0, 0) == 0);
    f->now = f->deadline - 1;
    CHECK(ajiu_review_view_tick(f->view, f->now) == 0 && ajiu_review_view_pending(f->view, NULL));
    CHECK(ajiu_review_view_tick(f->view, ++f->now) == 0 && f->last.error == -ETIMEDOUT && f->last.unique == f->pending_unique);
    CHECK(ajiu_review_view_decide(f->view, f->review.id, 1, f->now) == -1 && errno == ESTALE);
    CHECK(writing(f, fh, 0, 0, 0, 0) == 0);
    struct fuse_interrupt_in interrupt = { .unique = f->pending_unique + 9 };
    CHECK(expect(f, FUSE_INTERRUPT, 0, &interrupt, sizeof(interrupt), EAGAIN) == 0);
    interrupt.unique = f->pending_unique; unsigned int replies = f->replies;
    CHECK(deliver(f, FUSE_INTERRUPT, 0, &interrupt, sizeof(interrupt)) == 0 && f->replies == replies + 1 && f->last.error == -EINTR);
    CHECK(writing(f, fh, 0, 0, 0, 0) == 0);
    struct fuse_release_in release = { .fh = fh }; replies = f->replies;
    CHECK(deliver(f, FUSE_RELEASE, f->file_node, &release, sizeof(release)) == 0 && f->replies == replies + 2);
    CHECK(f->previous.unique == f->pending_unique && f->previous.error == -EINTR && !f->last.error);
    CHECK(opened(f, f->file_node, 0, O_WRONLY, 0, &fh) == 0 && writing(f, fh, 0, 0, 0, 0) == 0);
    CHECK(ajiu_review_view_revoke(f->view) == 0 && f->last.error == -ECANCELED && f->last.unique == f->pending_unique);
    CHECK(!ajiu_review_view_pending(f->view, NULL) && ajiu_review_view_revoke(f->view) == 0);
    CHECK(ajiu_review_view_decide(f->view, f->review.id, 1, f->now) == -1 && errno == ECANCELED && IMAGE(f->file, "abcdef"));
    return 0;
}

static int lost_channels(struct fixture *f)
{
    CHECK(boot(f) == 0);
    struct fuse_open_in in = { .flags = O_RDWR | O_TRUNC };
    f->fail_review = 1;
    CHECK(deliver(f, FUSE_OPEN, f->file_node, &in, sizeof(in)) == -1 && errno == EPIPE); f->fail_review = 0;
    CHECK(f->last.error == -ECANCELED && IMAGE(f->file, "abcdef"));
    CHECK(ajiu_review_view_decide(f->view, f->review.id, 1, f->now) == -1 && errno == ECANCELED);
    CHECK(boot(f) == 0 && awaited(f, FUSE_OPEN, f->file_node, &in, sizeof(in), 0, 0, "/system/config") == 0);
    CHECK(deliver(f, FUSE_DESTROY, 0, NULL, 0) == 0 && !f->last.error && f->previous.error == -ECANCELED);
    CHECK(IMAGE(f->file, "abcdef"));
    CHECK(boot(f) == 0 && awaited(f, FUSE_OPEN, f->file_node, &in, sizeof(in), 0, 0, "/system/config") == 0);
    struct fuse_getattr_in get = {0}; f->fail_reply = 1;
    CHECK(deliver(f, FUSE_GETATTR, f->file_node, &get, sizeof(get)) == -1 && errno == EPIPE); f->fail_reply = 0;
    CHECK(ajiu_review_view_decide(f->view, f->review.id, 1, f->now) == -1 && errno == ECANCELED && IMAGE(f->file, "abcdef"));
    CHECK(boot(f) == 0 && awaited(f, FUSE_OPEN, f->file_node, &in, sizeof(in), 0, 0, "/system/config") == 0);
    f->fail_reply = 1;
    CHECK(ajiu_review_view_decide(f->view, f->review.id, 1, f->now) == -1 && errno == EPIPE && IMAGE(f->file, ""));
    f->fail_reply = 0;
    CHECK(pwrite(f->file, "keep", 4, 0) == 4);
    CHECK(ajiu_review_view_decide(f->view, f->review.id, 1, f->now) == -1 && errno == ECANCELED && IMAGE(f->file, "keep"));
    return 0;
}

static int malformed(struct fixture *f)
{
    for (unsigned int kind = 0; kind < 4; ++kind) {
        CHECK(boot(f) == 0);
        uint64_t fh;
        CHECK(opened(f, f->file_node, 0, O_RDWR, 0, &fh) == 0 && writing(f, fh, 0, 0, 0, 0) == 0);
        struct fuse_in_header h = { .len = sizeof(h), .opcode = FUSE_GETATTR, .nodeid = f->file_node, .unique = ++f->seq };
        size_t length = sizeof(h);
        if (kind == 0) --length;
        else if (kind == 1) ++h.len;
        else if (kind == 2) h.unique = f->pending_unique;
        else { uint32_t extensions = 1; memcpy((unsigned char *)&h + sizeof(h) - sizeof(extensions), &extensions, sizeof(extensions)); }
        CHECK(ajiu_review_view_request(f->view, &h, length, f->now) == -1 && errno == EPROTO);
        CHECK(ajiu_review_view_decide(f->view, f->review.id, 1, f->now) == -1 && errno == ECANCELED && IMAGE(f->file, "abcdef"));
    }
    CHECK(boot(f) == 0);
    uint64_t fh;
    CHECK(opened(f, f->file_node, 0, O_RDWR, 0, &fh) == 0 && writing(f, fh, 0, 0, 0, 0) == 0);
    CHECK(ajiu_review_view_tick(f->view, f->now - 1) == -1 && errno == EINVAL && IMAGE(f->file, "abcdef"));
    return 0;
}

static int unsupported(struct fixture *f)
{
    CHECK(boot(f) == 0);
    uint64_t fh;
    CHECK(opened(f, f->file_node, 0, O_RDWR, 0, &fh) == 0);
    const uint32_t opcodes[] = { FUSE_CREATE, FUSE_MKNOD, FUSE_MKDIR, FUSE_UNLINK, FUSE_RMDIR, FUSE_RENAME,
        FUSE_LINK, FUSE_SYMLINK, FUSE_SETXATTR, FUSE_REMOVEXATTR, FUSE_GETXATTR, FUSE_LISTXATTR,
        FUSE_FALLOCATE, FUSE_IOCTL, FUSE_BMAP, FUSE_GETLK, FUSE_SETLK, FUSE_SETLKW, FUSE_FSYNCDIR, FUSE_FSYNC,
#if FUSE_KERNEL_MINOR_VERSION >= 23
        FUSE_RENAME2,
#endif
#if FUSE_KERNEL_MINOR_VERSION >= 31
        FUSE_SETUPMAPPING, FUSE_REMOVEMAPPING, FUSE_COPY_FILE_RANGE,
#endif
        FUSE_READDIRPLUS, UINT32_MAX };
    for (size_t i = 0; i < sizeof(opcodes)/sizeof(*opcodes); ++i)
        CHECK(expect(f, opcodes[i], f->file_node, NULL, 0, EOPNOTSUPP) == 0);
    const uint32_t flags[] = {O_CREAT | O_EXCL | O_WRONLY, O_EXCL | O_TRUNC | O_WRONLY, O_PATH,
        O_RDWR | O_DIRECT, O_RDWR | O_SYNC, O_RDWR | O_DIRECTORY};
    for (size_t i = 0; i < sizeof(flags)/sizeof(*flags); ++i)
        CHECK(opened(f, f->file_node, 0, flags[i], EOPNOTSUPP, NULL) == 0);
    CHECK(opened(f, f->file_node, 0, O_RDONLY | O_TRUNC, EACCES, NULL) == 0);
    CHECK(opened(f, f->system_node, 1, O_RDWR, EACCES, NULL) == 0);
    CHECK(opened(f, f->system_node, 1, O_RDONLY | O_CREAT, EOPNOTSUPP, NULL) == 0);
    struct fuse_setattr_in set = { .valid = FATTR_SIZE | FATTR_MODE };
    const uint32_t attributes[] = {FATTR_MODE, FATTR_UID, FATTR_GID, FATTR_ATIME, FATTR_MTIME};
    for (size_t i = 0; i < sizeof(attributes)/sizeof(*attributes); ++i) {
        set.valid = FATTR_SIZE | attributes[i];
        CHECK(expect(f, FUSE_SETATTR, f->file_node, &set, sizeof(set), EOPNOTSUPP) == 0);
    }
    set.valid = FATTR_SIZE;
    CHECK(expect(f, FUSE_SETATTR, f->system_node, &set, sizeof(set), EOPNOTSUPP) == 0);
    CHECK(expect(f, FUSE_READ, f->file_node, NULL, 0, EINVAL) == 0);
    CHECK(writing(f, fh, INT64_MAX, 0, EOVERFLOW, 0) == 0 && IMAGE(f->file, "abcdef"));
    struct fuse_write_in write = { .fh = fh, .size = 2 };
    CHECK(expect(f, FUSE_WRITE, f->file_node, &write, sizeof(write), EINVAL) == 0);
    write.size = AJIU_WRITE_MAX_SIZE + 1;
    CHECK(expect(f, FUSE_WRITE, f->file_node, &write, sizeof(write), EINVAL) == 0);
    CHECK(expect(f, FUSE_LOOKUP, f->system_node, "pipe", 5, EOPNOTSUPP) == 0);
    CHECK(expect(f, FUSE_LOOKUP, f->system_node, "hardlinked", 11, EOPNOTSUPP) == 0);
    CHECK(expect(f, FUSE_LOOKUP, f->system_node, "setid", 6, EOPNOTSUPP) == 0 && !f->reviews);
    return 0;
}

static int node_limits(struct fixture *f)
{
    CHECK(boot(f) == 0);
    uint64_t nodes[AJIU_HOST_VIEW_NODE_LIMIT];
    for (size_t i = 0; i < AJIU_HOST_VIEW_NODE_LIMIT; ++i) {
        char name[32]; snprintf(name, sizeof(name), "entry-%zu", i);
        int fd = openat(f->system, name, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
        CHECK(fd >= 0); close(fd);
    }
    size_t available = AJIU_HOST_VIEW_NODE_LIMIT - 3;
    for (size_t i = 0; i < available; ++i) {
        char name[32]; snprintf(name, sizeof(name), "entry-%zu", i);
        CHECK(lookup(f, f->system_node, name, &nodes[i]) == 0);
    }
    char next[32]; snprintf(next, sizeof(next), "entry-%zu", available);
    CHECK(expect(f, FUSE_LOOKUP, f->system_node, next, strlen(next) + 1, ENFILE) == 0);
    struct fuse_forget_in forget = { .nlookup = 1 }; unsigned int replies = f->replies;
    CHECK(deliver(f, FUSE_FORGET, nodes[0], &forget, sizeof(forget)) == 0 && f->replies == replies);
    uint64_t replacement;
    CHECK(lookup(f, f->system_node, next, &replacement) == 0 && replacement != nodes[0]);
    struct fuse_getattr_in get = {0};
    CHECK(expect(f, FUSE_GETATTR, nodes[0], &get, sizeof(get), ENOENT) == 0);
    uint64_t fh;
    CHECK(opened(f, f->file_node, 0, O_RDWR, 0, &fh) == 0 && writing(f, fh, 0, 0, 0, 0) == 0);
    CHECK(deliver(f, FUSE_FORGET, f->file_node, &forget, sizeof(forget)) == 0);
    CHECK(finish(f, 1, 0) == 0 && IMAGE(f->file, "X\0cdef"));
    struct fuse_release_in release = { .fh = fh };
    CHECK(expect(f, FUSE_RELEASE, f->file_node, &release, sizeof(release), 0) == 0);
    CHECK(expect(f, FUSE_GETATTR, f->file_node, &get, sizeof(get), ENOENT) == 0);
    struct { struct fuse_batch_forget_in in; struct fuse_forget_one one[2]; } batch = {
        .in = { .count = 2 }, .one = {{ .nodeid = nodes[1], .nlookup = 1 }, { .nodeid = nodes[2], .nlookup = 1 }}
    };
    replies = f->replies;
    CHECK(deliver(f, FUSE_BATCH_FORGET, 0, &batch, sizeof(batch)) == 0 && f->replies == replies);
    CHECK(lookup(f, f->system_node, "entry-1", &replacement) == 0 && replacement != nodes[1]);
    return 0;
}

static int handle_limits(struct fixture *f)
{
    CHECK(boot(f) == 0);
    uint64_t handles[AJIU_HOST_VIEW_HANDLE_LIMIT];
    for (size_t i = 0; i + 1 < AJIU_HOST_VIEW_HANDLE_LIMIT; ++i)
        CHECK(opened(f, f->file_node, 0, O_RDWR, 0, &handles[i]) == 0);
    struct fuse_open_in in = { .flags = O_WRONLY | O_TRUNC };
    CHECK(awaited(f, FUSE_OPEN, f->file_node, &in, sizeof(in), 0, 0, "/system/config") == 0);
    CHECK(opened(f, f->file_node, 0, O_RDONLY, EMFILE, NULL) == 0);
    CHECK(finish(f, 0, EACCES) == 0);
    CHECK(opened(f, f->file_node, 0, O_RDWR, 0, &handles[AJIU_HOST_VIEW_HANDLE_LIMIT - 1]) == 0);
    CHECK(opened(f, f->file_node, 0, O_WRONLY | O_TRUNC, EMFILE, NULL) == 0 && IMAGE(f->file, "abcdef"));
    struct fuse_release_in release = { .fh = handles[0] };
    CHECK(expect(f, FUSE_RELEASE, f->file_node, &release, sizeof(release), 0) == 0);
    uint64_t replacement;
    CHECK(opened(f, f->file_node, 0, O_RDWR, 0, &replacement) == 0 && replacement != handles[0]);
    CHECK(writing(f, handles[0], 0, 0, EBADF, 0) == 0);
    return 0;
}

static int constructors(struct fixture *f)
{
    CHECK(!ajiu_review_view_create_directory(f->root, 0, &f->io) && errno == EINVAL);
    CHECK(!ajiu_review_view_create_directory(f->root, 120001, &f->io) && errno == EINVAL);
    CHECK(!ajiu_review_view_create_directory(f->root, WAIT_MS, NULL) && errno == EINVAL);
    CHECK(!ajiu_review_view_create_directory(-1, WAIT_MS, &f->io) && errno == EBADF);
    CHECK(!ajiu_review_view_create_directory(f->file, WAIT_MS, &f->io) && errno == ENOTDIR);
#ifdef AJIU_HOST_VIEW_TEST_WRAPPERS
    deny_openat2 = 1;
    CHECK(!ajiu_review_view_create_directory(f->root, WAIT_MS, &f->io) && errno == ENOSYS);
    deny_openat2 = 0;
    omitted_statx = STATX_ATIME;
    CHECK(boot(f) == 0);
    omitted_statx = STATX_INO;
    CHECK(!ajiu_review_view_create_directory(f->root, WAIT_MS, &f->io) && errno == EOPNOTSUPP);
    omitted_statx = 0;
    fake_filesystem = PROC_SUPER_MAGIC;
    CHECK(attach(f) == 0);
    uint32_t init[16] = {7, 40, 0, UINT32_MAX};
    CHECK(expect(f, FUSE_INIT, 0, init, sizeof(init), 0) == 0);
    CHECK(expect(f, FUSE_LOOKUP, FUSE_ROOT_ID, "system", 7, EOPNOTSUPP) == 0);
    fake_filesystem = 0;
#endif
    CHECK(boot(f) == 0);
    return 0;
}

static int filesystem_policy(struct fixture *f)
{
    CHECK(boot(f) == 0);
#ifdef AJIU_HOST_VIEW_TEST_WRAPPERS
    fake_filesystem = 0xe0f5e1e2U;
    uint64_t fh;
    CHECK(opened(f, f->file_node, 0, O_RDONLY, 0, &fh) == 0 && read_file(f, f->file_node, fh, "abcdef", 6) == 0);
    CHECK(opened(f, f->file_node, 0, O_WRONLY, EROFS, NULL) == 0);
    struct fuse_setattr_in set = { .valid = FATTR_SIZE };
    CHECK(expect(f, FUSE_SETATTR, f->file_node, &set, sizeof(set), EROFS) == 0 && IMAGE(f->file, "abcdef"));
    fake_filesystem = SQUASHFS_MAGIC;
    CHECK(opened(f, f->file_node, 0, O_RDONLY, 0, &fh) == 0);
    CHECK(opened(f, f->file_node, 0, O_WRONLY | O_TRUNC, EROFS, NULL) == 0);
    fake_filesystem = 0;
    CHECK(opened(f, f->file_node, 0, O_WRONLY, 0, &fh) == 0 && writing(f, fh, 0, 0, 0, 0) == 0);
    fake_filesystem = PROC_SUPER_MAGIC;
    CHECK(finish(f, 1, EOPNOTSUPP) == 0 && IMAGE(f->file, "abcdef"));
    fake_filesystem = 0;
#endif
    return 0;
}

static int clean_directory(int fd)
{
    int copy = openat(fd, ".", O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
    CHECK(copy >= 0);
    DIR *dir = fdopendir(copy); CHECK(dir);
    struct dirent *entry;
    int result = 0;
    while ((entry = readdir(dir))) {
        if (!strcmp(entry->d_name, ".") || !strcmp(entry->d_name, "..")) continue;
        struct stat st;
        if (fstatat(fd, entry->d_name, &st, AT_SYMLINK_NOFOLLOW) < 0) { result = -1; break; }
        if (S_ISDIR(st.st_mode)) {
            int child = openat(fd, entry->d_name, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
            if (child < 0 || clean_directory(child) < 0) { if (child >= 0) close(child); result = -1; break; }
            close(child);
            if (unlinkat(fd, entry->d_name, AT_REMOVEDIR) < 0) { result = -1; break; }
        } else if (unlinkat(fd, entry->d_name, 0) < 0) { result = -1; break; }
    }
    closedir(dir);
    return result;
}

static int seed_file(int parent, const char *name, const char *bytes)
{
    int fd = openat(parent, name, O_RDWR | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
    if (fd < 0) return -1;
    if (pwrite(fd, bytes, strlen(bytes), 0) != (ssize_t)strlen(bytes)) { int saved = errno; close(fd); errno = saved; return -1; }
    return fd;
}

static int seed(struct fixture *f)
{
    const char *roots[] = {"system", "system_ext", "vendor", "product", "odm", "oem", "apex", "metadata", "persist", "data"};
    for (size_t i = 0; i < sizeof(roots)/sizeof(*roots); ++i) CHECK(mkdirat(f->root, roots[i], 0700) == 0);
    f->system = openat(f->root, "system", O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    f->data = openat(f->root, "data", O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    CHECK(f->system >= 0 && f->data >= 0);
    const char *data[] = {"system", "misc", "property", "user", "data", "adb", "credentials"};
    for (size_t i = 0; i < sizeof(data)/sizeof(*data); ++i) CHECK(mkdirat(f->data, data[i], 0700) == 0);
    f->file = seed_file(f->system, "config", "abcdef");
    f->sibling = seed_file(f->system, "sibling", "sibling");
    f->chinese = seed_file(f->system, CHINESE, "Chinese");
    CHECK(f->file >= 0 && f->sibling >= 0 && f->chinese >= 0);
    int fd = seed_file(f->system, "hardlinked", "hardlinked"); CHECK(fd >= 0); close(fd);
    CHECK(linkat(f->system, "hardlinked", f->system, "alias", 0) == 0);
    fd = seed_file(f->system, "setid", "setid"); CHECK(fd >= 0);
    CHECK(fchmod(fd, 04600) == 0); close(fd);
    CHECK(mkfifoat(f->system, "pipe", 0600) == 0);
    return 0;
}

static int credentials_policy(struct fixture *f)
{
    CHECK(boot(f) == 0);
    int misc = openat(f->data, "misc", O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    int system = openat(f->data, "system", O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    CHECK(misc >= 0 && system >= 0);
    const char *private_trees[] = {"keystore", "vold", "gatekeeper", "credstore", "keychain"};
    const char *private_files[] = {"locksettings.db", "locksettings.db-wal", "locksettings.db-shm", "password.key",
        "gesture.key", "gatekeeper.password.key", "gatekeeper.pattern.key"};
    uint64_t data_node, misc_node, system_node;
    CHECK(lookup(f, FUSE_ROOT_ID, "data", &data_node) == 0 && lookup(f, data_node, "misc", &misc_node) == 0 &&
        lookup(f, data_node, "system", &system_node) == 0);
    for (size_t i = 0; i < sizeof(private_trees)/sizeof(*private_trees); ++i) {
        CHECK(mkdirat(misc, private_trees[i], 0700) == 0);
        CHECK(expect(f, FUSE_LOOKUP, misc_node, private_trees[i], strlen(private_trees[i]) + 1, ENOENT) == 0);
        char target[128], name[32];
        snprintf(target, sizeof(target), "/data/misc/%s/key", private_trees[i]);
        snprintf(name, sizeof(name), "tree-link-%zu", i);
        CHECK(symlinkat(target, f->system, name) == 0);
        uint64_t link;
        CHECK(lookup(f, f->system_node, name, &link) == 0 && expect(f, FUSE_READLINK, link, NULL, 0, EACCES) == 0);
    }
    for (size_t i = 0; i < sizeof(private_files)/sizeof(*private_files); ++i) {
        int fd = seed_file(system, private_files[i], "fixture"); CHECK(fd >= 0); close(fd);
        CHECK(expect(f, FUSE_LOOKUP, system_node, private_files[i], strlen(private_files[i]) + 1, ENOENT) == 0);
        char target[128], name[32];
        snprintf(target, sizeof(target), "../data/system/%s", private_files[i]);
        snprintf(name, sizeof(name), "file-link-%zu", i);
        CHECK(symlinkat(target, f->system, name) == 0);
        uint64_t link;
        CHECK(lookup(f, f->system_node, name, &link) == 0 && expect(f, FUSE_READLINK, link, NULL, 0, EACCES) == 0);
    }
    uint64_t fh;
    CHECK(opened(f, misc_node, 1, O_RDONLY, 0, &fh) == 0);
    struct fuse_read_in read = { .fh = fh, .size = 4096 };
    CHECK(expect(f, FUSE_READDIR, misc_node, &read, sizeof(read), 0) == 0);
    for (size_t i = 0; i < sizeof(private_trees)/sizeof(*private_trees); ++i)
        CHECK(!memmem(f->body, f->last.len - sizeof(f->last), private_trees[i], strlen(private_trees[i])));
    CHECK(opened(f, system_node, 1, O_RDONLY, 0, &fh) == 0); read.fh = fh;
    CHECK(expect(f, FUSE_READDIR, system_node, &read, sizeof(read), 0) == 0);
    for (size_t i = 0; i < sizeof(private_files)/sizeof(*private_files); ++i)
        CHECK(!memmem(f->body, f->last.len - sizeof(f->last), private_files[i], strlen(private_files[i])));
    CHECK(mkdirat(misc, "keystore-backup", 0700) == 0);
    uint64_t allowed;
    CHECK(lookup(f, misc_node, "keystore-backup", &allowed) == 0);
    int fd = seed_file(system, "locksettings.db.backup", "ordinary"); CHECK(fd >= 0);
    CHECK(lookup(f, system_node, "locksettings.db.backup", &allowed) == 0);
    CHECK(opened(f, allowed, 0, O_RDONLY, 0, &fh) == 0 && read_file(f, allowed, fh, "ordinary", 8) == 0);
    CHECK(!f->reviews);
    close(fd); close(misc); close(system);
    return 0;
}

static int utf8_review_and_nested_move(struct fixture *f)
{
    CHECK(boot(f) == 0);
    uint64_t node, fh;
    CHECK(lookup(f, f->system_node, CHINESE, &node) == 0 && opened(f, node, 0, O_WRONLY, 0, &fh) == 0);
    struct { struct fuse_write_in in; char bytes[2]; } write = {
        .in = { .fh = fh, .offset = 1, .size = 2, .flags = O_WRONLY }, .bytes = {'X', 0}
    };
    size_t length = sizeof(write.in) + sizeof(write.bytes);
    CHECK(awaited(f, FUSE_WRITE, node, &write, length, 1, 2, "/system/" CHINESE) == 0);
    CHECK(finish(f, 0, EACCES) == 0 && IMAGE(f->chinese, "Chinese"));
    CHECK(awaited(f, FUSE_WRITE, node, &write, length, 1, 2, "/system/" CHINESE) == 0);
    CHECK(finish(f, 1, 0) == 0 && IMAGE(f->chinese, "CX\0nese"));
    CHECK(mkdirat(f->system, "nested", 0700) == 0);
    int nested = openat(f->system, "nested", O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    CHECK(nested >= 0);
    int child = seed_file(nested, "config", "nested"); CHECK(child >= 0);
    uint64_t directory;
    CHECK(lookup(f, f->system_node, "nested", &directory) == 0 && lookup(f, directory, "config", &node) == 0);
    CHECK(opened(f, node, 0, O_WRONLY, 0, &fh) == 0);
    write.in.fh = fh;
    CHECK(awaited(f, FUSE_WRITE, node, &write, length, 1, 2, "/system/nested/config") == 0);
    CHECK(renameat(f->system, "nested", f->data, "moved-child") == 0 && mkdirat(f->system, "nested", 0700) == 0);
    CHECK(finish(f, 1, ESTALE) == 0 && IMAGE(child, "nested") && IMAGE(f->file, "abcdef"));
    close(child); close(nested);
    return 0;
}

static int path_limits(struct fixture *f)
{
    CHECK(boot(f) == 0);
    char component[AJIU_WRITE_COMPONENT_MAX_BYTES + 2];
    memset(component, 'p', sizeof(component)); component[sizeof(component) - 1] = 0;
    CHECK(expect(f, FUSE_LOOKUP, f->system_node, component, sizeof(component), EINVAL) == 0);
    component[AJIU_WRITE_COMPONENT_MAX_BYTES] = 0;
    int parent = dup(f->system); CHECK(parent >= 0);
    uint64_t node = f->system_node;
    char label[AJIU_WRITE_PATH_MAX_BYTES + 1] = "/system";
    for (size_t i = 0; i < 15; ++i) {
        CHECK(mkdirat(parent, component, 0700) == 0);
        int child = openat(parent, component, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
        CHECK(child >= 0); close(parent); parent = child;
        CHECK(lookup(f, node, component, &node) == 0);
        size_t n = strlen(label);
        label[n++] = '/'; memcpy(label + n, component, strlen(component) + 1);
    }
    size_t remaining = AJIU_WRITE_PATH_MAX_BYTES - strlen(label) - 1;
    CHECK(remaining == 247);
    component[remaining] = 'p'; component[remaining + 1] = 0;
    CHECK(expect(f, FUSE_LOOKUP, node, component, strlen(component) + 1, ENAMETOOLONG) == 0);
    component[remaining] = 0;
    size_t n = strlen(label);
    label[n++] = '/'; memcpy(label + n, component, strlen(component) + 1);
    CHECK(strlen(label) == AJIU_WRITE_PATH_MAX_BYTES);
    unsigned char wire[AJIU_WRITE_REVIEW_FIXED_BYTES + AJIU_WRITE_PATH_MAX_BYTES];
    struct ajiu_write_review review = { .id = 1, .op = AJIU_WRITE_TRUNCATE,
        .path = (const unsigned char *)label, .path_length = strlen(label) };
    size_t encoded;
    CHECK(ajiu_encode_write_review(wire, sizeof(wire), &review, &encoded) == 0 && encoded == sizeof(wire));
    int fd = seed_file(parent, component, "limit");
#ifdef AJIU_HOST_VIEW_TEST_WRAPPERS
    if (fd < 0 && errno == ENAMETOOLONG && emulate_openat2) {
        close(parent);
        puts("SKIP: PRoot expands the fixture prefix past PATH_MAX; the 4095-byte file roundtrip requires a native host.");
        return 77;
    }
#endif
    CHECK(fd >= 0);
    uint64_t file;
    CHECK(lookup(f, node, component, &file) == 0);
    uint64_t fh;
    CHECK(opened(f, file, 0, O_WRONLY, 0, &fh) == 0);
    struct { struct fuse_write_in in; char byte; } write = { .in = { .fh = fh, .size = 1, .flags = O_WRONLY }, .byte = 'L' };
    CHECK(awaited(f, FUSE_WRITE, file, &write, sizeof(write.in) + 1, 0, 1, label) == 0);
    CHECK(finish(f, 1, 0) == 0 && IMAGE(fd, "Limit"));
    component[remaining] = 'p'; component[remaining + 1] = 0;
    CHECK(expect(f, FUSE_LOOKUP, node, component, strlen(component) + 1, ENAMETOOLONG) == 0);
    close(fd); close(parent);
    return 0;
}

static int run(int (*test)(struct fixture *))
{
    const char *tmpdir = getenv("TMPDIR");
    if (!tmpdir || !*tmpdir) tmpdir = "/tmp";
    char temp[PATH_MAX];
    int n = snprintf(temp, sizeof(temp), "%s/ajiu-host-view-XXXXXX", tmpdir);
    CHECK(n > 0 && (size_t)n < sizeof(temp) && mkdtemp(temp));
    struct fixture f = { .root = -1, .system = -1, .data = -1, .file = -1, .sibling = -1, .chinese = -1, .now = 100 };
    f.root = open(temp, O_PATH | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    f.io = (struct ajiu_review_view_io){ .context = &f, .reply = reply, .review = review };
    int result = -1;
    if (f.root >= 0 && seed(&f) == 0) result = test(&f);
    else perror("temporary host fixture");
    ajiu_review_view_destroy(f.view);
#ifdef AJIU_HOST_VIEW_TEST_WRAPPERS
    fake_filesystem = 0; deny_openat2 = 0; omitted_statx = 0;
#endif
    int fds[] = {f.file, f.sibling, f.chinese, f.system, f.data};
    for (size_t i = 0; i < sizeof(fds)/sizeof(*fds); ++i) if (fds[i] >= 0) close(fds[i]);
    if (f.root >= 0) { if (clean_directory(f.root) < 0) { perror("clean fixture"); result = -1; } close(f.root); }
    if (rmdir(temp) < 0) { perror("rmdir fixture"); result = -1; }
    return result;
}

int main(void)
{
#ifdef AJIU_HOST_VIEW_TEST_WRAPPERS
    emulate_openat2 = getenv("AJIU_TEST_OPENAT2_EMULATION") != NULL;
    if (emulate_openat2) puts("TEST-ONLY openat2 emulation enabled; actual host openat2 validation is still required.");
    else puts("Host test uses actual openat2; synthetic filesystem tests use fstatfs wrapping.");
#else
    puts("Host test uses actual openat2; synthetic filesystem injection is not enabled.");
#endif
    const struct { const char *name; int (*test)(struct fixture *); } cases[] = {
        {"constructor authority and fail-closed prerequisites", constructors},
        {"dynamic UTF8 lookup, read and fixed namespace policy", namespace_read},
        {"virtual parents, readdir metadata and offsets", directory_io},
        {"frozen writes, single pending, rejection and replay", decisions},
        {"O_TRUNC open decision then independent write", truncate_open},
        {"ftruncate and non-atomic SETATTR fallback", truncate_setattr},
        {"append freezes EOF and rechecks before approval", append_write},
        {"append plus atomic truncation and cache refusal", append_truncate_open},
        {"target replacement during review", target_replacement},
        {"ancestor replacement during atomic OPEN review", ancestor_replacement},
        {"ancestor rename before read", ancestor_read},
        {"UTF8 symlinks, absolute rewriting and private-path refusal", symlinks},
        {"timeout, interrupt, release and disconnect", lifecycle},
        {"callback failure, destroy and no retry after applied write", lost_channels},
        {"truncated envelopes, reused ID and clock rollback", malformed},
        {"unsupported operations, file types and malformed payloads", unsupported},
        {"bounded node table, FORGET and pending lifetime", node_limits},
        {"bounded handles and atomic OPEN reservation", handle_limits},
        {"ordinary storage, read-only images and pseudo refusal", filesystem_policy},
        {"credential subtree and exact-file policy in lookup, readdir and links", credentials_policy},
        {"UTF8 review labels and nested ancestor replacement", utf8_review_and_nested_move},
        {"255-byte components and 4095-byte review paths", path_limits}
    };
    size_t passed = 0, skipped = 0, count = sizeof(cases)/sizeof(*cases);
    for (size_t i = 0; i < count; ++i) {
        int result = run(cases[i].test);
        printf("%s: %s\n", result == 0 ? "PASS" : result == 77 ? "SKIP" : "FAIL", cases[i].name);
        passed += result == 0; skipped += result == 77;
    }
    printf("Host directory view (synthetic FUSE, TMPDIR files): %zu/%zu groups passed, %zu skipped.\n", passed, count, skipped);
    return passed + skipped == count ? 0 : 1;
}
