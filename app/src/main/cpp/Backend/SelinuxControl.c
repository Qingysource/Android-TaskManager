/* ============================================================
 * SelinuxControl.c — 直接操作 selinuxfs，读 / 切换 SELinux 模式
 * ============================================================ */

#include "SelinuxControl.h"

#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

#define TM_SELINUX_DIR "/sys/fs/selinux"
#define TM_SELINUX_ENFORCE_PATH "/sys/fs/selinux/enforce"
#define TM_SELINUX_DISABLE_PATH "/sys/fs/selinux/disable"

/** 读一个 sysfs 节点的第一个有效字符；失败时返回 false 并带回 errno。 */
static bool selinux_read_char(const char *path, char *value, int *error_out)
{
    int fd = open(path, O_RDONLY | O_CLOEXEC);

    if (fd < 0) {
        if (error_out != NULL) {
            *error_out = errno;
        }

        return false;
    }

    char buffer[8];

    ssize_t count = read(fd, buffer, sizeof(buffer) - 1);

    int saved_errno = errno;

    close(fd);

    if (count <= 0) {
        if (error_out != NULL) {
            *error_out = (count < 0) ? saved_errno : EIO;
        }

        return false;
    }

    // sysfs 常见输出是 "1\n"；只取第一个非空白字符即可
    for (ssize_t i = 0; i < count; i++) {
        if (buffer[i] != ' ' && buffer[i] != '\t'
            && buffer[i] != '\r' && buffer[i] != '\n') {

            *value = buffer[i];

            return true;
        }
    }

    if (error_out != NULL) {
        *error_out = EIO;
    }

    return false;
}

/** 往 sysfs 节点写一个字符；短写或写失败都按失败处理。 */
static bool selinux_write_char(const char *path, char value, int *error_out)
{
    int fd = open(path, O_WRONLY | O_CLOEXEC);

    if (fd < 0) {
        if (error_out != NULL) {
            *error_out = errno;
        }

        return false;
    }

    ssize_t count = write(fd, &value, 1);

    int saved_errno = errno;

    close(fd);

    if (count != 1) {
        if (error_out != NULL) {
            *error_out = (count < 0) ? saved_errno : EIO;
        }

        return false;
    }

    return true;
}

TmSelinuxMode tm_selinux_read_mode(int *error_out)
{
    if (error_out != NULL) {
        *error_out = 0;
    }

    char disable_value = '\0';
    int disable_errno = 0;

    bool has_disable = selinux_read_char(TM_SELINUX_DISABLE_PATH,
                                         &disable_value, &disable_errno);

    // disable=1 是内核已经关闭 SELinux 的明确信号；此时 enforce 可能仍是 0，
    // 不能把它误判成 permissive。
    if (has_disable && disable_value == '1') {
        return TM_SELINUX_DISABLED;
    }

    char enforce_value = '\0';
    int enforce_errno = 0;

    if (selinux_read_char(TM_SELINUX_ENFORCE_PATH, &enforce_value, &enforce_errno)) {

        if (enforce_value == '1') {
            return TM_SELINUX_ENFORCING;
        }

        if (enforce_value == '0') {
            return TM_SELINUX_PERMISSIVE;
        }

        if (error_out != NULL) {
            *error_out = EIO;
        }

        return TM_SELINUX_UNKNOWN;
    }

    // Android 在 kernel cmdline 里关闭 SELinux 时，selinuxfs 可能整个不存在，
    // 因此 enforce 节点 ENOENT 等价于 disabled，而不是"读失败"。
    if (enforce_errno == ENOENT) {
        return TM_SELINUX_DISABLED;
    }

    if (error_out != NULL) {
        *error_out = enforce_errno;
    }

    (void) disable_errno;

    return TM_SELINUX_UNKNOWN;
}

bool tm_selinux_set_mode(TmSelinuxMode mode, int *error_out)
{
    if (error_out != NULL) {
        *error_out = 0;
    }

    const char *path = NULL;
    char value = '0';

    switch (mode) {
        case TM_SELINUX_ENFORCING:
            path = TM_SELINUX_ENFORCE_PATH;
            value = '1';
            break;

        case TM_SELINUX_PERMISSIVE:
            path = TM_SELINUX_ENFORCE_PATH;
            value = '0';
            break;

        case TM_SELINUX_DISABLED:
            // 注意：这是内核级 disable，不是 setenforce 0。
            // 多数 Android 内核没有开 CONFIG_SECURITY_SELINUX_DISABLE，
            // 节点不存在 / 写不进去时会如实失败，不会假装已经 disabled。
            path = TM_SELINUX_DISABLE_PATH;
            value = '1';
            break;

        default:
            if (error_out != NULL) {
                *error_out = EINVAL;
            }

            return false;
    }

    int saved_errno = 0;

    if (!selinux_write_char(path, value, &saved_errno)) {
        if (error_out != NULL) {
            *error_out = saved_errno;
        }

        return false;
    }

    // 写完必须复核：有些内核会接受写入但策略状态并未改变，
    // 以实际读回的模式为准，避免界面上"选成功、状态没变"。
    int read_errno = 0;

    TmSelinuxMode applied = tm_selinux_read_mode(&read_errno);

    if (applied != mode) {
        if (error_out != NULL) {
            *error_out = (applied == TM_SELINUX_UNKNOWN && read_errno != 0)
                ? read_errno
                : EIO;
        }

        return false;
    }

    return true;
}

const char *tm_selinux_mode_name(TmSelinuxMode mode)
{
    switch (mode) {
        case TM_SELINUX_ENFORCING:
            return "enforcing";

        case TM_SELINUX_PERMISSIVE:
            return "permissive";

        case TM_SELINUX_DISABLED:
            return "disabled";

        default:
            return "unknown";
    }
}

TmSelinuxMode tm_selinux_mode_parse(const char *name)
{
    if (name == NULL) {
        return TM_SELINUX_UNKNOWN;
    }

    if (strcmp(name, "enforcing") == 0) {
        return TM_SELINUX_ENFORCING;
    }

    if (strcmp(name, "permissive") == 0) {
        return TM_SELINUX_PERMISSIVE;
    }

    if (strcmp(name, "disabled") == 0) {
        return TM_SELINUX_DISABLED;
    }

    return TM_SELINUX_UNKNOWN;
}
