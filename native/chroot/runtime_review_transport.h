#ifndef AJIU_RUNTIME_REVIEW_TRANSPORT_H
#define AJIU_RUNTIME_REVIEW_TRANSPORT_H

/* Private to the one-shot helper. All transitions, including kernel replies, are single-threaded. */
#include "runtime_launch.h"
#include "runtime_review_view.h"
#include <errno.h>
#include <stdbool.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/uio.h>
#include <unistd.h>

#define REVIEW_HEADER_MAX (AJIU_HEADER_BYTES + AJIU_WRITE_REVIEW_FIXED_BYTES + AJIU_WRITE_PATH_MAX_BYTES)
#define REVIEW_REQUEST_MAX (AJIU_WRITE_MAX_SIZE + 4096U)
#define REVIEW_WAIT_MS 120000
struct review_stream { size_t used; int64_t deadline; };
struct review_bridge {
    int parent, file, fuse, bootstrap;
    pid_t writer;
    uint64_t writer_start;
    struct ucred peer;
    const struct ajiu_launch_review *grant;
    const struct ajiu_launch *launch;
    struct stat host_root, host_namespace, app_namespace;
    uint64_t host_mount_id, app_start;
    struct ajiu_review_view *view;
    bool initialized;
    uint32_t opcode;
    struct review_stream control_in, data_in;
    unsigned char control_bytes[AJIU_HEADER_BYTES + AJIU_WRITE_DECISION_BYTES];
    unsigned char kernel[REVIEW_REQUEST_MAX], notice[REVIEW_HEADER_MAX];
    size_t notice_length;
    uint64_t last, pending;
    struct ajiu_write_decision decision;
};

static int review_error(int e) { errno = e; return -1; }

/* SO_PASSCRED is set BEFORE READY. SO_PEERCRED identifies the endpoint; these
 * credentials also identify the writer if someone passes that endpoint to another process. */
static ssize_t review_recv(int socket, void *bytes, size_t size, const struct ucred *peer, int pair[2])
{
    union { struct cmsghdr align; unsigned char bytes[CMSG_SPACE(2 * sizeof(int)) + CMSG_SPACE(sizeof(struct ucred))]; } ancillary;
    struct iovec iov = { .iov_base = bytes, .iov_len = size };
    struct msghdr m = { .msg_iov = &iov, .msg_iovlen = 1, .msg_control = ancillary.bytes, .msg_controllen = sizeof(ancillary.bytes) };
    ssize_t n = recvmsg(socket, &m, MSG_CMSG_CLOEXEC | MSG_DONTWAIT);
    if (n < 0) return -1;
    int fds[2], count = 0, rights = 0, creds = 0;
    bool bad = (m.msg_flags & (MSG_TRUNC | MSG_CTRUNC)) != 0;
    for (struct cmsghdr *c = CMSG_FIRSTHDR(&m); c; c = CMSG_NXTHDR(&m, c)) {
        if (c->cmsg_level == SOL_SOCKET && c->cmsg_type == SCM_RIGHTS && c->cmsg_len >= CMSG_LEN(0)) {
            ++rights;
            size_t len = c->cmsg_len - CMSG_LEN(0);
            if (!pair || len != 2 * sizeof(int)) bad = true;
            for (size_t i = 0; i < len / sizeof(int); ++i) {
                int fd; memcpy(&fd, (unsigned char *)CMSG_DATA(c) + i * sizeof(fd), sizeof(fd));
                if (count < 2) fds[count++] = fd; else { close(fd); bad = true; }
            }
        } else if (c->cmsg_level == SOL_SOCKET && c->cmsg_type == SCM_CREDENTIALS && c->cmsg_len == CMSG_LEN(sizeof(struct ucred))) {
            struct ucred actual; memcpy(&actual, CMSG_DATA(c), sizeof(actual)); ++creds;
            if (actual.pid != peer->pid || actual.uid != peer->uid || actual.gid != peer->gid) bad = true;
        } else bad = true;
    }
    if (!n || bad || creds != 1 || (pair ? rights != 1 || count != 2 : rights != 0)) {
        for (int i = 0; i < count; ++i) close(fds[i]);
        return !n ? 0 : review_error(EPROTO);
    }
    if (pair) memcpy(pair, fds, sizeof(fds));
    return n;
}

/* 0: incomplete/idle; 1: frame; -1: malformed/lost channel. Never waits for a
 * fragment. The first byte, not the most recent byte, starts the assembly timer. */
static int review_frame_step(int fd, const struct ucred *peer, struct review_stream *s,
        unsigned char *bytes, size_t capacity, struct ajiu_frame_header *h, int64_t now, unsigned int timeout)
{
    if (now < 0 || (s->used && now >= s->deadline)) return review_error(ETIMEDOUT);
    for (;;) {
        size_t need = AJIU_HEADER_BYTES;
        if (s->used >= need) {
            if (ajiu_decode_header(bytes, need, h) < 0) return -1;
            if (h->length > capacity - need) return review_error(EMSGSIZE);
            need += h->length;
            if (s->used == need) {
                s->used = 0; s->deadline = 0;
                return ajiu_validate_frame_body(h->type, bytes + AJIU_HEADER_BYTES, h->length) < 0 ? -1 : 1;
            }
        }
        ssize_t n = peer ? review_recv(fd, bytes + s->used, need - s->used, peer, NULL) :
                           read(fd, bytes + s->used, need - s->used);
        if (n < 0 && (errno == EAGAIN || errno == EINTR)) return 0;
        if (n < 0) return -1;
        if (!n) return review_error(s->used ? EPROTO : EPIPE);
        if (!s->used) s->deadline = now + timeout;
        s->used += (size_t)n;
        if (s->used < need) return 0;
    }
}

static int review_kernel_reply(void *context, const struct fuse_out_header *h, const void *body, size_t n)
{
    struct review_bridge *b = context;
    struct iovec iov[] = { { (void *)h, sizeof(*h) }, { (void *)body, n } };
    ssize_t wrote = writev(b->fuse, iov, n ? 2 : 1);
    if (wrote < 0) return -1;
    if ((size_t)wrote != sizeof(*h) + n) return review_error(EIO);
    if (b->opcode == FUSE_INIT) {
        if (h->error) return review_error(EPROTO);
        if (n == sizeof(struct fuse_init_out)) b->initialized = true;
    }
    return 0;
}

static bool review_writable_source(const struct ajiu_launch_review *grant)
{
    return grant && grant->mode == 1 &&
        (grant->source == AJIU_SOURCE_FIXTURE || grant->source == AJIU_SOURCE_HOST_DIRECTORY);
}

static bool review_host_path(const unsigned char *path, size_t length)
{
    static const char *const trees[] = { "/system", "/system_ext", "/vendor", "/product", "/odm", "/oem", "/apex",
        "/metadata", "/persist", "/data/system", "/data/misc", "/data/property" };
    for (size_t i = 0; i < sizeof(trees) / sizeof(*trees); ++i) {
        size_t n = strlen(trees[i]);
        if (length > n && !memcmp(path, trees[i], n) && path[n] == '/') return true;
    }
    return false;
}

static int review_notice(void *context, const struct ajiu_write_review *request, int64_t deadline)
{
    struct review_bridge *b = context;
    if (!request || !b->initialized || b->pending || request->id <= b->last || deadline <= 0 ||
        !review_writable_source(b->grant)) return review_error(EPROTO);
    size_t n;
    if (ajiu_encode_write_review(b->notice + AJIU_HEADER_BYTES, sizeof(b->notice) - AJIU_HEADER_BYTES, request, &n) < 0)
        return -1;
    bool path_allowed = b->grant->source == AJIU_SOURCE_HOST_DIRECTORY ? review_host_path(request->path, request->path_length) :
        b->grant->display_path && request->path_length == strlen(b->grant->display_path) &&
        !memcmp(request->path, b->grant->display_path, request->path_length);
    if (!path_allowed) return review_error(EPROTO);
    if (ajiu_encode_header(b->notice, AJIU_WRITE_REVIEW, (uint32_t)n) < 0) return -1;
    b->notice_length = AJIU_HEADER_BYTES + n;
    b->pending = b->last = request->id;
    return 0;
}

static void review_close(struct review_bridge **slot)
{
    struct review_bridge *b = *slot;
    if (!b) return;
    int saved = errno;
    *slot = NULL;
    if (b->view) {
        (void)ajiu_review_view_revoke(b->view);
        ajiu_review_view_destroy(b->view);
    }
    if (b->parent >= 0) close(b->parent);
    if (b->file >= 0) close(b->file);
    if (b->fuse >= 0) close(b->fuse);
    if (b->bootstrap >= 0) close(b->bootstrap);
    free(b);
    errno = saved;
}

static int review_pending_stable(const struct review_bridge *b, int64_t now)
{
    if (ajiu_review_view_tick(b->view, now) < 0) return -1;
    /* Expiry, INTERRUPT and RELEASE can consume a request without an App answer.
     * This stream has no withdrawal ACK; terminate it before accepting any other ID. */
    return b->pending == ajiu_review_view_pending(b->view, NULL) ? 0 : review_error(ESTALE);
}

static int review_publish(struct review_bridge *b, int output)
{
    ssize_t n = write(output, b->notice, b->notice_length);
    if (n < 0) return -1;
    if ((size_t)n != b->notice_length) return review_error(EIO);
    b->notice_length = 0;
    return 0;
}

static int review_apply_decision(struct review_bridge *b, int64_t now)
{
    struct ajiu_write_decision d = b->decision;
    if (!d.id || b->notice_length || d.id != b->pending || review_pending_stable(b, now) < 0) return review_error(ESTALE);
    if (ajiu_review_view_decide(b->view, d.id, d.allow_once, now) < 0) return -1;
    b->decision = (struct ajiu_write_decision){0}; b->pending = 0;
    b->writer = 0; b->writer_start = 0;
    return review_pending_stable(b, now);
}

static int review_stage_decision(struct review_bridge *b, const struct ajiu_launch_session *session,
                                 bool ready, const unsigned char *bytes, size_t n, int64_t now)
{
    if (!b || !b->view || !b->initialized || !review_writable_source(b->grant) || !ready ||
        !session->launch_seen || !session->go_seen ||
        session->phase != AJIU_PHASE_RUNNING || b->decision.id || !b->pending || b->notice_length ||
        review_pending_stable(b, now) < 0) return review_error(EPROTO);
    return ajiu_decode_write_decision(bytes, n, b->pending, &b->decision);
}

#endif
