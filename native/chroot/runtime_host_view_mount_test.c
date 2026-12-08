#define _GNU_SOURCE
#define _FILE_OFFSET_BITS 64
#include "runtime_review_view.h"

#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <linux/capability.h>
#include <linux/sched.h>
#include <linux/securebits.h>
#include <poll.h>
#include <sched.h>
#include <signal.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mount.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <sys/uio.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#define CHINESE "\xe4\xb8\xad\xe6\x96\x87.cfg"
#define LABEL "/system/" CHINESE
#define LOG_NAME "runtime-host-view-mount.log"
#define CASE_COUNT 6U
#define UNIQUE_LIMIT 4096U
#define REVIEW_MS 5000
#define REQUIRE(e) do { if (!(e)) return problem(f, __LINE__, #e); } while (0)

static const char old_bytes[] = "old=seed-original\n";
static const char new_bytes[] = "new=approved-exact\n";
static const char append_bytes[] = "append=approved-exact\n";
static const char joined_bytes[] = "new=approved-exact\nappend=approved-exact\n";
static const char cancel_bytes[] = "cancel=must-not-appear\n";
static const char control_bytes[] = "control=never-change\n";
static volatile sig_atomic_t stopped;

struct child {
    pid_t pid;
    int pidfd, gate, output, error, control, reaped, status, code;
    char out[256], err[2048], ctl[64];
    size_t out_used, err_used, ctl_used;
    int ready, done;
};

struct notice {
    struct ajiu_write_review review;
    char label[AJIU_WRITE_PATH_MAX_BYTES + 1];
    int64_t deadline;
    uint64_t unique, kernel_offset;
    uint32_t opcode, flags, size;
    unsigned char bytes[AJIU_WRITE_MAX_SIZE];
    int active;
};

struct fixture {
    int base, root, system, file, control, mount_dir, log, fuse, supervisor;
    int mounted, revoked, initialized, io_failed, canceling, cancel_reply_gone;
    int made_host, made_system, made_mount, made_file, made_control;
    struct stat base_stat, mount_stat;
    char base_path[PATH_MAX], mount_path[PATH_MAX];
    int64_t start, deadline;
    struct ajiu_review_view *view;
    struct child child;
    struct notice notice;
    struct fuse_in_header current;
    const unsigned char *current_body;
    size_t current_size;
    struct fuse_out_header last_reply;
    uint64_t last_id, uniques[UNIQUE_LIMIT];
    size_t unique_count;
    unsigned int reviews, reads, passes;
    unsigned char kernel[sizeof(struct fuse_in_header) + sizeof(struct fuse_write_in) + AJIU_WRITE_MAX_SIZE + 4096];
};

struct registration { uint32_t index; int32_t pid; };

static int64_t milliseconds(void)
{
    struct timespec t;
    if (clock_gettime(CLOCK_MONOTONIC, &t) < 0) return -1;
    return (int64_t)t.tv_sec * 1000 + t.tv_nsec / 1000000;
}

static int fail(int error) { errno = error; return -1; }

static void interrupted(int signal_number) { stopped = signal_number; }

static int signal_setup(void)
{
    struct sigaction action = { .sa_handler = interrupted };
    if (sigemptyset(&action.sa_mask) < 0 || sigaction(SIGTERM, &action, NULL) < 0 ||
        sigaction(SIGINT, &action, NULL) < 0 || sigaction(SIGALRM, &action, NULL) < 0) return -1;
    action.sa_handler = SIG_IGN;
    if (sigaction(SIGPIPE, &action, NULL) < 0) return -1;
    action.sa_handler = SIG_DFL;
    sigset_t empty;
    if (sigaction(SIGCHLD, &action, NULL) < 0 || sigemptyset(&empty) < 0) return -1;
    return sigprocmask(SIG_SETMASK, &empty, NULL);
}

static void record(struct fixture *f, const char *format, ...)
{
    if (f->log < 0) return;
    va_list args;
    va_start(args, format);
    if (vdprintf(f->log, format, args) < 0) f->io_failed = 1;
    va_end(args);
}

static int problem(struct fixture *f, int line, const char *expression)
{
    int saved = errno;
    record(f, "FAIL line=%d errno=%d check=%s\n", line, saved, expression);
    fprintf(stderr, "runtime-host-view-mount: FAIL line=%d errno=%d check=%s\n", line, saved, expression);
    errno = saved;
    return -1;
}

static int same_object(const struct stat *a, const struct stat *b)
{
    return a->st_dev == b->st_dev && a->st_ino == b->st_ino &&
        (a->st_mode & S_IFMT) == (b->st_mode & S_IFMT);
}

/* CLONE_PIDFD makes every child identifiable even if its creator fails immediately. */
static pid_t fork_pidfd(int *pidfd)
{
    *pidfd = -1;
    struct clone_args args = { .flags = CLONE_PIDFD, .pidfd = (uint64_t)(uintptr_t)pidfd,
        .exit_signal = SIGCHLD };
    long result = syscall(SYS_clone3, &args, sizeof(args));
    if (result < 0 && errno == ENOSYS)
        result = syscall(SYS_clone, (unsigned long)(CLONE_PIDFD | SIGCHLD), NULL, pidfd, NULL, 0UL);
    return (pid_t)result;
}

static int send_signal(int pidfd, int number)
{
    if (pidfd < 0) return fail(EBADF);
    int rc = (int)syscall(SYS_pidfd_send_signal, pidfd, number, NULL, 0);
    return rc < 0 && errno == ESRCH ? 0 : rc;
}

static int child_dead(int pidfd)
{
    struct pollfd p = { .fd = pidfd, .events = POLLIN };
    int rc = poll(&p, 1, 0);
    if (rc < 0) return errno == EINTR ? 0 : -1;
    if (p.revents & POLLNVAL) return fail(EBADF);
    return (p.revents & (POLLIN | POLLHUP)) != 0;
}

static int nonblocking(int fd)
{
    int flags = fcntl(fd, F_GETFL);
    return flags < 0 ? -1 : fcntl(fd, F_SETFL, flags | O_NONBLOCK);
}

static void close_fd(int *fd)
{
    if (*fd >= 0) close(*fd);
    *fd = -1;
}

static int image(int fd, const char *bytes)
{
    char actual[256];
    struct stat st;
    size_t length = strlen(bytes);
    return length < sizeof(actual) && fstat(fd, &st) == 0 && S_ISREG(st.st_mode) && st.st_nlink == 1 &&
        st.st_size == (off_t)length && pread(fd, actual, length + 1, 0) == (ssize_t)length &&
        !memcmp(actual, bytes, length);
}

static int unchanged(struct fixture *f, const char *bytes)
{
    REQUIRE(image(f->file, bytes));
    REQUIRE(image(f->control, control_bytes));
    return 0;
}

static int seed_file(int directory, const char *name, const char *bytes, int *made)
{
    int fd = openat(directory, name, O_CREAT | O_EXCL | O_RDWR | O_CLOEXEC | O_NOFOLLOW, 0600);
    if (fd < 0) return -1;
    *made = 1;
    size_t length = strlen(bytes);
    if (write(fd, bytes, length) != (ssize_t)length) {
        int saved = errno; close(fd); errno = saved; return -1;
    }
    return fd;
}

static int open_base(struct fixture *f, const char *path)
{
    const char prefix[] = "/data/local/tmp/";
    size_t n = strlen(path);
    REQUIRE(n > sizeof(prefix) - 1 && n < sizeof(f->base_path) - sizeof("/mount"));
    REQUIRE(!strncmp(path, prefix, sizeof(prefix) - 1));
    const char *name = path + sizeof(prefix) - 1;
    REQUIRE(strcmp(name, ".") && strcmp(name, ".."));
    for (const unsigned char *p = (const unsigned char *)name; *p; ++p)
        REQUIRE((*p >= 'a' && *p <= 'z') || (*p >= 'A' && *p <= 'Z') ||
            (*p >= '0' && *p <= '9') || *p == '-' || *p == '_');
    int directory = open("/", O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
    REQUIRE(directory >= 0);
    const char *const parts[] = { "data", "local", "tmp", name };
    for (size_t i = 0; i < sizeof(parts) / sizeof(*parts); ++i) {
        int next = openat(directory, parts[i], O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
        int saved = errno;
        close(directory);
        if (next < 0) { errno = saved; return problem(f, __LINE__, "open granted directory without symlinks"); }
        directory = next;
    }
    f->base = directory;
    REQUIRE(fstat(f->base, &f->base_stat) == 0);
    REQUIRE(f->base_stat.st_uid == 0 && !(f->base_stat.st_mode & (S_IWGRP | S_IWOTH)));
    memcpy(f->base_path, path, n + 1);
    REQUIRE(snprintf(f->mount_path, sizeof(f->mount_path), "%s/mount", path) == (int)n + 6);
    return 0;
}

static int setup_files(struct fixture *f)
{
    f->log = openat(f->base, LOG_NAME, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC | O_NOFOLLOW, 0600);
    REQUIRE(f->log >= 0);
    record(f, "SCOPE actual /dev/fuse; simulated decisions, not chat/UI; trusted uid0, not a sandbox\n");
    record(f, "BOUNDARY host_root=self-seeded host; target=%s; display=%s; no real system writes\n", f->mount_path, LABEL);
    REQUIRE(mkdirat(f->base, "host", 0700) == 0);
    f->made_host = 1;
    f->root = openat(f->base, "host", O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
    REQUIRE(f->root >= 0);
    REQUIRE(mkdirat(f->root, "system", 0700) == 0);
    f->made_system = 1;
    f->system = openat(f->root, "system", O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
    REQUIRE(f->system >= 0);
    f->file = seed_file(f->system, CHINESE, old_bytes, &f->made_file);
    REQUIRE(f->file >= 0);
    f->control = seed_file(f->system, "control.cfg", control_bytes, &f->made_control);
    REQUIRE(f->control >= 0);
    REQUIRE(mkdirat(f->base, "mount", 0700) == 0);
    f->made_mount = 1;
    f->mount_dir = openat(f->base, "mount", O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
    REQUIRE(f->mount_dir >= 0 && fstat(f->mount_dir, &f->mount_stat) == 0);
    return unchanged(f, old_bytes);
}

static int reply(void *context, const struct fuse_out_header *h, const void *body, size_t length)
{
    struct fixture *f = context;
    REQUIRE(h->unique && h->len == sizeof(*h) + length && length <= AJIU_WRITE_MAX_SIZE);
    REQUIRE(!h->error || !length);
    REQUIRE(h->unique == f->current.unique || (f->notice.active && h->unique == f->notice.unique));
    if (f->current.opcode == FUSE_INIT && h->unique == f->current.unique && !h->error) {
        struct fuse_init_out out;
        REQUIRE(length == sizeof(out));
        memcpy(&out, body, sizeof(out));
        REQUIRE(out.major == 7 && out.minor >= 23 && (out.flags & FUSE_ATOMIC_O_TRUNC));
        f->initialized = 1;
        record(f, "FUSE_INIT minor=%u flags=%#x max_write=%u\n", out.minor, out.flags, out.max_write);
    }
    struct iovec iov[] = { { (void *)h, sizeof(*h) }, { (void *)body, length } };
    ssize_t written = writev(f->fuse, iov, length ? 2 : 1);
    /* A fatal signal can remove this exact pending request before revoke replies. */
    if (written < 0 && errno == ENOENT && f->canceling && f->revoked && f->notice.active &&
        h->unique == f->notice.unique && h->error == -ECANCELED) {
        f->cancel_reply_gone = 1;
        f->last_reply = *h;
        return 0;
    }
    if (written != (ssize_t)h->len) {
        if (written >= 0) errno = EIO;
        f->io_failed = 1;
        return problem(f, __LINE__, "one nonblocking FUSE writev, no retry after a possible commit");
    }
    f->last_reply = *h;
    if (h->error) record(f, "FUSE reply unique=%llu error=%d opcode=%u\n",
        (unsigned long long)h->unique, h->error, f->current.opcode);
    return 0;
}

static int review(void *context, const struct ajiu_write_review *r, int64_t deadline)
{
    struct fixture *f = context;
    REQUIRE(!f->notice.active && r->id && r->id > f->last_id);
    REQUIRE(r->path && r->path_length && r->path_length < sizeof(f->notice.label));
    REQUIRE(f->current.unique && f->current.pid == (uint32_t)f->child.pid && !f->current.uid && !f->current.gid);
    struct notice *n = &f->notice;
    n->review = *r;
    memcpy(n->label, r->path, r->path_length);
    n->label[r->path_length] = 0;
    n->review.path = (const unsigned char *)n->label;
    n->deadline = deadline; n->unique = f->current.unique; n->opcode = f->current.opcode;
    if (n->opcode == FUSE_OPEN) {
        struct fuse_open_in in;
        REQUIRE(f->current_size == sizeof(in));
        memcpy(&in, f->current_body, sizeof(in));
        n->flags = in.flags; n->kernel_offset = 0; n->size = 0;
    } else if (n->opcode == FUSE_WRITE) {
        struct fuse_write_in in;
        REQUIRE(f->current_size >= sizeof(in));
        memcpy(&in, f->current_body, sizeof(in));
        REQUIRE(in.size <= sizeof(n->bytes) && f->current_size == sizeof(in) + in.size);
        n->flags = in.flags; n->kernel_offset = in.offset; n->size = in.size;
        memcpy(n->bytes, f->current_body + sizeof(in), in.size);
    } else return problem(f, __LINE__, "real OPEN(O_TRUNC) or WRITE review, not a synthetic request");
    n->active = 1;
    f->last_id = r->id; ++f->reviews;
    return 0;
}

static int setup_mount(struct fixture *f)
{
    struct stat before, after, named;
    REQUIRE(stat("/proc/self/ns/mnt", &before) == 0);
    REQUIRE(unshare(CLONE_NEWNS) == 0);
    REQUIRE(mount(NULL, "/", NULL, MS_REC | MS_PRIVATE, NULL) == 0);
    REQUIRE(stat("/proc/self/ns/mnt", &after) == 0 && !same_object(&before, &after));
    REQUIRE(lstat(f->base_path, &named) == 0 && same_object(&named, &f->base_stat));
    REQUIRE(fstatat(f->base, "mount", &named, AT_SYMLINK_NOFOLLOW) == 0 && same_object(&named, &f->mount_stat));
    f->fuse = open("/dev/fuse", O_RDWR | O_NONBLOCK | O_CLOEXEC | O_NOFOLLOW);
    REQUIRE(f->fuse >= 0);
    REQUIRE(fstat(f->fuse, &named) == 0 && S_ISCHR(named.st_mode));
    const struct ajiu_review_view_io io = { .context = f, .reply = reply, .review = review };
    f->view = ajiu_review_view_create_directory(f->root, REVIEW_MS, &io);
    REQUIRE(f->view);
    char options[160];
    int length = snprintf(options, sizeof(options),
        "fd=%d,rootmode=40555,user_id=0,group_id=0,default_permissions,max_read=%u", f->fuse, AJIU_WRITE_MAX_SIZE);
    REQUIRE(length > 0 && (size_t)length < sizeof(options));
    REQUIRE(mount("ajiu-host-view-mount-test", f->mount_path, "fuse", MS_NOSUID | MS_NODEV | MS_NOEXEC, options) == 0);
    f->mounted = 1;
    record(f, "MOUNT private_namespace=%llu previous=%llu root_uid=0 allow_other=absent default_permissions=on\n",
        (unsigned long long)after.st_ino, (unsigned long long)before.st_ino);
    return 0;
}

static void child_failure(void)
{
    int error = errno;
    dprintf(STDERR_FILENO, "test child setup/exec failed errno=%d\n", error);
    _exit(125);
}

static void shell_child(pid_t parent, const int input[2], const int output[2], const int error[2],
        const int control[2], const int gate[2], const char *mount_path, const char *mode, const char *payload)
{
    /* Android mksh's built-in writer keeps this fixture's actor equal to its registered shell. */
    const char script[] =
        "set -eu; p=\"$1/system/$2\"; printf 'READY\\n' >&3; "
        "case \"$3\" in "
        "read) IFS= read -r line < \"$p\"; printf '%s\\n' \"$line\";; "
        "truncate) print -rn -- \"$4\" > \"$p\";; "
        "append) print -rn -- \"$4\" >> \"$p\";; "
        "*) exit 91;; esac; printf 'DONE\\n' >&3";
    if (prctl(PR_SET_PDEATHSIG, SIGKILL) < 0 || getppid() != parent) _exit(125);
    struct sigaction action = { .sa_handler = SIG_DFL };
    if (sigemptyset(&action.sa_mask) < 0 || sigaction(SIGTERM, &action, NULL) < 0 ||
        sigaction(SIGINT, &action, NULL) < 0 || sigaction(SIGALRM, &action, NULL) < 0 ||
        sigaction(SIGPIPE, &action, NULL) < 0) _exit(125);
    sigset_t empty;
    if (sigemptyset(&empty) < 0 || sigprocmask(SIG_SETMASK, &empty, NULL) < 0) _exit(125);
    alarm(7);
    int sources[5] = { input[0], output[1], error[1], control[1], gate[0] };
    int copies[5] = { -1, -1, -1, -1, -1 };
    for (size_t i = 0; i < 5; ++i)
        if ((copies[i] = fcntl(sources[i], F_DUPFD_CLOEXEC, 10)) < 0) _exit(125);
    for (int i = 0; i < 5; ++i) if (dup2(copies[i], i) != i) _exit(125);
    /* Close the view's duplicated anchors too, not just the fixture's known FDs. */
    if (syscall(SYS_close_range, 5U, UINT_MAX, 0U) < 0) child_failure();
    struct __user_cap_header_struct header = { .version = _LINUX_CAPABILITY_VERSION_3 };
    struct __user_cap_data_struct capabilities[2] = {{0}, {0}};
    if (prctl(PR_SET_SECUREBITS, SECBIT_NOROOT | SECBIT_NOROOT_LOCKED) < 0 ||
        prctl(PR_CAP_AMBIENT, PR_CAP_AMBIENT_CLEAR_ALL, 0, 0, 0) < 0 ||
        prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) < 0 || syscall(SYS_capset, &header, capabilities) < 0 ||
        syscall(SYS_capget, &header, capabilities) < 0 || capabilities[0].effective || capabilities[0].permitted ||
        capabilities[0].inheritable || capabilities[1].effective || capabilities[1].permitted ||
        capabilities[1].inheritable || getuid() || geteuid() || getgid() || getegid()) child_failure();
    /* Credential changes may clear PDEATHSIG; re-arm after dropping capabilities. */
    if (prctl(PR_SET_PDEATHSIG, SIGKILL) < 0 || getppid() != parent) _exit(125);
    char go;
    if (read(4, &go, 1) != 1 || go != 'G') _exit(125);
    close(4);
    char *const argv[] = { "/system/bin/sh", "-c", (char *)script, "host-view-mount-test",
        (char *)mount_path, CHINESE, (char *)mode, (char *)payload, NULL };
    char *const env[] = { "PATH=/system/bin", "LC_ALL=C", NULL };
    execve(argv[0], argv, env);
    child_failure();
}

static int register_child(struct fixture *f, unsigned int index)
{
    struct registration registration = { .index = index, .pid = f->child.pid };
    union { struct cmsghdr alignment; unsigned char bytes[CMSG_SPACE(sizeof(int))]; } ancillary = {0};
    struct iovec iov = { &registration, sizeof(registration) };
    struct msghdr message = { .msg_iov = &iov, .msg_iovlen = 1,
        .msg_control = ancillary.bytes, .msg_controllen = sizeof(ancillary.bytes) };
    struct cmsghdr *c = CMSG_FIRSTHDR(&message);
    c->cmsg_level = SOL_SOCKET; c->cmsg_type = SCM_RIGHTS; c->cmsg_len = CMSG_LEN(sizeof(int));
    memcpy(CMSG_DATA(c), &f->child.pidfd, sizeof(int));
    REQUIRE(sendmsg(f->supervisor, &message, MSG_NOSIGNAL) == (ssize_t)sizeof(registration));
    for (;;) {
        REQUIRE(!stopped && milliseconds() < f->deadline);
        struct pollfd p[] = { { f->supervisor, POLLIN, 0 }, { f->child.pidfd, POLLIN, 0 } };
        int rc = poll(p, 2, 50);
        if (rc < 0 && errno == EINTR) continue;
        REQUIRE(rc >= 0 && !p[1].revents && !(p[0].revents & (POLLERR | POLLHUP | POLLNVAL)));
        if (p[0].revents & POLLIN) {
            uint32_t ack = UINT32_MAX;
            REQUIRE(recv(f->supervisor, &ack, sizeof(ack), MSG_TRUNC) == (ssize_t)sizeof(ack) && ack == index);
            break;
        }
    }
    REQUIRE(write(f->child.gate, "G", 1) == 1);
    close_fd(&f->child.gate);
    return 0;
}

static int spawn_child(struct fixture *f, unsigned int index, const char *mode, const char *payload)
{
    REQUIRE(f->child.pidfd < 0);
    int input[2] = {-1, -1}, output[2] = {-1, -1}, error[2] = {-1, -1};
    int control[2] = {-1, -1}, gate[2] = {-1, -1};
    const char *operation = "create child pipes";
    if (pipe2(input, O_CLOEXEC) < 0 || pipe2(output, O_CLOEXEC) < 0 || pipe2(error, O_CLOEXEC) < 0 ||
        pipe2(control, O_CLOEXEC) < 0 || pipe2(gate, O_CLOEXEC) < 0) goto failed;
    operation = "fork with atomic child pidfd";
    pid_t parent = getpid();
    int pidfd = -1;
    pid_t pid = fork_pidfd(&pidfd);
    if (pid == 0) shell_child(parent, input, output, error, control, gate, f->mount_path, mode, payload);
    if (pid < 0) goto failed;
    close_fd(&input[0]); close_fd(&input[1]);
    close_fd(&output[1]); close_fd(&error[1]); close_fd(&control[1]); close_fd(&gate[0]);
    f->child = (struct child){ .pid = pid, .pidfd = pidfd, .gate = gate[1],
        .output = output[0], .error = error[0], .control = control[0] };
    REQUIRE(pidfd >= 0 && nonblocking(f->child.output) == 0 && nonblocking(f->child.error) == 0 &&
        nonblocking(f->child.control) == 0);
    return register_child(f, index);
 failed: {
        int saved = errno;
        close_fd(&input[0]); close_fd(&input[1]); close_fd(&output[0]); close_fd(&output[1]);
        close_fd(&error[0]); close_fd(&error[1]); close_fd(&control[0]); close_fd(&control[1]);
        close_fd(&gate[0]); close_fd(&gate[1]);
        errno = saved;
        return problem(f, __LINE__, operation);
    }
}

static int drain_pipe(int *fd, char *buffer, size_t capacity, size_t *used)
{
    if (*fd < 0) return 0;
    for (unsigned int step = 0; step < 4; ++step) {
        if (*used == capacity) return fail(EOVERFLOW);
        ssize_t n = read(*fd, buffer + *used, capacity - *used);
        if (n > 0) { *used += (size_t)n; continue; }
        if (!n) { close_fd(fd); return 0; }
        if (errno == EINTR || errno == EAGAIN) return 0;
        return -1;
    }
    return 0;
}

static int drain_child(struct fixture *f)
{
    struct child *c = &f->child;
    REQUIRE(drain_pipe(&c->output, c->out, sizeof(c->out), &c->out_used) == 0);
    REQUIRE(drain_pipe(&c->error, c->err, sizeof(c->err), &c->err_used) == 0);
    REQUIRE(drain_pipe(&c->control, c->ctl, sizeof(c->ctl), &c->ctl_used) == 0);
    const char expected[] = "READY\nDONE\n";
    REQUIRE(c->ctl_used <= sizeof(expected) - 1 && !memcmp(c->ctl, expected, c->ctl_used));
    c->ready = c->ctl_used >= sizeof("READY\n") - 1;
    c->done = c->ctl_used == sizeof(expected) - 1;
    return 0;
}

static int kernel_step(struct fixture *f)
{
    ssize_t count = read(f->fuse, f->kernel, sizeof(f->kernel));
    if (count < 0 && (errno == EINTR || errno == EAGAIN)) return 0;
    REQUIRE(count >= (ssize_t)sizeof(f->current));
    memcpy(&f->current, f->kernel, sizeof(f->current));
    struct fuse_in_header *h = &f->current;
    REQUIRE(h->len == (uint32_t)count);
    f->current_body = f->kernel + sizeof(*h);
    f->current_size = (size_t)count - sizeof(*h);
    int no_reply = h->opcode == FUSE_FORGET || h->opcode == FUSE_BATCH_FORGET || h->opcode == FUSE_NOTIFY_REPLY;
    if (!no_reply) {
        REQUIRE(h->unique && f->unique_count < UNIQUE_LIMIT);
        for (size_t i = 0; i < f->unique_count; ++i) REQUIRE(f->uniques[i] != h->unique);
        f->uniques[f->unique_count++] = h->unique;
    }
    int maintenance = no_reply || h->opcode == FUSE_INIT || h->opcode == FUSE_DESTROY ||
        h->opcode == FUSE_INTERRUPT || h->opcode == FUSE_RELEASE || h->opcode == FUSE_RELEASEDIR;
    if (!maintenance && !(f->child.pidfd >= 0 && h->pid == (uint32_t)f->child.pid && !h->uid && !h->gid)) {
        int saved = errno;
        record(f, "ACTOR_FAIL op=%u uid=%u gid=%u pid=%u expected_pid=%ld expected_uid=0 expected_gid=0 nodeid=%llu unique=%llu\n",
            h->opcode, h->uid, h->gid, h->pid, (long)f->child.pid,
            (unsigned long long)h->nodeid, (unsigned long long)h->unique);
        errno = saved;
    }
    REQUIRE(maintenance || (f->child.pidfd >= 0 && h->pid == (uint32_t)f->child.pid && !h->uid && !h->gid));
    if (f->revoked) {
        if (!no_reply) {
            struct fuse_out_header out = { .len = sizeof(out), .unique = h->unique,
                .error = h->opcode == FUSE_INTERRUPT ? -EAGAIN : -ECANCELED };
            REQUIRE(reply(f, &out, NULL, 0) == 0);
        }
    } else {
        if (h->opcode == FUSE_WRITE && f->current_size >= sizeof(struct fuse_write_in)) {
            struct fuse_write_in input;
            memcpy(&input, f->current_body, sizeof(input));
            record(f, "KERNEL_WRITE flags=0x%x write_flags=0x%x size=%u offset=%llu\n", input.flags,
                input.write_flags, input.size, (unsigned long long)input.offset);
        }
        REQUIRE(ajiu_review_view_request(f->view, f->kernel, (size_t)count, milliseconds()) == 0);
        if (h->opcode == FUSE_READ) ++f->reads;
    }
    memset(&f->current, 0, sizeof(f->current));
    f->current_body = NULL; f->current_size = 0;
    return 0;
}

static int pending_valid(struct fixture *f)
{
    struct notice *n = &f->notice;
    int64_t deadline = 0, now = milliseconds();
    REQUIRE(n->active && now >= 0 && now < n->deadline);
    REQUIRE(ajiu_review_view_pending(f->view, &deadline) == n->review.id && deadline == n->deadline);
    REQUIRE(n->review.path_length == sizeof(LABEL) - 1 && !memcmp(n->review.path, LABEL, sizeof(LABEL) - 1));
    REQUIRE(f->child.ready && child_dead(f->child.pidfd) == 0);
    record(f, "REVIEW id=%llu unique=%llu opcode=%u op=%u offset=%llu size=%u label=%s\n",
        (unsigned long long)n->review.id, (unsigned long long)n->unique, n->opcode, n->review.op,
        (unsigned long long)n->review.offset, n->review.size, n->label);
    return 0;
}

static int decide(struct fixture *f, int allow, const char *after)
{
    uint64_t id = f->notice.review.id, unique = f->notice.unique;
    REQUIRE(ajiu_review_view_decide(f->view, id, allow, milliseconds()) == 0);
    REQUIRE(f->last_reply.unique == unique && f->last_reply.error == (allow ? 0 : -EACCES));
    REQUIRE(ajiu_review_view_pending(f->view, NULL) == 0);
    f->notice.active = 0;
    REQUIRE(unchanged(f, after) == 0);
    errno = 0;
    REQUIRE(ajiu_review_view_decide(f->view, id, 1, milliseconds()) == -1 && errno == ESTALE);
    errno = 0;
    REQUIRE(ajiu_review_view_decide(f->view, id, 0, milliseconds()) == -1 && errno == ESTALE);
    REQUIRE(unchanged(f, after) == 0);
    record(f, "DECIDE id=%llu allow=%d replay_allow=ESTALE replay_deny=ESTALE exact_bytes=yes control_unchanged=yes\n",
        (unsigned long long)id, allow);
    return 0;
}

static int handle_notice(struct fixture *f, unsigned int which, unsigned int *stage)
{
    REQUIRE(pending_valid(f) == 0);
    struct notice *n = &f->notice;
    if (which == 1 || (which == 2 && *stage == 0)) {
        REQUIRE(*stage == 0 && unchanged(f, old_bytes) == 0);
        REQUIRE(n->opcode == FUSE_OPEN && (n->flags & O_TRUNC) && (n->flags & O_ACCMODE) == O_WRONLY);
        REQUIRE(n->review.op == AJIU_WRITE_TRUNCATE && !n->review.offset && !n->review.size);
        REQUIRE(decide(f, which == 2, which == 2 ? "" : old_bytes) == 0);
    } else {
        REQUIRE(which >= 2 && (which == 2 ? *stage == 1 : *stage == 0));
        const char *before = which == 2 ? "" : which == 5 ? joined_bytes : new_bytes;
        const char *payload = which == 2 ? new_bytes : which == 5 ? cancel_bytes : append_bytes;
        REQUIRE(unchanged(f, before) == 0);
        REQUIRE(n->opcode == FUSE_WRITE && n->review.op == AJIU_WRITE_PWRITE);
        REQUIRE(n->review.offset == strlen(before) && n->kernel_offset == strlen(before));
        REQUIRE(n->review.size == strlen(payload) && n->size == strlen(payload) && !memcmp(n->bytes, payload, n->size));
        REQUIRE((n->flags & O_ACCMODE) == O_WRONLY && ((n->flags & O_APPEND) != 0) == (which != 2));
        if (which == 5) {
            uint64_t id = n->review.id, unique = n->unique;
            f->canceling = 1;
            REQUIRE(send_signal(f->child.pidfd, SIGTERM) == 0);
            f->revoked = 1;
            REQUIRE(ajiu_review_view_revoke(f->view) == 0);
            REQUIRE(f->last_reply.unique == unique && f->last_reply.error == -ECANCELED);
            REQUIRE(ajiu_review_view_pending(f->view, NULL) == 0);
            f->notice.active = 0;
            errno = 0;
            REQUIRE(ajiu_review_view_decide(f->view, id, 1, milliseconds()) == -1 && errno == ECANCELED);
            REQUIRE(unchanged(f, joined_bytes) == 0);
            record(f, "CANCEL id=%llu SIGTERM=own-pidfd revoke=ECANCELED no_write=yes late_allow=ECANCELED kernel_request=%s\n",
                (unsigned long long)id, f->cancel_reply_gone ? "already-interrupted" : "replied");
        } else {
            const char *after = which == 2 ? new_bytes : which == 4 ? joined_bytes : before;
            REQUIRE(decide(f, which != 3, after) == 0);
        }
    }
    ++*stage;
    return 0;
}

static int reap_child(struct fixture *f)
{
    siginfo_t info = {0};
    REQUIRE(waitid(P_PIDFD, (id_t)f->child.pidfd, &info, WEXITED | WNOHANG) == 0);
    if (!info.si_pid) return 0;
    REQUIRE(info.si_pid == f->child.pid);
    f->child.reaped = 1;
    f->child.code = info.si_code;
    f->child.status = info.si_code == CLD_EXITED ? info.si_status : 128 + info.si_status;
    record(f, "CHILD pid=%ld code=%d status=%d\n", (long)info.si_pid, info.si_code, info.si_status);
    return 0;
}

static void close_child(struct child *c)
{
    close_fd(&c->gate); close_fd(&c->output); close_fd(&c->error); close_fd(&c->control); close_fd(&c->pidfd);
    c->pid = 0;
}

static int run_case(struct fixture *f, unsigned int which)
{
    const char *const names[] = { "read-no-review", "deny-open-truncate", "allow-truncate-then-write",
        "deny-append-eof", "allow-append-eof", "cancel-pending-write" };
    const char *mode = which == 0 ? "read" : which <= 2 ? "truncate" : "append";
    const char *payload = which <= 2 ? new_bytes : which == 5 ? cancel_bytes : append_bytes;
    unsigned int reviews = f->reviews, reads = f->reads, stage = 0;
    record(f, "BEGIN %s\n", names[which]);
    REQUIRE(spawn_child(f, which, mode, payload) == 0);
    while (!f->child.reaped || f->child.output >= 0 || f->child.error >= 0 || f->child.control >= 0) {
        int64_t now = milliseconds();
        REQUIRE(!stopped && now >= 0 && now < f->deadline && !f->io_failed);
        if (!f->revoked) REQUIRE(ajiu_review_view_tick(f->view, now) == 0);
        struct pollfd p[] = { { f->fuse, POLLIN, 0 }, { f->child.reaped ? -1 : f->child.pidfd, POLLIN, 0 },
            { f->child.control, POLLIN, 0 }, { f->child.output, POLLIN, 0 }, { f->child.error, POLLIN, 0 },
            { f->supervisor, POLLIN, 0 } };
        int rc = poll(p, sizeof(p) / sizeof(*p), 25);
        if (rc < 0 && errno == EINTR) continue;
        REQUIRE(rc >= 0 && !(p[0].revents & (POLLERR | POLLHUP | POLLNVAL)) && !p[5].revents);
        REQUIRE(drain_child(f) == 0);
        if (!f->child.reaped && p[1].revents) {
            if (f->notice.active && !f->revoked) {
                f->revoked = 1;
                (void)ajiu_review_view_revoke(f->view);
                return problem(f, __LINE__, "child died before pending decision");
            }
            REQUIRE(reap_child(f) == 0);
        }
        if (p[0].revents & POLLIN) REQUIRE(kernel_step(f) == 0);
        if (f->notice.active && f->child.ready) {
            REQUIRE(!f->child.reaped && handle_notice(f, which, &stage) == 0);
        }
    }
    unsigned int expected = which == 0 ? 0U : which == 2 ? 2U : 1U;
    REQUIRE(f->initialized && stage == expected && f->reviews - reviews == expected);
    REQUIRE(f->child.ready && !f->notice.active);
    if (which == 0 || which == 2 || which == 4) {
        REQUIRE(f->child.status == 0 && f->child.done && !f->child.err_used);
    } else if (which == 5) {
        /* Revoking the blocked write can make the shell exit before its pending SIGTERM is delivered. */
        REQUIRE(((f->child.code == CLD_KILLED && f->child.status == 128 + SIGTERM) ||
            (f->child.code == CLD_EXITED && (f->child.status == 1 || f->child.status == 128 + SIGTERM))) && !f->child.done);
    } else REQUIRE(f->child.code == CLD_EXITED && f->child.status != 0 && f->child.status != 125 && !f->child.done);
    if (which == 0) {
        REQUIRE(f->reads > reads && f->child.out_used == sizeof(old_bytes) - 1 &&
            !memcmp(f->child.out, old_bytes, sizeof(old_bytes) - 1));
    } else REQUIRE(!f->child.out_used);
    const char *after = which < 2 ? old_bytes : which < 4 ? new_bytes : joined_bytes;
    REQUIRE(unchanged(f, after) == 0);
    if (f->child.err_used) record(f, "CHILD stderr=%.*s\n", (int)f->child.err_used, f->child.err);
    close_child(&f->child);
    ++f->passes;
    record(f, "PASS %s exact_bytes=yes control_unchanged=yes child_reaped=yes\n", names[which]);
    return 0;
}

static int unlink_owned(struct fixture *f, int parent, const char *name, int fd, int directory)
{
    struct stat held, named;
    REQUIRE(fd >= 0 && fstat(fd, &held) == 0 && fstatat(parent, name, &named, AT_SYMLINK_NOFOLLOW) == 0);
    REQUIRE(same_object(&held, &named));
    REQUIRE(unlinkat(parent, name, directory ? AT_REMOVEDIR : 0) == 0);
    return 0;
}

static int cleanup(struct fixture *f, int success)
{
    int rc = 0;
    if (f->child.pidfd >= 0 && !f->child.reaped) {
        if (send_signal(f->child.pidfd, SIGKILL) < 0) rc = -1;
        close_fd(&f->child.gate);
    }
    if (f->view && !f->revoked) {
        if (ajiu_review_view_revoke(f->view) < 0) rc = -1;
        f->revoked = 1;
    }
    ajiu_review_view_destroy(f->view); f->view = NULL;
    close_fd(&f->fuse);
    if (f->mounted) {
        if (umount2(f->mount_path, MNT_DETACH) < 0) { problem(f, __LINE__, "detach own private mount"); rc = -1; }
        else { f->mounted = 0; record(f, "CLEANUP private_mount=detached connection=closed\n"); }
    }
    while (f->child.pidfd >= 0 && !f->child.reaped && milliseconds() < f->start + 26000) {
        struct pollfd p = { .fd = f->child.pidfd, .events = POLLIN };
        int ready = poll(&p, 1, 25);
        if (ready < 0 && errno == EINTR) continue;
        if (ready < 0 || (ready > 0 && reap_child(f) < 0)) { rc = -1; break; }
    }
    if (f->child.pidfd >= 0 && !f->child.reaped) { record(f, "FAIL child exit unconfirmed; supervisor owns duplicate pidfd\n"); rc = -1; }
    if (f->child.pidfd >= 0) (void)drain_child(f);
    if (f->child.out_used) record(f, "EVIDENCE child_stdout=%.*s\n", (int)f->child.out_used, f->child.out);
    if (f->child.err_used) record(f, "EVIDENCE child_stderr=%.*s\n", (int)f->child.err_used, f->child.err);
    close_child(&f->child);
    if (success && !rc) {
        if ((f->made_file && unlink_owned(f, f->system, CHINESE, f->file, 0) < 0) ||
            (f->made_control && unlink_owned(f, f->system, "control.cfg", f->control, 0) < 0) ||
            (f->made_system && unlink_owned(f, f->root, "system", f->system, 1) < 0) ||
            (f->made_host && unlink_owned(f, f->base, "host", f->root, 1) < 0) ||
            (f->made_mount && unlink_owned(f, f->base, "mount", f->mount_dir, 1) < 0)) rc = -1;
    } else record(f, "EVIDENCE seed files retained; no recursive deletion; argument directory retained\n");
    record(f, "RESULT passes=%u/%u success=%d cleanup=%s log_retained=yes\n", f->passes, CASE_COUNT,
        success && !rc, rc ? "unconfirmed" : "complete");
    close_fd(&f->file); close_fd(&f->control); close_fd(&f->system); close_fd(&f->root);
    close_fd(&f->mount_dir); close_fd(&f->base); close_fd(&f->log);
    return rc;
}

static int worker(int supervisor, const char *path, int64_t start, pid_t parent)
{
    struct fixture *f = calloc(1, sizeof(*f));
    if (!f) return 1;
    f->base = f->root = f->system = f->file = f->control = f->mount_dir = f->log = f->fuse = -1;
    f->child.pidfd = f->child.gate = f->child.output = f->child.error = f->child.control = -1;
    f->supervisor = supervisor; f->start = start; f->deadline = start + 24000;
    int rc = -1;
    stopped = 0;
    alarm(26);
    if (prctl(PR_SET_PDEATHSIG, SIGKILL) < 0 || getppid() != parent) goto done;
    if (open_base(f, path) < 0 || setup_files(f) < 0 || setup_mount(f) < 0) goto done;
    for (unsigned int which = 0; which < CASE_COUNT; ++which) if (run_case(f, which) < 0) goto done;
    if (f->passes == CASE_COUNT && f->reviews == 6 && !f->io_failed) rc = 0;
 done:
    if (cleanup(f, rc == 0) < 0 || f->io_failed) rc = -1;
    alarm(0);
    free(f);
    close(supervisor);
    return rc == 0 ? 0 : 1;
}

static int receive_registration(int socket_fd, int guests[CASE_COUNT], unsigned int *count)
{
    struct registration registration;
    union { struct cmsghdr alignment; unsigned char bytes[CMSG_SPACE(sizeof(int) * 8)]; } ancillary = {0};
    struct iovec iov = { &registration, sizeof(registration) };
    struct msghdr message = { .msg_iov = &iov, .msg_iovlen = 1,
        .msg_control = ancillary.bytes, .msg_controllen = sizeof(ancillary.bytes) };
    ssize_t n = recvmsg(socket_fd, &message, MSG_CMSG_CLOEXEC | MSG_DONTWAIT);
    if (n < 0 && (errno == EAGAIN || errno == EINTR)) return 0;
    if (!n) return 1;
    int received[8], used = 0, invalid = 0;
    for (struct cmsghdr *c = CMSG_FIRSTHDR(&message); n >= 0 && c; c = CMSG_NXTHDR(&message, c)) {
        if (c->cmsg_level != SOL_SOCKET || c->cmsg_type != SCM_RIGHTS || c->cmsg_len < CMSG_LEN(0)) { invalid = 1; continue; }
        size_t bytes = c->cmsg_len - CMSG_LEN(0);
        if (bytes % sizeof(int)) invalid = 1;
        for (size_t i = 0; i + sizeof(int) <= bytes; i += sizeof(int)) {
            int fd;
            memcpy(&fd, (unsigned char *)CMSG_DATA(c) + i, sizeof(fd));
            if (used < 8) received[used++] = fd;
            else { close(fd); invalid = 1; }
        }
    }
    if (n != (ssize_t)sizeof(registration) || (message.msg_flags & (MSG_TRUNC | MSG_CTRUNC)) || invalid || used != 1 ||
        registration.index != *count || *count >= CASE_COUNT || registration.pid <= 1) {
        for (int i = 0; i < used; ++i) close(received[i]);
        return fail(EPROTO);
    }
    int fd = received[0];
    if (syscall(SYS_pidfd_send_signal, fd, 0, NULL, 0) < 0 && errno != ESRCH) {
        int saved = errno; close(fd); errno = saved; return -1;
    }
    guests[(*count)++] = fd;
    if (send(socket_fd, &registration.index, sizeof(registration.index), MSG_NOSIGNAL) != (ssize_t)sizeof(registration.index)) return -1;
    return 0;
}

static int supervise(int socket_fd, int worker_pidfd, pid_t worker_pid, int64_t start)
{
    int guests[CASE_COUNT];
    for (unsigned int i = 0; i < CASE_COUNT; ++i) guests[i] = -1;
    unsigned int count = 0;
    int stopping = 0, worker_reaped = 0, worker_ok = 0, rc = 1, channel_closed = 0;
    while (milliseconds() < start + 30000) {
        int64_t now = milliseconds();
        if (now < 0) break;
        if (stopped || now >= start + 28000) stopping = 1;
        if (stopping) {
            for (unsigned int i = 0; i < count; ++i) (void)send_signal(guests[i], SIGKILL);
            if (!worker_reaped) (void)send_signal(worker_pidfd, SIGKILL);
        }
        struct pollfd p[] = { { worker_reaped ? -1 : worker_pidfd, POLLIN, 0 },
            { channel_closed ? -1 : socket_fd, POLLIN, 0 } };
        int ready = poll(p, 2, 25);
        if (ready < 0 && errno == EINTR) continue;
        if (ready < 0 || (p[0].revents & POLLNVAL)) { stopping = 1; continue; }
        if (p[1].revents & POLLIN) {
            int received = receive_registration(socket_fd, guests, &count);
            if (received) channel_closed = 1;
            if (received < 0) stopping = 1;
        } else if (p[1].revents & (POLLHUP | POLLERR | POLLNVAL)) channel_closed = 1;
        if (!worker_reaped && p[0].revents) {
            siginfo_t info = {0};
            if (waitid(P_PIDFD, (id_t)worker_pidfd, &info, WEXITED | WNOHANG) < 0) { stopping = 1; continue; }
            if (info.si_pid) {
                worker_reaped = 1;
                worker_ok = info.si_pid == worker_pid && info.si_code == CLD_EXITED && info.si_status == 0;
                if (!worker_ok) stopping = 1;
            }
        }
        if (!worker_reaped) continue;
        int all_dead = 1;
        for (unsigned int i = 0; i < count; ++i) {
            if (child_dead(guests[i]) != 1) { all_dead = 0; (void)send_signal(guests[i], SIGKILL); continue; }
            siginfo_t info = {0};
            if (waitid(P_PIDFD, (id_t)guests[i], &info, WEXITED | WNOHANG) < 0 && errno != ECHILD) all_dead = 0;
        }
        /* An unregistered child can exist only before its exec gate opens. */
        int no_children = 0;
        for (unsigned int i = 0; i <= CASE_COUNT; ++i) {
            siginfo_t orphan = {0};
            int reaped = waitid(P_ALL, 0, &orphan, WEXITED | WNOHANG);
            if (reaped < 0 && errno == ECHILD) { no_children = 1; break; }
            if (reaped < 0 || !orphan.si_pid) break;
        }
        if (all_dead && no_children && channel_closed) {
            rc = !stopping && worker_ok && count == CASE_COUNT ? 0 : 1;
            break;
        }
        if (!all_dead || !no_children) stopping = 1;
    }
    if (!worker_reaped) (void)send_signal(worker_pidfd, SIGKILL);
    for (unsigned int i = 0; i < count; ++i) {
        if (child_dead(guests[i]) != 1) (void)send_signal(guests[i], SIGKILL);
        close(guests[i]);
    }
    close(worker_pidfd); close(socket_fd);
    fprintf(stderr, "runtime-host-view-mount: %s; worker_reaped=%d registered_children=%u/%u; %s\n",
        rc ? "FAIL" : "PASS 6/6", worker_reaped, count, CASE_COUNT,
        rc ? "inspect retained log/files; no device success claimed" : "all children exited; private namespace exited; no FUSE FD inherited");
    return rc;
}

int main(int argc, char **argv)
{
    if (argc != 2) {
        fprintf(stderr, "Usage: %s /data/local/tmp/<approved-private-nonce>\n", argv[0]);
        return 2;
    }
    if (getuid() || geteuid() || getgid() || getegid()) {
        fprintf(stderr, "FAIL: actual uid/gid 0 required; no allow_other or permission bypass\n");
        return 2;
    }
    for (int fd = 0; fd <= 2; ++fd) if (fcntl(fd, F_GETFD) < 0) return 2;
    int64_t start = milliseconds();
    if (start < 0 || signal_setup() < 0 || prctl(PR_SET_CHILD_SUBREAPER, 1) < 0 ||
        syscall(SYS_close_range, 3U, UINT_MAX, 0U) < 0) {
        fprintf(stderr, "FAIL: supervisor prerequisites errno=%d\n", errno);
        return 2;
    }
    umask(077);
    alarm(30);
    int sockets[2];
    if (socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC | SOCK_NONBLOCK, 0, sockets) < 0) return 2;
    pid_t parent = getpid();
    int pidfd = -1;
    pid_t pid = fork_pidfd(&pidfd);
    if (!pid) {
        close(sockets[0]);
        _exit(worker(sockets[1], argv[1], start, parent));
    }
    close(sockets[1]);
    if (pid < 0) {
        fprintf(stderr, "FAIL: atomic worker pidfd unavailable errno=%d\n", errno);
        close(sockets[0]); return 2;
    }
    int rc = supervise(sockets[0], pidfd, pid, start);
    alarm(0);
    return rc;
}
