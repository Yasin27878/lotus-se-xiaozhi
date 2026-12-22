# 和家小荷 Lotus SE 改造工程（小智 AI + 蓝牙音箱双模）

<p align="center">
  <img src=".github/lotus-se.jpg" alt="中国移动和家小荷 Lotus SE 智能音箱" width="560" />
</p>

将中国移动**和家小荷智能音箱（Lotus SE / 主板型号 `AD107-05B-M`）**改造成独立运行的 **小智 AI（`xiaozhi.me`）+ 通用蓝牙 A2DP Sink 音箱**：

- **一次刷底座 + 单 APK 全合一（`LotusSuite.apk`）**：只需通过 MTK Preloader 刷一次 **~9 MB** 的修补版 `boot`（内嵌 `LotusSuite.apk`），开机 45 秒内**全自动完成**禁用原厂服务、安装全合一 APK、本机提取原厂中文语音包并开启蓝牙待配网；**后续升级与功能扩展只需更新 1 个 `LotusSuite.apk`**，无需再刷机。
- **双协议蓝牙配网（支持乐鑫「EspBlufi」微信小程序）**：内置 **ESP BluFi v1.3 标准协议（`0xFFFF` / `0xFF01` / `0xFF02`，含 DH + MD5 + AES-128-CFB 加密）**，Android 与 **iPhone 均可用微信「EspBlufi」小程序直接扫码配网**；同时并存 **Web Bluetooth 全功能控制台**（[web/index.html](web/index.html)，单文件静态页，可托管到 Cloudflare Pages / EdgeOne Pages / GitHub Pages 或本地离线打开）。
- **原厂级 4 麦远场拾音**：绕过 Android 悬空模拟麦底噪坑，直接采集 `pcmC0D1c` 8-slot TDM 远场 4 麦阵列（精准 16kHz + 预缓冲环形队列），按下即说、响应迅速。
- **插电 / 电池智能双模式 + 离线「小智小智」语音唤醒**：通过无损 `mount -o bind` 复用原厂 Rokid 4 麦离线语音唤醒引擎（`turenproc`，100% 离线），将唤醒词替换为 **「小智小智」**。默认「自动双模式」：插电自动开启免按键唤醒；拔电 5 秒后自动停止唤醒引擎恢复 Linux Deep Sleep 深度休眠，支持任意实体键唤醒（实测 Wi-Fi 常连断电 **19h 18m 仅掉电 11%**、**99.0% 深度休眠**，纯待机约 **5 天**）。
- **小智官方 MCP 语音控硬件**：语音直接调音量、开关/断开蓝牙、点播 TF 卡/内置音乐、开关 4G 基带、调 1670 万色全彩 RGB 灯环、切换供电唤醒模式、查电量与关机重启。
- **独立蓝牙音箱 + 省电休眠**：支持 A2DP Sink 高品质播放、电池模式断连自动休眠、25 秒换设备防回连冷却、新设备配对自动切入，并与小智对话自动静音互斥。
- **本地 TF 内存卡 / 内置音乐播放**：兼容原厂 TF 卡 `/Music`、`/Story` 目录及全卡递归，支持 MP3/FLAC/WAV/M4A/AAC/OGG/OPUS，插拔 TF 卡自动播报原厂中文语音提示。
- **专属无屏控制中心桌面（`LotusHome`）**：集成在 `LotusSuite.apk` 中，彻底替代原厂常亮动画页 `FallbackHome`（消除 `FLAG_KEEP_SCREEN_ON` 锁），`scrcpy` 投屏即达控制中心。
- **100% 无损可逆**：全程 **0 字节修改 `/system` 分区**，原厂语音包于设备本机自动提取（仓库不含任何原厂版权音频或内核镜像），随时可一键刷回原厂 `backup/boot.img`。

---

## 开源用户 2 步极速上手（无需编译环境）

> 从 [GitHub Releases](https://github.com/Yasin27878/lotus-se-xiaozhi/releases) 下载 `lotus-se-xiaozhi-vX.Y.Z.zip` 解压即可（内含预编译 `dist/LotusSuite.apk`、纯 Python 补丁器 `scripts/patch_boot.sh` 与一键脚本）。

### 第 1 步：一次刷入统一底座 `boot`（约 1 分钟）

确保本机已安装 Python 3 与 [mtkclient](https://github.com/bkerler/mtkclient)（macOS 脚本会自动加 `--stock --serialport=DETECT` 走 Preloader 串口），音箱**彻底关机（或拔插一次电池）**，**不按任何按键**连接 Type-C 数据线：

```bash
# macOS / Linux / Windows Git Bash:
./scripts/flash_boot.sh

# Windows PowerShell（无需装 Git Bash，直接运行 .\scripts\lotus.ps1 也有中文菜单）:
powershell -ExecutionPolicy Bypass -File .\scripts\lotus.ps1 flash
```

该脚本会自动完成 3 件事：
1. 将你音箱自己的原厂 `boot` 备份到 `backup/boot.img`（绝不覆盖已有备份）。
2. 调用零依赖脚本 `scripts/patch_boot.sh`，现场把启动脚本与 `dist/LotusSuite.apk` 焊进你自己的 `boot` ramdisk，生成 `work/boot_patched.img`（~9 MB，远小于 24 MB 分区上限）。
3. 将 `work/boot_patched.img` 刷入 `boot` 分区。

刷完拔线开机，**等待约 45 秒**：音箱首次启动会自动禁用 4 个原厂服务、安装 `LotusSuite.apk`、从本机 `/system` 提取 15 个原厂中文语音提示、设为默认桌面并开启蓝牙待配网。

> 若你的音箱此前已有 Root ADB，只需执行 `./scripts/flash_boot.sh --adb` 即可 2 秒完成底座升级。

### 第 2 步：蓝牙配网 & 绑定小智（任选一种）

#### 方式 A：微信小程序蓝牙配网（推荐，iPhone / 安卓通杀，不依赖外网）
1. 确认音箱蓝牙已开启（休眠时按一下机身**静音键**即可唤醒蓝牙并确保配网服务在线；**无需在手机系统设置里先手动连蓝牙**）。
2. 打开微信搜索支持 BluFi 协议的配网小程序（推荐 **安信可蓝牙配网小程序**，可直接搜到 `小荷AI音箱-xxxx`；注：乐鑫早期官方小程序「ESP Config」若写死 `BLUFI` 前缀过滤则需选择可关闭过滤的小程序或 App `EspBluFi`）。
3. 列表选中 **`小荷AI音箱-xxxx`** → 输入家里 Wi-Fi 名称与密码并发送（音箱会播报原厂中文「正在连接网络 → 网络连接成功」提示音）。

#### 方式 B：Web Bluetooth 全功能网页控制台（配网 + 激活码 + 遥控 + 灯环 + 换自建服务器）
- **在线直达**：直接用 Chrome / Edge（安卓或电脑，iOS 用 Bluefy）打开 **[和家小荷在线蓝牙控制台](https://yasin27878.github.io/lotus-se-xiaozhi/)**。
- **离线 / 国内加速**：若访问 GitHub Pages 较慢，可本地执行 `./scripts/serve_web.sh`（Windows 跑 `.\scripts\lotus.ps1 web`）后打开 `http://localhost:8765`，或把单文件 [web/index.html](web/index.html) 拖到 Cloudflare Pages / 腾讯云 EdgeOne Pages。
- 点「蓝牙连接小荷音箱」→ 可直接扫描连 Wi-Fi、查看/复制 6 位激活码、修改自建小智服务器地址、调节全彩灯环与供电模式。

### 绑定小智（获取 6 位激活码 & 切换自建服务器）

音箱首次启动已**自动随机生成唯一 `device_id` / `client_id`**（存放在 `/data/local/lotus-ai/config.properties`），连上 Wi-Fi 后有 **3 种方式获取 6 位绑定验证码**：

1. **直接听音箱读出来（推荐，零工具）**：配完网后按一下机身**语音键 (`MENU`)**（或插电时喊 **「小智小智」**）随便说句「你好」，小智官方服务器会自动通过语音念出 **6 位数字验证码**；打开 [xiaozhi.me](https://xiaozhi.me) 控制台 → 添加设备输入验证码即绑定生效。
2. **蓝牙网页控制台直接看 + 一键复制**：打开 **[在线蓝牙控制台](https://yasin27878.github.io/lotus-se-xiaozhi/)**（或本地 [web/index.html](web/index.html)）蓝牙连接音箱 → 切到 **「小智与系统」** → 点 **「刷新激活码」**，页面顶部会高亮显示 6 位码及「复制」按钮。
3. **BluFi 自定义数据 / ADB 日志**：通过 BluFi 小程序自定义数据发送 `ACT_CODE` 可直接返回含 `activation_code` 的 JSON；或在电脑运行 `./scripts/logs.sh` 查看 `ACTIVATION CODE` 日志行。

> **切换自建小智服务器（`xiaozhi-esp32-server`）**：在 [web/index.html](web/index.html) 的「小智与系统」页直接修改 `ota_url` 与 `ws_url` 保存，或直接编辑音箱上的 `/data/local/lotus-ai/config.properties` 后重启服务。

---

## 后续升级（不再需要刷机！）

底座只需刷一次。后续发布新版本或插件，只需下载新版 **`LotusSuite.apk`** 执行一条命令（支持 USB 或 Wi-Fi ADB）：

```bash
# macOS / Linux / Windows Git Bash:
./scripts/install.sh              # USB 自动识别设备并一键升级
./scripts/install.sh --wifi       # 通过 Wi-Fi ADB 无线升级

# Windows PowerShell:
powershell -ExecutionPolicy Bypass -File .\scripts\lotus.ps1 install
powershell -ExecutionPolicy Bypass -File .\scripts\lotus.ps1 install -Wifi
```

---

## 系统架构（一次刷底座 + 单 APK 全合一）

```mermaid
flowchart LR
    BOOT["boot 底座 (~9MB)\nlotus_early / lotus_bt / lotus_bootstrap"] -->|"首次开机自动安装"| APK["LotusSuite.apk (~1.5MB 全合一)"]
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

## 硬件与设备信息

| 项目 | 规格 / 当前值 |
| :--- | :--- |
| 设备型号 | 中国移动和家小荷 **Lotus SE**（主板 `AD107-05B-M`） |
| 主控芯片 | MediaTek **MT6739V**（ARMv7 32-bit `armeabi-v7a`，无安全启动锁） |
| 内存 / 存储 | 512MB RAM / 4GB eMMC（USER 分区约 3.65GB） |
| 操作系统 | Android 8.1.0 Go（无物理屏，带 720×1280 虚拟屏可 `scrcpy` 投屏） |
| 麦克风 / 灯光 | 4 麦 TDM 远场阵列（`/dev/snd/pcmC0D1c`）+ 5 颗独立全彩 RGB 灯珠（AW9523B） |
| ADB 连接 | 支持 USB ADB 与 Wi-Fi ADB (`<DEVICE_IP>:5555`) 双通免认证 Root ADB |
| 蓝牙与配网 | 名称 `小荷AI音箱-xxxx`（A2DP Sink 音箱 + ESP BluFi v1.3 + Lotus BLE 控制双服务） |
| 小智云端绑定 | 首次运行自动生成随机唯一 `device_id` / `client_id` 写入 `/data/local/lotus-ai/config.properties` |

### 实测电池待机续航（自动双模式 / 电池省电态）

> 测试条件：5GHz Wi-Fi 常连（不休眠断网、保持按键秒唤与 Wi-Fi ADB 可达）、未插 SIM 卡（自动关闭 4G 射频）、蓝牙空闲自动休眠、自动停用离线语音唤醒，期间含 1 次按键语音查电交互。

| 指标 | 实测结果 | 说明 |
| :--- | :--- | :--- |
| 连续断电时长 | **19 小时 18 分 22 秒** | `00:11` 拔电至 `19:29` 接电，全程息屏 `19h 17m 52s` |
| 电量消耗 | **`100% → 89%`（掉电 11%）** | 平均约 **`0.57% / 小时`**；白天掉电步长约 `55m–1h22m / 1%` |
| Linux 深度休眠占比 | **99.0%** | 19 小时内 CPU 仅苏醒 `12 分 4 秒`（占比 `1.0%`） |
| 自研应用开销 | **接近 0%** | `com.lotus.home` 总 CPU `0.7s`、`lotus_keyd` `0.3s`，蓝牙自动休眠后 0 耗电 |
| 推算纯待机续航 | **约 5 天**（`4d 23h 30m`） | 系统 `batterystats` 步长估算（改造前未休眠状态仅约 15 小时） |

---

## 日常使用指南

### 1. 机身实体按键

| 按键 | 单击 | 双击 | 长按 |
| :--- | :--- | :--- | :--- |
| **电源键 (`POWER`)** | **播放 / 暂停本地音乐**<br>（空闲一键开播 TF 卡/内置音乐；播歌中暂停/继续） | **一键停止本地音乐** | **长按 2.5 秒：播报原厂关机音并安全关机**<br>（满 2.5s 立刻播报，听到即可松手；不触发 8s 硬件强制重启） |
| **语音键 (`MENU`)** | **零延迟唤醒小智** / 说话时打断重听 / 聆听中结束 | *(不设双击，保证零延迟唤醒)* | **长按 1.2 秒：强制结束小智对话并熄灯** |
| **静音键 (`MUTE`)** | **唤醒蓝牙并保持可发现**（未开时自动开启，同时恢复 BLE/BluFi 广播） | **开关蓝牙音箱模式**（原厂「蓝牙已打开 / 已关闭」） | **长按 1.2 秒：断开当前蓝牙设备**<br>（25 秒换设备冷却窗口） |
| **音量 + (`VOL+`)** | **音量增大** + RGB 音量灯条（支持快速连按） | *(不设双击)* | **长按 0.8 秒：下一首**<br>（本地播歌时切下一首；未播歌时增大音量） |
| **音量 - (`VOL-`)** | **音量减小** + RGB 音量灯条（支持快速连按） | *(不设双击)* | **长按 0.8 秒：上一首**<br>（本地播歌时切上一首；未播歌时减小音量） |

### 2. 顶部 RGB 灯环状态

| 灯效 | 含义 |
| :--- | :--- |
| 翠青绿呼吸光环（~1.2s 后熄灭） | 已插电 / 离线「小智小智」语音唤醒已就绪 |
| 暖橙色呼吸光环（~0.8s 后熄灭） | 已拔电 / 切入电池省电模式，即将进入深度休眠 |
| 翠绿光环（瞬亮） | 口令「小智小智」已唤醒（伴随清脆提示音，随后亮柔和橙黄光环开始聆听） |
| 白色跑马灯 | 正在连接小智服务器 / 小智思考中 |
| 柔和橙黄色常亮光环 | 正在聆听（回复完毕亮橙黄灯后支持连续多轮对话，夜间不刺眼） |
| 紫色柔和呼吸律动光环 | 小智正在播报回复 |
| 音量进度条（持续 1.5s） | 音量调节反馈（实体按键或小智语音调音量均同步） |
| 蓝灯闪烁（1.5s–2s） | 蓝牙已开启 / 蓝牙已连接成功 |
| 红灯闪烁（2.5s–3s） | 网络连接失败 / 电池低电量预警（15% / 10% / 5%） |
| 熄灭 | 空闲待机（插电待机或电池深度休眠均不常亮，夜间不刺眼） |

### 3. 小智语音控制（MCP 工具）

唤醒后直接对小智说话：
- **调节音量**：`「声音大一点」`、`「音量小一点」`、`「把音量调到 80%」`、`「静音」`
- **开关/切换蓝牙**：`「打开蓝牙」`、`「关闭蓝牙」`、`「断开蓝牙连接」`、`「切换蓝牙设备」`
- **音乐/故事播放（本地优先、云端兜底）**：`「播放晴天」`、`「随便放首歌」`、`「放个故事」`、`「下一首」`、`「单曲循环」`、`「内存卡里有哪些歌」`
- **4G 蜂窝基带开关**（`self.cellular.set_state`）：`「打开 4G 网络」`、`「关闭 4G 省电」`
- **电源与重启控制**（`self.power.control`）：`「关闭音箱 / 关机」`、`「重启音箱」`
- **全彩 RGB 灯环与蓝牙休眠设置**（`self.led.set_state` / `self.bt_sleep.set_timeout`）：`「把灯调成紫色」`、`「开个彩虹流光灯」`、`「关闭灯环」`、`「设置蓝牙 20 分钟自动休眠」`
- **供电与离线语音唤醒模式**（`self.power_mode.set`）：`「切换到自动双模式」`、`「强制开启语音唤醒」`、`「切换到电池省电模式」`
- **查设备状态**（`self.get_device_status`）：`「现在还有多少电」`、`「蓝牙开着吗」`、`「现在是什么供电模式」`

---

## 开发者从源码构建与调试

构建脚本自动检测本地便携 `tools/` 或系统 PATH / `ANDROID_HOME`（Go 1.23+、JDK 11/17、`d8`、`aapt2`、`android.jar`），并已配置 [GitHub Actions 自动发版流水线](.github/workflows/release.yml)。

首次本地开发前可复制 `.env.example` 为 `.env.local` 填入 Wi-Fi ADB 地址（USB 模式无需配置会自动发现设备）：

```bash
# 1. 编译全合一 LotusSuite.apk（含 LotusHome + EspBluFi + LotusXiaozhi + liblotus_keyd.so + Opus）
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

# 5. 投屏虚拟桌面（scrcpy，自动唤醒并保持亮屏）或本地打开 Web Bluetooth 控制台
./scripts/scrcpy.sh
./scripts/serve_web.sh
```

> **从源码编译所需原生 Opus 库**：将 32 位 `armeabi-v7a` 的 `libopus.so`、`libapp.so`、`libc++_shared.so`（来自开源 `douo/xiaozhi-android` v0.0.1）放到 `app/libs/`（CI 会自动拉取）。原厂中文语音提示 MP3 无需手动提取，`LotusXiaozhi` 首次启动会在设备本机自动从 `/system/priv-app/Ad107System/Ad107System.apk` 解压。

远程模拟按键指令（无需碰音箱）：

```bash
adb -s "$LOTUS_ADB_SERIAL" shell '/data/local/lotus-ai/lotus_keyd -send TOGGLE'
adb -s "$LOTUS_ADB_SERIAL" shell '/data/local/lotus-ai/lotus_keyd -send BT_TOGGLE'
adb -s "$LOTUS_ADB_SERIAL" shell '/data/local/lotus-ai/lotus_keyd -send BT_DISCONNECT'
```

---

## 目录结构

```text
lotus-se-xiaozhi/
├── README.md                              # 项目总览、极速上手、恢复原厂与开发指南
├── LICENSE                                # MIT 开源协议
├── .env.example                           # 本地 ADB/Wi-Fi 配置模板
├── .github/workflows/release.yml          # 打 Tag 自动编译 LotusSuite.apk 并打包 Release
├── app/                                   # 【全合一 APK 源码】编出唯一产物 dist/LotusSuite.apk
│   ├── AndroidManifest.xml
│   ├── java/
│   │   ├── com/lotus/home/                # LotusHome 桌面 + BleConfigService (Lotus BLE + EspBluFi v1.3)
│   │   ├── lotus/                         # LotusXiaozhi + LocalMusicPlayer + WsClient
│   │   └── info/dourok/voicebot/          # JNI Opus 编解码封装
│   ├── keyd/lotus_keyd.go                 # Go ARMv7 按键守护进程 (-> liblotus_keyd.so)
│   └── stubs/                             # 编译期精简 Android Framework Stub
├── boot/                                  # 【boot 底座脚本】由 patch_boot.sh 现场注入 ramdisk
│   ├── init.lotus.rc.snippet              # init.rc 自启配置块
│   └── sbin/{lotus_early,lotus_bt,lotus_bootstrap,lotus_xiaozhi,lotus_keyd}.sh
├── scripts/                               # 【电脑端脚本】编译 / 补丁 / 刷机 / 安装 / 日志 / 投屏
│   ├── build.sh                           # 编译打包全合一 dist/LotusSuite.apk
│   ├── patch_boot.sh                      # 零依赖 boot.img 补丁器（支持内嵌 APK）
│   ├── flash_boot.sh                      # 一键备份原厂 boot、打补丁并刷入
│   ├── install.sh                         # 一键通过 ADB 安装/升级 LotusSuite.apk
│   ├── {logs,scrcpy,serve_web}.sh         # 状态日志 / 防息屏投屏 / 本地蓝牙网页服务
│   └── lotus.ps1                          # Windows 原生 PowerShell 一体化助手（带中文菜单）
└── web/index.html                         # 【网页控制台】单文件纯静态 Web Bluetooth 配网与遥控
```

---

## 恢复原厂与救砖（100% 可逆）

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
