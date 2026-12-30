#!/usr/bin/env bash
# Read-only: prints what decides how tinyasr can run on a device, on its CPU and on its Qualcomm NPU (Hexagon HTP).
# Usage (Git Bash):  bash scripts/probe_npu.sh [adb-serial]
export MSYS_NO_PATHCONV=1
adb ${1:+-s "$1"} shell '
echo "== device"; getprop ro.product.manufacturer; getprop ro.product.model
echo "android $(getprop ro.build.version.release) (sdk $(getprop ro.build.version.sdk)), abis $(getprop ro.product.cpu.abilist)"
echo "== soc (model, soc_id)"; getprop ro.soc.manufacturer; getprop ro.soc.model; cat /sys/devices/soc0/soc_id 2>/dev/null
echo "== cpu (core, capacity, max kHz)"
for c in /sys/devices/system/cpu/cpu[0-9]*; do echo "$(basename $c) $(cat $c/cpu_capacity 2>/dev/null) $(cat $c/cpufreq/cpuinfo_max_freq 2>/dev/null)"; done
grep -m1 Features /proc/cpuinfo
echo "== ram"; grep -E "MemTotal|MemAvailable" /proc/meminfo
echo "== npu libs an app may load (public.libraries)"; grep -h -i -E "cdsprpc|qnn|snpe" /vendor/etc/public.libraries*.txt 2>/dev/null
echo "== vendor npu libs"; ls /vendor/lib64 2>/dev/null | grep -i -E "cdsprpc|qnn|snpe"
echo "== hexagon htp skels (arch = the vNN)"; ls /vendor/lib/rfsa/adsp /vendor/dsp/cdsp 2>/dev/null | grep -i -E "qnnhtp|htp" | sort -u
'
