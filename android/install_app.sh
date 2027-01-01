#!/bin/bash
# Build, install, grant permissions, turn on the accessibility service and start MiniSkydive on one adb device.
#
#   android/install_app.sh <adb-serial> [--no-build]
#
# Optional model settings are read from ~/.cursor/secrets.env, which is outside this repo. Never put a key in the repo:
#   MINISKYDIVE_LLM_BASE_URL, MINISKYDIVE_LLM_MODEL, MINISKYDIVE_LLM_API_KEY
# They are sent over stdin, so the key is never in a process list or log. Settings already on the device are kept.
set -euo pipefail

SERIAL="${1:?Usage: $0 <adb-serial> [--no-build]}"
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
APK="$SCRIPT_DIR/../dist/MiniSkydive-Android.apk"
PKG="ai.miniskydive.app"
SERVICE="$PKG/$PKG.service.MiniSkydiveAccessibilityService"
ENV_FILE="${MINISKYDIVE_ENV_FILE:-$HOME/.cursor/secrets.env}"

on_device() { adb -s "$SERIAL" shell "$@"; }

[ "$(adb -s "$SERIAL" get-state 2>/dev/null)" = "device" ] || { echo "Device $SERIAL is not online" >&2; exit 1; }

if [ "${2:-}" != "--no-build" ]; then
  "$SCRIPT_DIR/package_apk.sh"
fi

echo "==> Installing on $SERIAL"
adb -s "$SERIAL" install -r "$APK"

echo "==> Granting permissions"
SDK="$(on_device getprop ro.build.version.sdk | tr -d '\r')"
on_device pm grant "$PKG" android.permission.RECORD_AUDIO
if [ "$SDK" -ge 33 ]; then
  on_device pm grant "$PKG" android.permission.POST_NOTIFICATIONS
  on_device appops set "$PKG" ACCESS_RESTRICTED_SETTINGS allow
fi
on_device appops set "$PKG" SYSTEM_ALERT_WINDOW allow

echo "==> Turning on the accessibility service"
ENABLED="$(on_device settings get secure enabled_accessibility_services | tr -d '\r')"
case ":$ENABLED:" in
  *":$SERVICE:"*) ;;
  ::|:null:) on_device settings put secure enabled_accessibility_services "$SERVICE" ;;
  *) on_device settings put secure enabled_accessibility_services "$ENABLED:$SERVICE" ;;
esac
on_device settings put secure accessibility_enabled 1

for attempt in $(seq 1 20); do
  if on_device dumpsys activity services "$SERVICE" | grep -q "ConnectionRecord"; then break; fi
  [ "$attempt" -lt 20 ] || { echo "The accessibility service did not start" >&2; exit 1; }
  sleep 1
done

if [ -f "$ENV_FILE" ]; then
  . "$ENV_FILE"
  export MINISKYDIVE_LLM_BASE_URL MINISKYDIVE_LLM_MODEL MINISKYDIVE_LLM_API_KEY
fi
if [ -n "${MINISKYDIVE_LLM_API_KEY:-}" ]; then
  echo "==> Saving model settings (${MINISKYDIVE_LLM_MODEL:-unchanged model})"
  python3 -c '
import json, os
names = {"base_url": "MINISKYDIVE_LLM_BASE_URL", "model": "MINISKYDIVE_LLM_MODEL", "api_key": "MINISKYDIVE_LLM_API_KEY"}
print(json.dumps({field: os.environ[name] for field, name in names.items() if os.environ.get(name)}))
' | on_device content write --uri "content://$PKG.adb/settings"
fi

echo "==> Starting MiniSkydive"
# Android only allows microphone use when the service starts while the app is on screen.
on_device am start -W --activity-clear-task -n "$PKG/.ui.MainActivity" >/dev/null
on_device content write --uri "content://$PKG.adb/command" </dev/null

for attempt in $(seq 1 15); do
  if on_device dumpsys activity services "$PKG/.service.FloatingCompanionService" | grep -q "isForeground=true"; then
    echo "==> Ready on $SERIAL"
    exit 0
  fi
  sleep 1
done
echo "The floating controls did not start" >&2
exit 1
