#include "runtime_launch.h"

#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define CHECK(c) do { if (!(c)) { fprintf(stderr, "Launch check line %d: %s\n", __LINE__, #c); return 1; } ++checks; } while (0)

struct fixture {
    unsigned char bytes[AJIU_MAX_FRAME_BYTES + 1];
    size_t used, uid, gid, group_count, groups, mode, lease, timeout, dev, ino;
    size_t owner, cwd, argc, argv0, envc, env0, env1, mountc, kind, ro, source_dev, source_ino, source, target;
};

static void put32(unsigned char *p, uint32_t n)
{
    p[0] = (unsigned char)(n >> 24); p[1] = (unsigned char)(n >> 16);
    p[2] = (unsigned char)(n >> 8); p[3] = (unsigned char)n;
}

static size_t add32(struct fixture *f, uint32_t n)
{
    size_t offset = f->used; put32(f->bytes + f->used, n); f->used += 4; return offset;
}

static size_t add64(struct fixture *f, uint64_t n)
{
    size_t offset = add32(f, (uint32_t)(n >> 32)); add32(f, (uint32_t)n); return offset;
}

static size_t text(struct fixture *f, const char *s)
{
    size_t n = strlen(s), offset = add32(f, (uint32_t)n);
    memcpy(f->bytes + f->used, s, n); f->used += n; return offset;
}

static void fixture(struct fixture *f, const char *target, const char *source, const char *env1)
{
    memset(f, 0, sizeof(*f));
    for (size_t i = 0; i < 32; ++i) f->bytes[f->used++] = (unsigned char)(i + 1);
    f->uid = add32(f, 10445); f->gid = add32(f, 10445); f->group_count = add32(f, 6);
    f->groups = f->used;
    add32(f, 1079); add32(f, 3003); add32(f, 9997); add32(f, 20445); add32(f, 50445); add32(f, 99909997);
    f->mode = add32(f, 0); f->lease = add32(f, 15000); f->timeout = add32(f, 1800000);
    f->dev = add64(f, UINT64_C(0x100000002)); f->ino = add64(f, UINT64_C(0x300000004));
    text(f, "0123456789abcdef01234567"); text(f, "abcdef0123456789abcdef01");
    f->owner = text(f, "workspace:\xe9\x98\xbf\xe4\xb9\x9d\xf0\x9f\x8f\xa0");
    f->cwd = text(f, "/root/workspace"); f->argc = add32(f, 3);
    f->argv0 = text(f, "sh"); text(f, "-c"); text(f, "");
    f->envc = add32(f, 2); f->env0 = text(f, "PATH=/bin:/usr/bin"); f->env1 = text(f, env1);
    f->mountc = add32(f, 1); f->kind = add32(f, AJIU_MOUNT_DIRECTORY); f->ro = add32(f, 0);
    f->source_dev = add64(f, 123); f->source_ino = add64(f, 456);
    f->source = text(f, source); f->target = text(f, target);
}

static void valid(struct fixture *f)
{
    fixture(f, "/root/workspace", "/data/user/0/com.ajiu.debug/files/projects/example", "LD_PRELOAD=/tmp/guest.so");
}

static int parse(const struct fixture *f)
{
    struct ajiu_launch l;
    int rc = ajiu_launch_parse(f->bytes, f->used, &l);
    if (!rc) ajiu_launch_free(&l);
    return rc;
}

static void add_mount(struct fixture *f, const char *source, const char *target, uint64_t ino)
{
    ++f->bytes[f->mountc + 3];
    add32(f, AJIU_MOUNT_DIRECTORY); add32(f, 0); add64(f, 123); add64(f, ino);
    text(f, source); text(f, target);
}

static int check_hosts(struct fixture *f)
{
    int checks = 0;
    const char *dir = "/storage/emulated/0/Download/\xe8\xb5\x84\xe6\x96\x99 A";
    const char *target = "/mnt/host/\xe8\xb5\x84\xe6\x96\x99 A";
    fixture(f, target, dir, "A=B"); CHECK(parse(f) == 0);
    put32(f->bytes + f->ro, 1); CHECK(parse(f) == 0);
    put32(f->bytes + f->kind, AJIU_MOUNT_FILE); CHECK(parse(f) == -1);
    const char *bad[] = { "/storage/emulated/0", "/storage/emulated/0/", "/storage/emulated/1/x",
        "/storage/emulated/00/x", "/storage/1234/x", "/mnt/media_rw/card/x", "/storage/emulated/0/Android",
        "/storage/emulated/0/aNdRoId/data/x", "/storage/emulated/0/ANDROID/media/x", "/storage/emulated/0/Android/obb/x",
        "/storage/emulated/0/../x", "/storage/emulated/0/./x", "/storage/emulated/0//x", "/storage/emulated/0/x/",
        "/storage/emulated/0/a\\b/x", "/storage/emulated/0/a\rb/x", "/data/user/0/com.ajiu/files/projects/x" };
    for (size_t i = 0; i < sizeof(bad) / sizeof(*bad); ++i) {
        char t[280]; (void)snprintf(t, sizeof(t), "/mnt/host/%s", strrchr(bad[i], '/') + 1);
        fixture(f, t, bad[i], "A=B"); CHECK(parse(f) == -1);
    }
    for (int ch = 1; ch <= 127; ++ch) {
        if (ch >= 32 && ch != 127 && ch != '\\') continue;
        char s[96], t[64];
        (void)snprintf(s, sizeof(s), "/storage/emulated/0/x%cy", ch);
        (void)snprintf(t, sizeof(t), "/mnt/host/x%cy", ch);
        fixture(f, t, s, "A=B"); CHECK(parse(f) == -1);
    }
    const char *targets[] = { "/mnt/host", "/mnt/host/", "/mnt/host/X", "/mnt/host/a/x", "/mnt/host/a/../x", "/mnt//host/x", "/mnt/host/x/" };
    for (size_t i = 0; i < sizeof(targets) / sizeof(*targets); ++i) {
        fixture(f, targets[i], "/storage/emulated/0/x", "A=B"); CHECK(parse(f) == -1);
    }
    fixture(f, AJIU_HOST_ROOT_TARGET, "/storage/emulated/0/Documents/root", "A=B"); CHECK(parse(f) == 0);
    put32(f->bytes + f->ro, 1); CHECK(parse(f) == 0);
    put32(f->bytes + f->kind, AJIU_MOUNT_HOST_ROOT_DIRECTORY); CHECK(parse(f) == -1);
    fixture(f, AJIU_HOST_ROOT_TARGET, "/", "A=B"); CHECK(parse(f) == -1);
    put32(f->bytes + f->kind, AJIU_MOUNT_HOST_ROOT_DIRECTORY); CHECK(parse(f) == -1);
    put32(f->bytes + f->mode, AJIU_IO_PTY); CHECK(parse(f) == -1);
    fixture(f, "/mnt/host/Android", "/storage/emulated/0/AndroidX/Android", "A=B"); CHECK(parse(f) == 0);
    fixture(f, "/mnt/host/x", "/storage/emulated/10/x", "A=B");
    put32(f->bytes + f->uid, 1010445); put32(f->bytes + f->gid, 1010445);
    put32(f->bytes + f->groups + 12, 1020445); CHECK(parse(f) == 0);
    struct pair { const char *s1, *t1, *s2, *t2; uint64_t ino; int valid; } pairs[] = {
        { "Projects", "/root/workspace", "projects/A", "/mnt/host/A", 457, 0 },
        { "p/A", "/root/workspace", "P", "/mnt/host/P", 457, 0 },
        { "X", "/mnt/host/X", "x", "/root/workspace", 457, 0 },
        { "a", "/mnt/host/a", "A/b", "/mnt/host/b", 457, 0 },
        { "a/b", "/mnt/host/b", "other/B", "/mnt/host/B", 457, 0 },
        { "a/b", "/mnt/host/b", "other/c", "/root/workspace", 456, 0 },
        { "a/b", "/mnt/host/b", "other/c", "/mnt/host/c", 456, 0 },
        { "a/b", "/mnt/host/b", "a/B2", "/mnt/host/B2", 457, 1 }
    };
    for (size_t i = 0; i < sizeof(pairs) / sizeof(*pairs); ++i) for (int reverse = 0; reverse < 2; ++reverse) {
        char a[128], b[128]; const struct pair *p = &pairs[i];
        (void)snprintf(a, sizeof(a), "/storage/emulated/0/%s", reverse ? p->s2 : p->s1);
        (void)snprintf(b, sizeof(b), "/storage/emulated/0/%s", reverse ? p->s1 : p->s2);
        fixture(f, reverse ? p->t2 : p->t1, a, "A=B"); add_mount(f, b, reverse ? p->t1 : p->t2, p->ino);
        CHECK(parse(f) == (p->valid ? 0 : -1));
    }
    valid(f);
    for (unsigned int i = 0; i < 9; ++i) {
        char src[64], tgt[64]; (void)snprintf(src, sizeof(src), "/storage/emulated/0/n%u", i);
        (void)snprintf(tgt, sizeof(tgt), "/mnt/host/n%u", i); add_mount(f, src, tgt, 100 + i);
        CHECK(parse(f) == (i < 8 ? 0 : -1));
    }
    return 0;
}

static size_t review_base(struct fixture *f, const char *owner, const char *command)
{
    valid(f); f->used = f->owner;
    text(f, owner); text(f, "/"); add32(f, 1); text(f, command); add32(f, 0);
    f->mountc = add32(f, 0);
    add_mount(f, "/storage/emulated/0/Documents/notes", "/mnt/host/notes", 1234);
    return f->used;
}

static void add_review(struct fixture *f, uint32_t mode, const char *label)
{
    add32(f, UINT32_C(0x52564631)); add32(f, mode);
    add64(f, UINT64_C(0x100000002)); add64(f, UINT64_C(0x300000004));
    add64(f, UINT64_C(0x100000002)); add64(f, UINT64_C(0x500000006)); text(f, label);
}

#define FIXTURE_PREFIX "/data/user/0/com.ajiu.debug/cache/chroot-review-fixtures/0123456789abcdef01234567/"
static int check_review_launch(struct fixture *f)
{
    int checks = 0;
    const char *label = FIXTURE_PREFIX "a Note-1.txt";
    size_t end = review_base(f, "chat:session-1", "sh");
    struct ajiu_launch l;
    CHECK(ajiu_launch_parse(f->bytes, end, &l) == 0 && l.review.source == AJIU_SOURCE_NONE && !l.review.display_path);
    ajiu_launch_free(&l);
    add_review(f, 1, label);
    CHECK(ajiu_launch_parse(f->bytes, f->used, &l) == 0);
    CHECK(l.review.source == AJIU_SOURCE_FIXTURE && l.review.mode == 1 && !strcmp(l.review.display_path, label) &&
        !strcmp(l.review.package, "com.ajiu.debug") && !strcmp(l.review.nonce, "0123456789abcdef01234567"));
    CHECK(l.review.parent_dev == UINT64_C(0x100000002) && l.review.parent_ino == UINT64_C(0x300000004) &&
        l.review.file_dev == l.review.parent_dev && l.review.file_ino == UINT64_C(0x500000006));
    ajiu_launch_free(&l);
    for (size_t n = end + 1; n < f->used; ++n) {
        CHECK(ajiu_launch_parse(f->bytes, n, &l) == -1 && !l.review.display_path && l.review.source == AJIU_SOURCE_NONE);
    }
    f->bytes[f->used++] = 0; CHECK(parse(f) == -1);
    f->used = end; add_review(f, 0, AJIU_REVIEW_HOSTS_PATH);
    CHECK(ajiu_launch_parse(f->bytes, f->used, &l) == 0 && l.review.source == AJIU_SOURCE_HOSTS && !l.review.mode);
    ajiu_launch_free(&l); put32(f->bytes + end + 4, 1); CHECK(parse(f) == -1);
    f->used = end; add_review(f, 0, label); CHECK(parse(f) == 0);
    put32(f->bytes + f->mode, AJIU_IO_PTY); CHECK(parse(f) == -1); put32(f->bytes + f->mode, AJIU_IO_STDIO);
    put32(f->bytes + end, 1); CHECK(parse(f) == -1);
    f->used = end; add_review(f, 2, label); CHECK(parse(f) == -1);
    for (size_t off = 8; off < 40; off += 8) {
        f->used = end; add_review(f, 1, label); memset(f->bytes + end + off, 0, 8); CHECK(parse(f) == -1);
    }
    f->used = end; add_review(f, 1, label); f->bytes[end + 31] ^= 1; CHECK(parse(f) == -1);
    f->used = end; add_review(f, 1, label); memcpy(f->bytes + end + 32, f->bytes + end + 16, 8); CHECK(parse(f) == -1);
    f->used = end; add_review(f, 1, label); put32(f->bytes + end + 40, 4096); CHECK(parse(f) == -1);
    f->used = end; add_review(f, 1, label); f->bytes[f->used - 1] = 0; CHECK(parse(f) == -1);
    const char *bad_owner[] = { "chat:", "chat:   ", "chat:\xc2\xa0", "chat:a\nb", "chat:x\xc2\x80", "CHaT:x", "terminal:x", "file_worker:1" };
    for (size_t i = 0; i < sizeof(bad_owner) / sizeof(*bad_owner); ++i) {
        review_base(f, bad_owner[i], "sh"); add_review(f, 0, label); CHECK(parse(f) == -1);
    }
    review_base(f, "chat:session", "/run/ajiu-file-worker"); add_review(f, 0, label); CHECK(parse(f) == -1);
    end = review_base(f, "chat:\xe9\x98\xbf\xe4\xb9\x9d", "sh");
    const char *bad_path[] = { "", "/", "/system/etc", "/system/etc/hosts/", "/etc/hosts", "/proc/self/status", "/sys/kernel/notes",
        "/data/user/0/com.other/cache/chroot-review-fixtures/0123456789abcdef01234567/a",
        "/data/user/00/com.ajiu/cache/chroot-review-fixtures/0123456789abcdef01234567/a",
        "/data/user/1/com.ajiu/cache/chroot-review-fixtures/0123456789abcdef01234567/a",
        "/data/user/0/com.ajiu/files/chroot-review-fixtures/0123456789abcdef01234567/a",
        "/data/user/0/com.ajiu/cache/chroot-review-fixtures/0123456789abcdef0123456A/a",
        FIXTURE_PREFIX, FIXTURE_PREFIX ".", FIXTURE_PREFIX "..", FIXTURE_PREFIX "a/b", FIXTURE_PREFIX "\\", FIXTURE_PREFIX "\xc3\xa9" };
    for (size_t i = 0; i < sizeof(bad_path) / sizeof(*bad_path); ++i) {
        f->used = end; add_review(f, 0, bad_path[i]); CHECK(parse(f) == -1);
    }
    char long_name[sizeof(FIXTURE_PREFIX) + 256] = FIXTURE_PREFIX;
    char *name = long_name + strlen(long_name); memset(name, 'a', 256); name[256] = 0;
    f->used = end; add_review(f, 0, long_name); CHECK(parse(f) == -1);
    name[255] = 0; f->used = end; add_review(f, 0, long_name); CHECK(parse(f) == 0);
    return 0;
}

static int check_host_directory_launch(struct fixture *f)
{
    int checks = 0;
    size_t end = review_base(f, "chat:session-1", "sh");
    add32(f, AJIU_HOST_DIRECTORY_MAGIC); add32(f, AJIU_HOST_DIRECTORY_POLICY_VERSION);
    static const unsigned char extension[] = { 0x48, 0x56, 0x46, 0x31, 0, 0, 0, 1 };
    CHECK(f->used == end + sizeof(extension) && !memcmp(f->bytes + end, extension, sizeof(extension)));
    struct ajiu_launch l;
    CHECK(ajiu_launch_parse(f->bytes, f->used, &l) == 0);
    CHECK(l.review.source == AJIU_SOURCE_HOST_DIRECTORY && l.review.mode == 1 &&
        !strcmp(l.review.display_path, AJIU_HOST_DIRECTORY_TARGET));
    CHECK(!l.review.parent_dev && !l.review.parent_ino && !l.review.file_dev && !l.review.file_ino &&
        !l.review.package[0] && !l.review.nonce[0] && l.mountc == 1);
    ajiu_launch_free(&l);
    for (size_t n = end + 1; n < f->used; ++n)
        CHECK(ajiu_launch_parse(f->bytes, n, &l) == -1 && errno == EPROTO && !l.review.display_path &&
            l.review.source == AJIU_SOURCE_NONE);
    put32(f->bytes + f->mode, AJIU_IO_PTY); CHECK(parse(f) == -1);
    put32(f->bytes + f->mode, AJIU_IO_STDIO);
    static const uint32_t versions[] = { 0, 2, UINT32_MAX };
    for (size_t i = 0; i < sizeof(versions) / sizeof(*versions); ++i) {
        put32(f->bytes + end + 4, versions[i]); CHECK(parse(f) == -1);
    }
    put32(f->bytes + end + 4, 1);
    put32(f->bytes + end, UINT32_C(0x31465648)); CHECK(parse(f) == -1);
    put32(f->bytes + end, AJIU_HOST_DIRECTORY_MAGIC);
    for (unsigned int byte = 0; byte <= 255; ++byte) {
        f->bytes[end + 8] = (unsigned char)byte; f->used = end + 9; CHECK(parse(f) == -1);
    }
    f->used = end + 8; add_review(f, 1, FIXTURE_PREFIX "item"); CHECK(parse(f) == -1);
    f->used = end; add_review(f, 1, FIXTURE_PREFIX "item");
    add32(f, AJIU_HOST_DIRECTORY_MAGIC); add32(f, 1); CHECK(parse(f) == -1);
    f->used = end; add32(f, AJIU_HOST_DIRECTORY_MAGIC); add32(f, 1);
    text(f, "/system/etc/hosts"); CHECK(parse(f) == -1);
    const char *bad_owner[] = { "chat:", "chat: ", "chat:\xc2\xa0", "chat:\xe3\x80\x80", "chat:a\nb",
        "chat:x\xc2\x80", "chat:x\x7f", "chat:x\xc2\x9f", "CHAT:x", "workspace:x", "terminal:x", "file_worker:1" };
    for (size_t i = 0; i < sizeof(bad_owner) / sizeof(*bad_owner); ++i) {
        review_base(f, bad_owner[i], "sh"); add32(f, AJIU_HOST_DIRECTORY_MAGIC); add32(f, 1); CHECK(parse(f) == -1);
    }
    char owner[5 + 386] = "chat:";
    memset(owner + 5, 'x', 385); owner[390] = 0;
    review_base(f, owner, "sh"); add32(f, AJIU_HOST_DIRECTORY_MAGIC); add32(f, 1); CHECK(parse(f) == -1);
    owner[389] = 0;
    review_base(f, owner, "sh"); add32(f, AJIU_HOST_DIRECTORY_MAGIC); add32(f, 1); CHECK(parse(f) == 0);
    review_base(f, "chat:session", "/run/ajiu-file-worker");
    add32(f, AJIU_HOST_DIRECTORY_MAGIC); add32(f, 1); CHECK(parse(f) == -1);
    review_base(f, "chat:\xe9\x98\xbf\xe4\xb9\x9d", "sh");
    f->used = f->mountc; add32(f, 0); add32(f, AJIU_HOST_DIRECTORY_MAGIC); add32(f, 1);
    CHECK(ajiu_launch_parse(f->bytes, f->used, &l) == 0 && !l.mountc && l.review.source == AJIU_SOURCE_HOST_DIRECTORY);
    ajiu_launch_free(&l);
    printf("HVF1 launch checks passed: %d; layout, owner, STDIO, version, trailing bytes and RVF1 exclusion.\n", checks);
    return 0;
}

static int fixture_stdin(void)
{
    unsigned char *bytes = malloc(AJIU_MAX_FRAME_BYTES + 1);
    if (!bytes) return 2;
    size_t size = fread(bytes, 1, AJIU_MAX_FRAME_BYTES + 1, stdin);
    struct ajiu_launch l;
    int rc = ferror(stdin) ? -1 : ajiu_launch_parse(bytes, size, &l);
    free(bytes);
    if (rc < 0) { fputs("Launch fixture rejected.\n", stderr); return 1; }
    ajiu_launch_free(&l);
    puts("Launch fixture accepted; no process, mount or file writes.");
    return 0;
}

int main(int argc, char **argv)
{
    if (argc == 2 && !strcmp(argv[1], "--fixture-stdin")) return fixture_stdin();
    if (argc != 1) return 2;
    int checks = 0;
    struct fixture *f = malloc(sizeof(*f));
    CHECK(f != NULL);
    CHECK(check_hosts(f) == 0);
    CHECK(check_review_launch(f) == 0);
    CHECK(check_host_directory_launch(f) == 0);
    valid(f);
    struct ajiu_launch l;
    CHECK(ajiu_launch_parse(f->bytes, f->used, &l) == 0);
    CHECK(l.uid == 10445 && l.gid == l.uid && l.group_count == 6 && l.groups[5] == 99909997);
    CHECK(l.rootfs_dev == UINT64_C(0x100000002) && l.rootfs_ino == UINT64_C(0x300000004));
    CHECK(l.argc == 3 && !strcmp(l.argv[2], "") && l.argv[3] == NULL && l.env[2] == NULL);
    CHECK(!strcmp(l.env[1], "LD_PRELOAD=/tmp/guest.so"));
    CHECK(l.mountc == 1 && l.mounts[0].source_dev == 123 && l.mounts[0].source_ino == 456);
    ajiu_launch_free(&l);
    for (size_t size = 0; size < f->used; ++size) {
        CHECK(ajiu_launch_parse(f->bytes, size, &l) == -1);
        CHECK(l.argc == 0 && l.instance_id == NULL);
    }
    CHECK(ajiu_launch_parse(NULL, 0, &l) == -1);
    CHECK(ajiu_launch_parse(f->bytes, AJIU_MAX_FRAME_BYTES + 1, &l) == -1);
    f->bytes[f->used++] = 0; CHECK(parse(f) == -1);
    valid(f); memset(f->bytes, 0, 32); CHECK(parse(f) == -1);
    valid(f); put32(f->bytes + f->uid, 0); put32(f->bytes + f->gid, 0); CHECK(parse(f) == -1);
    valid(f); put32(f->bytes + f->uid, 9999); CHECK(parse(f) == -1);
    valid(f); put32(f->bytes + f->uid, UINT32_MAX); CHECK(parse(f) == -1);
    valid(f); put32(f->bytes + f->gid, 10446); CHECK(parse(f) == -1);
    for (uint32_t group = 0; group < 10000; ++group) {
        if (group == 1079 || group == 3003 || group == 9997) continue;
        CHECK(!ajiu_launch_group_allowed(10445, group));
    }
    CHECK(ajiu_launch_group_allowed(10445, 10445));
    CHECK(ajiu_launch_group_allowed(10445, 30445));
    CHECK(ajiu_launch_group_allowed(10445, 40445));
    CHECK(ajiu_launch_group_allowed(10445, 50445));
    CHECK(ajiu_launch_group_allowed(110445, 120445));
    CHECK(ajiu_launch_group_allowed(110445, 109997));
    CHECK(!ajiu_launch_group_allowed(10445, 20446));
    valid(f); put32(f->bytes + f->group_count, 33); CHECK(parse(f) == -1);
    valid(f); put32(f->bytes + f->groups, 0); CHECK(parse(f) == -1);
    valid(f); put32(f->bytes + f->groups, 3003); CHECK(parse(f) == -1);
    valid(f); put32(f->bytes + f->mode, 2); CHECK(parse(f) == -1);
    valid(f); put32(f->bytes + f->lease, 4999); CHECK(parse(f) == -1);
    valid(f); put32(f->bytes + f->lease, 60001); CHECK(parse(f) == -1);
    valid(f); put32(f->bytes + f->lease, 5000); put32(f->bytes + f->timeout, 0); CHECK(parse(f) == 0);
    valid(f); put32(f->bytes + f->timeout, 1800001); CHECK(parse(f) == -1);
    valid(f); memset(f->bytes + f->dev, 0, 8); CHECK(parse(f) == -1);
    valid(f); memset(f->bytes + f->ino, 0, 8); CHECK(parse(f) == -1);
    valid(f); f->bytes[f->owner + 4] = 0; CHECK(parse(f) == -1);
    static const unsigned char bad_utf8[][4] = { {0xc0,0x80,0x61,0x61}, {0xed,0xa0,0x80,0x61},
        {0xf4,0x90,0x80,0x80}, {0x80,0x61,0x61,0x61}, {0xe2,0x28,0xa1,0x61} };
    for (size_t i = 0; i < sizeof(bad_utf8) / sizeof(*bad_utf8); ++i) {
        valid(f); memcpy(f->bytes + f->owner + 4, bad_utf8[i], 4); CHECK(parse(f) == -1);
    }
    valid(f); f->bytes[f->owner + 4 + strlen("workspace:\xe9\x98\xbf\xe4\xb9\x9d\xf0\x9f\x8f\xa0") - 1] = 0xf0; CHECK(parse(f) == -1);
    valid(f); put32(f->bytes + f->owner, 513); CHECK(parse(f) == -1);
    valid(f); f->bytes[f->cwd + 4] = 'r'; CHECK(parse(f) == -1);
    valid(f); put32(f->bytes + f->argc, 0); CHECK(parse(f) == -1);
    valid(f); put32(f->bytes + f->argc, 257); CHECK(parse(f) == -1);
    valid(f); put32(f->bytes + f->argv0, 65537); CHECK(parse(f) == -1);
    valid(f); put32(f->bytes + f->argv0, 0); CHECK(parse(f) == -1);
    valid(f); put32(f->bytes + f->envc, 257); CHECK(parse(f) == -1);
    fixture(f, "/root/workspace", "/data/user/0/com.ajiu.debug/files/projects/example", "PATH=duplicate"); CHECK(parse(f) == -1);
    static const char *const bad_env[] = { "NOEQUAL", "=empty", "0KEY=bad", "A-B=bad", "\xc3\xa9=bad" };
    for (size_t i = 0; i < sizeof(bad_env) / sizeof(*bad_env); ++i) {
        fixture(f, "/root/workspace", "/data/user/0/com.ajiu.debug/files/projects/example", bad_env[i]); CHECK(parse(f) == -1);
    }
    valid(f); put32(f->bytes + f->mountc, 33); CHECK(parse(f) == -1);
    valid(f); put32(f->bytes + f->kind, 3); CHECK(parse(f) == -1);
    valid(f); put32(f->bytes + f->ro, 2); CHECK(parse(f) == -1);
    valid(f); memset(f->bytes + f->source_dev, 0, 8); CHECK(parse(f) == -1);
    valid(f); memset(f->bytes + f->source_ino, 0, 8); CHECK(parse(f) == -1);
    static const char *const bad_targets[] = { "/", "/proc", "/dev/pts", "/sys", "/tmp/x", "/run/x", "/etc", "/bin",
        "/root/../etc", "/root/./workspace", "/root//workspace", "/root/workspace/", "/root/workspace/child",
        "/root/.aicode", "/root/.aicode/credentials", "/root/.aicode/skills/child", "/root/.aicode/provider" };
    for (size_t i = 0; i < sizeof(bad_targets) / sizeof(*bad_targets); ++i) {
        fixture(f, bad_targets[i], "/data/user/0/com.ajiu.debug/files/projects/example", "A=B"); CHECK(parse(f) == -1);
    }
    static const char *const bad_sources[] = { "/", "/data", "/data/system", "/data/user/0/com.ajiu.debug",
        "/data/user/0/com.ajiu.debug/files", "/data/user/0/com.ajiu.debug/files/aicode", "/data/user/0/com.other/files/projects/a",
        "/data/user/0/com.ajiu.debug/files/projects/../aicode", "/proc/self/fd/3", "/data/user/0/com.ajiu.debug/files/projects//x" };
    for (size_t i = 0; i < sizeof(bad_sources) / sizeof(*bad_sources); ++i) {
        fixture(f, "/root/workspace", bad_sources[i], "A=B"); CHECK(parse(f) == -1);
    }
    fixture(f, "/root", "/data/user/0/com.ajiu/files/chroot-home/0123456789abcdef01234567", "A=B"); CHECK(parse(f) == 0);
    fixture(f, "/root", "/data/user/0/com.ajiu/files/aicode", "A=B"); CHECK(parse(f) == -1);
    fixture(f, "/root/.aicode/skills", "/data/user/0/com.ajiu/files/aicode/skills", "A=B");
    CHECK(parse(f) == -1); put32(f->bytes + f->ro, 1); CHECK(parse(f) == 0);
    fixture(f, "/root/.aicode/plugins", "/data/user/0/com.ajiu/files/aicode/plugins", "A=B"); CHECK(parse(f) == 0);
    fixture(f, "/root/.aicode/tool-output", "/data/user/0/com.ajiu/files/aicode/tool-output", "A=B"); CHECK(parse(f) == 0);
    static const char *const private_sources[] = { "/data/user/0/com.ajiu/files/aicode",
        "/data/user/0/com.ajiu/files/aicode/mcp-oauth", "/data/user/0/com.ajiu/files/credentials",
        "/data/user/0/com.other/files/aicode/tool-output", "/data/user/1/com.ajiu/files/aicode/tool-output" };
    static const char *const config_targets[] = { "/root", "/root/.aicode", "/root/.aicode/tool-output",
        "/root/.aicode/mcp-oauth", "/root/.aicode/credentials" };
    for (size_t i = 0; i < sizeof(private_sources) / sizeof(*private_sources); ++i)
        for (size_t j = 0; j < sizeof(config_targets) / sizeof(*config_targets); ++j) {
            fixture(f, config_targets[j], private_sources[i], "A=B"); CHECK(parse(f) == -1);
        }
    static const char *const readonly_config[] = { "skills", "agents", "docs", "bin", "lib", "prompts.custom", "git-auth" };
    for (size_t i = 0; i < sizeof(readonly_config) / sizeof(*readonly_config); ++i) {
        char source[128], target[128];
        CHECK(snprintf(source, sizeof(source), "/data/user/0/com.ajiu/files/aicode/%s", readonly_config[i]) > 0);
        CHECK(snprintf(target, sizeof(target), "/root/.aicode/%s", readonly_config[i]) > 0);
        fixture(f, target, source, "A=B"); CHECK(parse(f) == -1);
        put32(f->bytes + f->ro, 1); CHECK(parse(f) == 0);
    }
    fixture(f, "/root/.aicode/git-auth", "/data/user/0/com.ajiu/files/aicode", "A=B");
    put32(f->bytes + f->ro, 1); CHECK(parse(f) == -1);
    fixture(f, "/root/.aicode/git-auth", "/data/user/0/com.other/files/aicode/git-auth", "A=B");
    put32(f->bytes + f->ro, 1); CHECK(parse(f) == -1);
    fixture(f, "/root/.aicode/git-auth/child", "/data/user/0/com.ajiu/files/aicode/git-auth", "A=B");
    put32(f->bytes + f->ro, 1); CHECK(parse(f) == -1);
    fixture(f, "/etc/resolv.conf", "/data/user/0/com.ajiu/files/chroot-dns/0123456789abcdef01234567/resolv.conf", "A=B");
    put32(f->bytes + f->kind, 2); CHECK(parse(f) == -1); put32(f->bytes + f->ro, 1); CHECK(parse(f) == 0);
    valid(f); put32(f->bytes + f->mountc, 0); f->used = f->mountc + 4; CHECK(parse(f) == 0);
    valid(f);
    memmove(f->bytes + f->groups, f->bytes + f->groups + 24, f->used - f->groups - 24);
    f->used -= 24; put32(f->bytes + f->group_count, 0); CHECK(parse(f) == 0);
    valid(f);
    size_t entry_bytes = f->used - f->kind;
    memcpy(f->bytes + f->used, f->bytes + f->kind, entry_bytes); f->used += entry_bytes;
    put32(f->bytes + f->mountc, 2); CHECK(parse(f) == -1);
    valid(f); f->used = f->argc; add32(f, 256);
    for (size_t i = 0; i < 256; ++i) text(f, "a");
    add32(f, 0); add32(f, 0); CHECK(parse(f) == 0);
    valid(f); f->used = f->argc; add32(f, 2); text(f, "sh");
    char *longarg = malloc(65538); CHECK(longarg != NULL);
    memset(longarg, 'a', 65536); longarg[65536] = 0;
    text(f, longarg); add32(f, 0); add32(f, 0); CHECK(parse(f) == 0);
    valid(f); f->used = f->argc; add32(f, 2); text(f, "sh");
    longarg[65536] = 'a'; longarg[65537] = 0;
    text(f, longarg); add32(f, 0); add32(f, 0); CHECK(parse(f) == -1);
    free(longarg);
    valid(f); f->used = f->cwd;
    char longpath[260]; longpath[0] = '/'; memset(longpath + 1, 'x', 256); longpath[257] = 0;
    text(f, longpath); add32(f, 1); text(f, "sh"); add32(f, 0); add32(f, 0); CHECK(parse(f) == -1);
    static const char *const bad_cwd[] = { "", "root", "/root/..", "/root/./workspace", "/root//workspace", "/root/workspace/" };
    for (size_t i = 0; i < sizeof(bad_cwd) / sizeof(*bad_cwd); ++i) {
        valid(f); f->used = f->cwd; text(f, bad_cwd[i]); add32(f, 1); text(f, "sh"); add32(f, 0); add32(f, 0);
        CHECK(parse(f) == -1);
    }
    valid(f); f->used = f->cwd; text(f, "/"); add32(f, 1); text(f, "sh"); add32(f, 0); add32(f, 0); CHECK(parse(f) == 0);
    struct ajiu_launch_session s;
    struct ajiu_frame_header h;
    ajiu_launch_session_init(&s);
    valid(f); h = (struct ajiu_frame_header){ AJIU_LAUNCH, (uint32_t)f->used };
    CHECK(ajiu_launch_session_accept(&s, &h, f->bytes, &l) == 0 && s.launch_seen && s.phase == AJIU_PHASE_PREPARED);
    ajiu_launch_free(&l);
    CHECK(ajiu_launch_session_accept(&s, &h, f->bytes, &l) == -1 && s.phase == AJIU_PHASE_CLOSED);
    h = (struct ajiu_frame_header){ AJIU_GO, 0 };
    CHECK(ajiu_launch_session_accept(&s, &h, NULL, NULL) == -1);
    ajiu_launch_session_init(&s); h = (struct ajiu_frame_header){ AJIU_LAUNCH, (uint32_t)f->used };
    CHECK(ajiu_launch_session_accept(&s, &h, f->bytes, &l) == 0); ajiu_launch_free(&l);
    h = (struct ajiu_frame_header){ AJIU_HEARTBEAT, 0 };
    CHECK(ajiu_launch_session_accept(&s, &h, NULL, NULL) == 0);
    h = (struct ajiu_frame_header){ AJIU_GO, 0 };
    CHECK(ajiu_launch_session_accept(&s, &h, NULL, NULL) == 0 && s.go_seen && s.phase == AJIU_PHASE_RUNNING);
    CHECK(ajiu_launch_session_accept(&s, &h, NULL, NULL) == -1 && s.phase == AJIU_PHASE_CLOSED);
    s = (struct ajiu_launch_session){ .phase = AJIU_PHASE_RUNNING, .launch_seen = 1, .go_seen = 1 };
    h = (struct ajiu_frame_header){ AJIU_STDIN_EOF, 0 };
    CHECK(ajiu_launch_session_accept(&s, &h, NULL, NULL) == 0);
    h = (struct ajiu_frame_header){ AJIU_STDIN, 1 };
    CHECK(ajiu_launch_session_accept(&s, &h, (const unsigned char *)"x", NULL) == -1);
    s = (struct ajiu_launch_session){ .phase = AJIU_PHASE_PREPARED, .launch_seen = 1 };
    h = (struct ajiu_frame_header){ AJIU_STOP, 0 };
    CHECK(ajiu_launch_session_accept(&s, &h, NULL, NULL) == 0 && s.phase == AJIU_PHASE_STOPPING);
    CHECK(ajiu_launch_session_accept(&s, &h, NULL, NULL) == -1);
    ajiu_launch_session_init(&s); h = (struct ajiu_frame_header){ AJIU_GO, 0 };
    CHECK(ajiu_launch_session_accept(&s, &h, NULL, NULL) == -1 && s.phase == AJIU_PHASE_CLOSED);
    ajiu_launch_session_init(&s); h = (struct ajiu_frame_header){ AJIU_STDIN, 1 };
    CHECK(ajiu_launch_session_accept(&s, &h, (const unsigned char *)"x", NULL) == -1);
    s = (struct ajiu_launch_session){ .phase = AJIU_PHASE_RUNNING, .launch_seen = 1, .go_seen = 1 };
    h = (struct ajiu_frame_header){ AJIU_LAUNCH, (uint32_t)f->used };
    CHECK(ajiu_launch_session_accept(&s, &h, f->bytes, &l) == -1 && s.phase == AJIU_PHASE_CLOSED);
    s = (struct ajiu_launch_session){ .phase = AJIU_PHASE_RUNNING, .launch_seen = 1, .go_seen = 1 };
    h = (struct ajiu_frame_header){ AJIU_SIGNAL, 1 };
    const unsigned char invalid_signal = 9;
    CHECK(ajiu_launch_session_accept(&s, &h, &invalid_signal, NULL) == -1);
    unsigned char watch = 1, stats[32] = {0}, encoded[AJIU_HEADER_BYTES];
    h = (struct ajiu_frame_header){ AJIU_WATCH, 1 };
    CHECK(ajiu_validate_input(AJIU_PHASE_PREPARED, &h, &watch) == -1);
    CHECK(ajiu_validate_input(AJIU_PHASE_STOPPING, &h, &watch) == -1);
    s = (struct ajiu_launch_session){ .phase = AJIU_PHASE_RUNNING, .launch_seen = 1, .go_seen = 1 };
    CHECK(ajiu_launch_session_accept(&s, &h, &watch, NULL) == 0 && s.phase == AJIU_PHASE_RUNNING);
    watch = 0;
    CHECK(ajiu_launch_session_accept(&s, &h, &watch, NULL) == 0 && s.phase == AJIU_PHASE_RUNNING);
    watch = 2;
    CHECK(ajiu_launch_session_accept(&s, &h, &watch, NULL) == -1 && s.phase == AJIU_PHASE_CLOSED);
    CHECK(ajiu_encode_header(encoded, AJIU_WATCH, 0) == -1);
    CHECK(ajiu_encode_header(encoded, AJIU_STATS, 31) == -1);
    CHECK(ajiu_encode_header(encoded, AJIU_STATS, sizeof(stats)) == 0);
    h = (struct ajiu_frame_header){ AJIU_STATS, sizeof(stats) };
    CHECK(ajiu_validate_input(AJIU_PHASE_RUNNING, &h, stats) == -1);
    free(f);
    printf("Native launch parsing checks passed: %d; no process, mount or file writes.\n", checks);
    return 0;
}
