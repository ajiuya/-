#ifndef AJIU_RUNTIME_WRITE_REVIEW_H
#define AJIU_RUNTIME_WRITE_REVIEW_H

#include <stddef.h>
#include <stdint.h>

enum ajiu_review_op { AJIU_REVIEW_PWRITE = 1, AJIU_REVIEW_TRUNCATE = 2 };

struct ajiu_pending_write;
/* One gate belongs to one authenticated launch and is owned by its single control loop. */
struct ajiu_review_gate {
    struct ajiu_pending_write *pending;
    uint64_t last_id;
    int revoked;
};

void ajiu_review_init(struct ajiu_review_gate *gate);
/* The private authorized file description must not be shared with guest processes. */
int ajiu_review_begin_fd(struct ajiu_review_gate *gate, int parentfd, const char *name, int authorized_fd,
                         enum ajiu_review_op op, int64_t offset, const void *bytes, size_t length,
                         int64_t now_ms, int64_t deadline_ms, uint64_t *id);
/* The caller must verify the live launch, source and ancestor bindings before delivering a decision. */
int ajiu_review_decide(struct ajiu_review_gate *gate, uint64_t id, int allow_once, int64_t now_ms);
int ajiu_review_expire(struct ajiu_review_gate *gate, int64_t now_ms);
void ajiu_review_revoke(struct ajiu_review_gate *gate);

#endif
