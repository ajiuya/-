#ifndef AJIU_RUNTIME_HOST_VIEW_H
#define AJIU_RUNTIME_HOST_VIEW_H

#include "runtime_review_view.h"

#define AJIU_HOST_VIEW_NODE_LIMIT 256U
#define AJIU_HOST_VIEW_HANDLE_LIMIT 32U

struct ajiu_host_view;

struct ajiu_host_view *ajiu_host_view_create(int host_root_fd, int64_t timeout_ms,
        const struct ajiu_review_view_io *io);
int ajiu_host_view_request(struct ajiu_host_view *view, const void *message, size_t length, int64_t now_ms);
int ajiu_host_view_decide(struct ajiu_host_view *view, uint64_t id, int allow_once, int64_t now_ms);
int ajiu_host_view_tick(struct ajiu_host_view *view, int64_t now_ms);
uint64_t ajiu_host_view_pending(const struct ajiu_host_view *view, int64_t *deadline_ms);
int ajiu_host_view_revoke(struct ajiu_host_view *view);
void ajiu_host_view_destroy(struct ajiu_host_view *view);

#endif
