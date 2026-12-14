#!/usr/bin/env bash
# =============================================================================
# WCX v350 补丁可复现构建脚本（com.wcx.rewardfix -> classes5.dex -> 注入 APK）
#
# 流程：javac(-source 8 -target 8) -> d8(--min-api 26) -> Python 替换基线 APK 的
#       classes5.dex -> zipalign -p 4 -> apksigner sign
#
# 用法：
#   bash patch/build_patch.sh
# 可选环境变量覆盖默认路径：
#   JDK_HOME / ANDROID_JAR / BUILD_TOOLS / XPOSED_JAR / KEYSTORE / KEY_ALIAS /
#   KEY_PASS / BASE_APK / OUT_APK / WORK_DIR
#
# 基线 APK 必须是“已在 classes2.dex 的 SkipRewardedAds.smali onEnable() 插入
# RewardAdFix.install() 入口”的补丁包（v14 及之后）。从原始 WCX_v350.apk 首次注入
# 入口的步骤见 ENTRY_INJECTION.md。
# =============================================================================
set -euo pipefail

# ---- 路径配置（按实际环境修改或用环境变量覆盖）-----------------------------
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
SRC_DIR="$SCRIPT_DIR/src"

JDK_HOME="${JDK_HOME:-/home/user/Doubao/chats/38448729461628674/mi_apk/jdk-21.0.5+11}"
ANDROID_JAR="${ANDROID_JAR:-/home/user/Doubao/chats/38448729461628674/mi_apk/android-sdk/platforms/android-37.0/android.jar}"
BUILD_TOOLS="${BUILD_TOOLS:-/home/user/Doubao/chats/38448729461628674/mi_apk/android-sdk/build-tools/37.0.0}"
XPOSED_JAR="${XPOSED_JAR:-/home/user/Doubao/chats/38460248569142018/wcx-work/tools/xposed-api-82.jar}"
KEYSTORE="${KEYSTORE:-/home/user/Doubao/chats/38460248569142018/wcx-work/build/wcx-fixed.jks}"
KEY_ALIAS="${KEY_ALIAS:-wcxfix}"
KEY_PASS="${KEY_PASS:-wcx123456}"

# 已注入入口的基线补丁包（v14/v18/v21 均可；脚本只替换其中 classes5.dex）
BASE_APK="${BASE_APK:-/home/user/Doubao/chats/38460248569142018/wcx-work/build18/WCX_v350_callmedia_unlock_v18.apk}"
OUT_APK="${OUT_APK:-/home/user/Doubao/chats/38460248569142018/wcx-work/build_patch/WCX_v350_patch_350.1.apk}"
WORK_DIR="${WORK_DIR:-/home/user/Doubao/chats/38460248569142018/wcx-work/build_patch}"

JAVAC="$JDK_HOME/bin/javac"
D8="$BUILD_TOOLS/d8"
ZIPALIGN="$BUILD_TOOLS/zipalign"
APKSIGNER="$BUILD_TOOLS/apksigner"

# ---- 前置检查 ---------------------------------------------------------------
for f in "$JAVAC" "$ANDROID_JAR" "$D8" "$ZIPALIGN" "$APKSIGNER" "$XPOSED_JAR" "$KEYSTORE" "$BASE_APK"; do
  if [[ ! -e "$f" ]]; then
    echo "[ERROR] 缺少依赖文件: $f" >&2
    echo "        请用环境变量覆盖路径，或编辑本脚本顶部默认值。" >&2
    exit 1
  fi
done

mkdir -p "$WORK_DIR/src-out" "$WORK_DIR/dex" "$(dirname "$OUT_APK")"
rm -rf "$WORK_DIR/src-out"/* "$WORK_DIR/dex"/*

# ---- 1) 编译 Java -----------------------------------------------------------
echo "[1/5] javac ..."
find "$SRC_DIR" -name '*.java' > "$WORK_DIR/sources.txt"
"$JAVAC" -source 8 -target 8 -bootclasspath "$ANDROID_JAR" \
  -cp "$XPOSED_JAR" -d "$WORK_DIR/src-out" @"$WORK_DIR/sources.txt" 2>&1 | grep -vE 'obsolete|suppress|warning:' || true
find "$WORK_DIR/src-out" -name '*.class' | sort > "$WORK_DIR/classes.txt"
echo "      $(wc -l < "$WORK_DIR/classes.txt") 个 class"

# ---- 2) d8 转 dex -----------------------------------------------------------
echo "[2/5] d8 ..."
"$D8" --min-api 26 --lib "$ANDROID_JAR" --output "$WORK_DIR/dex" @"$WORK_DIR/classes.txt"
[[ -f "$WORK_DIR/dex/classes.dex" ]] || { echo "[ERROR] d8 未产出 classes.dex" >&2; exit 1; }
echo "      classes.dex = $(stat -c%s "$WORK_DIR/dex/classes.dex") bytes"

# ---- 3) 替换基线 APK 内 classes5.dex --------------------------------------
echo "[3/5] 替换 classes5.dex ..."
python3 - "$BASE_APK" "$WORK_DIR/dex/classes.dex" "$WORK_DIR/unsigned.apk" <<'PY'
import sys, zipfile, os
base, newdex, dst = sys.argv[1], sys.argv[2], sys.argv[3]
target = "classes5.dex"
with zipfile.ZipFile(base, "r") as zin, zipfile.ZipFile(dst, "w") as zout:
    replaced = False
    for it in zin.infolist():
        data = zin.read(it.filename)
        if it.filename == target:
            data = open(newdex, "rb").read()
            replaced = True
        zi = zipfile.ZipInfo(it.filename, date_time=it.date_time)
        zi.compress_type = it.compress_type
        zi.external_attr = it.external_attr
        zi.internal_attr = it.internal_attr
        zi.create_system = it.create_system
        zout.writestr(zi, data)
    if not replaced:
        raise SystemExit(f"[ERROR] 基线 APK 中不存在 {target}，请使用已注入 classes5.dex 的补丁基线包")
print("      replaced", target, "->", os.path.getsize(newdex), "bytes")
PY

# ---- 4) 对齐 ----------------------------------------------------------------
echo "[4/5] zipalign ..."
"$ZIPALIGN" -f -p 4 "$WORK_DIR/unsigned.apk" "$WORK_DIR/aligned.apk"

# ---- 5) 签名 ----------------------------------------------------------------
echo "[5/5] apksigner ..."
rm -f "$OUT_APK"
"$APKSIGNER" sign --ks "$KEYSTORE" \
  --ks-pass "pass:$KEY_PASS" --key-pass "pass:$KEY_PASS" \
  --ks-key-alias "$KEY_ALIAS" --out "$OUT_APK" "$WORK_DIR/aligned.apk"

"$APKSIGNER" verify --print-certs "$OUT_APK" 2>/dev/null | grep -E 'SHA-256 digest' || true
echo "DONE: $OUT_APK"
sha256sum "$OUT_APK"
