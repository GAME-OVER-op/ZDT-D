#!/system/bin/sh
# Magisk Module Customize Script

################################################################################
# Pretty output helpers (Magisk installer provides ui_print + abort)
################################################################################
hr() { ui_print "########################################"; }
sec() { ui_print "## $1"; }
ok() { ui_print "- OK: $1"; }
warn() { ui_print "! $1"; }

ZDTD_PROGRESS_DIR="${ZDTD_INSTALL_STATUS_DIR:-/data/user/0/com.android.zdtd.service/install_status}"
ZDTD_PROGRESS_FILE="${ZDTD_INSTALL_PROGRESS_FILE:-$ZDTD_PROGRESS_DIR/progress.properties}"
ZDTD_PROGRESS_LOG="${ZDTD_INSTALL_PROGRESS_LOG:-$ZDTD_PROGRESS_DIR/progress.log}"

zdt_progress() {
  percent="$1"
  shift
  message="$*"

  if [ -n "${ZDTD_PROGRESS_FILE:-}" ]; then
    progress_dir="$(dirname "$ZDTD_PROGRESS_FILE" 2>/dev/null)"
    [ -n "$progress_dir" ] && mkdir -p "$progress_dir" 2>/dev/null || true
    {
      echo "percent=$percent"
      echo "message=$message"
      echo "time=$(date +%s 2>/dev/null || echo 0)"
    } > "$ZDTD_PROGRESS_FILE" 2>/dev/null || true
    chmod 0644 "$ZDTD_PROGRESS_FILE" 2>/dev/null || true
  fi

  if [ -n "${ZDTD_PROGRESS_LOG:-}" ]; then
    progress_log_dir="$(dirname "$ZDTD_PROGRESS_LOG" 2>/dev/null)"
    [ -n "$progress_log_dir" ] && mkdir -p "$progress_log_dir" 2>/dev/null || true
    printf '%s
' "ZDTD_PROGRESS:$percent:$message" >> "$ZDTD_PROGRESS_LOG" 2>/dev/null || true
    chmod 0644 "$ZDTD_PROGRESS_LOG" 2>/dev/null || true
  fi

  ui_print "ZDTD_PROGRESS:$percent:$message"
}

fail() {
  zdt_progress 98 "Installation aborted"
  hr
  ui_print "!! INSTALLATION ABORTED !!"
  ui_print "! Reason: $1"
  hr
  abort "$1"
}

################################################################################
# Pre-checks: Android 9+ (SDK >= 28) and supported ARM ABI
################################################################################
zdt_progress 65 "Running module pre-checks"
hr
sec "Magisk Module Pre-checks"
ui_print "## Requirements:"
ui_print "## - Android 9+ (SDK >= 28)"
ui_print "## - Officially supported: Android 11+ (SDK >= 30)"
ui_print "## - arm64-v8a / armeabi-v7a"
hr


num_or_zero() {
  case "${1:-}" in
    ''|*[!0-9]*) echo 0 ;;
    *) echo "$1" ;;
  esac
}

fail_code() {
  code="$1"
  shift
  ui_print "! $code"
  fail "$*"
}

ZYGISK_MARKER="/data/adb/ZDT-D/zygisk"
ZDTD_COMPONENTS_FILE="/data/adb/ZDT-D/components"
ZDT_PRESERVE_WORKING_FLAG="/data/adb/ZDT-D/preserve-working-folder"

if [ -f "$ZYGISK_MARKER" ]; then
  MAGISK_CODE="$(num_or_zero "${MAGISK_VER_CODE:-0}")"
  KSU_CODE="$(num_or_zero "${KSU_VER_CODE:-0}")"
  APATCH_CODE="$(num_or_zero "${APATCH_VER_CODE:-0}")"

  IS_KSU=0
  IS_APATCH=0
  [ "${KSU:-}" = "true" ] && IS_KSU=1
  [ -n "${KSU_VER_CODE:-}" ] && IS_KSU=1
  [ "${APATCH:-}" = "true" ] && IS_APATCH=1
  [ "${KERNELPATCH:-}" = "true" ] && IS_APATCH=1
  [ -n "${APATCH_VER_CODE:-}" ] && IS_APATCH=1

  zdt_progress 68 "Checking Zygisk requirements"
  ui_print "## Zygisk component requested"

  if [ "$IS_APATCH" -eq 1 ]; then
    ui_print "## Root manager: APatch / KernelPatch compatible"
    if [ "$APATCH_CODE" -gt 0 ] && [ "$APATCH_CODE" -lt 10700 ]; then
      fail_code "ZDTD_ZYGISK_APATCH_TOO_OLD" "APatch 10700+ required for Zygisk-compatible installation. Detected APATCH_VER_CODE=$APATCH_CODE."
    elif [ "$APATCH_CODE" -eq 0 ]; then
      ui_print "! ZDTD_ZYGISK_APATCH_UNSUPPORTED"
      warn "Cannot determine APatch version. Zygisk component requires APatch 10700+ and an installed, enabled, running Zygisk layer."
    else
      ok "APatch versionCode is compatible: $APATCH_CODE"
    fi
    warn "APatch requires a compatible Zygisk layer (for example ZygiskNext) to be installed, enabled, and running."
  elif [ "$IS_KSU" -eq 1 ]; then
    ui_print "## Root manager: KernelSU compatible"
    if [ "$KSU_CODE" -gt 0 ] && [ "$KSU_CODE" -lt 10940 ]; then
      fail_code "ZDTD_ZYGISK_KSU_TOO_OLD" "KernelSU 10940+ required for Zygisk-compatible installation. Detected KSU_VER_CODE=$KSU_CODE."
    elif [ "$KSU_CODE" -eq 0 ]; then
      ui_print "! ZDTD_ZYGISK_KSU_UNSUPPORTED"
      warn "Cannot determine KernelSU version. Zygisk component requires KernelSU 10940+ and an installed, enabled, running Zygisk layer."
    else
      ok "KernelSU versionCode is compatible: $KSU_CODE"
    fi
    warn "KernelSU requires a compatible Zygisk layer (for example ZygiskNext/ZygiskOnKernelSU) to be installed, enabled, and running."
  else
    ui_print "## Root manager: Magisk"
    if [ "$MAGISK_CODE" -lt 26000 ]; then
      fail_code "ZDTD_ZYGISK_MAGISK_TOO_OLD" "Magisk 26.0+ required for Zygisk API v4. Detected MAGISK_VER_CODE=$MAGISK_CODE."
    fi
    ok "Magisk versionCode is compatible: $MAGISK_CODE"
  fi
fi

SDK="$(getprop ro.build.version.sdk 2>/dev/null)"
REL="$(getprop ro.build.version.release 2>/dev/null)"

case "$SDK" in
  ''|*[!0-9]*)
    fail "Cannot determine Android SDK version (ro.build.version.sdk)."
    ;;
esac

zdt_progress 72 "Checking Android version"
ui_print "## Device:"
ui_print "## - Android: ${REL:-unknown}"
ui_print "## - SDK:     $SDK"
hr

if [ "$SDK" -lt 28 ]; then
  [ -n "$REL" ] || REL="unknown"
  fail "Android 9+ required. Detected Android $REL (SDK $SDK)."
elif [ "$SDK" -lt 30 ]; then
  warn "Android $REL (SDK $SDK) detected."
  warn "This Android version is allowed, but not officially tested."
  warn "Official support starts from Android 11+ (SDK >= 30)."
  warn "If something does not work on Android 9/10, it is at the user's own risk."
else
  ok "Android version is supported (SDK >= 30)"
fi

zdt_progress 78 "Checking CPU architecture"
ABI64="$(getprop ro.product.cpu.abilist64 2>/dev/null)"
ABI="$(getprop ro.product.cpu.abi 2>/dev/null)"
ABILIST="$(getprop ro.product.cpu.abilist 2>/dev/null)"
UNAME_M="$(uname -m 2>/dev/null | tr 'A-Z' 'a-z')"

ui_print "## Architecture info:"
ui_print "## - abilist64: ${ABI64:-unknown}"
ui_print "## - abi:       ${ABI:-unknown}"
ui_print "## - abilist:   ${ABILIST:-unknown}"
ui_print "## - uname -m:  ${UNAME_M:-unknown}"
hr

ZDT_BIN_ARCH=""
ZDT_ZYGISK_SO_NAME=""
if echo "$ABI64" | grep -qE '(^|[ ,])arm64-v8a([ ,]|$)'; then
  ZDT_BIN_ARCH="arm64-v8a"
  ZDT_ZYGISK_SO_NAME="arm64-v8a.so"
  ok "arm64-v8a detected (abilist64)"
elif echo "$ABILIST $ABI" | grep -qE '(^|[ ,])arm64-v8a([ ,]|$)'; then
  ZDT_BIN_ARCH="arm64-v8a"
  ZDT_ZYGISK_SO_NAME="arm64-v8a.so"
  ok "arm64-v8a detected"
elif [ "$UNAME_M" = "aarch64" ]; then
  ZDT_BIN_ARCH="arm64-v8a"
  ZDT_ZYGISK_SO_NAME="arm64-v8a.so"
  ok "aarch64 detected"
elif echo "$ABILIST $ABI" | grep -qE '(^|[ ,])armeabi-v7a([ ,]|$)'; then
  ZDT_BIN_ARCH="arm-v7a"
  ZDT_ZYGISK_SO_NAME="armeabi-v7a.so"
  ok "armeabi-v7a detected"
elif [ "$UNAME_M" = "armv7l" ] || [ "$UNAME_M" = "armv8l" ] || [ "$UNAME_M" = "arm" ]; then
  ZDT_BIN_ARCH="arm-v7a"
  ZDT_ZYGISK_SO_NAME="armeabi-v7a.so"
  ok "ARM 32-bit detected ($UNAME_M)"
else
  warn "Unsupported architecture detected"
  fail "arm64-v8a or armeabi-v7a required. Detected ABI64='${ABI64:-unknown}' ABI='${ABI:-unknown}' uname='${UNAME_M:-unknown}'"
fi
export ZDT_BIN_ARCH ZDT_ZYGISK_SO_NAME
ui_print "## - selected binary arch: $ZDT_BIN_ARCH"

zdt_progress 82 "Pre-checks passed"
hr
sec "Checks passed"
ui_print "## * Proceeding with installation..."
hr

MODDIR="${MODPATH:-$PWD}"

################################################################################
# Verify extracted module files before applying permissions
################################################################################
zdt_progress 84 "Verifying module files"
hr
sec "Module file verification"

VERIFY_SH="$MODDIR/verify.sh"
if [ ! -f "$VERIFY_SH" ]; then
  fail "File not found: $VERIFY_SH"
fi

. "$VERIFY_SH"
zdt_verify_module_files "$MODDIR" || fail "Module file verification failed"
rm -f "$VERIFY_SH" 2>/dev/null || fail "Unable to remove installer verification script: $VERIFY_SH"
ok "Module file verification completed"
hr

################################################################################
# Permissions: chmod 755 for bin/* and service.sh
################################################################################
zdt_progress 86 "Applying module permissions"
hr
sec "Permissions"
ui_print "## Setting executable permissions (755)..."

# Select architecture-specific module binaries.
BINDIR="$MODDIR/bin"
ARCH_BINDIR="$MODDIR/prebuilt/bin/$ZDT_BIN_ARCH"
SERVICE="$MODDIR/service.sh"

if [ ! -d "$ARCH_BINDIR" ]; then
  fail "Architecture binary folder not found: $ARCH_BINDIR"
fi

# The app writes a whitelist for component selection. Without one, keep the
# historical full-bundle behaviour. Never source this file.
zdt_component_selected() {
  component_id="$1"
  [ ! -f "$ZDTD_COMPONENTS_FILE" ] && return 0
  grep -Fqx "$component_id" "$ZDTD_COMPONENTS_FILE" 2>/dev/null
}

# Preserve separately downloaded components before touching bin/. Some root managers
# stage updates under modules_update while others can expose the active module path.
# Snapshotting first makes the behaviour identical in both cases.
OLD_MODULE_DIR="/data/adb/modules/ZDT-D"
OLD_MODULE_BIN="$OLD_MODULE_DIR/bin"
PRESERVE_DIR="/data/adb/ZDT-D/.component-install-preserve"
rm -rf "$PRESERVE_DIR" 2>/dev/null || true
mkdir -p "$PRESERVE_DIR" 2>/dev/null || true
if [ -f "$ZDTD_COMPONENTS_FILE" ]; then
  if grep -Fqx "sing-box-lx" "$ZDTD_COMPONENTS_FILE" 2>/dev/null && [ -x "$OLD_MODULE_BIN/sing-box-lx" ]; then
    cp -pf "$OLD_MODULE_BIN/sing-box-lx" "$PRESERVE_DIR/sing-box-lx" 2>/dev/null || warn "Unable to snapshot sing-box-lx before module update"
  fi
  if grep -Fqx "tgwsproxy" "$ZDTD_COMPONENTS_FILE" 2>/dev/null && [ -x "$OLD_MODULE_BIN/tg-ws-proxy" ]; then
    cp -pf "$OLD_MODULE_BIN/tg-ws-proxy" "$PRESERVE_DIR/tg-ws-proxy" 2>/dev/null || warn "Unable to snapshot tg-ws-proxy before module update"
  fi
fi
if [ "$ZDT_BIN_ARCH" = "arm64-v8a" ] && zdt_component_selected "urnetwork"; then
  # Prefer the newly packaged pair. The old pair is a fallback only when the
  # archive does not contain both binaries, never an override for new files.
  if [ ! -f "$ARCH_BINDIR/proxy-socks" ] || [ ! -f "$ARCH_BINDIR/urnetwork-provider" ]; then
    if [ -x "$OLD_MODULE_BIN/proxy-socks" ] && [ -x "$OLD_MODULE_BIN/urnetwork-provider" ]; then
      cp -pf "$OLD_MODULE_BIN/proxy-socks" "$OLD_MODULE_BIN/urnetwork-provider" "$PRESERVE_DIR/" || fail "Unable to snapshot URnetwork binaries"
    fi
  fi
fi

# Optional full settings transfer. Off by default; the Android app writes the
# flag before asking a root manager to install the update. When enabled, the
# new module starts from an empty working_folder and receives the old one as-is.
if [ -f "$ZDT_PRESERVE_WORKING_FLAG" ] && grep -Fxq "1" "$ZDT_PRESERVE_WORKING_FLAG" 2>/dev/null; then
  OLD_WORKING_DIR="$OLD_MODULE_DIR/working_folder"
  NEW_WORKING_DIR="$MODDIR/working_folder"
  if [ -d "$OLD_WORKING_DIR" ] && [ ! "$OLD_MODULE_DIR" -ef "$MODDIR" ]; then
    rm -rf "$NEW_WORKING_DIR" 2>/dev/null || fail "Unable to clear the new working folder"
    mkdir -p "$NEW_WORKING_DIR" || fail "Unable to create the new working folder"
    cp -a "$OLD_WORKING_DIR/." "$NEW_WORKING_DIR/" || fail "Unable to transfer the previous working folder"
    ui_print "- Transferred settings from the previous module"
  fi
fi

# URnetwork keeps the same normalized working layout as the other tools:
# config (settings), account (sign-in), profile/main, app lists and logs.
if zdt_component_selected "urnetwork"; then
  URNETWORK_WORKDIR="$MODDIR/working_folder/urnetwork"
  mkdir -p "$URNETWORK_WORKDIR/config" "$URNETWORK_WORKDIR/account" \
    "$URNETWORK_WORKDIR/profile/main" "$URNETWORK_WORKDIR/app/uid" \
    "$URNETWORK_WORKDIR/app/out" "$URNETWORK_WORKDIR/log" 2>/dev/null \
    || fail "Unable to create URnetwork working directories"
  chmod 700 "$URNETWORK_WORKDIR/account" 2>/dev/null || true
fi

rm -rf "$BINDIR" 2>/dev/null || true
mkdir -p "$BINDIR" 2>/dev/null || fail "Unable to create folder: $BINDIR"

zdt_binary_selected() {
  binary="$1"
  case "$binary" in
    # Minimal routing/runtime base. These are deliberately invisible in the UI
    # and can never be excluded by the component state file.
    zdtd|dnscrypt|d2s|t2s|tun2socks)
      return 0
      ;;
    nfqws) zdt_component_selected "nfqws" ;;
    nfqws2) zdt_component_selected "nfqws2" ;;
    byedpi) zdt_component_selected "byedpi" || zdt_component_selected "operaproxy" ;;
    dpitunnel-cli) zdt_component_selected "dpitunnel" ;;
    opera-proxy) zdt_component_selected "operaproxy" ;;
    sing-box) zdt_component_selected "sing-box" ;;
    hysteria2) zdt_component_selected "hysteria2" ;;
    wireproxy) zdt_component_selected "wireproxy" ;;
    openvpn) zdt_component_selected "openvpn" ;;
    amneziawg-go|awg) zdt_component_selected "amneziawg" ;;
    mihomo) zdt_component_selected "mihomo" ;;
    mieru) zdt_component_selected "mieru" ;;
    sing-box-lx) zdt_component_selected "sing-box-lx" ;;
    tg-ws-proxy) zdt_component_selected "tgwsproxy" ;;
    proxy-socks|urnetwork-provider) zdt_component_selected "urnetwork" ;;
    torproxy|lyrebird) zdt_component_selected "tor" ;;
    *)
      # Unknown future bundled binaries stay installed when no whitelist exists,
      # but are omitted in explicit component mode until a mapping is added.
      [ ! -f "$ZDTD_COMPONENTS_FILE" ]
      ;;
  esac
}

if [ -f "$ZDTD_COMPONENTS_FILE" ]; then
  ui_print "## Component installation mode: selected tools only"
else
  ui_print "## Component installation mode: full bundle"
fi

SELECTED_COUNT=0
SKIPPED_COUNT=0
for f in "$ARCH_BINDIR"/*; do
  [ -e "$f" ] || continue
  [ -f "$f" ] || continue
  binary_name="$(basename "$f")"
  if zdt_binary_selected "$binary_name"; then
    cp -f "$f" "$BINDIR/$binary_name" 2>/dev/null || fail "Unable to install binary: $binary_name"
    SELECTED_COUNT=$((SELECTED_COUNT + 1))
  else
    ui_print "- skipped optional component binary: $binary_name"
    SKIPPED_COUNT=$((SKIPPED_COUNT + 1))
  fi
done

# Restore separately distributed optional components from the pre-update snapshot.
if zdt_component_selected "sing-box-lx" && [ -f "$PRESERVE_DIR/sing-box-lx" ]; then
  cp -pf "$PRESERVE_DIR/sing-box-lx" "$BINDIR/sing-box-lx" 2>/dev/null || fail "Unable to restore sing-box-lx after module update"
fi
if zdt_component_selected "tgwsproxy" && [ -f "$PRESERVE_DIR/tg-ws-proxy" ]; then
  cp -pf "$PRESERVE_DIR/tg-ws-proxy" "$BINDIR/tg-ws-proxy" 2>/dev/null || fail "Unable to restore tg-ws-proxy after module update"
fi
if [ -f "$PRESERVE_DIR/proxy-socks" ] && [ -f "$PRESERVE_DIR/urnetwork-provider" ]; then
  cp -pf "$PRESERVE_DIR/proxy-socks" "$PRESERVE_DIR/urnetwork-provider" "$BINDIR/" || fail "Unable to restore URnetwork binaries"
fi
rm -rf "$PRESERVE_DIR" 2>/dev/null || true

ui_print "## Installed bundled binaries: $SELECTED_COUNT; skipped: $SKIPPED_COUNT"

# A module update may replace a component that was previously installed from its standalone
# Technical_Assets archive. Drop only the generic standalone metadata so the Android UI never
# displays an old standalone version next to the freshly packaged module binary.
GENERIC_COMPONENT_INFO_DIR="/data/adb/ZDT-D/component-info"
for component_id in nfqws nfqws2 byedpi dpitunnel operaproxy sing-box hysteria2 wireproxy openvpn amneziawg mihomo mieru tor urnetwork; do
  rm -f "$GENERIC_COMPONENT_INFO_DIR/$component_id.json" 2>/dev/null || true
done

rm -rf "$MODDIR/prebuilt" 2>/dev/null || true

# chmod all regular files in bin
COUNT=0
for f in "$BINDIR"/*; do
  [ -e "$f" ] || continue
  if [ -f "$f" ]; then
    chmod 755 "$f" 2>/dev/null || fail "chmod 755 failed: $f"
    ui_print "- 755: bin/$(basename "$f")"
    COUNT=$((COUNT + 1))
  fi
done

if [ "$COUNT" -eq 0 ]; then
  ui_print "! Warning: bin/ is empty or has no regular files"
else
  ok "bin/* permissions set ($COUNT file(s))"
fi

zdt_progress 90 "Preparing service scripts"

# chmod service.sh (required)
if [ -f "$SERVICE" ]; then
  chmod 755 "$SERVICE" 2>/dev/null || fail "chmod 755 failed: $SERVICE"
  ok "service.sh permissions set (755)"
else
  fail "File not found: $SERVICE"
fi

zdt_progress 93 "Preparing optional Zygisk component"
ZYGISK_DIR="$MODDIR/zygisk"
ZYGISK_SO="$ZYGISK_DIR/$ZDT_ZYGISK_SO_NAME"
if [ -f "$ZYGISK_MARKER" ]; then
  ui_print "- Zygisk component: enabled by marker"
  rm -f "$ZYGISK_DIR/unloaded" 2>/dev/null || true
  if [ -f "$ZYGISK_SO" ]; then
    chmod 755 "$ZYGISK_DIR" 2>/dev/null || true
    for zdt_zygisk_so in "$ZYGISK_DIR"/*.so; do
      [ -e "$zdt_zygisk_so" ] || continue
      chmod 644 "$zdt_zygisk_so" 2>/dev/null || fail "chmod 644 failed: $zdt_zygisk_so"
    done
    ok "Zygisk $ZDT_ZYGISK_SO_NAME found; keeping both arm64-v8a.so and armeabi-v7a.so when present"
  else
    fail_code "ZDTD_ZYGISK_LIBRARY_MISSING" "Zygisk marker exists, but library not found: $ZYGISK_SO"
  fi
else
  ui_print "- Zygisk component: disabled"
  rm -rf "$ZYGISK_DIR" 2>/dev/null || true
fi


zdt_progress 96 "Finalizing module installation"
hr
sec "Done"
ui_print "## Installation steps completed."
hr
