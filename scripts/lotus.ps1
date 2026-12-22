<#
.SYNOPSIS
    和家小荷 Lotus SE Windows 原生一体化工具（PowerShell，无需 Git Bash）

.DESCRIPTION
    支持中文交互菜单（直接运行 .\scripts\lotus.ps1）或命令行子命令：
      .\scripts\lotus.ps1 flash                 # 首次 Preloader 备份原厂 boot、打补丁并刷入
      .\scripts\lotus.ps1 flash -Adb            # 已有 Root ADB 时快速更新 boot 底座
      .\scripts\lotus.ps1 install               # 单 APK 安装 / 升级（自动识别 USB ADB）
      .\scripts\lotus.ps1 install -Wifi         # 通过 Wi-Fi ADB 无线升级
      .\scripts\lotus.ps1 logs                  # 查看状态快照与日志（加 -Follow 实时跟踪）
      .\scripts\lotus.ps1 scrcpy                # 打开虚拟桌面（自动唤醒并防息屏）
      .\scripts\lotus.ps1 web                   # 本地打开 Web Bluetooth 蓝牙控制台

    如遇 PowerShell 执行策略拦截，运行：
      powershell -ExecutionPolicy Bypass -File .\scripts\lotus.ps1
#>
[CmdletBinding()]
param(
    [Parameter(Position = 0)]
    [ValidateSet("", "flash", "install", "logs", "scrcpy", "web", "patch", "help")]
    [string]$Action = "",

    [switch]$Wifi,
    [switch]$Adb,
    [switch]$Follow,
    [switch]$NoApk,
    [string]$Serial = "",
    [string]$Apk = "",
    [int]$Port = 8765
)

$ErrorActionPreference = "Stop"
$RootDir = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path

# Load .env.local if present
$EnvCfg = @{}
$EnvFile = Join-Path $RootDir ".env.local"
if (Test-Path $EnvFile) {
    Get-Content $EnvFile -Encoding UTF8 | ForEach-Object {
        $line = $_.Trim()
        if ($line -and -not $line.StartsWith("#") -and $line.Contains("=")) {
            $kv = $line.Split("=", 2)
            $EnvCfg[$kv[0].Trim()] = $kv[1].Trim().Trim('"').Trim("'")
        }
    }
}

function Find-Python3 {
    foreach ($cmd in @("python", "python3")) {
        $exe = Get-Command $cmd -ErrorAction SilentlyContinue
        if ($exe) {
            try {
                & $exe.Source -c "import sys; raise SystemExit(0 if sys.version_info >= (3, 7) else 1)" 2>$null
                if ($LASTEXITCODE -eq 0) { return @($exe.Source) }
            } catch {}
        }
    }
    $py = Get-Command "py" -ErrorAction SilentlyContinue
    if ($py) {
        try {
            & $py.Source -3 -c "import sys; raise SystemExit(0 if sys.version_info >= (3, 7) else 1)" 2>$null
            if ($LASTEXITCODE -eq 0) { return @($py.Source, "-3") }
        } catch {}
    }
    throw "未找到 Python 3.7+，请先安装 Python 3 并勾选 Add to PATH。"
}

function Invoke-Py([string[]]$PyCmd, [string[]]$PyArgs) {
    $exe = $PyCmd[0]
    $prefix = if ($PyCmd.Length -gt 1) { $PyCmd[1..($PyCmd.Length - 1)] } else { @() }
    & $exe @prefix @PyArgs
    if ($LASTEXITCODE -ne 0) { throw "Python 执行失败 (exit=$LASTEXITCODE)" }
}

function Resolve-AdbSerial {
    if ($Serial) { return $Serial }
    if ($Wifi -and $EnvCfg.ContainsKey("LOTUS_WIFI_SERIAL") -and $EnvCfg["LOTUS_WIFI_SERIAL"]) {
        return $EnvCfg["LOTUS_WIFI_SERIAL"]
    }
    if (-not $Wifi -and $EnvCfg.ContainsKey("LOTUS_ADB_SERIAL") -and $EnvCfg["LOTUS_ADB_SERIAL"]) {
        return $EnvCfg["LOTUS_ADB_SERIAL"]
    }
    $adb = Get-Command "adb" -ErrorAction SilentlyContinue
    if (-not $adb) { throw "未找到 adb 命令，请安装 Android Platform-Tools 并加入 PATH。" }
    $lines = (& adb devices) -split "`r?`n" | Select-Object -Skip 1
    $usb = $null; $any = $null
    foreach ($l in $lines) {
        if ($l -match "^(\S+)\s+device\b") {
            $id = $Matches[1]
            if (-not $any) { $any = $id }
            if ($id -notmatch ":" -and -not $usb) { $usb = $id }
        }
    }
    if ($usb) { return $usb }
    if ($any) { return $any }
    throw "未检测到已连接的 ADB 设备。请检查 USB 连接，或在 .env.local 中配置序列号 / 传入 -Serial。"
}

function Invoke-PatchBoot([string]$InBoot, [string]$OutBoot, [string]$ApkPath, [bool]$SkipApk) {
    $pyCmd = Find-Python3
    $patchSh = Join-Path $RootDir "scripts\patch_boot.sh"
    $raw = Get-Content -Path $patchSh -Raw -Encoding UTF8
    $m = [regex]::Match($raw, "(?s)<<'PYEOF'\r?\n(.*?)\r?\nPYEOF")
    if (-not $m.Success) { throw "无法从 scripts\patch_boot.sh 提取补丁逻辑。" }

    $tmpPy = Join-Path ([System.IO.Path]::GetTempPath()) "lotus_patch_boot_$([guid]::NewGuid().ToString('N')).py"
    try {
        [System.IO.File]::WriteAllText($tmpPy, $m.Groups[1].Value, [System.Text.UTF8Encoding]::new($false))
        $argsList = @($tmpPy, $RootDir, $InBoot, $OutBoot)
        if ($SkipApk) {
            $argsList += "--no-apk"
        } elseif ($ApkPath) {
            $argsList += @("--apk", $ApkPath)
        }
        Invoke-Py $pyCmd $argsList
    } finally {
        Remove-Item -Path $tmpPy -Force -ErrorAction SilentlyContinue
    }
}

function Invoke-Mtk([string[]]$MtkArgs) {
    $venvPy = Join-Path $RootDir "venv\Scripts\python.exe"
    $mtkPy = Join-Path $RootDir "mtkclient\mtk.py"
    if ((Test-Path $venvPy) -and (Test-Path $mtkPy)) {
        & $venvPy $mtkPy @MtkArgs
    } elseif (Get-Command "mtk" -ErrorAction SilentlyContinue) {
        & mtk @MtkArgs
    } elseif (Test-Path $mtkPy) {
        $pyCmd = Find-Python3
        Invoke-Py $pyCmd (@($mtkPy) + $MtkArgs)
        return
    } else {
        throw "未找到 mtkclient。请先安装 https://github.com/bkerler/mtkclient（详见 README.md）。"
    }
    if ($LASTEXITCODE -ne 0) { throw "mtkclient 执行失败 (exit=$LASTEXITCODE)" }
}

function Do-Flash {
    $apkFile = if ($Apk) { $Apk } else { Join-Path $RootDir "dist\LotusSuite.apk" }
    $backupDir = Join-Path $RootDir "backup"
    $workDir = Join-Path $RootDir "work"
    New-Item -ItemType Directory -Force -Path $backupDir, $workDir | Out-Null
    $stockBoot = Join-Path $backupDir "boot.img"
    $outBoot = Join-Path $workDir "boot_patched.img"

    if (-not $NoApk -and -not (Test-Path $apkFile)) {
        throw "未找到 $apkFile，请先从 Releases 下载或编译 LotusSuite.apk。"
    }

    if ($Adb) {
        $dev = Resolve-AdbSerial
        if ($dev -match ":") { & adb connect $dev | Out-Null }
        if (-not (Test-Path $stockBoot)) {
            Write-Host "==> 备份当前 boot 分区到 $stockBoot ..." -ForegroundColor Cyan
            & adb -s $dev shell "dd if=/dev/block/platform/bootdevice/by-name/boot of=/data/local/tmp/boot_dump.img bs=4096"
            & adb -s $dev pull /data/local/tmp/boot_dump.img $stockBoot
            & adb -s $dev shell "rm -f /data/local/tmp/boot_dump.img"
        }
        Invoke-PatchBoot $stockBoot $outBoot $apkFile $NoApk.IsPresent
        Write-Host "==> 推送并刷入 $outBoot 到 $dev ..." -ForegroundColor Cyan
        & adb -s $dev push $outBoot /data/local/tmp/boot_patched.img
        & adb -s $dev shell "dd if=/data/local/tmp/boot_patched.img of=/dev/block/platform/bootdevice/by-name/boot bs=4096 && rm -f /data/local/tmp/boot_patched.img && sync && reboot"
        Write-Host "==> 刷入完成，音箱正在重启！等待约 45 秒即可自动完成初始化。" -ForegroundColor Green
        return
    }

    if (-not (Test-Path $stockBoot)) {
        Write-Host "==> [1/3] 备份原厂 boot 分区 -> $stockBoot" -ForegroundColor Cyan
        Write-Host "    请确保音箱彻底关机（或拔插电池），不按任何按键，插入 Type-C 数据线..." -ForegroundColor Yellow
        Invoke-Mtk @("r", "boot", $stockBoot)
    } else {
        Write-Host "==> [1/3] 已有原厂备份，直接复用: $stockBoot" -ForegroundColor Cyan
    }

    Write-Host "==> [2/3] 现场修补 boot ramdisk（内嵌 LotusSuite.apk）..." -ForegroundColor Cyan
    Invoke-PatchBoot $stockBoot $outBoot $apkFile $NoApk.IsPresent

    Write-Host "==> [3/3] 刷入 $outBoot -> boot 分区" -ForegroundColor Cyan
    Write-Host "    请断电重插 Type-C 数据线触发 Preloader 握手..." -ForegroundColor Yellow
    Invoke-Mtk @("w", "boot", $outBoot)

    Write-Host ""
    Write-Host "==> 全部完成！拔线开机等待约 45 秒，音箱将自动完成装机并开启蓝牙。" -ForegroundColor Green
    Write-Host "    随后打开微信「安信可蓝牙配网」小程序或本项目的 web\index.html 即可配网！" -ForegroundColor Green
}

function Do-Install {
    $apkFile = if ($Apk) { $Apk } else { Join-Path $RootDir "dist\LotusSuite.apk" }
    if (-not (Test-Path $apkFile)) {
        throw "未找到 $apkFile，请先从 Releases 下载 LotusSuite.apk。"
    }
    $dev = Resolve-AdbSerial
    if ($dev -match ":") { & adb connect $dev | Out-Null }

    Write-Host "==> 目标设备: $dev" -ForegroundColor Cyan
    Write-Host "==> 安装全合一 APK: $apkFile" -ForegroundColor Cyan
    & adb -s $dev shell "stop lotus_keyd 2>/dev/null || true; stop lotus_xiaozhi 2>/dev/null || true"
    & adb -s $dev install -r -d $apkFile
    if ($LASTEXITCODE -ne 0) { throw "adb install 失败" }

    Write-Host "==> 配置权限、桌面、白名单并重启服务..." -ForegroundColor Cyan
    $setupCmd = @'
mkdir -p /data/local/lotus-ai/sounds /data/local/lotus-ai/libs
if [ ! -f /data/local/lotus-ai/.stock_disabled ]; then
    pm disable com.cmcc.loudspeaker 2>/dev/null || true
    pm disable com.waterworld.mobiledm 2>/dev/null || true
    pm disable com.rokid.cloudengine 2>/dev/null || true
    pm disable com.rokid.cloudappclient 2>/dev/null || true
    locksettings set-disabled true 2>/dev/null || true
    touch /data/local/lotus-ai/.stock_disabled
fi
pm grant com.lotus.home android.permission.ACCESS_COARSE_LOCATION 2>/dev/null || true
pm grant com.lotus.home android.permission.ACCESS_FINE_LOCATION 2>/dev/null || true
dumpsys deviceidle whitelist +com.lotus.home >/dev/null 2>&1 || true
cmd package set-home-activity com.lotus.home/.MainActivity 2>/dev/null || true
APK_INSTALLED="$(ls -1t /data/app/com.lotus.home-*/base.apk 2>/dev/null | head -n 1)"
LIB_DIR="$(dirname "$APK_INSTALLED")/lib/arm"
if [ -f /sbin/lotus_keyd.sh ]; then
    rm -f /data/local/lotus-ai/lotus_keyd
    ln -sf "$LIB_DIR/liblotus_keyd.so" /data/local/lotus-ai/lotus_keyd
else
    cp "$LIB_DIR/liblotus_keyd.so" /data/local/lotus-ai/lotus_keyd
    chmod 755 /data/local/lotus-ai/lotus_keyd
    cp "$LIB_DIR/libc++_shared.so" "$LIB_DIR/libopus.so" "$LIB_DIR/libapp.so" /data/local/lotus-ai/libs/
    cp "$APK_INSTALLED" /data/local/lotus-ai/lotus_xiaozhi.dex
    chmod 644 /data/local/lotus-ai/lotus_xiaozhi.dex
fi
rm -rf /data/local/lotus-ai/oat/*
: > /data/local/lotus-ai/xiaozhi.log
am start-foreground-service -n com.lotus.home/.BleConfigService >/dev/null 2>&1 || true
start lotus_xiaozhi
start lotus_keyd
'@ -replace "`r`n", "`n"
    & adb -s $dev shell $setupCmd
    Start-Sleep -Seconds 5
    Write-Host "==> 启动验证:" -ForegroundColor Green
    & adb -s $dev shell 'echo "lotus_xiaozhi=$(getprop init.svc.lotus_xiaozhi) lotus_keyd=$(getprop init.svc.lotus_keyd) bt_mute=$(getprop persist.sys.bt.is.mute)"; tail -n 15 /data/local/lotus-ai/xiaozhi.log'
}

function Do-Logs {
    $dev = Resolve-AdbSerial
    if ($dev -match ":") { & adb connect $dev | Out-Null }
    if ($Follow) {
        & adb -s $dev shell "tail -f /data/local/lotus-ai/xiaozhi.log"
    } else {
        $cmd = @'
echo "=== Services ==="
echo "lotus_xiaozhi=$(getprop init.svc.lotus_xiaozhi) lotus_keyd=$(getprop init.svc.lotus_keyd) bt_mute=$(getprop persist.sys.bt.is.mute)"
echo "=== Battery ==="
echo "capacity=$(cat /sys/class/power_supply/battery/capacity 2>/dev/null)% status=$(cat /sys/class/power_supply/battery/status 2>/dev/null)"
echo "=== Storage (/data) ==="
df -h /data
echo "=== Recent Xiaozhi Log ==="
tail -n 30 /data/local/lotus-ai/xiaozhi.log
'@ -replace "`r`n", "`n"
        & adb -s $dev shell $cmd
    }
}

function Do-Scrcpy {
    $dev = Resolve-AdbSerial
    if ($dev -match ":") { & adb connect $dev | Out-Null }
    & adb -s $dev shell "input keyevent 224" | Out-Null
    & scrcpy -s $dev -w --window-title "Lotus SE"
}

function Do-Web {
    $pyCmd = Find-Python3
    $webDir = Join-Path $RootDir "web"
    Write-Host "==> 启动本地蓝牙控制台: http://localhost:$Port" -ForegroundColor Cyan
    Write-Host "    请使用 Chrome / Edge 打开，按 Ctrl+C 停止。" -ForegroundColor Yellow
    Invoke-Py $pyCmd @("-m", "http.server", "$Port", "--bind", "127.0.0.1", "--directory", $webDir)
}

if (-not $Action) {
    Write-Host ""
    Write-Host "=========================================" -ForegroundColor Cyan
    Write-Host "   和家小荷 Lotus SE · Windows 助手" -ForegroundColor Cyan
    Write-Host "=========================================" -ForegroundColor Cyan
    Write-Host "  1. 首次刷入 boot 底座（MTK Preloader，含全自动装机）"
    Write-Host "  2. 安装 / 升级单个 LotusSuite.apk（USB ADB）"
    Write-Host "  3. 安装 / 升级单个 LotusSuite.apk（Wi-Fi ADB）"
    Write-Host "  4. 查看音箱运行状态与日志"
    Write-Host "  5. 打开虚拟屏投屏（scrcpy，自动唤醒防息屏）"
    Write-Host "  6. 本地启动 Web Bluetooth 蓝牙配网与控制台"
    Write-Host "  0. 退出"
    Write-Host ""
    $choice = Read-Host "请输入编号"
    switch ($choice) {
        "1" { Do-Flash }
        "2" { Do-Install }
        "3" { $Wifi = $true; Do-Install }
        "4" { Do-Logs }
        "5" { Do-Scrcpy }
        "6" { Do-Web }
        default { Write-Host "已退出。" }
    }
    exit 0
}

switch ($Action) {
    "flash"   { Do-Flash }
    "install" { Do-Install }
    "patch"   {
        $apkFile = if ($Apk) { $Apk } else { Join-Path $RootDir "dist\LotusSuite.apk" }
        Invoke-PatchBoot (Join-Path $RootDir "backup\boot.img") (Join-Path $RootDir "work\boot_patched.img") $apkFile $NoApk.IsPresent
    }
    "logs"    { Do-Logs }
    "scrcpy"  { Do-Scrcpy }
    "web"     { Do-Web }
    default   { Get-Help $MyInvocation.MyCommand.Path -Detailed }
}
