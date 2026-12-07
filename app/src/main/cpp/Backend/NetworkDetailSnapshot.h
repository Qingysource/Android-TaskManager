/* ============================================================
 * NetworkDetailSnapshot.h — 网络扩展快照装配（typeCode=8）
 * ============================================================ */

#ifndef TM_NETWORK_DETAIL_SNAPSHOT_H
#define TM_NETWORK_DETAIL_SNAPSHOT_H

#include "Header.h"

/**
 * 处理 typeCode=8：抓一次网络扩展快照，按接口集合发出。
 *
 * 与 [handle_device_snapshot]（typeCode=5）是并列关系：5 的每帧字段集合不变，
 * 8 只补网络页 / 网络详细信息页需要的慢字段（SSID / 信号 / 链路代际 / 无线速率）。
 *
 * @param seq  请求序号
 * @param type 请求类型（恒为 8，原样回带给客户端配对）
 * @return true = 继续服务循环
 */
bool handle_network_detail_snapshot(unsigned long long seq, int type);

#endif /* TM_NETWORK_DETAIL_SNAPSHOT_H */
