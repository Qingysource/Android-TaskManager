/**
 * ============================================================
 * iw.c — 内置 nl80211 查询，替代外部 iw 子进程
 * ============================================================
 *
 * 对照的上游实现（AOSP external/iw）：
 *   link.c       handle_link / print_link_sta / link_bss_handler
 *   station.c    print_sta_handler / parse_bitrate
 *   interface.c  print_iface_handler
 *
 * 这里不引 libnl，也不解析 iw 的文本输出：直接构造 generic netlink
 * 消息，向内核要属性，再把属性换算成 iw 的语义（dBm / Mbps / 代际）。
 * 所有调用都是同步短请求，单次通常 < 1 ms，远低于创建进程的成本。
 *
 * 注意：nl80211 查询和 iw 一样受权限约束。普通应用 / shell 身份下
 * GET_STATION 可能返回 EPERM，此时 out->denied = true，由上层保留
 * `cmd wifi status` / /proc/net/wireless 的兜底，不在这里硬失败。
 */
#include "iw.h"

#include <errno.h>
#include <fcntl.h>
#include <linux/genetlink.h>
#include <linux/netlink.h>
#include <linux/nl80211.h>
#include <net/if.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <unistd.h>

#define IW_MSG_MAX 4096

#define IW_RECV_MAX 8192

#define IW_RECV_TIMEOUT_US 200000

#define IW_CB_STOP 1

typedef int (*IwMsgCallback)(struct nlmsghdr *msg, void *arg);

/** 把 nla_type 里的 NLA_F_NESTED / NLA_F_NET_BYTEORDER 去掉。 */
static int iw_attr_type(const struct nlattr *attr)
{
    return (int) (attr->nla_type & NLA_TYPE_MASK);
}

/** attr 有效载荷长度；异常时返回 0。 */
static int iw_attr_length(const struct nlattr *attr)
{
    if (attr == NULL || attr->nla_len < NLA_HDRLEN) {
        return 0;
    }

    return (int) attr->nla_len - NLA_HDRLEN;
}

static const void *iw_attr_data(const struct nlattr *attr)
{
    return (const char *) attr + NLA_HDRLEN;
}

static unsigned int iw_attr_u8(const struct nlattr *attr)
{
    if (iw_attr_length(attr) < 1) {
        return 0;
    }

    return *(const uint8_t *) iw_attr_data(attr);
}

static unsigned int iw_attr_u16(const struct nlattr *attr)
{
    if (iw_attr_length(attr) < 2) {
        return 0;
    }

    return *(const uint16_t *) iw_attr_data(attr);
}

static unsigned int iw_attr_u32(const struct nlattr *attr)
{
    if (iw_attr_length(attr) < 4) {
        return 0;
    }

    return *(const uint32_t *) iw_attr_data(attr);
}

/**
 * 解析一层 attr 表。
 *
 * 不用 libnl 的 nla_parse()，只做最小实现：按 NLA_ALIGN 步进，
 * 只保留 <= max 的已知类型，越界直接停下。
 */
static void iw_parse_attrs(struct nlattr **table, int max,
                           const void *data, int length)
{
    memset(table, 0, sizeof(struct nlattr *) * (size_t) (max + 1));

    const char *cursor = (const char *) data;

    int remain = length;

    while (remain >= (int) sizeof(struct nlattr)) {

        const struct nlattr *attr = (const struct nlattr *) cursor;

        if (attr->nla_len < NLA_HDRLEN || (int) attr->nla_len > remain) {
            break;
        }

        int type = iw_attr_type(attr);

        if (type >= 0 && type <= max) {
            table[type] = (struct nlattr *) attr;
        }

        int step = NLA_ALIGN(attr->nla_len);

        if (step <= 0 || step > remain) {
            break;
        }

        remain -= step;

        cursor += step;
    }
}

/** 从 generic netlink 消息里取 attr 区。 */
static void iw_genl_attrs(struct nlattr **table, int max, struct nlmsghdr *msg)
{
    struct genlmsghdr *genl = (struct genlmsghdr *) NLMSG_DATA(msg);

    int length = (int) msg->nlmsg_len - NLMSG_HDRLEN - (int) sizeof(struct genlmsghdr);

    if (length < 0) {
        length = 0;
    }

    iw_parse_attrs(table, max,
                   (const char *) genl + sizeof(struct genlmsghdr),
                   length);
}

/** 在 nlmsghdr 后面追加一个 attr；超过缓冲返回 -EMSGSIZE。 */
static int iw_put_attr(struct nlmsghdr *msg, size_t capacity, int type,
                       const void *data, size_t length)
{
    size_t offset = (size_t) NLMSG_ALIGN(msg->nlmsg_len);

    size_t need = (size_t) NLA_HDRLEN + length;

    if (offset + NLA_ALIGN(need) > capacity) {
        return -EMSGSIZE;
    }

    struct nlattr *attr = (struct nlattr *) ((char *) msg + offset);

    attr->nla_type = (uint16_t) type;

    attr->nla_len = (uint16_t) need;

    if (data != NULL && length > 0) {
        memcpy((char *) attr + NLA_HDRLEN, data, length);
    }

    msg->nlmsg_len = (uint32_t) (offset + NLA_ALIGN(need));

    return 0;
}

static int iw_put_u32(struct nlmsghdr *msg, size_t capacity, int type, uint32_t value)
{
    return iw_put_attr(msg, capacity, type, &value, sizeof(value));
}

static bool iw_msg_init(char *buffer, size_t capacity, uint16_t type,
                        uint8_t command, uint16_t flags, uint32_t seq)
{
    if (capacity < (size_t) NLMSG_LENGTH(sizeof(struct genlmsghdr))) {
        return false;
    }

    memset(buffer, 0, capacity);

    struct nlmsghdr *msg = (struct nlmsghdr *) buffer;

    msg->nlmsg_len = NLMSG_LENGTH(sizeof(struct genlmsghdr));

    msg->nlmsg_type = type;

    msg->nlmsg_flags = (uint16_t) (NLM_F_REQUEST | flags);

    msg->nlmsg_seq = seq;

    struct genlmsghdr *genl = (struct genlmsghdr *) NLMSG_DATA(msg);

    genl->cmd = command;

    genl->version = 0;

    genl->reserved = 0;

    return true;
}

static int iw_open_socket(void)
{
    int fd = socket(AF_NETLINK, SOCK_RAW, NETLINK_GENERIC);

    if (fd < 0) {
        return -errno;
    }

    struct sockaddr_nl local;

    memset(&local, 0, sizeof(local));

    local.nl_family = AF_NETLINK;

    if (bind(fd, (struct sockaddr *) &local, sizeof(local)) < 0) {

        int error = errno;

        close(fd);

        return -error;
    }

    struct timeval timeout;

    timeout.tv_sec = 0;

    timeout.tv_usec = IW_RECV_TIMEOUT_US;

    (void) setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout));

    (void) fcntl(fd, F_SETFD, FD_CLOEXEC);

    return fd;
}

/**
 * 发一条 generic netlink 请求并收完应答。
 *
 * dump=false：收到第一条数据消息就返回；
 * dump=true：一直读到 NLMSG_DONE，回调可能被调用多次。
 */
static int iw_send_recv(int fd, struct nlmsghdr *request, bool dump,
                        IwMsgCallback callback, void *arg)
{
    if (send(fd, request, request->nlmsg_len, 0) < 0) {
        return -errno;
    }

    char buffer[IW_RECV_MAX];

    while (true) {

        ssize_t got = recv(fd, buffer, sizeof(buffer), 0);

        if (got < 0) {

            if (errno == EINTR) {
                continue;
            }

            return -errno;
        }

        if (got == 0) {
            return -EIO;
        }

        int remain = (int) got;

        struct nlmsghdr *msg = (struct nlmsghdr *) buffer;

        while (remain >= (int) sizeof(struct nlmsghdr)) {

            if (msg->nlmsg_len < sizeof(struct nlmsghdr)
                || msg->nlmsg_len > (uint32_t) remain) {
                break;
            }

            if (msg->nlmsg_seq == request->nlmsg_seq
                || msg->nlmsg_type == NLMSG_ERROR) {

                if (msg->nlmsg_type == NLMSG_ERROR) {

                    struct nlmsgerr *error = (struct nlmsgerr *) NLMSG_DATA(msg);

                    if (error->error != 0) {
                        return error->error < 0 ? error->error : -error->error;
                    }

                } else if (msg->nlmsg_type == NLMSG_DONE) {

                    return 0;

                } else if (msg->nlmsg_type == NLMSG_OVERRUN) {

                    return -EIO;

                } else {

                    if (callback != NULL) {

                        int result = callback(msg, arg);

                        if (result < 0) {
                            return result;
                        }

                        if (result == IW_CB_STOP) {
                            return 0;
                        }
                    }

                    if (!dump) {
                        return 0;
                    }
                }
            }

            int step = NLMSG_ALIGN(msg->nlmsg_len);

            remain -= step;

            msg = (struct nlmsghdr *) ((char *) msg + step);
        }
    }
}

typedef struct {
    int id;
    bool seen;
} IwFamilyContext;

static int iw_family_callback(struct nlmsghdr *msg, void *arg)
{
    IwFamilyContext *context = (IwFamilyContext *) arg;

    struct nlattr *attrs[CTRL_ATTR_MAX + 1];

    iw_genl_attrs(attrs, CTRL_ATTR_MAX, msg);

    if (attrs[CTRL_ATTR_FAMILY_ID] != NULL) {

        context->id = (int) iw_attr_u16(attrs[CTRL_ATTR_FAMILY_ID]);

        context->seen = true;

        return IW_CB_STOP;
    }

    return 0;
}

/** 解析 "nl80211" 的 generic netlink family id。 */
static int iw_resolve_family(int fd)
{
    char buffer[1024];

    if (!iw_msg_init(buffer, sizeof(buffer), GENL_ID_CTRL,
                     CTRL_CMD_GETFAMILY, 0, 1)) {
        return -ENOMEM;
    }

    struct nlmsghdr *msg = (struct nlmsghdr *) buffer;

    const char family[] = "nl80211";

    if (iw_put_attr(msg, sizeof(buffer), CTRL_ATTR_FAMILY_NAME,
                    family, sizeof(family)) < 0) {
        return -EMSGSIZE;
    }

    IwFamilyContext context;

    memset(&context, 0, sizeof(context));

    int result = iw_send_recv(fd, msg, false, iw_family_callback, &context);

    if (result < 0) {
        return result;
    }

    if (!context.seen || context.id <= 0) {
        return -ENOENT;
    }

    return context.id;
}

static const char *iw_iftype_name(uint32_t type)
{
    switch (type) {
        case NL80211_IFTYPE_ADHOC:
            return "IBSS";
        case NL80211_IFTYPE_STATION:
            return "managed";
        case NL80211_IFTYPE_AP:
            return "AP";
        case NL80211_IFTYPE_AP_VLAN:
            return "AP VLAN";
        case NL80211_IFTYPE_WDS:
            return "WDS";
        case NL80211_IFTYPE_MONITOR:
            return "monitor";
        case NL80211_IFTYPE_MESH_POINT:
            return "mesh";
        case NL80211_IFTYPE_P2P_CLIENT:
            return "P2P client";
        case NL80211_IFTYPE_P2P_GO:
            return "P2P GO";
        case NL80211_IFTYPE_P2P_DEVICE:
            return "P2P device";
        case NL80211_IFTYPE_OCB:
            return "OCB";
        case NL80211_IFTYPE_NAN:
            return "NAN";
        default:
            return "unknown";
    }
}

static void iw_copy_attr_text(char *out, int capacity, const struct nlattr *attr)
{
    if (out == NULL || capacity <= 1) {
        return;
    }

    int length = iw_attr_length(attr);

    if (length >= capacity) {
        length = capacity - 1;
    }

    if (length > 0) {
        memcpy(out, iw_attr_data(attr), (size_t) length);
    }

    out[length] = '\0';
}

typedef struct {
    IwLinkInfo *info;
    bool seen;
} IwIfaceContext;

/**
 * GET_INTERFACE 回调：等价于 `iw dev <if> info` 里的
 * ssid / type / channel 三项。
 */
static int iw_iface_callback(struct nlmsghdr *msg, void *arg)
{
    IwIfaceContext *context = (IwIfaceContext *) arg;

    struct nlattr *attrs[NL80211_ATTR_MAX + 1];

    iw_genl_attrs(attrs, NL80211_ATTR_MAX, msg);

    if (attrs[NL80211_ATTR_SSID] != NULL) {
        iw_copy_attr_text(context->info->ssid,
                          (int) sizeof(context->info->ssid),
                          attrs[NL80211_ATTR_SSID]);
    }

    if (attrs[NL80211_ATTR_IFTYPE] != NULL) {
        snprintf(context->info->if_type,
                 sizeof(context->info->if_type), "%s",
                 iw_iftype_name(iw_attr_u32(attrs[NL80211_ATTR_IFTYPE])));
    }

    if (attrs[NL80211_ATTR_WIPHY_FREQ] != NULL) {
        context->info->freq_mhz = (int) iw_attr_u32(attrs[NL80211_ATTR_WIPHY_FREQ]);
    }

    context->seen = true;

    return 0;
}

/**
 * 从 NL80211_RATE_INFO_* 里取速率和代际。
 *
 * iw 的 parse_bitrate() 只负责打印；这里的判断顺序保持一致：
 * EHT -> HE -> VHT -> HT/MCS -> legacy OFDM/CCK。
 */
static void iw_parse_rate(const struct nlattr *attr, double *mbps,
                          char *standard, int capacity)
{
    if (attr == NULL) {
        return;
    }

    struct nlattr *rate[NL80211_RATE_INFO_MAX + 1];

    iw_parse_attrs(rate, NL80211_RATE_INFO_MAX,
                   iw_attr_data(attr), iw_attr_length(attr));

    uint32_t raw = 0;

    if (rate[NL80211_RATE_INFO_BITRATE32] != NULL) {
        raw = iw_attr_u32(rate[NL80211_RATE_INFO_BITRATE32]);
    } else if (rate[NL80211_RATE_INFO_BITRATE] != NULL) {
        raw = iw_attr_u16(rate[NL80211_RATE_INFO_BITRATE]);
    }

    double value = (double) raw / 10.0;

    if (mbps != NULL) {
        *mbps = value;
    }

    const char *name = NULL;

    if (rate[NL80211_RATE_INFO_EHT_MCS] != NULL) {

        name = "802.11be";

    } else if (rate[NL80211_RATE_INFO_HE_MCS] != NULL) {

        name = "802.11ax";

    } else if (rate[NL80211_RATE_INFO_VHT_MCS] != NULL) {

        name = "802.11ac";

    } else if (rate[NL80211_RATE_INFO_MCS] != NULL) {

        name = "802.11n";

    } else if (value > 0.0) {

        // 没有 MCS 属性时只剩 legacy rate；按速率区间区分 b / g。
        if (value <= 11.0) {
            name = "802.11b";
        } else {
            name = "802.11g";
        }
    }

    if (name != NULL && standard != NULL && capacity > 1) {
        snprintf(standard, (size_t) capacity, "%s", name);
    }
}

typedef struct {
    IwLinkInfo *info;
    bool sta_like;
    bool found;
} IwStationContext;

/**
 * GET_STATION 回调：等价于 `iw dev <if> station dump` 的一条 Station。
 *
 * AP / P2P GO 上这条记录是客户端，信号不是热点自己的信号；因此
 * sta_like=false 时只取速率 / 代际，signal 留给上层按满格处理。
 */
static int iw_station_callback(struct nlmsghdr *msg, void *arg)
{
    IwStationContext *context = (IwStationContext *) arg;

    struct nlattr *attrs[NL80211_ATTR_MAX + 1];

    iw_genl_attrs(attrs, NL80211_ATTR_MAX, msg);

    if (attrs[NL80211_ATTR_STA_INFO] == NULL) {
        return 0;
    }

    struct nlattr *station[NL80211_STA_INFO_MAX + 1];

    iw_parse_attrs(station, NL80211_STA_INFO_MAX,
                   iw_attr_data(attrs[NL80211_ATTR_STA_INFO]),
                   iw_attr_length(attrs[NL80211_ATTR_STA_INFO]));

    context->found = true;

    if (context->sta_like) {

        if (!context->info->has_signal
            && station[NL80211_STA_INFO_SIGNAL] != NULL) {

            context->info->has_signal = true;

            context->info->signal_dbm =
                (int) (int8_t) iw_attr_u8(station[NL80211_STA_INFO_SIGNAL]);
        }

        if (!context->info->has_signal_avg
            && station[NL80211_STA_INFO_SIGNAL_AVG] != NULL) {

            context->info->has_signal_avg = true;

            context->info->signal_avg_dbm =
                (int) (int8_t) iw_attr_u8(station[NL80211_STA_INFO_SIGNAL_AVG]);
        }
    }

    if (station[NL80211_STA_INFO_TX_BITRATE] != NULL) {

        double speed = 0.0;

        char standard[TM_IW_STANDARD_MAX];

        standard[0] = '\0';

        iw_parse_rate(station[NL80211_STA_INFO_TX_BITRATE], &speed,
                      standard, (int) sizeof(standard));

        if (speed > 0.0 && !context->info->has_link_speed) {

            context->info->has_link_speed = true;

            context->info->link_speed_mbps = speed;
        }

        if (standard[0] != '\0' && context->info->link_standard[0] == '\0') {
            snprintf(context->info->link_standard,
                     sizeof(context->info->link_standard), "%s", standard);
        }
    }

    if (station[NL80211_STA_INFO_RX_BITRATE] != NULL) {

        double speed = 0.0;

        char standard[TM_IW_STANDARD_MAX];

        standard[0] = '\0';

        iw_parse_rate(station[NL80211_STA_INFO_RX_BITRATE], &speed,
                      standard, (int) sizeof(standard));

        if (speed > 0.0 && !context->info->has_rx_link_speed) {

            context->info->has_rx_link_speed = true;

            context->info->rx_link_speed_mbps = speed;
        }

        if (standard[0] != '\0' && context->info->link_standard[0] == '\0') {
            snprintf(context->info->link_standard,
                     sizeof(context->info->link_standard), "%s", standard);
        }
    }

    return 0;
}

/**
 * 查询顺序与 iw link 对齐：
 *   1) GET_INTERFACE 拿 SSID / 频点 / 802.11 接口类型；
 *   2) GET_STATION dump 拿 signal / tx & rx bitrate。
 *
 * 第 2 步失败不丢第 1 步结果：SSID / 频点 / 角色仍然可显示，
 * 只是 signal 为空，交给上层兜底。
 */
int iw_query_link(const char *iface, IwLinkInfo *out)
{
    if (out == NULL) {
        return -EINVAL;
    }

    memset(out, 0, sizeof(*out));

    if (iface == NULL || iface[0] == '\0') {
        return -EINVAL;
    }

    int fd = iw_open_socket();

    if (fd < 0) {

        if (fd == -EPERM || fd == -EACCES) {
            out->denied = true;
        }

        return fd;
    }

    int family = iw_resolve_family(fd);

    if (family < 0) {

        close(fd);

        if (family == -EPERM || family == -EACCES) {
            out->denied = true;
        }

        return family;
    }

    int ifindex = (int) if_nametoindex(iface);

    if (ifindex <= 0) {

        close(fd);

        return -ENODEV;
    }

    char buffer[IW_MSG_MAX];

    if (!iw_msg_init(buffer, sizeof(buffer), (uint16_t) family,
                     NL80211_CMD_GET_INTERFACE, 0, 1)) {

        close(fd);

        return -ENOMEM;
    }

    struct nlmsghdr *msg = (struct nlmsghdr *) buffer;

    if (iw_put_u32(msg, sizeof(buffer), NL80211_ATTR_IFINDEX,
                   (uint32_t) ifindex) < 0) {

        close(fd);

        return -EMSGSIZE;
    }

    IwIfaceContext iface_context;

    memset(&iface_context, 0, sizeof(iface_context));

    iface_context.info = out;

    int result = iw_send_recv(fd, msg, false, iw_iface_callback, &iface_context);

    if (result < 0) {

        close(fd);

        if (result == -EPERM || result == -EACCES) {
            out->denied = true;
        }

        return result;
    }

    if (!iface_context.seen) {

        close(fd);

        return -EIO;
    }

    bool sta_like = true;

    if (out->if_type[0] != '\0') {

        sta_like = strcmp(out->if_type, "managed") == 0
                   || strcmp(out->if_type, "P2P client") == 0
                   || strcmp(out->if_type, "IBSS") == 0;
    }

    char station_buffer[IW_MSG_MAX];

    if (!iw_msg_init(station_buffer, sizeof(station_buffer),
                     (uint16_t) family, NL80211_CMD_GET_STATION,
                     NLM_F_DUMP, 1)) {

        close(fd);

        return -ENOMEM;
    }

    msg = (struct nlmsghdr *) station_buffer;

    if (iw_put_u32(msg, sizeof(station_buffer), NL80211_ATTR_IFINDEX,
                   (uint32_t) ifindex) < 0) {

        close(fd);

        return -EMSGSIZE;
    }

    IwStationContext station_context;

    memset(&station_context, 0, sizeof(station_context));

    station_context.info = out;

    station_context.sta_like = sta_like;

    result = iw_send_recv(fd, msg, true, iw_station_callback, &station_context);

    if (result == -EPERM || result == -EACCES) {
        out->denied = true;
    } else if (result < 0 && !station_context.found) {
        // 没连上 / 驱动不报 station 是正常情况：保留接口信息即可。
    }

    if (station_context.found || out->ssid[0] != '\0') {
        out->connected = true;
    }

    if (!sta_like) {

        // AP / P2P GO 的 station 是客户端，不能拿客户端的 RSSI 当热点信号。
        out->has_signal = false;

        out->has_signal_avg = false;

        // 速率也只是客户端链路；上层热点速率另有口径，这里不冒充。
        out->has_link_speed = false;

        out->has_rx_link_speed = false;
    }

    close(fd);

    return 0;
}

int iw_query_ap_client_standard(const char *iface, char *out, int capacity)
{
    if (out == NULL || capacity <= 1) {
        return -EINVAL;
    }

    out[0] = '\0';

    IwLinkInfo info;

    int result = iw_query_link(iface, &info);

    if (result < 0) {
        return result;
    }

    if (info.link_standard[0] == '\0') {
        return -ENOENT;
    }

    snprintf(out, (size_t) capacity, "%s", info.link_standard);

    return 0;
}
