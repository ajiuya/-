#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <errno.h>
#include <fcntl.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

static size_t diagnostic_writes;
static int diagnostic_stdout = -1, diagnostic_stderr = -1;
static ssize_t diagnostic_write(int fd, const void *bytes, size_t length);
#undef STDOUT_FILENO
#undef STDERR_FILENO
#define STDOUT_FILENO diagnostic_stdout
#define STDERR_FILENO diagnostic_stderr
#define main chroot_runtime_production_main_not_called
#define write diagnostic_write
#include "runtime_helper.c"
#undef write
#undef main
#undef STDOUT_FILENO
#undef STDERR_FILENO

static ssize_t diagnostic_write(int fd, const void *bytes, size_t length)
{
    if (fd == diagnostic_stderr) ++diagnostic_writes;
    return write(fd, bytes, length);
}

#define CHECK(value) do { if (!(value)) { fprintf(stderr, "Native diagnostic check line %d\n", __LINE__); exit(1); } ++checks; } while (0)
static unsigned int checks;

static void check_error_at(int supplied_errno, int expected_errno, bool usable,
    struct shared *shared, const char *code, const char *where)
{
    int output[2], errors[2];
    CHECK(pipe2(output, O_CLOEXEC | O_NONBLOCK) == 0);
    CHECK(pipe2(errors, O_CLOEXEC | O_NONBLOCK) == 0);
    diagnostic_stdout = output[1];
    diagnostic_stderr = errors[1];
    size_t before = diagnostic_writes;
    bool output_usable = usable;
    if (shared) {
        struct runtime runtime = { .shared = shared };
        supervision_error(&runtime, &output_usable, supplied_errno);
    } else public_error(&output_usable, code, where, supplied_errno);
    CHECK(close(output[1]) == 0 && close(errors[1]) == 0);
    diagnostic_stdout = diagnostic_stderr = -1;
    CHECK(diagnostic_writes == before + 1);
    char expected[224];
    int length = snprintf(expected, sizeof(expected), "ajiu_runtime: code=%s;stage=%s;errno=%d\n", code, where, expected_errno);
    CHECK(length > 0 && length < 256 && (size_t)length < sizeof(expected));
    char actual[256];
    ssize_t got = read(errors[0], actual, sizeof(actual));
    CHECK(got == length && !memcmp(actual, expected, (size_t)length));
    CHECK(read(errors[0], actual, 1) == 0);
    struct ajiu_frame_header header;
    unsigned char body[256];
    int frame = ajiu_read_frame(output[0], &header, body, sizeof(body), 1000);
    if (usable) {
        CHECK(frame == 1 && header.type == AJIU_ERROR);
        char expected_body[192];
        int size = snprintf(expected_body, sizeof(expected_body), "code=%s;stage=%s;errno=%d", code, where, expected_errno);
        CHECK(size > 0 && header.length == (uint32_t)size && !memcmp(body, expected_body, (size_t)size));
        CHECK(ajiu_read_frame(output[0], &header, body, sizeof(body), 1000) == 0);
    } else CHECK(frame == 0);
    CHECK(close(output[0]) == 0 && close(errors[0]) == 0);
}

static void check_error(int supplied_errno, int expected_errno, bool usable)
{
    check_error_at(supplied_errno, expected_errno, usable, NULL, "prepare_failed", "app_control_authentication");
}

static void check_supervision_errors(void)
{
    static const char *const names[] = {
        "supervision_member_stat", "supervision_member_cgroup", "supervision_member_namespace",
        "supervision_member_identity", "supervision_worker_proof", "supervision_anchors",
        "supervision_controller_identity", "supervision_finish_predicates"
    };
    struct shared shared = {0};
    CHECK(load(&shared.first_error) == 0);
    remember_failure(&shared, SUPERVISION_NONE, EACCES);
    remember_failure(&shared, (enum supervision_stage)(SUPERVISION_FINISH_PREDICATES + 1), EACCES);
    CHECK(load(&shared.first_error) == 0);
    check_error_at(ESTALE, ESTALE, true, &shared, "runtime_failed", "supervision");
    CHECK(!strcmp(supervision_stage_name((enum supervision_stage)-1), "supervision"));
    CHECK(!strcmp(supervision_stage_name((enum supervision_stage)(SUPERVISION_FINISH_PREDICATES + 1)), "supervision"));
    for (size_t i = 0; i < sizeof(names) / sizeof(*names); ++i) {
        shared = (struct shared){0};
        enum supervision_stage point = (enum supervision_stage)(i + 1);
        remember_failure(&shared, point, EACCES);
        unsigned int first = load(&shared.first_error);
        CHECK(first == ((unsigned int)point << 12 | EACCES));
        remember_failure(&shared, SUPERVISION_FINISH_PREDICATES, ESTALE);
        remember_failure(&shared, SUPERVISION_CONTROLLER_IDENTITY, EIO);
        CHECK(load(&shared.first_error) == first && !load(&shared.unsafe));
        check_error_at(ESTALE, EACCES, true, &shared, "runtime_failed", names[i]);
        if (!i) check_error_at(ESTALE, EACCES, false, &shared, "runtime_failed", names[i]);
    }
    const int invalid[] = { 0, -1, 4096 };
    for (size_t i = 0; i < sizeof(invalid) / sizeof(*invalid); ++i) {
        shared = (struct shared){0};
        remember_failure(&shared, SUPERVISION_MEMBER_STAT, invalid[i]);
        remember_failure(&shared, SUPERVISION_MEMBER_CGROUP, EACCES);
        check_error_at(ESTALE, EIO, true, &shared, "runtime_failed", "supervision_member_stat");
    }
    shared = (struct shared){0};
    remember_failure(&shared, SUPERVISION_MEMBER_CGROUP, 4095);
    check_error_at(ESTALE, 4095, true, &shared, "runtime_failed", "supervision_member_cgroup");
}

static void check_stop_diagnostic(bool usable)
{
    int output[2], errors[2];
    CHECK(pipe2(output, O_CLOEXEC | O_NONBLOCK) == 0);
    CHECK(pipe2(errors, O_CLOEXEC | O_NONBLOCK) == 0);
    diagnostic_stdout = output[1]; diagnostic_stderr = errors[1];
    struct shared shared = {0};
    remember_stop(&shared, AJIU_STOP_CONTROL_STOP, 0, 0, 0);
    size_t before = diagnostic_writes;
    errno = EACCES;
    emit_stop_reason(&shared, &usable);
    CHECK(errno == EACCES && load(&shared.stop_attempted) == (usable ? 2U : 3U));
    emit_stop_reason(&shared, &usable);
    CHECK(close(output[1]) == 0 && close(errors[1]) == 0);
    struct ajiu_frame_header header;
    unsigned char body[192];
    int rc = ajiu_read_frame(output[0], &header, body, sizeof(body), 100);
    if (usable) {
        CHECK(rc == 1 && header.type == AJIU_STOP_REASON && header.length == 16);
        struct ajiu_stop_reason decoded;
        CHECK(ajiu_decode_stop_reason(body, header.length, &decoded) == 0 && decoded.reason == AJIU_STOP_CONTROL_STOP &&
            !decoded.signal_number && !decoded.error_number && !decoded.sender_pid);
        CHECK(ajiu_read_frame(output[0], &header, body, sizeof(body), 100) == 0);
        CHECK(read(errors[0], body, sizeof(body)) == 0 && diagnostic_writes == before);
    } else {
        CHECK(rc == 0 && diagnostic_writes == before + 1);
        const char expected[] = "ajiu_runtime: stop_reason=1;signal=0;errno=0;senderPid=0;delivery=not_delivered\n";
        CHECK(read(errors[0], body, sizeof(body)) == (ssize_t)(sizeof(expected) - 1) &&
            !memcmp(body, expected, sizeof(expected) - 1));
        CHECK(read(errors[0], body, sizeof(body)) == 0);
    }
    CHECK(!load(&shared.unsafe) && !load(&shared.namespace_closed) && !load(&shared.first_error));
    CHECK(close(output[0]) == 0 && close(errors[0]) == 0);
    diagnostic_stdout = diagnostic_stderr = -1;
}

static void check_cleanup_proof_levels(void)
{
    struct shared shared = {0};
    struct runtime runtime = { .shared = &shared };
    for (int i = 0; i < ANCHORS; ++i) runtime.a[i].fd = -1;
    /* Clean state: nothing blocks cleanup and nothing needs resolving. */
    CHECK(!cleanup_blocked(&runtime) && resolve_member_proof(&runtime) == 0 && !load(&shared.members_resolved));
    /* A lost member proof blocks pid-level cleanup until resolved, and repeated guards never escalate it. */
    store(&shared.unsafe, 1);
    CHECK(cleanup_blocked(&runtime));
    errno = 0;
    CHECK(members_guard(&runtime) == -1 && errno == ESTALE);
    CHECK(load(&shared.unsafe) && !load(&shared.resource_unsafe) && !load(&shared.members_resolved));
    CHECK(load(&shared.first_error) == ((unsigned int)SUPERVISION_ANCHORS << 12 | ESTALE));
    /* Without a fresh unique-group anchor proof the member loss stays unresolved. */
    CHECK(resolve_member_proof(&runtime) == -1 && !load(&shared.members_resolved) && cleanup_blocked(&runtime));
    CHECK(!load(&shared.resource_unsafe));
    /* cgroup.kill needs only the anchor proof; when even that fails, the loss becomes resource-level. */
    CHECK(kill_group(&runtime) == -1 && errno == ESTALE && load(&shared.resource_unsafe) && cleanup_blocked(&runtime));
    /* A resolved member loss no longer blocks cleanup; a resource-level loss always does. */
    shared = (struct shared){0};
    store(&shared.unsafe, 1); store(&shared.members_resolved, 1);
    CHECK(!cleanup_blocked(&runtime) && resolve_member_proof(&runtime) == 0);
    mark_resource_unsafe(&shared);
    CHECK(load(&shared.unsafe) && cleanup_blocked(&runtime) && resolve_member_proof(&runtime) == 0);
    shared = (struct shared){0};
    mark_resource_unsafe(&shared);
    CHECK(load(&shared.unsafe) && cleanup_blocked(&runtime) && resolve_member_proof(&runtime) == -1);
    CHECK(members_guard(&runtime) == -1 && !load(&shared.members_resolved));
}

int main(void)
{
    check_cleanup_proof_levels();
    check_stop_diagnostic(true);
    check_stop_diagnostic(false);
    check_error(13, 13, true);
    check_error(4095, 4095, true);
    check_error(0, EIO, true);
    check_error(-1, EIO, true);
    check_error(4096, EIO, true);
    check_error(13, 13, false);
    check_supervision_errors();
    printf("Runtime diagnostic checks passed: %u; real bounded pipes and fixed fields only; no production main, process, mount or device operations.\n", checks);
    return 0;
}
