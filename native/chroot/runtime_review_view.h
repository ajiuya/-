#ifndef AJIU_RUNTIME_REVIEW_VIEW_H
#define AJIU_RUNTIME_REVIEW_VIEW_H

#include "runtime_protocol.h"
#include <linux/fuse.h>

struct ajiu_review_view;

/* Single-threaded, non-reentrant. Queue/copy borrowed arguments before returning;
 * never wait for transport space or for a human in these callbacks. Return 0 on success. */
struct ajiu_review_view_io {
    void *context;
    int (*reply)(void *context, const struct fuse_out_header *header, const void *body, size_t length);
    int (*review)(void *context, const struct ajiu_write_review *request, int64_t deadline_ms);
};

/* One private kernel connection and authenticated control session per view. The caller
 * supplies real FDs opened under its actual grant, not a path to be opened by this process.
 * The view copies both FDs and strings. Keep their open-file descriptions private (no
 * concurrent F_SETFL), and keep the launch and ancestor bindings valid or revoke the view.
 * display_path is only a wire label; its final component must be name. timeout_ms: 1..120000. */
struct ajiu_review_view *ajiu_review_view_create(int parentfd, const char *name, int authorized_fd,
        const char *display_path, int64_t timeout_ms, const struct ajiu_review_view_io *io);

/* A helper-private host root FD anchors the fixed /run/ajiu-host directory view.
 * Only the built-in system trees are exposed; /data is a virtual parent, with
 * explicit credential subtrees/files excluded. The root FD itself grants no
 * general path access. Labels derive from node bindings, never caller input.
 * Directory APPEND freezes each WRITE's EOF and rechecks it at approval; file
 * handles use direct IO and never a host O_APPEND description. Other mutations
 * (create/rename/unlink, metadata, xattr, ioctl, fallocate, mapping) are unsupported.
 * This is a
 * trusted-Root execution model: review covers changes through this FUSE view,
 * not arbitrary Root access outside it. openat2/statx support is mandatory.
 * The view duplicates host_root_fd; never pass it to the guest. Same IO/lifetime
 * contract as the single-file view. No mount or namespace operations occur here. */
struct ajiu_review_view *ajiu_review_view_create_directory(int host_root_fd,
        int64_t timeout_ms, const struct ajiu_review_view_io *io);

/* One complete native-endian FUSE message per call. File I/O payloads are <= AJIU_WRITE_MAX_SIZE.
 * With negotiated FUSE_ATOMIC_O_TRUNC, a writable OPEN(O_TRUNC) on the existing file waits for
 * one truncate-to-zero decision before returning a handle. Subsequent writes need new decisions.
 * Without that flag only SETATTR can request truncation. This view never creates a file.
 * A handled event returns 0 (including a queued kernel error); API/transport errors return -1
 * with errno. A failed callback or malformed envelope invalidates the connection. A reply
 * failure after an approved syscall does not roll back that syscall; never retry it. */
int ajiu_review_view_request(struct ajiu_review_view *view, const void *message, size_t length, int64_t now_ms);
/* Deliver decisions only from the authenticated, still-live launch. IDs correlate events;
 * they are not permissions. Late/replayed decisions return -1/ESTALE and never write. */
int ajiu_review_view_decide(struct ajiu_review_view *view, uint64_t id, int allow_once, int64_t now_ms);
/* Drive the timer from the same monotonic clock even when the kernel connection is idle. */
int ajiu_review_view_tick(struct ajiu_review_view *view, int64_t now_ms);
uint64_t ajiu_review_view_pending(const struct ajiu_review_view *view, int64_t *deadline_ms);
/* On control/guest/source loss: permanently invalidate first, then fail any waiting kernel request.
 * destroy also invalidates, but never calls into a transport that may already have disappeared. */
int ajiu_review_view_revoke(struct ajiu_review_view *view);
void ajiu_review_view_destroy(struct ajiu_review_view *view);

#endif
