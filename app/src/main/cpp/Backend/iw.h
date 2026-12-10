/**
 * ============================================================
 * iw.h — 内置 nl80211 查询（替代外部 `iw` 命令）
 * ============================================================
 *
 * `iw dev <if> link` / `info` / `station dump` 本质上都是
 * generic netlink 上的 nl80211 请求。这里把 iw 的
 * link.c / station.c / interface.c 里用到的最小路径搬进后端：
 *
 *   NL80211_CMD_GET_INTERFACE  -> SSID / 频点 / 接口类型
 *   NL80211_CMD_GET_STATION    -> 信号 dBm / tx / rx 协商速率
 *                                （NLM_F_DUMP 等价于 station dump）
 *
 * 这样信号采样不再起 `popen("iw ...")` 子进程，250 ms 一拍也不用
 * 等进程创建、shell 解析和文本扫描。返回的字符串仍然保持 iw 的口径，
 * 上层 NetworkDevice.c 只做字段搬运。
 */
#ifndef TM_IW_H
#define TM_IW_H

#include <stdbool.h>

#define TM_IW_SSID_MAX 64

#define TM_IW_IFTYPE_MAX 24

#define TM_IW_STANDARD_MAX 16

/** 一次 nl80211 链路查询的结果。字段与 TmNetLink 一一对应。 */
typedef struct {
    char ssid[TM_IW_SSID_MAX];

    int freq_mhz;

    /** iw 风格接口类型：managed / AP / P2P GO / P2P client / IBSS / NAN … */
    char if_type[TM_IW_IFTYPE_MAX];

    /** 接口上是否已经关联到 BSS / 热点；没连上时为 false。 */
    bool connected;

    bool has_signal;

    /** 最近一次 STA 信号（dBm，通常为负值）。 */
    int signal_dbm;

    bool has_signal_avg;

    int signal_avg_dbm;

    bool has_link_speed;

    /** tx 协商速率（Mbps）。 */
    double link_speed_mbps;

    /** 802.11 代际：802.11be / ax / ac / n / g / b。 */
    char link_standard[TM_IW_STANDARD_MAX];

    bool has_rx_link_speed;

    double rx_link_speed_mbps;

    /**
     * true = 内核拒绝了查询（EPERM / EACCES）。
     *
     * 调用方据此区分“没权限”与“没连上 / 没这项”，再决定是否走
     * `cmd wifi status` 或 `/proc/net/wireless` 兜底。
     */
    bool denied;
} IwLinkInfo;

/**
 * 查询一个无线接口。
 *
 * @return 0       接口信息已取到（链路字段可能为空，例如没连上）；
 *         -EPERM 等负 errno 表示连接口信息都没拿到。
 *
 * 即使 station 查询被拒绝，只要 GET_INTERFACE 成功仍返回 0，并把
 * out->denied 置 true —— SSID / 频点 / 接口类型仍然有效。
 */
int iw_query_link(const char *iface, IwLinkInfo *out);

/**
 * 热点 / P2P GO 的客户端速率兜底：station dump 里第一个客户端的
 * tx/rx rate 决定当前 AP 工作在哪个 802.11 代际。
 *
 * 与 iw_query_link 的 AP 分支等价，单独暴露给
 * net_read_ap_standard() 的 hostapd 配置读取失败分支使用。
 */
int iw_query_ap_client_standard(const char *iface, char *out, int capacity);

#endif /* TM_IW_H */
