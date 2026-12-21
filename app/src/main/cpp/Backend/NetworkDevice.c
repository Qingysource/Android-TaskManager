/* ============================================================
 * NetworkDevice.c — 网卡设备：网口枚举、角色判定、地址与吞吐采样。
 * ============================================================ */

#include "Header.h"

#include "iw.h"


/**
 * 枚举候选上限：先按这个容量收全，再排序、再截到 TM_OUT_NETWORK_MAX。
 *
 * readdir 顺序由内核目录项决定，wlan0 经常排在 rmnet / 虚拟接口后面；
 * 如果一边扫一边按输出上限截断，WLAN 还没轮到就已经被丢弃了。当前真机
 * 有 25 个接口以上，64 足够覆盖，同时栈上占用也可控；最终输出按
 * TM_OUT_NETWORK_MAX = 24 截断，排序保证物理网口 / 手机网络 / VPN 不被虚拟口挤掉。
 */
#define TM_NET_SCAN_MAX 64

/** 蓝牙 PAN 拿不到硬件型号时的显示名；与 Kotlin 侧同名常量保持一致。 */
#define TM_NET_BLUETOOTH_DEVICE_NAME "Bluetooth Device (Personal Area Network)"

/** 无线慢字段缓存上限。只放 WLAN 接口，24 个足够覆盖真机全部 Wi-Fi 角色。 */
#define TM_NET_SLOW_MAX 24

/** 后台轮询周期：内置 nl80211 查询通常 < 1 毫秒，1 秒一拍只用于慢字段。 */
#define TM_NET_SLOW_TICK_MS 1000

/** 缓存新鲜期：超过这个时间没更新，快照就不再用旧值，按“本轮没拿到”处理。 */
#define TM_NET_SLOW_STALE_MS 5000

/** 独立信号缓存上限；与慢字段缓存同样只放 WLAN 接口。 */
#define TM_NET_SIGNAL_MAX 24

/** 信号强度单独轮询周期：比慢字段快一档，让信号格跟得上环境变化。 */
#define TM_NET_SIGNAL_TICK_MS 250

/** 信号缓存新鲜期：最多容忍几拍没采到，避免偶发查询失败就闪成“无信号”。 */
#define TM_NET_SIGNAL_STALE_MS 2000

static TmNetSample g_net_prev[TM_NET_SAMPLE_MAX];


/** 单调时钟毫秒（速率窗口用，不受系统时间跳变影响）。 */
static long long net_now_ms(void)
{
    struct timespec now;

    if (clock_gettime(CLOCK_MONOTONIC, &now) != 0) {
        return -1;
    }

    return (long long) now.tv_sec * 1000LL + (long long) (now.tv_nsec / 1000000L);
}


/** 路径存在（目录 / 符号链接都算；无线标记有的内核只建链接，不能用 stat 判目录）。 */
static bool net_path_exists(const char *path)
{
    struct stat info;

    return lstat(path, &info) == 0;
}


/** 接口是不是无线（802.11）：wireless 目录或 phy80211 链接任一存在就算。 */
static bool net_is_wireless(const char *iface_path)
{
    char path[TM_PATH_MAX];

    snprintf(path, sizeof(path), "%s/wireless", iface_path);

    if (net_path_exists(path)) {
        return true;
    }

    snprintf(path, sizeof(path), "%s/phy80211", iface_path);

    return net_path_exists(path);
}


/** 不区分大小写地找子串（不依赖 GNU 的 strcasestr）。 */
static bool net_text_contains_ci(const char *text, const char *needle)
{
    if (text == NULL || needle == NULL || needle[0] == '\0') {
        return false;
    }

    size_t needle_length = strlen(needle);

    for (const char *cursor = text; *cursor != '\0'; cursor++) {

        size_t index = 0;

        while (index < needle_length && cursor[index] != '\0'
               && tolower((unsigned char) cursor[index])
                  == tolower((unsigned char) needle[index])) {
            index++;
        }

        if (index == needle_length) {
            return true;
        }
    }

    return false;
}


/*
 * 型号证据的可信度：WCN 是芯片料号，优先级最高；ICNSS 只是连接子系统名，
 * 只能在没有 WCN 时兜底。数值越大越优先。
 */
#define NET_MODEL_RANK_NONE   0
#define NET_MODEL_RANK_FAMILY 1
#define NET_MODEL_RANK_EXACT  2


/** 抽 WCN 芯片型号：`wcn6750` -> `WCN6750`，要求 wcn 后至少一位数字。 */
static bool net_extract_wcn_model(const char *text, char *out, int capacity)
{
    if (out == NULL || capacity <= 1 || text == NULL) {
        return false;
    }

    out[0] = '\0';

    for (const char *cursor = text; cursor[0] != '\0'; cursor++) {

        if ((cursor[0] == 'w' || cursor[0] == 'W')
            && cursor[1] != '\0'
            && (cursor[1] == 'c' || cursor[1] == 'C')
            && cursor[2] != '\0'
            && (cursor[2] == 'n' || cursor[2] == 'N')
            && isdigit((unsigned char) cursor[3])) {

            int index = 0;

            // 从 wcn 本身开始拷贝，保留料号前缀：wcn6750 -> WCN6750。
            // 之前从 cursor + 3 开始，只剩 6750，界面就变成“厂商 + 纯 ID”。
            const char *model = cursor;

            while (*model != '\0'
                   && (isalnum((unsigned char) *model) || *model == '_')
                   && index < capacity - 1) {
                out[index++] = ascii_upper(*model);
                model++;
            }

            out[index] = '\0';

            return index > 0;
        }
    }

    return false;
}


/** 抽 ICNSS 子系统代号：`icnss2` -> `ICNSS2`，只允许紧跟数字后缀。 */
static bool net_extract_icnss_model(const char *text, char *out, int capacity)
{
    if (out == NULL || capacity <= 1 || text == NULL) {
        return false;
    }

    out[0] = '\0';

    for (const char *cursor = text; cursor[0] != '\0'; cursor++) {

        if ((cursor[0] == 'i' || cursor[0] == 'I')
            && cursor[1] != '\0'
            && (cursor[1] == 'c' || cursor[1] == 'C')
            && cursor[2] != '\0'
            && (cursor[2] == 'n' || cursor[2] == 'N')
            && cursor[3] != '\0'
            && (cursor[3] == 's' || cursor[3] == 'S')
            && cursor[4] != '\0'
            && (cursor[4] == 's' || cursor[4] == 'S')) {

            int index = 0;

            const char *suffix = cursor + 5;
            const char *const family = "ICNSS";

            for (int i = 0; family[i] != '\0' && index < capacity - 1; i++) {
                out[index++] = family[i];
            }

            while (isdigit((unsigned char) *suffix) && index < capacity - 1) {
                out[index++] = *suffix;
                suffix++;
            }

            out[index] = '\0';

            return true;
        }
    }

    return false;
}


/**
 * 从一段身份文本里取高通无线型号，同时返回可信度。
 *
 * 优先级：
 *   1. WCN####（真实芯片料号）          -> rank EXACT
 *   2. ICNSS / ICNSS2（子系统兜底）     -> rank FAMILY
 *   3. 都没有                            -> false，调用方只显示厂商
 *
 * 同一段文本里即使先出现 icnss2，也会继续找 WCN6750，不会先到先得。
 * 输出统一大写，调用方负责补 `Qualcomm(R)` 前缀。
 */
static bool net_extract_qcom_model(const char *text, char *out, int capacity,
                                   int *rank)
{
    if (out == NULL || capacity <= 1 || text == NULL) {
        return false;
    }

    out[0] = '\0';

    if (rank != NULL) {
        *rank = NET_MODEL_RANK_NONE;
    }

    if (net_extract_wcn_model(text, out, capacity)) {
        if (rank != NULL) {
            *rank = NET_MODEL_RANK_EXACT;
        }
        return true;
    }

    if (net_extract_icnss_model(text, out, capacity)) {
        if (rank != NULL) {
            *rank = NET_MODEL_RANK_FAMILY;
        }
        return true;
    }

    return false;
}


/** 把一条 sysfs 路径解析成真实目标；读不到就试 readlink，最后才放弃。 */
static bool net_resolve_path_text(const char *path, char *out, int capacity)
{
    if (path == NULL || out == NULL || capacity <= 1) {
        return false;
    }

    char resolved[PATH_MAX];

    if (realpath(path, resolved) != NULL) {
        snprintf(out, (size_t) capacity, "%s", resolved);
        return true;
    }

    ssize_t length = readlink(path, out, (size_t) (capacity - 1));

    if (length >= 0) {
        out[length] = '\0';
        return length > 0;
    }

    return false;
}


/**
 * 从一段身份文本里抠出联发科 Wi-Fi 型号的数字部分。
 *
 * 只认 `MT` + 四位数字，例如 mt7921 / MT6631 / mt7663。
 * 调用方必须先确认这段文本确实带无线上下文，避免把 SoC 型号 mt6893
 * 当成网卡型号。
 */
static bool net_extract_mediatek_model(const char *text, char *out, int capacity)
{
    if (text == NULL || text[0] == '\0' || out == NULL || capacity <= 5) {
        return false;
    }

    for (const char *cursor = text; cursor[0] != '\0' && cursor[1] != '\0'; cursor++) {

        if (ascii_upper(cursor[0]) != 'M' || ascii_upper(cursor[1]) != 'T') {
            continue;
        }

        // 防止 "format7921" 这种词尾误命中；路径里的 `_`、`-`、`/` 都允许。
        if (cursor != text && isalnum((unsigned char) cursor[-1])) {
            continue;
        }

        if (!isdigit((unsigned char) cursor[2])
            || !isdigit((unsigned char) cursor[3])
            || !isdigit((unsigned char) cursor[4])
            || !isdigit((unsigned char) cursor[5])) {
            continue;
        }

        if (isdigit((unsigned char) cursor[6])) {
            continue;
        }

        snprintf(out, (size_t) capacity, "%.4s", cursor + 2);
        return true;
    }

    return false;
}


/**
 * 联发科型号必须和无线身份出现在同一段证据里。
 * `driver=mt7921e` / `compatible=mediatek,mt6631-wifi` 都算；
 * 单纯 `mediatek,mt6893` 这种 SoC 节点不算。
 */
static bool net_mediatek_model_from_text(const char *text, char *out, int capacity)
{
    if (text == NULL || text[0] == '\0') {
        return false;
    }

    static const char *const context[] = {
        "wlan", "wifi", "wireless", "conninfra", "mt66", "mt76", "mt79"
    };

    bool has_context = false;

    for (size_t i = 0; i < sizeof(context) / sizeof(context[0]); i++) {

        if (net_text_contains_ci(text, context[i])) {
            has_context = true;
            break;
        }
    }

    return has_context && net_extract_mediatek_model(text, out, capacity);
}


/** 读一个 sysfs 十六进制 ID（PCI vendor/device、USB idVendor 都适用）。 */
static bool net_read_hex_id(const char *path, unsigned int *out)
{
    if (path == NULL || out == NULL) {
        return false;
    }

    char text[64];

    if (read_text_file(path, text, (int) sizeof(text)) <= 0) {
        return false;
    }

    char *end = NULL;

    unsigned long value = strtoul(text, &end, 16);

    if (end == text) {
        return false;
    }

    *out = (unsigned int) value;

    return true;
}


/**
 * MediaTek PCIe 无线卡的 device id -> 型号。
 *
 * 联发科 Android 手机上的 Wi-Fi 多是平台/SDIO 集成，没有 PCI id；
 * 这张表只服务外置 PCIe 模块（MT7921 / MT7922 / MT7925 / MT7927 等）。
 */
static bool net_mediatek_model_from_pci_device(unsigned int device_id,
                                               char *out, int capacity)
{
    const char *model = NULL;

    switch (device_id) {
        case 0x7961:
        case 0x0608: model = "7921"; break;
        case 0x0616:
        case 0x7922: model = "7922"; break;
        case 0x7920: model = "7920"; break;
        case 0x7902: model = "7902"; break;
        case 0x0717:
        case 0x7925: model = "7925"; break;
        case 0x0738:
        case 0x6639:
        case 0x7927: model = "7927"; break;
        case 0x7663: model = "7663"; break;
        case 0x7615: model = "7615"; break;
        case 0x7915: model = "7915"; break;
        case 0x7906:
        case 0x7916: model = "7916"; break;
        case 0x7603: model = "7603"; break;
        default: return false;
    }

    snprintf(out, (size_t) capacity, "%s", model);

    return true;
}


/** 联发科无线的显示名：有明确型号就 `MediaTek MTxxxx`，否则只写厂商。 */
static void net_wifi_mediatek_display_name(const char *iface_path,
                                           char *out, int capacity)
{
    char model[32];

    model[0] = '\0';

    char path[TM_PATH_MAX];
    char text[TM_PATH_MAX];

    snprintf(path, sizeof(path), "%s/device/driver", iface_path);

    if (net_resolve_path_text(path, text, (int) sizeof(text))) {
        net_mediatek_model_from_text(text, model, (int) sizeof(model));
    }

    if (model[0] == '\0') {

        snprintf(path, sizeof(path), "%s/device/uevent", iface_path);

        if (read_text_file(path, text, (int) sizeof(text)) > 0) {
            net_mediatek_model_from_text(text, model, (int) sizeof(model));
        }
    }

    if (model[0] == '\0') {

        snprintf(path, sizeof(path), "%s/device/of_node/compatible", iface_path);

        if (read_text_file(path, text, (int) sizeof(text)) > 0) {
            net_mediatek_model_from_text(text, model, (int) sizeof(model));
        }
    }

    if (model[0] == '\0') {

        unsigned int device_id = 0;

        snprintf(path, sizeof(path), "%s/device/device", iface_path);

        if (net_read_hex_id(path, &device_id)) {
            net_mediatek_model_from_pci_device(device_id, model, (int) sizeof(model));
        }
    }

    if (model[0] != '\0') {
        snprintf(out, (size_t) capacity, "MediaTek MT%s", model);
    } else {
        snprintf(out, (size_t) capacity, "MediaTek");
    }
}


/** 检查一段文本里有没有高通无线标记 / 高通型号，并按可信度择优保留。 */
static void net_inspect_wifi_identity(const char *text, bool *has_qcom,
                                      char *model, int model_capacity,
                                      int *model_rank)
{
    if (text == NULL || text[0] == '\0') {
        return;
    }

    // icnss / wcn 都是高通无线链路里的明确标记；厂商判定不能只认 "qcom"，
    // 否则 driver 只有 icnss2、上层节点才带 qcom 的机型会被误判成认不出厂商。
    if (has_qcom != NULL
        && (net_text_contains_ci(text, "qcom")
            || net_text_contains_ci(text, "icnss")
            || net_text_contains_ci(text, "wcn"))) {
        *has_qcom = true;
    }

    if (model == NULL || model_capacity <= 1) {
        return;
    }

    char candidate[32];
    int candidate_rank = NET_MODEL_RANK_NONE;

    if (!net_extract_qcom_model(text, candidate, (int) sizeof(candidate),
                                &candidate_rank)) {
        return;
    }

    // 只有更高优先级的证据才能覆盖已有型号：WCN 可以覆盖 ICNSS，
    // ICNSS 不能覆盖已经找到的 WCN。
    if (model_rank == NULL) {

        if (model[0] == '\0') {
            snprintf(model, (size_t) model_capacity, "%s", candidate);
        }

        return;
    }

    if (candidate_rank > *model_rank) {
        snprintf(model, (size_t) model_capacity, "%s", candidate);
        *model_rank = candidate_rank;
    }
}


/** 从 sysfs 路径 / 一个小文本文件里补高通身份（实时路径优先，文本文件兜底）。 */
static void net_scan_wifi_identity(const char *path, bool *has_qcom,
                                   char *model, int model_capacity,
                                   int *model_rank)
{
    char text[TM_PATH_MAX];

    struct stat info;

    // uevent / compatible 是普通文件：realpath 成功只会返回文件路径，
    // 必须读内容；目录 / 软链（device、driver）才走 realpath 看目标。
    if (stat(path, &info) == 0 && S_ISREG(info.st_mode)) {

        if (read_text_file(path, text, (int) sizeof(text)) > 0) {
            net_inspect_wifi_identity(text, has_qcom, model, model_capacity,
                                      model_rank);
        }

        return;
    }

    if (net_resolve_path_text(path, text, (int) sizeof(text))) {
        net_inspect_wifi_identity(text, has_qcom, model, model_capacity,
                                  model_rank);
        return;
    }

    if (read_text_file(path, text, (int) sizeof(text)) > 0) {
        net_inspect_wifi_identity(text, has_qcom, model, model_capacity,
                                  model_rank);
    }
}


/**
 * 无线的规范化名称（这一版只做高通；认不出来就用 node 原名）。
 *
 * 证据来自两处，任意一处命中就算高通：
 *   `/sys/class/net/<node>/device/driver` 的软链目标（例如 qca-wcn6855）；
 *   `/sys/class/net/<node>/device` 的真实路径 / uevent / of_node compatible
 *   （例如 `/sys/devices/platform/soc/17110040.qcom,wcn6750`）。
 *
 * 输出口径（按可信度从高到低）：
 *   qcom + WCN6750  -> `Qualcomm(R) WCN6750`（真实芯片料号，优先）
 *   qcom + ICNSS2   -> `Qualcomm(R) ICNSS2`（没有 WCN 时的子系统兜底）
 *   只有 qcom       -> `Qualcomm(R)`
 *   都没有          -> `node`（wlan0 …）
 *
 * ICNSS / ICNSS2 是连接子系统（Integrated Connectivity SubSystem）的驱动节点名，
 * 可信度低于 WCN 料号；但早期机型没有 WCN 证据时，它仍可作为兜底型号，
 * 而不是直接只写厂商。多个证据源会全部扫完，WCN 可以覆盖先看到的 ICNSS，
 * ICNSS 不能覆盖已经找到的 WCN。
 *
 * 为什么还要看 device 本身：这台机器的 driver 只叫 `icnss2`，WCN 型号在
 * 上一层设备节点 `17110040.qcom,wcn6750` 里；只看 driver 会漏。
 */
static void net_wifi_display_name(const char *iface_path, const char *node,
                                  char *out, int capacity)
{
    // 调用方只在 vendor == Qualcomm 时进入；即使 PCI ID 能确认厂商、
    // 路径文本里没有 qcom 字样，也至少应显示厂商而不是退回 wlan0。
    bool has_qcom = true;

    char model[32];
    int model_rank = NET_MODEL_RANK_NONE;

    model[0] = '\0';

    char path[TM_PATH_MAX];

    snprintf(path, sizeof(path), "%s/device/driver", iface_path);
    net_scan_wifi_identity(path, &has_qcom, model, (int) sizeof(model),
                           &model_rank);

    snprintf(path, sizeof(path), "%s/device", iface_path);
    net_scan_wifi_identity(path, &has_qcom, model, (int) sizeof(model),
                           &model_rank);

    snprintf(path, sizeof(path), "%s/device/uevent", iface_path);
    net_scan_wifi_identity(path, &has_qcom, model, (int) sizeof(model),
                           &model_rank);

    snprintf(path, sizeof(path), "%s/device/of_node/compatible", iface_path);
    net_scan_wifi_identity(path, &has_qcom, model, (int) sizeof(model),
                           &model_rank);

    if (model[0] != '\0') {
        snprintf(out, (size_t) capacity, "Qualcomm(R) %s", model);
    } else if (has_qcom) {
        snprintf(out, (size_t) capacity, "Qualcomm(R)");
    } else {
        snprintf(out, (size_t) capacity, "%s", node);
    }
}


/** 芯片料号 token 的起始边界：不能从更长的单词/型号中间截出 bcm/rtl/rtw。 */
static bool net_wifi_token_starts_at(const char *text, const char *cursor)
{
    return cursor == text || !isalnum((unsigned char) cursor[-1]);
}


/**
 * 从无线身份文本里抽 Broadcom / Realtek 的**原始料号**。
 *
 * 只认完整、可核对的 token，不从驱动名猜系列或性能档：
 *   Broadcom: `bcm` + 4 位数字，如 `brcm,bcm4389-wifi` -> `BCM4389`
 *   Realtek : `rtl` + 4 位数字 + 至多两个字母后缀，如 `rtl8852bs` -> `RTL8852BS`
 *             `rtw88_8822ce` / `rtw89_8852be` -> `RTL8822CE` / `RTL8852BE`
 * `iwlwifi` 只是 Intel 驱动名，不据此编造型号；未知 token 保留厂商级显示。
 */
static void net_extract_wifi_bcm_rtl_model(const char *text, const char *vendor,
                                           char *out, int capacity)
{
    if (text == NULL || vendor == NULL || out == NULL || capacity <= 1 || out[0] != '\0') {
        return;
    }

    const bool want_broadcom = strcmp(vendor, "Broadcom") == 0;
    const bool want_realtek = strcmp(vendor, "Realtek") == 0;

    if (!want_broadcom && !want_realtek) {
        return;
    }

    for (const char *cursor = text; *cursor != '\0' && out[0] == '\0'; cursor++) {

        if (!net_wifi_token_starts_at(text, cursor)) {
            continue;
        }

        if (want_broadcom && ascii_upper(cursor[0]) == 'B' && ascii_upper(cursor[1]) == 'C'
            && ascii_upper(cursor[2]) == 'M' && isdigit((unsigned char) cursor[3])
            && isdigit((unsigned char) cursor[4]) && isdigit((unsigned char) cursor[5])
            && isdigit((unsigned char) cursor[6]) && !isalnum((unsigned char) cursor[7])) {

            snprintf(out, (size_t) capacity, "BCM%.4s", cursor + 3);
            return;
        }

        if (!want_realtek) {
            continue;
        }

        // rtl8822cs / rtl8852be / rtl8192cu：完整保留可核对的数字+字母后缀。
        if (ascii_upper(cursor[0]) == 'R' && ascii_upper(cursor[1]) == 'T'
            && ascii_upper(cursor[2]) == 'L' && isdigit((unsigned char) cursor[3])
            && isdigit((unsigned char) cursor[4]) && isdigit((unsigned char) cursor[5])
            && isdigit((unsigned char) cursor[6])) {

            const char *tail = cursor + 7;
            int suffix = 0;

            while (suffix < 2 && isalpha((unsigned char) tail[suffix])) {
                suffix++;
            }

            if (!isalnum((unsigned char) tail[suffix])) {
                int index = 0;

                for (int i = 0; i < 3 + 4 + suffix && index < capacity - 1; i++) {
                    out[index++] = ascii_upper(cursor[i]);
                }

                out[index] = '\0';
                return;
            }
        }

        // rtw8822c / rtw_8822ce / rtw88_8822ce / rtw89_8852be：前面的 rtw+代数只是驱动代号，
        // 显示时取后面的真实料号，统一规范成 RTL 前缀。
        if (ascii_upper(cursor[0]) == 'R' && ascii_upper(cursor[1]) == 'T'
            && ascii_upper(cursor[2]) == 'W') {

            const char *number = cursor + 3;

            if (*number == '_') {
                number++;
            }

            if (isdigit((unsigned char) number[0]) && isdigit((unsigned char) number[1])
                && number[2] == '_' && isdigit((unsigned char) number[3])) {
                number += 3;
            }

            if (!isdigit((unsigned char) number[0]) || !isdigit((unsigned char) number[1])
                || !isdigit((unsigned char) number[2]) || !isdigit((unsigned char) number[3])) {
                continue;
            }

            const char *tail = number + 4;
            int suffix = 0;

            while (suffix < 2 && isalpha((unsigned char) tail[suffix])) {
                suffix++;
            }

            if (isalnum((unsigned char) tail[suffix])) {
                continue;
            }

            int index = 0;

            for (const char *prefix = "RTL"; *prefix != '\0' && index < capacity - 1; prefix++) {
                out[index++] = *prefix;
            }

            for (int i = 0; i < 4 + suffix && index < capacity - 1; i++) {
                out[index++] = ascii_upper(number[i]);
            }

            out[index] = '\0';
            return;
        }
    }
}


/** Broadcom / Realtek 无线的显示名：确认料号才写具体型号，否则只写厂商。 */
static void net_wifi_bcm_rtl_display_name(const char *iface_path, const char *vendor,
                                          char *out, int capacity)
{
    char model[32];
    char path[TM_PATH_MAX];
    char text[TM_PATH_MAX];

    model[0] = '\0';

    // 与高通路径相同的证据优先级：driver 真实目标 -> uevent -> DT compatible。
    // uevent / compatible 是普通文件，要读内容；软链由 net_resolve_path_text 解析。
    snprintf(path, sizeof(path), "%s/device/driver", iface_path);

    if (net_resolve_path_text(path, text, (int) sizeof(text))) {
        net_extract_wifi_bcm_rtl_model(text, vendor, model, (int) sizeof(model));
    }

    if (model[0] == '\0') {

        snprintf(path, sizeof(path), "%s/device/uevent", iface_path);

        if (read_text_file(path, text, (int) sizeof(text)) > 0) {
            net_extract_wifi_bcm_rtl_model(text, vendor, model, (int) sizeof(model));
        }
    }

    if (model[0] == '\0') {

        snprintf(path, sizeof(path), "%s/device/of_node/compatible", iface_path);

        if (read_text_file(path, text, (int) sizeof(text)) > 0) {
            net_extract_wifi_bcm_rtl_model(text, vendor, model, (int) sizeof(model));
        }
    }

    if (model[0] != '\0') {
        snprintf(out, (size_t) capacity, "%s %s", vendor, model);
    } else {
        snprintf(out, (size_t) capacity, "%s", vendor);
    }
}


/** 从 sysfs 路径 / 文本里识别网卡厂商（只写能确认的，认不出就不发）。 */
static void net_vendor_from_text(const char *text, char *out, int capacity)
{
    if (text == NULL || text[0] == '\0' || out == NULL || capacity <= 1) {
        return;
    }

    static const struct {
        const char *needle;
        const char *vendor;
    } table[] = {
        {"qcom", "Qualcomm"},
        {"qca", "Qualcomm"},
        {"wcn", "Qualcomm"},
        {"icnss", "Qualcomm"},
        {"mediatek", "MediaTek"},
        {"mtk", "MediaTek"},
        {"14c3", "MediaTek"},
        {"0e8d", "MediaTek"},
        {"conninfra", "MediaTek"},
        {"wlan_drv_gen", "MediaTek"},
        {"mt66", "MediaTek"},
        {"mt76", "MediaTek"},
        {"mt79", "MediaTek"},
        {"wmt", "MediaTek"},
        {"bcmdhd", "Broadcom"},
        {"brcm", "Broadcom"},
        {"broadcom", "Broadcom"},
        {"realtek", "Realtek"},
        {"rtl", "Realtek"},
        {"intel", "Intel"},
        {"iwl", "Intel"},
    };

    for (size_t i = 0; i < sizeof(table) / sizeof(table[0]); i++) {

        if (net_text_contains_ci(text, table[i].needle)) {
            snprintf(out, (size_t) capacity, "%s", table[i].vendor);
            return;
        }
    }
}


/** PCI/USB 厂商 ID 兜底：平台驱动名看不出厂商时，这条最可靠。 */
static bool net_vendor_from_hardware_id(unsigned int id, const char *kind,
                                        char *out, int capacity)
{
    const char *vendor = NULL;

    if (strcmp(kind, "pci") == 0) {

        switch (id) {
            case 0x14c3: vendor = "MediaTek"; break;
            case 0x17cb: vendor = "Qualcomm"; break;
            case 0x14e4: vendor = "Broadcom"; break;
            case 0x10ec: vendor = "Realtek"; break;
            case 0x8086: vendor = "Intel"; break;
            default: break;
        }
    } else {

        switch (id) {
            case 0x0e8d: vendor = "MediaTek"; break;
            case 0x0bda: vendor = "Realtek"; break;
            case 0x0a5c: vendor = "Broadcom"; break;
            case 0x17cb: vendor = "Qualcomm"; break;
            case 0x8087: vendor = "Intel"; break;
            default: break;
        }
    }

    if (vendor == NULL) {
        return false;
    }

    snprintf(out, (size_t) capacity, "%s", vendor);

    return true;
}


/**
 * 一块网卡的厂商：先看 device/driver 的软链目标，再看 device 本体路径，
 * 然后读 device/uevent，最后用 PCI/USB 厂商 ID 兜底。
 * 证据不明确就不写，避免把别家无线也套进高通命名规则。
 */
static void net_vendor_of(const char *iface_path, const char *node, char *out, int capacity)
{
    if (out == NULL || capacity <= 1) {
        return;
    }

    out[0] = '\0';

    char path[TM_PATH_MAX];
    char text[TM_PATH_MAX];

    snprintf(path, sizeof(path), "%s/device/driver", iface_path);

    if (net_resolve_path_text(path, text, (int) sizeof(text))) {
        net_vendor_from_text(text, out, capacity);
    }

    if (out[0] == '\0') {

        snprintf(path, sizeof(path), "%s/device", iface_path);

        if (net_resolve_path_text(path, text, (int) sizeof(text))) {
            net_vendor_from_text(text, out, capacity);
        }
    }

    if (out[0] == '\0') {

        snprintf(path, sizeof(path), "%s/device/uevent", iface_path);

        if (read_text_file(path, text, (int) sizeof(text)) > 0) {
            net_vendor_from_text(text, out, capacity);
        }
    }

    if (out[0] == '\0') {

        unsigned int hardware_id = 0;

        snprintf(path, sizeof(path), "%s/device/vendor", iface_path);

        if (net_read_hex_id(path, &hardware_id)) {
            net_vendor_from_hardware_id(hardware_id, "pci", out, capacity);
        }
    }

    if (out[0] == '\0') {

        unsigned int hardware_id = 0;

        snprintf(path, sizeof(path), "%s/device/idVendor", iface_path);

        if (net_read_hex_id(path, &hardware_id)) {
            net_vendor_from_hardware_id(hardware_id, "usb", out, capacity);
        }
    }

    if (out[0] == '\0') {
        net_vendor_from_text(node, out, capacity);
    }
}


/** 接口名是否以某一组前缀开头（移动网络这类没有 sysfs 标记，只能按名字分）。 */
static bool net_name_has_prefix(const char *name, const char *const *prefixes, size_t count)
{
    if (name == NULL) {
        return false;
    }

    for (size_t i = 0; i < count; i++) {

        size_t length = strlen(prefixes[i]);

        if (strncmp(name, prefixes[i], length) == 0) {
            return true;
        }
    }

    return false;
}


/**
 * 是不是 tun 隧道接口（tun0 / tun1 …，只认 tun + 纯数字）。
 *
 * 这类接口在 sysfs 上没有 device 链接，角色单独标成 VPN；排序时不能和
 * dummy0 / gre0 / sit0 这些内核虚拟接口混在一起按名字排 —— 后者的名字
 * 大多在 tun0 前面，会把 VPN 挤出 TM_OUT_NETWORK_MAX。
 */
static bool net_is_tun_interface(const char *iface)
{
    if (iface == NULL || strncmp(iface, "tun", 3) != 0) {
        return false;
    }

    const char *cursor = iface + 3;

    if (*cursor == '\0') {
        return false;
    }

    while (*cursor != '\0') {

        if (*cursor < '0' || *cursor > '9') {
            return false;
        }

        cursor++;
    }

    return true;
}


/**
 * 这些内核虚拟接口不登记，也不进入网络设备采集。
 *
 * 目的不是"按 virtual 猜"，而是只排除明确不需要的默认壳：
 * dummy / erspan / gre / gretap / ifb / ip6_vti / ip6gre / ip6tnl / ip_vti /
 * lo / r_rmnet / sit / tunl。
 *
 * 注意：
 *   - `br*` 网桥要留（用户要统计桥的收发），不能因为它是虚拟设备就排掉；
 *   - `tunl` 是 ipip 的 fallback（tunl0），不是 VPN 的 tun0；
 *   - `r_rmnet` 是高通/Android 的逻辑网卡，不是普通的 rmnet_data；
 *   - 用前缀匹配而不是 `virtual` 字段，避免再为每个接口读 /device。
 */
static bool net_is_excluded_iface(const char *iface)
{
    static const char *const excluded_prefixes[] = {
        "dummy", "erspan", "gre", "gretap", "ifb",
        "ip6_vti", "ip6gre", "ip6tnl", "ip_vti",
        "r_rmnet", "sit", "tunl"
    };

    if (iface == NULL || iface[0] == '\0') {
        return false;
    }

    // 回环只认完整名字，避免误伤 lowpan* 这类接口
    if (strcmp(iface, "lo") == 0) {
        return true;
    }

    return net_name_has_prefix(iface, excluded_prefixes,
                               sizeof(excluded_prefixes) / sizeof(excluded_prefixes[0]));
}


/**
 * 接口角色：只按"能不能在 sysfs 上找到硬件证据"分，不按名字猜。
 *
 *   WIFI      : wireless / phy80211 标记存在（wlan0 / wifi0 / wl* 都归这里）
 *   BLUETOOTH : bt-pan / bt-pan0 / bnep* 这类蓝牙 PAN 接口
 *   CELLULAR  : 名字命中 rmnet / ccmni / pdp / wwan 这类移动网络接口
 *   VPN       : tun0 / tun1 … 隧道接口（不再落到"其他"）
 *   ETHERNET  : 其余全部按以太网报 —— 包含 eth0 / eth1、usb0、rndis0、
 *               ncm0、ecm0，以及 br* 网桥、veth 等上层要统计的虚拟接口。
 *
 * net_is_excluded_iface() 已经把不需要的内核默认壳挡在登记之前；
 * "要不要注册到性能页"仍由上层决定，见 PerformanceManager.isRegisteredNetwork()。
 */
static const char *net_role_of(const char *iface_path, const char *iface)
{
    static const char *const bluetooth_prefixes[] = {
        "bt-pan", "bt_pan", "bnep"
    };

    static const char *const cellular_prefixes[] = {
        "rmnet", "ccmni", "ccemni", "pdp", "wwan", "seth", "sr-mham", "v4-rmnet"
    };

    if (net_is_wireless(iface_path)) {
        return TM_NET_ROLE_WIFI;
    }

    if (net_name_has_prefix(iface, bluetooth_prefixes,
                            sizeof(bluetooth_prefixes) / sizeof(bluetooth_prefixes[0]))) {
        return TM_NET_ROLE_BLUETOOTH;
    }

    if (net_name_has_prefix(iface, cellular_prefixes,
                            sizeof(cellular_prefixes) / sizeof(cellular_prefixes[0]))) {
        return TM_NET_ROLE_CELLULAR;
    }

    if (net_is_tun_interface(iface)) {
        return TM_NET_ROLE_VPN;
    }

    return TM_NET_ROLE_ETHERNET;
}


/**
 * 读度的入口：把 /sys/class/net 下的**全部**接口枚举出来（只跳过 lo）。
 *
 * 与旧版不同：这里不再过滤 rmnet / tun 这类名字。底层只负责"报事实"，
 * 上层按角色挑要显示的类别；过滤放在这里的话，上层永远拿不到以太网 / 移动网络，
 * 以后要放开就得改底层。
 *
 * 但顺序要保证"真网卡排在前面"：先按角色优先级（WIFI > 物理以太网 / USB 网络 >
 * 蓝牙 PAN > CELLULAR > VPN > 虚拟以太网），同角色再按接口名字典序，
 * 这样 TM_OUT_NETWORK_MAX 个名额不会被 rmnet_ 一大家子占满。
 * tun 单独提前：它是用户真正会看的一类网卡，不能被 dummy0 / gre0 / sit0 这些名字更靠前的
 * 内核虚拟接口挤出名额；虚拟以太网排在最后，名额不够时先牺牲它们。
 */
static int compare_network_ref(const void *left, const void *right)
{
    const TmDeviceRef *a = (const TmDeviceRef *) left;
    const TmDeviceRef *b = (const TmDeviceRef *) right;

    int rank_a = 3;
    int rank_b = 3;

    if (strncmp(a->path, "/sys/class/net/", 15) == 0) {

        const char *role_a = net_role_of(a->path, a->name);
        const char *role_b = net_role_of(b->path, b->name);

        // 排序只按角色：无线 → 以太网（含 br 网桥 / USB 网络）→ 蓝牙 PAN →
        // 蜂窝 → VPN → 其它。内核默认虚拟壳已在登记前排除，这里不再读 /device。
        rank_a = (strcmp(role_a, TM_NET_ROLE_WIFI) == 0) ? 0
               : (strcmp(role_a, TM_NET_ROLE_ETHERNET) == 0) ? 1
               : (strcmp(role_a, TM_NET_ROLE_BLUETOOTH) == 0) ? 2
               : (strcmp(role_a, TM_NET_ROLE_CELLULAR) == 0) ? 3
               : (strcmp(role_a, TM_NET_ROLE_VPN) == 0) ? 4 : 5;

        rank_b = (strcmp(role_b, TM_NET_ROLE_WIFI) == 0) ? 0
               : (strcmp(role_b, TM_NET_ROLE_ETHERNET) == 0) ? 1
               : (strcmp(role_b, TM_NET_ROLE_BLUETOOTH) == 0) ? 2
               : (strcmp(role_b, TM_NET_ROLE_CELLULAR) == 0) ? 3
               : (strcmp(role_b, TM_NET_ROLE_VPN) == 0) ? 4 : 5;
    }

    if (rank_a != rank_b) {
        return (rank_a < rank_b) ? -1 : 1;
    }

    return strcmp(a->name, b->name);
}


/** 登记一块网卡：枚举与固定路径两趟共用（按接口名去重，stat 确认存在）。 */
static int net_add_iface(TmDeviceRef *out, int capacity, int count, const char *iface)
{
    if (iface == NULL || iface[0] == '\0' || iface[0] == '.') {
        return count;
    }

    // 内核默认虚拟壳（dummy / gre / ifb / r_rmnet …）不登记，
    // 连 stat 都不做；br* 网桥要统计，不在此列。
    if (net_is_excluded_iface(iface)) {
        return count;
    }

    for (int i = 0; i < count; i++) {

        if (strcmp(out[i].name, iface) == 0) {
            return count;
        }
    }

    if (count >= capacity) {
        return count;
    }

    char probe[TM_PATH_MAX];
    struct stat info;

    snprintf(probe, sizeof(probe), "/sys/class/net/%s", iface);

    if (stat(probe, &info) != 0) {
        return count;
    }

    snprintf(out[count].path, sizeof(out[count].path), "/sys/class/net/%s", iface);

    snprintf(out[count].name, sizeof(out[count].name), "%s", iface);

    return count + 1;
}

/**
 * 枚举网卡：扫 /sys/class/net。
 *
 * `dummy / gre / ifb / r_rmnet / lo` 这类明确不需要的内核默认壳由
 * net_is_excluded_iface() 直接跳过，连固定候选的 stat 都不做；`br*` 网桥保留，
 * 因为上层要统计桥的收发。排序只按角色，不再读 /device 判断虚拟。
 *
 * 两趟走：枚举 + 常见接口名的固定路径。接口名是内核/厂商起的（wlan0、rmnet_data0
 * 这些），列不了目录时按固定候选逐个 stat，读到就登记 —— 上层再用 isRegisteredNetwork
 * 决定收不收、叫什么名字，底层只负责"这个接口存在"。
 */
int enumerate_network_devices(TmDeviceRef *out, int capacity)
{
    if (out == NULL || capacity <= 0) {
        return 0;
    }

    // 关键：先收进一个够大的候选数组，扫完、补完固定候选、排完序，最后才截到
    // 调用方给的容量。不能一边 readdir 一边按 capacity 截断 —— wlan0 在本机
    // readdir 里排第 27 位，容量 24 时会在排序前就被丢掉。
    TmDeviceRef candidates[TM_NET_SCAN_MAX];

    int count = 0;

    DIR *dir = opendir("/sys/class/net");

    if (dir != NULL) {

        struct dirent *entry;

        while ((entry = readdir(dir)) != NULL) {
            count = net_add_iface(candidates, TM_NET_SCAN_MAX, count, entry->d_name);
        }

        closedir(dir);
    }

    static const char *const fixed_ifaces[] = {
        "wlan0",
        "wlan1",
        "wlan2",
        "wlan3",
        "eth0",
        "eth1",
        "usb0",
        "rndis0",
        "ncm0",
        "ecm0",
        "bt-pan",
        "bt-pan0",
        "bnep0",
        "bnep1",
        "rmnet0",
        "rmnet_data0",
        "rmnet_data1",
        "ccmni0",
        "pdp0",
        "wwan0",
        "tun0",
    };

    for (size_t i = 0; i < sizeof(fixed_ifaces) / sizeof(fixed_ifaces[0]); i++) {
        count = net_add_iface(candidates, TM_NET_SCAN_MAX, count, fixed_ifaces[i]);
    }

    // 联发科的蜂窝接口名不是固定的 rmnet：同一台机器会挂 ccmni0…ccmniN
    // （不同 PDN / 双卡各一条），编号不连续，固定列表只写一个 ccmni0 会漏掉
    // 真正有地址的那条（现场快照里活动接口是 ccmni1）。
    //
    // 这里只补联发科命名，不动 rmnet 那一套高通规则；目录枚举正常时这些名字
    // 会先被 net_add_iface 按接口名去重，不会重复登记。
    for (int index = 0; index < 20; index++) {

        char name[16];

        snprintf(name, sizeof(name), "ccmni%d", index);

        count = net_add_iface(candidates, TM_NET_SCAN_MAX, count, name);
    }

    // 老一点的 MTK 内核用 ccemniN 命名 CDMA / 早期 LTE 接口，数量很少
    for (int index = 0; index < 4; index++) {

        char name[16];

        snprintf(name, sizeof(name), "ccemni%d", index);

        count = net_add_iface(candidates, TM_NET_SCAN_MAX, count, name);
    }

    if (count > 1) {
        qsort(candidates, (size_t) count, sizeof(TmDeviceRef), compare_network_ref);
    }

    int emit = (count < capacity) ? count : capacity;

    if (emit > 0) {
        memcpy(out, candidates, (size_t) emit * sizeof(TmDeviceRef));
    }

    for (int i = 0; i < emit; i++) {

        // id 是稳定索引（network0 / network1）；具体是哪块网卡由 iface 说明
        snprintf(out[i].id, sizeof(out[i].id), "network%d", i);

        ensure_device_name(out[i].name, (int) sizeof(out[i].name));
    }

    return emit;
}


/** 在 "键: 值" 形式的文本里取值，允许行首有空白（iw 的输出每行前面都有制表符）。 */
static bool net_find_value(const char *text, const char *key, char *out, int capacity)
{
    if (text == NULL || text[0] == '\0' || capacity <= 0) {
        return false;
    }

    size_t key_length = strlen(key);

    const char *cursor = text;

    while (*cursor != '\0') {

        const char *line = cursor;

        while (*line == ' ' || *line == '\t') {
            line++;
        }

        if (strncmp(line, key, key_length) == 0) {

            const char *value = line + key_length;

            while (*value == ' ' || *value == '\t') {
                value++;
            }

            int index = 0;

            while (*value != '\0' && *value != '\n' && index < capacity - 1) {
                out[index++] = *value++;
            }

            while (index > 0 && (out[index - 1] == ' ' || out[index - 1] == '\t')) {
                index--;
            }

            out[index] = '\0';

            return index > 0;
        }

        const char *newline = strchr(cursor, '\n');

        if (newline == NULL) {
            break;
        }

        cursor = newline + 1;
    }

    return false;
}


/**
 * 在整段文本里找内联的 `键: 值, ...` 字段。
 *
 * Android 的 `cmd wifi status` 把 WifiInfo 的所有字段挤在同一行：
 *   `WifiInfo: SSID: xxx, ..., Wi-Fi standard: 4, ...`
 * 原来的 net_find_value() 只认行首键，找不到这种字段；
 * 这里从任意位置开始取，读到逗号 / 换行为止。
 */
static bool net_find_inline_value(const char *text, const char *key,
                                  char *out, int capacity)
{
    if (text == NULL || key == NULL || out == NULL || capacity <= 1) {
        return false;
    }

    size_t key_length = strlen(key);

    const char *cursor = text;

    while ((cursor = strstr(cursor, key)) != NULL) {

        const char *value = cursor + key_length;

        while (*value == ' ' || *value == '\t') {
            value++;
        }

        int index = 0;

        while (*value != '\0' && *value != '\n' && *value != '\r'
               && *value != ',' && index < capacity - 1) {
            out[index++] = *value++;
        }

        while (index > 0 && (out[index - 1] == ' ' || out[index - 1] == '\t')) {
            index--;
        }

        out[index] = '\0';

        if (index > 0) {
            return true;
        }

        cursor += key_length;
    }

    return false;
}


/**
 * Android WifiInfo.getWifiStandard() 的数字值 -> 802.11 代际。
 *
 * 数字定义见 android.net.wifi.ScanResult：
 *   1 = LEGACY（802.11a/b/g）、4 = 11n、5 = 11ac、
 *   6 = 11ax、7 = 11ad、8 = 11be。
 * `cmd wifi status` 输出的是 `Wi-Fi standard: 4` 这种数字；
 * 个别 OEM 也可能直接写 `11ax`，所以两种都认。
 */
static bool net_standard_from_android_value(const char *value,
                                            char *out, int capacity)
{
    if (value == NULL || value[0] == '\0' || out == NULL || capacity <= 1) {
        return false;
    }

    if (net_text_contains_ci(value, "11be")) {

        snprintf(out, (size_t) capacity, "802.11be");
        return true;

    } else if (net_text_contains_ci(value, "11ax")) {

        snprintf(out, (size_t) capacity, "802.11ax");
        return true;

    } else if (net_text_contains_ci(value, "11ac")) {

        snprintf(out, (size_t) capacity, "802.11ac");
        return true;

    } else if (net_text_contains_ci(value, "11ad")) {

        snprintf(out, (size_t) capacity, "802.11ad");
        return true;

    } else if (net_text_contains_ci(value, "11n")) {

        snprintf(out, (size_t) capacity, "802.11n");
        return true;
    }

    int code = atoi(value);

    const char *standard = NULL;

    switch (code) {
        case 1: standard = "802.11a/b/g"; break;
        case 4: standard = "802.11n"; break;
        case 5: standard = "802.11ac"; break;
        case 6: standard = "802.11ax"; break;
        case 7: standard = "802.11ad"; break;
        case 8: standard = "802.11be"; break;
        default: break;
    }

    if (standard == NULL) {
        return false;
    }

    snprintf(out, (size_t) capacity, "%s", standard);

    return true;
}


/**
 * 清理 SSID 展示文本：去掉首尾空白，以及最外层成对包裹的引号。
 *
 * Android 的 `cmd wifi status` 会把 WifiInfo 里的 SSID 写成
 * `SSID: "Xiaomi_5G"`，而 `iw` 通常直接写 `Xiaomi_5G`。
 * ADB / root 身份会走到 cmd wifi 这条路径，如果不清理，界面就会多出一对引号。
 * 只去掉最外层成对的 " 或 '；SSID 内部的引号保持原样。
 */
static void net_clean_ssid(char *ssid)
{
    if (ssid == NULL) {
        return;
    }

    char *start = ssid;

    while (*start == ' ' || *start == '\t') {
        start++;
    }

    size_t length = strlen(start);

    while (length > 0
           && (start[length - 1] == ' '
               || start[length - 1] == '\t'
               || start[length - 1] == '\r'
               || start[length - 1] == '\n')) {
        length--;
    }

    if (length >= 2
        && ((start[0] == '"' && start[length - 1] == '"')
            || (start[0] == '\'' && start[length - 1] == '\''))) {
        start++;
        length -= 2;
    }

    if (start != ssid) {
        memmove(ssid, start, length);
    }

    ssid[length] = '\0';
}


/**
 * Android 的无线链路兜底：`cmd wifi status` 直接读 WifiInfo。
 *
 * 为什么需要它：很多 Android 镜像根本没有 `iw`（本机 shell 实测
 * `/system/bin/sh: iw: inaccessible or not found`），但 `cmd wifi status`
 * 会输出 SSID / Frequency / RSSI 和 `Wi-Fi standard: 4`。
 * 它描述的是当前 STA 连接，只对 wlan0 使用，避免把 STA 的 SSID / 代际
 * 错误盖到 wlan2 热点或 p2p0 上；热点仍走内置 nl80211 / hostapd 配置那条路。
 *
 * 这是 Android 专用兜底，标准 Linux 没有 cmd 时直接失败，不影响原路径。
 */
static bool net_read_android_wifi_status(const char *iface, TmNetLink *out)
{
    if (iface == NULL || out == NULL || strcmp(iface, "wlan0") != 0) {
        return false;
    }

    FILE *file = popen("cmd wifi status 2>&1", "r");

    if (file == NULL) {
        return false;
    }

    char text[4096];

    int total = 0;

    while (total < (int) sizeof(text) - 1) {

        size_t got = fread(text + total, 1, (size_t) (sizeof(text) - 1 - total), file);

        if (got == 0) {
            break;
        }

        total += (int) got;
    }

    text[total] = '\0';

    pclose(file);

    bool found = false;

    char value[128];

    if (out->ssid[0] == '\0'
        && net_find_inline_value(text, "SSID:", value, (int) sizeof(value))) {

        snprintf(out->ssid, sizeof(out->ssid), "%s", value);
        found = true;
    }

    if (out->freq_mhz[0] == '\0'
        && net_find_inline_value(text, "Frequency:", value, (int) sizeof(value))) {

        int mhz = 0;

        if (sscanf(value, "%d", &mhz) == 1 && mhz > 0) {
            snprintf(out->freq_mhz, sizeof(out->freq_mhz), "%d", mhz);
            found = true;
        }
    }

    if (!out->has_signal
        && net_find_inline_value(text, "RSSI:", value, (int) sizeof(value))) {

        double dbm = 0.0;

        if (sscanf(value, "%lf", &dbm) == 1) {
            out->has_signal = true;
            out->signal_dbm = dbm;
            found = true;
        }
    }

    if (out->link_standard[0] == '\0'
        && net_find_inline_value(text, "Wi-Fi standard:", value, (int) sizeof(value))) {

        if (net_standard_from_android_value(value,
                                            out->link_standard,
                                            (int) sizeof(out->link_standard))) {
            found = true;
        }
    }

    // 老一点的输出没有 WifiInfo 行，只有这句；再兜一次 SSID。
    if (out->ssid[0] == '\0') {

        const char *connected = strstr(text, "Wifi is connected to ");

        if (connected != NULL) {

            const char *quote = strchr(connected, '"');

            if (quote != NULL) {

                const char *end = strchr(quote + 1, '"');

                if (end != NULL && end > quote + 1) {

                    size_t length = (size_t) (end - quote - 1);

                    if (length >= sizeof(out->ssid)) {
                        length = sizeof(out->ssid) - 1;
                    }

                    memcpy(out->ssid, quote + 1, length);
                    out->ssid[length] = '\0';
                    found = true;
                }
            }
        }
    }

    return found;
}


/**
 * 无线链路查询：改走 iw.c 的内置 nl80211，不再 popen 外部 iw。
 *
 * 与 `iw dev <if> link` 的字段口径保持一致：
 *   SSID / freq / signal / tx 或 rx bitrate / 802.11 代际。
 *
 * @return true = 内核明确拒绝（EPERM / EACCES），上层可以走
 *         `cmd wifi status` 或 /proc/net/wireless 兜底；
 *         false = 查询成功，或者只是没连上 / 没这项数据。
 */
static bool net_read_iw_link(const char *iface, TmNetLink *out)
{
    memset(out, 0, sizeof(*out));

    IwLinkInfo info;

    int result = iw_query_link(iface, &info);

    if (result < 0) {
        return result == -EPERM || result == -EACCES;
    }

    snprintf(out->ssid, sizeof(out->ssid), "%s", info.ssid);

    if (info.freq_mhz > 0) {
        snprintf(out->freq_mhz, sizeof(out->freq_mhz), "%d", info.freq_mhz);
    }

    snprintf(out->if_type, sizeof(out->if_type), "%s", info.if_type);

    if (info.has_signal) {
        out->has_signal = true;
        out->signal_dbm = (double) info.signal_dbm;
    }

    if (info.has_link_speed && info.link_speed_mbps > 0.0) {

        out->has_link_speed = true;
        out->link_speed_mbps = info.link_speed_mbps;

    } else if (info.has_rx_link_speed && info.rx_link_speed_mbps > 0.0) {

        out->has_link_speed = true;
        out->link_speed_mbps = info.rx_link_speed_mbps;
    }

    if (info.link_standard[0] != '\0') {
        snprintf(out->link_standard, sizeof(out->link_standard), "%s",
                 info.link_standard);
    }

    return info.denied;
}


/**
 * 从 `iw dev <if> station dump` 里找对端的速率行。
 *
 * 已由 iw.c 的 GET_STATION dump 内建实现：热点 / P2P GO 自己不是 STA，
 * `link` 没有 tx bitrate；但只要有客户端连上来，station dump 会给出该
 * 客户端的 rx/tx bitrate，里面同样带 HE / VHT / HT。这里保留一个薄包装，
 * 给 hostapd 配置读取失败的分支兜底，不再起外部 iw 进程。
 */
static bool net_read_station_standard(const char *iface, char *out, int capacity)
{
    if (out == NULL || capacity <= 1) {
        return false;
    }

    out[0] = '\0';

    return iw_query_ap_client_standard(iface, out, capacity) == 0;
}


/**
 * hostapd 配置是否说的就是这块网卡。
 *
 * 带接口名的文件名（hostapd_wlan2.conf）可以直接信；通用 hostapd.conf
 * 必须看里面 interface= 行，否则可能把另一块网卡的配置套上来。
 */
static bool net_hostapd_config_matches(const char *config, const char *iface, bool named_file)
{
    char value[64];

    if (net_find_value(config, "interface=", value, (int) sizeof(value))) {
        return strcmp(value, iface) == 0;
    }

    return named_file;
}


/**
 * 热点 AP 的连接类型：hostapd 配置里直接写着代际开关。
 *
 * 本机高通实测 `/data/vendor/wifi/hostapd/hostapd_wlan2.conf` 含：
 *   ieee80211n=1 / ieee80211ac=1 / ieee80211ax=1 / ieee80211be=0
 * 所以当前热点就是 802.11ax。联发科/OEM 有的用通用 hostapd.conf，
 * 因此同时认带接口名的文件和通用文件，并用 interface= 校验归属。
 * 配置读不到时，再用 station dump 的客户端速率兜底；
 * 一个客户端都没有时没有真实链路可报，返回 false 由上层写“不支持”。
 */
static bool net_read_ap_standard(const char *iface, char *out, int capacity)
{
    if (out == NULL || capacity <= 1) {
        return false;
    }

    out[0] = '\0';

    char path[TM_PATH_MAX];

    char config[2048];

    static const char *const config_formats[] = {
        "/data/vendor/wifi/hostapd/hostapd_%s.conf",
        "/data/misc/wifi/hostapd/hostapd_%s.conf",
        "/data/vendor/wifi/hostapd/hostapd.conf",
        "/data/misc/wifi/hostapd/hostapd.conf",
        "/data/vendor/wifi/wpa/hostapd.conf",
        "/data/misc/wifi/wpa/hostapd.conf",
    };

    for (size_t i = 0; i < sizeof(config_formats) / sizeof(config_formats[0]); i++) {

        bool named_file = strstr(config_formats[i], "%s") != NULL;

        if (named_file) {
            snprintf(path, sizeof(path), config_formats[i], iface);
        } else {
            snprintf(path, sizeof(path), "%s", config_formats[i]);
        }

        if (read_text_file(path, config, (int) sizeof(config)) <= 0) {
            continue;
        }

        if (!net_hostapd_config_matches(config, iface, named_file)) {
            continue;
        }

        if (strstr(config, "ieee80211be=1") != NULL) {

            snprintf(out, (size_t) capacity, "802.11be");

        } else if (strstr(config, "ieee80211ax=1") != NULL) {

            snprintf(out, (size_t) capacity, "802.11ax");

        } else if (strstr(config, "ieee80211ac=1") != NULL) {

            snprintf(out, (size_t) capacity, "802.11ac");

        } else if (strstr(config, "ieee80211n=1") != NULL) {

            snprintf(out, (size_t) capacity, "802.11n");
        }

        if (out[0] != '\0') {
            return true;
        }
    }

    return net_read_station_standard(iface, out, capacity);
}


/**
 * 无线接口正在承担的角色：
 *   station : 普通 STA（wlan0，已连上才有 SSID）
 *   hotspot : SoftAP（wlan2，type=AP；本机热点开启时出现）
 *   direct  : Wi‑Fi Direct / P2P（p2p0，连上组后 link 才有 SSID）
 *   aware   : Wi‑Fi Aware / NAN（wifi-aware0，本产品不展示）
 *
 * 这里只回答“这个无线接口承担什么角色”，不再回答“现在是否在工作”。
 * active 完全可以由上层用 SSID / operstate 判断，后端不再重复算一份独立字段。
 * 名字只是厂商实现细节，能拿到 nl80211 type 时以 type 为准；p2p0 有些驱动
 * 即使空闲也报 managed，所以再按 p2p 前缀兜底。
 */
static void net_wifi_function_of(const char *node, const TmNetLink *link,
                                 char *out, int capacity)
{
    if (out == NULL || capacity <= 1) {
        return;
    }

    static const char *const aware_prefixes[] = {"wifi-aware", "aware"};

    static const char *const p2p_prefixes[] = {"p2p", "wifi-direct"};

    bool is_aware = net_name_has_prefix(node, aware_prefixes,
                                        sizeof(aware_prefixes) / sizeof(aware_prefixes[0]))
                    || strcmp(link->if_type, "NAN") == 0;

    bool is_p2p_type = strncmp(link->if_type, "P2P", 3) == 0;

    bool is_p2p = net_name_has_prefix(node, p2p_prefixes,
                                      sizeof(p2p_prefixes) / sizeof(p2p_prefixes[0]))
                  || is_p2p_type;

    bool is_ap = strcmp(link->if_type, "AP") == 0;

    const char *function = "station";

    if (is_aware) {
        function = "aware";
    } else if (is_p2p) {
        function = "direct";
    } else if (is_ap) {
        function = "hotspot";
    }

    snprintf(out, (size_t) capacity, "%s", function);
}


/**
 * 信号强度百分比：优先用 iw 给的 dBm，退回 /proc/net/wireless 的 level 列。
 *
 * 换算口径与 Windows 一致：percent = 2 × (dBm + 100)，夹到 0..100。
 * （-50 dBm ≈ 100%，-70 dBm ≈ 60%，-90 dBm ≈ 20%。）
 */
static bool net_signal_percent(const char *iface, const TmNetLink *link, double *out)
{
    double dbm = 0.0;

    bool has = false;

    if (link != NULL && link->has_signal) {

        dbm = link->signal_dbm;

        has = true;

    } else {

        char text[4096];

        if (read_text_file("/proc/net/wireless", text, (int) sizeof(text)) > 0) {

            char line[256];

            snprintf(line, sizeof(line), "%s:", iface);

            const char *cursor = text;

            while (*cursor != '\0') {

                const char *start = cursor;

                const char *newline = strchr(cursor, '\n');

                size_t length = (newline != NULL) ? (size_t) (newline - cursor) : strlen(cursor);

                if (strncmp(start, line, strlen(line)) == 0 && length < sizeof(line)) {

                    char row[256];

                    memcpy(row, start, length);

                    row[length] = '\0';

                    // 形如 "wlan0: 0000   51.  -56.   0   0   0   0   0   0"，
                    // 第 2 个数是链路质量，第 3 个是信号电平（dBm）
                    double status = 0.0;
                    double quality = 0.0;
                    double level = 0.0;

                    if (sscanf(row + strlen(line), "%lf %lf %lf", &status, &quality, &level) >= 3) {

                        if (level < 0.0) {
                            dbm = level;
                            has = true;
                        } else if (quality >= 0.0) {
                            *out = quality;
                            return true;
                        }
                    }

                    break;
                }

                if (newline == NULL) {
                    break;
                }

                cursor = newline + 1;
            }
        }
    }

    if (!has) {
        return false;
    }

    double percent = (dbm + 100.0) * 2.0;

    if (percent < 0.0) {
        percent = 0.0;
    }

    if (percent > 100.0) {
        percent = 100.0;
    }

    *out = percent;

    return true;
}


/* ============================================================
 * 无线慢字段的后台缓存
 *
 * 内置 nl80211 查询通常 < 1 毫秒；只有内核拒绝时才退 `cmd wifi status`，
 * 那一步是外部进程、几十到几百毫秒。它们都不能出现在设备快照请求线程里。
 * 设备快照（typeCode=5）和详情快照（typeCode=8）的请求路径上否则
 * 每一帧都要等 popen。这里按 DiskDevice.c 的模型做一份常驻缓存：
 *   - 一个后台线程轮询所有 WLAN 接口；
 *   - 采集在锁外完成，提交/读取只持极短锁；
 *   - 快照只读缓存，读不到就按 NO_BASELINE 发，不再现场查询。
 * ============================================================ */

typedef struct {
    char iface[TM_NET_IFACE_MAX];
    TmNetLink link;
    char wifi_function[24];
    bool has_signal;
    double signal_percent;
    bool iw_denied;
    bool valid;
    long long updated_ms;
} TmNetWifiCache;

static TmNetWifiCache g_net_slow[TM_NET_SLOW_MAX];

static int g_net_slow_count = 0;

static pthread_mutex_t g_net_slow_lock = PTHREAD_MUTEX_INITIALIZER;

static pthread_cond_t g_net_slow_ready_cond = PTHREAD_COND_INITIALIZER;

/** 第一轮完整轮询是否走完；只在锁内读写。 */
static bool g_net_slow_ready = false;

/** 采样线程是否已启动（只由启动函数和 main 读写，不进快照路径）。 */
static bool g_net_slow_thread_on = false;

/** 找已有的缓存槽（不新建）。调用方必须持锁。 */
static TmNetWifiCache *net_slow_find_locked(const char *iface)
{
    if (iface == NULL || iface[0] == '\0') {
        return NULL;
    }

    for (int i = 0; i < g_net_slow_count; i++) {

        if (strcmp(g_net_slow[i].iface, iface) == 0) {
            return &g_net_slow[i];
        }
    }

    return NULL;
}

/**
 * 采一个 WLAN 接口的全部慢字段。
 *
 * 顺序与旧版 build_network_* 完全一致：先 link，再 info 补热点/接口类型，
 * 最后对 wlan0 用 cmd wifi status 兜底。所有命令都在锁外执行。
 */
static void net_collect_wifi_slow(const char *iface, TmNetWifiCache *entry)
{
    if (iface == NULL || entry == NULL) {
        return;
    }

    memset(entry, 0, sizeof(*entry));

    snprintf(entry->iface, sizeof(entry->iface), "%s", iface);

    TmNetLink link;

    memset(&link, 0, sizeof(link));

    bool iw_denied = net_read_iw_link(iface, &link);

    // 内置 nl80211 的 GET_INTERFACE 已经带回 type / SSID，热点接口不需要
    // 再额外跑一次 `iw info`；这里直接看 link 里的接口类型即可。

    if (link.if_type[0] == '\0' || strcmp(link.if_type, "managed") == 0) {

        if (net_read_android_wifi_status(iface, &link)) {
            iw_denied = false;
        }
    }

    net_clean_ssid(link.ssid);

    char wifi_function[24];

    wifi_function[0] = '\0';

    net_wifi_function_of(iface, &link, wifi_function, (int) sizeof(wifi_function));

    // 热点 / P2P GO 优先读 hostapd 的 ieee80211ax/ac 配置；配置不可读时
    // net_read_ap_standard() 会退到内置 station dump 的客户端速率。
    // 不能因为 link 里已经有客户端代际就跳过 hostapd：配置才是热点能力的
    // 权威口径，客户端速率只说明当前协商结果。
    if (strcmp(wifi_function, "hotspot") == 0
        || strcmp(wifi_function, "direct") == 0) {

        net_read_ap_standard(iface, link.link_standard,
                             (int) sizeof(link.link_standard));
    }

    double signal = 0.0;

    bool has_signal = net_signal_percent(iface, &link, &signal);

    // 与 typeCode=8 同一口径：热点 / 直连自身没有 STA 链路信号时按满格。
    if (strcmp(wifi_function, "hotspot") == 0) {

        signal = 100.0;
        has_signal = true;

    } else if (strcmp(wifi_function, "direct") == 0 && !has_signal) {

        signal = 100.0;
        has_signal = true;
    }

    entry->link = link;
    entry->has_signal = has_signal;
    entry->signal_percent = signal;
    entry->iw_denied = iw_denied;
    entry->valid = true;

    snprintf(entry->wifi_function, sizeof(entry->wifi_function), "%s", wifi_function);

    long long at_ms = net_now_ms();

    entry->updated_ms = (at_ms > 0) ? at_ms : 0;
}

/** 把一条采集结果提交到缓存。整结构拷贝，避免和快照共享指针。 */
static void net_slow_commit(const TmNetWifiCache *entry)
{
    if (entry == NULL || entry->iface[0] == '\0') {
        return;
    }

    pthread_mutex_lock(&g_net_slow_lock);

    TmNetWifiCache *slot = net_slow_find_locked(entry->iface);

    if (slot == NULL && g_net_slow_count < TM_NET_SLOW_MAX) {

        slot = &g_net_slow[g_net_slow_count++];

        memset(slot, 0, sizeof(*slot));

        snprintf(slot->iface, sizeof(slot->iface), "%s", entry->iface);
    }

    if (slot != NULL) {
        *slot = *entry;
    }

    pthread_mutex_unlock(&g_net_slow_lock);
}

/**
 * 从缓存取一份新鲜值。
 *
 * @return true = 拿到 5 秒内的缓存；false = 没采到 / 缓存已过期。
 *         失败时调用方应发 NO_BASELINE，绝不能在本函数里回退去跑 iw。
 */
static bool net_slow_copy(const char *iface, TmNetLink *link,
                          char *wifi_function, int wifi_capacity,
                          bool *has_signal, double *signal, bool *iw_denied)
{
    if (iface == NULL || link == NULL) {
        return false;
    }

    bool found = false;

    long long now = net_now_ms();

    pthread_mutex_lock(&g_net_slow_lock);

    const TmNetWifiCache *slot = net_slow_find_locked(iface);

    if (slot != NULL && slot->valid && slot->updated_ms > 0 && now > 0
        && (now - slot->updated_ms) <= TM_NET_SLOW_STALE_MS) {

        *link = slot->link;

        if (wifi_function != NULL && wifi_capacity > 0) {
            snprintf(wifi_function, (size_t) wifi_capacity, "%s", slot->wifi_function);
        }

        if (has_signal != NULL) {
            *has_signal = slot->has_signal;
        }

        if (signal != NULL) {
            *signal = slot->signal_percent;
        }

        if (iw_denied != NULL) {
            *iw_denied = slot->iw_denied;
        }

        found = true;
    }

    pthread_mutex_unlock(&g_net_slow_lock);

    return found;
}

/* ============================================================
 * 无线信号强度的独立缓存
 *
 * 信号强度受人体遮挡、距离、握持方式影响，变化比 SSID / 连接类型快得多；
 * 内置 nl80211 已经把查询压到亚毫秒级，但仍然只在后台线程里跑，不能塞回
 * 设备快照的请求路径。这里给它单独一条更高频的采样线程和一份独立缓存：
 *   - 快照仍然只读缓存，不现场查询；
 *   - SSID / link_type 等慢字段继续走原来的 1 秒慢缓存；
 *   - 两套缓存互不阻塞，信号格可以比 SSID 先更新。
 * ============================================================ */

typedef struct {
    char iface[TM_NET_IFACE_MAX];
    bool has_signal;
    double signal_percent;
    bool iw_denied;
    bool valid;
    long long updated_ms;
} TmNetSignalCache;

static TmNetSignalCache g_net_signal[TM_NET_SIGNAL_MAX];

static int g_net_signal_count = 0;

static pthread_mutex_t g_net_signal_lock = PTHREAD_MUTEX_INITIALIZER;

/** 信号采样线程是否已启动（只由启动函数读写，不进快照路径）。 */
static bool g_net_signal_thread_on = false;

/** 找已有的信号缓存槽（不新建）。调用方必须持锁。 */
static TmNetSignalCache *net_signal_find_locked(const char *iface)
{
    if (iface == NULL || iface[0] == '\0') {
        return NULL;
    }

    for (int i = 0; i < g_net_signal_count; i++) {

        if (strcmp(g_net_signal[i].iface, iface) == 0) {
            return &g_net_signal[i];
        }
    }

    return NULL;
}

/** 把一条信号采集结果提交到独立缓存。 */
static void net_signal_commit(const TmNetSignalCache *entry)
{
    if (entry == NULL || entry->iface[0] == '\0') {
        return;
    }

    pthread_mutex_lock(&g_net_signal_lock);

    TmNetSignalCache *slot = net_signal_find_locked(entry->iface);

    if (slot == NULL && g_net_signal_count < TM_NET_SIGNAL_MAX) {

        slot = &g_net_signal[g_net_signal_count++];

        memset(slot, 0, sizeof(*slot));

        snprintf(slot->iface, sizeof(slot->iface), "%s", entry->iface);
    }

    if (slot != NULL) {
        *slot = *entry;
    }

    pthread_mutex_unlock(&g_net_signal_lock);
}

/**
 * 从独立信号缓存取一份新鲜值。
 *
 * @return true = 拿到 2 秒内的缓存；false = 没采到 / 已过期。
 *         失败时调用方应回退慢缓存，不能在这里现场跑 iw。
 */
static bool net_signal_copy(const char *iface, bool *has_signal,
                            double *signal, bool *iw_denied)
{
    if (iface == NULL) {
        return false;
    }

    bool found = false;

    long long now = net_now_ms();

    pthread_mutex_lock(&g_net_signal_lock);

    const TmNetSignalCache *slot = net_signal_find_locked(iface);

    if (slot != NULL && slot->valid && slot->updated_ms > 0 && now > 0
        && (now - slot->updated_ms) <= TM_NET_SIGNAL_STALE_MS) {

        if (has_signal != NULL) {
            *has_signal = slot->has_signal;
        }

        if (signal != NULL) {
            *signal = slot->signal_percent;
        }

        if (iw_denied != NULL) {
            *iw_denied = slot->iw_denied;
        }

        found = true;
    }

    pthread_mutex_unlock(&g_net_signal_lock);

    return found;
}

/**
 * 只采一个接口的信号强度。
 *
 * 与慢字段采集共用 net_signal_percent 的口径；热点 / 直连自身没有 STA 链路
 * 信号时仍按满格处理。wifi_function 来自慢缓存，拿不到就按未知处理。
 */
static void net_collect_wifi_signal(const char *iface, const char *wifi_function,
                                    TmNetSignalCache *entry)
{
    if (iface == NULL || entry == NULL) {
        return;
    }

    memset(entry, 0, sizeof(*entry));

    snprintf(entry->iface, sizeof(entry->iface), "%s", iface);

    TmNetLink link;

    memset(&link, 0, sizeof(link));

    bool iw_denied = net_read_iw_link(iface, &link);

    double signal = 0.0;

    bool has_signal = false;

    if (link.has_signal) {

        has_signal = net_signal_percent(iface, &link, &signal);

    } else {

        // 普通 STA 上 iw 常常因权限拿不到 signal；wlan0 再试一次 Android 的
        // wifi status，它同样给 RSSI，但不依赖 iw 的 netlink 权限。
        if (strcmp(iface, "wlan0") == 0) {

            TmNetLink status_link;

            memset(&status_link, 0, sizeof(status_link));

            if (net_read_android_wifi_status(iface, &status_link)
                && status_link.has_signal) {

                link.has_signal = true;
                link.signal_dbm = status_link.signal_dbm;

                has_signal = net_signal_percent(iface, &link, &signal);
            }
        }

        // 最后才退回 /proc/net/wireless；读不到就老实报无信号。
        if (!has_signal) {
            has_signal = net_signal_percent(iface, NULL, &signal);
        }
    }

    if (wifi_function != NULL && strcmp(wifi_function, "hotspot") == 0) {

        signal = 100.0;
        has_signal = true;

    } else if (wifi_function != NULL && strcmp(wifi_function, "direct") == 0
               && !has_signal) {

        signal = 100.0;
        has_signal = true;
    }

    entry->has_signal = has_signal;
    entry->signal_percent = signal;
    entry->iw_denied = iw_denied;
    entry->valid = true;

    long long at_ms = net_now_ms();

    entry->updated_ms = (at_ms > 0) ? at_ms : 0;
}

/** 信号采样线程：每 250 ms 重新枚举 WLAN 接口，只刷信号缓存。 */
static void *net_signal_sample_thread(void *arg)
{
    (void) arg;

    long long next_ms = net_now_ms();

    while (true) {

        TmDeviceRef refs[TM_NET_SCAN_MAX];

        int count = enumerate_network_devices(refs, TM_NET_SCAN_MAX);

        for (int i = 0; i < count; i++) {

            const char *role = net_role_of(refs[i].path, refs[i].name);

            if (strcmp(role, TM_NET_ROLE_WIFI) != 0) {
                continue;
            }

            // wifi_function 只用于热点 / 直连的满格口径，从慢缓存顺手取一份；
            // 取不到也不影响普通 STA 的信号采集。
            TmNetLink slow_link;

            memset(&slow_link, 0, sizeof(slow_link));

            char wifi_function[24];

            wifi_function[0] = '\0';

            bool slow_has_signal = false;

            double slow_signal = 0.0;

            bool slow_denied = false;

            net_slow_copy(refs[i].name, &slow_link,
                          wifi_function, (int) sizeof(wifi_function),
                          &slow_has_signal, &slow_signal, &slow_denied);

            TmNetSignalCache entry;

            net_collect_wifi_signal(refs[i].name, wifi_function, &entry);

            net_signal_commit(&entry);
        }

        // 按开始时刻对齐 250 ms 周期：单接口 nl80211 往返通常 < 1 ms，
        // 但仍可能存在内核慢路径 / 多接口串行；这里只补到下一拍，不把采集耗时叠加进去。
        long long now = net_now_ms();

        if (next_ms > 0 && now > 0) {

            next_ms += TM_NET_SIGNAL_TICK_MS;

            if (next_ms > now) {
                usleep((useconds_t) (next_ms - now) * 1000);
            } else {
                // 本轮已经超时：不再补睡，下一轮从当前时刻重新对齐，避免越拖越远。
                next_ms = now;
            }
        } else {
            usleep(TM_NET_SIGNAL_TICK_MS * 1000);
        }
    }

    return NULL;
}

/**
 * 启动无线信号强度采样线程。由 main 在慢字段线程之后调用。
 * 起不来时保持 thread_on=false，快照会回退慢缓存里的信号值。
 */
void network_signal_sampler_start(void)
{
    if (g_net_signal_thread_on) {
        return;
    }

    pthread_mutex_lock(&g_net_signal_lock);

    g_net_signal_thread_on = true;

    pthread_mutex_unlock(&g_net_signal_lock);

    pthread_t thread;

    if (pthread_create(&thread, NULL, net_signal_sample_thread, NULL) != 0) {

        pthread_mutex_lock(&g_net_signal_lock);

        g_net_signal_thread_on = false;

        pthread_mutex_unlock(&g_net_signal_lock);

        return;
    }

    pthread_detach(thread);
}


/** 后台线程：每轮重新枚举，WLAN 全部采一遍；热插拔靠每轮重扫自然跟上。 */
static void *net_slow_sample_thread(void *arg)
{
    (void) arg;

    while (true) {

        TmDeviceRef refs[TM_NET_SCAN_MAX];

        int count = enumerate_network_devices(refs, TM_NET_SCAN_MAX);

        for (int i = 0; i < count; i++) {

            const char *role = net_role_of(refs[i].path, refs[i].name);

            if (strcmp(role, TM_NET_ROLE_WIFI) != 0) {
                continue;
            }

            TmNetWifiCache entry;

            // 采集在锁外，popen 再慢也只拖住本线程，不拖快照请求。
            net_collect_wifi_slow(refs[i].name, &entry);

            net_slow_commit(&entry);
        }

        pthread_mutex_lock(&g_net_slow_lock);

        g_net_slow_ready = true;

        pthread_cond_broadcast(&g_net_slow_ready_cond);

        pthread_mutex_unlock(&g_net_slow_lock);

        usleep(TM_NET_SLOW_TICK_MS * 1000);
    }

    return NULL;
}

/**
 * 启动无线慢字段采样线程。必须在第一个设备快照请求之前调用。
 * 起不来时保持 thread_on=false，快照会走 NO_BASELINE，不会现场跑 iw。
 */
void network_sampler_start(void)
{
    if (g_net_slow_thread_on) {
        return;
    }

    pthread_mutex_lock(&g_net_slow_lock);

    g_net_slow_thread_on = true;

    pthread_mutex_unlock(&g_net_slow_lock);

    pthread_t thread;

    if (pthread_create(&thread, NULL, net_slow_sample_thread, NULL) != 0) {

        pthread_mutex_lock(&g_net_slow_lock);

        g_net_slow_thread_on = false;

        g_net_slow_ready = true;

        pthread_cond_broadcast(&g_net_slow_ready_cond);

        pthread_mutex_unlock(&g_net_slow_lock);

        return;
    }

    pthread_detach(thread);
}

/**
 * 等第一轮轮询完成，最多等 timeout_ms。
 *
 * 只在 main 发 READY 之前调用一次，用来避免第一屏网络字段全空；
 * 运行中的设备快照永远不调用它。
 */
void network_sampler_wait_ready(int timeout_ms)
{
    if (timeout_ms < 0) {
        timeout_ms = 0;
    }

    struct timespec deadline;

    if (clock_gettime(CLOCK_REALTIME, &deadline) != 0) {
        return;
    }

    deadline.tv_sec += timeout_ms / 1000;
    deadline.tv_nsec += (long) (timeout_ms % 1000) * 1000000L;

    if (deadline.tv_nsec >= 1000000000L) {
        deadline.tv_sec += 1;
        deadline.tv_nsec -= 1000000000L;
    }

    pthread_mutex_lock(&g_net_slow_lock);

    if (!g_net_slow_thread_on) {

        pthread_mutex_unlock(&g_net_slow_lock);

        return;
    }

    while (!g_net_slow_ready) {

        if (pthread_cond_timedwait(&g_net_slow_ready_cond, &g_net_slow_lock,
                                   &deadline) != 0) {
            break;
        }
    }

    pthread_mutex_unlock(&g_net_slow_lock);
}


/**
 * 把缓存里的 WLAN 字段写到一台设备。
 *
 * 基础快照与详情快照共用同一份缓存和同一套状态判断；detail=true 时额外
 * 发 freq_mhz / link_speed_mbps。这里没有任何 popen。
 */
static void net_emit_wifi_fields(TmOutDevice *device, const char *iface, bool detail)
{
    TmNetLink link;

    memset(&link, 0, sizeof(link));

    char wifi_function[24];

    wifi_function[0] = '\0';

    bool has_signal = false;

    double signal = 0.0;

    bool iw_denied = false;

    bool cached = net_slow_copy(iface, &link, wifi_function,
                                (int) sizeof(wifi_function),
                                &has_signal, &signal, &iw_denied);

    // 信号强度优先读独立高频缓存；它比慢字段新，且不会把 iw 拉回请求线程。
    // 高频缓存暂时没值时，才用慢缓存里同一轮采到的信号兜底。
    bool fast_signal = net_signal_copy(iface, &has_signal, &signal, &iw_denied);

    if (!cached) {

        // 慢字段缓存还没起来 / 已过期：SSID 与连接类型只发状态；
        // 信号强度仍可独立工作，不跟慢字段一起被判死刑。
        device_put_value(device, "ssid",
                         query_value_none(TM_QUERY_NO_BASELINE));

        device_put_value(device, "link_type",
                         query_value_none(TM_QUERY_NO_BASELINE));

        if (fast_signal) {

            if (has_signal) {
                device_put_value(device, "signal_percent",
                                 query_value_float(true, signal, 0,
                                                   TM_QUERY_UNSUPPORTED));
            } else {
                device_put_value(device, "signal_percent",
                                 query_value_none(iw_denied
                                                  ? TM_QUERY_ACCESS_DENIED
                                                  : TM_QUERY_NO_BASELINE));
            }
        } else {
            device_put_value(device, "signal_percent",
                             query_value_none(TM_QUERY_NO_BASELINE));
        }

        return;
    }

    if (wifi_function[0] != '\0') {
        device_put(device, "wifi_function", wifi_function);
    }

    if (link.ssid[0] != '\0') {
        device_put(device, "ssid", link.ssid);
    } else {
        device_put_value(device, "ssid",
                         query_value_none(iw_denied
                                          ? TM_QUERY_ACCESS_DENIED
                                          : TM_QUERY_NO_BASELINE));
    }

    if (link.link_standard[0] != '\0') {
        device_put(device, "link_type", link.link_standard);
    } else {
        device_put_value(device, "link_type",
                         query_value_none(iw_denied
                                          ? TM_QUERY_ACCESS_DENIED
                                          : TM_QUERY_NO_BASELINE));
    }

    if (has_signal) {
        device_put_value(device, "signal_percent",
                         query_value_float(true, signal, 0, TM_QUERY_UNSUPPORTED));
    } else {
        device_put_value(device, "signal_percent",
                         query_value_none(iw_denied
                                          ? TM_QUERY_ACCESS_DENIED
                                          : TM_QUERY_NO_BASELINE));
    }

    if (detail) {

        if (link.freq_mhz[0] != '\0') {
            device_put(device, "freq_mhz", link.freq_mhz);
        }

        if (link.has_link_speed) {
            device_put_int(device, "link_speed_mbps",
                           (long long) (link.link_speed_mbps + 0.5),
                           TM_FIELD_STATUS_UNSUPPORTED);
        }
    }
}


/** IPv6 地址是不是只在本链路有效（链路本地 fe80::/10 与回环 ::1）：这类不算"能用"。 */
static bool net_ipv6_is_local_only(const struct in6_addr *address)
{
    if (address == NULL) {
        return false;
    }

    // 回环 ::1 —— 前 15 个字节全 0，最后一个字节是 1
    bool loopback = true;

    for (int i = 0; i < 15; i++) {

        if (address->s6_addr[i] != 0) {
            loopback = false;
            break;
        }
    }

    if (loopback) {
        return address->s6_addr[15] == 1;
    }

    // 链路本地 fe80::/10：首字节 0xfe，次字节高两位置 10
    return address->s6_addr[0] == 0xfe && (address->s6_addr[1] & 0xc0) == 0x80;
}


/**
 * 接口的 IPv4 / IPv6 各取一个（getifaddrs 不需要 root，比跑 ip 命令稳）。
 * IPv6 优先取全局地址，没有全局地址才退回 fe80:: 链路本地。
 *
 * 顺便回答"这条链路有没有真正在用的地址"，作为事实往上报：
 * IPv4 拿到就算有；IPv6 要看是不是链路本地 —— 手机的 rmnet 接口只要 up 就会分到
 * fe80::，那只能说明"接口起来了"，不代表在传数据。
 * 返回值三态：0 = 没有、1 = 有、-1 = getifaddrs 读失败（读失败不能当成"没有"）。
 */
static int net_read_addresses(const char *iface, char *ipv4, int ipv4_capacity,
                              char *ipv6, int ipv6_capacity)
{
    ipv4[0] = '\0';
    ipv6[0] = '\0';

    struct ifaddrs *list = NULL;

    if (getifaddrs(&list) != 0) {
        return -1;
    }

    int has_data_address = 0;

    // 同一块网卡常同时挂 fe80:: 链路本地地址和一条全局 IPv6，getifaddrs 的顺序不保证。
    // 这个选择规则对 Wi‑Fi / 蜂窝 / tun 全部一致：全局地址优先，没有才显示链路本地。
    // 不再只给联发科 ccmni 特判，避免异厂 rmnet 等接口出现
    // "has_data_address=1 却只显示 fe80::" 的自相矛盾一行。
    char ipv6_global[96];
    char ipv6_linklocal[96];

    ipv6_global[0] = '\0';
    ipv6_linklocal[0] = '\0';

    for (struct ifaddrs *item = list; item != NULL; item = item->ifa_next) {

        if (item->ifa_addr == NULL || item->ifa_name == NULL) {
            continue;
        }

        if (strcmp(item->ifa_name, iface) != 0) {
            continue;
        }

        if (item->ifa_addr->sa_family == AF_INET) {

            has_data_address = 1;

            if (ipv4[0] == '\0') {

                inet_ntop(AF_INET, &((struct sockaddr_in *) item->ifa_addr)->sin_addr,
                          ipv4, (size_t) ipv4_capacity);
            }

        } else if (item->ifa_addr->sa_family == AF_INET6) {

            struct sockaddr_in6 *address6 = (struct sockaddr_in6 *) item->ifa_addr;

            bool local_only = net_ipv6_is_local_only(&address6->sin6_addr);

            if (!local_only) {
                has_data_address = 1;
            }

            char *target = local_only ? ipv6_linklocal : ipv6_global;

            if (target[0] == '\0') {
                inet_ntop(AF_INET6, &address6->sin6_addr, target, 96);
            }
        }
    }

    freeifaddrs(list);

    if (ipv6_global[0] != '\0') {
        snprintf(ipv6, (size_t) ipv6_capacity, "%s", ipv6_global);
    } else if (ipv6_linklocal[0] != '\0') {
        snprintf(ipv6, (size_t) ipv6_capacity, "%s", ipv6_linklocal);
    }

    return has_data_address;
}


/** 按接口名找（或占）一格采样槽。 */
static TmNetSample *net_sample_slot(const char *iface)
{
    static int next = 0;

    for (int i = 0; i < TM_NET_SAMPLE_MAX; i++) {

        if (g_net_prev[i].valid && strcmp(g_net_prev[i].iface, iface) == 0) {
            return &g_net_prev[i];
        }
    }

    TmNetSample *slot = &g_net_prev[next % TM_NET_SAMPLE_MAX];

    next++;

    memset(slot, 0, sizeof(*slot));

    snprintf(slot->iface, sizeof(slot->iface), "%s", iface);

    return slot;
}


/**
 * 读一个网卡累计计数，并把“为什么没读到”单独带出来。
 *
 * `statistics/rx_bytes` 这类文件在普通应用身份下经常被 SELinux 拒掉；
 * 这与“首帧还没有基准”是两回事：前者提权后就能读，后者再采一帧就有。
 */
static bool net_read_counter(const char *path, double *out, const char **missing)
{
    *missing = NULL;

    FILE *file = fopen(path, "r");

    if (file == NULL) {

        if (errno == EACCES || errno == EPERM) {
            *missing = TM_FIELD_STATUS_ACCESS_DENIED;
        } else if (errno == ENOENT || errno == ENOTDIR || errno == ENODEV) {
            *missing = TM_FIELD_STATUS_UNSUPPORTED;
        } else {
            *missing = TM_FIELD_STATUS_READ_FAILED;
        }

        return false;
    }

    double value = 0.0;

    int matched = fscanf(file, "%lf", &value);

    bool bad = (matched != 1 || value < 0.0);

    fclose(file);

    if (bad) {
        *missing = TM_FIELD_STATUS_READ_FAILED;
        return false;
    }

    *out = value;

    return true;
}

/**
 * 从 /proc/net/dev 读一个接口的累计计数。
 *
 * 厂商 ROM（实测 MTK HyperOS / SELinux enforcing）常常把
 * /sys/class/net/<if>/statistics 下的节点锁成 shell 也不可读，但 /proc/net/dev
 * 是所有 uid 都能看的同一份内核计数器，而且 ccmni* / rmnet* 这类
 * 蜂窝接口也在里面。这里只作为 sysfs 读不到时的兜底来源。
 *
 * 行格式：iface: rx_bytes rx_packets rx_errs rx_drop rx_fifo rx_frame
 *               rx_compressed rx_multicast tx_bytes tx_packets ...
 */
static bool net_read_proc_dev_counters(const char *iface,
                                       double *rx_bytes, double *rx_packets,
                                       double *tx_bytes, double *tx_packets)
{
    if (iface == NULL || iface[0] == '\0') {
        return false;
    }

    FILE *file = fopen("/proc/net/dev", "r");

    if (file == NULL) {
        return false;
    }

    size_t length = strlen(iface);

    bool found = false;

    char line[512];

    while (fgets(line, (int) sizeof(line), file) != NULL) {

        char *colon = strchr(line, ':');

        if (colon == NULL) {
            continue;
        }

        char *name = line;

        while (*name == ' ' || *name == '\t') {
            name++;
        }

        if ((size_t) (colon - name) != length || strncmp(name, iface, length) != 0) {
            continue;
        }

        double r_bytes = 0.0, r_packets = 0.0, t_bytes = 0.0, t_packets = 0.0;

        int got = sscanf(colon + 1,
                         "%lf %lf %*s %*s %*s %*s %*s %*s %lf %lf",
                         &r_bytes, &r_packets, &t_bytes, &t_packets);

        if (got == 4 && r_bytes >= 0.0 && r_packets >= 0.0
            && t_bytes >= 0.0 && t_packets >= 0.0) {

            *rx_bytes = r_bytes;
            *rx_packets = r_packets;
            *tx_bytes = t_bytes;
            *tx_packets = t_packets;
            found = true;
        }

        break;
    }

    fclose(file);

    return found;
}


/**
 * 单路计数器的基线与速率：rx_bytes / tx_bytes / rx_packets / tx_packets
 * 四路各自独立记账。
 *
 * 只在本路本轮确实读到（present）时更新该路基准。首次可读、计数倒退
 * （接口重建）或两次采样贴得太近，都只重记这一路的基准并把本轮间隔标成
 * NO_BASELINE；其它路已经算好的速率不受影响。本轮没读到就原样返回：
 * 缺失状态由调用方预先继承，旧基线保留，下次恢复时按真实时间差取平均。
 */
static void net_rate_update(bool present, double total, long long now,
                            unsigned long long *baseline, long long *baseline_at,
                            bool *baseline_valid, double *rate, double *interval,
                            const char **interval_status)
{
    if (!present) {
        return;
    }

    bool had = *baseline_valid && *baseline_at > 0 && now > *baseline_at;

    bool regressed = had && total < (double) *baseline;

    if (had && !regressed) {

        double seconds = (double) (now - *baseline_at) / 1000.0;

        if (seconds > 0.05) {

            double delta = total - (double) *baseline;

            // 包计数只要增量，不产出速率：rate 传 NULL 时跳过除法结果。
            if (rate != NULL) {
                *rate = delta / seconds;
            }
            *interval = delta;
            *interval_status = NULL;

            *baseline = (unsigned long long) total;
            *baseline_at = now;
            *baseline_valid = true;

            return;
        }
    }

    // 首次可读 / 计数倒退 / 两次采样贴得太近：只重记这一路的基准。
    *interval_status = TM_FIELD_STATUS_NO_BASELINE;
    *baseline = (unsigned long long) total;
    *baseline_at = now;
    *baseline_valid = true;
}


/**
 * 一轮网卡计数读取：累计值 + 本轮间隔增量 + 字节速率。
 *
 * `*_status` 是累计值的“为什么没读到”；`*_interval_status` 额外区分
 * “读到了但首帧没有基准”。两者分开，页面才能把累计值写 0、把间隔写 "-"。
 */
typedef struct {
    bool has_rx_bytes;
    bool has_tx_bytes;
    bool has_rx_packets;
    bool has_tx_packets;

    double rx_bytes_total;
    double tx_bytes_total;
    double rx_packets_total;
    double tx_packets_total;

    double rx_bytes_interval;
    double tx_bytes_interval;
    double rx_packets_interval;
    double tx_packets_interval;

    double rx_rate;
    double tx_rate;

    const char *rx_bytes_status;
    const char *tx_bytes_status;
    const char *rx_packets_status;
    const char *tx_packets_status;

    const char *rx_bytes_interval_status;
    const char *tx_bytes_interval_status;
    const char *rx_packets_interval_status;
    const char *tx_packets_interval_status;
} TmNetReading;


/**
 * 收发速率与计数器增量：读四路统计，与上一轮相除 / 相减。
 *
 * 与磁盘的 measure_disk_io 同一个口径：
 *   - 某一路首帧没有基准 → 该路间隔增量与字节速率保持“无基准”，累计值照常给；
 *   - 某一路计数器倒退（接口重建）→ 只作废该路并重记基准，其它路不受影响；
 *   - 计数器打不开（权限 / 节点消失）→ 保留具体状态，不能一律当“缺基准”。
 * 两次请求的间隔就是窗口（UI 更新档位 0.5 / 1 / 4 秒），窗口抖动不影响速率本身。
 */
static void net_measure_rate(const char *iface_path, const char *iface,
                             TmNetReading *out)
{
    memset(out, 0, sizeof(*out));

    out->rx_rate = -1.0;
    out->tx_rate = -1.0;

    char path[TM_PATH_MAX];

    snprintf(path, sizeof(path), "%s/statistics/rx_bytes", iface_path);

    out->has_rx_bytes = net_read_counter(path, &out->rx_bytes_total,
                                         &out->rx_bytes_status);

    snprintf(path, sizeof(path), "%s/statistics/tx_bytes", iface_path);

    out->has_tx_bytes = net_read_counter(path, &out->tx_bytes_total,
                                         &out->tx_bytes_status);

    snprintf(path, sizeof(path), "%s/statistics/rx_packets", iface_path);

    out->has_rx_packets = net_read_counter(path, &out->rx_packets_total,
                                           &out->rx_packets_status);

    snprintf(path, sizeof(path), "%s/statistics/tx_packets", iface_path);

    out->has_tx_packets = net_read_counter(path, &out->tx_packets_total,
                                           &out->tx_packets_status);

    // sysfs 被 SELinux 拒绝时的兜底：/proc/net/dev 给的是同一组内核计数，
    // 读到了就把该路的状态从 ACCESS_DENIED 清成正常。
    if (!out->has_rx_bytes || !out->has_tx_bytes
        || !out->has_rx_packets || !out->has_tx_packets) {

        double rx_b = 0.0, rx_p = 0.0, tx_b = 0.0, tx_p = 0.0;

        if (net_read_proc_dev_counters(iface, &rx_b, &rx_p, &tx_b, &tx_p)) {

            if (!out->has_rx_bytes) {
                out->has_rx_bytes = true;
                out->rx_bytes_total = rx_b;
                out->rx_bytes_status = NULL;
            }

            if (!out->has_tx_bytes) {
                out->has_tx_bytes = true;
                out->tx_bytes_total = tx_b;
                out->tx_bytes_status = NULL;
            }

            if (!out->has_rx_packets) {
                out->has_rx_packets = true;
                out->rx_packets_total = rx_p;
                out->rx_packets_status = NULL;
            }

            if (!out->has_tx_packets) {
                out->has_tx_packets = true;
                out->tx_packets_total = tx_p;
                out->tx_packets_status = NULL;
            }
        }
    }

    // 间隔增量先继承各路的“没读到”状态；首帧再改成 NO_BASELINE。
    out->rx_bytes_interval_status = out->rx_bytes_status;
    out->tx_bytes_interval_status = out->tx_bytes_status;
    out->rx_packets_interval_status = out->rx_packets_status;
    out->tx_packets_interval_status = out->tx_packets_status;

    if (!out->has_rx_bytes && !out->has_tx_bytes
        && !out->has_rx_packets && !out->has_tx_packets) {
        return;
    }

    long long now = net_now_ms();

    TmNetSample *slot = net_sample_slot(iface);

    // 四路各自和自己的上一帧比：某一路第一次可读不会把静态零值当成基准，
    // 某一路读失败也不会连累其它已经可算的通道。
    net_rate_update(out->has_rx_bytes, out->rx_bytes_total, now,
                    &slot->rx_bytes, &slot->rx_bytes_at_ms, &slot->rx_bytes_valid,
                    &out->rx_rate, &out->rx_bytes_interval, &out->rx_bytes_interval_status);

    net_rate_update(out->has_tx_bytes, out->tx_bytes_total, now,
                    &slot->tx_bytes, &slot->tx_bytes_at_ms, &slot->tx_bytes_valid,
                    &out->tx_rate, &out->tx_bytes_interval, &out->tx_bytes_interval_status);

    net_rate_update(out->has_rx_packets, out->rx_packets_total, now,
                    &slot->rx_packets, &slot->rx_packets_at_ms, &slot->rx_packets_valid,
                    NULL, &out->rx_packets_interval, &out->rx_packets_interval_status);

    net_rate_update(out->has_tx_packets, out->tx_packets_total, now,
                    &slot->tx_packets, &slot->tx_packets_at_ms, &slot->tx_packets_valid,
                    NULL, &out->tx_packets_interval, &out->tx_packets_interval_status);

    slot->at_ms = now;
    slot->valid = true;
}

/**
 * 读单个 sysfs 短文本（operstate 这类），失败时把 errno 折成字段状态。
 */
static bool net_read_sysfs_text(const char *path, char *out, int capacity,
                                const char **status)
{
    *status = NULL;
    out[0] = '\0';

    FILE *file = fopen(path, "r");

    if (file == NULL) {

        if (errno == EACCES || errno == EPERM) {
            *status = TM_FIELD_STATUS_ACCESS_DENIED;
        } else if (errno == ENOENT || errno == ENOTDIR || errno == ENODEV) {
            *status = TM_FIELD_STATUS_UNSUPPORTED;
        } else {
            *status = TM_FIELD_STATUS_READ_FAILED;
        }

        return false;
    }

    int index = 0;
    int ch = 0;

    while ((ch = fgetc(file)) != EOF && ch != '\n' && ch != '\r' && index < capacity - 1) {
        out[index++] = (char) ch;
    }

    fclose(file);

    out[index] = '\0';

    while (index > 0 && (out[index - 1] == ' ' || out[index - 1] == '\t')) {
        out[--index] = '\0';
    }

    char *head = out;

    while (*head == ' ' || *head == '\t') {
        head++;
    }

    if (head != out) {
        memmove(out, head, strlen(head) + 1);
    }

    if (out[0] == '\0') {
        *status = TM_FIELD_STATUS_READ_FAILED;
        return false;
    }

    return true;
}


/**
 * 读 `/sys/class/net/<if>/speed`（Mbps）。
 *
 * speed 文件在无线网卡上常常返回 -1 / EINVAL（驱动没有实现），
 * 这不是“没权限”，按 UNSUPPORTED 处理；无线如果有 nl80211 station 的
 * tx/rx bitrate，调用方会优先用那一份，不会落到这里。
 */
static bool net_read_speed_file(const char *path, double *out, const char **status)
{
    *status = NULL;
    *out = -1.0;

    FILE *file = fopen(path, "r");

    if (file == NULL) {

        if (errno == EACCES || errno == EPERM) {
            *status = TM_FIELD_STATUS_ACCESS_DENIED;
        } else if (errno == ENOENT || errno == ENOTDIR || errno == ENODEV
                   || errno == EINVAL) {
            *status = TM_FIELD_STATUS_UNSUPPORTED;
        } else {
            *status = TM_FIELD_STATUS_READ_FAILED;
        }

        return false;
    }

    double value = 0.0;

    int matched = fscanf(file, "%lf", &value);

    fclose(file);

    if (matched != 1 || value <= 0.0) {
        *status = TM_FIELD_STATUS_UNSUPPORTED;
        return false;
    }

    *out = value;

    return true;
}


/**
 * 拼一帧里的网卡设备：每块一块，带类型、型号、SSID、地址、信号、速率与详情计数。
 *
 * 字段清单（键名与客户端 buildNetworkSnapshot 一一对应）：
 *   node           接口名（wlan0 / eth0 / rmnet_data0 …）
 *   role           WIFI / CELLULAR / BLUETOOTH / VPN / ETHERNET
 *                  （br* 网桥、USB 网络等也报 ETHERNET）
 *   name           网卡型号；型号读不到就按厂商规则退到厂商名，最后才用接口名
 *   wifi_function  station / hotspot / direct / aware（仅 WIFI）
 *   ssid           无线 SSID（STA 连上 / AP 开启时才有）
 *   link_type      无线代际（802.11ax / 802.11ac …，同上）
 *   ipv4 / ipv6    地址各取第一个
 *   has_data_address 这条链路有没有"真在用"的地址（0/1；非链路本地才算，手机网络用它在
 *                  上层筛掉一堆只有 fe80:: 的 rmnet 空壳；读失败就不发这一格）
 *   signal_percent 信号强度百分比（STA 没连上不发；热点 / 直连至少 100）
 *   freq_mhz       当前频段（没连上不发）
 *   receive_bytes_per_sec / send_bytes_per_sec  收发速率（首帧 NO_BASELINE）
 *   link_speed_mbps 协商速率（WLAN 取 nl80211 station bitrate，其它读 sysfs speed）
 *   oper_state     up / down / dormant / unknown（sysfs operstate）
 *   rx_bytes_total / tx_bytes_total      累计字节
 *   rx_bytes_interval / tx_bytes_interval 距上一帧的字节增量
 *   rx_packets_total / tx_packets_total  累计包
 *   rx_packets_interval / tx_packets_interval 距上一帧的包增量
 *
 * 详情表专用字段（oper_state / link_speed_mbps / 上述 total / interval 计数）
 * 只在有非零真值时发键；0、没基准、读失败不写，客户端详情页缺值按 0 展示。
 */
int build_network_devices(TmOutDevice *out, int capacity,
                                 const TmDeviceRef *devices, int count)
{
    if (out == NULL || devices == NULL || capacity <= 0 || count <= 0) {
        return 0;
    }

    int limit = count;

    if (limit > capacity) {
        limit = capacity;
    }

    for (int i = 0; i < limit; i++) {

        device_begin(&out[i], devices[i].id, TM_DEV_TYPE_NETWORK);

        // 与 D 行 id 的 networkN 后缀一致；同类多实例时上层可直接拿序号
        device_put_int(&out[i], "network_id", i, TM_FIELD_STATUS_UNSUPPORTED);

        const char *role = net_role_of(devices[i].path, devices[i].name);

        device_put(&out[i], "role", role);

        // 上层做身份 / 曲线键用 node（以前的 iface），显示才用 name。
        device_put(&out[i], "node", devices[i].name);

        // 厂商：能确认就写（Qualcomm / MediaTek / Broadcom / Realtek / Intel），
        // 认不出来就不发；UI 不用它也能工作，但后续规则可以据此收窄。
        char vendor[32];

        vendor[0] = '\0';

        net_vendor_of(devices[i].path, devices[i].name, vendor, (int) sizeof(vendor));

        if (vendor[0] != '\0') {
            device_put(&out[i], "vendor", vendor);
        }

        // name：这一版只给 WIFI 做规范化；以太网 / 基站 / 蓝牙 PAN 仍按
        // "device/model 有就写，没有就用兜底名"处理。
        char display_name[96];

        display_name[0] = '\0';

        if (strcmp(role, TM_NET_ROLE_WIFI) == 0) {

            // 已确认厂商的无线：优先精确型号，认不出型号再退到厂商名，
            // 最后才用接口名。高通内部再分 WCN > ICNSS > 厂商三级。
            if (strcmp(vendor, "Qualcomm") == 0) {

                net_wifi_display_name(devices[i].path, devices[i].name,
                                      display_name, (int) sizeof(display_name));

            } else if (strcmp(vendor, "MediaTek") == 0) {

                net_wifi_mediatek_display_name(devices[i].path,
                                               display_name, (int) sizeof(display_name));

            } else if (strcmp(vendor, "Broadcom") == 0 || strcmp(vendor, "Realtek") == 0) {

                // 只接受完整原始料号 token（BCM#### / RTL####[后缀]）；
                // 认不出具体型号就只写厂商，不猜系列。
                net_wifi_bcm_rtl_display_name(devices[i].path, vendor,
                                              display_name, (int) sizeof(display_name));

            } else if (vendor[0] != '\0') {

                // Intel 等目前没有可靠料号提取规则，只显示厂商；
                // 将来补型号时仍按“型号 > 厂商”的同一顺序。
                snprintf(display_name, sizeof(display_name), "%s", vendor);

            } else {

                snprintf(display_name, sizeof(display_name), "%s", devices[i].name);
            }

        } else {

            char model[96];

            model[0] = '\0';

            char path[TM_PATH_MAX];

            snprintf(path, sizeof(path), "%s/device/model", devices[i].path);

            if (read_text_file(path, model, (int) sizeof(model)) > 0) {

                // 去掉行尾换行与首尾空白
                int length = (int) strlen(model);

                while (length > 0 && (model[length - 1] == '\n' || model[length - 1] == '\r' ||
                                      model[length - 1] == ' ' || model[length - 1] == '\t')) {
                    model[--length] = '\0';
                }

                char *head = model;

                while (*head == ' ' || *head == '\t') {
                    head++;
                }

                if (head != model) {
                    memmove(model, head, strlen(head) + 1);
                }
            }

            const char *fallback_name = devices[i].name;

            // 蓝牙 PAN 的接口名（bt-pan0 / bnep0）对用户没有意义，硬件型号
            // 也基本读不到；统一用固定的设备名兜底，别把内核节点名当型号。
            if (strcmp(role, TM_NET_ROLE_BLUETOOTH) == 0) {
                fallback_name = TM_NET_BLUETOOTH_DEVICE_NAME;
            }

            snprintf(display_name, sizeof(display_name), "%s",
                     (model[0] != '\0') ? model : fallback_name);
        }

        if (display_name[0] == '\0') {
            snprintf(display_name, sizeof(display_name), "%s", devices[i].name);
        }

        device_put(&out[i], "name", display_name);

        // 地址
        char ipv4[64];
        char ipv6[96];

        int has_data_address = net_read_addresses(devices[i].name, ipv4, (int) sizeof(ipv4),
                                                  ipv6, (int) sizeof(ipv6));

        if (ipv4[0] != '\0') {
            device_put(&out[i], "ipv4", ipv4);
        } else {
            // 地址是“现在还没分到”而不是平台没有：DHCP / 重连后会出现，UI 写 "-"
            device_put_value(&out[i], "ipv4",
                             query_value_none(has_data_address < 0
                                              ? TM_QUERY_READ_FAILED
                                              : TM_QUERY_NO_BASELINE));
        }

        if (ipv6[0] != '\0') {
            device_put(&out[i], "ipv6", ipv6);
        } else {
            device_put_value(&out[i], "ipv6",
                             query_value_none(has_data_address < 0
                                              ? TM_QUERY_READ_FAILED
                                              : TM_QUERY_NO_BASELINE));
        }

        // "这条链路是不是真在用"：手机网络有一大串已 up 的 rmnetXX 只挂着 fe80::，
        // 上层拿这一格筛空壳，别让它们占左栏。读失败（-1）就不发，交给上层按地址推断。
        if (has_data_address >= 0) {

            device_put_value(&out[i], "has_data_address",
                             query_value_int(has_data_address ? 1 : 0, TM_QUERY_UNSUPPORTED));
        }

        // 无线基础字段：SSID / 连接类型 / 信号强度重新放回 typeCode=5。
        // 这三项由 NetworkDevice.c 内部的后台线程轮询并缓存，快照只读缓存；
        // 这里不再直接查 nl80211 / cmd wifi status，避免每一帧都等 I/O。
        // freq / 协商速率继续留在 typeCode=8。
        if (strcmp(role, TM_NET_ROLE_WIFI) == 0) {
            net_emit_wifi_fields(&out[i], devices[i].name, false);
        }

        // 连接状态：operstate 是内核的权威状态（up / down / dormant / unknown），
        // 比“有没有地址”更直接，断网但接口仍在的适配器也能给出真实状态。
        char oper_state[24];
        const char *oper_state_status = NULL;

        char path[TM_PATH_MAX];

        snprintf(path, sizeof(path), "%s/operstate", devices[i].path);

        bool has_oper_state = net_read_sysfs_text(path,
                                                  oper_state,
                                                  (int) sizeof(oper_state),
                                                  &oper_state_status);

        (void) oper_state_status;

        // 详情表字段：读不到就不写这个键。上层按“没拿到 = 0”展示，
        // 不再为缺值发 `!ACCESS_DENIED / !UNSUPPORTED`，避免详情页出现 "-"。
        if (has_oper_state) {
            device_put(&out[i], "oper_state", oper_state);
        }

        // 无线在线判定：不跑 iw，只看 operstate + carrier + 有没有真地址。
        // UI 的注册过滤原来靠 SSID；SSID 现在来自后台缓存，首次启动可能还没就绪，
        // 这里必须给一个便宜且稳定的替代事实，否则 WLAN 会从底部设备条直接消失。
        if (strcmp(role, TM_NET_ROLE_WIFI) == 0) {

            char carrier[8];
            const char *carrier_status = NULL;

            snprintf(path, sizeof(path), "%s/carrier", devices[i].path);

            bool has_carrier = net_read_sysfs_text(path, carrier,
                                                   (int) sizeof(carrier),
                                                   &carrier_status);

            (void) carrier_status;

            bool oper_up = has_oper_state && strcmp(oper_state, "up") == 0;

            bool active = has_data_address == 1 ||
                          (oper_up && has_carrier && strcmp(carrier, "1") == 0);

            device_put_int(&out[i], "active", active ? 1 : 0,
                           TM_FIELD_STATUS_UNSUPPORTED);
        }

        // 链接速度：基础快照只读以太网的 sysfs speed；无线协商速率来自
        // 后台缓存，放到 typeCode=8 里发，避免每帧基础快照多背一列。
        if (strcmp(role, TM_NET_ROLE_WIFI) != 0) {

            double link_speed = -1.0;
            const char *link_speed_status = NULL;

            snprintf(path, sizeof(path), "%s/speed", devices[i].path);

            net_read_speed_file(path, &link_speed, &link_speed_status);

            (void) link_speed_status;

            if (link_speed > 0.0) {
                device_put_int(&out[i], "link_speed_mbps",
                               (long long) (link_speed + 0.5),
                               TM_FIELD_STATUS_UNSUPPORTED);
            }
        }

        // 累计字节 / 包与间隔增量（详情表专用字段）。
        // 规则与 oper_state / link_speed 一致：0、没基准、读失败都不写键。
        // 上层拿不到就当 0 显示；不再为这些格子发 `!NO_BASELINE / !UNSUPPORTED`。
        TmNetReading reading;

        net_measure_rate(devices[i].path, devices[i].name, &reading);

        if (reading.has_rx_bytes && reading.rx_bytes_total > 0) {
            device_put_int(&out[i], "rx_bytes_total",
                           (long long) reading.rx_bytes_total, TM_FIELD_STATUS_UNSUPPORTED);
        }

        if (reading.has_tx_bytes && reading.tx_bytes_total > 0) {
            device_put_int(&out[i], "tx_bytes_total",
                           (long long) reading.tx_bytes_total, TM_FIELD_STATUS_UNSUPPORTED);
        }

        if (reading.has_rx_packets && reading.rx_packets_total > 0) {
            device_put_int(&out[i], "rx_packets_total",
                           (long long) reading.rx_packets_total, TM_FIELD_STATUS_UNSUPPORTED);
        }

        if (reading.has_tx_packets && reading.tx_packets_total > 0) {
            device_put_int(&out[i], "tx_packets_total",
                           (long long) reading.tx_packets_total, TM_FIELD_STATUS_UNSUPPORTED);
        }

        if (reading.has_rx_bytes && reading.rx_bytes_interval_status == NULL
            && reading.rx_bytes_interval > 0) {
            device_put_int(&out[i], "rx_bytes_interval",
                           (long long) reading.rx_bytes_interval, TM_FIELD_STATUS_UNSUPPORTED);
        }

        if (reading.has_tx_bytes && reading.tx_bytes_interval_status == NULL
            && reading.tx_bytes_interval > 0) {
            device_put_int(&out[i], "tx_bytes_interval",
                           (long long) reading.tx_bytes_interval, TM_FIELD_STATUS_UNSUPPORTED);
        }

        if (reading.has_rx_packets && reading.rx_packets_interval_status == NULL
            && reading.rx_packets_interval > 0) {
            device_put_int(&out[i], "rx_packets_interval",
                           (long long) reading.rx_packets_interval, TM_FIELD_STATUS_UNSUPPORTED);
        }

        if (reading.has_tx_packets && reading.tx_packets_interval_status == NULL
            && reading.tx_packets_interval > 0) {
            device_put_int(&out[i], "tx_packets_interval",
                           (long long) reading.tx_packets_interval, TM_FIELD_STATUS_UNSUPPORTED);
        }

        // 收发速率（字节/秒）：沿用原来的字段，详情表仍用它算吞吐量百分比。
        device_put_int(&out[i], "receive_bytes_per_sec",
                       (long long) reading.rx_rate,
                       reading.rx_bytes_interval_status != NULL
                           ? reading.rx_bytes_interval_status
                           : TM_FIELD_STATUS_NO_BASELINE);

        device_put_int(&out[i], "send_bytes_per_sec",
                       (long long) reading.tx_rate,
                       reading.tx_bytes_interval_status != NULL
                           ? reading.tx_bytes_interval_status
                           : TM_FIELD_STATUS_NO_BASELINE);
    }

    return limit;
}


/**
 * 拼一帧网络扩展快照（typeCode=8）。
 *
 * 与 [build_network_devices] 的分工：
 * - 5 只采每帧都要用的实时字段，不再现场查无线；
 * - 8 只采网络页 / 网络详细信息页打开时才需要的慢字段。
 *
 * 字段与 5 的 D 行 id 保持一致（network0 / network1 …），客户端按 node 对齐；
 * 这里不重复发计数器与收发速率，避免把详情页的实时列冻结在“打开那一刻”。
 */
int build_network_detail_devices(TmOutDevice *out, int capacity,
                                        const TmDeviceRef *devices, int count)
{
    if (out == NULL || devices == NULL || capacity <= 0 || count <= 0) {
        return 0;
    }

    int limit = count;

    if (limit > capacity) {
        limit = capacity;
    }

    for (int i = 0; i < limit; i++) {

        device_begin(&out[i], devices[i].id, TM_DEV_TYPE_NETWORK);

        // 与 D 行 id 的 networkN 后缀一致；同类多实例时上层可直接拿序号
        device_put_int(&out[i], "network_id", i, TM_FIELD_STATUS_UNSUPPORTED);

        const char *role = net_role_of(devices[i].path, devices[i].name);

        device_put(&out[i], "node", devices[i].name);

        device_put(&out[i], "role", role);

        char path[TM_PATH_MAX];

        if (strcmp(role, TM_NET_ROLE_WIFI) == 0) {

            // type8 与 type5 共用同一份后台缓存：打开网络页时也不再现场查询。
            // freq_mhz / link_speed_mbps 只有详情快照才发。
            net_emit_wifi_fields(&out[i], devices[i].name, true);

        } else {

            // 有线 / 手机网络 / 蓝牙 PAN / VPN 的协商速率来自 sysfs，不需要 nl80211。
            double link_speed = -1.0;
            const char *link_speed_status = NULL;

            snprintf(path, sizeof(path), "%s/speed", devices[i].path);

            net_read_speed_file(path, &link_speed, &link_speed_status);

            (void) link_speed_status;

            if (link_speed > 0.0) {
                device_put_int(&out[i], "link_speed_mbps",
                               (long long) (link_speed + 0.5),
                               TM_FIELD_STATUS_UNSUPPORTED);
            }
        }

        // 在线状态与 5 同一口径：operstate + carrier + 真地址，不依赖 SSID。
        char oper_state[24];
        const char *oper_state_status = NULL;

        snprintf(path, sizeof(path), "%s/operstate", devices[i].path);

        bool has_oper_state = net_read_sysfs_text(path, oper_state,
                                                  (int) sizeof(oper_state),
                                                  &oper_state_status);

        (void) oper_state_status;

        if (strcmp(role, TM_NET_ROLE_WIFI) == 0) {

            char carrier[8];
            const char *carrier_status = NULL;

            snprintf(path, sizeof(path), "%s/carrier", devices[i].path);

            bool has_carrier = net_read_sysfs_text(path, carrier,
                                                   (int) sizeof(carrier),
                                                   &carrier_status);

            (void) carrier_status;

            char ipv4[64];
            char ipv6[96];

            int has_data_address = net_read_addresses(devices[i].name,
                                                      ipv4, (int) sizeof(ipv4),
                                                      ipv6, (int) sizeof(ipv6));

            bool oper_up = has_oper_state && strcmp(oper_state, "up") == 0;

            bool active = has_data_address == 1 ||
                          (oper_up && has_carrier && strcmp(carrier, "1") == 0);

            device_put_int(&out[i], "active", active ? 1 : 0,
                           TM_FIELD_STATUS_UNSUPPORTED);
        }
    }

    return limit;
}
