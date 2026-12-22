#!/usr/bin/env bash
set -euo pipefail

# Verifies biometric enrollment and key invalidation behavior on an Android emulator.
# Targets the unified `in.relaysms.v2` debug APK in Receiver mode (requires K1EnrollmentProbeActivity in probe sourceSet).
# Assumes Pixel emulator with PIN 1234 and finger 1 already enrolled (count >= 1).
# Enrolls finger 2 via Settings UI to trigger KeyPermanentlyInvalidatedException on receiver signing key,
# while verifying box decryption and closeLocal keep working.

ADB_BIN="${ADB_BIN:-$HOME/Android/Sdk/platform-tools/adb}"
export ANDROID_SERIAL="${ANDROID_SERIAL:-emulator-5554}"

unlock_pin() {
  "$ADB_BIN" shell "input keyevent 224 && sleep 0.5 && input swipe 500 1800 500 400 && sleep 0.6 && input text 1234 && input keyevent 66 && sleep 0.8"
}

wait_log() {
  local pattern="$1"
  local timeout_s="${2:-20}"
  for _ in $(seq 1 "$timeout_s"); do
    if "$ADB_BIN" logcat -d -s RelayK1Enrollment | grep -qE "$pattern"; then
      return 0
    fi
    sleep 1
  done
  "$ADB_BIN" logcat -d -s RelayK1Enrollment AndroidRuntime >&2
  return 1
}

enroll_finger() {
  local finger_id="$1"
  "$ADB_BIN" shell am start -a android.settings.FINGERPRINT_ENROLL
  sleep 1.5
  "$ADB_BIN" shell "input text 1234 && input keyevent 66"
  sleep 1.5
  for _ in $(seq 1 10); do
    "$ADB_BIN" shell uiautomator dump /data/local/tmp/enroll.xml >/dev/null 2>&1 || true
    XML=$("$ADB_BIN" shell cat /data/local/tmp/enroll.xml 2>/dev/null || true)
    if echo "$XML" | grep -qiE 'Touch the sensor|Touch the fingerprint sensor|Put your finger|Place your finger'; then
      break
    fi
    BTN=$(python3 - "$XML" <<'PY'
import re, sys
xml = sys.argv[1]
for label in ("More", "I agree", "Next", "Start", "Continue", "Set up"):
    m = re.search(rf'(?:text|content-desc)="{label}"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml, re.IGNORECASE)
    if m:
        print((int(m.group(1))+int(m.group(3)))//2, (int(m.group(2))+int(m.group(4)))//2)
        break
PY
)
    if [ -n "$BTN" ]; then
      # shellcheck disable=SC2086 # x and y must split into two arguments
      "$ADB_BIN" shell input tap $BTN
      sleep 1
    else
      sleep 1
    fi
  done
  for _ in $(seq 1 10); do
    "$ADB_BIN" emu finger touch "$finger_id"
    sleep 0.9
    "$ADB_BIN" shell uiautomator dump /data/local/tmp/enroll.xml >/dev/null 2>&1 || true
    XML=$("$ADB_BIN" shell cat /data/local/tmp/enroll.xml 2>/dev/null || true)
    if echo "$XML" | grep -qiE 'text="Done"|Fingerprint added'; then
      DONE_XY=$(python3 - "$XML" <<'PY'
import re, sys
m = re.search(r'(?:text|content-desc)="Done"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', sys.argv[1], re.IGNORECASE)
if m:
    print((int(m.group(1))+int(m.group(3)))//2, (int(m.group(2))+int(m.group(4)))//2)
PY
)
      if [ -n "$DONE_XY" ]; then
        # shellcheck disable=SC2086 # x and y must split into two arguments
        "$ADB_BIN" shell input tap $DONE_XY
        sleep 1
      fi
      break
    fi
  done
}

echo "=== 1. Ensure clean PIN 1234 and finger 1 enrolled on $ANDROID_SERIAL ==="
"$ADB_BIN" shell "cmd lock_settings clear --old 1234 >/dev/null 2>&1 || true; cmd lock_settings set-pin 1234 >/dev/null 2>&1 || true"
unlock_pin
INITIAL_COUNT=$("$ADB_BIN" shell dumpsys fingerprint | grep -oE '"count":[0-9]+' | head -n1 | cut -d: -f2 || echo 0)
if [ "${INITIAL_COUNT:-0}" -lt 1 ]; then
  enroll_finger 1
  INITIAL_COUNT=$("$ADB_BIN" shell dumpsys fingerprint | grep -oE '"count":[0-9]+' | head -n1 | cut -d: -f2 || echo 0)
fi
echo "Initial enrolled fingerprints: $INITIAL_COUNT"
if [ "${INITIAL_COUNT:-0}" -lt 1 ]; then
  echo "FAIL: Could not enroll finger 1 on emulator" >&2
  exit 1
fi

unlock_pin
"$ADB_BIN" logcat -c

echo "=== 2. Start K1 phase=prepare and authenticate with real finger 1 (install + open window) ==="
"$ADB_BIN" shell am start -W -n in.relaysms.v2/.K1EnrollmentProbeActivity --es phase prepare
sleep 1.2
"$ADB_BIN" emu finger touch 1
wait_log "K1_INSTALL_AUTH_OK|K1_PHASE1_FAIL|K1_FAIL" 20
"$ADB_BIN" logcat -d -s RelayK1Enrollment | grep -q "K1_INSTALL_AUTH_OK" || {
  "$ADB_BIN" logcat -d -s RelayK1Enrollment AndroidRuntime >&2
  echo "FAIL: Phase 1 install auth did not pass" >&2
  exit 1
}
sleep 1.2
"$ADB_BIN" emu finger touch 1
wait_log "K1_PHASE1_PASS|K1_PHASE1_FAIL|K1_FAIL" 20
"$ADB_BIN" logcat -d -s RelayK1Enrollment
"$ADB_BIN" logcat -d -s RelayK1Enrollment | grep -q "K1_PHASE1_PASS" || {
  echo "FAIL: Phase 1 did not pass" >&2
  exit 1
}

FINGER_NEW="${FINGER_NEW:-$((INITIAL_COUNT + 1))}"
echo "=== 3. Enroll additional fingerprint (finger $FINGER_NEW) via Android Settings ==="
enroll_finger "$FINGER_NEW"

NEW_COUNT=$("$ADB_BIN" shell dumpsys fingerprint | grep -oE '"count":[0-9]+' | head -n1 | cut -d: -f2 || echo 0)
echo "Enrolled fingerprints after adding finger $FINGER_NEW: $NEW_COUNT"
if [ "${NEW_COUNT:-0}" -le "$INITIAL_COUNT" ]; then
  echo "FAIL: 2nd fingerprint did not enroll (count=$NEW_COUNT <= $INITIAL_COUNT)" >&2
  exit 1
fi

echo "=== 4. Verify signing invalidated while box decryption and closeLocal keep working ==="
"$ADB_BIN" logcat -c
"$ADB_BIN" shell am start -W -n in.relaysms.v2/.K1EnrollmentProbeActivity --es phase verify_invalidated
wait_log "K1_PHASE2_PASS|K1_FAIL" 20
"$ADB_BIN" logcat -d -s RelayK1Enrollment
"$ADB_BIN" logcat -d -s RelayK1Enrollment | grep -q "K1_PHASE2_PASS" || {
  echo "FAIL: Phase 2 did not pass" >&2
  exit 1
}
echo "=== K1 BIOMETRIC INVALIDATION END-TO-END CHECK: PASS ==="
