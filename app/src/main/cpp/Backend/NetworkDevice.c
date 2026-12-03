/* ============================================================
 * NetworkDevice.c — 网卡设备：网口枚举、角色判定、地址与吞吐采样。
 * ============================================================ */

#include "Header.h"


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


/**
 * 从路径 / 设备树字符串里抽 WCN 后面的型号。
 *
 * 例：`/sys/devices/platform/soc/17110040.qcom,wcn6750` -> `6750`。
 * 只认 wcn 后面至少带一个数字的结构，避免把 `wcnss` 这种子系统名当成型号。
 * 输出统一大写，调用方负责补厂商前缀。
 */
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

            const char *model = cursor + 3;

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


/** 检查一段文本里有没有高通标记 / WCN 型号。 */
static void net_inspect_wifi_identity(const char *text, bool *has_qcom,
                                      char *model, int model_capacity)
{
    if (text == NULL || text[0] == '\0') {
        return;
    }

    if (has_qcom != NULL && net_text_contains_ci(text, "qcom")) {
        *has_qcom = true;
    }

    if (model != NULL && model[0] == '\0') {
        net_extract_wcn_model(text, model, model_capacity);
    }
}


/** 从 sysfs 路径 / 一个小文本文件里补高通身份（实时路径优先，文本文件兜底）。 */
static void net_scan_wifi_identity(const char *path, bool *has_qcom,
                                   char *model, int model_capacity)
{
    char text[TM_PATH_MAX];

    struct stat info;

    // uevent / compatible 是普通文件：realpath 成功只会返回文件路径，
    // 必须读内容；目录 / 软链（device、driver）才走 realpath 看目标。
    if (stat(path, &info) == 0 && S_ISREG(info.st_mode)) {

        if (read_text_file(path, text, (int) sizeof(text)) > 0) {
            net_inspect_wifi_identity(text, has_qcom, model, model_capacity);
        }

        return;
    }

    if (net_resolve_path_text(path, text, (int) sizeof(text))) {
        net_inspect_wifi_identity(text, has_qcom, model, model_capacity);
        return;
    }

    if (read_text_file(path, text, (int) sizeof(text)) > 0) {
        net_inspect_wifi_identity(text, has_qcom, model, model_capacity);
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
 * 输出口径：
 *   qcom + WCN6750 -> `Qualcomm(R) WCM6750`
 *   只有 qcom      -> `Qualcomm(R)`
 *   都没有         -> `node`（wlan0 …）
 *
 * 为什么还要看 device 本身：这台机器的 driver 只叫 `icnss2`，WCN 型号在
 * 上一层设备节点 `17110040.qcom,wcn6750` 里；只看 driver 会漏。
 */
static void net_wifi_display_name(const char *iface_path, const char *node,
                                  char *out, int capacity)
{
    bool has_qcom = false;

    char model[32];

    model[0] = '\0';

    char path[TM_PATH_MAX];

    snprintf(path, sizeof(path), "%s/device/driver", iface_path);
    net_scan_wifi_identity(path, &has_qcom, model, (int) sizeof(model));

    snprintf(path, sizeof(path), "%s/device", iface_path);
    net_scan_wifi_identity(path, &has_qcom, model, (int) sizeof(model));

    snprintf(path, sizeof(path), "%s/device/uevent", iface_path);
    net_scan_wifi_identity(path, &has_qcom, model, (int) sizeof(model));

    snprintf(path, sizeof(path), "%s/device/of_node/compatible", iface_path);
    net_scan_wifi_identity(path, &has_qcom, model, (int) sizeof(model));

    if (model[0] != '\0') {
        snprintf(out, (size_t) capacity, "Qualcomm(R) WCM%s", model);
    } else if (has_qcom) {
        snprintf(out, (size_t) capacity, "Qualcomm(R)");
    } else {
        snprintf(out, (size_t) capacity, "%s", node);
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
 * 联发科蜂窝接口（ccmni / 老 ccemni）。
 *
 * 只用于"IPv6 展示取哪一条"这种联发科特有细节，不参与角色判定：
 * 角色仍然是 net_role_of 那一套，避免把 Wi‑Fi / VPN 的通用规则搅进来。
 */
static bool net_is_mediatek_cellular(const char *iface)
{
    static const char *const prefixes[] = {"ccmni", "ccemni"};

    return net_name_has_prefix(iface, prefixes, sizeof(prefixes) / sizeof(prefixes[0]));
}


/**
 * 接口角色：只按"能不能在 sysfs 上找到硬件证据"分，不按名字猜。
 *
 *   WIFI      : wireless / phy80211 标记存在（wlan0 / wifi0 / wl* 都归这里）
 *   CELLULAR  : 名字命中 rmnet / ccmni / pdp / wwan 这类移动网络接口
 *   ETHERNET  : 挂在真实总线上（有 device 链接）且不是无线
 *   OTHER     : 其余 —— tun / vpn / docker0 / veth / dummy 这类虚拟接口
 *
 * 注意 OTHER 不等于"虚拟"：判断虚拟要看 device 链接，这里只负责分型，
 * "要不要显示"由上层决定：按角色（WLAN / 手机网络 / 以太网）和是否真的有地址过滤，
 * 见 PerformanceManager.isRegisteredNetwork()。
 */
static const char *net_role_of(const char *iface_path, const char *iface)
{
    static const char *const cellular_prefixes[] = {
        "rmnet", "ccmni", "ccemni", "pdp", "wwan", "seth", "sr-mham", "v4-rmnet"
    };

    if (net_is_wireless(iface_path)) {
        return TM_NET_ROLE_WIFI;
    }

    if (net_name_has_prefix(iface, cellular_prefixes,
                            sizeof(cellular_prefixes) / sizeof(cellular_prefixes[0]))) {
        return TM_NET_ROLE_CELLULAR;
    }

    char path[TM_PATH_MAX];

    snprintf(path, sizeof(path), "%s/device", iface_path);

    if (net_path_exists(path)) {
        return TM_NET_ROLE_ETHERNET;
    }

    return TM_NET_ROLE_OTHER;
}


/**
 * 读度的入口：把 /sys/class/net 下的**全部**接口枚举出来（只跳过 lo）。
 *
 * 与旧版不同：这里不再过滤 rmnet / tun 这类名字。底层只负责"报事实"，
 * 上层按角色挑要显示的类别；过滤放在这里的话，上层永远拿不到以太网 / 移动网络，
 * 以后要放开就得改底层。
 *
 * 但顺序要保证"真网卡排在前面"：先按角色优先级（WIFI > ETHERNET > CELLULAR > OTHER），
 * 同角色再按接口名字典序，这样 16 个名额（TM_OUT_NETWORK_MAX）不会被 rmnet_ 一大家子占满。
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

        rank_a = (strcmp(role_a, TM_NET_ROLE_WIFI) == 0) ? 0
               : (strcmp(role_a, TM_NET_ROLE_ETHERNET) == 0) ? 1
               : (strcmp(role_a, TM_NET_ROLE_CELLULAR) == 0) ? 2 : 3;

        rank_b = (strcmp(role_b, TM_NET_ROLE_WIFI) == 0) ? 0
               : (strcmp(role_b, TM_NET_ROLE_ETHERNET) == 0) ? 1
               : (strcmp(role_b, TM_NET_ROLE_CELLULAR) == 0) ? 2 : 3;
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

    // 回环不是网卡：它没有硬件，也没有"发送 / 接收"这回事
    if (strcmp(iface, "lo") == 0) {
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
 * 枚举网卡：扫 /sys/class/net，只跳过回环。
 *
 * 虚拟接口也枚举（上层要靠角色字段判断），但排序把无线 / 有线 / 移动网络
 * 放在虚拟接口前面，限流时先保住真网卡。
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

    int count = 0;

    DIR *dir = opendir("/sys/class/net");

    if (dir != NULL) {

        struct dirent *entry;

        while ((entry = readdir(dir)) != NULL) {
            count = net_add_iface(out, capacity, count, entry->d_name);
        }

        closedir(dir);
    }

    static const char *const fixed_ifaces[] = {
        "wlan0",
        "wlan1",
        "eth0",
        "eth1",
        "rmnet0",
        "rmnet_data0",
        "rmnet_data1",
        "ccmni0",
        "pdp0",
        "wwan0",
        "tun0",
    };

    for (size_t i = 0; i < sizeof(fixed_ifaces) / sizeof(fixed_ifaces[0]); i++) {
        count = net_add_iface(out, capacity, count, fixed_ifaces[i]);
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

        count = net_add_iface(out, capacity, count, name);
    }

    // 老一点的 MTK 内核用 ccemniN 命名 CDMA / 早期 LTE 接口，数量很少
    for (int index = 0; index < 4; index++) {

        char name[16];

        snprintf(name, sizeof(name), "ccemni%d", index);

        count = net_add_iface(out, capacity, count, name);
    }

    if (count > 1) {
        qsort(out, (size_t) count, sizeof(TmDeviceRef), compare_network_ref);
    }

    for (int i = 0; i < count; i++) {

        // id 是稳定索引（network0 / network1）；具体是哪块网卡由 iface 说明
        snprintf(out[i].id, sizeof(out[i].id), "network%d", i);

        ensure_device_name(out[i].name, (int) sizeof(out[i].name));
    }

    return count;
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
 * 从一行速率文本里认出 802.11 代际。
 *
 * `tx bitrate: 866.7 MBit/s 80MHz HE MCS9` -> 802.11ax
 * `... VHT MCS9` -> 802.11ac，`... HT` -> 802.11n，`... OFDM/ERP` -> 802.11g。
 * EHT 必须排在 HE 前面，否则 "EHT" 里也含 "HE" 会被误判。
 */
static void net_standard_from_rate_text(const char *text, char *out, int capacity)
{
    if (text == NULL || out == NULL || capacity <= 1) {
        return;
    }

    if (strstr(text, "EHT") != NULL) {

        snprintf(out, (size_t) capacity, "802.11be");

    } else if (strstr(text, "HE") != NULL) {

        snprintf(out, (size_t) capacity, "802.11ax");

    } else if (strstr(text, "VHT") != NULL) {

        snprintf(out, (size_t) capacity, "802.11ac");

    } else if (strstr(text, "HT") != NULL) {

        snprintf(out, (size_t) capacity, "802.11n");

    } else if (strstr(text, "OFDM") != NULL || strstr(text, "ERP") != NULL) {

        snprintf(out, (size_t) capacity, "802.11g");
    }
}


static bool net_text_denied(const char *text)
{
    return strstr(text, "Permission denied") != NULL
        || strstr(text, "Operation not permitted") != NULL
        || strstr(text, "inaccessible or not found") != NULL
        || strstr(text, "not found") != NULL;
}


static bool net_read_iw_link(const char *iface, TmNetLink *out)
{
    memset(out, 0, sizeof(*out));

    char command[128];

    // 保留 stderr：普通应用 / shell 身份常常连 iw 都执行不了，
    // 这不是“没有 SSID”，而是“有这项数据、当前身份拿不到”。
    snprintf(command, sizeof(command), "iw dev %s link 2>&1", iface);

    FILE *file = popen(command, "r");

    if (file == NULL) {
        return true;
    }

    char text[2048];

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

    bool denied = net_text_denied(text);

    // 没连上时输出是 "Not connected."，三个字段自然都取不到
    net_find_value(text, "SSID:", out->ssid, (int) sizeof(out->ssid));

    net_find_value(text, "freq:", out->freq_mhz, (int) sizeof(out->freq_mhz));

    char signal[64];

    if (net_find_value(text, "signal:", signal, (int) sizeof(signal))) {

        double dbm = 0.0;

        if (sscanf(signal, "%lf", &dbm) == 1) {
            out->has_signal = true;
            out->signal_dbm = dbm;
        }
    }

    /*
     * 连接类型（802.11 代际）藏在这一行的调制名里：
     *   tx bitrate: 866.7 MBit/s 80MHz HE MCS9    -> HE   = 802.11ax（Wi-Fi 6 / 6E）
     *   tx bitrate: 433.3 MBit/s 80MHz VHT MCS9   -> VHT  = 802.11ac（Wi-Fi 5）
     *   tx bitrate: 144.4 MBit/s MCS13 short GI   -> HT   = 802.11n（Wi-Fi 4）
     *   tx bitrate: 54.0 MBit/s OFDM              -> OFDM = 802.11a/g
     * 这是内核唯一会把"当前链路用的是哪一代"写出来的地方。
     */
    char tx[96];

    if (net_find_value(text, "tx bitrate:", tx, (int) sizeof(tx))) {
        net_standard_from_rate_text(tx, out->link_standard,
                                    (int) sizeof(out->link_standard));
    }

    return denied;
}


/**
 * `iw dev <if> info`：拿接口类型，以及 AP / 已连 STA 的 SSID。
 *
 * 热点接口的 `iw ... link` 会写 "Not connected"（它不是在别人网里当客户端），
 * 但 `info` 里仍有 `type AP` 和热点 SSID；只看 link 会把热点整条漏掉。
 * 这里只补 link 没给到的字段，不覆盖已经拿到的链路 SSID。
 */
static bool net_read_iw_info(const char *iface, TmNetLink *out)
{
    char command[128];

    snprintf(command, sizeof(command), "iw dev %s info 2>&1", iface);

    FILE *file = popen(command, "r");

    if (file == NULL) {
        return true;
    }

    char text[2048];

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

    bool denied = net_text_denied(text);

    char value[64];

    if (net_find_value(text, "type", value, (int) sizeof(value))) {
        snprintf(out->if_type, sizeof(out->if_type), "%s", value);
    }

    if (out->ssid[0] == '\0'
        && net_find_value(text, "ssid", value, (int) sizeof(value))) {
        snprintf(out->ssid, sizeof(out->ssid), "%s", value);
    }

    return denied;
}


/**
 * 从 `iw dev <if> station dump` 里找对端的速率行。
 *
 * 热点 / P2P GO 自己不是 STA，`iw ... link` 没有 tx bitrate；但只要有客户端
 * 连上来，station dump 会给出该客户端的 rx/tx bitrate，里面同样带 HE / VHT / HT。
 * 没有客户端时这段输出为空，连接类型就只能按“热点配置 / 不支持”处理。
 */
static bool net_read_station_standard(const char *iface, char *out, int capacity)
{
    if (out == NULL || capacity <= 1) {
        return false;
    }

    out[0] = '\0';

    char command[128];

    snprintf(command, sizeof(command), "iw dev %s station dump 2>/dev/null", iface);

    FILE *file = popen(command, "r");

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

    const char *cursor = text;

    while (*cursor != '\0') {

        const char *newline = strchr(cursor, '\n');

        size_t length = (newline != NULL) ? (size_t) (newline - cursor) : strlen(cursor);

        if (length > 0) {

            char line[256];

            if (length >= sizeof(line)) {
                length = sizeof(line) - 1;
            }

            memcpy(line, cursor, length);

            line[length] = '\0';

            if (strstr(line, "bitrate:") != NULL) {

                net_standard_from_rate_text(line, out, capacity);

                if (out[0] != '\0') {
                    return true;
                }
            }
        }

        if (newline == NULL) {
            break;
        }

        cursor = newline + 1;
    }

    return false;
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
 * active 只回答“现在是否真的在工作”：STA / P2P 看 link SSID，AP 看 info SSID。
 * 名字只是厂商实现细节，能拿到 nl80211 type 时以 type 为准；p2p0 有些驱动
 * 即使空闲也报 managed，所以再按 p2p 前缀兜底。
 */
static void net_wifi_function_of(const char *node, const TmNetLink *link,
                                 char *out, int capacity, bool *active)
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

    if (active != NULL) {

        *active = (strcmp(function, "aware") != 0)
                  && link->ssid[0] != '\0';
    }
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

    // 同一块网卡常同时挂 fe80:: 链路本地地址和一条全局 IPv6。
    // getifaddrs 的顺序不保证：联发科 ccmni 上现场就出现过
    // "has_data_address=1 却只显示 fe80::" 的自相矛盾一行。
    // 只对 MTK 蜂窝接口把全局地址提到前面；Wi‑Fi / tun 仍按原来的第一项。
    bool prefer_global_v6 = net_is_mediatek_cellular(iface);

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

            if (prefer_global_v6) {

                char *target = local_only ? ipv6_linklocal : ipv6_global;

                if (target[0] == '\0') {
                    inet_ntop(AF_INET6, &address6->sin6_addr, target, 96);
                }

            } else if (ipv6[0] == '\0') {

                // Wi‑Fi / tun / rmnet 维持原行为：仍取 getifaddrs 的第一条 IPv6
                inet_ntop(AF_INET6, &address6->sin6_addr, ipv6, (size_t) ipv6_capacity);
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
 * 收发速率：读统计计数，与上一轮相除得到字节/秒。
 *
 * 与磁盘的 measure_disk_io 同一个口径：
 *   - 首帧没有基准 → 该方向 rate 保持 -1，状态 NO_BASELINE；
 *   - 计数器倒退（接口重建）→ 当轮作废并重记基准；
 *   - 计数器打不开（权限 / 节点消失）→ 保留具体状态，不能一律当“缺基准”。
 * 两次请求的间隔就是窗口（UI 更新档位 0.5 / 1 / 4 秒），窗口抖动不影响速率本身。
 */
static void net_measure_rate(const char *iface_path, const char *iface,
                             double *rx_rate, double *tx_rate,
                             const char **rx_status, const char **tx_status)
{
    char path[TM_PATH_MAX];

    *rx_rate = -1.0;
    *tx_rate = -1.0;
    *rx_status = NULL;
    *tx_status = NULL;

    double rx = 0.0;
    double tx = 0.0;

    snprintf(path, sizeof(path), "%s/statistics/rx_bytes", iface_path);

    bool has_rx = net_read_counter(path, &rx, rx_status);

    snprintf(path, sizeof(path), "%s/statistics/tx_bytes", iface_path);

    bool has_tx = net_read_counter(path, &tx, tx_status);

    if (!has_rx && !has_tx) {
        return;
    }

    long long now = net_now_ms();

    TmNetSample *slot = net_sample_slot(iface);

    bool had = slot->valid && slot->at_ms > 0 && now > slot->at_ms;

    bool regressed = had && ((has_rx && (unsigned long long) rx < slot->rx_bytes) ||
                             (has_tx && (unsigned long long) tx < slot->tx_bytes));

    if (had && !regressed) {

        double seconds = (double) (now - slot->at_ms) / 1000.0;

        if (seconds > 0.05) {

            if (has_rx) {
                *rx_rate = ((double) (unsigned long long) rx - (double) slot->rx_bytes) / seconds;
            }

            if (has_tx) {
                *tx_rate = ((double) (unsigned long long) tx - (double) slot->tx_bytes) / seconds;
            }

            slot->rx_bytes = (unsigned long long) rx;
            slot->tx_bytes = (unsigned long long) tx;
            slot->at_ms = now;
            slot->valid = true;

            return;
        }
    }

    // 首帧 / 计数倒退 / 两次采样贴得太近：只重记基准，本轮不给速率。
    // 这里只给“读成功”的方向盖 NO_BASELINE；读失败的方向保留权限 / 读失败状态。
    if (has_rx) {
        *rx_status = TM_FIELD_STATUS_NO_BASELINE;
    }

    if (has_tx) {
        *tx_status = TM_FIELD_STATUS_NO_BASELINE;
    }

    slot->rx_bytes = (unsigned long long) rx;
    slot->tx_bytes = (unsigned long long) tx;
    slot->at_ms = now;
    slot->valid = true;
}

/**
 * 拼一帧里的网卡设备：每块一块，带类型、型号、SSID、地址、信号、收发速率。
 *
 * 字段清单（键名与客户端 buildNetworkSnapshot 一一对应）：
 *   node           接口名（wlan0 / eth0 / rmnet_data0 …）
 *   role           WIFI / ETHERNET / CELLULAR / OTHER（上层按它决定显不显示）
 *   vendor         能确认时的厂商（Qualcomm / MediaTek / Broadcom / Realtek / Intel）
 *   name           网卡型号；读不到就用接口名（不写占位符 NAME）
 *   wifi_function  station / hotspot / direct / aware（仅 WIFI）
 *   wifi_active    该无线角色当前是否真的在工作（1/0，仅 WIFI）
 *   ssid           无线 SSID（STA 连上 / AP 开启时才有）
 *   link_type      无线代际（802.11ax / 802.11ac …，同上）
 *   ipv4 / ipv6    地址各取第一个
 *   has_data_address 这条链路有没有"真在用"的地址（0/1；非链路本地才算，手机网络用它在
 *                  上层筛掉一堆只有 fe80:: 的 rmnet 空壳；读失败就不发这一格）
 *   signal_percent 信号强度百分比（STA 没连上不发；热点 / 直连至少 100）
 *   freq_mhz       当前频段（没连上不发）
 *   receive_bytes_per_sec / send_bytes_per_sec  收发速率（首帧 NO_BASELINE）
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

        // 无线角色（station / hotspot / direct / aware）与“当前是否在工作”。
        // 热点 / 直连在 UI 上都要先判断 active，没开就整条隐藏。
        char wifi_function[24];

        wifi_function[0] = '\0';

        bool wifi_active = false;

        // name：这一版只给 WIFI 做规范化，其它类型（以太网 / 手机网络 / 其它）
        // 仍沿用原逻辑：device/model 有就写，没有就用 node。
        char display_name[96];

        display_name[0] = '\0';

        if (strcmp(role, TM_NET_ROLE_WIFI) == 0) {

            // 只对确认厂商的无线做规范化命名；别家无线保持 node 原名。
            if (strcmp(vendor, "Qualcomm") == 0) {

                net_wifi_display_name(devices[i].path, devices[i].name,
                                      display_name, (int) sizeof(display_name));

            } else if (strcmp(vendor, "MediaTek") == 0) {

                net_wifi_mediatek_display_name(devices[i].path,
                                               display_name, (int) sizeof(display_name));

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

            snprintf(display_name, sizeof(display_name), "%s",
                     (model[0] != '\0') ? model : devices[i].name);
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

        // 无线三项：只有无线接口才有意义（有线 / 移动网络不去跑 iw）
        TmNetLink link;

        memset(&link, 0, sizeof(link));

        double signal = 0.0;

        if (strcmp(role, TM_NET_ROLE_WIFI) == 0) {

            bool iw_denied = net_read_iw_link(devices[i].name, &link);

            // 热点接口的 link 输出是 "Not connected"，SSID / type 只在 info 里
            iw_denied = net_read_iw_info(devices[i].name, &link) || iw_denied;

            net_wifi_function_of(devices[i].name, &link,
                                 wifi_function, (int) sizeof(wifi_function),
                                 &wifi_active);

            if (wifi_function[0] != '\0') {
                device_put(&out[i], "wifi_function", wifi_function);
            }

            device_put_value(&out[i], "wifi_active",
                             query_value_int(wifi_active ? 1 : 0, TM_QUERY_UNSUPPORTED));

            if (link.ssid[0] != '\0') {
                device_put(&out[i], "ssid", link.ssid);
            } else {
                // iw 都执行不了（普通应用 / shell）→ 权限不足，提权后可读；
                // iw 能跑但没连上 → 只是当前没有链路，属于暂时的“缺基准”。
                device_put_value(&out[i], "ssid",
                                 query_value_none(iw_denied
                                                  ? TM_QUERY_ACCESS_DENIED
                                                  : TM_QUERY_NO_BASELINE));
            }

            // 热点 / P2P GO 的 link 没有 tx bitrate：热点读 hostapd 配置，
            // P2P GO 读客户端 station dump，能确认代际就补上。
            if (link.link_standard[0] == '\0') {

                if (strcmp(wifi_function, "hotspot") == 0) {

                    net_read_ap_standard(devices[i].name, link.link_standard,
                                         (int) sizeof(link.link_standard));

                } else if (strcmp(wifi_function, "direct") == 0) {

                    net_read_ap_standard(devices[i].name, link.link_standard,
                                         (int) sizeof(link.link_standard));
                }
            }

            if (link.link_standard[0] != '\0') {
                device_put(&out[i], "link_type", link.link_standard);
            } else {
                // 802.11 代际也来自 `iw link` 的 tx bitrate：普通身份跑不了 iw 时
                // 是“有这项、没权限”，不是平台没有 802.11 标准。
                device_put_value(&out[i], "link_type",
                                 query_value_none(iw_denied
                                                  ? TM_QUERY_ACCESS_DENIED
                                                  : TM_QUERY_NO_BASELINE));
            }

            if (link.freq_mhz[0] != '\0') {
                device_put(&out[i], "freq_mhz", link.freq_mhz);
            }

            bool has_signal = net_signal_percent(devices[i].name, &link, &signal);

            // 热点自己没有 STA 链路信号；直连没有信号时也按满格处理。
            // 其余无线仍按 iw / proc 的真实 dBm 换算。
            if (strcmp(wifi_function, "hotspot") == 0) {

                signal = 100.0;
                has_signal = true;

            } else if (strcmp(wifi_function, "direct") == 0 && !has_signal) {

                signal = 100.0;
                has_signal = true;
            }

            if (has_signal) {
                device_put_value(&out[i], "signal_percent",
                                 query_value_float(true, signal, 0, TM_QUERY_UNSUPPORTED));
            } else {
                device_put_value(&out[i], "signal_percent",
                                 query_value_none(iw_denied
                                                  ? TM_QUERY_ACCESS_DENIED
                                                  : TM_QUERY_NO_BASELINE));
            }
        }

        // 收发速率
        double rx_rate = -1.0;
        double tx_rate = -1.0;

        const char *rx_status = NULL;
        const char *tx_status = NULL;

        net_measure_rate(devices[i].path, devices[i].name,
                         &rx_rate, &tx_rate, &rx_status, &tx_status);

        device_put_int(&out[i], "receive_bytes_per_sec",
                       (long long) rx_rate,
                       rx_status != NULL ? rx_status : TM_FIELD_STATUS_NO_BASELINE);

        device_put_int(&out[i], "send_bytes_per_sec",
                       (long long) tx_rate,
                       tx_status != NULL ? tx_status : TM_FIELD_STATUS_NO_BASELINE);
    }

    return limit;
}
