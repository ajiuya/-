#ifndef AJIU_ROOTFS_SNAPSHOT_H
#define AJIU_ROOTFS_SNAPSHOT_H

#define SNAP_MAX_BYTES (UINT64_C(32) << 30)
#define SNAP_APP_ID UINT32_C(0xfffffffe)

struct snapshot_home {
    int parent, fd;
    uint32_t uid;
    uint64_t mount;
    struct stat identity;
    const char *name;
};

static void snap_put32(unsigned char *p, uint32_t value)
{
    p[0] = value >> 24; p[1] = value >> 16; p[2] = value >> 8; p[3] = value;
}

static void snap_put64(unsigned char *p, uint64_t value)
{
    snap_put32(p, value >> 32); snap_put32(p + 4, (uint32_t)value);
}

static int snap_write(const void *bytes, size_t count)
{
    const unsigned char *data = bytes;
    while (count) {
        int ms = time_remaining();
        if (ms < 0) return -1;
        struct pollfd item = { .fd = STDOUT_FILENO, .events = POLLOUT };
        int rc = poll(&item, 1, ms);
        if (rc < 0 && errno == EINTR) continue;
        if (rc <= 0) { if (!rc) errno = ETIMEDOUT; return -1; }
        ssize_t n = write(STDOUT_FILENO, data, count);
        if (n < 0 && (errno == EAGAIN || errno == EINTR)) continue;
        if (n <= 0) return -1;
        data += n; count -= (size_t)n;
    }
    return 0;
}

static int snap_count_dir(int parent, unsigned int limit)
{
    int fd = openat(parent, ".", DIR_FLAGS);
    if (fd < 0) return -1;
    DIR *dir = fdopendir(fd);
    if (!dir) { close(fd); return -1; }
    unsigned int count = 0;
    int error = 0;
    for (;;) {
        errno = 0;
        struct dirent *e = readdir(dir);
        if (!e) { error = errno; break; }
        if (!strcmp(e->d_name, ".") || !strcmp(e->d_name, "..")) continue;
        if (++count > limit) { error = EOVERFLOW; break; }
    }
    if (closedir(dir) < 0 && !error) error = errno;
    if (error) { errno = error; return -1; }
    return (int)count;
}

static int snap_home_current(const struct snapshot_home *h)
{
    struct stat named, held;
    uint64_t id;
    if (fstatat(h->parent, h->name, &named, AT_SYMLINK_NOFOLLOW) < 0 || fstat(h->fd, &held) < 0 ||
        !same_object(&named, &held) || !same_object(&held, &h->identity) || !S_ISDIR(held.st_mode) ||
        held.st_uid != h->uid || (held.st_mode & 0022) || mount_identity(h->fd, &id) < 0 || id != h->mount)
        return errno = ESTALE, -1;
    return 0;
}

static int snap_open_home(struct snapshot_home *h, bool fresh)
{
    unsigned char b[32];
    if (exact_read(b, sizeof(b)) < 0 || be32(b) != 0x4d484f31 || be32(b+12) || be32(b+8) > 2) return errno = EPROTO, -1;
    h->uid = be32(b+4);
    if (h->uid % 100000 < 10000 || h->uid > INT32_MAX) return errno = EINVAL, -1;
    const char *const packages[] = { "com.ajiu", "com.ajiu.debug", "com.ajiu.beta" };
    char path[128];
    int n = snprintf(path, sizeof(path), "data/user/%u/%s", h->uid / 100000, packages[be32(b+8)]);
    if (n <= 0 || (size_t)n >= sizeof(path)) return errno = EINVAL, -1;
    int slash = open("/", DIR_FLAGS);
    if (slash < 0) return -1;
    int app = at_root(slash, path, DIR_FLAGS);
    close(slash);
    if (app < 0) return -1;
    struct stat a, p;
    uint64_t mount;
    int files = openat(app, "files", DIR_FLAGS);
    bool ok = files >= 0 && fstat(app, &a) == 0 && a.st_uid == h->uid && mount_identity(app, &mount) == 0 &&
        fstat(files, &p) == 0 && p.st_uid == h->uid && !(p.st_mode & 0002) &&
        mount_identity(files, &h->mount) == 0 && h->mount == mount && a.st_dev == p.st_dev;
    close(app);
    if (ok) h->parent = openat(files, "chroot-home", DIR_FLAGS);
    if (files >= 0) close(files);
    if (h->parent < 0 || fstat(h->parent, &p) < 0 || p.st_uid != h->uid || (p.st_mode & 0022) ||
        mount_identity(h->parent, &mount) < 0 || mount != h->mount || p.st_dev != a.st_dev) return errno = ESTALE, -1;
    h->fd = openat(h->parent, h->name, DIR_FLAGS);
    if (h->fd < 0 || fstat(h->fd, &h->identity) < 0 || (uint64_t)h->identity.st_dev != be64(b+16) ||
        (uint64_t)h->identity.st_ino != be64(b+24) || h->identity.st_dev != p.st_dev || snap_home_current(h) < 0 ||
        (fresh && snap_count_dir(h->fd, 0) != 0)) return errno = ESTALE, -1;
    return 0;
}

static bool snap_excluded(bool home, const char *name)
{
    if (home) return !strcmp(name, ".instance") || !strncmp(name, ".instance/", 10) ||
        !strcmp(name, ".aicode") || !strncmp(name, ".aicode/", 8) || !strcmp(name, "workspace") || !strncmp(name, "workspace/", 10);
    return !strncmp(name, "tmp/", 4) || !strncmp(name, "root/", 5) || !strncmp(name, "run/", 4) ||
        !strncmp(name, "dev/", 4) || !strncmp(name, "proc/", 5) || !strncmp(name, "sys/", 4) ||
        !strncmp(name, "mnt/host/", 9);
}

static bool snap_owner(uint32_t owner)
{
    return owner == SNAP_APP_ID || owner < 10000 || owner == 65534;
}

static void snap_free(struct mutable_tree *tree)
{
    for (size_t i = 0; i < tree->count; ++i) free(tree->entries[i].path);
    free(tree->entries);
}

struct snap_link { struct proc_identity identity; uint32_t record, count; nlink_t expected; };
struct snap_output {
    uint32_t count;
    uint64_t content, links;
    struct snap_link *seen;
    size_t mask;
};

static int snap_export_tree(struct install *tree, struct mutable_tree *items, uint32_t app_uid,
                            bool home, bool measure, struct snap_output *out, uint64_t *usage)
{
    size_t capacity = 1;
    while (capacity < items->count * 2) capacity *= 2;
    out->seen = calloc(capacity, sizeof(*out->seen));
    if (!out->seen) return -1;
    out->mask = capacity - 1;
    unsigned char buf[65536];
    int error = 0;
    for (size_t i = 0; !error && i < items->count; ++i) {
        const struct mutable_entry *item = &items->entries[i];
        const char *name = item->path;
        if (snap_excluded(home, name)) continue;
        if (time_remaining() < 0) { error = errno; break; }
        int fd = at_root(tree->root, name, O_PATH);
        struct stat st;
        uint64_t mount;
        if (fd < 0 || fstat(fd, &st) < 0 || !proc_identity_matches(&item->identity, &st) ||
            mount_identity(fd, &mount) < 0 || mount != tree->mount_id) {
            if (fd >= 0) close(fd);
            error = ESTALE; break;
        }
        uint32_t ref = 0;
        if (S_ISREG(st.st_mode) && st.st_nlink > 1) {
            size_t j = (st.st_ino * UINT64_C(11400714819323198485)) & out->mask;
            while (out->seen[j].record && !proc_identity_matches(&out->seen[j].identity, &st)) j = (j + 1) & out->mask;
            struct snap_link *link = out->seen + j;
            ref = link->record;
            if (!ref) { link->record = out->count + 1; link->identity = item->identity; link->expected = st.st_nlink; }
            ++link->count;
        }
        if (!ref) *usage += (uint64_t)st.st_blocks * 512;
        ++out->count;
        if (measure) { close(fd); continue; }
        uint32_t kind = S_ISDIR(st.st_mode) ? 1 : S_ISREG(st.st_mode) ? (ref ? 4 : 2) : S_ISLNK(st.st_mode) ? 3 : 5;
        uint32_t uid = st.st_uid == app_uid ? SNAP_APP_ID : st.st_uid, gid = st.st_gid == app_uid ? SNAP_APP_ID : st.st_gid;
        if (!snap_owner(uid) || !snap_owner(gid) || kind > 4 || (kind == 3 && st.st_nlink != 1)) error = EPERM;
        uint64_t size = kind == 2 ? (uint64_t)st.st_size : 0;
        if (!home && !strcmp(name, "etc/resolv.conf")) {
            if (kind != 2 || st.st_nlink != 1) error = EPROTO;
            size = 0;
        }
        if (size > SNAP_MAX_BYTES - out->content) error = EOVERFLOW;
        if (kind == 3) {
            ssize_t n = readlinkat(fd, "", (char *)buf, 4097);
            if (n <= 0 || n > 4096 || !utf8(buf, (size_t)n) || (out->links += (size_t)n) > MUTABLE_MAX_NAMES) error = EPROTO;
            else size = (uint64_t)n;
        }
        unsigned char record[32] = {0};
        snap_put32(record, kind | (home ? 256U : 0U)); snap_put32(record+4, strlen(name));
        snap_put32(record+8, st.st_mode & 01777); snap_put32(record+12, uid); snap_put32(record+16, gid);
        snap_put32(record+20, ref); snap_put64(record+24, size);
        if (!error && (snap_write(record, sizeof(record)) < 0 || snap_write(name, strlen(name)) < 0)) error = errno;
        if (!error && kind == 3 && snap_write(buf, (size_t)size) < 0) error = errno;
        if (!error && kind == 2 && size) {
            int src = at_root(tree->root, name, O_RDONLY | O_NONBLOCK);
            struct stat file;
            if (src < 0 || fstat(src, &file) < 0 || !same_object(&file, &st) || mount_identity(src, &mount) < 0 ||
                mount != tree->mount_id || file.st_size != st.st_size) error = ESTALE;
            out->content += size;
            while (!error && size) {
                ssize_t n = read(src, buf, size < sizeof(buf) ? (size_t)size : sizeof(buf));
                if (n < 0 && errno == EINTR) continue;
                if (n <= 0 || snap_write(buf, (size_t)n) < 0) { error = errno ? errno : EIO; break; }
                size -= (uint64_t)n;
            }
            if (src >= 0) close(src);
        }
        struct stat after;
        if (fstat(fd, &after) < 0 || after.st_size != st.st_size || after.st_ctim.tv_sec != st.st_ctim.tv_sec ||
            after.st_ctim.tv_nsec != st.st_ctim.tv_nsec) error = ESTALE;
        close(fd);
    }
    for (size_t i = 0; !error && !measure && i < capacity; ++i)
        if (out->seen[i].record && out->seen[i].count != out->seen[i].expected) error = EXDEV;
    free(out->seen); out->seen = NULL;
    return error ? (errno = error, -1) : 0;
}

static int snap_read_instance(struct install *s, struct snapshot_home *h, bool inspect)
{
    unsigned char byte;
    if (input_read(&byte, 1) != 0 || !s->mutable_tree || installed_anchors_current(s, false) < 0) return errno = EPROTO, -1;
    unsigned int flags = 0;
    if (flock(s->base, LOCK_EX | LOCK_NB) < 0) {
        if (!inspect || errno != EWOULDBLOCK) return -1;
        flags |= 1;
    }
    int views = snap_count_dir(s->views, MAX_RECOVERY_VIEWS);
    if (views < 0) return -1;
    if (views) flags |= 2;
    if (receipt_absent(s->base) < 0) { if (errno != EBUSY) return -1; flags |= 4; }
    if (!inspect && flags) return errno = EBUSY, -1;
    struct mutable_tree root = {0}, home = {0};
    struct install user = { .root = h->fd, .root_stat = h->identity, .mount_id = h->mount };
    struct snap_output out = {0};
    uint64_t disk[2] = {0};
    int rc = -1;
    if (mutable_scan(s, &root, s->root, "", 0, SIZE_MAX) < 0 ||
        mutable_scan(&user, &home, h->fd, "", 0, SIZE_MAX) < 0 || root.count + home.count > MUTABLE_MAX_ENTRIES ||
        root.names + home.names > MUTABLE_MAX_NAMES) {
        if (inspect) goto report;
        goto done;
    }
    if (!(flags & 1)) {
        s->proc_targets = calloc(root.count + home.count + 5, sizeof(*s->proc_targets));
        if (!s->proc_targets) goto done;
        struct stat manifest;
        if (fstat(s->manifest, &manifest) < 0) goto done;
        const struct stat *fixed[] = { &s->base_stat, &s->root_stat, &s->views_stat, &manifest, &h->identity };
        for (size_t i = 0; i < 5; ++i) s->proc_targets[s->proc_target_count++] = proc_identity_of(fixed[i]);
        for (size_t i = 0; i < root.count; ++i) s->proc_targets[s->proc_target_count++] = root.entries[i].identity;
        for (size_t i = 0; i < home.count; ++i) s->proc_targets[s->proc_target_count++] = home.entries[i].identity;
        qsort(s->proc_targets, s->proc_target_count, sizeof(*s->proc_targets), proc_identity_compare);
        if (recovery_processes(s) == 0) flags |= 16;
        else if (!inspect) goto done;
        else if (errno == EBUSY) flags |= 1;
    }
    if (!inspect && snap_write("MSB1", 4) < 0) goto done;
    if (snap_export_tree(s, &root, h->uid, false, inspect, &out, disk) < 0 ||
        snap_export_tree(&user, &home, h->uid, true, inspect, &out, disk+1) < 0) goto done;
    flags |= 8;
report:
    if (snap_home_current(h) < 0 || installed_anchors_current(s, !inspect) < 0) goto done;
    if (inspect) {
        unsigned char b[32] = {0};
        snap_put32(b, 0x4d495331); snap_put32(b+4, flags); snap_put64(b+8, disk[0]);
        snap_put64(b+16, disk[1]); snap_put32(b+24, (uint32_t)views);
        rc = snap_write(b, sizeof(b));
    } else {
        if (receipt_absent(s->base) < 0 || recovery_processes(s) < 0) goto done;
        unsigned char b[20] = {0};
        snap_put32(b+4, out.count); snap_put64(b+8, out.content); snap_put32(b+16, 0x454e4431);
        rc = snap_write(b, sizeof(b));
    }
done:
    snap_free(&root); snap_free(&home);
    return rc;
}

struct snap_restore {
    struct mutable_tree files[2];
    uint64_t bytes, link_bytes;
    size_t ancestors[2][MUTABLE_MAX_DEPTH + 1];
};

static int snap_parent(struct install *tree, const struct mutable_tree *files, size_t index,
                       const char *name, const char **leaf)
{
    int parent = parent_open(tree, name, leaf);
    if (parent < 0) return -1;
    struct stat st;
    uint64_t mount;
    if (fstat(parent, &st) < 0 || mount_identity(parent, &mount) < 0 || mount != tree->mount_id ||
        (index == SIZE_MAX ? !same_object(&st, &tree->root_stat) :
         index >= files->count || !proc_identity_matches(&files->entries[index].identity, &st))) {
        close(parent); return errno = ESTALE, -1;
    }
    return parent;
}

static int snap_create(struct install *tree, struct snap_restore *r, bool home, const char *path,
                       const unsigned char *b, uint32_t app_uid)
{
    struct mutable_tree *files = &r->files[home];
    uint32_t kind = be32(b) & 255, mode = be32(b+8), uid = be32(b+12), gid = be32(b+16), ref = be32(b+20);
    uint64_t length = be64(b+24);
    if (!safe_path(path) || snap_excluded(home, path) || kind < 1 || kind > 4 || mode > 01777 ||
        !snap_owner(uid) || !snap_owner(gid) || (kind != 4 && ref) || (kind != 2 && kind != 3 && length) ||
        (kind == 2 && length > SNAP_MAX_BYTES - r->bytes) ||
        (kind == 3 && (!length || length > 4096 || (r->link_bytes += length) > MUTABLE_MAX_NAMES)) ||
        (!home && !strcmp(path, "etc/resolv.conf") && (kind != 2 || length))) return errno = EPROTO, -1;
    if (uid == SNAP_APP_ID) uid = app_uid;
    if (gid == SNAP_APP_ID) gid = app_uid;
    unsigned int depth = 0;
    const char *slash = NULL;
    for (const char *c = path; *c; ++c) if (*c == '/') { slash = c; ++depth; }
    if (depth > MUTABLE_MAX_DEPTH || (depth == MUTABLE_MAX_DEPTH && kind == 1)) return errno = EOVERFLOW, -1;
    size_t parent_index = SIZE_MAX;
    if (slash) {
        size_t id = r->ancestors[home][depth-1];
        if (!id || id > files->count) return errno = EPROTO, -1;
        const char *prefix = files->entries[id-1].path;
        if (strlen(prefix) != (size_t)(slash-path) || memcmp(prefix, path, (size_t)(slash-path))) return errno = EPROTO, -1;
        parent_index = id - 1;
    }
    const char *leaf;
    int parent = snap_parent(tree, files, parent_index, path, &leaf);
    if (parent < 0) return -1;
    int fd = -1, error = 0;
    unsigned char buf[65536];
    if (kind == 1) {
        if (mkdirat(parent, leaf, 0700) < 0) error = errno;
        else if ((fd = openat(parent, leaf, DIR_FLAGS)) < 0) error = errno;
    } else if (kind == 2) {
        fd = openat(parent, leaf, O_WRONLY | O_EXCL | O_NOFOLLOW | O_CREAT | O_CLOEXEC, 0600);
        if (fd < 0) error = errno;
    } else if (kind == 3) {
        if (exact_read(buf, (size_t)length) < 0 || !utf8(buf, (size_t)length)) error = EPROTO;
        else {
            buf[length] = 0;
            if (symlinkat((const char *)buf, parent, leaf) < 0) error = errno;
        }
    } else if (kind == 4) {
        size_t offset = home ? r->files[0].count : 0;
        if (ref <= offset || ref - offset > files->count) error = EPROTO;
        else {
            struct mutable_entry *original = &files->entries[ref-offset-1];
            int src = at_root(tree->root, original->path, O_PATH);
            struct stat st;
            uint64_t mount;
            if (src < 0 || fstat(src, &st) < 0 || !S_ISREG(st.st_mode) || st.st_uid != uid || st.st_gid != gid ||
                (st.st_mode & 01777) != mode || !proc_identity_matches(&original->identity, &st) ||
                mount_identity(src, &mount) < 0 || mount != tree->mount_id) error = ESTALE;
            else {
                const char *source_leaf;
                int source_parent = snap_parent(tree, files, original->parent, original->path, &source_leaf);
                struct stat named;
                if (source_parent < 0 || fstatat(source_parent, source_leaf, &named, AT_SYMLINK_NOFOLLOW) < 0 ||
                    !same_object(&st, &named)) error = ESTALE;
                else if (linkat(source_parent, source_leaf, parent, leaf, 0) < 0) error = errno;
                else if (fstatat(parent, leaf, &named, AT_SYMLINK_NOFOLLOW) < 0 || !same_object(&st, &named)) error = ESTALE;
                if (source_parent >= 0) close(source_parent);
            }
            if (src >= 0) close(src);
        }
    }
    if (!error && fd < 0) fd = openat(parent, leaf, O_PATH | O_NOFOLLOW | O_CLOEXEC);
    struct stat st;
    uint64_t id;
    if (!error && (fd < 0 || fstat(fd, &st) < 0 || mount_identity(fd, &id) < 0 || id != tree->mount_id ||
        st.st_dev != tree->root_stat.st_dev || (st.st_mode & S_IFMT) !=
        (kind == 1 ? S_IFDIR : kind == 3 ? S_IFLNK : S_IFREG))) error = ESTALE;
    if (!error && mutable_remember(files, path, &st, id, parent_index) < 0) error = errno;
    if (!error && kind == 1) r->ancestors[home][depth] = files->count;
    if (!error && kind == 2) {
        r->bytes += length;
        while (length) {
            size_t n = length < sizeof(buf) ? (size_t)length : sizeof(buf);
            if (exact_read(buf, n) < 0 || exact_write(fd, buf, n) < 0) { error = errno; break; }
            length -= n;
        }
    }
    if (!error && (kind == 1 || kind == 2) && (fchown(fd, uid, gid) < 0 || fchmod(fd, mode) < 0)) error = errno;
    if (!error && kind == 3 && fchownat(fd, "", uid, gid, AT_EMPTY_PATH | AT_SYMLINK_NOFOLLOW) < 0) error = errno;
    if (fd >= 0 && close(fd) < 0 && !error) error = errno;
    close(parent);
    return error ? (errno = error, -1) : 0;
}

static int snap_restore_stream(struct install *s, struct snapshot_home *h, struct snap_restore *r)
{
    unsigned char b[32];
    if (exact_read(b, 4) < 0 || memcmp(b, "MSB1", 4)) return errno = EPROTO, -1;
    struct install user = { .root = h->fd, .root_stat = h->identity, .mount_id = h->mount };
    for (;;) {
        if (exact_read(b, 4) < 0) return -1;
        uint32_t type = be32(b);
        size_t count = r->files[0].count + r->files[1].count;
        if (!type) {
            if (exact_read(b, 16) < 0 || !count || be32(b) != count || be64(b+4) != r->bytes ||
                be32(b+12) != 0x454e4431 || input_read(b, 1) != 0) return errno = EPROTO, -1;
            break;
        }
        if (count >= MUTABLE_MAX_ENTRIES || type > 261 || exact_read(b+4, 28) < 0) return errno = EPROTO, -1;
        bool home = (type & 256) != 0;
        uint32_t len = be32(b+4);
        char path[4097];
        if ((!home && r->files[1].count) || !len || len > 4096 ||
            r->files[0].names + r->files[1].names + len + 1 > MUTABLE_MAX_NAMES ||
            exact_read(path, len) < 0 || !utf8((unsigned char *)path, len)) return errno = EPROTO, -1;
        path[len] = 0;
        if (snap_create(home ? &user : s, r, home, path, b, h->uid) < 0) return -1;
    }
    const char *const dirs[] = { "root", "tmp", "run", "dev", "proc", "etc" };
    for (size_t i = 0; i < sizeof(dirs)/sizeof(*dirs); ++i) {
        int fd = at_root(s->root, dirs[i], DIR_FLAGS);
        if (fd < 0) return -1;
        close(fd);
    }
    int resolver = at_root(s->root, "etc/resolv.conf", O_PATH);
    struct stat st;
    if (resolver < 0) return -1;
    bool valid = fstat(resolver, &st) == 0 && S_ISREG(st.st_mode) && st.st_nlink == 1 && st.st_size == 0;
    close(resolver);
    if (!valid || snap_home_current(h) < 0 || instance_current(s) < 0 || views_empty(s) < 0 ||
        fchmod(s->root, 0755) < 0 || fchmod(s->manifest, 0400) < 0 || fsync(s->manifest) < 0 ||
        fsync(h->fd) < 0 || fsync(s->root) < 0 || fsync(s->base) < 0) return errno = ESTALE, -1;
    return 0;
}

static int snap_rollback_tree(struct install *tree, struct mutable_tree *files)
{
    for (size_t i = files->count; i; --i) {
        const struct mutable_entry *entry = files->entries + i - 1;
        if (time_remaining() < 0) return -1;
        const char *leaf;
        int parent = snap_parent(tree, files, entry->parent, entry->path, &leaf);
        if (parent < 0) return -1;
        int fd = openat(parent, leaf, O_PATH | O_NOFOLLOW | O_CLOEXEC);
        struct stat st; uint64_t id;
        bool ok = fd >= 0 && fstat(fd, &st) == 0 && proc_identity_matches(&entry->identity, &st) &&
            mount_identity(fd, &id) == 0 && id == entry->mount_id && id == tree->mount_id &&
            unlinkat(parent, leaf, S_ISDIR(st.st_mode) ? AT_REMOVEDIR : 0) == 0;
        if (fd >= 0) close(fd);
        close(parent);
        if (!ok) return -1;
    }
    return 0;
}

static int snapshot_main(struct install *s, const char *name, uint64_t dev, uint64_t ino, bool restore, bool inspect)
{
    struct snapshot_home h = { .fd = -1, .parent = -1, .name = name };
    struct snap_restore r = {0};
    int rc = -1;
    (void)snprintf(s->name, sizeof(s->name), "%s%s", PREFIX, name);
    stage = "snapshot_home";
    if (snap_open_home(&h, restore) == 0) {
        if (restore) {
            if (setup(s) == 0) {
                stage = "snapshot_restore";
                rc = snap_restore_stream(s, &h, &r);
            }
        } else {
            s->recover_remove = true;
            if (load_existing(s, dev, ino) == 0) rc = snap_read_instance(s, &h, inspect);
        }
    }
    int saved = errno;
    if (restore) {
        const char *cleanup = rc == 0 ? "installed" : "not_created";
        if (rc < 0 && s->base_created) {
            timed_out = 0; deadline = monotonic_ms() + 5000;
            struct install user = { .root = h.fd, .root_stat = h.identity, .mount_id = h.mount };
            bool clean = snap_home_current(&h) == 0 && snap_rollback_tree(&user, r.files+1) == 0 && snap_count_dir(h.fd, 0) == 0;
            if (instance_current(s) < 0 || snap_rollback_tree(s, r.files) < 0 || rollback(s) < 0) clean = false;
            cleanup = clean ? "removed" : "cleanup_unknown";
            if (!clean) rc = 5;
        }
        printf("{\"passed\":%s,\"stage\":\"snapshot_restore\",\"errno\":%d,\"entries\":%zu,\"file_bytes\":%" PRIu64 ","
               "\"cleanup_state\":\"%s\",\"device\":%ju,\"inode\":%ju,\"created_directory\":",
               rc == 0 ? "true" : "false", rc == 0 ? 0 : saved, r.files[0].count + r.files[1].count,
               r.bytes, cleanup, (uintmax_t)s->base_stat.st_dev, (uintmax_t)s->base_stat.st_ino);
        if (s->base_created) printf("\"/data/local/%s\"}\n", s->name); else puts("null}");
        snap_free(r.files); snap_free(r.files+1);
    }
    if (h.fd >= 0) close(h.fd);
    if (h.parent >= 0) close(h.parent);
    return rc == 0 ? 0 : rc == 5 ? 5 : 3;
}
#endif
