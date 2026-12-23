#!/bin/sh
# Drives the app for turbo-emulator.yml: installs it, hands it the pack, runs Turbo on the CPU, then on the GPU.
set -e
P=com.clayra.app
D=/sdcard/Android/data/$P/files/models/hunyuan_turbo_any
mkdir -p /tmp/out
adb root; sleep 3; adb wait-for-device
adb shell cat /proc/meminfo | head -3
adb shell getprop ro.hardware.vulkan
adb shell pm list features | grep -i vulkan || true
adb install -g android/app/build/outputs/apk/github/release/app-github-release.apk
adb shell am start -W -n $P/com.triposr.mobile.MainActivity; sleep 8
adb shell mkdir -p $D
adb push /tmp/pack/. $D/ | tail -1
U=$(adb shell stat -c %U /sdcard/Android/data/$P/files | tr -d '\r')
adb shell chown -R "$U" "/data/media/0/Android/data/$P/files/models" || true
adb logcat -c; adb logcat -G 16M
adb logcat -v time > /tmp/out/logcat.txt &

# $1: processor, $2: seconds to wait
run() {
  echo "=== Turbo on the $1"
  N=$(grep -c "QA bench result" /tmp/out/logcat.txt || true)
  adb shell am start -n $P/com.triposr.mobile.MainActivity --es model hunyuan_turbo --es processor "$1" --ez qa_adopt true >/dev/null
  i=0
  while [ "$(grep -c 'QA bench result' /tmp/out/logcat.txt || true)" = "$N" ] && [ $i -lt "$2" ]; do
    sleep 5; i=$((i + 5))
    adb shell pidof $P >/dev/null || { echo "the app died"; break; }
  done
  adb shell dumpsys meminfo $P 2>/dev/null | grep -E "TOTAL PSS|Native Heap  " || true
  for p in $(adb shell pidof $P); do adb shell grep -E "VmHWM\|VmRSS" "/proc/$p/status"; done || true
  grep -E "TripoSR" /tmp/out/logcat.txt | grep -E "Turbo|GPU|QA|ENGINE|FATAL|Exception|profile" | tail -60
}
run CPU 2400
grep -q "ENGINE RUN .*backend=CPU .*tri=[1-9]" /tmp/out/logcat.txt && echo "CPU RUN OK" || echo "CPU RUN FAILED"
# The emulator's GPU is software without 16-bit arithmetic: enough to see the engine load, the check pass and the model start.
run GPU 150
grep -E "GPU (check|engine)" /tmp/out/logcat.txt || echo "no GPU lines"
grep -q "ENGINE RUN .*backend=GPU .*tri=[1-9]" /tmp/out/logcat.txt && echo "GPU RUN OK" || echo "GPU run did not finish here"
grep -q "ENGINE RUN .*backend=CPU .*tri=[1-9]" /tmp/out/logcat.txt
