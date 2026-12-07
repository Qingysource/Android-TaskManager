/* ============================================================
 * SelinuxControl.h — SELinux 状态读取与切换（纯 filesystem 接口）
 *
 * 不调用 getenforce / setenforce，也不链接 libselinux：
 * Android 上这两个工具并不保证存在，而内核已经通过 selinuxfs 暴露了
 * /sys/fs/selinux/enforce 与 /sys/fs/selinux/disable 两个节点。
 * 后端本身就是 ELF，直接 open/read/write 比再依赖一个命令行工具更省事。
 * ============================================================ */

#ifndef TM_SELINUX_CONTROL_H
#define TM_SELINUX_CONTROL_H

#include <stdbool.h>

/** SELinux 的三种运行模式；UNKNOWN = 读不到 / 节点不可用。 */
typedef enum {
    TM_SELINUX_UNKNOWN = 0,
    TM_SELINUX_ENFORCING,
    TM_SELINUX_PERMISSIVE,
    TM_SELINUX_DISABLED
} TmSelinuxMode;

/**
 * 读取当前 SELinux 模式。
 *
 * @param error_out 读不到时写 errno；0 = 没有错误（包括确认处于 disabled）
 */
TmSelinuxMode tm_selinux_read_mode(int *error_out);

/**
 * 切换 SELinux 模式。
 *
 * enforcing / permissive 写 /sys/fs/selinux/enforce；
 * disabled 写 /sys/fs/selinux/disable（内核需要 CONFIG_SECURITY_SELINUX_DISABLE）。
 * 写完会重新读一次，只有真实状态与请求一致才算成功。
 *
 * @param error_out 失败时写 errno
 * @return true = 已切换且复核通过
 */
bool tm_selinux_set_mode(TmSelinuxMode mode, int *error_out);

/** 模式 -> 协议里的稳定小写标识（enforcing / permissive / disabled / unknown）。 */
const char *tm_selinux_mode_name(TmSelinuxMode mode);

/** 协议标识 -> 模式；认不出返回 TM_SELINUX_UNKNOWN。 */
TmSelinuxMode tm_selinux_mode_parse(const char *name);

#endif /* TM_SELINUX_CONTROL_H */
