#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <errno.h>
#include <fcntl.h>
#include <stdbool.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

static int supervision_fstatat(int fd, const char *path, struct stat *st, int flags);
static int receipt_base_fd = -1;
static bool receipt_present;
#define main chroot_runtime_production_main_not_called
#define fstatat supervision_fstatat
#ifndef AJIU_RUNTIME_HELPER_SOURCE
#define AJIU_RUNTIME_HELPER_SOURCE "runtime_helper.c"
#endif
#include AJIU_RUNTIME_HELPER_SOURCE
#undef fstatat
#undef main

static int supervision_fstatat(int fd, const char *path, struct stat *st, int flags)
{
    if (fd == receipt_base_fd && !strcmp(path, "remove-after-reboot") && flags == AT_SYMLINK_NOFOLLOW) {
        if (receipt_present) { *st = (struct stat){ .st_mode = S_IFREG | 0600, .st_nlink = 1 }; return 0; }
        errno = ENOENT; return -1;
    }
    return fstatat(fd, path, st, flags);
}

#define CHECK(value) do { if (!(value)) { fprintf(stderr, "Native supervision check line %d: %s (errno=%d)\n", __LINE__, #value, errno); exit(1); } ++checks; } while (0)
static unsigned int checks;

struct deadline_case {
    struct ajiu_launch launch;
    struct runtime runtime;
    struct shared shared;
    int alive[2];
    bool stopped;
    int64_t stop_at;
};

static void open_deadline(struct deadline_case *c)
{
    *c = (struct deadline_case){ .launch = { .lease_ms = 5000, .command_timeout_ms = 2000 } };
    CHECK(pipe2(c->alive, O_CLOEXEC | O_NONBLOCK) == 0);
    c->runtime = (struct runtime){ .launch = &c->launch, .app_fd = c->alive[0], .shared = &c->shared };
    interrupted = interrupted_signal = interrupted_sender = 0;
}

static int deadline_step(struct deadline_case *c, bool ready, int64_t now, int64_t lease, int64_t command)
{
    return supervision_stop_reason(&c->runtime, ready, 1000, lease, command, now, &c->stopped, &c->stop_at);
}

static void close_deadline(struct deadline_case *c)
{
    CHECK(close(c->alive[0]) == 0 && close(c->alive[1]) == 0);
    interrupted = 0;
}

static void check_running_timeouts(void)
{
    struct deadline_case c;
    open_deadline(&c);
    CHECK(deadline_step(&c, true, 2999, 1000, 1000) == 0 && !c.stopped && !c.stop_at);
    CHECK(deadline_step(&c, true, 3000, 1000, 1000) == ETIMEDOUT && c.stopped && c.stop_at == 3000);
    CHECK(c.shared.stop_reason.reason == AJIU_STOP_COMMAND_TIMEOUT && c.shared.stop_reason.error_number == ETIMEDOUT);
    c.shared = (struct shared){0};
    c.stopped = false; c.stop_at = 0;
    CHECK(deadline_step(&c, true, 5999, 1000, 0) == 0 && !c.stopped);
    CHECK(deadline_step(&c, true, 6000, 1000, 0) == ETIMEDOUT && c.stopped && c.stop_at == 6000);
    CHECK(c.shared.stop_reason.reason == AJIU_STOP_LEASE_EXPIRED && !c.shared.stop_reason.signal_number && !c.shared.stop_reason.sender_pid);
    c.shared = (struct shared){0};
    c.stopped = false; c.stop_at = 0;
    CHECK(deadline_step(&c, false, 15999, 15999, 0) == 0 && !c.stopped);
    CHECK(deadline_step(&c, false, 16000, 16000, 0) == ETIMEDOUT && c.stopped && c.stop_at == 16000);
    CHECK(c.shared.stop_reason.reason == AJIU_STOP_STARTUP_TIMEOUT && !c.shared.stop_reason.signal_number && !c.shared.stop_reason.sender_pid);
    c.stopped = false; c.stop_at = 0; c.launch.command_timeout_ms = 0;
    CHECK(deadline_step(&c, true, 90000, 90000, 1000) == 0 && !c.stopped);
    close_deadline(&c);
}

static void check_exit_command_boundary(void)
{
    struct deadline_case c;
    open_deadline(&c);
    CHECK(deadline_step(&c, true, 2999, 1000, 1000) == 0);
    c.stopped = true; c.stop_at = 2999;
    CHECK(deadline_step(&c, true, 3000, 1000, 1000) == 0 && c.stop_at == 2999);
    CHECK(deadline_step(&c, true, 4000, 1000, 1000) == 0 && c.stopped && c.stop_at == 2999);
    close_deadline(&c);
}

static void check_exit_lease_boundary(void)
{
    struct deadline_case c;
    open_deadline(&c);
    CHECK(deadline_step(&c, true, 5999, 1000, 0) == 0);
    c.stopped = true; c.stop_at = 5999;
    CHECK(deadline_step(&c, true, 6000, 1000, 0) == 0 && c.stop_at == 5999);
    CHECK(deadline_step(&c, false, 16000, 1000, 1000) == 0 && c.stopped && c.stop_at == 5999);
    close_deadline(&c);
}

static void check_removal_receipt_stops_runtime(void)
{
    struct deadline_case c;
    open_deadline(&c);
    int lock = fcntl(STDIN_FILENO, F_DUPFD_CLOEXEC, 3);
    CHECK(lock >= 0);
    c.runtime.instance_locked = true;
    c.runtime.instance_lock = lock;
    receipt_base_fd = lock;
    receipt_present = true;
    CHECK(deadline_step(&c, true, 1200, 1000, 1000) == ECANCELED && c.stopped && c.stop_at == 1200);
    CHECK(c.shared.stop_reason.reason == AJIU_STOP_SOURCE_REVOKED && c.shared.stop_reason.error_number == EBUSY);
    receipt_present = false;
    CHECK(deadline_step(&c, true, 1300, 1000, 1000) == 0 && c.stopped && c.stop_at == 1200);
    receipt_base_fd = -1;
    CHECK(close(lock) == 0);
    close_deadline(&c);
}

static void check_stop_safety(void)
{
    struct deadline_case c;
    open_deadline(&c);
    interrupted = 1;
    CHECK(deadline_step(&c, true, 1200, 1000, 1000) == ECANCELED && c.stopped && c.stop_at == 1200);
    CHECK(c.shared.stop_reason.reason == AJIU_STOP_HELPER_SIGNAL && !c.shared.stop_reason.signal_number && !c.shared.stop_reason.sender_pid);
    CHECK(deadline_step(&c, true, 1300, 1000, 1000) == ECANCELED && c.stop_at == 1200);
    interrupted = 0;
    CHECK(write(c.alive[1], "x", 1) == 1);
    CHECK(deadline_step(&c, true, 1400, 1000, 1000) == ETIMEDOUT && c.stop_at == 1200);
    CHECK(c.shared.stop_reason.reason == AJIU_STOP_HELPER_SIGNAL && !c.shared.stop_reason.error_number);
    close_deadline(&c);
}

static void check_live_input(void)
{
    int pipefd[2];
    CHECK(pipe2(pipefd, O_CLOEXEC | O_NONBLOCK) == 0);
    struct controller_io io = { .input = pipefd[1], .master = -1 };
    unsigned char pending[AJIU_MAX_FRAME_BYTES];
    memset(pending, 'a', sizeof(pending));
    size_t used = sizeof(pending), offset = 0;
    bool eof = false;
    CHECK(!controller_input_ready(&io, pending, &used, &offset, false));
    CHECK(used == sizeof(pending) && offset == 0 && io.input == pipefd[1]);
    offset = AJIU_MAX_DATA_BYTES;
    CHECK(controller_input_ready(&io, pending, &used, &offset, false));
    CHECK(used == sizeof(pending) - AJIU_MAX_DATA_BYTES && !offset);
    struct packet packet = { .type = AJIU_STDIN, .length = AJIU_MAX_DATA_BYTES };
    memset(packet.body, 'b', sizeof(packet.body));
    CHECK(controller_queue_input(&packet, &io, pending, &used, true, false, &eof, false) == 0);
    CHECK(used == sizeof(pending) && pending[used - 1] == 'b' && !eof);
    used = 0;
    packet.length = 3;
    memcpy(packet.body, "abc", 3);
    CHECK(controller_queue_input(&packet, &io, pending, &used, true, false, &eof, false) == 0);
    packet.type = AJIU_STDIN_EOF; packet.length = 0;
    CHECK(controller_queue_input(&packet, &io, pending, &used, true, false, &eof, false) == 0 && eof);
    CHECK(flush_input(&io, pending, &used, &offset, eof, false) == 0);
    CHECK(io.input == -1 && !used && !offset);
    unsigned char actual[4];
    CHECK(read(pipefd[0], actual, sizeof(actual)) == 3 && !memcmp(actual, "abc", 3));
    CHECK(read(pipefd[0], actual, sizeof(actual)) == 0);
    CHECK(close(pipefd[0]) == 0);
}

static void check_late_input(void)
{
    struct controller_io io = { .input = -1, .master = -1 };
    unsigned char pending[AJIU_MAX_FRAME_BYTES];
    size_t used = 0;
    bool eof = false;
    struct packet packet = { .type = AJIU_STDIN, .length = AJIU_MAX_DATA_BYTES };
    CHECK(controller_queue_input(&packet, &io, pending, &used, true, false, &eof, true) == 0);
    CHECK(!used && !eof);
    packet.type = AJIU_STDIN_EOF; packet.length = 0;
    CHECK(controller_queue_input(&packet, &io, pending, &used, true, false, &eof, true) == 0);
    CHECK(!used && eof);
    packet.type = AJIU_STDIN; packet.length = AJIU_MAX_DATA_BYTES;
    CHECK(controller_queue_input(&packet, &io, pending, &used, true, true, &eof, true) == 0);
    CHECK(!used && eof);
    packet.type = AJIU_STDIN_EOF; packet.length = 0;
    CHECK(controller_queue_input(&packet, &io, pending, &used, true, true, &eof, true) == 0);
    CHECK(!used && eof);
}

static void check_invalid_input(void)
{
    struct controller_io io = { .input = -1, .master = -1 };
    unsigned char pending[AJIU_MAX_FRAME_BYTES];
    size_t used = 0;
    bool eof = false;
    struct packet packet = { .type = AJIU_STDIN, .length = 1 };
    CHECK(controller_queue_input(&packet, &io, pending, &used, false, false, &eof, false) == -1 && errno == EPROTO);
    packet.type = AJIU_STDIN_EOF;
    CHECK(controller_queue_input(&packet, &io, pending, &used, true, true, &eof, false) == -1 && errno == EPROTO);
    packet.type = AJIU_HEARTBEAT; packet.length = 0;
    CHECK(controller_queue_input(&packet, &io, pending, &used, true, true, &eof, false) == -1 && errno == EPROTO);
    packet.type = AJIU_STDIN; packet.length = 1; eof = true;
    CHECK(controller_queue_input(&packet, &io, pending, &used, true, false, &eof, false) == -1 && errno == EPROTO);
    CHECK(!used && eof);
}

static void drain_finish(struct controller_io *io, bool stopped)
{
    int sockets[2];
    CHECK(socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC | SOCK_NONBLOCK, 0, sockets) == 0);
    unsigned char pending[AJIU_MAX_FRAME_BYTES];
    memset(pending, 'x', sizeof(pending));
    size_t used = sizeof(pending), offset = 17;
    bool eof = false, finish = false;
    CHECK(send_packet(sockets[1], AJIU_STDIN, "late", 4, FRAME_WAIT) == 0);
    CHECK(send_packet(sockets[1], AJIU_STDIN_EOF, NULL, 0, FRAME_WAIT) == 0);
    CHECK(send_packet(sockets[1], AJIU_HEARTBEAT, NULL, 0, FRAME_WAIT) == 0);
    CHECK(send_packet(sockets[1], MSG_FINISH, NULL, 0, FRAME_WAIT) == 0);
    for (unsigned int i = 0; i < 4; ++i) {
        CHECK(controller_input_ready(io, pending, &used, &offset, stopped));
        CHECK(!used && !offset);
        struct packet packet;
        CHECK(receive_packet(sockets[0], &packet) == 1);
        if (packet.type == AJIU_STDIN || packet.type == AJIU_STDIN_EOF) {
            CHECK(controller_queue_input(&packet, io, pending, &used, true, stopped, &eof, io->master >= 0) == 0);
        } else if (packet.type == MSG_FINISH) {
            CHECK(i == 3 && !packet.length && eof);
            finish = true;
        } else CHECK(packet.type == AJIU_HEARTBEAT && !packet.length);
        CHECK(flush_input(io, pending, &used, &offset, eof, io->master >= 0) == 0);
        CHECK(!used && !offset);
    }
    CHECK(finish && io->input == -1);
    CHECK(close(sockets[0]) == 0 && close(sockets[1]) == 0);
}

static void check_eof_backlog(void)
{
    struct controller_io io = { .input = -1, .output = -1, .error = -1, .master = -1 };
    drain_finish(&io, false);
    drain_finish(&io, true);
}

static void check_stopped_backlog(void)
{
    int input[2], output[2], sockets[2];
    CHECK(pipe2(input, O_CLOEXEC | O_NONBLOCK) == 0);
    CHECK(pipe2(output, O_CLOEXEC | O_NONBLOCK) == 0);
    CHECK(socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC | SOCK_NONBLOCK, 0, sockets) == 0);
    struct controller_io io = { .input = input[1], .output = output[0], .error = -1, .master = -1 };
    CHECK(write(output[1], "tail", 4) == 4 && close(output[1]) == 0);
    drain_finish(&io, true);
    CHECK(output_step(sockets[0], &io.output, AJIU_STDOUT, false, false) == 0);
    struct packet packet;
    CHECK(receive_packet(sockets[1], &packet) == 1 && packet.type == AJIU_STDOUT && packet.length == 4);
    CHECK(!memcmp(packet.body, "tail", 4));
    CHECK(output_step(sockets[0], &io.output, AJIU_STDOUT, false, false) == 0 && io.output == -1);
    unsigned char byte;
    CHECK(read(input[0], &byte, 1) == 0 && close(input[0]) == 0);
    CHECK(close(sockets[0]) == 0 && close(sockets[1]) == 0);
}

static void check_pty_output_survives_stop(void)
{
    int duplex[2], sockets[2];
    CHECK(socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0, duplex) == 0);
    CHECK(socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC | SOCK_NONBLOCK, 0, sockets) == 0);
    struct controller_io io = { .input = duplex[0], .output = duplex[0], .error = -1, .master = duplex[0] };
    CHECK(write(duplex[1], "tail", 4) == 4 && shutdown(duplex[1], SHUT_WR) == 0);
    drain_finish(&io, true);
    CHECK(fcntl(io.master, F_GETFD) >= 0 && io.output == io.master);
    CHECK(output_step(sockets[0], &io.output, AJIU_STDOUT, true, false) == 0);
    struct packet packet;
    CHECK(receive_packet(sockets[1], &packet) == 1 && packet.type == AJIU_STDOUT && packet.length == 4);
    CHECK(!memcmp(packet.body, "tail", 4));
#ifdef AJIU_RUNTIME_BASELINE_TESTS
    CHECK(output_step(sockets[0], &io.output, AJIU_STDOUT, true, false) == 0 && io.output == -1);
#else
    CHECK(output_step(sockets[0], &io.output, AJIU_STDOUT, true, false) == PTY_TEMP_HANGUP && io.output == io.master);
    bool paused = false;
    int64_t probe_at = 0;
    CHECK(controller_output_step(sockets[0], &io, true, false, true, &paused, &probe_at, now_ms()) == 0 && io.output == -1);
    CHECK(fcntl(io.master, F_GETFD) >= 0 && close(io.master) == 0);
#endif
    CHECK(close(duplex[1]) == 0 && close(sockets[0]) == 0 && close(sockets[1]) == 0);
}

struct pty_case {
    struct controller_io io;
    int command[2], event[2], sockets[2];
    pid_t pid;
};

static pid_t active_pty_child = -1;

static void cleanup_pty_child(void)
{
    if (active_pty_child <= 0) return;
    (void)kill(active_pty_child, SIGKILL);
    while (waitpid(active_pty_child, NULL, 0) < 0 && errno == EINTR) { }
    active_pty_child = -1;
}

static void expect_byte(int fd, unsigned char expected)
{
    struct pollfd p = { .fd = fd, .events = POLLIN };
    CHECK(poll(&p, 1, 2000) == 1);
    unsigned char actual;
    CHECK(read(fd, &actual, 1) == 1 && actual == expected);
}

static void pty_session_child(struct pty_case *c, const char *path, bool detached)
{
    (void)alarm(5);
    if (signals(true) < 0 || close(c->io.master) < 0 || close(c->command[1]) < 0 ||
        close(c->event[0]) < 0 || close(c->sockets[0]) < 0 || close(c->sockets[1]) < 0 || setsid() < 0) _exit(120);
    int slave = open(path, O_RDWR | O_NOCTTY | O_CLOEXEC);
    struct termios t;
    if (slave < 0 || ioctl(slave, TIOCSCTTY, 0) < 0 || tcsetpgrp(slave, getpid()) < 0 || tcgetattr(slave, &t) < 0) _exit(121);
    cfmakeraw(&t);
    if (tcsetattr(slave, TCSANOW, &t) < 0 || dup2(slave, 0) < 0 || dup2(slave, 1) < 0 ||
        dup2(slave, 2) < 0 || close(slave) < 0) _exit(122);
    if (detached) {
        int nullfd = open("/dev/null", O_RDWR | O_CLOEXEC);
        if (nullfd < 0 || dup2(nullfd, 0) < 0 || dup2(nullfd, 1) < 0 || dup2(nullfd, 2) < 0 || close(nullfd) < 0) _exit(123);
    }
    if (exact_write(c->event[1], "H", 1) < 0) _exit(124);
    unsigned char command;
    if (read(c->command[0], &command, 1) != 1 || command != 'R') _exit(125);
    if (detached) {
        slave = open(path, O_RDWR | O_NOCTTY | O_CLOEXEC);
        if (slave < 0 || dup2(slave, 0) < 0 || dup2(slave, 1) < 0 || dup2(slave, 2) < 0 || close(slave) < 0) _exit(126);
    }
    if (exact_write(STDOUT_FILENO, "restored", 8) < 0 || exact_write(c->event[1], "R", 1) < 0) _exit(127);
    if (read(c->command[0], &command, 1) != 1 || (command != 'T' && command != 'E')) _exit(128);
    unsigned char tail[65549];
    size_t length = command == 'T' ? sizeof(tail) : 257;
    for (size_t i = 0; i < length; ++i) tail[i] = (unsigned char)('!' + i % 80);
    size_t written = 0;
    while (written < length) {
        ssize_t n = write(STDOUT_FILENO, tail + written, length - written);
        if (n > 0) written += (size_t)n;
        else if (n < 0 && errno == EINTR) continue;
        else _exit(129);
    }
    _exit(0);
}

static void open_pty_case(struct pty_case *c, bool detached)
{
    CHECK(active_pty_child == -1);
    memset(c, 0xff, sizeof(*c));
    c->io.master = posix_openpt(O_RDWR | O_NOCTTY | O_CLOEXEC | O_NONBLOCK);
    CHECK(c->io.master >= 0 && grantpt(c->io.master) == 0 && unlockpt(c->io.master) == 0);
    char path[128];
    CHECK(ptsname_r(c->io.master, path, sizeof(path)) == 0);
    c->io.input = c->io.output = c->io.master;
    CHECK(pipe2(c->command, O_CLOEXEC) == 0 && pipe2(c->event, O_CLOEXEC) == 0);
    CHECK(socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC | SOCK_NONBLOCK, 0, c->sockets) == 0);
    c->pid = fork();
    CHECK(c->pid >= 0);
    if (!c->pid) pty_session_child(c, path, detached);
    active_pty_child = c->pid;
    CHECK(close(c->command[0]) == 0 && close(c->event[1]) == 0);
    c->command[0] = c->event[1] = -1;
    expect_byte(c->event[0], 'H');
}

static void close_pty_case(struct pty_case *c)
{
    if (active_pty_child > 0) {
        CHECK(kill(c->pid, SIGKILL) == 0);
        int status;
        CHECK(waitpid(c->pid, &status, 0) == c->pid && WIFSIGNALED(status) && WTERMSIG(status) == SIGKILL);
        active_pty_child = -1;
    }
    if (c->io.master >= 0) CHECK(close(c->io.master) == 0);
    CHECK(close(c->command[1]) == 0 && close(c->event[0]) == 0);
    CHECK(close(c->sockets[0]) == 0 && close(c->sockets[1]) == 0);
}

static size_t collect_pty_packet(struct pty_case *c, unsigned char *bytes, size_t used, size_t capacity)
{
    struct packet packet;
    int rc = receive_packet(c->sockets[1], &packet);
    CHECK(rc >= 0);
    if (rc) {
        CHECK(packet.type == AJIU_STDOUT && packet.length > 0 && packet.length <= capacity - used);
        memcpy(bytes + used, packet.body, packet.length);
        used += packet.length;
    }
    return used;
}

static void check_pty_temporary_hangup(void)
{
    struct pty_case c;
    open_pty_case(&c, true);
    unsigned char byte;
    CHECK(read(c.io.master, &byte, 1) == -1 && errno == EIO);
    int status;
    CHECK(waitpid(c.pid, &status, WNOHANG) == 0);
    CHECK(output_step(c.sockets[0], &c.io.output, AJIU_STDOUT, true, false) >= 0);
    CHECK(fcntl(c.io.master, F_GETFD) >= 0 && c.io.output == c.io.master && c.io.input == c.io.master);
    CHECK(waitpid(c.pid, &status, WNOHANG) == 0);
    CHECK(exact_write(c.command[1], "R", 1) == 0);
    expect_byte(c.event[0], 'R');
    CHECK(output_step(c.sockets[0], &c.io.output, AJIU_STDOUT, true, false) == 0);
    unsigned char actual[8];
    CHECK(collect_pty_packet(&c, actual, 0, sizeof(actual)) == sizeof(actual));
    CHECK(!memcmp(actual, "restored", sizeof(actual)));
    CHECK(waitpid(c.pid, &status, WNOHANG) == 0);
    close_pty_case(&c);
}

static void check_pty_natural_exit_tail(void)
{
    struct pty_case c;
    open_pty_case(&c, false);
    CHECK(exact_write(c.command[1], "RT", 2) == 0);
    expect_byte(c.event[0], 'R');
    unsigned char actual[65557];
    size_t used = 0;
    bool exited = false;
#ifndef AJIU_RUNTIME_BASELINE_TESTS
    bool paused = false;
    int64_t probe_at = 0;
#endif
    int64_t deadline = now_ms() + 3000;
    while (used < sizeof(actual) || !exited || c.io.output >= 0) {
        CHECK(now_ms() < deadline);
#ifdef AJIU_RUNTIME_BASELINE_TESTS
        CHECK(output_step(c.sockets[0], &c.io.output, AJIU_STDOUT, true, false) >= 0);
#else
        CHECK(controller_output_step(c.sockets[0], &c.io, true, false, exited, &paused, &probe_at, now_ms()) == 0);
#endif
        used = collect_pty_packet(&c, actual, used, sizeof(actual));
        if (!exited) {
            int status;
            pid_t got = waitpid(c.pid, &status, WNOHANG);
            CHECK(got == 0 || got == c.pid);
            if (got == c.pid) {
                CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0);
                exited = true; active_pty_child = -1;
            }
        }
        if (used < sizeof(actual) || !exited) {
            struct pollfd p = { .fd = c.io.output, .events = POLLIN };
            CHECK(poll(&p, 1, 20) >= 0);
        }
    }
    CHECK(!memcmp(actual, "restored", 8));
    for (size_t i = 8; i < sizeof(actual); ++i) CHECK(actual[i] == (unsigned char)('!' + (i - 8) % 80));
#ifdef AJIU_RUNTIME_BASELINE_TESTS
    if (c.io.output < 0) c.io.master = -1;
#else
    CHECK(c.io.output == -1 && fcntl(c.io.master, F_GETFD) >= 0);
#endif
    close_pty_case(&c);
}

#ifndef AJIU_RUNTIME_BASELINE_TESTS
static void check_pty_probe_interval(void)
{
    struct pty_case c;
    open_pty_case(&c, true);
    bool paused = false;
    int64_t probe_at = 0;
    CHECK(controller_output_step(c.sockets[0], &c.io, true, false, false, &paused, &probe_at, 1000) == 0);
    CHECK(paused && probe_at == 1020 && c.io.output == c.io.master && c.io.input == c.io.master);
    CHECK(controller_output_pollfd(&c.io, true, paused) == -1);
    struct pollfd p = { .fd = controller_output_pollfd(&c.io, true, paused), .events = POLLIN };
    CHECK(poll(&p, 1, 20) == 0);
    CHECK(exact_write(c.command[1], "R", 1) == 0);
    expect_byte(c.event[0], 'R');
    CHECK(controller_output_step(c.sockets[0], &c.io, true, false, false, &paused, &probe_at, 1019) == 0 && paused);
    struct packet packet;
    CHECK(receive_packet(c.sockets[1], &packet) == 0);
    CHECK(controller_output_step(c.sockets[0], &c.io, true, false, false, &paused, &probe_at, 1020) == 0 && !paused);
    CHECK(controller_output_pollfd(&c.io, true, paused) == c.io.master);
    unsigned char actual[8];
    CHECK(collect_pty_packet(&c, actual, 0, sizeof(actual)) == sizeof(actual) && !memcmp(actual, "restored", 8));
    close_pty_case(&c);
}

static void check_pty_fresh_final_drain(void)
{
    struct pty_case c;
    open_pty_case(&c, true);
    bool paused = false;
    int64_t probe_at = 0;
    CHECK(controller_output_step(c.sockets[0], &c.io, true, false, false, &paused, &probe_at, 1000) == 0 && paused);
    CHECK(exact_write(c.command[1], "RE", 2) == 0);
    expect_byte(c.event[0], 'R');
    int status;
    CHECK(waitpid(c.pid, &status, 0) == c.pid && WIFEXITED(status) && WEXITSTATUS(status) == 0);
    active_pty_child = -1;
    CHECK(waitpid(c.pid, &status, WNOHANG) == -1 && errno == ECHILD);
    CHECK(controller_output_step(c.sockets[0], &c.io, true, false, true, &paused, &probe_at, 1001) == 0);
    CHECK(c.io.output == c.io.master && !paused && fcntl(c.io.master, F_GETFD) >= 0);
    unsigned char actual[265];
    size_t used = collect_pty_packet(&c, actual, 0, sizeof(actual));
    int64_t deadline = now_ms() + 1000;
    while (c.io.output >= 0) {
        CHECK(now_ms() < deadline);
        CHECK(controller_output_step(c.sockets[0], &c.io, true, false, true, &paused, &probe_at, 1001) == 0);
        used = collect_pty_packet(&c, actual, used, sizeof(actual));
    }
    CHECK(used == sizeof(actual) && !memcmp(actual, "restored", 8));
    for (size_t i = 8; i < sizeof(actual); ++i) CHECK(actual[i] == (unsigned char)('!' + (i - 8) % 80));
    CHECK(fcntl(c.io.master, F_GETFD) >= 0);
    close_pty_case(&c);
}

static struct packet resize_packet(unsigned int columns, unsigned int rows)
{
    struct packet packet = { .type = AJIU_RESIZE, .length = 4 };
    packet.body[0] = (unsigned char)(columns >> 8); packet.body[1] = (unsigned char)columns;
    packet.body[2] = (unsigned char)(rows >> 8); packet.body[3] = (unsigned char)rows;
    return packet;
}

static void check_late_resize_tail(void)
{
    struct pty_case c;
    open_pty_case(&c, false);
    CHECK(exact_write(c.command[1], "RE", 2) == 0);
    expect_byte(c.event[0], 'R');
    int status;
    CHECK(waitpid(c.pid, &status, 0) == c.pid && WIFEXITED(status) && WEXITSTATUS(status) == 0);
    active_pty_child = -1;
    struct winsize before, after;
    CHECK(ioctl(c.io.master, TIOCGWINSZ, &before) == 0);
    struct packet packet = resize_packet(123, 45);
    CHECK(controller_resize(&packet, &c.io, true, true, true) == 0);
    CHECK(ioctl(c.io.master, TIOCGWINSZ, &after) == 0);
    CHECK(before.ws_col == after.ws_col && before.ws_row == after.ws_row);
    unsigned char actual[265];
    size_t used = 0;
    bool paused = false;
    int64_t probe_at = 0, deadline = now_ms() + 1000;
    while (c.io.output >= 0) {
        CHECK(now_ms() < deadline);
        CHECK(controller_output_step(c.sockets[0], &c.io, true, false, true, &paused, &probe_at, now_ms()) == 0);
        used = collect_pty_packet(&c, actual, used, sizeof(actual));
    }
    CHECK(used == sizeof(actual) && !memcmp(actual, "restored", 8));
    for (size_t i = 8; i < sizeof(actual); ++i) CHECK(actual[i] == (unsigned char)('!' + (i - 8) % 80));
    CHECK(controller_resize(&packet, &c.io, true, true, false) == 0);
    CHECK(fcntl(c.io.master, F_GETFD) >= 0);
    close_pty_case(&c);
}

static void check_resize_validation(void)
{
    struct pty_case c;
    open_pty_case(&c, false);
    static const unsigned int valid[][2] = { { 1, 1 }, { 80, 24 }, { 4096, 4096 } };
    for (size_t i = 0; i < sizeof(valid) / sizeof(*valid); ++i) {
        struct packet packet = resize_packet(valid[i][0], valid[i][1]);
        CHECK(controller_resize(&packet, &c.io, true, true, false) == 0);
        struct winsize actual;
        CHECK(ioctl(c.io.master, TIOCGWINSZ, &actual) == 0 && actual.ws_col == valid[i][0] && actual.ws_row == valid[i][1]);
    }
    static const unsigned int invalid[][2] = { { 0, 24 }, { 80, 0 }, { 4097, 24 }, { 80, 4097 } };
    for (unsigned int stopped = 0; stopped < 2; ++stopped) {
        for (size_t i = 0; i < sizeof(invalid) / sizeof(*invalid); ++i) {
            struct packet packet = resize_packet(invalid[i][0], invalid[i][1]);
            CHECK(controller_resize(&packet, &c.io, true, true, stopped != 0) == -1 && errno == EPROTO);
        }
        struct packet packet = resize_packet(80, 24);
        packet.length = 3;
        CHECK(controller_resize(&packet, &c.io, true, true, stopped != 0) == -1 && errno == EPROTO);
        packet.length = 4; packet.type = AJIU_HEARTBEAT;
        CHECK(controller_resize(&packet, &c.io, true, true, stopped != 0) == -1 && errno == EPROTO);
        packet.type = AJIU_RESIZE;
        CHECK(controller_resize(&packet, &c.io, false, true, stopped != 0) == -1 && errno == EPROTO);
        CHECK(controller_resize(&packet, &c.io, true, false, stopped != 0) == -1 && errno == EPROTO);
    }
    struct controller_io ended = { .input = -1, .output = -1, .master = -1 };
    struct packet packet = resize_packet(80, 24);
    CHECK(controller_resize(&packet, &ended, true, true, false) == 0);
    ended.output = c.io.output;
    CHECK(controller_resize(&packet, &ended, true, true, false) == -1 && errno == EPROTO);
    close_pty_case(&c);
}

static void check_late_failure(void)
{
    int sockets[2];
    CHECK(socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC | SOCK_NONBLOCK, 0, sockets) == 0);
    struct controller_io io = { .input = -1, .output = -1, .master = -1 };
    struct packet packet = resize_packet(0, 24);
    CHECK(controller_resize(&packet, &io, true, true, true) == -1 && errno == EPROTO);
    bool reported = false, stopped = true;
    int64_t stop_at = 1000;
    controller_failure(sockets[0], errno, &reported, &stopped, &stop_at, 1200, NULL);
    CHECK(reported && stopped && stop_at == 1000);
    CHECK(receive_packet(sockets[1], &packet) == 1 && packet.type == MSG_FAILURE && packet.length == 4);
    uint32_t error;
    memcpy(&error, packet.body, sizeof(error));
    CHECK(error == EPROTO);
    controller_failure(sockets[0], EIO, &reported, &stopped, &stop_at, 1300, NULL);
    CHECK(receive_packet(sockets[1], &packet) == 0 && stop_at == 1000);
    reported = false; stopped = false; stop_at = 0;
    controller_failure(sockets[0], EPROTO, &reported, &stopped, &stop_at, 1400, NULL);
    CHECK(reported && stopped && stop_at == 1400);
    CHECK(receive_packet(sockets[1], &packet) == 1 && packet.type == MSG_FAILURE);
    CHECK(close(sockets[0]) == 0 && close(sockets[1]) == 0);
}

static void check_pty_paused_cancellation(void)
{
    struct pty_case c;
    open_pty_case(&c, true);
    bool paused = false;
    int64_t probe_at = 0;
    CHECK(controller_output_step(c.sockets[0], &c.io, true, false, false, &paused, &probe_at, 1000) == 0 && paused);
    int64_t start = now_ms();
    struct deadline_case d;
    open_deadline(&d);
    CHECK(deadline_step(&d, true, 6000, 1000, 0) == ETIMEDOUT && d.stopped && d.stop_at == 6000);
    CHECK(controller_output_step(c.sockets[0], &c.io, true, false, false, &paused, &probe_at, 1001) == 0 && paused);
    CHECK(deadline_step(&d, true, 7000, 1000, 0) == 0 && d.stop_at == 6000);
    d.stopped = false; d.stop_at = 0; d.shared = (struct shared){0};
    int childfd = (int)syscall(SYS_pidfd_open, c.pid, 0);
    CHECK(childfd >= 0 && pidfd_dead(childfd) == 0);
    d.runtime.app_fd = childfd;
    CHECK(kill(c.pid, SIGKILL) == 0);
    int status;
    CHECK(waitpid(c.pid, &status, 0) == c.pid && WIFSIGNALED(status) && WTERMSIG(status) == SIGKILL);
    active_pty_child = -1;
    CHECK(pidfd_dead(childfd) == 1);
    CHECK(deadline_step(&d, true, 1100, 1000, 0) == ETIMEDOUT && d.stopped && d.stop_at == 1100);
    CHECK(d.shared.stop_reason.reason == AJIU_STOP_APP_EXITED && !d.shared.stop_reason.signal_number &&
        !d.shared.stop_reason.error_number && !d.shared.stop_reason.sender_pid);
    CHECK(deadline_step(&d, true, 1200, 1000, 0) == ETIMEDOUT && d.stop_at == 1100);
    CHECK(close(childfd) == 0);
    close_deadline(&d);
    int control[2];
    CHECK(socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0, control) == 0);
    struct ajiu_launch_session session = { .phase = AJIU_PHASE_RUNNING, .launch_seen = 1, .go_seen = 1 };
    struct ajiu_frame_header header;
    unsigned char command[4];
    bool stopped = false;
    int64_t stop_at = 0;
    int error = 0;
    CHECK(ajiu_write_frame(control[1], AJIU_STOP, NULL, 0, FRAME_WAIT) == 0);
    CHECK(read_control(control[0], &session, true, &header, command, &stopped, 1500, &stop_at, &error, NULL));
    CHECK(header.type == AJIU_STOP && session.phase == AJIU_PHASE_STOPPING && !error);
    CHECK(shutdown(control[1], SHUT_WR) == 0);
    CHECK(!read_control(control[0], &session, true, &header, command, &stopped, 1600, &stop_at, &error, NULL));
    CHECK(stopped && stop_at == 1600 && !error);
    CHECK(now_ms() - start < 500);
    CHECK(close(control[0]) == 0 && close(control[1]) == 0);
    CHECK(fcntl(c.io.master, F_GETFD) >= 0);
    close_pty_case(&c);
}
#endif

int main(int argc, char **argv)
{
    CHECK(atexit(cleanup_pty_child) == 0);
    static const struct { const char *name; void (*run)(void); } tests[] = {
        { "running-timeouts", check_running_timeouts },
        { "exit-command-boundary", check_exit_command_boundary },
        { "exit-lease-boundary", check_exit_lease_boundary },
        { "stop-safety", check_stop_safety },
        { "removal-receipt-stops-runtime", check_removal_receipt_stops_runtime },
        { "live-input", check_live_input },
        { "late-input", check_late_input },
        { "invalid-input", check_invalid_input },
        { "eof-backlog", check_eof_backlog },
        { "stopped-backlog", check_stopped_backlog },
        { "pty-output-survives-stop", check_pty_output_survives_stop },
        { "pty-temporary-hangup", check_pty_temporary_hangup },
        { "pty-natural-exit-tail", check_pty_natural_exit_tail },
#ifndef AJIU_RUNTIME_BASELINE_TESTS
        { "pty-probe-interval", check_pty_probe_interval },
        { "pty-fresh-final-drain", check_pty_fresh_final_drain },
        { "late-resize-tail", check_late_resize_tail },
        { "resize-validation", check_resize_validation },
        { "late-failure", check_late_failure },
        { "pty-paused-cancellation", check_pty_paused_cancellation },
#endif
    };
    unsigned int cases = 0;
    CHECK(argc == 1 || argc == 2);
    for (size_t i = 0; i < sizeof(tests) / sizeof(*tests); ++i) {
        if (argc == 2 && strcmp(argv[1], tests[i].name)) continue;
        tests[i].run();
        ++cases;
    }
    CHECK(cases > 0);
    printf("Runtime supervision checks passed: %u across %u cases; production deadline/input/output/control decisions, synthetic liveness and real pipes/socketpairs/session PTYs; no production main, cgroup, namespace, mount or chroot execution.\n", checks, cases);
    return 0;
}
