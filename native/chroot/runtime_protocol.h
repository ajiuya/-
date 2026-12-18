#ifndef AJIU_RUNTIME_PROTOCOL_H
#define AJIU_RUNTIME_PROTOCOL_H

#include <stddef.h>
#include <stdint.h>

#define AJIU_PROTOCOL_VERSION 1U
#define AJIU_HEADER_BYTES 12U
#define AJIU_MAX_FRAME_BYTES (1024U * 1024U)
#define AJIU_MAX_DATA_BYTES (64U * 1024U)
#define AJIU_STOP_REASON_BYTES 16U
#define AJIU_WRITE_REVIEW_FIXED_BYTES 21U
#define AJIU_WRITE_PATH_MIN_BYTES 2U
#define AJIU_WRITE_PATH_MAX_BYTES 4095U
#define AJIU_WRITE_COMPONENT_MAX_BYTES 255U
#define AJIU_WRITE_MAX_SIZE 65536U
#define AJIU_WRITE_DECISION_BYTES 9U

enum ajiu_frame_type {
    AJIU_LAUNCH = 1,
    AJIU_GO = 2,
    AJIU_STDIN = 3,
    AJIU_STDIN_EOF = 4,
    AJIU_RESIZE = 5,
    AJIU_SIGNAL = 6,
    AJIU_HEARTBEAT = 7,
    AJIU_STOP = 8,
    AJIU_WRITE_DECISION = 9,
    AJIU_WATCH = 10,
    AJIU_READY = 128,
    AJIU_STDOUT = 129,
    AJIU_STDERR = 130,
    AJIU_EXIT = 131,
    AJIU_CLEANUP = 132,
    AJIU_ERROR = 133,
    AJIU_STOP_REASON = 134,
    AJIU_WRITE_REVIEW = 135,
    AJIU_STATS = 136
};

enum ajiu_write_op { AJIU_WRITE_PWRITE = 1, AJIU_WRITE_TRUNCATE = 2 };
enum ajiu_write_choice { AJIU_WRITE_DENY = 0, AJIU_WRITE_ALLOW_ONCE = 1 };

struct ajiu_write_review {
    uint64_t id;
    uint8_t op;
    uint64_t offset;
    uint32_t size;
    /* Strict UTF-8 display label only; never shell input. Decoding borrows body bytes, not NUL-terminated. */
    const unsigned char *path;
    size_t path_length;
};

struct ajiu_write_decision {
    uint64_t id;
    uint8_t allow_once;
};

/* One strict UTF-8 review component; returns 0 on success or -1 with EPROTO. */
int ajiu_validate_write_component(const unsigned char *component, size_t length);
int ajiu_encode_write_review(unsigned char *bytes, size_t capacity,
                             const struct ajiu_write_review *review, size_t *length);
int ajiu_decode_write_review(const unsigned char *bytes, size_t length, struct ajiu_write_review *review);
int ajiu_encode_write_decision(unsigned char bytes[AJIU_WRITE_DECISION_BYTES],
                               const struct ajiu_write_decision *decision);
/* expected_id must come from the consumer's pending review, not the incoming frame. */
int ajiu_decode_write_decision(const unsigned char *bytes, size_t length, uint64_t expected_id,
                               struct ajiu_write_decision *decision);

/* Diagnostic observations only; never task EXIT or cleanup authority. */
enum ajiu_stop_reason_code {
    AJIU_STOP_CONTROL_STOP = 1,
    AJIU_STOP_CONTROL_EOF = 2,
    AJIU_STOP_LEASE_EXPIRED = 3,
    AJIU_STOP_APP_EXITED = 4,
    AJIU_STOP_HELPER_SIGNAL = 5,
    AJIU_STOP_COMMAND_TIMEOUT = 6,
    AJIU_STOP_STARTUP_TIMEOUT = 7,
    AJIU_STOP_CONTROLLER_LOST = 8,
    AJIU_STOP_INPUT_CHANNEL_CLOSED = 9,
    AJIU_STOP_OUTPUT_CHANNEL_CLOSED = 10,
    AJIU_STOP_SOURCE_REVOKED = 11,
    AJIU_STOP_SUPERVISION_ERROR = 12
};

struct ajiu_stop_reason {
    uint32_t reason, signal_number, error_number, sender_pid;
};

int ajiu_encode_stop_reason(unsigned char bytes[AJIU_STOP_REASON_BYTES],
                            const struct ajiu_stop_reason *reason);
int ajiu_decode_stop_reason(const unsigned char *bytes, size_t length,
                            struct ajiu_stop_reason *reason);

enum ajiu_protocol_phase {
    AJIU_PHASE_INITIAL,
    AJIU_PHASE_PREPARED,
    AJIU_PHASE_RUNNING,
    AJIU_PHASE_STOPPING,
    AJIU_PHASE_CLOSED
};

struct ajiu_frame_header {
    uint16_t type;
    uint32_t length;
};

int ajiu_decode_header(const unsigned char *bytes, size_t length, struct ajiu_frame_header *header);
int ajiu_encode_header(unsigned char bytes[AJIU_HEADER_BYTES], uint16_t type, uint32_t length);
/* Wire structure only; does not establish direction, phase or a pending review. */
int ajiu_validate_frame_body(uint16_t type, const unsigned char *body, uint32_t length);
int ajiu_validate_input(enum ajiu_protocol_phase phase, const struct ajiu_frame_header *header,
                        const unsigned char *body);
int ajiu_read_frame(int fd, struct ajiu_frame_header *header, unsigned char *body,
                    size_t capacity, unsigned int timeout_ms);
/* Pipe transports must ignore SIGPIPE and discard the transport after any frame error. */
int ajiu_write_frame(int fd, uint16_t type, const unsigned char *body,
                     uint32_t length, unsigned int timeout_ms);

#endif
