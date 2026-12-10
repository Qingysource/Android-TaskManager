/* ============================================================
 * NetworkDevice.h — 网卡设备
 * ============================================================ */

#ifndef TM_NETWORK_DEVICE_H
#define TM_NETWORK_DEVICE_H

#include "Header.h"

/** 启动预热上限：只影响进程第一次 READY 之前，不进入每帧快照路径。 */
#define TM_NET_SLOW_WARMUP_MS 600

/* ---- 对外接口 ---- */

/**
 * 启动无线慢字段的后台采样线程。
 *
 * 线程常驻轮询所有 WLAN 接口的 SSID / 连接类型 / 信号 / 频段 / 协商速率，
 * 结果写入 NetworkDevice.c 内部缓存。信号另有 250 ms 独立高频缓存，
 * 这里采到的信号只作为高频缓存暂时缺值时的兜底。
 * 必须在第一个设备快照请求之前调用。
 */
void network_sampler_start(void);

/**
 * 启动无线信号强度的独立高频采样线程。
 *
 * 与慢字段线程分开：慢字段仍按 1 秒轮询 SSID / 连接类型 / 频段 / 协商速率，
 * 这里每 250 ms 只刷信号百分比。快照读独立缓存，不把 nl80211 查询带回请求路径。
 * 应在 network_sampler_start() 之后调用。
 */
void network_signal_sampler_start(void);

/**
 * 等后台线程完成第一轮轮询，最多等 timeout_ms。
 *
 * 只在启动阶段、发 READY 之前调用一次，避免第一屏网络字段全空；
 * 运行中的设备快照不会调用它。
 */
void network_sampler_wait_ready(int timeout_ms);

/**
 * 枚举网卡：扫 /sys/class/net，内核默认虚拟壳与回环都在登记前跳过。
 *
 * dummy / gre / ifb / r_rmnet / lo 这类内核默认虚拟壳在登记前就排除了；
 * br* 网桥仍保留，因为上层要统计桥的收发。排序只按角色，不再读 /device。
 *
 * 两趟走：枚举 + 常见接口名的固定路径。接口名是内核/厂商起的（wlan0、rmnet_data0
 * 这些），列不了目录时按固定候选逐个 stat，读到就登记 —— 上层再用 isRegisteredNetwork
 * 决定收不收、叫什么名字，底层只负责"这个接口存在"。
 */
int enumerate_network_devices(TmDeviceRef *out, int capacity);

/**
 * 拼一帧里的网卡设备（基础快照 typeCode=5）：只带每帧都要用的实时字段。
 *
 * 字段清单（键名与客户端 buildNetworkSnapshot 一一对应）：
 *   node           接口节点名（wlan0 / eth0 / rmnet_data0 …），上层做身份 / 曲线键
 *   role           WIFI / ETHERNET / CELLULAR / BLUETOOTH / VPN（上层按它决定显不显示）
 *   vendor         能确认时的厂商（Qualcomm / MediaTek / Broadcom / Realtek / Intel）
 *   name           显示名。WIFI 由 Linux 侧按厂商规则规范化；
 *                  其它类型保持旧逻辑
 *   wifi_function  station / hotspot / direct / aware（来自后台缓存）
 *   ssid / link_type  无线慢字段，来自 1 秒后台轮询缓存；
 *                   缓存未就绪或过期时发 NO_BASELINE，不在请求线程里查询
 *   signal_percent  独立 250 ms 高频缓存；慢缓存还新鲜时作为兜底
 *
 *   —— 基础快照与详情快照都只读缓存，不现场查询。
 *   ipv4 / ipv6    地址各取第一个
 *   has_data_address 这条链路有没有"真在用"的地址（0/1；非链路本地才算）
 *   active         无线是否在工作（0/1；operstate + carrier + 真地址，便宜判定）
 *   receive_bytes_per_sec / send_bytes_per_sec  收发速率（首帧 NO_BASELINE）
 *
 * 详情表专用字段（oper_state / link_speed_mbps / *_bytes_total / *_packets_total /
 * *_bytes_interval / *_packets_interval）只在有非零真值时发键；0、没基准、读失败
 * 一律不写，由客户端详情页按 0 展示。无线协商速率不在这里查询，改由
 * typeCode=8 的 [build_network_detail_devices] 从同一份缓存补。
 */
int build_network_devices(TmOutDevice *out, int capacity,
                                 const TmDeviceRef *devices, int count);

/**
 * 拼一帧网络扩展快照（typeCode=8）：只带按需字段，不重复计数器与收发速率。
 *
 * 字段：node / role / wifi_function / ssid / link_type / freq_mhz /
 *       signal_percent / link_speed_mbps / active。
 * 无线字段全部读 NetworkDevice.c 内部缓存，不再现场查询 / 执行 cmd；
 * 其中 signal_percent 来自独立的 250 ms 信号缓存，其余来自 1 秒慢字段缓存。
 * 基础设备快照（typeCode=5）与这里共用同一套缓存，字段口径一致。
 */
int build_network_detail_devices(TmOutDevice *out, int capacity,
                                        const TmDeviceRef *devices, int count);

#endif /* TM_NETWORK_DEVICE_H */
