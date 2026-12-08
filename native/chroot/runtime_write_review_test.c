#define _POSIX_C_SOURCE 200809L
#include "runtime_write_review.h"

#include <errno.h>
#include <fcntl.h>
#include <inttypes.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/xattr.h>
#include <unistd.h>

#define CHECK(expr) do { \
    errno = 0; \
    if (!(expr)) { \
        fprintf(stderr, "%s:%d: %s (errno=%d)\n", __func__, __LINE__, #expr, errno); \
        return 1; \
    } \
} while (0)

#define EXPECT_ERROR(call, error) do { \
    errno = 0; \
    int rc_ = (call); \
    int err_ = errno; \
    if (rc_ != -1 || err_ != (error)) { \
        fprintf(stderr, "%s:%d: %s returned %d, errno=%d; expected -1/%s\n", \
                __func__, __LINE__, #call, rc_, err_, #error); \
        return 1; \
    } \
} while (0)

enum { WRITE_CAP = 64 * 1024, WAIT_CAP_MS = 120000 };
static const unsigned char alpha[] = {'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h'};
static const unsigned char bravo[] = {'1', '2', '3', 0, '5', '6', '7', '8'};

struct fixture {
    struct ajiu_review_gate gate;
    int dir, a, b, dir_loan, file_loan, peers, revoked;
};

static int seed(int dir, const char *name, const unsigned char *data, size_t len)
{
    int fd = openat(dir, name, O_RDWR | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
    if (fd < 0) return -1;
    ssize_t n = pwrite(fd, data, len, 0);
    if (n != (ssize_t)len) {
        int saved = n < 0 ? errno : EIO;
        close(fd);
        errno = saved;
        return -1;
    }
    return fd;
}

/* Check both the still-open original inode and the name by which it should be visible. */
static int image(int dir, const char *name, int fd, const unsigned char *want, size_t len)
{
    struct stat file, entry;
    if (fstat(fd, &file) < 0 || fstatat(dir, name, &entry, AT_SYMLINK_NOFOLLOW) < 0) {
        perror(name);
        return 0;
    }
    if (!S_ISREG(entry.st_mode) || entry.st_dev != file.st_dev || entry.st_ino != file.st_ino) {
        fprintf(stderr, "%s: name no longer identifies the expected regular file\n", name);
        return 0;
    }
    if (file.st_size != (off_t)len) {
        fprintf(stderr, "%s: size %jd, expected %zu\n", name, (intmax_t)file.st_size, len);
        return 0;
    }
    for (size_t pos = 0; pos < len;) {
        unsigned char buf[4096];
        size_t chunk = len - pos < sizeof(buf) ? len - pos : sizeof(buf);
        ssize_t n = pread(fd, buf, chunk, (off_t)pos);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0 || memcmp(buf, want + pos, (size_t)n) != 0) {
            fprintf(stderr, "%s: read/mismatch at offset %zu (read %zd)\n", name, pos, n);
            return 0;
        }
        pos += (size_t)n;
    }
    return 1;
}

static int originals(const struct fixture *f)
{
    return image(f->dir, "alpha", f->a, alpha, sizeof(alpha)) &&
           image(f->dir, "bravo", f->b, bravo, sizeof(bravo));
}

static int request(struct fixture *f, const char *name, int fd, enum ajiu_review_op op, int64_t offset,
                   const void *bytes, size_t len, int64_t now, int64_t deadline, uint64_t *id)
{
    return ajiu_review_begin_fd(&f->gate, f->dir, name, fd, op, offset, bytes, len, now, deadline, id);
}

static int frozen_pwrite(struct fixture *f)
{
    char name[] = "alpha";
    unsigned char payload[] = {0, 0xff, 'X'};
    const unsigned char after[] = {'a', 'b', 0, 0xff, 'X', 'f', 'g', 'h'};
    uint64_t id;
    f->dir_loan = dup(f->dir);
    CHECK(f->dir_loan >= 0);
    f->file_loan = openat(f->dir, name, O_WRONLY | O_NOFOLLOW | O_CLOEXEC);
    CHECK(f->file_loan >= 0);
    CHECK(ajiu_review_begin_fd(&f->gate, f->dir_loan, name, f->file_loan, AJIU_REVIEW_PWRITE,
                               2, payload, sizeof(payload), 100, 110, &id) == 0);
    CHECK(originals(f));
    memset(payload, '!', sizeof(payload));
    memcpy(name, "bravo", sizeof(name));
    /* dup2 closes each caller handle and reuses its number for the decoy. */
    CHECK(dup2(f->b, f->dir_loan) == f->dir_loan);
    CHECK(dup2(f->b, f->file_loan) == f->file_loan);
    CHECK(ajiu_review_expire(&f->gate, 109) == 0);
    CHECK(originals(f));
    CHECK(ajiu_review_decide(&f->gate, id, 1, 109) == (int)sizeof(payload));
    CHECK(image(f->dir, "alpha", f->a, after, sizeof(after)));
    CHECK(image(f->dir, "bravo", f->b, bravo, sizeof(bravo)));

    /* A second identical pwrite would be invisible without this intervening edit. */
    CHECK(pwrite(f->a, alpha, sizeof(alpha), 0) == (ssize_t)sizeof(alpha));
    CHECK(originals(f));
    EXPECT_ERROR(ajiu_review_decide(&f->gate, id, 1, 109), ESTALE);
    CHECK(originals(f));
    return 0;
}

static int truncate_sizes(struct fixture *f)
{
    const unsigned char grown[] = {'a', 'b', 'c', 0, 0, 0, 0, 0, 0};
    uint64_t denied, shrink, grow, empty;
    CHECK(request(f, "alpha", f->a, AJIU_REVIEW_TRUNCATE, 0, NULL, 0, 5, 10, &denied) == 0);
    CHECK(originals(f));
    EXPECT_ERROR(ajiu_review_decide(&f->gate, denied, 0, 6), EACCES);
    CHECK(originals(f));
    EXPECT_ERROR(ajiu_review_decide(&f->gate, denied, 1, 7), ESTALE);
    CHECK(originals(f));
    CHECK(request(f, "alpha", f->a, AJIU_REVIEW_TRUNCATE, 3, NULL, 0, 10, 20, &shrink) == 0);
    CHECK(originals(f));
    CHECK(ajiu_review_decide(&f->gate, shrink, 1, 11) == 0);
    CHECK(image(f->dir, "alpha", f->a, alpha, 3));
    CHECK(image(f->dir, "bravo", f->b, bravo, sizeof(bravo)));
    CHECK(request(f, "alpha", f->a, AJIU_REVIEW_TRUNCATE, sizeof(grown), NULL, 0,
                  12, 20, &grow) == 0);
    CHECK(grow > shrink);
    EXPECT_ERROR(ajiu_review_decide(&f->gate, shrink, 1, 12), ESTALE);
    CHECK(image(f->dir, "alpha", f->a, alpha, 3));
    CHECK(ajiu_review_decide(&f->gate, grow, 1, 13) == 0);
    CHECK(image(f->dir, "alpha", f->a, grown, sizeof(grown)));
    EXPECT_ERROR(ajiu_review_decide(&f->gate, shrink, 1, 14), ESTALE);
    CHECK(image(f->dir, "alpha", f->a, grown, sizeof(grown)));
    CHECK(request(f, "alpha", f->a, AJIU_REVIEW_TRUNCATE, 0, NULL, 0, 15, 20, &empty) == 0);
    CHECK(image(f->dir, "alpha", f->a, grown, sizeof(grown)));
    CHECK(ajiu_review_decide(&f->gate, empty, 1, 16) == 0);
    CHECK(image(f->dir, "alpha", f->a, alpha, 0));
    CHECK(image(f->dir, "bravo", f->b, bravo, sizeof(bravo)));
    return 0;
}

static int request_isolation(struct fixture *f)
{
    uint64_t first, second, unused;
    EXPECT_ERROR(ajiu_review_decide(&f->gate, 17, 1, 10), ESTALE);
    CHECK(request(f, "alpha", f->a, AJIU_REVIEW_PWRITE, 1, "!", 1, 10, 20, &first) == 0);
    uint64_t wrong = first == 1 ? 2 : 1;
    EXPECT_ERROR(ajiu_review_decide(&f->gate, wrong, 1, 11), ESTALE);
    EXPECT_ERROR(ajiu_review_decide(&f->gate, wrong, 0, 11), ESTALE);
    CHECK(originals(f));
    EXPECT_ERROR(ajiu_review_decide(&f->gate, first, 0, 12), EACCES);
    CHECK(originals(f));
    EXPECT_ERROR(ajiu_review_decide(&f->gate, first, 1, 13), ESTALE);
    CHECK(originals(f));

    CHECK(request(f, "bravo", f->b, AJIU_REVIEW_TRUNCATE, 2, NULL, 0, 14, 20, &second) == 0);
    CHECK(second > first);
    CHECK(request(f, "alpha", f->a, AJIU_REVIEW_PWRITE, 0, "?", 1, 15, 20, &unused) == -1);
    EXPECT_ERROR(ajiu_review_decide(&f->gate, first, 1, 16), ESTALE);
    CHECK(originals(f));
    CHECK(ajiu_review_decide(&f->gate, second, 1, 17) == 0);
    CHECK(image(f->dir, "alpha", f->a, alpha, sizeof(alpha)));
    CHECK(image(f->dir, "bravo", f->b, bravo, 2));
    return 0;
}

static int timeouts(struct fixture *f)
{
    uint64_t timer, late, fresh;
    CHECK(request(f, "alpha", f->a, AJIU_REVIEW_TRUNCATE, 1, NULL, 0, 10, 20, &timer) == 0);
    CHECK(ajiu_review_expire(&f->gate, 19) == 0);
    CHECK(originals(f));
    EXPECT_ERROR(ajiu_review_expire(&f->gate, 20), ETIMEDOUT);
    CHECK(originals(f));
    EXPECT_ERROR(ajiu_review_decide(&f->gate, timer, 1, 21), ESTALE);
    CHECK(originals(f));

    CHECK(request(f, "bravo", f->b, AJIU_REVIEW_PWRITE, 2, "!?", 2, 21, 30, &late) == 0);
    CHECK(late > timer);
    EXPECT_ERROR(ajiu_review_decide(&f->gate, late, 1, 31), ETIMEDOUT);
    CHECK(originals(f));
    CHECK(request(f, "alpha", f->a, AJIU_REVIEW_TRUNCATE, 4, NULL, 0, 32, 40, &fresh) == 0);
    CHECK(fresh > late);
    EXPECT_ERROR(ajiu_review_decide(&f->gate, late, 1, 33), ESTALE);
    CHECK(originals(f));
    CHECK(ajiu_review_decide(&f->gate, fresh, 1, 34) == 0);
    CHECK(image(f->dir, "alpha", f->a, alpha, 4));
    CHECK(image(f->dir, "bravo", f->b, bravo, sizeof(bravo)));
    return 0;
}

static int revoke_pending(struct fixture *f)
{
    uint64_t id, unused;
    int slots[8], lo = 3;
    /* Probe vacant fd slots without enumerating any process filesystem. */
    for (size_t i = 0; i < sizeof(slots) / sizeof(*slots); ++i) {
        slots[i] = fcntl(f->dir, F_DUPFD_CLOEXEC, lo);
        CHECK(slots[i] >= 0);
        CHECK(close(slots[i]) == 0);
        lo = slots[i] + 1;
    }
    CHECK(request(f, "alpha", f->a, AJIU_REVIEW_PWRITE, 0, "!", 1, 10, 20, &id) == 0);
    CHECK(originals(f));
    ajiu_review_revoke(&f->gate);
    f->revoked = 1;
    CHECK(originals(f));
    for (size_t i = 0; i < sizeof(slots) / sizeof(*slots); ++i)
        EXPECT_ERROR(fcntl(slots[i], F_GETFD), EBADF);
    CHECK(ajiu_review_decide(&f->gate, id, 1, 11) == -1);
    CHECK(originals(f));
    CHECK(request(f, "bravo", f->b, AJIU_REVIEW_TRUNCATE, 0, NULL, 0, 12, 25, &unused) == -1);
    CHECK(request(f, "alpha", f->a, AJIU_REVIEW_PWRITE, 1, "!", 1, 26, 35, &unused) == -1);
    CHECK(originals(f));
    return 0;
}

static int fd_authority(struct fixture *f)
{
    uint64_t id;
    f->file_loan = openat(f->dir, "alpha", O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    CHECK(f->file_loan >= 0);
    CHECK(request(f, "alpha", f->file_loan, AJIU_REVIEW_PWRITE, 1, "!", 1, 10, 20, &id) == -1);
    CHECK(originals(f));
    CHECK(request(f, "alpha", f->file_loan, AJIU_REVIEW_TRUNCATE, 1, NULL, 0, 10, 20, &id) == -1);
    CHECK(originals(f));
    CHECK(close(f->file_loan) == 0);
    f->file_loan = openat(f->dir, "alpha", O_WRONLY | O_APPEND | O_NOFOLLOW | O_CLOEXEC);
    CHECK(f->file_loan >= 0);
    CHECK(request(f, "alpha", f->file_loan, AJIU_REVIEW_PWRITE, 1, "!", 1, 11, 20, &id) == -1);
    CHECK(originals(f));
    CHECK(request(f, "alpha", f->b, AJIU_REVIEW_TRUNCATE, 1, NULL, 0, 12, 20, &id) == -1);
    CHECK(originals(f));

    /* dup shares status flags: a later O_APPEND must not turn a reviewed offset into EOF. */
    CHECK(request(f, "alpha", f->a, AJIU_REVIEW_PWRITE, 1, "!", 1, 13, 20, &id) == 0);
    CHECK(originals(f));
    int flags = fcntl(f->a, F_GETFL);
    CHECK(flags >= 0 && fcntl(f->a, F_SETFL, flags | O_APPEND) == 0);
    CHECK(ajiu_review_decide(&f->gate, id, 1, 14) == -1);
    CHECK(originals(f));
    CHECK(fcntl(f->a, F_SETFL, flags) == 0);
    EXPECT_ERROR(ajiu_review_decide(&f->gate, id, 1, 15), ESTALE);
    CHECK(originals(f));
    return 0;
}

static int links_at_begin(struct fixture *f)
{
    uint64_t id;
    CHECK(symlinkat("alpha", f->dir, "alias") == 0);
    CHECK(request(f, "alias", f->a, AJIU_REVIEW_PWRITE, 0, "!", 1, 10, 20, &id) == -1);
    CHECK(originals(f));
    CHECK(unlinkat(f->dir, "alias", 0) == 0);
    CHECK(linkat(f->dir, "alpha", f->dir, "alias", 0) == 0);
    CHECK(request(f, "alpha", f->a, AJIU_REVIEW_TRUNCATE, 0, NULL, 0, 11, 20, &id) == -1);
    CHECK(originals(f));
    CHECK(request(f, "alias", f->a, AJIU_REVIEW_PWRITE, 0, "!", 1, 12, 20, &id) == -1);
    CHECK(originals(f));
    CHECK(image(f->dir, "alias", f->a, alpha, sizeof(alpha)));
    return 0;
}

static int links_after_begin(struct fixture *f)
{
    uint64_t id;
    CHECK(mkdirat(f->dir, "peers", 0700) == 0);
    f->peers = openat(f->dir, "peers", O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    CHECK(f->peers >= 0);
    CHECK(request(f, "alpha", f->a, AJIU_REVIEW_TRUNCATE, 0, NULL, 0, 10, 20, &id) == 0);
    CHECK(originals(f));
    /* The new name changes alpha's link count without changing any entry in its parent. */
    CHECK(linkat(f->dir, "alpha", f->peers, "alias", 0) == 0);
    CHECK(ajiu_review_decide(&f->gate, id, 1, 11) == -1);
    CHECK(originals(f));
    CHECK(image(f->peers, "alias", f->a, alpha, sizeof(alpha)));
    CHECK(unlinkat(f->peers, "alias", 0) == 0);
    EXPECT_ERROR(ajiu_review_decide(&f->gate, id, 1, 12), ESTALE);
    CHECK(originals(f));
    return 0;
}

static int replacements(struct fixture *f)
{
    for (int symlink = 0; symlink <= 1; ++symlink) {
        uint64_t id;
        int64_t now = 10 + 5 * symlink;
        CHECK(request(f, "alpha", f->a, AJIU_REVIEW_PWRITE, 0, "!", 1, now, 25, &id) == 0);
        CHECK(originals(f));
        CHECK(renameat(f->dir, "alpha", f->dir, "saved") == 0);
        if (symlink) CHECK(symlinkat("bravo", f->dir, "alpha") == 0);
        else CHECK(renameat(f->dir, "bravo", f->dir, "alpha") == 0);
        CHECK(ajiu_review_decide(&f->gate, id, 1, now + 1) == -1);
        CHECK(image(f->dir, "saved", f->a, alpha, sizeof(alpha)));
        CHECK(image(f->dir, symlink ? "bravo" : "alpha", f->b, bravo, sizeof(bravo)));
        if (symlink) CHECK(unlinkat(f->dir, "alpha", 0) == 0);
        else CHECK(renameat(f->dir, "alpha", f->dir, "bravo") == 0);
        CHECK(renameat(f->dir, "saved", f->dir, "alpha") == 0);
        EXPECT_ERROR(ajiu_review_decide(&f->gate, id, 1, now + 2), ESTALE);
        CHECK(originals(f));
    }
    return 0;
}

static int file_capabilities(struct fixture *f)
{
    unsigned char caps[20] = {0};
    caps[3] = 2;
    caps[4] = 1;
    if (fsetxattr(f->a, "security.capability", caps, sizeof(caps), 0) < 0) {
        if (errno == EPERM || errno == EACCES || errno == ENOTSUP) {
            puts("SKIP capability xattr fixture: filesystem or current principal cannot set file capabilities");
            return 0;
        }
        CHECK(0);
    }
    uint64_t id;
    unsigned char byte = 0xa7;
    EXPECT_ERROR(request(f, "alpha", f->a, AJIU_REVIEW_PWRITE, 0, &byte, 1, 100, 120, &id), EOPNOTSUPP);
    CHECK(originals(f));
    CHECK(fremovexattr(f->a, "security.capability") == 0);
    CHECK(request(f, "alpha", f->a, AJIU_REVIEW_PWRITE, 0, &byte, 1, 100, 120, &id) == 0);
    CHECK(fsetxattr(f->a, "security.capability", caps, sizeof(caps), 0) == 0);
    EXPECT_ERROR(ajiu_review_decide(&f->gate, id, 1, 101), EOPNOTSUPP);
    CHECK(originals(f));
    CHECK(fremovexattr(f->a, "security.capability") == 0);
    return 0;
}

static int utf8_names(struct fixture *f)
{
    const char *name = "\xe5\x8e\x9f\xe4\xbb\xb6-\xf0\x9f\x98\x80.txt";
    uint64_t id;
    unsigned char replacement = 0xa7;
    CHECK(renameat(f->dir, "alpha", f->dir, name) == 0);
    CHECK(request(f, name, f->a, AJIU_REVIEW_PWRITE, 0, &replacement, 1, 100, 120, &id) == 0);
    CHECK(image(f->dir, name, f->a, alpha, sizeof(alpha)));
    EXPECT_ERROR(ajiu_review_decide(&f->gate, id, 0, 101), EACCES);
    CHECK(image(f->dir, name, f->a, alpha, sizeof(alpha)));
    CHECK(request(f, name, f->a, AJIU_REVIEW_PWRITE, 0, &replacement, 1, 102, 120, &id) == 0);
    CHECK(ajiu_review_decide(&f->gate, id, 1, 103) == 1);
    unsigned char actual;
    CHECK(pread(f->a, &actual, 1, 0) == 1 && actual == replacement);
    CHECK(pwrite(f->a, alpha, sizeof(alpha), 0) == (ssize_t)sizeof(alpha));
    CHECK(renameat(f->dir, name, f->dir, "alpha") == 0);
    const char *bad[] = { "\xc0\xaf", "\xe5\x8e", "bad\\name", "a\xc2\x80" };
    for (size_t i = 0; i < sizeof(bad) / sizeof(*bad); ++i)
        EXPECT_ERROR(request(f, bad[i], f->a, AJIU_REVIEW_PWRITE, 0, &replacement, 1, 104, 120, &id), EINVAL);
    CHECK(originals(f));
    return 0;
}

static int limits(struct fixture *f)
{
    static unsigned char payload[WRITE_CAP + 1];
    const int64_t off_max = sizeof(off_t) == sizeof(int32_t) ? INT32_MAX : INT64_MAX;
    const struct {
        enum ajiu_review_op op;
        int64_t offset;
        const unsigned char *bytes;
        size_t len;
        int64_t deadline;
    } bad[] = {
        {AJIU_REVIEW_PWRITE, 0, payload, 0, 120},
        {AJIU_REVIEW_PWRITE, 0, NULL, 1, 120},
        {AJIU_REVIEW_PWRITE, -1, payload, 1, 120},
        {AJIU_REVIEW_PWRITE, 0, payload, WRITE_CAP + 1, 120},
        {AJIU_REVIEW_PWRITE, off_max, payload, 1, 120},
        {AJIU_REVIEW_PWRITE, off_max - 1, payload, 2, 120},
        {AJIU_REVIEW_TRUNCATE, -1, NULL, 0, 120},
        {AJIU_REVIEW_TRUNCATE, 2, payload, 0, 120},
        {AJIU_REVIEW_TRUNCATE, 2, NULL, 1, 120},
        {AJIU_REVIEW_PWRITE, 0, payload, 1, 100},
        {AJIU_REVIEW_PWRITE, 0, payload, 1, 99},
        {AJIU_REVIEW_PWRITE, 0, payload, 1, 100 + WAIT_CAP_MS + 1}
    };
    uint64_t id;
    for (size_t i = 0; i < sizeof(payload); ++i) payload[i] = (unsigned char)(31 * i + i / 251);
    for (size_t i = 0; i < sizeof(bad) / sizeof(*bad); ++i) {
        if (request(f, "alpha", f->a, bad[i].op, bad[i].offset, bad[i].bytes,
                    bad[i].len, 100, bad[i].deadline, &id) != -1) {
            fprintf(stderr, "accepted invalid bounds row %zu\n", i);
            return 1;
        }
        CHECK(originals(f));
    }
    /* This resolves to a real fixture but is not a single component. */
    CHECK(request(f, "./alpha", f->a, AJIU_REVIEW_PWRITE, 0, payload, 1, 100, 120, &id) == -1);
    CHECK(originals(f));
    CHECK(request(f, "alpha", f->a, AJIU_REVIEW_PWRITE, off_max - 1, payload, 1,
                  100, 120, &id) == 0);
    EXPECT_ERROR(ajiu_review_decide(&f->gate, id, 0, 101), EACCES);
    CHECK(originals(f));
    CHECK(lseek(f->a, 3, SEEK_SET) == 3);
    CHECK(request(f, "alpha", f->a, AJIU_REVIEW_PWRITE, 0, payload, WRITE_CAP,
                  102, 102 + WAIT_CAP_MS, &id) == 0);
    CHECK(ajiu_review_expire(&f->gate, 101 + WAIT_CAP_MS) == 0);
    CHECK(originals(f));
    CHECK(ajiu_review_decide(&f->gate, id, 1, 101 + WAIT_CAP_MS) == WRITE_CAP);
    CHECK(lseek(f->a, 0, SEEK_CUR) == 3);
    CHECK(image(f->dir, "alpha", f->a, payload, WRITE_CAP));
    CHECK(image(f->dir, "bravo", f->b, bravo, sizeof(bravo)));
    return 0;
}

static int run_case(const char *base, int (*test)(struct fixture *))
{
    char path[PATH_MAX];
    int n = snprintf(path, sizeof(path), "%s/ajiu-review-XXXXXX", base);
    CHECK(n > 0 && (size_t)n < sizeof(path));
    if (!mkdtemp(path)) { perror("mkdtemp"); return 1; }
    struct fixture f = {.dir = -1, .a = -1, .b = -1, .dir_loan = -1, .file_loan = -1, .peers = -1};
    ajiu_review_init(&f.gate);
    int failed = 1;
    f.dir = open(path, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (f.dir < 0 || (f.a = seed(f.dir, "alpha", alpha, sizeof(alpha))) < 0 ||
        (f.b = seed(f.dir, "bravo", bravo, sizeof(bravo))) < 0) perror("create fixture");
    else if (originals(&f)) failed = test(&f);

    if (!f.revoked) ajiu_review_revoke(&f.gate);
    if (f.peers >= 0 && unlinkat(f.peers, "alias", 0) < 0 && errno != ENOENT) { perror("alias"); failed = 1; }
    int descriptors[] = {f.peers, f.dir_loan, f.file_loan, f.a, f.b};
    for (size_t i = 0; i < sizeof(descriptors) / sizeof(*descriptors); ++i) {
        if (descriptors[i] >= 0 && close(descriptors[i]) < 0) { perror("close fixture"); failed = 1; }
    }
    if (f.dir >= 0) {
        const char *names[] = {"alpha", "bravo", "alias", "saved"};
        for (size_t i = 0; i < sizeof(names) / sizeof(*names); ++i) {
            if (unlinkat(f.dir, names[i], 0) < 0 && errno != ENOENT) { perror(names[i]); failed = 1; }
        }
        if (unlinkat(f.dir, "peers", AT_REMOVEDIR) < 0 && errno != ENOENT) { perror("peers"); failed = 1; }
        if (close(f.dir) < 0) { perror("close directory"); failed = 1; }
    }
    if (rmdir(path) < 0) { perror(path); failed = 1; }
    return failed;
}

int main(int argc, char **argv)
{
    if (argc > 2) { fprintf(stderr, "usage: %s [temporary-parent-directory]\n", argv[0]); return 2; }
    const char *base = argc == 2 ? argv[1] : getenv("TMPDIR");
    if (!base || !*base) base = "/tmp";
    const struct { const char *name; int (*run)(struct fixture *); } cases[] = {
        {"frozen pwrite and replay", frozen_pwrite}, {"truncate sizes and replay", truncate_sizes},
        {"denial and request isolation", request_isolation}, {"timer and late decision", timeouts},
        {"strict UTF-8 original file names", utf8_names},
        {"file capability mutations rejected", file_capabilities},
        {"permanent revoke", revoke_pending}, {"preauthorized fd modes and identity", fd_authority},
        {"links at begin", links_at_begin},
        {"new hard link while pending", links_after_begin}, {"regular and symlink replacements", replacements},
        {"payload, offset, name and duration limits", limits}
    };
    size_t total = sizeof(cases) / sizeof(*cases), passed = 0;
    for (size_t i = 0; i < total; ++i) {
        int failed = run_case(base, cases[i].run);
        printf("%s: %s\n", failed ? "FAIL" : "PASS", cases[i].name);
        if (!failed) ++passed;
    }
    printf("Runtime write review: %zu/%zu tempdir cases passed.\n", passed, total);
    return passed == total ? 0 : 1;
}
