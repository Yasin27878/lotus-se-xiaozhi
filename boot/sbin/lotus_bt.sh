#!/system/bin/sh
export PATH=/sbin:/vendor/bin:/system/sbin:/system/bin:/system/xbin

# 1. Guarantee BOTH USB ADB and Wi-Fi ADB :5555
echo 0 > /sys/devices/platform/mt_usb/portmode 2>/dev/null
echo 1 > /sys/class/udc/musb-hdrc/device/cmode 2>/dev/null
setprop sys.usb.charging no
setprop service.adb.tcp.port 5555
setprop persist.adb.tcp.port 5555
setprop persist.sys.usb.config adb
setprop sys.usb.config none
sleep 1
setprop sys.usb.config adb
stop adbd 2>/dev/null
sleep 1
start adbd 2>/dev/null

# 2. Immediately stop wake-word daemon & noisy MTK loggers
for svc in turenproc mobile_log_d met_log_d emdlogger1; do
    stop "$svc" 2>/dev/null
done
killall turenproc 2>/dev/null
