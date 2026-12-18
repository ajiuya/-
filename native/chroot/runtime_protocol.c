#include "runtime_protocol.h"

#include <errno.h>
#include <limits.h>
#include <string.h>

static const unsigned char magic[4] = { 'A', 'J', 'C', 'R' };

static uint16_t read16(const unsigned char *p)
{
    return ((uint16_t)p[0] << 8) | p[1];
}

static uint32_t read32(const unsigned char *p)
{
    return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) | ((uint32_t)p[2] << 8) | p[3];
}

static void write32(unsigned char *p, uint32_t value)
{
    p[0] = (unsigned char)(value >> 24);
    p[1] = (unsigned char)(value >> 16);
    p[2] = (unsigned char)(value >> 8);
    p[3] = (unsigned char)value;
}

static uint64_t read64(const unsigned char *p)
{
    return ((uint64_t)read32(p) << 32) | read32(p + 4);
}

static void write64(unsigned char *p, uint64_t value)
{
    write32(p, (uint32_t)(value >> 32));
    write32(p + 4, (uint32_t)value);
}

static int valid_stop_reason(const struct ajiu_stop_reason *reason)
{
    return reason != NULL && reason->reason >= AJIU_STOP_CONTROL_STOP &&
        reason->reason <= AJIU_STOP_SUPERVISION_ERROR &&
        (reason->signal_number == 0 || reason->signal_number == 1 ||
         reason->signal_number == 2 || reason->signal_number == 15) &&
        reason->error_number <= 4095U && reason->sender_pid <= INT_MAX;
}

int ajiu_encode_stop_reason(unsigned char bytes[AJIU_STOP_REASON_BYTES],
                            const struct ajiu_stop_reason *reason)
{
    if (bytes == NULL || !valid_stop_reason(reason)) { errno = EPROTO; return -1; }
    write32(bytes, reason->reason);
    write32(bytes + 4, reason->signal_number);
    write32(bytes + 8, reason->error_number);
    write32(bytes + 12, reason->sender_pid);
    return 0;
}

int ajiu_decode_stop_reason(const unsigned char *bytes, size_t length,
                            struct ajiu_stop_reason *reason)
{
    if (bytes == NULL || reason == NULL || length != AJIU_STOP_REASON_BYTES) { errno = EPROTO; return -1; }
    struct ajiu_stop_reason decoded = { read32(bytes), read32(bytes + 4), read32(bytes + 8), read32(bytes + 12) };
    if (!valid_stop_reason(&decoded)) { errno = EPROTO; return -1; }
    *reason = decoded;
    return 0;
}

static int valid_write_id(uint64_t id)
{
    return id != 0 && id <= INT64_MAX;
}

int ajiu_validate_write_component(const unsigned char *component, size_t length)
{
    if (!component || length == 0 || length > AJIU_WRITE_COMPONENT_MAX_BYTES ||
        (length == 1 && component[0] == '.') ||
        (length == 2 && component[0] == '.' && component[1] == '.'))
        goto invalid;
    for (size_t i = 0; i < length;) {
        unsigned char c = component[i++];
        uint32_t codepoint, minimum;
        size_t remaining;
        if (c < 0x80) { codepoint = c; minimum = 0; remaining = 0; }
        else if (c >= 0xc2 && c <= 0xdf) { codepoint = c & 0x1f; minimum = 0x80; remaining = 1; }
        else if (c >= 0xe0 && c <= 0xef) { codepoint = c & 0x0f; minimum = 0x800; remaining = 2; }
        else if (c >= 0xf0 && c <= 0xf4) { codepoint = c & 0x07; minimum = 0x10000; remaining = 3; }
        else goto invalid;
        if (remaining > length - i) goto invalid;
        while (remaining--) {
            c = component[i++];
            if ((c & 0xc0) != 0x80) goto invalid;
            codepoint = (codepoint << 6) | (c & 0x3f);
        }
        if (codepoint < minimum || codepoint > 0x10ffff ||
            (codepoint >= 0xd800 && codepoint <= 0xdfff) ||
            codepoint <= 0x1f || (codepoint >= 0x7f && codepoint <= 0x9f) ||
            codepoint == '/' || codepoint == '\\' ||
            (codepoint >= 0x202a && codepoint <= 0x202e) ||
            (codepoint >= 0x2066 && codepoint <= 0x2069))
            goto invalid;
    }
    return 0;
invalid:
    errno = EPROTO;
    return -1;
}

static int valid_write_path(const unsigned char *path, size_t length)
{
    if (!path || length < AJIU_WRITE_PATH_MIN_BYTES || length > AJIU_WRITE_PATH_MAX_BYTES || path[0] != '/')
        return 0;
    size_t start = 1;
    for (size_t i = start; i <= length; ++i) {
        if (i == length || path[i] == '/') {
            if (ajiu_validate_write_component(path + start, i - start) < 0)
                return 0;
            start = i + 1;
        }
    }
    return 1;
}

static int valid_write_review(const struct ajiu_write_review *r)
{
    if (!r || !valid_write_id(r->id) || r->offset > INT64_MAX)
        return 0;
    switch (r->op) {
    case AJIU_WRITE_PWRITE:
        if (r->size == 0 || r->size > AJIU_WRITE_MAX_SIZE || r->offset > (uint64_t)INT64_MAX - r->size)
            return 0;
        break;
    case AJIU_WRITE_TRUNCATE:
        if (r->size != 0) return 0;
        break;
    default: return 0;
    }
    return valid_write_path(r->path, r->path_length);
}

static int valid_write_review_length(size_t length)
{
    return length >= AJIU_WRITE_REVIEW_FIXED_BYTES + AJIU_WRITE_PATH_MIN_BYTES &&
           length <= AJIU_WRITE_REVIEW_FIXED_BYTES + AJIU_WRITE_PATH_MAX_BYTES;
}

int ajiu_encode_write_review(unsigned char *bytes, size_t capacity,
                             const struct ajiu_write_review *review, size_t *length)
{
    if (!bytes || !length || !valid_write_review(review)) { errno = EPROTO; return -1; }
    size_t n = AJIU_WRITE_REVIEW_FIXED_BYTES + review->path_length;
    if (capacity < n) { errno = EMSGSIZE; return -1; }
    memmove(bytes + AJIU_WRITE_REVIEW_FIXED_BYTES, review->path, review->path_length);
    write64(bytes, review->id);
    bytes[8] = review->op;
    write64(bytes + 9, review->offset);
    write32(bytes + 17, review->size);
    *length = n;
    return 0;
}

int ajiu_decode_write_review(const unsigned char *bytes, size_t length, struct ajiu_write_review *review)
{
    if (!bytes || !review || !valid_write_review_length(length)) { errno = EPROTO; return -1; }
    struct ajiu_write_review r = {
        .id = read64(bytes), .op = bytes[8], .offset = read64(bytes + 9), .size = read32(bytes + 17),
        .path = bytes + AJIU_WRITE_REVIEW_FIXED_BYTES, .path_length = length - AJIU_WRITE_REVIEW_FIXED_BYTES
    };
    if (!valid_write_review(&r)) { errno = EPROTO; return -1; }
    *review = r;
    return 0;
}

static int valid_write_decision(const struct ajiu_write_decision *d)
{
    return d && valid_write_id(d->id) && (d->allow_once == AJIU_WRITE_DENY || d->allow_once == AJIU_WRITE_ALLOW_ONCE);
}

int ajiu_encode_write_decision(unsigned char bytes[AJIU_WRITE_DECISION_BYTES], const struct ajiu_write_decision *decision)
{
    if (!bytes || !valid_write_decision(decision)) { errno = EPROTO; return -1; }
    write64(bytes, decision->id);
    bytes[8] = decision->allow_once;
    return 0;
}

static int parse_write_decision(const unsigned char *bytes, size_t length, struct ajiu_write_decision *decision)
{
    if (!bytes || length != AJIU_WRITE_DECISION_BYTES) { errno = EPROTO; return -1; }
    struct ajiu_write_decision d = { .id = read64(bytes), .allow_once = bytes[8] };
    if (!valid_write_decision(&d)) { errno = EPROTO; return -1; }
    *decision = d;
    return 0;
}

int ajiu_decode_write_decision(const unsigned char *bytes, size_t length, uint64_t expected_id,
                               struct ajiu_write_decision *decision)
{
    struct ajiu_write_decision d;
    if (!decision || parse_write_decision(bytes, length, &d) < 0 || d.id != expected_id) { errno = EPROTO; return -1; }
    *decision = d;
    return 0;
}

static int valid_header(uint16_t type, uint32_t length)
{
    if (length > AJIU_MAX_FRAME_BYTES)
        return 0;
    switch (type) {
    case AJIU_LAUNCH: return length > 0;
    case AJIU_GO:
    case AJIU_STDIN_EOF:
    case AJIU_HEARTBEAT:
    case AJIU_STOP: return length == 0;
    case AJIU_STDIN:
    case AJIU_STDOUT:
    case AJIU_STDERR: return length <= AJIU_MAX_DATA_BYTES;
    case AJIU_RESIZE: return length == 4;
    case AJIU_WATCH:
    case AJIU_SIGNAL: return length == 1;
    case AJIU_STATS: return length == 32;
    case AJIU_READY: return length == 32;
    case AJIU_EXIT: return length == 8;
    case AJIU_CLEANUP: return length == 1;
    case AJIU_ERROR: return length > 0 && length <= 1024;
    case AJIU_STOP_REASON: return length == AJIU_STOP_REASON_BYTES;
    case AJIU_WRITE_REVIEW: return valid_write_review_length(length);
    case AJIU_WRITE_DECISION: return length == AJIU_WRITE_DECISION_BYTES;
    default: return 0;
    }
}

int ajiu_decode_header(const unsigned char *bytes, size_t length, struct ajiu_frame_header *header)
{
    if (bytes == NULL || header == NULL || length != AJIU_HEADER_BYTES ||
        memcmp(bytes, magic, sizeof(magic)) != 0 || read16(bytes + 4) != AJIU_PROTOCOL_VERSION) {
        errno = EPROTO;
        return -1;
    }
    uint16_t type = read16(bytes + 6);
    uint32_t size = read32(bytes + 8);
    if (!valid_header(type, size)) {
        errno = EPROTO;
        return -1;
    }
    header->type = type;
    header->length = size;
    return 0;
}

int ajiu_encode_header(unsigned char bytes[AJIU_HEADER_BYTES], uint16_t type, uint32_t length)
{
    if (bytes == NULL || !valid_header(type, length)) {
        errno = EPROTO;
        return -1;
    }
    memcpy(bytes, magic, sizeof(magic));
    bytes[4] = 0;
    bytes[5] = AJIU_PROTOCOL_VERSION;
    bytes[6] = (unsigned char)(type >> 8);
    bytes[7] = (unsigned char)type;
    bytes[8] = (unsigned char)(length >> 24);
    bytes[9] = (unsigned char)(length >> 16);
    bytes[10] = (unsigned char)(length >> 8);
    bytes[11] = (unsigned char)length;
    return 0;
}

int ajiu_validate_frame_body(uint16_t type, const unsigned char *body, uint32_t length)
{
    if (!valid_header(type, length) || (!body && length != 0)) { errno = EPROTO; return -1; }
    switch (type) {
    case AJIU_WATCH: if (body[0] <= 1) return 0; errno = EPROTO; return -1;
    case AJIU_STOP_REASON: {
        struct ajiu_stop_reason reason;
        return ajiu_decode_stop_reason(body, length, &reason);
    }
    case AJIU_WRITE_REVIEW: {
        struct ajiu_write_review review;
        return ajiu_decode_write_review(body, length, &review);
    }
    case AJIU_WRITE_DECISION: {
        struct ajiu_write_decision decision;
        return parse_write_decision(body, length, &decision);
    }
    default: return 0;
    }
}

int ajiu_validate_input(enum ajiu_protocol_phase phase, const struct ajiu_frame_header *header,
                        const unsigned char *body)
{
    if (header == NULL || !valid_header(header->type, header->length) ||
        (header->length != 0 && body == NULL))
        goto invalid;
    if (phase == AJIU_PHASE_INITIAL && header->type == AJIU_LAUNCH)
        return 0;
    if (phase == AJIU_PHASE_PREPARED && header->type == AJIU_GO)
        return 0;
    if ((phase == AJIU_PHASE_PREPARED || phase == AJIU_PHASE_RUNNING) &&
        (header->type == AJIU_HEARTBEAT || header->type == AJIU_STOP))
        return 0;
    if (phase == AJIU_PHASE_RUNNING) {
        switch (header->type) {
        case AJIU_STDIN:
        case AJIU_STDIN_EOF:
            return 0;
        case AJIU_WATCH:
            if (body[0] <= 1) return 0;
            break;
        case AJIU_RESIZE:
            if (read16(body) > 0 && read16(body) <= 4096 && read16(body + 2) > 0 && read16(body + 2) <= 4096)
                return 0;
            break;
        case AJIU_SIGNAL:
            if (body[0] == 2 || body[0] == 15 || body[0] == 1)
                return 0;
            break;
        default:
            break;
        }
    }
invalid:
    errno = EPROTO;
    return -1;
}
