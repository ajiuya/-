#ifndef AJIU_RUNTIME_LAUNCH_H
#define AJIU_RUNTIME_LAUNCH_H

#include "runtime_protocol.h"

#include <stddef.h>
#include <stdint.h>

#define AJIU_LAUNCH_TOKEN_BYTES 32U
#define AJIU_LAUNCH_MAX_GROUPS 32U
#define AJIU_LAUNCH_MAX_ARGS 256U
#define AJIU_LAUNCH_MAX_ENV 256U
#define AJIU_LAUNCH_MAX_MOUNTS 32U
#define AJIU_LAUNCH_MAX_HOST_MOUNTS 8U
#define AJIU_HOST_TARGET_PREFIX "/mnt/host/"
#define AJIU_HOST_ROOT_TARGET "/mnt/host/root"
#define AJIU_LAUNCH_MAX_PATH 4096U
#define AJIU_LAUNCH_MAX_STRING 65536U

enum ajiu_io_mode { AJIU_IO_STDIO = 0, AJIU_IO_PTY = 1 };
enum ajiu_mount_kind { AJIU_MOUNT_DIRECTORY = 1, AJIU_MOUNT_FILE = 2, AJIU_MOUNT_HOST_ROOT_DIRECTORY = 3 };

struct ajiu_launch_mount {
    uint32_t kind, read_only;
    uint64_t source_dev, source_ino;
    char *source_path, *target_path;
};

#define AJIU_REVIEW_MAGIC UINT32_C(0x52564631)
#define AJIU_HOST_DIRECTORY_MAGIC UINT32_C(0x48564631)
#define AJIU_HOST_DIRECTORY_POLICY_VERSION 1U
#define AJIU_HOST_DIRECTORY_TARGET "/run/ajiu-host"
#define AJIU_REVIEW_HOSTS_PATH "/system/etc/hosts"
#define AJIU_REVIEW_FIXTURES "chroot-review-fixtures"
enum ajiu_review_source { AJIU_SOURCE_NONE, AJIU_SOURCE_HOSTS, AJIU_SOURCE_FIXTURE, AJIU_SOURCE_HOST_DIRECTORY };
struct ajiu_launch_review {
    enum ajiu_review_source source;
    uint32_t mode;
    uint64_t parent_dev, parent_ino, file_dev, file_ino;
    char *display_path;
    char package[16], nonce[25];
};

struct ajiu_launch {
    unsigned char token[AJIU_LAUNCH_TOKEN_BYTES];
    uint32_t uid, gid, group_count, groups[AJIU_LAUNCH_MAX_GROUPS];
    uint32_t io_mode, lease_ms, command_timeout_ms;
    uint64_t rootfs_dev, rootfs_ino;
    char *instance_id, *launch_id, *owner_identity, *cwd;
    uint32_t argc, envc, mountc;
    char *argv[AJIU_LAUNCH_MAX_ARGS + 1];
    char *env[AJIU_LAUNCH_MAX_ENV + 1];
    struct ajiu_launch_mount mounts[AJIU_LAUNCH_MAX_MOUNTS];
    struct ajiu_launch_review review;
};

struct ajiu_launch_session {
    enum ajiu_protocol_phase phase;
    unsigned int launch_seen, go_seen, stdin_closed;
};

int ajiu_launch_group_allowed(uint32_t uid, uint32_t group);
const char *ajiu_launch_host_name(const struct ajiu_launch_mount *mount);
const char *ajiu_launch_storage_relative(uint32_t uid, const char *source);
int ajiu_launch_target_allowed(const struct ajiu_launch_mount *mount);
int ajiu_launch_source_allowed(const struct ajiu_launch *launch,
                              const struct ajiu_launch_mount *mount);
int ajiu_launch_parse(const unsigned char *bytes, size_t length, struct ajiu_launch *launch);
void ajiu_launch_free(struct ajiu_launch *launch);
void ajiu_launch_session_init(struct ajiu_launch_session *session);
int ajiu_launch_session_accept(struct ajiu_launch_session *session,
                               const struct ajiu_frame_header *header,
                               const unsigned char *body, struct ajiu_launch *launch);

#endif
