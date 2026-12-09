# App Icon Sets

工程默认使用 `custom` 图标，正式构建不使用 Google 图标。`adaptive` 是这套自定义图标的源文件目录，已经生成完整的 `custom/res` Android 资源，可直接切换。

## 目录结构

```text
icons/appIcon/
├── apply-icon.bat              # Windows 切换脚本
├── apply-icon.sh               # Linux/macOS/WSL/Git Bash 切换脚本
├── adaptive/                   # 自定义图标的源文件
│   ├── foreground-transparent.png
│   ├── foreground-transparent.svg
│   ├── background-green.png
│   ├── background-green.svg
│   ├── monochrome-transparent.png
│   └── preview-green.png
├── custom/res/                 # 已生成的 Android 资源（默认）
└── google/res/                 # Google 图标备份（仅本地个人切换）
```

`custom` 与 `google` 使用相同的资源名：`ic_launcher`、`ic_launcher_round`、`ic_launcher_foreground`、`ic_launcher_monochrome`、`ic_launcher_background`、`ic_stat_taskmanager`。切换时会把启动图标和通知栏小图标一起复制，不需要改 `AndroidManifest.xml`，也不用单独替换通知图标。

## 切换图标

Windows：

```bat
apply-icon.bat custom
apply-icon.bat adaptive
apply-icon.bat google
```

不传参数时双击显示菜单。`adaptive` 是 `custom` 的别名，效果完全相同。

Linux/macOS/WSL/Git Bash：

```bash
bash apply-icon.sh custom
bash apply-icon.sh adaptive
bash apply-icon.sh google
```

切换后重新构建：

```bash
./gradlew :app:assembleDebug
```

桌面仍显示旧图标时，清除 Launcher 缓存或重启设备。部分启动器会缓存 Adaptive Icon，需要卸载重装才能立即刷新。

## 自定义图标说明

- 背景为 Android 绿 `#3DDB86`（RGB 61, 219, 134），只作为没有系统主题背景时的兜底背景。
- 前景是透明 PNG/SVG，不含绿色底；外框、山脊线为 100% 白，下层山丘白色 50%，中层白色 25%；图形在上一版 90% 基础上再缩 20%，当前总尺寸为原图的 72%。
- `ic_launcher_background` 是独立的绿色 shape，替换背景不会影响前景。
- `ic_launcher_monochrome` 是单独的单色层，供 Pixel Themed Icons / 系统主题图标自动取色。
- `custom/res` 已生成 mdpi 到 xxxhdpi 的自适应前景、单色层、传统方形图标和圆形图标。
- `drawable/ic_stat_taskmanager.xml` 是通知栏/状态栏专用的小图标：24dp、纯白 alpha、任务面板 + 双山脊线稿，不跟随启动图标的 72% 缩放，避免在状态栏里过小。
- 两个图标集都带了 `ic_stat_taskmanager.xml`，`apply-icon.bat/sh` 会检查并一起复制；只切启动图标、通知图标还是旧机器人剪影的问题不会再出现。

如果以后要换背景色，只需修改 `custom/res/drawable/ic_launcher_background.xml` 中的颜色；前景资源不用动。

## 发布边界

- `custom`：本项目的独立绘制图标，默认构建和正式发布只使用这一套。
- `google`：Google Task Manager 图标备份，仅用于本地个人切换和对照，不随正式版 APK 分发。

Google、Android、Pixel 及相关图标是 Google LLC 的商标/资源。`google` 备份不代表项目获得 Google 授权；正式发布前请确认图标来源合法。
