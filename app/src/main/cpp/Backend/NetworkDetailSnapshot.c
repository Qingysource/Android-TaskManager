/* ============================================================
 * NetworkDetailSnapshot.c — 网络扩展快照（typeCode=8）装配与输出。
 * ============================================================ */

#include "Header.h"

/**
 * 处理 typeCode=8：抓一次网络扩展快照，按接口集合发出。
 *
 * 与设备快照（typeCode=5）并列，不共享采样基线：
 * 5 每帧都跑，8 只由网络页 / 网络详细信息页按需触发，客户端短期缓存。
 *
 * 包结构与设备扩展快照一致：没有 P 行、没有 I 行，全是 D/F 行，
 * 包头 count = D 行 + F 行总条数。一个接口都没有时回 OK + count=0。
 *
 * @param seq  请求序号
 * @param type 请求类型（恒 8）
 */
bool handle_network_detail_snapshot(unsigned long long seq, int type)
{
    static TmDeviceRef refs[TM_OUT_NETWORK_MAX];
    static TmOutDevice devices[TM_OUT_NETWORK_MAX];

    int ref_count = enumerate_network_devices(refs, TM_OUT_NETWORK_MAX);

    int device_count = build_network_detail_devices(devices, TM_OUT_NETWORK_MAX,
                                                    refs, ref_count);

    int line_count = 0;

    for (int index = 0; index < device_count; index++) {
        line_count += 1 + devices[index].field_count;
    }

    reply_package_header(seq, type, 0ULL, TM_STATUS_OK, line_count);

    for (int index = 0; index < device_count; index++) {
        emit_device_block(&devices[index]);
    }

    return true;
}
