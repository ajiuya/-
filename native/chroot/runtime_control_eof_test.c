#define main chroot_runtime_production_main_not_called
#include "runtime_helper.c"
#undef main

#define CHECK(value) do { if (!(value)) { fprintf(stderr, "Native control EOF check line %d: %s (errno=%d)\n", __LINE__, #value, errno); exit(1); } ++checks; } while (0)
static unsigned int checks, cases;

struct control_case {
    int sockets[2];
    struct ajiu_launch_session session;
    struct ajiu_frame_header header;
    unsigned char command[4];
    struct shared shared;
    bool stopped;
    int64_t stop_at;
    int error;
};

static void open_control(struct control_case *c, bool running)
{
    *c = (struct control_case){ .session = { .phase = running ? AJIU_PHASE_RUNNING : AJIU_PHASE_PREPARED,
        .launch_seen = 1, .go_seen = running ? 1 : 0 }, .stop_at = -1 };
    CHECK(socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0, c->sockets) == 0);
    for (size_t i = 0; i < 2; ++i) {
        CHECK((fcntl(c->sockets[i], F_GETFL) & O_NONBLOCK) != 0);
        CHECK((fcntl(c->sockets[i], F_GETFD) & FD_CLOEXEC) != 0);
    }
}

static void close_control(struct control_case *c)
{
    if (c->sockets[0] >= 0) CHECK(close(c->sockets[0]) == 0);
    CHECK(close(c->sockets[1]) == 0);
    ++cases;
}

static void accept_control(struct control_case *c, bool ready, uint16_t type,
                           const unsigned char *body, uint32_t length, enum ajiu_protocol_phase phase)
{
    int saved_error = c->error;
    unsigned int go_seen = c->session.go_seen;
    CHECK(ajiu_write_frame(c->sockets[1], type, body, length, FRAME_WAIT) == 0);
    errno = 0;
    CHECK(read_control(c->sockets[0], &c->session, ready, &c->header, c->command,
        &c->stopped, 101, &c->stop_at, &c->error, &c->shared));
    CHECK(c->header.type == type && c->header.length == length);
    CHECK(!length || !memcmp(c->command, body, length));
    CHECK(!c->stopped && c->stop_at == -1 && c->error == saved_error);
    CHECK(c->session.phase == phase && c->session.launch_seen == 1 && !c->session.stdin_closed);
    CHECK(c->session.go_seen == (type == AJIU_GO ? 1 : go_seen));
    CHECK(load(&c->shared.stop_state) == (type == AJIU_STOP ? STOP_PUBLISHED : STOP_UNOBSERVED));
    if (type == AJIU_STOP) CHECK(c->shared.stop_reason.reason == AJIU_STOP_CONTROL_STOP &&
        !c->shared.stop_reason.signal_number && !c->shared.stop_reason.error_number && !c->shared.stop_reason.sender_pid);
}

static void check_boundary_eof(unsigned int state, bool framed, int stale_errno, int saved_error)
{
    struct control_case c;
    open_control(&c, false);
    bool ready = state != 0;
    if (state == 2) accept_control(&c, true, AJIU_GO, NULL, 0, AJIU_PHASE_RUNNING);
    if (framed) accept_control(&c, ready, AJIU_HEARTBEAT, NULL, 0, c.session.phase);
    CHECK(shutdown(c.sockets[1], SHUT_WR) == 0);
    struct ajiu_launch_session before = c.session;
    c.error = saved_error;
    c.header = (struct ajiu_frame_header){ .type = AJIU_GO };
    errno = stale_errno;
    CHECK(!read_control(c.sockets[0], &c.session, ready, &c.header, c.command,
        &c.stopped, 102, &c.stop_at, &c.error, &c.shared));
    CHECK(c.stopped && c.stop_at == 102);
    CHECK(c.error == saved_error);
    CHECK(load(&c.shared.stop_state) == STOP_PUBLISHED && c.shared.stop_reason.reason == AJIU_STOP_CONTROL_EOF);
    CHECK(!c.shared.stop_reason.signal_number && !c.shared.stop_reason.error_number && !c.shared.stop_reason.sender_pid);
    CHECK(!load(&c.shared.stop_attempted) && !load(&c.shared.unsafe));
    CHECK(c.session.phase == before.phase && c.session.go_seen == before.go_seen);
    CHECK(c.session.launch_seen == before.launch_seen && c.session.stdin_closed == before.stdin_closed);
    unsigned char byte;
    CHECK(recv(c.sockets[1], &byte, 1, MSG_DONTWAIT) == 0);
    CHECK(send(c.sockets[0], "x", 1, MSG_NOSIGNAL) == -1 && errno == EPIPE);
    close_control(&c);
}

static void reject_control(struct control_case *c, bool ready, int expected_error,
                           enum ajiu_protocol_phase phase)
{
    unsigned int go_seen = c->session.go_seen;
    CHECK(!read_control(c->sockets[0], &c->session, ready, &c->header, c->command,
        &c->stopped, 103, &c->stop_at, &c->error, &c->shared));
    CHECK(c->stopped && c->stop_at == 103);
    CHECK(c->error == expected_error && c->error != 0);
    CHECK(c->shared.stop_reason.reason == AJIU_STOP_SUPERVISION_ERROR &&
        c->shared.stop_reason.error_number == (uint32_t)expected_error);
    CHECK(c->session.phase == phase && c->session.go_seen == go_seen && !c->session.stdin_closed);
    if (c->sockets[0] >= 0)
        CHECK(send(c->sockets[0], "x", 1, MSG_NOSIGNAL) == -1 && errno == EPIPE);
}

static void check_bad_wire(const unsigned char *wire, size_t length, bool running, int stale_errno, int expected_error)
{
    struct control_case c;
    open_control(&c, running);
    CHECK(send(c.sockets[1], wire, length, MSG_NOSIGNAL) == (ssize_t)length);
    CHECK(shutdown(c.sockets[1], SHUT_WR) == 0);
    errno = stale_errno;
    reject_control(&c, true, expected_error, c.session.phase);
    close_control(&c);
}

static void check_invalid_frame(uint16_t type, const unsigned char *body, uint32_t length,
                                bool running, bool ready, enum ajiu_protocol_phase phase)
{
    struct control_case c;
    open_control(&c, running);
    CHECK(ajiu_write_frame(c.sockets[1], type, body, length, FRAME_WAIT) == 0);
    CHECK(shutdown(c.sockets[1], SHUT_WR) == 0);
    errno = 0;
    reject_control(&c, ready, EPROTO, phase);
    close_control(&c);
}

static void check_truncated_and_malformed(void)
{
    unsigned char wire[AJIU_HEADER_BYTES + 4];
    CHECK(ajiu_encode_header(wire, AJIU_RESIZE, 4) == 0);
    memcpy(wire + AJIU_HEADER_BYTES, "\0\120\0\30", 4);
    for (unsigned int running = 0; running < 2; ++running) {
        for (size_t length = 1; length < AJIU_HEADER_BYTES; ++length)
            check_bad_wire(wire, length, running != 0, EPIPE, EPROTO);
        for (size_t body = 0; body < 4; ++body)
            check_bad_wire(wire, AJIU_HEADER_BYTES + body, running != 0, EPIPE, EPROTO);
    }
    CHECK(ajiu_encode_header(wire, AJIU_GO, 0) == 0);
    wire[0] = 'X';
    check_bad_wire(wire, AJIU_HEADER_BYTES, false, EPIPE, EPROTO);
    CHECK(ajiu_encode_header(wire, AJIU_GO, 0) == 0);
    wire[5] = 2;
    check_bad_wire(wire, AJIU_HEADER_BYTES, false, EPIPE, EPROTO);
    CHECK(ajiu_encode_header(wire, AJIU_GO, 0) == 0);
    wire[7] = 99;
    check_bad_wire(wire, AJIU_HEADER_BYTES, false, EPIPE, EPROTO);
    CHECK(ajiu_encode_header(wire, AJIU_GO, 0) == 0);
    wire[11] = 1;
    check_bad_wire(wire, AJIU_HEADER_BYTES, false, EPIPE, EPROTO);
    CHECK(ajiu_encode_header(wire, AJIU_READY, 32) == 0);
    check_bad_wire(wire, AJIU_HEADER_BYTES, false, EPIPE, EMSGSIZE);
}

static void check_frame_order_and_values(void)
{
    static const unsigned char resize[4] = { 0, 80, 0, 24 };
    static const unsigned char invalid_resize[][4] = {
        { 0, 0, 0, 24 }, { 0, 80, 0, 0 }, { 16, 1, 0, 24 }, { 0, 80, 16, 1 }
    };
    check_invalid_frame(AJIU_STDIN, (const unsigned char *)"x", 1, true, true, AJIU_PHASE_RUNNING);
    check_invalid_frame(AJIU_STDIN_EOF, NULL, 0, true, true, AJIU_PHASE_RUNNING);
    check_invalid_frame(AJIU_LAUNCH, (const unsigned char *)"x", 1, false, true, AJIU_PHASE_PREPARED);
    check_invalid_frame(AJIU_STDOUT, (const unsigned char *)"x", 1, true, true, AJIU_PHASE_RUNNING);
    check_invalid_frame(AJIU_STDERR, (const unsigned char *)"x", 1, true, true, AJIU_PHASE_RUNNING);
    check_invalid_frame(AJIU_ERROR, (const unsigned char *)"x", 1, true, true, AJIU_PHASE_RUNNING);
    check_invalid_frame(AJIU_GO, NULL, 0, true, true, AJIU_PHASE_CLOSED);
    check_invalid_frame(AJIU_GO, NULL, 0, false, false, AJIU_PHASE_PREPARED);
    check_invalid_frame(AJIU_RESIZE, resize, sizeof(resize), false, true, AJIU_PHASE_CLOSED);
    unsigned char sig = SIGTERM;
    check_invalid_frame(AJIU_SIGNAL, &sig, 1, false, true, AJIU_PHASE_CLOSED);
    for (size_t i = 0; i < sizeof(invalid_resize) / sizeof(*invalid_resize); ++i)
        check_invalid_frame(AJIU_RESIZE, invalid_resize[i], 4, true, true, AJIU_PHASE_CLOSED);
    static const unsigned char invalid_signals[] = { 0, SIGKILL, 255 };
    for (size_t i = 0; i < sizeof(invalid_signals); ++i)
        check_invalid_frame(AJIU_SIGNAL, invalid_signals + i, 1, true, true, AJIU_PHASE_CLOSED);
    struct control_case c;
    open_control(&c, false);
    c.session.phase = AJIU_PHASE_INITIAL;
    c.session.launch_seen = 0;
    CHECK(ajiu_write_frame(c.sockets[1], AJIU_GO, NULL, 0, FRAME_WAIT) == 0);
    errno = 0;
    reject_control(&c, true, EPROTO, AJIU_PHASE_CLOSED);
    close_control(&c);
}

static void check_valid_frames(void)
{
    struct control_case c;
    open_control(&c, false);
    accept_control(&c, false, AJIU_HEARTBEAT, NULL, 0, AJIU_PHASE_PREPARED);
    accept_control(&c, true, AJIU_GO, NULL, 0, AJIU_PHASE_RUNNING);
    accept_control(&c, true, AJIU_HEARTBEAT, NULL, 0, AJIU_PHASE_RUNNING);
    static const unsigned char resizes[][4] = { { 0, 80, 0, 24 }, { 0, 1, 0, 1 }, { 16, 0, 16, 0 } };
    for (size_t i = 0; i < sizeof(resizes) / sizeof(*resizes); ++i)
        accept_control(&c, true, AJIU_RESIZE, resizes[i], 4, AJIU_PHASE_RUNNING);
    static const unsigned char sigs[] = { SIGHUP, SIGINT, SIGTERM };
    for (size_t i = 0; i < sizeof(sigs); ++i)
        accept_control(&c, true, AJIU_SIGNAL, sigs + i, 1, AJIU_PHASE_RUNNING);
    accept_control(&c, true, AJIU_STOP, NULL, 0, AJIU_PHASE_STOPPING);
    close_control(&c);
    open_control(&c, false);
    accept_control(&c, false, AJIU_STOP, NULL, 0, AJIU_PHASE_STOPPING);
    close_control(&c);
}

static void check_read_failures(void)
{
    unsigned char wire[AJIU_HEADER_BYTES + 4];
    CHECK(ajiu_encode_header(wire, AJIU_RESIZE, 4) == 0);
    memcpy(wire + AJIU_HEADER_BYTES, "\0\120\0\30", 4);
    static const size_t lengths[] = { 0, 3, AJIU_HEADER_BYTES + 2 };
    for (size_t i = 0; i < sizeof(lengths) / sizeof(*lengths); ++i) {
        struct control_case c;
        open_control(&c, false);
        if (lengths[i]) CHECK(send(c.sockets[1], wire, lengths[i], MSG_NOSIGNAL) == (ssize_t)lengths[i]);
        errno = EPIPE;
        reject_control(&c, true, ETIMEDOUT, AJIU_PHASE_PREPARED);
        close_control(&c);
    }
    struct control_case c;
    open_control(&c, false);
    CHECK(close(c.sockets[0]) == 0);
    c.sockets[0] = -1;
    errno = 0;
    reject_control(&c, true, EBADF, AJIU_PHASE_PREPARED);
    close_control(&c);
}

static void check_unrelated_epipe(void)
{
    bool usable = false;
    errno = 0;
    CHECK(output_frame(&usable, AJIU_STDOUT, NULL, 0) == -1 && errno == EPIPE && !usable);
    int sockets[2];
    CHECK(socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC | SOCK_NONBLOCK, 0, sockets) == 0);
    CHECK(close(sockets[1]) == 0);
    struct packet packet;
    errno = 0;
    CHECK(receive_packet(sockets[0], &packet) == -1 && errno == EPIPE);
    errno = 0;
    CHECK(send_packet(sockets[0], AJIU_HEARTBEAT, NULL, 0, FRAME_WAIT) == -1 && errno == EPIPE);
    CHECK(close(sockets[0]) == 0);
    ++cases;
}

static void review_socket(int s[2], struct ucred *peer)
{
    CHECK(socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0, s) == 0);
    socklen_t n = sizeof(*peer); int on = 1;
    CHECK(getsockopt(s[0], SOL_SOCKET, SO_PEERCRED, peer, &n) == 0 && n == sizeof(*peer));
    CHECK(setsockopt(s[0], SOL_SOCKET, SO_PASSCRED, &on, sizeof(on)) == 0);
}

static void send_fds(int socket, const char *marker, size_t len, const int *fds, size_t count)
{
    union { struct cmsghdr align; unsigned char data[CMSG_SPACE(sizeof(int) * 16)]; } anc = {0};
    CHECK(count <= 16);
    struct iovec iov = { (void *)marker, len };
    struct msghdr m = { .msg_iov = &iov, .msg_iovlen = 1 };
    if (count) {
        m.msg_control = anc.data; m.msg_controllen = CMSG_SPACE(count * sizeof(int));
        struct cmsghdr *c = CMSG_FIRSTHDR(&m);
        c->cmsg_level = SOL_SOCKET; c->cmsg_type = SCM_RIGHTS; c->cmsg_len = CMSG_LEN(count * sizeof(int));
        memcpy(CMSG_DATA(c), fds, count * sizeof(int));
    }
    CHECK(sendmsg(socket, &m, MSG_NOSIGNAL) == (ssize_t)len);
}

static void check_rights(void)
{
    int alive[2], fds[16];
    CHECK(pipe2(alive, O_NONBLOCK | O_CLOEXEC) == 0);
    for (size_t i = 0; i < 16; ++i) fds[i] = alive[i % 2];
    const struct { const char *marker; int count; bool other, eof, valid; } tests[] = {
        { "R", 2, false, false, true }, { "S", 2, false, false, false }, { "RR", 2, false, false, false },
        { "R", 0, false, false, false }, { "R", 1, false, false, false }, { "R", 3, false, false, false },
        { "R", 16, false, false, false }, { "R", 2, true, false, false }, { "R", 2, false, true, false }
    };
    for (size_t i = 0; i < sizeof(tests) / sizeof(*tests); ++i) {
        int s[2], pair[2] = { -1, -1 }; struct ucred peer;
        review_socket(s, &peer);
        int first = fcntl(s[0], F_DUPFD_CLOEXEC, 3); CHECK(first >= 0 && close(first) == 0);
        if (tests[i].other) ++peer.pid;
        send_fds(s[1], tests[i].marker, strlen(tests[i].marker), fds, (size_t)tests[i].count);
        if (tests[i].eof) CHECK(shutdown(s[1], SHUT_WR) == 0);
        CHECK((review_receive_pair(s[0], alive[0], &peer, pair, now_ms() + 200) == 0) == tests[i].valid);
        if (tests[i].valid) {
            CHECK(pair[0] >= 0 && pair[1] >= 0 && pair[0] != pair[1]);
            for (size_t k = 0; k < 2; ++k) {
                CHECK(fcntl(pair[k], F_GETFD) == FD_CLOEXEC && fcntl(pair[k], F_GETFL) == fcntl(fds[k], F_GETFL));
                CHECK(close(pair[k]) == 0);
            }
        } else CHECK(pair[0] == -1 && pair[1] == -1);
        CHECK(fcntl(s[0], F_DUPFD_CLOEXEC, 3) == first && close(first) == 0);
        CHECK(close(s[0]) == 0 && close(s[1]) == 0); ++cases;
    }
    int s[2], pair[2] = {-1, -1}; struct ucred peer;
    review_socket(s, &peer);
    CHECK(review_receive_pair(s[0], alive[0], &peer, pair, now_ms()) == -1 && errno == ETIMEDOUT);
    int on = 0; CHECK(setsockopt(s[0], SOL_SOCKET, SO_PASSCRED, &on, sizeof(on)) == 0);
    send_fds(s[1], "R", 1, fds, 2);
    CHECK(review_receive_pair(s[0], alive[0], &peer, pair, now_ms() + 200) == -1 && errno == EPROTO);
    CHECK(close(s[0]) == 0 && close(s[1]) == 0 && close(alive[0]) == 0 && close(alive[1]) == 0);
    ++cases;
}

static void check_review_stream(void)
{
    struct control_case legacy;
    open_control(&legacy, true);
    unsigned char decision[AJIU_WRITE_DECISION_BYTES] = {0}; decision[7] = 1;
    CHECK(ajiu_write_frame(legacy.sockets[1], AJIU_WRITE_DECISION, decision, sizeof(decision), FRAME_WAIT) == 0);
    reject_control(&legacy, true, EMSGSIZE, AJIU_PHASE_RUNNING);
    close_control(&legacy);
    int s[2]; struct review_bridge b = {0};
    review_socket(s, &b.peer);
    struct runtime r = { .review = &b };
    struct ajiu_launch_session session = { .phase = AJIU_PHASE_RUNNING, .launch_seen = 1, .go_seen = 1 };
    struct ajiu_frame_header h; unsigned char cmd[AJIU_WRITE_DECISION_BYTES], wire[AJIU_HEADER_BYTES];
    CHECK(ajiu_write_frame(s[1], AJIU_WRITE_DECISION, decision, sizeof(decision), FRAME_WAIT) == 0);
    CHECK(review_control_step(&r, s[0], &session, true, &h, cmd, 100) == -1 && !b.decision.id);
    CHECK(ajiu_encode_header(wire, AJIU_HEARTBEAT, 0) == 0 && send(s[1], wire, 4, MSG_NOSIGNAL) == 4);
    CHECK(review_control_step(&r, s[0], &session, true, &h, cmd, 200) == 0 && b.control_in.used == 4);
    CHECK(review_control_step(&r, s[0], &session, true, &h, cmd, 201) == 0);
    CHECK(send(s[1], wire + 4, sizeof(wire) - 4, MSG_NOSIGNAL) == (ssize_t)sizeof(wire) - 4);
    CHECK(review_control_step(&r, s[0], &session, true, &h, cmd, 202) == 1 && !b.control_in.used && h.type == AJIU_HEARTBEAT);
    int first = fcntl(s[0], F_DUPFD_CLOEXEC, 3); CHECK(first >= 0 && close(first) == 0);
    send_fds(s[1], (const char *)wire, sizeof(wire), s + 1, 1);
    CHECK(review_control_step(&r, s[0], &session, true, &h, cmd, 203) == -1 && errno == EPROTO);
    CHECK(fcntl(s[0], F_DUPFD_CLOEXEC, 3) == first && close(first) == 0);
    CHECK(send(s[1], wire, 1, MSG_NOSIGNAL) == 1);
    CHECK(review_control_step(&r, s[0], &session, true, &h, cmd, 300) == 0);
    CHECK(review_control_step(&r, s[0], &session, true, &h, cmd, 300 + FRAME_WAIT) == -1 && errno == ETIMEDOUT);
    CHECK(close(s[0]) == 0 && close(s[1]) == 0);
    ++cases;
}

static void check_file_pair(int dir, int fd, struct ajiu_launch *l)
{
    struct runtime r = { .launch = l };
    struct anchor parent = { .fd = dir }, file = { .fd = fd };
    CHECK(review_file_pair(&r, &parent, &file, "item") == 0);
    CHECK(review_file_pair(&r, &parent, &file, "unrelated") == -1);
    ++l->review.file_ino; CHECK(review_file_pair(&r, &parent, &file, "item") == -1); --l->review.file_ino;
    ++l->review.parent_dev; CHECK(review_file_pair(&r, &parent, &file, "item") == -1); --l->review.parent_dev;
    ++l->uid; CHECK(review_file_pair(&r, &parent, &file, "item") == -1); --l->uid;
    int flags = fcntl(fd, F_GETFL); CHECK(flags >= 0 && fcntl(fd, F_SETFL, flags | O_APPEND) == 0);
    CHECK(review_file_pair(&r, &parent, &file, "item") == -1 && fcntl(fd, F_SETFL, flags) == 0);
    l->review.mode = 0; CHECK(review_file_pair(&r, &parent, &file, "item") == -1);
    file.fd = openat(dir, "item", O_RDONLY | O_CLOEXEC); CHECK(file.fd >= 0);
    CHECK(review_file_pair(&r, &parent, &file, "item") == 0);
    l->review.mode = 1; CHECK(review_file_pair(&r, &parent, &file, "item") == -1); CHECK(close(file.fd) == 0);
    file.fd = openat(dir, "item", O_PATH | O_NOFOLLOW | O_CLOEXEC); CHECK(file.fd >= 0);
    CHECK(review_file_pair(&r, &parent, &file, "item") == -1); CHECK(close(file.fd) == 0);
    file.fd = dir; CHECK(review_file_pair(&r, &parent, &file, "item") == -1);
    file.fd = fd;
    CHECK(linkat(dir, "item", dir, "another", 0) == 0);
    CHECK(review_file_pair(&r, &parent, &file, "item") == -1 && unlinkat(dir, "another", 0) == 0);
    CHECK(fchmod(fd, 0666) == 0 && review_file_pair(&r, &parent, &file, "item") == -1 && fchmod(fd, 0600) == 0);
    CHECK(fchmod(dir, 0770) == 0 && review_file_pair(&r, &parent, &file, "item") == -1 && fchmod(dir, 0700) == 0);
    CHECK(renameat(dir, "item", dir, "moved") == 0 && symlinkat("moved", dir, "item") == 0);
    CHECK(review_file_pair(&r, &parent, &file, "item") == -1 && unlinkat(dir, "item", 0) == 0);
    CHECK(renameat(dir, "moved", dir, "item") == 0 && review_file_pair(&r, &parent, &file, "item") == 0);
    ++cases;
}

static void synth_request(struct review_bridge *b, uint32_t op, uint64_t unique, uint64_t node,
                          const void *data, size_t length, int64_t now)
{
    struct fuse_in_header h = { .opcode = op, .unique = unique, .nodeid = node, .len = (uint32_t)(sizeof(h) + length) };
    memcpy(b->kernel, &h, sizeof(h)); memcpy(b->kernel + sizeof(h), data, length);
    b->opcode = op;
    CHECK(ajiu_review_view_request(b->view, b->kernel, h.len, now) == 0);
    b->opcode = 0;
}

static void check_review_decisions(int dir, int file, struct ajiu_launch *l)
{
    enum { ALLOW, DENY, STOP, EOF_CONTROL, INTERRUPT, EXPIRY, APP_LOST, STDIN_LOST, STDOUT_LOST, CONGESTION };
    for (int scenario = ALLOW; scenario <= CONGESTION; ++scenario) {
        CHECK(ftruncate(file, 8) == 0);
        int control[2], fuse[2], out[2], in[2], alive[2];
        struct review_bridge *b = calloc(1, sizeof(*b)); CHECK(b != NULL);
        review_socket(control, &b->peer);
        CHECK(socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_NONBLOCK | SOCK_CLOEXEC, 0, fuse) == 0);
        CHECK(pipe2(out, O_NONBLOCK | O_CLOEXEC) == 0 && pipe2(in, O_NONBLOCK | O_CLOEXEC) == 0 && pipe2(alive, O_NONBLOCK | O_CLOEXEC) == 0);
        b->parent = fcntl(dir, F_DUPFD_CLOEXEC, 3); b->file = fcntl(file, F_DUPFD_CLOEXEC, 3);
        b->fuse = fuse[0]; b->bootstrap = fcntl(alive[0], F_DUPFD_CLOEXEC, 3); b->grant = &l->review;
        CHECK(b->parent >= 0 && b->file >= 0 && b->bootstrap >= 0);
        struct ajiu_review_view_io io = { b, review_kernel_reply, review_notice };
        b->view = ajiu_review_view_create(b->parent, "item", b->file, l->review.display_path, 50, &io);
        CHECK(b->view != NULL);
        struct shared shared = { .review_mounting = 1, .executing = 1 };
        struct runtime r = { .review = b, .launch = l, .shared = &shared, .app_fd = alive[0] };
        struct ajiu_launch_session session = { .phase = AJIU_PHASE_RUNNING, .launch_seen = 1, .go_seen = 1 };
        int64_t t = now_ms();
        struct review_watch watch = { control[0], control[0], alive[0], in[0], out[1], t, t, t };
        uint32_t init[4] = {7, 23, 0, 0};
        synth_request(b, FUSE_INIT, 1, 0, init, sizeof(init), t); CHECK(b->initialized);
        unsigned char bytes[512]; CHECK(recv(fuse[1], bytes, sizeof(bytes), 0) > 0);
        synth_request(b, FUSE_LOOKUP, 2, FUSE_ROOT_ID, "item", 5, t);
        struct fuse_entry_out entry;
        CHECK(recv(fuse[1], bytes, sizeof(bytes), 0) == (ssize_t)(sizeof(struct fuse_out_header) + sizeof(entry)));
        memcpy(&entry, bytes + sizeof(struct fuse_out_header), sizeof(entry));
        struct fuse_setattr_in a = { .valid = FATTR_SIZE, .size = 3 };
        synth_request(b, FUSE_SETATTR, 3, entry.nodeid, &a, sizeof(a), t);
        CHECK(b->pending == 1 && b->last == 1 && b->notice_length && review_pending_stable(b, t) == 0);
        struct ajiu_write_decision d = { .id = 1, .allow_once = scenario != DENY };
        unsigned char answer[AJIU_WRITE_DECISION_BYTES]; CHECK(ajiu_encode_write_decision(answer, &d) == 0);
        CHECK(review_stage_decision(b, &session, true, answer, sizeof(answer), t) == -1);
        struct ajiu_frame_header h;
        if (scenario == CONGESTION) {
            memset(bytes, 'x', sizeof(bytes));
            while (write(out[1], bytes, sizeof(bytes)) > 0) { }
            CHECK(errno == EAGAIN && review_publish(b, out[1]) == -1 && b->notice_length);
        } else {
            CHECK(review_publish(b, out[1]) == 0 && !b->notice_length);
            CHECK(ajiu_read_frame(out[0], &h, bytes, sizeof(bytes), FRAME_WAIT) == 1 && h.type == AJIU_WRITE_REVIEW);
            struct ajiu_write_review request; CHECK(ajiu_decode_write_review(bytes, h.length, &request) == 0);
            CHECK(request.id == 1 && request.op == AJIU_WRITE_TRUNCATE && request.offset == 3 && request.size == 0 &&
                request.path_length == strlen(l->review.display_path) && !memcmp(request.path, l->review.display_path, request.path_length));
            CHECK(review_stage_decision(b, &session, false, answer, sizeof(answer), t) == -1);
            l->review.source = AJIU_SOURCE_NONE;
            CHECK(review_stage_decision(b, &session, true, answer, sizeof(answer), t) == -1 && !b->decision.id);
            l->review.source = AJIU_SOURCE_HOSTS;
            CHECK(review_stage_decision(b, &session, true, answer, sizeof(answer), t) == -1 && !b->decision.id);
            l->review.source = AJIU_SOURCE_FIXTURE; l->review.mode = 0;
            CHECK(review_stage_decision(b, &session, true, answer, sizeof(answer), t) == -1 && !b->decision.id);
            l->review.mode = 1; l->review.source = AJIU_SOURCE_HOST_DIRECTORY;
            CHECK(review_stage_decision(b, &session, true, answer, sizeof(answer), t) == 0 && b->decision.id == 1);
            b->decision = (struct ajiu_write_decision){0}; l->review.source = AJIU_SOURCE_FIXTURE;
            session.go_seen = 0; CHECK(review_stage_decision(b, &session, true, answer, sizeof(answer), t) == -1); session.go_seen = 1;
            answer[7] = 2; CHECK(review_stage_decision(b, &session, true, answer, sizeof(answer), t) == -1); answer[7] = 1;
            unsigned char cmd[AJIU_WRITE_DECISION_BYTES];
            CHECK(ajiu_write_frame(control[1], AJIU_WRITE_DECISION, answer, sizeof(answer), FRAME_WAIT) == 0);
            CHECK(review_control_step(&r, control[0], &session, true, &h, cmd, t) == 1 && b->decision.id == 1);
            CHECK(review_stage_decision(b, &session, true, answer, sizeof(answer), t) == -1);
            if (scenario == STOP) {
                CHECK(ajiu_write_frame(control[1], AJIU_STOP, NULL, 0, FRAME_WAIT) == 0);
                CHECK(review_quiescent(&r, &watch, true) == -1 && errno == EBUSY);
                CHECK(review_control_step(&r, control[0], &session, true, &h, cmd, t) == 1 && session.phase == AJIU_PHASE_STOPPING);
            } else if (scenario == EOF_CONTROL || scenario == APP_LOST || scenario == STDIN_LOST || scenario == STDOUT_LOST) {
                if (scenario == EOF_CONTROL) CHECK(shutdown(control[1], SHUT_WR) == 0);
                if (scenario == APP_LOST) CHECK(write(alive[1], "x", 1) == 1);
                if (scenario == STDIN_LOST) { CHECK(close(in[1]) == 0); in[1] = -1; }
                if (scenario == STDOUT_LOST) { CHECK(close(out[0]) == 0); out[0] = -1; }
                CHECK(review_quiescent(&r, &watch, true) == -1);
            } else if (scenario == INTERRUPT || scenario == EXPIRY) {
                int64_t when = t;
                if (scenario == INTERRUPT) {
                    struct fuse_interrupt_in interrupt = { .unique = 3 };
                    synth_request(b, FUSE_INTERRUPT, 4, 0, &interrupt, sizeof(interrupt), when);
                } else when += 50;
                CHECK(review_pending_stable(b, when) == -1 && errno == ESTALE && !ajiu_review_view_pending(b->view, NULL));
                CHECK(review_apply_decision(b, when) == -1);
            } else {
                CHECK(review_quiescent(&r, &watch, true) == 1 && review_apply_decision(b, t) == 0 && !b->pending);
                CHECK(review_stage_decision(b, &session, true, answer, sizeof(answer), t) == -1);
            }
        }
        review_cancel(&r, control[0]);
        CHECK(!r.review && load(&shared.review_revoked));
        struct stat st; CHECK(fstat(file, &st) == 0 && st.st_size == (scenario == ALLOW ? 3 : 8));
        CHECK(close(fuse[1]) == 0 && close(control[0]) == 0 && close(control[1]) == 0);
        CHECK(close(alive[0]) == 0 && close(alive[1]) == 0 && close(in[0]) == 0 && close(out[1]) == 0);
        if (in[1] >= 0) CHECK(close(in[1]) == 0);
        if (out[0] >= 0) CHECK(close(out[0]) == 0);
        ++cases;
    }
}

static void check_directory_source(int dir)
{
    struct ajiu_launch l = { .io_mode = AJIU_IO_STDIO,
        .review = { .source = AJIU_SOURCE_HOST_DIRECTORY, .mode = 1, .display_path = AJIU_HOST_DIRECTORY_TARGET } };
    struct review_bridge b = { .file = -1, .launch = &l, .grant = &l.review };
    b.parent = openat(dir, ".", O_PATH | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC); CHECK(b.parent >= 0);
    struct anchor root = { .fd = b.parent };
    CHECK(snapshot(&root) == 0);
    b.host_root = root.st; b.host_mount_id = root.mount_id;
    CHECK(stat("/proc/self/ns/mnt", &b.host_namespace) == 0);
    b.peer.pid = getpid();
    CHECK(process_namespace(b.peer.pid, &b.app_namespace) == 0);
    pid_t parent;
    CHECK(proc_start(b.peer.pid, &b.app_start, &parent) == 0);
    int alive[2]; CHECK(pipe2(alive, O_NONBLOCK | O_CLOEXEC) == 0);
    struct runtime r = { .launch = &l, .review = &b, .namespace = b.host_namespace, .app_fd = alive[0] };
    CHECK(review_source_current(&r) == 0);
    ++b.host_root.st_ino; CHECK(review_source_current(&r) == -1); --b.host_root.st_ino;
    ++b.host_mount_id; CHECK(review_source_current(&r) == -1); --b.host_mount_id;
    CHECK(fchmod(dir, 0755) == 0 && review_source_current(&r) == -1 && fchmod(dir, 0700) == 0);
    CHECK(review_source_current(&r) == 0);
    ++b.host_namespace.st_ino; CHECK(review_source_current(&r) == -1); --b.host_namespace.st_ino;
    ++r.namespace.st_ino; CHECK(review_source_current(&r) == -1); --r.namespace.st_ino;
    ++b.app_namespace.st_ino; CHECK(review_source_current(&r) == -1); --b.app_namespace.st_ino;
    ++b.app_start; CHECK(review_source_current(&r) == -1); --b.app_start;
    b.launch = NULL; CHECK(review_source_current(&r) == -1); b.launch = &l;
    b.grant = NULL; CHECK(review_source_current(&r) == -1); b.grant = &l.review;
    b.file = dir; CHECK(review_source_current(&r) == -1); b.file = -1;
    l.review.mode = 0; CHECK(review_source_current(&r) == -1); l.review.mode = 1;
    int rootfd = b.parent;
    b.parent = dir; CHECK(review_source_current(&r) == -1); b.parent = rootfd;
    CHECK(fcntl(b.parent, F_SETFD, 0) == 0 && review_source_current(&r) == -1);
    CHECK(fcntl(b.parent, F_SETFD, FD_CLOEXEC) == 0 && review_source_current(&r) == 0);
    l.review.display_path = "/proc/display-only";
    CHECK(review_source_current(&r) == 0);
    CHECK(write(alive[1], "x", 1) == 1 && review_source_current(&r) == -1);
    CHECK(close(alive[0]) == 0 && close(alive[1]) == 0 && close(b.parent) == 0);
    ++cases;
}

static void check_directory_notices(void)
{
    struct ajiu_launch_review grant = { .source = AJIU_SOURCE_HOST_DIRECTORY, .mode = 1,
        .display_path = AJIU_HOST_DIRECTORY_TARGET };
    struct review_bridge b = { .initialized = true, .grant = &grant };
    struct ajiu_write_review request = { .id = 1, .op = AJIU_WRITE_PWRITE, .offset = 0, .size = 1 };
    static const char *const allowed[] = { "/system/etc/hosts", "/system_ext/etc/item", "/vendor/etc/item",
        "/product/etc/item", "/odm/etc/item", "/oem/etc/item", "/apex/package/item", "/metadata/item",
        "/persist/item", "/data/system/item", "/data/misc/item", "/data/property/item",
        "/system/etc/\xe9\x98\xbf\xe4\xb9\x9d.json", "/system/etc/a note:1@node" };
    for (size_t i = 0; i < sizeof(allowed) / sizeof(*allowed); ++i) {
        request.path = (const unsigned char *)allowed[i]; request.path_length = strlen(allowed[i]);
        CHECK(review_notice(&b, &request, 100) == 0 && b.pending == request.id && b.notice_length);
        struct ajiu_frame_header h; struct ajiu_write_review decoded;
        CHECK(ajiu_decode_header(b.notice, AJIU_HEADER_BYTES, &h) == 0 && h.type == AJIU_WRITE_REVIEW);
        CHECK(ajiu_decode_write_review(b.notice + AJIU_HEADER_BYTES, h.length, &decoded) == 0 &&
            decoded.path_length == request.path_length && !memcmp(decoded.path, request.path, request.path_length));
        CHECK(review_notice(&b, &request, 100) == -1);
        b.pending = 0; b.notice_length = 0;
        CHECK(review_notice(&b, &request, 100) == -1);
        ++request.id;
    }
    static const char *const denied[] = { "/proc/self/mem", "/sys/kernel/item", "/dev/null", "/data/user/0/com.moli/item",
        "/data/user_de/0/com.moli/item", "/data/data/com.moli/item", "/data/adb/item", "/data/app/item", "/data/item",
        "/storage/emulated/0/item", "/systematic/item", "/data/system_other/item", "/data/miscs/item",
        "/data/property_backup/item", "/run/ajiu-host/system/etc/hosts", "/system/../proc/item", "/system//item",
        "/system/./item", "/system/item/", "/system/etc/a\\b", "/system/etc/a\nb", "/system", "/" };
    for (size_t i = 0; i < sizeof(denied) / sizeof(*denied); ++i) {
        request.path = (const unsigned char *)denied[i]; request.path_length = strlen(denied[i]);
        CHECK(review_notice(&b, &request, 100) == -1 && !b.pending && !b.notice_length);
    }
    request.path = (const unsigned char *)allowed[0]; request.path_length = strlen(allowed[0]);
    grant.source = AJIU_SOURCE_NONE; CHECK(review_notice(&b, &request, 100) == -1);
    grant.source = AJIU_SOURCE_HOSTS; CHECK(review_notice(&b, &request, 100) == -1);
    grant.source = AJIU_SOURCE_HOST_DIRECTORY; grant.mode = 0; CHECK(review_notice(&b, &request, 100) == -1);
    grant.mode = 1; b.initialized = false; CHECK(review_notice(&b, &request, 100) == -1);
    b.initialized = true; CHECK(review_notice(&b, &request, 0) == -1);
    ++cases;
}

static void check_directory_control(void)
{
    struct ajiu_launch_review grant = { .source = AJIU_SOURCE_HOST_DIRECTORY, .mode = 1,
        .display_path = AJIU_HOST_DIRECTORY_TARGET };
    unsigned char decision[AJIU_WRITE_DECISION_BYTES] = {0}; decision[7] = 1;
    struct ajiu_launch_session session = { .phase = AJIU_PHASE_RUNNING, .launch_seen = 1, .go_seen = 1 };
    const struct { uint16_t type; const unsigned char *body; uint32_t size; size_t rights; } tests[] = {
        { AJIU_WRITE_DECISION, decision, sizeof(decision), 0 }, { AJIU_HEARTBEAT, NULL, 0, 1 },
        { AJIU_HEARTBEAT, NULL, 0, 2 }, { AJIU_WRITE_DECISION, decision, sizeof(decision), 2 },
        { AJIU_STDOUT, (const unsigned char *)"synthetic write request", 23, 0 }
    };
    for (size_t i = 0; i < sizeof(tests) / sizeof(*tests); ++i) {
        int s[2]; struct review_bridge b = { .grant = &grant, .initialized = true };
        review_socket(s, &b.peer);
        struct runtime r = { .review = &b };
        unsigned char wire[AJIU_HEADER_BYTES + 32], cmd[AJIU_WRITE_DECISION_BYTES];
        CHECK(ajiu_encode_header(wire, tests[i].type, tests[i].size) == 0);
        if (tests[i].size) memcpy(wire + AJIU_HEADER_BYTES, tests[i].body, tests[i].size);
        int rights[2] = { s[0], s[1] };
        int first = fcntl(s[0], F_DUPFD_CLOEXEC, 3); CHECK(first >= 0 && close(first) == 0);
        send_fds(s[1], (const char *)wire, AJIU_HEADER_BYTES + tests[i].size, rights, tests[i].rights);
        struct ajiu_frame_header h;
        CHECK(review_control_step(&r, s[0], &session, true, &h, cmd, 100) == -1 && !b.decision.id && !b.pending);
        CHECK(fcntl(s[0], F_DUPFD_CLOEXEC, 3) == first && close(first) == 0);
        CHECK(close(s[0]) == 0 && close(s[1]) == 0);
        ++cases;
    }
    int s[2]; struct review_bridge b = { .grant = &grant }; review_socket(s, &b.peer);
    struct runtime r = { .review = &b }; struct ajiu_frame_header h; unsigned char cmd[AJIU_WRITE_DECISION_BYTES];
    CHECK(ajiu_write_frame(s[1], AJIU_HEARTBEAT, NULL, 0, FRAME_WAIT) == 0);
    CHECK(review_control_step(&r, s[0], &session, true, &h, cmd, 100) == 1 && h.type == AJIU_HEARTBEAT);
    int first = fcntl(s[0], F_DUPFD_CLOEXEC, 3); CHECK(first >= 0 && close(first) == 0);
    send_fds(s[1], "R", 1, s, 2);
    CHECK(review_control_step(&r, s[0], &session, true, &h, cmd, 100) == -1 && errno == EPROTO);
    CHECK(fcntl(s[0], F_DUPFD_CLOEXEC, 3) == first && close(first) == 0);
    CHECK(close(s[0]) == 0 && close(s[1]) == 0);
    struct control_case c; open_control(&c, true);
    CHECK(ajiu_write_frame(c.sockets[1], AJIU_WRITE_DECISION, decision, sizeof(decision), FRAME_WAIT) == 0);
    unsigned char input[AJIU_MAX_FRAME_BYTES];
    CHECK(read_input_command(&c.shared, c.sockets[0], &c.session, &c.header, input, FRAME_WAIT, &c.error) == -1 &&
        c.error == EPROTO && c.shared.stop_reason.reason == AJIU_STOP_SUPERVISION_ERROR);
    close_control(&c);
    ++cases;
}

static void check_review_bridge(void)
{
    const char *tmpdir = getenv("TMPDIR");
    if (!tmpdir || !*tmpdir) tmpdir = "/tmp";
    char dirpath[PATH_MAX];
    int n = snprintf(dirpath, sizeof(dirpath), "%s/ajiu-review-control-XXXXXX", tmpdir);
    CHECK(n > 0 && (size_t)n < sizeof(dirpath));
    CHECK(mkdtemp(dirpath) != NULL);
    int dir = open(dirpath, DF); CHECK(dir >= 0);
    int file = openat(dir, "item", O_RDWR | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600); CHECK(file >= 0);
    int other = openat(dir, "unrelated", O_RDWR | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600); CHECK(other >= 0);
    struct stat parent, st; CHECK(fstat(file, &st) == 0 && fstat(dir, &parent) == 0);
    struct ajiu_launch l = { .uid = st.st_uid, .lease_ms = 5000, .review = { .source = AJIU_SOURCE_FIXTURE, .mode = 1,
        .parent_dev = parent.st_dev, .parent_ino = parent.st_ino, .file_dev = st.st_dev, .file_ino = st.st_ino,
        .display_path = "/data/user/0/com.moli/cache/chroot-review-fixtures/0123456789abcdef01234567/item", .package = "com.moli" } };
    check_file_pair(dir, file, &l);
    struct review_bridge b = { .parent = dir, .file = file };
    struct runtime r = { .launch = &l, .review = &b, .package = "com.moli.debug" };
    CHECK(review_source_current(&r) == -1 && errno == EPERM);
    check_review_decisions(dir, file, &l);
    check_directory_source(dir);
    CHECK(fstat(other, &st) == 0 && !st.st_size);
    CHECK(close(other) == 0 && close(file) == 0 && unlinkat(dir, "item", 0) == 0 && unlinkat(dir, "unrelated", 0) == 0);
    CHECK(close(dir) == 0 && rmdir(dirpath) == 0);
}

int main(void)
{
    static const int saved_errors[] = { 0, EACCES, EPIPE, EIO };
    for (unsigned int state = 0; state < 3; ++state) {
        for (size_t i = 0; i < sizeof(saved_errors) / sizeof(*saved_errors); ++i) {
            check_boundary_eof(state, false, 0, saved_errors[i]);
            check_boundary_eof(state, true, EPIPE, saved_errors[i]);
        }
    }
    check_truncated_and_malformed();
    check_frame_order_and_values();
    check_valid_frames();
    check_read_failures();
    check_unrelated_epipe();
    check_rights();
    check_review_stream();
    check_directory_notices();
    check_directory_control();
    check_review_bridge();
    printf("Runtime control checks passed: %u across %u cases; temporary files, pipes, socketpairs and synthetic FUSE only.\n", checks, cases);
    return 0;
}
