#!/bin/bash
# Decides which engines the emulator stress test runs (CI, before the emulator starts).
# In:  MODELS       engine ids, comma or space separated (empty = none, the usual run only)
#      APK          the test APK (checked for an x86_64 ONNX Runtime)
#      PACKS        manifest, default .github/qa/model_packs.txt
#      MAX_PACK_MB  biggest pack the emulator may download (default 2500)
#      PUBLIC_REPO  where the packs are released (default the public repo)
#      PACK_SIZES   optional file of "tag file bytes" lines, used instead of the GitHub API (tests)
# Out: RUN_FILE  engine ids to run, one per line
#      SKIP_FILE "id<TAB>reason" for every engine that is skipped
# Always exits 0: a skipped engine is a note in the results, not a failed run.
set -u
KNOWN="triposr triposg hunyuan_mini sf3d"
PACKS=${PACKS:-.github/qa/model_packs.txt}
MAX_PACK_MB=${MAX_PACK_MB:-2500}
PUBLIC_REPO=${PUBLIC_REPO:-israel0548502744-blip/makeo3d-public}
RUN_FILE=${RUN_FILE:-run_models.txt}
SKIP_FILE=${SKIP_FILE:-skip_models.txt}
: > "$RUN_FILE"; : > "$SKIP_FILE"

skip() { printf '%s\t%s\n' "$1" "$2" >> "$SKIP_FILE"; echo "SKIP $1: $2"; }

# "name bytes" for every file of a release, or nothing when the release can't be read.
assets() {
  if [ -n "${PACK_SIZES:-}" ]; then
    awk -v t="$1" '$1 == t { print $2, $3 }' "$PACK_SIZES"
  else
    gh api "repos/$PUBLIC_REPO/releases/tags/$1" --jq '.assets[] | "\(.name) \(.size)"' 2>/dev/null
  fi
}

ids=$(printf '%s' "${MODELS:-}" | tr ',' ' ')
[ -n "${ids// /}" ] || { echo "No engines asked for: the usual run only."; exit 0; }

# The app's ONNX Runtime with the QNN provider ships arm64 libraries only; without an x86_64
# runtime in the test APK no engine can load on the emulator.
ort_x86=yes
if [ -n "${APK:-}" ] && ! unzip -l "$APK" 2>/dev/null | grep -q 'lib/x86_64/libonnxruntime\.so'; then ort_x86=no; fi

seen=" "
for id in $ids; do
  case "$seen" in *" $id "*) continue ;; esac
  seen="$seen$id "
  if ! printf '%s' "$id" | grep -qE '^[a-z0-9_]+$' || ! printf ' %s ' "$KNOWN" | grep -q " $id "; then
    skip "$(printf '%s' "$id" | tr -c 'a-z0-9_' '_')" "unknown engine id (known: $KNOWN)"; continue
  fi
  line=$(grep -vE '^[[:space:]]*(#|$)' "$PACKS" | awk -v id="$id" '$1 == id' | head -1)
  [ -n "$line" ] || { skip "$id" "not listed in $PACKS"; continue; }
  tag=$(awk '{print $2}' <<< "$line")
  files=$(awk '{print $3}' <<< "$line")
  if [ "$tag" = "-" ]; then
    skip "$id" "$(cut -d' ' -f3- <<< "$(tr -s ' \t' ' ' <<< "$line")")"; continue
  fi
  if [ "$ort_x86" = no ]; then
    skip "$id" "the test APK has no x86_64 ONNX Runtime (onnxruntime-android-qnn is arm64 only), so no model can load on the emulator"
    continue
  fi
  list=$(assets "$tag")
  [ -n "$list" ] || { skip "$id" "release $tag not found in $PUBLIC_REPO (or it has no files)"; continue; }
  total=0; missing=""
  if [ "$files" = "*" ]; then
    total=$(awk '{s += $2} END {print s + 0}' <<< "$list")
  else
    for f in ${files//,/ }; do
      size=$(awk -v f="$f" '$1 == f {print $2}' <<< "$list" | head -1)
      if [ -z "$size" ]; then missing="$missing $f"; else total=$((total + size)); fi
    done
  fi
  [ -z "$missing" ] || { skip "$id" "release $tag lacks:$missing"; continue; }
  mb=$((total / 1048576))
  if [ "$mb" -gt "$MAX_PACK_MB" ]; then
    skip "$id" "pack $tag is $mb MB, more than the emulator's limit of $MAX_PACK_MB MB"; continue
  fi
  echo "$id" >> "$RUN_FILE"
  echo "RUN $id: pack $tag, $mb MB"
done
exit 0
