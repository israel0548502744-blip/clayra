#!/bin/bash
# Runs on the emulator (CI): seeds projects, runs the in-app stress test, then random-tap
# (monkey) sessions. Writes out/summary.txt and logs; exit code stays 0, the summary says PASS/FAIL.
# MODELS (optional, engine ids one per line or space separated, from pick_models.sh): after the
# usual stress test, runs it once more per engine with the intent extra "model", each into its own
# out/model_<id>/ folder. SKIP_FILE ("id<TAB>reason" lines) lists engines skipped before the run.
# With no MODELS the run is exactly the usual one.
set -u
PKG=${PKG:-com.clayra.app}
ACT=$PKG/com.triposr.mobile.MainActivity
OUT=${OUT:-out}
mkdir -p "$OUT"
fails=0
skipped=""
note() { echo "$*" | tee -a "$OUT/summary.txt"; }

adb install -r -g "${APK:-android/app/build/outputs/apk/github/debug/app-github-debug.apk}" || { note "FAIL: install"; exit 0; }
adb logcat -b all -c
adb root >/dev/null 2>&1; sleep 3
# Let the freshly booted emulator settle, so its own start-up load is not blamed on the app.
sleep 60

wait_log() { # pattern timeout-seconds
  for _ in $(seq "$2"); do
    adb logcat -d -s TripoSR:I | grep -q "$1" && return 0
    sleep 1
  done
  return 1
}
alive() { adb shell pidof $PKG >/dev/null 2>&1; }
check_crash() { # stage [folder] [quiet: no PASS line]: the crash buffer, ANRs, and any death of the app during the stage
  local d=${2:-$OUT}
  adb logcat -d > "$d/logcat_$1.txt"
  adb logcat -b crash -d > "$d/crashbuf_$1.txt"
  : > "$d/crash_$1.txt"
  grep -q "$PKG" "$d/crashbuf_$1.txt" && cat "$d/crashbuf_$1.txt" >> "$d/crash_$1.txt"
  grep -E "ANR in $PKG|Process $PKG \(pid [0-9]+\) has died|lowmemorykiller.*$PKG|lmkd.*$PKG" "$d/logcat_$1.txt" >> "$d/crash_$1.txt"
  if grep -q "ANR in $PKG" "$d/crash_$1.txt"; then
    mkdir -p "$d/anr_$1"; for f in $(adb shell ls /data/anr/ 2>/dev/null); do adb shell cat "/data/anr/$f" > "$d/anr_$1/$f" 2>/dev/null; done
    adb shell rm -f "/data/anr/*" 2>/dev/null
  fi
  if [ -s "$d/crash_$1.txt" ]; then
    note "FAIL [$1]: crash, ANR or the app died"; head -60 "$d/crash_$1.txt" | tee -a "$OUT/summary.txt"; fails=$((fails+1))
    note "last actions:"; grep "TripoSR" "$d/logcat_$1.txt" | tail -25 >> "$OUT/summary.txt"
  else
    [ -n "${3:-}" ] || note "PASS [$1]"
  fi
}
heap_dump() { # folder: what stays in memory after a stress run (a heap dump, summarized)
  local d=$1
  adb logcat -d -s TripoSR:I | grep "Screen:\|Back to" | tail -5 > "$d/screen_at_dump.txt"
  adb shell am dumpheap $PKG /data/local/tmp/after.hprof; sleep 8
  adb pull /data/local/tmp/after.hprof "$d/after_raw.hprof" >/dev/null 2>&1 && \
    "$ANDROID_HOME/platform-tools/hprof-conv" "$d/after_raw.hprof" "$d/after.hprof" && \
    python3 .github/qa/hprof_stats.py "$d/after.hprof" > "$d/heap_after_stress.txt" 2>&1; \
    python3 .github/qa/hprof_stats.py "$d/after.hprof" paths > "$d/heap_paths.txt" 2>&1
  rm -f "$d"/*.hprof
  adb shell rm -f /data/local/tmp/after.hprof
  adb shell dumpsys meminfo $PKG > "$d/meminfo_after_stress.txt"
}
restart() { # [extra am args]
  adb shell am force-stop $PKG; sleep 2
  adb logcat -b all -c
  adb shell am start -n $ACT "$@"
}

note "=== Seed 12 projects (32k to 520k triangles) ==="
adb shell am start -n $ACT --ei qa_seed 12
wait_log "QA seed done" 600 || note "seed did not finish in 10 min"
sleep 5
check_crash seed

note "=== In-app stress test: 3 rounds ==="
restart --ei qa_stress 3
if wait_log "QA stress result" 1500; then
  adb logcat -d -s TripoSR:I | grep "QA stress result\|STRESS done" | tee -a "$OUT/summary.txt"
else
  note "stress test did not finish (alive: $(alive && echo yes || echo no))"
fi
adb logcat -d -s TripoSR:I | grep "STRESS" > "$OUT/stress_steps.txt"
heap_dump "$OUT"
check_crash stress

# Once per engine: the same in-app stress test with the intent extra "model" (the app picks that
# engine). On the x86 emulator there is no QNN NPU, so an engine runs on the CPU, if at all.
if [ -n "${SKIP_FILE:-}" ] && [ -s "$SKIP_FILE" ]; then
  while IFS=$'\t' read -r id why; do
    printf '%s' "$id" | grep -qE '^[a-z0-9_]+$' || continue
    mkdir -p "$OUT/model_$id"; echo "$why" > "$OUT/model_$id/SKIPPED.txt"
    note "SKIP [model_$id]: $why"; skipped="$skipped $id"
  done < "$SKIP_FILE"
fi
[ -z "${MODELS:-}" ] || adb logcat -G 16M >/dev/null 2>&1  # long runs: keep the result line in the log
for id in ${MODELS:-}; do
  printf '%s' "$id" | grep -qE '^[a-z0-9_]+$' || { note "SKIP [model_?]: bad engine id"; continue; }
  d="$OUT/model_$id"; mkdir -p "$d"
  note "=== Engine $id: in-app stress test, 3 rounds ==="
  restart --ei qa_stress 3 --es model "$id"
  # The app may first download the engine's pack, so this waits longer than the usual run.
  # "QA model <id> skipped: <reason>" from the app (pack not available, no backend) is a skip.
  got=""
  for _ in $(seq "${MODEL_WAIT:-2400}"); do
    log=$(adb logcat -d -s TripoSR:I)
    if grep -q "QA model $id skipped" <<< "$log"; then got=skip; break; fi
    if grep -q "QA stress result" <<< "$log"; then got=ok; break; fi
    sleep 1
  done
  adb logcat -d -s TripoSR:I | grep "STRESS\|QA model" > "$d/stress_steps.txt"
  if [ "$got" = skip ]; then
    why=$(adb logcat -d -s TripoSR:I | grep -o "QA model $id skipped.*" | head -1)
    echo "$why" > "$d/SKIPPED.txt"; note "SKIP [model_$id]: $why"; skipped="$skipped $id"
    check_crash "model_$id" "$d" quiet
    continue
  fi
  if [ "$got" = ok ]; then
    adb logcat -d -s TripoSR:I | grep "QA stress result\|STRESS done" | sed "s/^/[model_$id] /" | tee -a "$OUT/summary.txt"
    heap_dump "$d"
    check_crash "model_$id" "$d"
  else
    note "FAIL [model_$id]: the stress test did not finish in ${MODEL_WAIT:-2400} s (alive: $(alive && echo yes || echo no))"
    fails=$((fails+1))
    heap_dump "$d"
    check_crash "model_$id" "$d" quiet
  fi
done

for seed in 11 22 33 44 55 66; do
  note "=== Monkey seed $seed: 2500 random taps/swipes ==="
  restart; sleep 4
  adb shell monkey -p $PKG -s $seed --throttle 120 --pct-syskeys 0 --pct-appswitch 2 \
    --ignore-security-exceptions -v 2500 > "$OUT/monkey_$seed.txt" 2>&1
  tail -3 "$OUT/monkey_$seed.txt" >> "$OUT/summary.txt"
  adb logcat -d -s TripoSR:I | grep -E "Tap |Screen:" | tail -60 > "$OUT/actions_$seed.txt"
  check_crash "monkey_$seed"
done

[ -z "$skipped" ] || note "Skipped engines:$skipped (see model_<id>/SKIPPED.txt)"
if [ $fails -eq 0 ]; then note "RESULT: PASS"; else note "RESULT: FAIL ($fails stages)"; fi
