#define _GNU_SOURCE
#define _FILE_OFFSET_BITS 64
#include "runtime_review_view.h"

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#define CHECK(e) do { if (!(e)) { fprintf(stderr, "%s:%d: %s (errno %d)\n", __func__, __LINE__, #e, errno); return -1; } } while (0)
#define IMAGE(fd, literal) image((fd), (literal), sizeof(literal) - 1)
enum { WAIT_MS = 50 };
struct fixture {
    struct ajiu_review_view *v;
    struct ajiu_review_view_io io;
    struct fuse_out_header last, previous;
    unsigned char body[AJIU_WRITE_MAX_SIZE], wire[AJIU_WRITE_REVIEW_FIXED_BYTES + AJIU_WRITE_PATH_MAX_BYTES];
    unsigned char packet[1 + sizeof(struct fuse_in_header) + sizeof(struct fuse_write_in) + AJIU_WRITE_MAX_SIZE + 1];
    struct ajiu_write_review review;
    char name[64], label[128];
    uint64_t seq, node, waiting;
    int64_t now, deadline;
    unsigned int replies, reviews;
    int dir, a, b, fail_reply, fail_review;
};

static int reply(void *ctx, const struct fuse_out_header *h, const void *body, size_t n)
{
    struct fixture *f = ctx;
    CHECK(n <= sizeof(f->body) && h->len == sizeof(*h) + n && h->unique && (!h->error || !n));
    f->previous = f->last; f->last = *h; ++f->replies;
    if (n) memcpy(f->body, body, n);
    return f->fail_reply ? -1 : 0;
}

static int review(void *ctx, const struct ajiu_write_review *r, int64_t deadline)
{
    struct fixture *f = ctx;
    size_t n;
    ++f->reviews; f->deadline = deadline;
    CHECK(ajiu_encode_write_review(f->wire, sizeof(f->wire), r, &n) == 0);
    CHECK(ajiu_decode_write_review(f->wire, n, &f->review) == 0);
    return f->fail_review ? -1 : 0;
}

static int image(int fd, const void *data, size_t n)
{
    unsigned char buf[32]; struct stat st;
    return n <= sizeof(buf) && fstat(fd, &st) == 0 && st.st_size == (off_t)n &&
        pread(fd, buf, n, 0) == (ssize_t)n && !memcmp(buf, data, n);
}

static int attach(struct fixture *f, int flags)
{
    ajiu_review_view_destroy(f->v); f->v = NULL;
    int parent = dup(f->dir), fd = openat(f->dir, f->name, flags | O_NOFOLLOW | O_CLOEXEC);
    CHECK(parent >= 0 && fd >= 0);
    char name[sizeof(f->name)], label[sizeof(f->label)];
    strcpy(name, f->name); strcpy(label, f->label);
    f->v = ajiu_review_view_create(parent, name, fd, label, WAIT_MS, &f->io);
    int saved = errno;
    CHECK(dup2(f->b, fd) == fd && dup2(f->b, parent) == parent);
    close(fd); close(parent);
    memset(name, 0, sizeof(name)); memset(label, 0, sizeof(label));
    errno = saved;
    CHECK(f->v);
    return 0;
}

static int deliver(struct fixture *f, uint32_t op, uint64_t node, const void *data, size_t n)
{
    struct fuse_in_header h = { .len = (uint32_t)(sizeof(h) + n), .opcode = op, .nodeid = node, .unique = ++f->seq };
    CHECK(sizeof(h) + n < sizeof(f->packet));
    unsigned char *p = f->packet + 1; /* The API must not require aligned transport memory. */
    memcpy(p, &h, sizeof(h));
    if (n) memcpy(p + sizeof(h), data, n);
    return ajiu_review_view_request(f->v, p, h.len, f->now);
}

static int expect(struct fixture *f, uint32_t op, uint64_t node, const void *data, size_t n, int error)
{
    unsigned int before = f->replies, reviews = f->reviews;
    CHECK(deliver(f, op, node, data, n) == 0);
    if (f->replies != before + 1 || f->last.unique != f->seq || f->last.error != -error || f->reviews != reviews) {
        fprintf(stderr, "opcode %u: reply error %d, expected %d; replies +%u, reviews +%u\n",
                op, f->last.error, -error, f->replies - before, f->reviews - reviews); return -1;
    }
    return 0;
}

#define BODY(f, value) do { CHECK((f)->last.len == sizeof((f)->last) + sizeof(value)); memcpy(&(value), (f)->body, sizeof(value)); } while (0)

static int initialize(struct fixture *f, uint32_t offered)
{
    uint32_t init[16] = {7, 40, 1048576, offered, UINT32_MAX};
    CHECK(expect(f, FUSE_INIT, 0, init, sizeof(init), 0) == 0);
    struct fuse_init_out out; BODY(f, out);
    CHECK(out.major == 7 && out.minor == 23 && out.flags == (offered & (FUSE_BIG_WRITES | FUSE_ATOMIC_O_TRUNC)));
    CHECK(out.max_write == AJIU_WRITE_MAX_SIZE && out.max_readahead == 0);
#if FUSE_KERNEL_MINOR_VERSION >= 36
    CHECK(out.flags2 == 0);
#endif
    CHECK(expect(f, FUSE_LOOKUP, FUSE_ROOT_ID, f->name, strlen(f->name) + 1, 0) == 0);
    struct fuse_entry_out entry; BODY(f, entry);
    CHECK(entry.nodeid != 0 && entry.nodeid != FUSE_ROOT_ID && entry.attr.ino == entry.nodeid);
    CHECK(!entry.entry_valid && !entry.entry_valid_nsec && !entry.attr_valid && !entry.attr_valid_nsec);
    CHECK(S_ISREG(entry.attr.mode) && entry.attr.nlink == 1 && entry.attr.rdev == 0);
    f->node = entry.nodeid;
    return 0;
}

static int boot(struct fixture *f, int flags) { CHECK(attach(f, flags) == 0); return initialize(f, UINT32_MAX); }

static int opened(struct fixture *f, int dir, uint32_t flags, int error, uint64_t *fh)
{
    struct fuse_open_in in = { .flags = flags };
    CHECK(expect(f, dir ? FUSE_OPENDIR : FUSE_OPEN, dir ? FUSE_ROOT_ID : f->node, &in, sizeof(in), error) == 0);
    if (!error) {
        struct fuse_open_out out; BODY(f, out);
        CHECK(out.fh && out.open_flags == (dir ? 0U : FOPEN_DIRECT_IO));
        *fh = out.fh;
    }
    return 0;
}

static int awaited(struct fixture *f, uint32_t op, const void *data, size_t n, uint64_t offset, uint32_t size)
{
    unsigned int replies = f->replies, reviews = f->reviews; int64_t deadline;
    CHECK(deliver(f, op, f->node, data, n) == 0);
    CHECK(f->replies == replies && f->reviews == reviews + 1 && f->review.id != 0);
    CHECK(f->review.id == ajiu_review_view_pending(f->v, &deadline) && deadline == f->now + WAIT_MS && deadline == f->deadline);
    CHECK(f->review.offset == offset && f->review.size == size && f->review.path_length == strlen(f->label));
    CHECK(!memcmp(f->review.path, f->label, f->review.path_length));
    CHECK(f->review.op == (op == FUSE_WRITE ? AJIU_WRITE_PWRITE : AJIU_WRITE_TRUNCATE));
    f->waiting = f->seq;
    memset(f->packet, 0xee, sizeof(f->packet));
    return 0;
}

static int writing(struct fixture *f, uint64_t fh, uint64_t offset, uint32_t write_flags, int error)
{
    struct fuse_write_in in = { .fh = fh, .offset = offset, .size = 2, .write_flags = write_flags, .flags = O_WRONLY };
    unsigned char data[sizeof(in) + 2];
    memcpy(data, &in, sizeof(in)); memcpy(data + sizeof(in), "X\0", 2);
    return error ? expect(f, FUSE_WRITE, f->node, data, sizeof(data), error) :
                   awaited(f, FUSE_WRITE, data, sizeof(data), offset, 2);
}

static int finish(struct fixture *f, uint8_t allow, int error)
{
    struct ajiu_write_decision d = { .id = f->review.id, .allow_once = allow };
    unsigned char bytes[AJIU_WRITE_DECISION_BYTES];
    CHECK(ajiu_encode_write_decision(bytes, &d) == 0);
    CHECK(ajiu_decode_write_decision(bytes, sizeof(bytes), ajiu_review_view_pending(f->v, NULL), &d) == 0);
    unsigned int replies = f->replies;
    CHECK(ajiu_review_view_decide(f->v, d.id, d.allow_once, f->now) == 0);
    CHECK(f->replies == replies + 1 && f->last.unique == f->waiting && f->last.error == -error);
    CHECK(!ajiu_review_view_pending(f->v, NULL));
    return 0;
}

static int namespace_io(struct fixture *f)
{
    CHECK(attach(f, O_RDWR) == 0);
    struct fuse_getattr_in get = {0}; uint32_t init[] = {8, 0, 0, 0};
    CHECK(expect(f, FUSE_GETATTR, FUSE_ROOT_ID, &get, sizeof(get), EPROTO) == 0);
    CHECK(expect(f, FUSE_INIT, 0, init, 8, 0) == 0 && f->last.len == sizeof(f->last) + 8);
    uint32_t version[2]; memcpy(version, f->body, sizeof(version)); CHECK(version[0] == 7);
    init[0] = 7; init[1] = 22;
    CHECK(expect(f, FUSE_INIT, 0, init, sizeof(init), EPROTO) == 0);
    CHECK(initialize(f, UINT32_MAX) == 0);
    CHECK(expect(f, FUSE_INIT, 0, init, sizeof(init), EPROTO) == 0);
    const char *miss[] = {".", "..", "sibling", "../sibling", f->label};
    for (size_t i = 0; i < sizeof(miss)/sizeof(*miss); ++i)
        CHECK(expect(f, FUSE_LOOKUP, FUSE_ROOT_ID, miss[i], strlen(miss[i]) + 1, ENOENT) == 0);
    CHECK(expect(f, FUSE_LOOKUP, FUSE_ROOT_ID, f->name, strlen(f->name), ENOENT) == 0);
    CHECK(expect(f, FUSE_LOOKUP, f->node, "x", 2, ENOTDIR) == 0);
    struct fuse_attr_out attr;
    CHECK(expect(f, FUSE_GETATTR, FUSE_ROOT_ID, &get, sizeof(get), 0) == 0); BODY(f, attr);
    CHECK(S_ISDIR(attr.attr.mode) && attr.attr.ino == FUSE_ROOT_ID);
    uint64_t fh, dh; CHECK(opened(f, 0, O_RDONLY, 0, &fh) == 0 && opened(f, 1, O_RDONLY | O_DIRECTORY, 0, &dh) == 0);
    get.getattr_flags = FUSE_GETATTR_FH; get.fh = fh;
    CHECK(expect(f, FUSE_GETATTR, f->node, &get, sizeof(get), 0) == 0); BODY(f, attr);
    CHECK(attr.attr.size == 6 && (attr.attr.mode & 0111) == 0);
    struct fuse_read_in read = { .fh = fh, .offset = 2, .size = 3 };
    CHECK(expect(f, FUSE_READ, f->node, &read, sizeof(read), 0) == 0 && f->last.len == sizeof(f->last) + 3);
    CHECK(!memcmp(f->body, "cde", 3)); read.offset = 6;
    CHECK(expect(f, FUSE_READ, f->node, &read, sizeof(read), 0) == 0 && f->last.len == sizeof(f->last));
    read = (struct fuse_read_in){ .fh = dh, .size = 512 };
    CHECK(expect(f, FUSE_READDIR, FUSE_ROOT_ID, &read, sizeof(read), 0) == 0);
    const char *names[] = {".", "..", f->name}; size_t pos = 0;
    for (size_t i = 0; i < 3; ++i) {
        struct fuse_dirent d; CHECK(sizeof(f->last) + pos + sizeof(d) <= f->last.len);
        memcpy(&d, f->body + pos, FUSE_NAME_OFFSET);
        CHECK(d.off == i + 1 && d.ino == (i == 2 ? f->node : FUSE_ROOT_ID) && d.type == (i == 2 ? DT_REG : DT_DIR));
        CHECK(d.namelen == strlen(names[i]) && !memcmp(f->body + pos + FUSE_NAME_OFFSET, names[i], d.namelen));
        pos += FUSE_DIRENT_SIZE(&d);
    }
    CHECK(f->last.len == sizeof(f->last) + pos);
    read.offset = 2; read.size = 8;
    CHECK(expect(f, FUSE_READDIR, FUSE_ROOT_ID, &read, sizeof(read), 0) == 0 && f->last.len == sizeof(f->last));
    read.size = 512; CHECK(expect(f, FUSE_READDIR, FUSE_ROOT_ID, &read, sizeof(read), 0) == 0);
    CHECK(!memcmp(f->body + FUSE_NAME_OFFSET, f->name, strlen(f->name))); read.offset = 3;
    CHECK(expect(f, FUSE_READDIR, FUSE_ROOT_ID, &read, sizeof(read), 0) == 0 && f->last.len == sizeof(f->last));
    struct fuse_forget_in forget = { .nlookup = 1 }; unsigned int before = f->replies;
    CHECK(deliver(f, FUSE_FORGET, f->node, &forget, sizeof(forget)) == 0 && f->replies == before);
    struct { struct fuse_in_header h; struct fuse_forget_in arg; } no_id = {
        .h = { .len = sizeof(no_id), .opcode = FUSE_FORGET, .nodeid = f->node }, .arg = forget
    };
    CHECK(ajiu_review_view_request(f->v, &no_id, sizeof(no_id), f->now) == 0 && f->replies == before);
    struct fuse_release_in release = { .fh = dh };
    CHECK(expect(f, FUSE_RELEASEDIR, FUSE_ROOT_ID, &release, sizeof(release), 0) == 0);
    CHECK(expect(f, FUSE_READDIR, FUSE_ROOT_ID, &read, sizeof(read), EBADF) == 0);
    release.fh = fh; CHECK(expect(f, FUSE_RELEASE, f->node, &release, sizeof(release), 0) == 0);
    CHECK(opened(f, 0, O_RDWR, 0, &dh) == 0 && dh != fh);
    read.fh = fh; CHECK(expect(f, FUSE_READ, f->node, &read, sizeof(read), EBADF) == 0);
    return 0;
}

static int authority(struct fixture *f)
{
    CHECK(!ajiu_review_view_create(f->dir, f->name, f->b, f->label, 1, &f->io));
    CHECK(!ajiu_review_view_create(f->dir, f->name, f->dir, f->label, 1, &f->io));
    const char *labels[] = {"", "x", "/", "/./x", "/s/../x", "/s//x", "/s/xx", "/s/x/", "/s\nx"};
    for (size_t i = 0; i < sizeof(labels)/sizeof(*labels); ++i)
        CHECK(!ajiu_review_view_create(f->dir, "x", f->a, labels[i], 1, &f->io) && errno == EINVAL);
    CHECK(symlinkat(f->name, f->dir, "link") == 0);
    CHECK(!ajiu_review_view_create(f->dir, "link", f->a, "/review/link", 1, &f->io));
    CHECK(unlinkat(f->dir, "link", 0) == 0 && linkat(f->dir, f->name, f->dir, "link", 0) == 0);
    CHECK(!ajiu_review_view_create(f->dir, f->name, f->a, f->label, 1, &f->io));
    CHECK(unlinkat(f->dir, "link", 0) == 0);
    int flags[] = { O_PATH, O_WRONLY | O_APPEND };
    for (size_t i = 0; i < 2; ++i) {
        int fd = openat(f->dir, f->name, flags[i] | O_NOFOLLOW | O_CLOEXEC); CHECK(fd >= 0);
        CHECK(!ajiu_review_view_create(f->dir, f->name, fd, f->label, 1, &f->io)); close(fd);
    }
    CHECK(boot(f, O_RDONLY) == 0);
    uint64_t fh;
    CHECK(opened(f, 0, O_WRONLY, EACCES, NULL) == 0 && opened(f, 0, O_RDWR, EACCES, NULL) == 0);
    CHECK(opened(f, 0, O_WRONLY | O_CREAT | O_TRUNC, EACCES, NULL) == 0 && IMAGE(f->a, "abcdef"));
    CHECK(opened(f, 0, O_RDONLY, 0, &fh) == 0 && writing(f, fh, 0, 0, EACCES) == 0);
    struct fuse_setattr_in set = { .valid = FATTR_SIZE, .size = 1 };
    CHECK(expect(f, FUSE_SETATTR, f->node, &set, sizeof(set), EACCES) == 0);
    struct fuse_access_in access = { .mask = W_OK };
    CHECK(expect(f, FUSE_ACCESS, f->node, &access, sizeof(access), EACCES) == 0);
    CHECK(boot(f, O_WRONLY) == 0);
    CHECK(opened(f, 0, O_RDONLY, EACCES, NULL) == 0 && opened(f, 0, O_RDWR, EACCES, NULL) == 0);
    CHECK(opened(f, 0, O_WRONLY, 0, &fh) == 0);
    struct fuse_read_in read = { .fh = fh, .size = 1 };
    CHECK(expect(f, FUSE_READ, f->node, &read, sizeof(read), EACCES) == 0);
    CHECK(writing(f, fh, 2, 0, 0) == 0 && finish(f, 0, EACCES) == 0);
    CHECK(boot(f, O_RDWR) == 0 && opened(f, 0, O_RDONLY, 0, &fh) == 0);
    set.valid |= FATTR_FH; set.fh = fh;
    CHECK(expect(f, FUSE_SETATTR, f->node, &set, sizeof(set), EACCES) == 0);
    CHECK(writing(f, fh, 0, 0, EACCES) == 0 && IMAGE(f->a, "abcdef"));
    return 0;
}

static int decisions(struct fixture *f)
{
    uint64_t fh; CHECK(boot(f, O_RDWR) == 0 && opened(f, 0, O_RDWR, 0, &fh) == 0);
    CHECK(writing(f, fh, 2, 0, 0) == 0 && IMAGE(f->a, "abcdef"));
    uint64_t id = f->review.id;
    CHECK(writing(f, fh, 0, 0, EBUSY) == 0);
    struct fuse_read_in read = { .fh = fh, .size = 6 };
    CHECK(expect(f, FUSE_READ, f->node, &read, sizeof(read), 0) == 0 && !memcmp(f->body, "abcdef", 6));
    CHECK(ajiu_review_view_decide(f->v, id + 1, 1, f->now) == -1 && errno == ESTALE);
    CHECK(ajiu_review_view_pending(f->v, NULL) == id && finish(f, 0, EACCES) == 0 && IMAGE(f->a, "abcdef"));
    CHECK(writing(f, fh, 2, FUSE_WRITE_LOCKOWNER, 0) == 0 && id != f->review.id);
    CHECK(ajiu_review_view_decide(f->v, id, 1, f->now) == -1 && errno == ESTALE);
    CHECK(IMAGE(f->a, "abcdef") && finish(f, 1, 0) == 0 && IMAGE(f->a, "abX\0ef"));
    struct fuse_write_out wrote; BODY(f, wrote); CHECK(wrote.size == 2);
    CHECK(pwrite(f->a, "cd", 2, 2) == 2);
    CHECK(ajiu_review_view_decide(f->v, f->review.id, 1, f->now) == -1 && errno == ESTALE && IMAGE(f->a, "abcdef"));
    struct fuse_setattr_in set = { .valid = FATTR_SIZE, .size = 0 };
    CHECK(awaited(f, FUSE_SETATTR, &set, sizeof(set), 0, 0) == 0 && IMAGE(f->a, "abcdef"));
    CHECK(finish(f, 0, EACCES) == 0 && IMAGE(f->a, "abcdef"));
    set.valid |= FATTR_FH | FATTR_LOCKOWNER; set.fh = fh; set.size = 3;
    CHECK(awaited(f, FUSE_SETATTR, &set, sizeof(set), 3, 0) == 0 && IMAGE(f->a, "abcdef"));
    CHECK(finish(f, 1, 0) == 0 && IMAGE(f->a, "abc"));
    struct fuse_attr_out attr; BODY(f, attr); CHECK(attr.attr.size == 3);
    CHECK(IMAGE(f->b, "sibling"));
    return 0;
}

static int reviewed_open(struct fixture *f)
{
    uint64_t first, other; CHECK(boot(f, O_RDWR) == 0 && opened(f, 0, O_CREAT | O_RDWR, 0, &first) == 0);
    struct fuse_open_in in = { .flags = O_CREAT | O_WRONLY | O_TRUNC };
    CHECK(awaited(f, FUSE_OPEN, &in, sizeof(in), 0, 0) == 0 && IMAGE(f->a, "abcdef"));
    CHECK(writing(f, first + 1, 0, 0, EBADF) == 0 && writing(f, first, 0, 0, EBUSY) == 0);
    CHECK(opened(f, 0, in.flags, EBUSY, NULL) == 0 && opened(f, 0, O_RDONLY, 0, &other) == 0);
    struct fuse_read_in rd = { .fh = other, .size = 6 };
    CHECK(expect(f, FUSE_READ, f->node, &rd, sizeof(rd), 0) == 0 && f->last.len == sizeof(f->last) + 6);
    CHECK(!memcmp(f->body, "abcdef", 6) && finish(f, 0, EACCES) == 0 && IMAGE(f->a, "abcdef"));
    uint64_t denied = f->review.id;
    CHECK(writing(f, first + 1, 0, 0, EBADF) == 0);
    CHECK(awaited(f, FUSE_OPEN, &in, sizeof(in), 0, 0) == 0 && denied != f->review.id);
    uint64_t id = f->review.id;
    /* A second OPEN reuses the transport buffer with a different access mode. */
    uint64_t parallel; CHECK(opened(f, 0, O_RDWR, 0, &parallel) == 0);
    CHECK(ajiu_review_view_decide(f->v, denied, 1, f->now) == -1 && errno == ESTALE && IMAGE(f->a, "abcdef"));
    CHECK(finish(f, 1, 0) == 0 && IMAGE(f->a, ""));
    struct fuse_open_out out; BODY(f, out);
    CHECK(out.fh && out.fh != first && out.fh != other && out.fh != parallel && out.open_flags == FOPEN_DIRECT_IO);
    rd.fh = parallel; CHECK(expect(f, FUSE_READ, f->node, &rd, sizeof(rd), 0) == 0 && f->last.len == sizeof(f->last));
    rd.fh = out.fh; CHECK(expect(f, FUSE_READ, f->node, &rd, sizeof(rd), EACCES) == 0);
    CHECK(writing(f, out.fh, 0, 0, 0) == 0 && f->review.id != id && IMAGE(f->a, ""));
    CHECK(finish(f, 1, 0) == 0 && IMAGE(f->a, "X\0"));
    CHECK(ajiu_review_view_decide(f->v, id, 1, f->now) == -1 && errno == ESTALE && IMAGE(f->a, "X\0"));
    CHECK(IMAGE(f->b, "sibling"));
    return 0;
}

static int open_cancellations(struct fixture *f)
{
    CHECK(boot(f, O_WRONLY) == 0);
    struct fuse_open_in in = { .flags = O_WRONLY | O_TRUNC };
    CHECK(awaited(f, FUSE_OPEN, &in, sizeof(in), 0, 0) == 0); f->now = f->deadline;
    CHECK(ajiu_review_view_tick(f->v, f->now) == 0 && f->last.unique == f->waiting && f->last.error == -ETIMEDOUT);
    CHECK(ajiu_review_view_decide(f->v, f->review.id, 1, f->now) == -1 && errno == ESTALE && IMAGE(f->a, "abcdef"));
    CHECK(awaited(f, FUSE_OPEN, &in, sizeof(in), 0, 0) == 0);
    struct fuse_interrupt_in interrupt = { .unique = f->waiting }; unsigned int before = f->replies;
    CHECK(deliver(f, FUSE_INTERRUPT, 0, &interrupt, sizeof(interrupt)) == 0 && f->replies == before + 1);
    CHECK(f->last.unique == f->waiting && f->last.error == -EINTR && !ajiu_review_view_pending(f->v, NULL));
    CHECK(ajiu_review_view_decide(f->v, f->review.id, 1, f->now) == -1 && errno == ESTALE && IMAGE(f->a, "abcdef"));
    CHECK(awaited(f, FUSE_OPEN, &in, sizeof(in), 0, 0) == 0);
    CHECK(renameat(f->dir, f->name, f->dir, "original") == 0 && renameat(f->dir, "sibling", f->dir, f->name) == 0);
    CHECK(finish(f, 1, ESTALE) == 0 && IMAGE(f->a, "abcdef") && IMAGE(f->b, "sibling"));
    CHECK(ajiu_review_view_decide(f->v, f->review.id, 1, f->now) == -1 && errno == ECANCELED);
    return 0;
}

static int open_negotiation(struct fixture *f)
{
    CHECK(attach(f, O_RDWR) == 0 && initialize(f, UINT32_MAX & ~FUSE_ATOMIC_O_TRUNC) == 0);
    CHECK(opened(f, 0, O_CREAT | O_RDWR | O_TRUNC, EOPNOTSUPP, NULL) == 0);
    uint64_t fh; CHECK(opened(f, 0, O_CREAT | O_WRONLY, 0, &fh) == 0 && IMAGE(f->a, "abcdef"));
    struct fuse_setattr_in set = { .valid = FATTR_SIZE | FATTR_FH, .fh = fh };
    CHECK(awaited(f, FUSE_SETATTR, &set, sizeof(set), 0, 0) == 0 && IMAGE(f->a, "abcdef"));
    CHECK(finish(f, 0, EACCES) == 0 && IMAGE(f->a, "abcdef"));
    CHECK(awaited(f, FUSE_SETATTR, &set, sizeof(set), 0, 0) == 0 && finish(f, 1, 0) == 0 && IMAGE(f->a, ""));
    struct fuse_attr_out attr; BODY(f, attr); CHECK(attr.attr.size == 0);
    return 0;
}

static int open_disconnect(struct fixture *f)
{
    CHECK(boot(f, O_RDWR) == 0);
    struct fuse_open_in in = { .flags = O_RDWR | O_CREAT | O_TRUNC };
    f->fail_review = 1;
    CHECK(deliver(f, FUSE_OPEN, f->node, &in, sizeof(in)) == -1 && errno == EPIPE); f->fail_review = 0;
    CHECK(f->last.unique == f->seq && f->last.error == -ECANCELED && IMAGE(f->a, "abcdef"));
    CHECK(ajiu_review_view_decide(f->v, f->review.id, 1, f->now) == -1 && errno == ECANCELED);
    CHECK(boot(f, O_RDWR) == 0 && awaited(f, FUSE_OPEN, &in, sizeof(in), 0, 0) == 0);
    CHECK(ajiu_review_view_revoke(f->v) == 0 && f->last.error == -ECANCELED && f->last.unique == f->waiting);
    CHECK(ajiu_review_view_decide(f->v, f->review.id, 1, f->now) == -1 && errno == ECANCELED && IMAGE(f->a, "abcdef"));
    CHECK(boot(f, O_RDWR) == 0 && awaited(f, FUSE_OPEN, &in, sizeof(in), 0, 0) == 0);
    f->fail_reply = 1;
    CHECK(ajiu_review_view_decide(f->v, f->review.id, 1, f->now) == -1 && errno == EPIPE && IMAGE(f->a, ""));
    struct fuse_open_out out; BODY(f, out); CHECK(out.open_flags == FOPEN_DIRECT_IO && f->last.unique == f->waiting);
    CHECK(pwrite(f->a, "keep", 4, 0) == 4);
    CHECK(ajiu_review_view_decide(f->v, f->review.id, 1, f->now) == -1 && errno == ECANCELED && IMAGE(f->a, "keep"));
    return 0;
}

static int cancellations(struct fixture *f)
{
    uint64_t fh; CHECK(boot(f, O_RDWR) == 0 && opened(f, 0, O_RDWR, 0, &fh) == 0);
    CHECK(writing(f, fh, 0, 0, 0) == 0); f->now = f->deadline - 1;
    CHECK(ajiu_review_view_tick(f->v, f->now) == 0 && ajiu_review_view_pending(f->v, NULL) == f->review.id);
    CHECK(ajiu_review_view_tick(f->v, ++f->now) == 0 && f->last.error == -ETIMEDOUT && f->last.unique == f->waiting);
    CHECK(ajiu_review_view_decide(f->v, f->review.id, 1, f->now) == -1 && errno == ESTALE);
    CHECK(writing(f, fh, 0, 0, 0) == 0); f->now = f->deadline;
    CHECK(ajiu_review_view_decide(f->v, f->review.id, 1, f->now) == -1 && errno == ESTALE && f->last.error == -ETIMEDOUT);
    CHECK(writing(f, fh, 0, 0, 0) == 0);
    struct fuse_interrupt_in interrupt = { .unique = f->waiting + 20 };
    CHECK(expect(f, FUSE_INTERRUPT, 0, &interrupt, sizeof(interrupt), EAGAIN) == 0);
    interrupt.unique = f->waiting; unsigned int before = f->replies;
    CHECK(deliver(f, FUSE_INTERRUPT, 0, &interrupt, sizeof(interrupt)) == 0 && f->replies == before + 1);
    CHECK(f->last.unique == f->waiting && f->last.error == -EINTR && !ajiu_review_view_pending(f->v, NULL));
    CHECK(ajiu_review_view_decide(f->v, f->review.id, 1, f->now) == -1 && errno == ESTALE);
    CHECK(writing(f, fh, 0, 0, 0) == 0);
    struct fuse_release_in release = { .fh = fh }; before = f->replies;
    CHECK(deliver(f, FUSE_RELEASE, f->node, &release, sizeof(release)) == 0 && f->replies == before + 2);
    CHECK(f->previous.unique == f->waiting && f->previous.error == -EINTR && f->last.unique == f->seq && !f->last.error);
    CHECK(opened(f, 0, O_WRONLY, 0, &fh) == 0 && writing(f, fh, 0, 0, 0) == 0);
    before = f->replies; CHECK(ajiu_review_view_revoke(f->v) == 0 && f->replies == before + 1);
    CHECK(f->last.unique == f->waiting && f->last.error == -ECANCELED && !ajiu_review_view_pending(f->v, NULL));
    CHECK(ajiu_review_view_revoke(f->v) == 0 && f->replies == before + 1);
    CHECK(ajiu_review_view_decide(f->v, f->review.id, 1, f->now) == -1 && errno == ECANCELED && IMAGE(f->a, "abcdef"));
    return 0;
}

static int replacement(struct fixture *f)
{
    uint64_t fh; CHECK(boot(f, O_RDWR) == 0 && opened(f, 0, O_RDWR, 0, &fh) == 0 && writing(f, fh, 0, 0, 0) == 0);
    CHECK(renameat(f->dir, f->name, f->dir, "original") == 0 && renameat(f->dir, "sibling", f->dir, f->name) == 0);
    CHECK(finish(f, 1, ESTALE) == 0 && IMAGE(f->a, "abcdef") && IMAGE(f->b, "sibling"));
    CHECK(ajiu_review_view_decide(f->v, f->review.id, 1, f->now) == -1 && errno == ECANCELED);
    struct fuse_read_in read = { .fh = fh, .size = 2 };
    CHECK(deliver(f, FUSE_READ, f->node, &read, sizeof(read)) == -1 && errno == ECANCELED);
    CHECK(ajiu_review_view_tick(f->v, f->now) == -1 && errno == ECANCELED);
    return 0;
}

static int denied_requests(struct fixture *f)
{
    uint64_t fh; CHECK(boot(f, O_RDWR) == 0 && opened(f, 0, O_RDWR, 0, &fh) == 0);
    const uint32_t no[] = {FUSE_CREATE, FUSE_MKNOD, FUSE_MKDIR, FUSE_LINK, FUSE_SYMLINK, FUSE_READLINK,
        FUSE_UNLINK, FUSE_RENAME, FUSE_RMDIR, FUSE_FALLOCATE, FUSE_SETXATTR, FUSE_IOCTL,
#if FUSE_KERNEL_MINOR_VERSION >= 31
        FUSE_SETUPMAPPING, FUSE_REMOVEMAPPING, FUSE_COPY_FILE_RANGE,
#endif
        UINT32_MAX};
    for (size_t i = 0; i < sizeof(no)/sizeof(*no); ++i) CHECK(expect(f, no[i], f->node, NULL, 0, EOPNOTSUPP) == 0);
    const int flags[] = {O_CREAT | O_EXCL | O_TRUNC | O_WRONLY, O_RDWR | O_APPEND, O_WRONLY | O_TRUNC | O_APPEND, O_PATH};
    for (size_t i = 0; i < sizeof(flags)/sizeof(*flags); ++i) CHECK(opened(f, 0, flags[i], EOPNOTSUPP, NULL) == 0);
    CHECK(opened(f, 0, O_RDONLY | O_TRUNC, EACCES, NULL) == 0 && opened(f, 1, O_RDONLY | O_CREAT, EOPNOTSUPP, NULL) == 0);
    struct { struct fuse_create_in arg; char name[6]; } create = { .arg = { .flags = O_CREAT | O_RDWR }, .name = "fresh" };
    CHECK(expect(f, FUSE_CREATE, FUSE_ROOT_ID, &create, sizeof(create.arg) + sizeof(create.name), EOPNOTSUPP) == 0);
    CHECK(expect(f, FUSE_LOOKUP, FUSE_ROOT_ID, create.name, sizeof(create.name), ENOENT) == 0);
    struct stat st; CHECK(fstatat(f->dir, create.name, &st, AT_SYMLINK_NOFOLLOW) == -1 && errno == ENOENT);
    CHECK(writing(f, fh, 0, FUSE_WRITE_CACHE, EOPNOTSUPP) == 0 && writing(f, fh, INT64_MAX, 0, EOVERFLOW) == 0);
    struct fuse_setattr_in set = { .valid = FATTR_SIZE | FATTR_MODE, .size = 0 };
    CHECK(expect(f, FUSE_SETATTR, f->node, &set, sizeof(set), EOPNOTSUPP) == 0);
    struct fuse_write_in write = { .fh = fh, .size = AJIU_WRITE_MAX_SIZE + 1 };
    CHECK(expect(f, FUSE_WRITE, f->node, &write, sizeof(write), EINVAL) == 0);
    write.size = 2; CHECK(expect(f, FUSE_WRITE, f->node, &write, sizeof(write), EINVAL) == 0);
    CHECK(expect(f, FUSE_READ, f->node, NULL, 0, EINVAL) == 0 && IMAGE(f->a, "abcdef"));
    return 0;
}

static int lost_channels(struct fixture *f)
{
    uint64_t fh; CHECK(boot(f, O_RDWR) == 0 && opened(f, 0, O_RDWR, 0, &fh) == 0 && writing(f, fh, 0, 0, 0) == 0);
    CHECK(deliver(f, FUSE_DESTROY, 0, NULL, 0) == 0 && !f->last.error && f->last.unique == f->seq);
    CHECK(f->previous.unique == f->waiting && f->previous.error == -ECANCELED);
    CHECK(ajiu_review_view_decide(f->v, f->review.id, 1, f->now) == -1 && errno == ECANCELED);
    CHECK(boot(f, O_RDWR) == 0 && opened(f, 0, O_RDWR, 0, &fh) == 0 && writing(f, fh, 0, 0, 0) == 0);
    struct fuse_getattr_in get = {0}; f->fail_reply = 1;
    CHECK(deliver(f, FUSE_GETATTR, f->node, &get, sizeof(get)) == -1 && errno == EPIPE); f->fail_reply = 0;
    CHECK(ajiu_review_view_decide(f->v, f->review.id, 1, f->now) == -1 && errno == ECANCELED);
    CHECK(boot(f, O_RDWR) == 0 && opened(f, 0, O_RDWR, 0, &fh) == 0);
    struct fuse_setattr_in set = { .valid = FATTR_SIZE };
    f->fail_review = 1; CHECK(deliver(f, FUSE_SETATTR, f->node, &set, sizeof(set)) == -1 && errno == EPIPE);
    CHECK(f->last.unique == f->seq && f->last.error == -ECANCELED && !ajiu_review_view_pending(f->v, NULL)); f->fail_review = 0;
    CHECK(ajiu_review_view_decide(f->v, f->review.id, 1, f->now) == -1 && errno == ECANCELED);
    CHECK(boot(f, O_RDWR) == 0 && opened(f, 0, O_RDWR, 0, &fh) == 0 && writing(f, fh, 0, 0, 0) == 0);
    struct fuse_in_header invalid = { .len = sizeof(invalid) + 1, .unique = ++f->seq };
    CHECK(ajiu_review_view_request(f->v, &invalid, sizeof(invalid), f->now) == -1 && errno == EPROTO);
    CHECK(ajiu_review_view_decide(f->v, f->review.id, 1, f->now) == -1 && errno == ECANCELED);
    CHECK(IMAGE(f->a, "abcdef") && IMAGE(f->b, "sibling"));
    CHECK(boot(f, O_RDWR) == 0 && opened(f, 0, O_RDWR, 0, &fh) == 0 && writing(f, fh, 2, 0, 0) == 0);
    f->fail_reply = 1;
    CHECK(ajiu_review_view_decide(f->v, f->review.id, 1, f->now) == -1 && errno == EPIPE && IMAGE(f->a, "abX\0ef"));
    CHECK(pwrite(f->a, "cd", 2, 2) == 2);
    CHECK(ajiu_review_view_decide(f->v, f->review.id, 1, f->now) == -1 && errno == ECANCELED && IMAGE(f->a, "abcdef"));
    return 0;
}

static int run(int (*test)(struct fixture *))
{
    const char *tmpdir = getenv("TMPDIR");
    if (!tmpdir || !*tmpdir) tmpdir = "/tmp";
    char temp[PATH_MAX];
    int n = snprintf(temp, sizeof(temp), "%s/ajiu-view-XXXXXX", tmpdir);
    CHECK(n > 0 && (size_t)n < sizeof(temp));
    CHECK(mkdtemp(temp));
    struct fixture f = { .a = -1, .b = -1, .now = 100 };
    f.dir = open(temp, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    snprintf(f.name, sizeof(f.name), "Review %s.cfg", temp + strlen(temp) - 6);
    snprintf(f.label, sizeof(f.label), "/Offline Review/%s", f.name);
    f.io = (struct ajiu_review_view_io){ .context = &f, .reply = reply, .review = review };
    int result = -1;
    if (f.dir >= 0) {
        int flags = O_RDWR | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC;
        f.a = openat(f.dir, f.name, flags, 0600); f.b = openat(f.dir, "sibling", flags, 0600);
        if (f.a >= 0 && f.b >= 0 && pwrite(f.a, "abcdef", 6, 0) == 6 && pwrite(f.b, "sibling", 7, 0) == 7)
            result = test(&f);
        else perror("seed");
    } else perror("temporary directory");
    ajiu_review_view_destroy(f.v);
    if (f.a >= 0) close(f.a);
    if (f.b >= 0) close(f.b);
    if (f.dir >= 0) {
        const char *names[] = {f.name, "original", "sibling", "link"};
        for (size_t i = 0; i < sizeof(names)/sizeof(*names); ++i)
            if (unlinkat(f.dir, names[i], 0) < 0 && errno != ENOENT) { perror("unlinkat"); result = -1; }
        close(f.dir);
    }
    if (rmdir(temp) < 0) { perror("rmdir"); result = -1; }
    return result;
}

int main(void)
{
    const struct { const char *name; int (*test)(struct fixture *); } cases[] = {
        {"negotiation, dynamic lookup, directory and file handles", namespace_io}, {"binding and FD access modes", authority},
        {"frozen writes, truncate, decisions and replay", decisions}, {"timeout, interrupt, release and revoke", cancellations},
        {"atomic OPEN, frozen access mode and independent writes", reviewed_open},
        {"atomic OPEN timeout, interrupt and replacement", open_cancellations},
        {"non-atomic SETATTR fallback", open_negotiation}, {"atomic OPEN channel loss", open_disconnect},
        {"file replaced while waiting", replacement}, {"unsupported and malformed requests", denied_requests},
        {"lost channels and destroy", lost_channels}
    };
    size_t count = sizeof(cases)/sizeof(*cases), passed = 0;
    for (size_t i = 0; i < count; ++i) {
        int ok = run(cases[i].test) == 0;
        printf("%s: %s\n", ok ? "PASS" : "FAIL", cases[i].name); passed += ok;
    }
    printf("Review view (synthetic FUSE, temporary files): %zu/%zu groups passed.\n", passed, count);
    return passed == count ? 0 : 1;
}
