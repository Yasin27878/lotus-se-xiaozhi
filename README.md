# 和家小荷 Lotus SE · 小智 AI 改造工程

<p align="center">
  <img src=".github/lotus-se.jpg" alt="中国移动和家小荷 Lotus SE 智能音箱" width="560" />
</p>

<p align="center">
  <a href="https://blog.yasinyao.com/lotus-se-xiaozhi/"><b>🌐 在线蓝牙配网与控制台（Pages）</b></a>
  &nbsp;·&nbsp;
  <a href="https://github.com/Yasin27878/lotus-se-xiaozhi/releases"><b>📦 Releases 下载</b></a>
  &nbsp;·&nbsp;
  <a href="GUIDE.md"><b>📖 详细使用与开发手册</b></a>
</p>

将中国移动**和家小荷智能音箱（Lotus SE / MT6739V / 主板 `AD107-05B-M`）**无损改造成独立运行的 **小智 AI（`xiaozhi.me`）+ 通用蓝牙音箱 + 本地音乐播放器**。

---

## 核心功能

- **一次刷底座 + 单 APK 全合一（`LotusSuite.apk`）**：首次只需刷一次 ~9 MB `boot` 底座，开机 45 秒全自动装机并本机提取原厂中文语音包；**后续升级只需更新 1 个 APK**，无需再刷机。
- **双协议蓝牙配网（零门槛）**：同时支持 **[在线 Pages 蓝牙控制台](https://blog.yasinyao.com/lotus-se-xiaozhi/)** 与 **ESP BluFi v1.3 微信小程序**（推荐安信可蓝牙配网小程序，iPhone / 安卓通杀）。
- **原厂级 4 麦远场拾音 + 离线「小智小智」唤醒**：直采 `pcmC0D1c` 4 麦 TDM 阵列，无损复用原厂离线引擎实现「小智小智」免按键唤醒；默认自动双模式——**插电常开唤醒，拔电自动深度休眠**。
- **小智官方 MCP 语音控硬件**：语音直控音量、蓝牙开关/换设备、TF 卡与内置音乐点播、4G 蜂窝基带开关、1670 万色全彩 RGB 灯环、供电模式与关机重启。
- **独立蓝牙 A2DP 音箱 + 本地 TF 音乐**：支持高品质蓝牙播放、闲置自动休眠、25 秒换设备防回连冷却；支持 TF 卡 `/Music`、`/Story` 与全卡常见无损/主流音频格式。
- **100% 无损可逆**：0 字节修改 `/system` 分区，随时可一键刷回原厂 `backup/boot.img`。

---

## 2 步快速上手（免编译环境）

> 前往 **[GitHub Releases](https://github.com/Yasin27878/lotus-se-xiaozhi/releases)** 下载最新版 `lotus-se-xiaozhi-vX.Y.Z.zip` 解压即可。

### 第 1 步：一次刷入统一底座 `boot`

安装 Python 3 与 [mtkclient](https://github.com/bkerler/mtkclient)，音箱**彻底关机（或拔插一次电池）**、**不按任何按键**连接 Type-C 数据线：

```bash
# macOS / Linux / Windows Git Bash：
./scripts/flash_boot.sh

# Windows PowerShell（无需 Git Bash；直接运行 .\scripts\lotus.ps1 也有中文菜单）：
powershell -ExecutionPolicy Bypass -File .\scripts\lotus.ps1 flash
```

脚本会自动备份你的原厂 `boot.img`、现场打补丁内嵌 `LotusSuite.apk` 并刷入。刷完拔线开机**等待约 45 秒**，音箱会自动禁用原厂废弃服务、装好全合一 APK、提取原厂语音包并开启蓝牙待配网。

> 已有 Root ADB 的设备可直接 `./scripts/flash_boot.sh --adb` 快速更新底座。

### 第 2 步：蓝牙配网 & 绑定小智

无需在手机系统设置里先连蓝牙，任选以下一种方式配网：

- **方式 A（功能最全）**：打开 **[在线蓝牙配网与控制台（Pages）](https://blog.yasinyao.com/lotus-se-xiaozhi/)**（Chrome / Edge，iOS 用 Bluefy）→ 蓝牙连接 `小荷AI音箱-xxxx` → 扫描连 Wi-Fi → 切到「小智与系统」页一键复制 6 位激活码。
- **方式 B（微信直接配）**：打开微信搜索 **安信可蓝牙配网小程序** → 连接 `小荷AI音箱-xxxx` 发送 Wi-Fi 密码 → 连网成功后按机身**语音键 (`MENU`)** 随便说句「你好」，音箱会直接语音念出 **6 位绑定验证码**。

拿到 6 位验证码后，打开 **[xiaozhi.me](https://xiaozhi.me)** 控制台添加设备输入验证码即刻开聊！（支持在 Pages 网页里直接修改 `ota_url` / `ws_url` 切换自建小智服务器。）

---

## 后续升级（不再刷机）

下载新版 `LotusSuite.apk` 执行一条命令即可热更新（支持 USB 与 Wi-Fi ADB）：

```bash
# macOS / Linux / Windows Git Bash：
./scripts/install.sh              # USB 自动识别
./scripts/install.sh --wifi       # Wi-Fi 无线升级

# Windows PowerShell：
powershell -ExecutionPolicy Bypass -File .\scripts\lotus.ps1 install
powershell -ExecutionPolicy Bypass -File .\scripts\lotus.ps1 install -Wifi
```

---

## 详细手册

更多完整说明已整理至 **[GUIDE.md · 详细使用与开发手册](GUIDE.md)**：

- [机身 5 键操作表 & 顶部全彩灯环状态表](GUIDE.md#一日常使用指南)
- [小智 MCP 语音控制指令大全](GUIDE.md#3-小智语音控制mcp-硬件工具)
- [蓝牙配网、6 位激活码与自建小智服务器配置](GUIDE.md#二蓝牙配网与小智绑定详解)
- [硬件规格与单 APK 全合一系统架构](GUIDE.md#三硬件规格与系统架构)
- [开发者从源码编译、调试脚本与目录结构](GUIDE.md#四开发者从源码构建与调试)
- [100% 恢复原厂与救砖步骤](GUIDE.md#五恢复原厂与救砖100-可逆)
