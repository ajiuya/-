#define main installer_main_unused
#include "rootfs_install.c"
#undef main
#include <assert.h>

static int directory(int parent, const char *name)
{
    assert(mkdirat(parent, name, 0700) == 0);
    int fd = openat(parent, name, DIR_FLAGS);
    assert(fd >= 0);
    return fd;
}

static void sample(int parent, const char *name)
{
    int fd = openat(parent, name, O_CREAT | O_EXCL | O_WRONLY | O_NOFOLLOW, 0600);
    assert(fd >= 0 && exact_write(fd, "test", 4) == 0);
    close(fd);
}

int main(void)
{
    deadline = monotonic_ms() + 30000;
    int local = open(".", DIR_FLAGS);
    assert(local >= 0);
    struct install src = { .root = directory(local, "source") };
    assert(!fstat(src.root, &src.root_stat) && !mount_identity(src.root, &src.mount_id));
    const char *const dirs[] = { "root", "dev", "etc", "tmp", "proc", "run", "usr" };
    for (size_t i = 0; i < sizeof(dirs)/sizeof(*dirs); ++i) close(directory(src.root, dirs[i]));
    sample(src.root, "etc/resolv.conf");
    sample(src.root, "tmp/volatile");
    sample(src.root, "usr/program");
    assert(linkat(src.root, "usr/program", src.root, "usr/copy", 0) == 0);
    assert(symlinkat("usr/program", src.root, "bin") == 0);
    struct install home = { .root = directory(local, "home-src") };
    assert(!fstat(home.root, &home.root_stat) && !mount_identity(home.root, &home.mount_id));
    sample(home.root, ".instance");
    close(directory(home.root, ".aicode"));
    sample(home.root, ".aicode/apt-runtime.conf");
    close(directory(home.root, "workspace"));
    sample(home.root, "workspace/shared");
    sample(home.root, "keep");
    struct mutable_tree roots = {0}, users = {0};
    assert(mutable_scan(&src, &roots, src.root, "", 0, SIZE_MAX) == 0);
    assert(mutable_scan(&home, &users, home.root, "", 0, SIZE_MAX) == 0);
    int stream = openat(local, "test.archive", O_CREAT | O_EXCL | O_RDWR, 0600);
    int original = dup(STDOUT_FILENO);
    assert(stream >= 0 && original >= 0 && dup2(stream, STDOUT_FILENO) >= 0);
    struct snap_output out = {0};
    uint64_t disk = 0;
    assert(snap_write("MSB1", 4) == 0);
    assert(!snap_export_tree(&src, &roots, 10234, false, false, &out, &disk));
    assert(!snap_export_tree(&home, &users, 10234, true, false, &out, &disk));
    assert(out.content == 8 && out.count == 12);
    unsigned char end[20] = {0};
    snap_put32(end+4, out.count); snap_put64(end+8, out.content); snap_put32(end+16, 0x454e4431);
    assert(snap_write(end, sizeof(end)) == 0);
    assert(dup2(original, STDOUT_FILENO) >= 0 && lseek(stream, 0, SEEK_SET) == 0 && dup2(stream, STDIN_FILENO) >= 0);
    struct install dst = { .local = local, .base = directory(local, "base"), .base_known = true, .root_known = true,
        .root_created = true, .views_known = true, .views_created = true, .name = "base" };
    dst.root = directory(dst.base, "root"); dst.views = directory(dst.base, "views");
    dst.manifest = openat(dst.base, "manifest", O_CREAT | O_EXCL | O_WRONLY, 0600);
    assert(!fstat(dst.base, &dst.base_stat) && !fstat(dst.root, &dst.root_stat) && !fstat(dst.views, &dst.views_stat));
    assert(!mount_identity(dst.base, &dst.mount_id));
    struct snapshot_home h = { .parent = local, .fd = directory(local, "home"), .uid = getuid(), .name = "home" };
    assert(!fstat(h.fd, &h.identity) && !mount_identity(h.fd, &h.mount));
    struct snap_restore r = {0};
    int result = snap_restore_stream(&dst, &h, &r);
    if (result) fprintf(stderr, "restore: errno=%d root=%zu home=%zu offset=%jd\n", errno, r.files[0].count,
        r.files[1].count, (intmax_t)lseek(stream, 0, SEEK_CUR));
    assert(result == 0);
    struct stat a, b;
    assert(fstatat(dst.root, "usr/program", &a, 0) == 0 && fstatat(dst.root, "usr/copy", &b, 0) == 0 && same_object(&a, &b));
    assert(fstatat(dst.root, "bin", &a, AT_SYMLINK_NOFOLLOW) == 0 && S_ISLNK(a.st_mode));
    assert(fstatat(dst.root, "etc/resolv.conf", &a, 0) == 0 && !a.st_size);
    assert(fstatat(dst.root, "tmp/volatile", &a, 0) < 0 && errno == ENOENT);
    assert(snap_count_dir(h.fd, 1) == 1 && !fstatat(h.fd, "keep", &a, 0) && a.st_size == 4);
    unsigned char record[32] = {0};
    snap_put32(record, 2);
    assert(snap_create(&dst, &r, false, "../escape", record, 12345) < 0);
    assert(snap_create(&dst, &r, true, ".instance", record, 12345) < 0);
    assert(snap_create(&dst, &r, true, ".aicode/secret", record, 12345) < 0);
    assert(snap_create(&dst, &r, false, "bin/escape", record, 12345) < 0);
    snap_put32(record+8, 04755);
    assert(snap_create(&dst, &r, false, "unsafe", record, 12345) < 0);
    snap_put32(record, 1); snap_put32(record+8, 02775);
    assert(snap_create(&dst, &r, false, "unsafe-dir", record, 12345) < 0);
    snap_put32(record, 5); snap_put32(record+8, 0600);
    assert(snap_create(&dst, &r, false, "special", record, 12345) < 0);
    snap_put32(record, 4); snap_put32(record+20, UINT32_MAX);
    assert(snap_create(&dst, &r, false, "unbound", record, 12345) < 0);
    snap_put32(record, 2); snap_put32(record+20, 0); snap_put64(record+24, SNAP_MAX_BYTES+1);
    assert(snap_create(&dst, &r, false, "oversize", record, 12345) < 0);
    assert(!snap_rollback_tree(&dst, &r.files[0]) && snap_count_dir(dst.root, 0) == 0);
    snap_free(&roots); snap_free(&users); snap_free(r.files); snap_free(r.files+1);
    puts("CHROOT snapshot: private round trip, filtering, hardlink, limits and rollback passed.");
    return 0;
}
