# 和家小荷 Lotus SE · 详细使用与开发手册

本文档为 [README.md](README.md) 的配套详细手册，涵盖实体按键、RGB 灯效、语音控制指令、配网与小智绑定细节、硬件与架构说明、开发者源码编译及恢复原厂方法。

- **在线蓝牙配网与控制台（GitHub Pages）**：https://blog.yasinyao.com/lotus-se-xiaozhi/
- **成品下载（GitHub Releases）**：https://github.com/Yasin27878/lotus-se-xiaozhi/releases

---

## 一、日常使用指南

### 1. 机身实体按键

| 按键 | 单击 | 双击 | 长按 |
| :--- | :--- | :--- | :--- |
| **电源键 (`POWER`)** | **播放 / 暂停本地音乐**<br>（空闲一键开播 TF 卡/内置音乐；播歌中暂停/继续） | **一键停止本地音乐** | **长按 2.5 秒：播报原厂关机音并安全关机**<br>（满 2.5s 立刻播报，听到即可松手；不触发 8s 硬件强制重启） |
| **语音键 (`MENU`)** | **零延迟唤醒小智** / 说话时打断重听 / 聆听中结束 | *(不设双击，保证零延迟唤醒)* | **长按 1.2 秒：强制结束小智对话并熄灯** |
| **静音键 (`MUTE`)** | **唤醒蓝牙并保持可发现**（未开时自动开启，同时恢复 BLE/BluFi 广播） | **开关蓝牙音箱模式**（原厂「蓝牙已打开 / 已关闭」） | **长按 1.2 秒：断开当前蓝牙设备**<br>（25 秒换设备冷却窗口） |
| **音量 + (`VOL+`)** | **音量增大** + RGB 音量灯条（支持快速连按） | *(不设双击)* | **长按 0.8 秒：下一首**<br>（本地播歌时切下一首；未播歌时增大音量） |
| **音量 - (`VOL-`)** | **音量减小** + RGB 音量灯条（支持快速连按） | *(不设双击)* | **长按 0.8 秒：上一首**<br>（本地播歌时切上一首；未播歌时减小音量） |

### 2. 顶部 RGB 灯环状态（6 大色系分区，自动保护氛围灯）

> 采用 **「色系分模块，动效分状态」** 的柔光 PWM 灯效体系；若通过语音或控制台手动开启了氛围灯/彩虹灯，对话、调音量或系统提示结束后会**自动恢复**原有氛围灯。

| 功能模块 | 专属色系 | 场景 | 灯效表现 |
| :--- | :--- | :--- | :--- |
| **小智 AI 对话** | 冰青 → 紫罗兰 | 口令 / 按键唤醒 & 连接中 | 冰青色柔光旋转流光（统一唤醒色） |
| | | 正在聆听（可以说话） | 柔光天青常亮（夜间不刺眼） |
| | | 思考中 / 等待回复 | 青紫交替轻柔流光 |
| | | 小智正在播报回复 | 紫罗兰波浪呼吸律动 |
| **蓝牙音箱** | 深海蓝 | 开启蓝牙 / 断开重进入配对 | 深海蓝呼吸脉冲 2 次（~1.4s） |
| | | 蓝牙连接成功 | 深海蓝渐亮稳住后淡出（~1.3s） |
| | | 手动关闭蓝牙 | 深海蓝快速淡出熄灭（~0.4s） |
| **本地音乐** | 薄荷翠绿 | 开始 / 恢复播放、切歌 | 薄荷翠绿环形扫过 1 圈后淡出（~0.8s） |
| | | 暂停 / 停止播放 | 微绿轻柔渐隐熄灭（~0.4s） |
| **Wi-Fi 配网** | 纯白 → 翠绿 | 正在连接 Wi-Fi | 纯白柔和跑马灯 |
| | | 配网成功 | 翠绿轻呼吸 2 次（~1.2s） |
| **电源与告警** | 暖金 / 琥珀 / 红 | 插电 / 开启常开唤醒 | 暖白金平滑呼吸 1 次（~1.0s） |
| | | 拔电切电池省电 | 琥珀暖橙缓慢渐暗淡出（~0.8s） |
| | | 安全关机 / 重启 | 暖白由外向内收拢渐暗至熄灭 |
| | | 低电量预警（15%/10%/5%） | 柔红慢呼吸 3 次（~2.4s） |
| | | 网络失败 / 曲库为空 / 报错 | 红色短促双闪（~1.0s） |
| **音量 & 氛围灯** | 进度条 / 全彩 | 按键或语音调音量 | 原厂 5 颗灯珠音量进度条（1.5s，结束后恢复氛围灯） |
| | | 手动氛围灯 / 彩虹流光 | 持续常亮，其他临时灯效结束后自动恢复；空闲默认熄灭 |

### 3. 小智语音控制（MCP 硬件工具）

唤醒小智后直接说话：
- **调节音量**：`「声音大一点」`、`「音量小一点」`、`「把音量调到 80%」`、`「静音」`
- **开关/切换蓝牙**：`「打开蓝牙」`、`「关闭蓝牙」`、`「断开蓝牙连接」`、`「切换蓝牙设备」`
- **音乐/故事播放（本地优先、云端兜底）**：`「播放晴天」`、`「随便放首歌」`、`「放个故事」`、`「下一首」`、`「单曲循环」`、`「随机播放」`、`「内存卡里有哪些歌」`（兼容 TF 卡 `/Music`、`/Story`、全卡递归及内置 `/sdcard/Music`，支持 MP3/FLAC/WAV/M4A/AAC/OGG/OPUS）
- **4G 蜂窝基带开关**（`self.cellular.set_state`）：`「打开 4G 网络」`、`「关闭 4G 省电」`（不影响 Wi-Fi 和蓝牙）
- **电源与重启控制**（`self.power.control`）：`「关闭音箱 / 关机」`、`「重启音箱」`
- **全彩 RGB 灯环与蓝牙休眠设置**（`self.led.set_state` / `self.bt_sleep.set_timeout`）：`「把灯调成紫色」`、`「打开暖白氛围灯」`、`「开个彩虹流光灯」`、`「关闭灯环」`、`「设置蓝牙 20 分钟自动休眠」`、`「关闭蓝牙自动休眠」`
- **供电与离线语音唤醒模式**（`self.power_mode.set`）：`「切换到自动双模式」`、`「强制开启语音唤醒」`、`「切换到电池省电模式」`
- **查设备状态**（`self.get_device_status`）：`「现在还有多少电」`、`「蓝牙开着吗」`、`「4G 开着吗」`、`「当前音量是多少」`、`「现在是什么供电模式」`

---

## 二、蓝牙配网与小智绑定详解

### 1. 两种蓝牙配网方式（均无需在手机系统设置里先手动连蓝牙）

- **方式 A：在线蓝牙控制台（Pages 网页，推荐功能最全）**
  - 用 Chrome / Edge（安卓或电脑，iPhone 用 Bluefy 浏览器）打开 **[和家小荷在线蓝牙控制台](https://blog.yasinyao.com/lotus-se-xiaozhi/)**。
  - 若需纯离线使用，在电脑运行 `./scripts/serve_web.sh`（Windows 运行 `.\scripts\lotus.ps1 web`）后打开 `http://localhost:8765`。
  - 支持扫描/连接 Wi-Fi、查看与复制小智 6 位激活码、修改自建小智服务器地址、调全彩灯环、切供电唤醒模式与播控。
- **方式 B：微信小程序（ESP BluFi v1.3，iPhone / 安卓微信直接用）**
  - 按一下音箱**静音键**确保蓝牙与配网服务在线。
  - 微信搜索支持 BluFi 协议的配网小程序（推荐 **安信可蓝牙配网小程序**，可直接搜到 `小荷AI音箱-xxxx`；注：乐鑫早期「ESP Config」若固定过滤 `BLUFI` 前缀则请换可关闭过滤的小程序或 `EspBluFi` App）。
  - 选择 **`小荷AI音箱-xxxx`** → 输入 Wi-Fi 名称与密码提交 → 音箱播报原厂中文「正在连接网络 → 网络连接成功」。

### 2. 获取小智 6 位激活码（绑定 `xiaozhi.me`）

首次启动时音箱已**自动随机生成唯一 `device_id` / `client_id`**（存放在 `/data/local/lotus-ai/config.properties`），联网后可通过任一方式获取 6 位验证码：

1. **直接听音箱念出来（最简单）**：配完网按一下机身**语音键 (`MENU`)**（或插电喊「小智小智」）随便说句「你好」，小智官方服务器会直接用语音播报 6 位验证码；打开 [xiaozhi.me](https://xiaozhi.me) 添加设备输入即可绑定。
2. **在线 Pages 控制台一键复制**：打开 **[在线蓝牙控制台](https://blog.yasinyao.com/lotus-se-xiaozhi/)** 连接音箱 → 切到 **「小智与系统」** → 点 **「刷新激活码」**，页面顶部高亮展示 6 位码并支持一键复制。
3. **BluFi 自定义数据 / ADB 日志**：通过 BluFi 小程序自定义数据发送 `ACT_CODE` 可返回含 `activation_code` 的 JSON；或在电脑执行 `./scripts/logs.sh` 查看 `ACTIVATION CODE` 日志行。

### 3. 切换自建小智服务器（`xiaozhi-esp32-server`）
- **网页直接改**：在 **[在线蓝牙控制台](https://blog.yasinyao.com/lotus-se-xiaozhi/)** →「小智与系统」页修改 `ota_url` 与 `ws_url` 保存即生效。
- **文件修改**：编辑音箱上的 `/data/local/lotus-ai/config.properties` 中的 `ota_url` / `ws_url` 后重启服务。

---

## 三、硬件规格与系统架构

| 项目 | 规格 / 说明 |
| :--- | :--- |
| 设备型号 | 中国移动和家小荷 **Lotus SE**（主板 `AD107-05B-M`） |
| 主控芯片 | MediaTek **MT6739V**（ARMv7 32-bit `armeabi-v7a`，无安全启动锁） |
| 内存 / 存储 | 512MB RAM / 4GB eMMC（USER 分区约 3.65GB） |
| 操作系统 | Android 8.1.0 Go（无物理屏，带 720×1280 虚拟屏可 `scrcpy` 投屏） |
| 麦克风 / 灯光 | 4 麦 TDM 远场阵列（`/dev/snd/pcmC0D1c`）+ 5 颗独立全彩 RGB 灯珠（AW9523B） |
| ADB 连接 | 支持 USB ADB 与 Wi-Fi ADB (`<DEVICE_IP>:5555`) 双通免认证 Root ADB |
| 蓝牙服务 | 名称 `小荷AI音箱-xxxx`（A2DP Sink 音箱 + ESP BluFi v1.3 + Lotus BLE 控制双服务） |

```mermaid
flowchart LR
    BOOT["boot 底座 (~9MB)\nlotus_early / lotus_bt / lotus_bootstrap"] -->|"首次开机自动安装"| APK["LotusSuite.apk (~1.4MB 全合一)"]
    subgraph APK ["LotusSuite.apk (com.lotus.home)"]
        HOME["LotusHome 桌面\nMainActivity"]
        BLE["BleConfigService\nLotus BLE + ESP BluFi v1.3"]
        XZ["LotusXiaozhi\n小智AI + 4麦TDM + 唤醒 + 蓝牙 + 灯环 + 音乐"]
        KD["lib/arm/liblotus_keyd.so\nGo ARMv7 按键接管"]
        OPUS["lib/arm/{libopus,libapp,libc++_shared}.so"]
    end
    K["物理按键 (/dev/input/event1)"] --> KD
    KD -->|"@lotus_xz_ctl"| XZ
    BLE -->|"@lotus_xz_ctl & WifiManager"| XZ
    MIC["4麦远场TDM (/dev/snd/pcmC0D1c)\ntinycap_wd + turenproc"] --> XZ
    XZ <-->|"WSS + Opus + MCP JSON-RPC 2.0"| CLOUD["小智云端 / 自建服务"]
    XZ -->|"ILedService + AW9523B RGB"| LED["顶部 5 颗全彩灯环"]
    XZ -->|"IBluetooth Binder"| BT["MtkBluetooth (A2DP Sink)"]
```

---

## 四、开发者从源码构建与调试

构建脚本自动检测本地便携 `tools/` 或系统 PATH / `ANDROID_HOME`（Go 1.23+、JDK 11/17、`d8`、`aapt2`、`android.jar`），并已配置 [.github/workflows/release.yml](.github/workflows/release.yml) 打 Tag 自动发版。

- **原生 Opus 库准备**：将 32 位 `armeabi-v7a` 的 `libopus.so`、`libapp.so`、`libc++_shared.so`（来自开源 `douo/xiaozhi-android` v0.0.1）放到 `app/libs/`（GitHub Actions CI 会自动拉取）。
- **原厂语音包**：无需手动提取，`LotusXiaozhi` 首次启动会在音箱本机自动从 `/system/priv-app/Ad107System/Ad107System.apk` 解压。
- **本地连接配置**：可复制 `.env.example` 为 `.env.local` 填入 Wi-Fi ADB 地址（USB 模式无需配置会自动识别）。

```bash
# 1. 编译全合一 dist/LotusSuite.apk
./scripts/build.sh

# 2. 单 APK 一键安装并重启服务验证
./scripts/install.sh            # USB ADB
./scripts/install.sh --wifi     # Wi-Fi ADB

# 3. 现场生成内嵌最新 APK 的 boot 底座镜像并刷入
./scripts/flash_boot.sh         # Preloader 首次刷机
./scripts/flash_boot.sh --adb   # 已有 Root ADB 时快速更新 boot

# 4. 查看运行日志、蓝牙、电量、存储空间
./scripts/logs.sh               # 一键状态快照
./scripts/logs.sh -f            # 实时跟踪 xiaozhi.log

# 5. 投屏虚拟桌面（自动唤醒并保持亮屏）或本地打开蓝牙网页控制台
./scripts/scrcpy.sh
./scripts/serve_web.sh
```

远程模拟按键指令（无需碰音箱）：

```bash
adb -s "$LOTUS_ADB_SERIAL" shell '/data/local/lotus-ai/lotus_keyd -send TOGGLE'
adb -s "$LOTUS_ADB_SERIAL" shell '/data/local/lotus-ai/lotus_keyd -send BT_TOGGLE'
adb -s "$LOTUS_ADB_SERIAL" shell '/data/local/lotus-ai/lotus_keyd -send BT_DISCONNECT'
```

### 仓库目录结构

```text
lotus-se-xiaozhi/
├── README.md                              # 项目首页（简介与极速上手）
├── GUIDE.md                               # 本文件（详细使用、架构与开发手册）
├── LICENSE                                # MIT 开源协议
├── .env.example                           # 本地 ADB/Wi-Fi 配置模板
├── .github/
│   ├── lotus-se.jpg                       # 主图
│   └── workflows/{release,pages}.yml      # 自动构建发版 & 自动部署 Pages
├── app/                                   # 【全合一 APK 源码】编出唯一产物 dist/LotusSuite.apk
│   ├── AndroidManifest.xml
│   ├── java/                              # com.lotus.home.* + lotus.* + info.dourok.voicebot.*
│   ├── keyd/lotus_keyd.go                 # Go ARMv7 按键守护进程 (-> liblotus_keyd.so)
│   └── stubs/                             # 编译期精简 Android Framework Stub
├── boot/                                  # 【boot 底座脚本】由 patch_boot.sh 现场注入 ramdisk
│   ├── init.lotus.rc.snippet              # init.rc 自启配置块
│   └── sbin/{lotus_early,lotus_bt,lotus_bootstrap,lotus_xiaozhi,lotus_keyd}.sh
├── scripts/                               # 【电脑端脚本】macOS / Linux / Windows 全平台
│   ├── build.sh                           # 编译打包全合一 dist/LotusSuite.apk
│   ├── patch_boot.sh                      # 零依赖 boot.img 补丁器（支持内嵌 APK）
│   ├── flash_boot.sh                      # 一键备份原厂 boot、打补丁并刷入
│   ├── install.sh                         # 一键通过 ADB 安装/升级 LotusSuite.apk
│   ├── {logs,scrcpy,serve_web}.sh         # 状态日志 / 防息屏投屏 / 本地蓝牙网页服务
│   └── lotus.ps1                          # Windows 原生 PowerShell 一体化助手（带中文菜单）
└── web/index.html                         # 【网页控制台】单文件纯静态 Web Bluetooth 页面
```

---

## 五、恢复原厂与救砖（100% 可逆）

由于改造过程**从未修改 `/system` 分区**，随时可以一键恢复出厂状态：

```bash
# 1. 有 Root ADB 时：重新启用原厂应用并刷回备份的 backup/boot.img
adb push backup/boot.img /data/local/tmp/boot_stock.img
adb shell '
pm enable com.cmcc.loudspeaker
pm enable com.waterworld.mobiledm
pm enable com.rokid.cloudengine
pm enable com.rokid.cloudappclient
rm -rf /data/local/lotus-ai
pm uninstall com.lotus.home 2>/dev/null || true
dd if=/data/local/tmp/boot_stock.img of=/dev/block/platform/bootdevice/by-name/boot bs=4096 && sync && reboot
'

# 2. 无法进系统时：通过 mtkclient 直接刷回原厂 boot（macOS 附加 --stock --serialport=DETECT）
mtk w boot ./backup/boot.img
```
