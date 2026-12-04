#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

static int evidence_stdout = -1, evidence_stderr = -1;
#undef STDOUT_FILENO
#undef STDERR_FILENO
#define STDOUT_FILENO evidence_stdout
#define STDERR_FILENO evidence_stderr
#define main chroot_runtime_production_main_not_called
#include "runtime_helper.c"
#undef main
#undef STDOUT_FILENO
#undef STDERR_FILENO

#define CHECK(value) do { if (!(value)) { fprintf(stderr, "Native stop evidence check line %d: %s (errno=%d)\n", __LINE__, #value, errno); exit(1); } ++checks; } while (0)
static unsigned int checks, cases;

struct evidence_case { int output[2], errors[2]; bool usable; };

static void open_evidence(struct evidence_case *c)
{
    CHECK(pipe2(c->output, O_CLOEXEC | O_NONBLOCK) == 0);
    CHECK(pipe2(c->errors, O_CLOEXEC | O_NONBLOCK) == 0);
    evidence_stdout = c->output[1]; evidence_stderr = c->errors[1];
    c->usable = true;
}

static void close_evidence(struct evidence_case *c)
{
    for (size_t i = 0; i < 2; ++i) {
        if (c->output[i] >= 0) CHECK(close(c->output[i]) == 0);
        CHECK(close(c->errors[i]) == 0);
    }
    evidence_stdout = evidence_stderr = -1;
}

static void expect_reason(struct shared *shared, unsigned int reason, unsigned int sig, unsigned int error, unsigned int sender)
{
    CHECK(load(&shared->stop_state) == STOP_PUBLISHED);
    CHECK(shared->stop_reason.reason == reason && shared->stop_reason.signal_number == sig &&
        shared->stop_reason.error_number == error && shared->stop_reason.sender_pid == sender);
    CHECK(!load(&shared->unsafe) && !load(&shared->namespace_closed) && !load(&shared->enrolled));
}

static void expect_one_frame(struct shared *shared, struct evidence_case *c)
{
    errno = EACCES;
    emit_stop_reason(shared, &c->usable);
    CHECK(errno == EACCES && c->usable && load(&shared->stop_attempted) == 2);
    emit_stop_reason(shared, &c->usable);
    struct ajiu_frame_header header;
    unsigned char bytes[AJIU_STOP_REASON_BYTES];
    CHECK(ajiu_read_frame(c->output[0], &header, bytes, sizeof(bytes), 100) == 1);
    CHECK(header.type == AJIU_STOP_REASON && header.length == 16);
    struct ajiu_stop_reason actual;
    CHECK(ajiu_decode_stop_reason(bytes, sizeof(bytes), &actual) == 0);
    CHECK(!memcmp(&actual, &shared->stop_reason, sizeof(actual)));
    unsigned char extra;
    CHECK(read(c->output[0], &extra, 1) == -1 && errno == EAGAIN);
    CHECK(read(c->errors[0], &extra, 1) == -1 && errno == EAGAIN);
}

static void check_wire_bounds(void)
{
    struct ajiu_stop_reason reason = { 12, 15, 4095, INT_MAX }, decoded;
    unsigned char bytes[16], header_bytes[AJIU_HEADER_BYTES];
    const unsigned char expected[16] = { 0, 0, 0, 12, 0, 0, 0, 15, 0, 0, 15, 255, 127, 255, 255, 255 };
    CHECK(AJIU_STOP_REASON == 134 && AJIU_STOP_REASON_BYTES == 16);
    CHECK(ajiu_encode_stop_reason(bytes, &reason) == 0 && !memcmp(bytes, expected, sizeof(bytes)));
    CHECK(ajiu_decode_stop_reason(bytes, sizeof(bytes), &decoded) == 0 && !memcmp(&reason, &decoded, sizeof(reason)));
    struct ajiu_frame_header header;
    CHECK(ajiu_encode_header(header_bytes, AJIU_STOP_REASON, 16) == 0);
    CHECK(header_bytes[6] == 0 && header_bytes[7] == 134 && header_bytes[11] == 16);
    CHECK(ajiu_decode_header(header_bytes, sizeof(header_bytes), &header) == 0 && header.length == 16);
    for (size_t length = 0; length < 34; ++length) {
        if (length == 16) continue;
        decoded = (struct ajiu_stop_reason){ 99, 99, 99, 99 };
        CHECK(ajiu_decode_stop_reason(bytes, length, &decoded) == -1 && errno == EPROTO && decoded.reason == 99);
        CHECK(ajiu_encode_header(header_bytes, AJIU_STOP_REASON, (uint32_t)length) == -1 && errno == EPROTO);
        CHECK(ajiu_encode_header(header_bytes, AJIU_STOP_REASON, 16) == 0);
        header_bytes[11] = (unsigned char)length;
        CHECK(ajiu_decode_header(header_bytes, sizeof(header_bytes), &header) == -1 && errno == EPROTO);
    }
    const unsigned int signals[] = { 0, 1, 2, 15 };
    for (unsigned int code = 1; code <= 12; ++code) {
        for (size_t sig = 0; sig < sizeof(signals) / sizeof(*signals); ++sig) {
            reason = (struct ajiu_stop_reason){ code, signals[sig], 0, 0 };
            CHECK(ajiu_encode_stop_reason(bytes, &reason) == 0);
            CHECK(ajiu_decode_stop_reason(bytes, sizeof(bytes), &decoded) == 0 && !memcmp(&reason, &decoded, sizeof(reason)));
        }
    }
    const struct ajiu_stop_reason invalid[] = {
        { 0, 0, 0, 0 }, { 13, 0, 0, 0 }, { UINT32_MAX, 0, 0, 0 },
        { 1, 3, 0, 0 }, { 1, 9, 0, 0 }, { 1, UINT32_MAX, 0, 0 },
        { 1, 0, 4096, 0 }, { 1, 0, UINT32_MAX, 0 },
        { 1, 0, 0, UINT32_C(0x80000000) }, { 1, 0, 0, UINT32_MAX }
    };
    for (size_t i = 0; i < sizeof(invalid) / sizeof(*invalid); ++i) {
        CHECK(ajiu_encode_stop_reason(bytes, &invalid[i]) == -1 && errno == EPROTO);
        const uint32_t fields[] = { invalid[i].reason, invalid[i].signal_number, invalid[i].error_number, invalid[i].sender_pid };
        for (size_t field = 0; field < 4; ++field) {
            uint32_t value = fields[field];
            bytes[field * 4] = (unsigned char)(value >> 24); bytes[field * 4 + 1] = (unsigned char)(value >> 16);
            bytes[field * 4 + 2] = (unsigned char)(value >> 8); bytes[field * 4 + 3] = (unsigned char)value;
        }
        decoded = (struct ajiu_stop_reason){ 99, 99, 99, 99 };
        CHECK(ajiu_decode_stop_reason(bytes, sizeof(bytes), &decoded) == -1 && errno == EPROTO && decoded.reason == 99);
        int fds[2];
        CHECK(pipe2(fds, O_CLOEXEC | O_NONBLOCK) == 0);
        CHECK(ajiu_write_frame(fds[1], AJIU_STOP_REASON, bytes, 16, 100) == -1 && errno == EPROTO);
        unsigned char extra;
        CHECK(read(fds[0], &extra, 1) == -1 && errno == EAGAIN);
        CHECK(ajiu_encode_header(header_bytes, AJIU_STOP_REASON, 16) == 0);
        CHECK(write(fds[1], header_bytes, sizeof(header_bytes)) == (ssize_t)sizeof(header_bytes));
        CHECK(write(fds[1], bytes, sizeof(bytes)) == (ssize_t)sizeof(bytes));
        CHECK(ajiu_read_frame(fds[0], &header, bytes, sizeof(bytes), 100) == -1 && errno == EPROTO);
        CHECK(close(fds[0]) == 0 && close(fds[1]) == 0);
    }
    CHECK(ajiu_encode_stop_reason(NULL, &reason) == -1 && errno == EPROTO);
    CHECK(ajiu_encode_stop_reason(bytes, NULL) == -1 && errno == EPROTO);
    CHECK(ajiu_decode_stop_reason(NULL, 16, &decoded) == -1 && errno == EPROTO);
    CHECK(ajiu_decode_stop_reason(bytes, 16, NULL) == -1 && errno == EPROTO);
    ++cases;
}

static void check_wire_truncation(void)
{
    unsigned char wire[AJIU_HEADER_BYTES + 16];
    const struct ajiu_stop_reason reason = { AJIU_STOP_CONTROL_EOF, 0, 0, 0 };
    CHECK(ajiu_encode_header(wire, AJIU_STOP_REASON, 16) == 0);
    CHECK(ajiu_encode_stop_reason(wire + AJIU_HEADER_BYTES, &reason) == 0);
    for (size_t length = 1; length < sizeof(wire); ++length) {
        int fds[2];
        CHECK(pipe2(fds, O_CLOEXEC | O_NONBLOCK) == 0);
        CHECK(write(fds[1], wire, length) == (ssize_t)length && close(fds[1]) == 0);
        struct ajiu_frame_header header;
        unsigned char bytes[16];
        CHECK(ajiu_read_frame(fds[0], &header, bytes, sizeof(bytes), 100) == -1 && errno == EPROTO);
        CHECK(close(fds[0]) == 0);
    }
    int fds[2];
    CHECK(pipe2(fds, O_CLOEXEC | O_NONBLOCK) == 0);
    CHECK(write(fds[1], wire, sizeof(wire)) == (ssize_t)sizeof(wire));
    struct ajiu_frame_header header;
    unsigned char bytes[16];
    CHECK(ajiu_read_frame(fds[0], &header, bytes, 15, 100) == -1 && errno == EMSGSIZE);
    CHECK(close(fds[0]) == 0 && close(fds[1]) == 0);
    ++cases;
}

static void check_control_trigger(bool eof, bool running)
{
    int sockets[2];
    CHECK(socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0, sockets) == 0);
    struct shared shared = {0};
    struct ajiu_launch_session session = { .phase = running ? AJIU_PHASE_RUNNING : AJIU_PHASE_PREPARED,
        .launch_seen = 1, .go_seen = running ? 1U : 0U };
    if (eof) CHECK(shutdown(sockets[1], SHUT_WR) == 0);
    else CHECK(ajiu_write_frame(sockets[1], AJIU_STOP, NULL, 0, 100) == 0);
    struct ajiu_frame_header header;
    unsigned char command[4];
    bool stopped = false;
    int error = 0;
    int64_t stop_at = 0;
    errno = EACCES;
    CHECK(read_control(sockets[0], &session, true, &header, command, &stopped, 100, &stop_at, &error, &shared) == !eof);
    CHECK(!error && (eof ? stopped && stop_at == 100 : !stopped && !stop_at && session.phase == AJIU_PHASE_STOPPING));
    if (!eof) { stopped = true; stop_at = 100; }
    expect_reason(&shared, eof ? AJIU_STOP_CONTROL_EOF : AJIU_STOP_CONTROL_STOP, 0, 0, 0);
    struct evidence_case evidence;
    open_evidence(&evidence);
    expect_one_frame(&shared, &evidence);
    CHECK(stopped && stop_at == 100 && !error && !load(&shared.namespace_closed));
    close_evidence(&evidence);
    CHECK(close(sockets[0]) == 0 && close(sockets[1]) == 0);
    ++cases;
}

static void check_deadline_trigger(unsigned int code)
{
    int alive[2];
    CHECK(pipe2(alive, O_CLOEXEC | O_NONBLOCK) == 0);
    struct ajiu_launch launch = { .lease_ms = 5000, .command_timeout_ms = 2000 };
    struct shared shared = {0};
    struct runtime runtime = { .launch = &launch, .shared = &shared, .app_fd = alive[0] };
    interrupted = interrupted_signal = interrupted_sender = 0;
    bool stopped = false, ready = code != AJIU_STOP_STARTUP_TIMEOUT;
    int64_t stop_at = 0, now = 1200, lease = 1000, command = 0;
    int expected_error = ETIMEDOUT;
    if (code == AJIU_STOP_COMMAND_TIMEOUT) { now = 3000; command = 1000; }
    else if (code == AJIU_STOP_LEASE_EXPIRED) now = 6000;
    else if (code == AJIU_STOP_STARTUP_TIMEOUT) { now = 16000; lease = now; }
    else if (code == AJIU_STOP_APP_EXITED) CHECK(write(alive[1], "x", 1) == 1);
    else if (code == AJIU_STOP_HELPER_SIGNAL) { interrupted = 1; expected_error = ECANCELED; }
    if (code != AJIU_STOP_APP_EXITED && code != AJIU_STOP_HELPER_SIGNAL)
        CHECK(supervision_stop_reason(&runtime, ready, 1000, lease, command, now - 1, &stopped, &stop_at) == 0 && !stopped);
    CHECK(supervision_stop_reason(&runtime, ready, 1000, lease, command, now, &stopped, &stop_at) == expected_error);
    CHECK(stopped && stop_at == now);
    expect_reason(&shared, code, 0, code == AJIU_STOP_APP_EXITED || code == AJIU_STOP_HELPER_SIGNAL ? 0 : ETIMEDOUT, 0);
    struct ajiu_stop_reason first = shared.stop_reason;
    interrupted = 1;
    CHECK(supervision_stop_reason(&runtime, true, 1000, 0, 1000, now + 20000, &stopped, &stop_at) == ECANCELED);
    CHECK(stop_at == now && !memcmp(&first, &shared.stop_reason, sizeof(first)));
    interrupted = interrupted_signal = interrupted_sender = 0;
    struct evidence_case evidence;
    open_evidence(&evidence);
    expect_one_frame(&shared, &evidence);
    close_evidence(&evidence);
    CHECK(close(alive[0]) == 0 && close(alive[1]) == 0);
    ++cases;
}

static void check_real_signals(void)
{
    const int sigs[] = { SIGHUP, SIGINT, SIGTERM };
    for (size_t i = 0; i < sizeof(sigs) / sizeof(*sigs); ++i) {
        struct shared shared = {0};
        __atomic_store_n(&signal_shared, &shared, __ATOMIC_RELEASE);
        interrupted = interrupted_signal = interrupted_sender = 0;
        errno = EACCES;
        CHECK(kill(getpid(), sigs[i]) == 0 && errno == EACCES && interrupted);
        expect_reason(&shared, AJIU_STOP_HELPER_SIGNAL, (unsigned int)sigs[i], 0, (unsigned int)getpid());
        CHECK(kill(getpid(), sigs[(i + 1) % 3]) == 0);
        expect_reason(&shared, AJIU_STOP_HELPER_SIGNAL, (unsigned int)sigs[i], 0, (unsigned int)getpid());
        struct evidence_case evidence;
        open_evidence(&evidence);
        expect_one_frame(&shared, &evidence);
        close_evidence(&evidence);
        __atomic_store_n(&signal_shared, NULL, __ATOMIC_RELEASE);
        ++cases;
    }
    interrupted = interrupted_signal = interrupted_sender = 0;
    CHECK(kill(getpid(), SIGHUP) == 0 && interrupted && interrupted_signal == SIGHUP);
    struct shared shared = {0};
    __atomic_store_n(&signal_shared, &shared, __ATOMIC_RELEASE);
    observe_interruption(&shared);
    expect_reason(&shared, AJIU_STOP_HELPER_SIGNAL, SIGHUP, 0, (unsigned int)getpid());
    __atomic_store_n(&signal_shared, NULL, __ATOMIC_RELEASE);
    interrupted = interrupted_signal = interrupted_sender = 0;
    ++cases;
}

static void check_queued_signal_sender_unknown(void)
{
    const int sigs[] = { SIGHUP, SIGINT, SIGTERM };
    for (size_t i = 0; i < sizeof(sigs) / sizeof(*sigs); ++i) {
        struct shared shared = {0};
        __atomic_store_n(&signal_shared, &shared, __ATOMIC_RELEASE);
        interrupted = interrupted_signal = interrupted_sender = 0;
        siginfo_t info = { .si_signo = sigs[i], .si_code = SI_QUEUE };
        info.si_pid = INT_MAX;
        info.si_uid = getuid();
        errno = EACCES;
        CHECK(syscall(SYS_rt_sigqueueinfo, getpid(), sigs[i], &info) == 0 && errno == EACCES && interrupted);
        CHECK(interrupted_signal == sigs[i] && interrupted_sender == 0);
        expect_reason(&shared, AJIU_STOP_HELPER_SIGNAL, (unsigned int)sigs[i], 0, 0);
        struct evidence_case evidence;
        open_evidence(&evidence);
        expect_one_frame(&shared, &evidence);
        close_evidence(&evidence);
        __atomic_store_n(&signal_shared, NULL, __ATOMIC_RELEASE);
        ++cases;
    }
    interrupted = interrupted_signal = interrupted_sender = 0;
}

static void check_tkill_sender(void)
{
    struct shared shared = {0};
    __atomic_store_n(&signal_shared, &shared, __ATOMIC_RELEASE);
    interrupted = interrupted_signal = interrupted_sender = 0;
    errno = EACCES;
    CHECK(syscall(SYS_tgkill, getpid(), syscall(SYS_gettid), SIGINT) == 0 && errno == EACCES && interrupted);
    expect_reason(&shared, AJIU_STOP_HELPER_SIGNAL, SIGINT, 0, (unsigned int)getpid());
    __atomic_store_n(&signal_shared, NULL, __ATOMIC_RELEASE);
    interrupted = interrupted_signal = interrupted_sender = 0;
    ++cases;
}

static void check_no_invented_signal(void)
{
    struct shared shared = {0};
    observe_interruption(&shared);
    CHECK(load(&shared.stop_state) == STOP_UNOBSERVED);
    remember_stop(&shared, AJIU_STOP_CONTROL_STOP, 0, 0, 0);
    CHECK(kill(getpid(), SIGTERM) == 0);
    observe_interruption(&shared);
    expect_reason(&shared, AJIU_STOP_CONTROL_STOP, 0, 0, 0);
    interrupted = interrupted_signal = interrupted_sender = 0;
    ++cases;
}

static void check_input_output_channels(void)
{
    int sockets[2];
    CHECK(socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0, sockets) == 0);
    struct shared shared = {0};
    struct ajiu_launch_session session = { .phase = AJIU_PHASE_RUNNING, .launch_seen = 1, .go_seen = 1 };
    unsigned char *body = malloc(AJIU_MAX_FRAME_BYTES);
    CHECK(body != NULL);
    struct ajiu_frame_header header;
    CHECK(ajiu_write_frame(sockets[1], AJIU_STDIN_EOF, NULL, 0, 100) == 0);
    int input_error = 0;
    CHECK(read_input_command(&shared, sockets[0], &session, &header, body, 100, &input_error) == 0 && !input_error);
    CHECK(session.stdin_closed && load(&shared.stop_state) == STOP_UNOBSERVED);
    CHECK(shutdown(sockets[1], SHUT_WR) == 0);
    errno = EACCES;
    CHECK(read_input_command(&shared, sockets[0], &session, &header, body, 100, &input_error) == -1 &&
        input_error == EPIPE && errno == EACCES);
    expect_reason(&shared, AJIU_STOP_INPUT_CHANNEL_CLOSED, 0, EPIPE, 0);
    struct evidence_case evidence;
    open_evidence(&evidence);
    expect_one_frame(&shared, &evidence);
    close_evidence(&evidence);
    CHECK(close(sockets[0]) == 0 && close(sockets[1]) == 0);
    free(body);
    shared = (struct shared){0};
    open_evidence(&evidence);
    CHECK(close(evidence.output[0]) == 0);
    evidence.output[0] = -1;
    CHECK(supervised_output_frame(&shared, &evidence.usable, AJIU_STDOUT, (const unsigned char *)"x", 1) == -1 && errno == EPIPE);
    expect_reason(&shared, AJIU_STOP_OUTPUT_CHANNEL_CLOSED, 0, EPIPE, 0);
    errno = EACCES;
    emit_stop_reason(&shared, &evidence.usable);
    CHECK(errno == EACCES && !evidence.usable && load(&shared.stop_attempted) == 3);
    unsigned char message[192];
    ssize_t got = read(evidence.errors[0], message, sizeof(message));
    const char expected[] = "ajiu_runtime: stop_reason=10;signal=0;errno=32;senderPid=0;delivery=not_delivered\n";
    CHECK(got == (ssize_t)(sizeof(expected) - 1) && !memcmp(message, expected, sizeof(expected) - 1));
    emit_stop_reason(&shared, &evidence.usable);
    CHECK(read(evidence.errors[0], message, sizeof(message)) == -1 && errno == EAGAIN);
    close_evidence(&evidence);
    ++cases;
}

static void check_failed_attempt_not_retried(void)
{
    struct shared shared = {0};
    remember_stop(&shared, AJIU_STOP_LEASE_EXPIRED, 0, ETIMEDOUT, 0);
    struct evidence_case evidence;
    open_evidence(&evidence);
    CHECK(fcntl(evidence.output[1], F_SETPIPE_SZ, 4096) == 4096);
    unsigned char filler[4096] = {0};
    CHECK(write(evidence.output[1], filler, sizeof(filler)) == (ssize_t)sizeof(filler));
    errno = EACCES;
    emit_stop_reason(&shared, &evidence.usable);
    CHECK(errno == EACCES && !evidence.usable && load(&shared.stop_attempted) == 3);
    CHECK(read(evidence.output[0], filler, sizeof(filler)) == (ssize_t)sizeof(filler));
    evidence.usable = true;
    emit_stop_reason(&shared, &evidence.usable);
    CHECK(read(evidence.output[0], filler, sizeof(filler)) == -1 && errno == EAGAIN);
    ssize_t got = read(evidence.errors[0], filler, sizeof(filler));
    const char expected[] = "ajiu_runtime: stop_reason=3;signal=0;errno=110;senderPid=0;delivery=not_delivered\n";
    CHECK(got == (ssize_t)(sizeof(expected) - 1) && !memcmp(filler, expected, sizeof(expected) - 1));
    CHECK(read(evidence.errors[0], filler, sizeof(filler)) == -1 && errno == EAGAIN);
    close_evidence(&evidence);
    ++cases;
}

static void check_real_app_exit(void)
{
    int gate[2];
    CHECK(pipe2(gate, O_CLOEXEC) == 0);
    pid_t child = fork();
    CHECK(child >= 0);
    if (!child) {
        (void)alarm(3);
        unsigned char byte;
        _exit(read(gate[0], &byte, 1) == 1 ? 0 : 1);
    }
    int app = (int)syscall(SYS_pidfd_open, child, 0);
    CHECK(app >= 0 && pidfd_dead(app) == 0);
    CHECK(write(gate[1], "x", 1) == 1);
    int status;
    CHECK(waitpid(child, &status, 0) == child && WIFEXITED(status) && !WEXITSTATUS(status));
    struct shared shared = {0};
    struct ajiu_launch launch = { .lease_ms = 5000 };
    struct runtime runtime = { .shared = &shared, .launch = &launch, .app_fd = app };
    bool stopped = false;
    int64_t stop_at = 0;
    CHECK(supervision_stop_reason(&runtime, true, 1000, 1000, 0, 1200, &stopped, &stop_at) == ETIMEDOUT);
    CHECK(stopped && stop_at == 1200);
    expect_reason(&shared, AJIU_STOP_APP_EXITED, 0, 0, 0);
    CHECK(close(app) == 0 && close(gate[0]) == 0 && close(gate[1]) == 0);
    ++cases;
}

static void check_cleanup_retry_proofs(void)
{
    struct shared shared = { .unsafe = 1, .enrolled = 1, .dropped = 1, .executing = 1, .first_error = 123 };
    struct runtime runtime = { .shared = &shared };
    remember_stop(&shared, AJIU_STOP_CONTROL_STOP, 0, 0, 0);
    CHECK(remove_resources(&runtime) == -1 && errno == ESTALE);
    struct evidence_case evidence;
    open_evidence(&evidence);
    expect_one_frame(&shared, &evidence);
    CHECK(remove_resources(&runtime) == -1 && errno == ESTALE);
    CHECK(load(&shared.unsafe) == 1 && load(&shared.enrolled) == 1 && load(&shared.dropped) == 1 &&
        load(&shared.executing) == 1 && load(&shared.first_error) == 123 && !load(&shared.namespace_closed));
    CHECK(!runtime.view_made && !runtime.group_made && !runtime.registry.count);
    store(&shared.unsafe, 0);
    CHECK(remove_resources(&runtime) == 0);
    emit_stop_reason(&shared, &evidence.usable);
    unsigned char byte;
    CHECK(read(evidence.output[0], &byte, 1) == -1 && errno == EAGAIN);
    CHECK(load(&shared.stop_attempted) == 2 && shared.stop_reason.reason == AJIU_STOP_CONTROL_STOP);
    close_evidence(&evidence);
    ++cases;
}

static void check_first_reason_freeze(void)
{
    struct shared shared = {0};
    remember_stop(&shared, AJIU_STOP_CONTROL_EOF, 0, 0, 0);
    const struct ajiu_stop_reason first = shared.stop_reason;
    for (unsigned int code = 1; code <= 12; ++code) remember_stop(&shared, code, 15, EIO, 1234);
    observe_task_exit(&shared);
    CHECK(!memcmp(&first, &shared.stop_reason, sizeof(first)) && load(&shared.stop_state) == STOP_PUBLISHED);
    struct evidence_case evidence;
    open_evidence(&evidence);
    expect_one_frame(&shared, &evidence);
    remember_stop(&shared, AJIU_STOP_HELPER_SIGNAL, SIGHUP, 0, 2345);
    emit_stop_reason(&shared, &evidence.usable);
    unsigned char byte;
    CHECK(read(evidence.output[0], &byte, 1) == -1 && errno == EAGAIN);
    close_evidence(&evidence);
    ++cases;
}

static void check_normal_exit_no_stop(void)
{
    struct shared shared = {0};
    observe_task_exit(&shared);
    CHECK(load(&shared.stop_state) == STOP_TASK_EXITED);
    remember_stop(&shared, AJIU_STOP_LEASE_EXPIRED, 0, ETIMEDOUT, 0);
    remember_stop(&shared, AJIU_STOP_CONTROL_STOP, 0, 0, 0);
    struct evidence_case evidence;
    open_evidence(&evidence);
    emit_stop_reason(&shared, &evidence.usable);
    const unsigned char exit_body[8] = {0}, cleanup = 0;
    CHECK(output_frame(&evidence.usable, AJIU_EXIT, exit_body, sizeof(exit_body)) == 0);
    CHECK(output_frame(&evidence.usable, AJIU_CLEANUP, &cleanup, 1) == 0);
    struct ajiu_frame_header header;
    unsigned char body[16];
    CHECK(ajiu_read_frame(evidence.output[0], &header, body, sizeof(body), 100) == 1 && header.type == AJIU_EXIT);
    CHECK(ajiu_read_frame(evidence.output[0], &header, body, sizeof(body), 100) == 1 && header.type == AJIU_CLEANUP && body[0] == 0);
    CHECK(!load(&shared.stop_attempted) && !load(&shared.namespace_closed));
    CHECK(read(evidence.output[0], body, 1) == -1 && errno == EAGAIN);
    close_evidence(&evidence);
    ++cases;
}

static void check_internal_observation(void)
{
    int sockets[2];
    CHECK(socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC | SOCK_NONBLOCK, 0, sockets) == 0);
    struct shared shared = {0};
    remember_stop(&shared, AJIU_STOP_HELPER_SIGNAL, SIGTERM, 0, 1234);
    bool notified = false;
    errno = EACCES;
    notify_stop_reason(&shared, sockets[0], &notified);
    CHECK(notified && errno == EACCES && !load(&shared.stop_attempted));
    notify_stop_reason(&shared, sockets[0], &notified);
    struct packet packet;
    CHECK(receive_packet(sockets[1], &packet) == 1 && packet.type == AJIU_STOP_REASON && packet.length == 16);
    struct ajiu_stop_reason decoded;
    CHECK(ajiu_decode_stop_reason(packet.body, packet.length, &decoded) == 0 && decoded.reason == AJIU_STOP_HELPER_SIGNAL);
    CHECK(receive_packet(sockets[1], &packet) == 0);
    CHECK(!load(&shared.namespace_closed) && !load(&shared.executing) && !load(&shared.unsafe));
    CHECK(close(sockets[0]) == 0 && close(sockets[1]) == 0);
    ++cases;
}

static void check_controller_loss(void)
{
    int sockets[2];
    CHECK(socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC | SOCK_NONBLOCK, 0, sockets) == 0);
    struct shared shared = {0};
    struct packet packet;
    CHECK(receive_controller_packet(&shared, sockets[0], &packet, false) == 0 && load(&shared.stop_state) == STOP_UNOBSERVED);
    CHECK(close(sockets[1]) == 0);
    CHECK(receive_controller_packet(&shared, sockets[0], &packet, false) == -1 && errno == EPIPE);
    expect_reason(&shared, AJIU_STOP_CONTROLLER_LOST, 0, EPIPE, 0);
    CHECK(close(sockets[0]) == 0);
    CHECK(socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC | SOCK_NONBLOCK, 0, sockets) == 0);
    shared = (struct shared){0};
    CHECK(close(sockets[1]) == 0);
    CHECK(receive_controller_packet(&shared, sockets[0], &packet, true) == -1 && errno == EPIPE);
    CHECK(load(&shared.stop_state) == STOP_UNOBSERVED);
    CHECK(close(sockets[0]) == 0);
    ++cases;
}

static void check_supervision_failure_observation(void)
{
    int sockets[2];
    CHECK(socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC | SOCK_NONBLOCK, 0, sockets) == 0);
    struct shared shared = {0};
    bool reported = false, stopped = false;
    int64_t stop_at = 0;
    controller_failure(sockets[0], EACCES, &reported, &stopped, &stop_at, 1200, &shared);
    CHECK(reported && stopped && stop_at == 1200);
    expect_reason(&shared, AJIU_STOP_SUPERVISION_ERROR, 0, EACCES, 0);
    struct packet packet;
    CHECK(receive_packet(sockets[1], &packet) == 1 && packet.type == MSG_FAILURE && packet.length == 4);
    uint32_t error;
    memcpy(&error, packet.body, sizeof(error));
    CHECK(error == EACCES);
    controller_failure(sockets[0], EIO, &reported, &stopped, &stop_at, 1400, &shared);
    CHECK(receive_packet(sockets[1], &packet) == 0 && stop_at == 1200 && shared.stop_reason.error_number == EACCES);
    CHECK(close(sockets[0]) == 0 && close(sockets[1]) == 0);
    ++cases;
}

static void check_observation_is_not_control(void)
{
    struct ajiu_stop_reason reason = { AJIU_STOP_CONTROL_STOP, 0, 0, 0 };
    unsigned char body[16];
    CHECK(ajiu_encode_stop_reason(body, &reason) == 0);
    struct ajiu_frame_header header = { AJIU_STOP_REASON, 16 };
    for (enum ajiu_protocol_phase phase = AJIU_PHASE_INITIAL; phase <= AJIU_PHASE_CLOSED; ++phase)
        CHECK(ajiu_validate_input(phase, &header, body) == -1 && errno == EPROTO);
    struct shared shared = {0};
    struct evidence_case evidence;
    open_evidence(&evidence);
    store(&shared.stop_state, STOP_CLAIMED);
    emit_stop_reason(&shared, &evidence.usable);
    CHECK(!load(&shared.stop_attempted));
    unsigned char byte;
    CHECK(read(evidence.output[0], &byte, 1) == -1 && errno == EAGAIN);
    store(&shared.stop_state, STOP_UNOBSERVED);
    remember_stop(&shared, AJIU_STOP_CONTROL_STOP, 0, 0, 0);
    CHECK(!load(&shared.executing) && !load(&shared.namespace_closed) && !load(&shared.unsafe));
    expect_one_frame(&shared, &evidence);
    CHECK(!load(&shared.executing) && !load(&shared.namespace_closed) && !load(&shared.unsafe));
    close_evidence(&evidence);
    ++cases;
}

static void check_supervisor_reap_order(bool bootstrap_first, bool natural_exit, bool prior_cause)
{
    struct shared shared = {0};
    if (natural_exit) observe_task_exit(&shared); /* The existing validated MSG_EXITED path. */
    if (prior_cause) remember_stop(&shared, AJIU_STOP_CONTROL_STOP, 0, 0, 0);
    const pid_t controller_pid = 11, bootstrap_pid = 22;
    const pid_t reaped[2] = { bootstrap_first ? bootstrap_pid : controller_pid,
        bootstrap_first ? controller_pid : bootstrap_pid };
    bool controller_exited = false, bootstrap_reaped = false;
    for (size_t i = 0; i < 2; ++i) {
        if (reaped[i] == controller_pid) controller_exited = true;
        else bootstrap_reaped = true;
        CHECK(load(&shared.stop_state) == (natural_exit ? STOP_TASK_EXITED : prior_cause ? STOP_PUBLISHED : STOP_UNOBSERVED));
    }
    observe_supervisor_reap(&shared, controller_exited, bootstrap_reaped, false);
    struct evidence_case evidence;
    open_evidence(&evidence);
    if (natural_exit) {
        CHECK(load(&shared.stop_state) == STOP_TASK_EXITED);
        emit_stop_reason(&shared, &evidence.usable);
        unsigned char byte;
        CHECK(read(evidence.output[0], &byte, 1) == -1 && errno == EAGAIN && !load(&shared.stop_attempted));
    } else {
        expect_reason(&shared, prior_cause ? AJIU_STOP_CONTROL_STOP : AJIU_STOP_CONTROLLER_LOST, 0, 0, 0);
        expect_one_frame(&shared, &evidence);
        observe_supervisor_reap(&shared, true, true, false);
        CHECK(shared.stop_reason.reason == (prior_cause ? AJIU_STOP_CONTROL_STOP : AJIU_STOP_CONTROLLER_LOST));
    }
    CHECK(!load(&shared.namespace_closed) && !load(&shared.unsafe) && !load(&shared.first_error));
    close_evidence(&evidence);
    ++cases;
}

static void check_supervisor_reap_quiet(void)
{
    struct shared shared = {0};
    observe_supervisor_reap(&shared, false, false, false);
    CHECK(load(&shared.stop_state) == STOP_UNOBSERVED);
    observe_supervisor_reap(&shared, true, true, true);
    CHECK(load(&shared.stop_state) == STOP_TASK_EXITED && !load(&shared.stop_attempted));
    observe_supervisor_reap(&shared, true, true, false);
    CHECK(load(&shared.stop_state) == STOP_TASK_EXITED && !load(&shared.unsafe) && !load(&shared.namespace_closed));
    ++cases;
}

static void check_concurrent_claim(void)
{
    struct shared *shared = mmap(NULL, sizeof(*shared), PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
    CHECK(shared != MAP_FAILED);
    int gate[2];
    CHECK(pipe2(gate, O_CLOEXEC) == 0);
    pid_t children[8];
    for (size_t i = 0; i < 8; ++i) {
        children[i] = fork();
        CHECK(children[i] >= 0);
        if (!children[i]) {
            (void)alarm(3);
            unsigned char byte;
            if (read(gate[0], &byte, 1) != 1) _exit(1);
            remember_stop(shared, (unsigned int)i + 1, 0, (int)i, 0);
            _exit(0);
        }
    }
    CHECK(write(gate[1], "12345678", 8) == 8);
    for (size_t i = 0; i < 8; ++i) {
        int status;
        CHECK(waitpid(children[i], &status, 0) == children[i] && WIFEXITED(status) && WEXITSTATUS(status) == 0);
    }
    CHECK(load(&shared->stop_state) == STOP_PUBLISHED && shared->stop_reason.reason >= 1 && shared->stop_reason.reason <= 8);
    CHECK(shared->stop_reason.reason == shared->stop_reason.error_number + 1 && !shared->stop_reason.sender_pid && !shared->stop_reason.signal_number);
    struct ajiu_stop_reason first = shared->stop_reason;
    struct evidence_case evidence;
    open_evidence(&evidence);
    expect_one_frame(shared, &evidence);
    for (size_t i = 0; i < 8; ++i) remember_stop(shared, 12, 15, EIO, 5678);
    CHECK(!memcmp(&first, &shared->stop_reason, sizeof(first)));
    close_evidence(&evidence);
    CHECK(close(gate[0]) == 0 && close(gate[1]) == 0 && munmap(shared, sizeof(*shared)) == 0);
    ++cases;
}

int main(void)
{
    CHECK(signals(false) == 0);
    check_wire_bounds();
    check_wire_truncation();
    check_control_trigger(false, false);
    check_control_trigger(false, true);
    check_control_trigger(true, false);
    check_control_trigger(true, true);
    check_deadline_trigger(AJIU_STOP_LEASE_EXPIRED);
    check_deadline_trigger(AJIU_STOP_APP_EXITED);
    check_deadline_trigger(AJIU_STOP_HELPER_SIGNAL);
    check_deadline_trigger(AJIU_STOP_COMMAND_TIMEOUT);
    check_deadline_trigger(AJIU_STOP_STARTUP_TIMEOUT);
    check_real_signals();
    check_queued_signal_sender_unknown();
    check_tkill_sender();
    check_no_invented_signal();
    check_input_output_channels();
    check_failed_attempt_not_retried();
    check_real_app_exit();
    check_cleanup_retry_proofs();
    check_first_reason_freeze();
    check_normal_exit_no_stop();
    check_internal_observation();
    check_controller_loss();
    check_supervision_failure_observation();
    check_observation_is_not_control();
    for (unsigned int order = 0; order < 2; ++order) {
        check_supervisor_reap_order(order != 0, false, false);
        check_supervisor_reap_order(order != 0, true, false);
        check_supervisor_reap_order(order != 0, false, true);
    }
    check_supervisor_reap_quiet();
    check_concurrent_claim();
    printf("Runtime stop evidence checks passed: %u across %u cases; protocol bounds, actual self-signals, first-claim races and bounded pipe/socket fixtures only; no production main, chroot, cgroup, namespace, mount or device operations.\n", checks, cases);
    return 0;
}
