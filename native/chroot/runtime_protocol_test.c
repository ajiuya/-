#include "runtime_protocol.h"

#include <errno.h>
#include <stdio.h>
#include <string.h>
#ifdef AJIU_PROTOCOL_TEST_IO
#include <fcntl.h>
#include <unistd.h>
#endif

#define CHECK(condition) do { \
    if (!(condition)) { \
        fprintf(stderr, "Protocol check failed at line %d: %s\n", __LINE__, #condition); \
        return 1; \
    } \
    ++checks; \
} while (0)

static int checks;

static const unsigned char pwrite_frame[] = {
    'A','J','C','R', 0,1, 0,135, 0,0,0,31,
    1,2,3,4,5,6,7,8, 1, 0x10,0x20,0x30,0x40,0x50,0x60,0x70,0x80, 0,0,0x12,0x34,
    '/','A',' ','b','/','x','-','_','.','9'
};
static const unsigned char truncate_frame[] = {
    'A','J','C','R', 0,1, 0,135, 0,0,0,23,
    0,0,0,0,0,0,0,1, 2, 0x7f,0xff,0xff,0xff,0xff,0xff,0xff,0xff, 0,0,0,0, '/','z'
};
static const unsigned char utf8_frame[] = {
    'A','J','C','R', 0,1, 0,135, 0,0,0,40,
    1,2,3,4,5,6,7,8, 1, 0x10,0x20,0x30,0x40,0x50,0x60,0x70,0x80, 0,0,0x12,0x34,
    '/',0xe4,0xb8,0xad,0xe6,0x96,0x87,'/',0xf0,0x9f,0x98,0x80,0xf0,0xa0,0x80,0x80,'e',0xcc,0x81
};
static const unsigned char decision_frame[] = {
    'A','J','C','R', 0,1, 0,9, 0,0,0,9, 1,2,3,4,5,6,7,8, 1
};

static int review_vector(const unsigned char *frame, size_t n, const struct ajiu_write_review *want)
{
    unsigned char encoded[AJIU_HEADER_BYTES + AJIU_WRITE_REVIEW_FIXED_BYTES + AJIU_WRITE_PATH_MAX_BYTES];
    struct ajiu_frame_header h;
    struct ajiu_write_review got;
    size_t written = 0;
    const unsigned char *body = frame + AJIU_HEADER_BYTES;
    CHECK(ajiu_decode_header(frame, AJIU_HEADER_BYTES, &h) == 0 && h.type == AJIU_WRITE_REVIEW && h.length == n - AJIU_HEADER_BYTES);
    CHECK(ajiu_decode_write_review(body, h.length, &got) == 0);
    CHECK(got.id == want->id && got.op == want->op && got.offset == want->offset && got.size == want->size);
    CHECK(got.path_length == want->path_length && memcmp(got.path, want->path, got.path_length) == 0);
    CHECK(ajiu_encode_write_review(encoded + AJIU_HEADER_BYTES, n - AJIU_HEADER_BYTES - 1, want, &written) == -1 && errno == EMSGSIZE);
    CHECK(ajiu_encode_write_review(encoded + AJIU_HEADER_BYTES, n - AJIU_HEADER_BYTES, want, &written) == 0 && written == h.length);
    CHECK(ajiu_encode_header(encoded, AJIU_WRITE_REVIEW, (uint32_t)written) == 0 && memcmp(encoded, frame, n) == 0);
    for (int phase = AJIU_PHASE_INITIAL; phase <= AJIU_PHASE_CLOSED; ++phase)
        CHECK(ajiu_validate_input(phase, &h, body) == -1 && errno == EPROTO);
    return 0;
}

static void put_be(unsigned char *p, size_t width, uint64_t value)
{
    while (width) { p[--width] = (unsigned char)value; value >>= 8; }
}

static int review_case(const struct ajiu_write_review *r, int valid)
{
    unsigned char body[AJIU_WRITE_REVIEW_FIXED_BYTES + AJIU_WRITE_PATH_MAX_BYTES + 1], encoded[sizeof(body)];
    size_t n = AJIU_WRITE_REVIEW_FIXED_BYTES + r->path_length, written = 0;
    struct ajiu_write_review got = { .id = 0 };
    CHECK(n <= sizeof(body));
    put_be(body, 8, r->id);
    body[8] = r->op;
    put_be(body + 9, 8, r->offset);
    put_be(body + 17, 4, r->size);
    memcpy(body + AJIU_WRITE_REVIEW_FIXED_BYTES, r->path, r->path_length);
    CHECK((ajiu_encode_write_review(encoded, sizeof(encoded), r, &written) == 0) == valid);
    CHECK((ajiu_decode_write_review(body, n, &got) == 0) == valid);
    CHECK((ajiu_validate_frame_body(AJIU_WRITE_REVIEW, body, (uint32_t)n) == 0) == valid);
    if (valid) {
        CHECK(written == n && memcmp(encoded, body, n) == 0);
        CHECK(got.id == r->id && got.op == r->op && got.offset == r->offset && got.size == r->size);
        CHECK(got.path_length == r->path_length && memcmp(got.path, r->path, r->path_length) == 0);
    } else CHECK(written == 0 && got.id == 0);
    return 0;
}

static int write_reviews(void)
{
    struct ajiu_write_review r = {
        UINT64_C(0x0102030405060708), AJIU_WRITE_PWRITE, UINT64_C(0x1020304050607080), 0x1234,
        (const unsigned char *)"/A b/x-_.9", 10
    };
    CHECK(review_vector(pwrite_frame, sizeof(pwrite_frame), &r) == 0);
    r.path = (const unsigned char *)"/\xe4\xb8\xad\xe6\x96\x87/\xf0\x9f\x98\x80\xf0\xa0\x80\x80" "e\xcc\x81";
    r.path_length = 19;
    CHECK(review_vector(utf8_frame, sizeof(utf8_frame), &r) == 0);
    r = (struct ajiu_write_review){ 1, AJIU_WRITE_TRUNCATE, INT64_MAX, 0, (const unsigned char *)"/z", 2 };
    CHECK(review_vector(truncate_frame, sizeof(truncate_frame), &r) == 0);
    static const struct { uint64_t id; uint8_t op; uint64_t offset; uint32_t size; int valid; } cases[] = {
        {0,1,0,1,0}, {(uint64_t)INT64_MAX + 1,1,0,1,0}, {UINT64_MAX,2,0,0,0},
        {1,0,0,1,0}, {1,3,0,1,0}, {1,255,0,0,0}, {1,1,0,0,0}, {1,1,0,65537,0}, {1,1,0,UINT32_MAX,0},
        {1,1,INT64_MAX,1,0}, {1,1,INT64_MAX - 65535,65536,0}, {1,1,UINT64_MAX,1,0},
        {1,2,(uint64_t)INT64_MAX + 1,0,0}, {1,2,0,1,0}, {1,2,0,0,1}, {1,1,0,1,1},
        {INT64_MAX,1,INT64_MAX - 65536,65536,1}, {INT64_MAX,1,INT64_MAX - 1,1,1}
    };
    for (size_t i = 0; i < sizeof(cases)/sizeof(cases[0]); ++i) {
        r.id = cases[i].id; r.op = cases[i].op; r.offset = cases[i].offset; r.size = cases[i].size;
        CHECK(review_case(&r, cases[i].valid) == 0);
    }
    const char *bad[] = { "", "/", "aa", "//a", "/a//b", "/a/", "/.", "/..", "/a/../b", "/a/./b", "/a/..", "/a/." };
    for (size_t i = 0; i < sizeof(bad)/sizeof(bad[0]); ++i) {
        r.path = (const unsigned char *)bad[i]; r.path_length = strlen(bad[i]);
        CHECK(review_case(&r, 0) == 0);
    }
    unsigned char sample[] = "/a?b";
    r.path = sample; r.path_length = sizeof(sample) - 1;
    for (int c = 0; c <= 255; ++c) {
        sample[2] = (unsigned char)c;
        CHECK(review_case(&r, c >= 0x20 && c <= 0x7e && c != '\\') == 0);
    }
    unsigned char path[4096];
    memset(path, 'x', sizeof(path));
    for (size_t i = 0; i < sizeof(path); i += 256) path[i] = '/';
    r.path = path; r.path_length = 4095;
    CHECK(review_case(&r, 1) == 0);
    r.path_length = 4096;
    CHECK(review_case(&r, 0) == 0);
    path[256] = 'x'; r.path_length = 256;
    CHECK(review_case(&r, 1) == 0);
    r.path_length = 257;
    CHECK(review_case(&r, 0) == 0);
    return 0;
}

static int utf8_paths(void)
{
    struct ajiu_write_review r = { 1, AJIU_WRITE_PWRITE, 0, 1, NULL, 0 };
    static const char *valid[] = {
        "/\xe4\xb8\xad\xe6\x96\x87/\xe6\x96\x87\xe4\xbb\xb6.txt",
        "/emoji \xf0\x9f\x98\x80/\xf0\xa0\x80\x80",
        "/e\xcc\x81/\xc3\xa9", "/'\"`;$() &|<>*?[]{}!#~=",
        "/\xc2\xa0/\xdf\xbf/\xe0\xa0\x80/\xed\x9f\xbf/\xee\x80\x80/\xef\xbf\xbd/\xef\xbf\xbf",
        "/\xf0\x90\x80\x80/\xf4\x8f\xbf\xbf", "/\xe2\x80\xa9/\xe2\x80\xaf/\xe2\x81\xa5/\xe2\x81\xaa"
    };
    for (size_t i = 0; i < sizeof(valid)/sizeof(valid[0]); ++i) {
        r.path = (const unsigned char *)valid[i]; r.path_length = strlen(valid[i]);
        CHECK(review_case(&r, 1) == 0);
    }
    static const struct { unsigned char bytes[6]; size_t n; } invalid[] = {
        {{0x80},1}, {{0xbf},1}, {{0xc0,0x80},2}, {{0xc0,0xaf},2}, {{0xc1,0xbf},2},
        {{0xc2},1}, {{0xc2,0x20},2}, {{0xdf,0xff},2},
        {{0xe0,0x80,0x80},3}, {{0xe0,0x9f,0xbf},3}, {{0xe0,0xa0},2},
        {{0xe1,0x80},2}, {{0xe1,0x80,0x20},3}, {{0xed,0xa0,0x80},3}, {{0xed,0xaf,0xbf},3},
        {{0xed,0xb0,0x80},3}, {{0xed,0xbf,0xbf},3}, {{0xef,0xbf},2},
        {{0xf0,0x80,0x80,0xaf},4}, {{0xf0,0x8f,0xbf,0xbf},4}, {{0xf0,0x90,0x80},3},
        {{0xf1,0x80,0x20,0x80},4}, {{0xf4,0x90,0x80,0x80},4}, {{0xf4,0xbf,0xbf,0xbf},4},
        {{0xf5,0x80,0x80,0x80},4}, {{0xf8,0x88,0x80,0x80,0x80},5},
        {{0xfc,0x84,0x80,0x80,0x80,0x80},6}, {{0xfe},1}, {{0xff},1},
        {{0xc2,0xa0,0x80},3}, {{0xed,0xa0,0xbd,0xed,0xb8,0x80},6}
    };
    unsigned char path[AJIU_WRITE_PATH_MAX_BYTES + 1];
    r.path = path;
    for (size_t i = 0; i < sizeof(invalid)/sizeof(invalid[0]); ++i) {
        CHECK(ajiu_validate_write_component(invalid[i].bytes, invalid[i].n) == -1 && errno == EPROTO);
        path[0] = '/'; memcpy(path + 1, invalid[i].bytes, invalid[i].n);
        r.path_length = invalid[i].n + 1;
        CHECK(review_case(&r, 0) == 0);
        path[1] = 'a'; memcpy(path + 2, invalid[i].bytes, invalid[i].n); path[invalid[i].n + 2] = 'b';
        r.path_length = invalid[i].n + 3;
        CHECK(review_case(&r, 0) == 0);
    }
    path[0] = '/'; path[1] = 0xc2;
    r.path_length = 3;
    for (unsigned int c = 0x80; c <= 0x9f; ++c) {
        path[2] = (unsigned char)c;
        CHECK(review_case(&r, 0) == 0);
    }
    path[1] = 0xe2; r.path_length = 4;
    for (unsigned int c = 0x202a; c <= 0x2069; ++c) {
        if (c > 0x202e && c < 0x2066) continue;
        path[2] = (unsigned char)(0x80 | ((c >> 6) & 0x3f)); path[3] = (unsigned char)(0x80 | (c & 0x3f));
        CHECK(review_case(&r, 0) == 0);
    }
    path[0] = '/';
    for (size_t i = 1; i < 256; i += 3) memcpy(path + i, "\xe4\xb8\xad", 3);
    r.path_length = 256;
    CHECK(review_case(&r, 1) == 0);
    CHECK(ajiu_validate_write_component(path + 1, 255) == 0);
    path[256] = 'x'; r.path_length = 257;
    CHECK(review_case(&r, 0) == 0);
    CHECK(ajiu_validate_write_component(path + 1, 256) == -1 && errno == EPROTO);
    for (size_t i = 1; i < 253; i += 4) memcpy(path + i, "\xf0\x9f\x98\x80", 4);
    memset(path + 253, 'x', 4); r.path_length = 256;
    CHECK(review_case(&r, 1) == 0);
    r.path_length = 257;
    CHECK(review_case(&r, 0) == 0);
    memset(path, 'x', sizeof(path));
    for (size_t block = 0; block < 16; ++block) {
        path[block * 256] = '/';
        size_t count = block == 15 ? 84 : 85;
        for (size_t i = 0; i < count; ++i) memcpy(path + block * 256 + 1 + i * 3, "\xe4\xb8\xad", 3);
    }
    r.path_length = 4095;
    CHECK(review_case(&r, 1) == 0);
    r.path_length = 4096;
    CHECK(review_case(&r, 0) == 0);
    CHECK(ajiu_validate_write_component(NULL, 1) == -1 && errno == EPROTO);
    static const char *bad_components[] = { "", ".", "..", "a/b", "a\\b" };
    for (size_t i = 0; i < sizeof(bad_components)/sizeof(bad_components[0]); ++i)
        CHECK(ajiu_validate_write_component((const unsigned char *)bad_components[i], strlen(bad_components[i])) == -1 && errno == EPROTO);
    return 0;
}

static int review_path_snapshot(void)
{
    unsigned char path[] = "/\xe4\xb8\xad\xe6\x96\x87/\xf0\x9f\x98\x80\xf0\xa0\x80\x80" "e\xcc\x81";
    unsigned char body[sizeof(utf8_frame) - AJIU_HEADER_BYTES];
    struct ajiu_write_review r = {
        UINT64_C(0x0102030405060708), AJIU_WRITE_PWRITE, UINT64_C(0x1020304050607080), 0x1234, path, sizeof(path) - 1
    }, got;
    size_t written = 0;
    CHECK(ajiu_encode_write_review(body, sizeof(body), &r, &written) == 0 && written == sizeof(body));
    memset(path, 0, sizeof(path));
    CHECK(memcmp(body, utf8_frame + AJIU_HEADER_BYTES, sizeof(body)) == 0);
    CHECK(ajiu_decode_write_review(body, sizeof(body), &got) == 0);
    CHECK(ajiu_encode_write_review(body, sizeof(body), &got, &written) == 0);
    CHECK(memcmp(body, utf8_frame + AJIU_HEADER_BYTES, sizeof(body)) == 0);
    return 0;
}

static int write_decisions(void)
{
    uint64_t id = UINT64_C(0x0102030405060708);
    unsigned char encoded[sizeof(decision_frame)], body[AJIU_WRITE_DECISION_BYTES];
    struct ajiu_frame_header h;
    struct ajiu_write_decision d = { id, AJIU_WRITE_ALLOW_ONCE }, got;
    CHECK(ajiu_decode_header(decision_frame, AJIU_HEADER_BYTES, &h) == 0 && h.type == AJIU_WRITE_DECISION && h.length == 9);
    CHECK(ajiu_encode_write_decision(encoded + AJIU_HEADER_BYTES, &d) == 0);
    CHECK(ajiu_encode_header(encoded, AJIU_WRITE_DECISION, h.length) == 0 && memcmp(encoded, decision_frame, sizeof(encoded)) == 0);
    for (int flag = 0; flag <= 1; ++flag) {
        d.allow_once = (uint8_t)flag;
        CHECK(ajiu_encode_write_decision(body, &d) == 0 && memcmp(body, decision_frame + AJIU_HEADER_BYTES, 8) == 0 && body[8] == flag);
        CHECK(ajiu_decode_write_decision(body, sizeof(body), id, &got) == 0 && got.id == id && got.allow_once == flag);
        got.id = 0;
        CHECK(ajiu_decode_write_decision(body, sizeof(body), id + 1, &got) == -1 && errno == EPROTO && got.id == 0);
        CHECK(ajiu_decode_write_decision(body, sizeof(body), 0, &got) == -1);
        for (int phase = AJIU_PHASE_INITIAL; phase <= AJIU_PHASE_CLOSED; ++phase)
            CHECK(ajiu_validate_input(phase, &h, body) == -1 && errno == EPROTO);
    }
    const uint64_t ids[] = { 0, 1, INT64_MAX, (uint64_t)INT64_MAX + 1, UINT64_MAX };
    const uint8_t choices[] = { 0, 1, 2, 0x80, 0xff };
    for (size_t i = 0; i < sizeof(ids)/sizeof(ids[0]); ++i) {
        for (size_t j = 0; j < sizeof(choices); ++j) {
            d = (struct ajiu_write_decision){ ids[i], choices[j] };
            put_be(body, 8, d.id); body[8] = d.allow_once;
            int valid = (i == 1 || i == 2) && j < 2;
            CHECK((ajiu_decode_write_decision(body, sizeof(body), d.id, &got) == 0) == valid);
            CHECK((ajiu_validate_frame_body(AJIU_WRITE_DECISION, body, sizeof(body)) == 0) == valid);
            CHECK((ajiu_encode_write_decision(encoded, &d) == 0) == valid);
        }
    }
    return 0;
}

static int review_lengths(void)
{
    static const struct { uint16_t type; uint32_t n; int valid; } cases[] = {
        {135,0,0}, {135,22,0}, {135,23,1}, {135,4116,1}, {135,4117,0}, {135,UINT32_MAX,0},
        {9,0,0}, {9,8,0}, {9,9,1}, {9,10,0}, {9,UINT32_MAX,0}
    };
    struct ajiu_frame_header h;
    unsigned char header[AJIU_HEADER_BYTES];
    for (size_t i = 0; i < sizeof(cases)/sizeof(cases[0]); ++i) {
        memcpy(header, pwrite_frame, sizeof(header));
        put_be(header + 6, 2, cases[i].type); put_be(header + 8, 4, cases[i].n);
        CHECK((ajiu_decode_header(header, sizeof(header), &h) == 0) == cases[i].valid);
        CHECK((ajiu_encode_header(header, cases[i].type, cases[i].n) == 0) == cases[i].valid);
        if (!cases[i].valid) {
            struct ajiu_write_review r;
            struct ajiu_write_decision d;
            if (cases[i].type == AJIU_WRITE_REVIEW) CHECK(ajiu_decode_write_review(pwrite_frame + AJIU_HEADER_BYTES, cases[i].n, &r) == -1);
            else CHECK(ajiu_decode_write_decision(decision_frame + AJIU_HEADER_BYTES, cases[i].n, 1, &d) == -1);
        }
    }
    return 0;
}

#ifdef AJIU_PROTOCOL_TEST_IO
/* The base codec test also builds without runtime_protocol_io.c. */
static int io_vector(const unsigned char *wire, size_t n, int valid)
{
    unsigned char buf[AJIU_HEADER_BYTES + AJIU_WRITE_REVIEW_FIXED_BYTES + AJIU_WRITE_PATH_MAX_BYTES];
    struct ajiu_frame_header h = { 0, 0 };
    uint32_t length = (uint32_t)(n - AJIU_HEADER_BYTES);
    int p[2];
    CHECK(pipe(p) == 0);
    CHECK(fcntl(p[0], F_SETFL, O_NONBLOCK) == 0 && fcntl(p[1], F_SETFL, O_NONBLOCK) == 0);
    int rc = ajiu_write_frame(p[1], wire[7], wire + AJIU_HEADER_BYTES, length, 100);
    if (valid) {
        CHECK(rc == 0 && read(p[0], buf, n) == (ssize_t)n && memcmp(buf, wire, n) == 0);
    } else CHECK(rc == -1 && errno == EPROTO);
    CHECK(read(p[0], buf, 1) == -1 && errno == EAGAIN);
    CHECK(write(p[1], wire, n) == (ssize_t)n && close(p[1]) == 0);
    rc = ajiu_read_frame(p[0], &h, buf, sizeof(buf), 100);
    if (valid) CHECK(rc == 1 && h.type == wire[7] && h.length == length && memcmp(buf, wire + AJIU_HEADER_BYTES, length) == 0);
    else CHECK(rc == -1 && errno == EPROTO && h.type == 0);
    CHECK(close(p[0]) == 0);
    return 0;
}

static int review_io(void)
{
    CHECK(io_vector(pwrite_frame, sizeof(pwrite_frame), 1) == 0);
    CHECK(io_vector(utf8_frame, sizeof(utf8_frame), 1) == 0);
    unsigned char invalid_utf8[sizeof(utf8_frame)];
    memcpy(invalid_utf8, utf8_frame, sizeof(invalid_utf8)); invalid_utf8[AJIU_HEADER_BYTES + AJIU_WRITE_REVIEW_FIXED_BYTES + 1] = 0xc0;
    CHECK(io_vector(invalid_utf8, sizeof(invalid_utf8), 0) == 0);
    CHECK(io_vector(truncate_frame, sizeof(truncate_frame), 1) == 0);
    CHECK(io_vector(decision_frame, sizeof(decision_frame), 1) == 0);
    unsigned char review[sizeof(pwrite_frame)], decision[sizeof(decision_frame)];
    memcpy(review, pwrite_frame, sizeof(review)); review[sizeof(review) - 1] = '/';
    CHECK(io_vector(review, sizeof(review), 0) == 0);
    memcpy(decision, decision_frame, sizeof(decision)); decision[sizeof(decision) - 1] = 2;
    CHECK(io_vector(decision, sizeof(decision), 0) == 0);
    return 0;
}
#endif

int main(void)
{
    unsigned char bytes[AJIU_HEADER_BYTES];
    struct ajiu_frame_header h;
    CHECK(ajiu_encode_header(bytes, AJIU_LAUNCH, 1) == 0);
    CHECK(ajiu_decode_header(bytes, sizeof(bytes), &h) == 0 && h.type == AJIU_LAUNCH && h.length == 1);
    for (size_t size = 0; size < AJIU_HEADER_BYTES; ++size)
        CHECK(ajiu_decode_header(bytes, size, &h) == -1);
    bytes[0] = 'X';
    CHECK(ajiu_decode_header(bytes, sizeof(bytes), &h) == -1);
    bytes[0] = 'A';
    bytes[5] = 2;
    CHECK(ajiu_decode_header(bytes, sizeof(bytes), &h) == -1);
    CHECK(ajiu_encode_header(bytes, AJIU_LAUNCH, AJIU_MAX_FRAME_BYTES + 1) == -1);
    CHECK(ajiu_encode_header(bytes, AJIU_STDIN, AJIU_MAX_DATA_BYTES + 1) == -1);
    CHECK(ajiu_encode_header(bytes, AJIU_STOP, 1) == -1);
    CHECK(ajiu_encode_header(bytes, 99, 0) == -1);
    CHECK(ajiu_encode_header(bytes, AJIU_EXIT, 8) == 0);
    CHECK(ajiu_decode_header(bytes, sizeof(bytes), &h) == 0 && h.type == AJIU_EXIT && h.length == 8);
    CHECK(ajiu_validate_input(AJIU_PHASE_RUNNING, &h, bytes) == -1);
    unsigned char body[4] = { 0, 80, 0, 24 };
    h = (struct ajiu_frame_header){ AJIU_LAUNCH, 1 };
    CHECK(ajiu_validate_input(AJIU_PHASE_INITIAL, &h, body) == 0);
    CHECK(ajiu_validate_input(AJIU_PHASE_INITIAL, &h, NULL) == -1);
    CHECK(ajiu_validate_input(AJIU_PHASE_PREPARED, &h, body) == -1);
    CHECK(ajiu_validate_input(AJIU_PHASE_RUNNING, &h, body) == -1);
    CHECK(ajiu_validate_input(AJIU_PHASE_STOPPING, &h, body) == -1);
    h = (struct ajiu_frame_header){ AJIU_GO, 0 };
    CHECK(ajiu_validate_input(AJIU_PHASE_PREPARED, &h, NULL) == 0);
    CHECK(ajiu_validate_input(AJIU_PHASE_INITIAL, &h, NULL) == -1);
    CHECK(ajiu_validate_input(AJIU_PHASE_RUNNING, &h, NULL) == -1);
    h = (struct ajiu_frame_header){ AJIU_RESIZE, 4 };
    CHECK(ajiu_validate_input(AJIU_PHASE_RUNNING, &h, body) == 0);
    body[1] = 0;
    CHECK(ajiu_validate_input(AJIU_PHASE_RUNNING, &h, body) == -1);
    body[0] = 0x20;
    CHECK(ajiu_validate_input(AJIU_PHASE_RUNNING, &h, body) == -1);
    h = (struct ajiu_frame_header){ AJIU_SIGNAL, 1 };
    for (unsigned char signal = 0; signal < 32; ++signal) {
        body[0] = signal;
        CHECK((ajiu_validate_input(AJIU_PHASE_RUNNING, &h, body) == 0) ==
              (signal == 1 || signal == 2 || signal == 15));
    }
    h = (struct ajiu_frame_header){ AJIU_HEARTBEAT, 0 };
    CHECK(ajiu_validate_input(AJIU_PHASE_RUNNING, &h, NULL) == 0);
    CHECK(ajiu_validate_input(AJIU_PHASE_STOPPING, &h, NULL) == -1);
    h = (struct ajiu_frame_header){ AJIU_STOP, 0 };
    CHECK(ajiu_validate_input(AJIU_PHASE_PREPARED, &h, NULL) == 0);
    CHECK(ajiu_validate_input(AJIU_PHASE_RUNNING, &h, NULL) == 0);
    CHECK(ajiu_validate_input(AJIU_PHASE_CLOSED, &h, NULL) == -1);
    if (write_reviews() || utf8_paths() || review_path_snapshot() || write_decisions() || review_lengths()) return 1;
#ifdef AJIU_PROTOCOL_TEST_IO
    if (review_io()) return 1;
#endif
    printf("Native launch protocol checks passed: %d; no process, mount or file writes.\n", checks);
    return 0;
}
