#!/usr/bin/env bash
# Runs the minified sample app on a booted emulator (or device) against sample/mock_core.py
# on this host, reached through `adb reverse`. No Core is needed.
#
#   [EXPECT_API=24] [ADB=adb] sample/emulator-smoke.sh <sample-release.apk> <output dir>
#
# Passes when the app logs `MOZIA_SAMPLE RESULT pass=13 fail=0` and the mock saw no
# contract violation and every realtime milestone (socket, registration, channel auth,
# join, event, unsubscribe, clean close). Writes logcat, the mock's log and its summary to
# the output directory.
set -euo pipefail

apk=${1:?usage: emulator-smoke.sh <apk> <out dir>}
out=${2:?usage: emulator-smoke.sh <apk> <out dir>}
here=$(cd "$(dirname "$0")" && pwd)
adb=${ADB:-adb}
port=18144
ws_port=18194
expected_checks=13
mkdir -p "$out"

python3 "$here/mock_core.py" --port "$port" --ws-port "$ws_port" > "$out/mock-core.log" 2>&1 &
mock=$!
trap 'kill "$mock" 2>/dev/null || true' EXIT
for _ in $(seq 1 50); do
  curl -fsS "http://127.0.0.1:$port/__mock/summary" > /dev/null 2>&1 && break
  sleep 0.2
done

"$adb" reverse "tcp:$port" "tcp:$port"
"$adb" reverse "tcp:$ws_port" "tcp:$ws_port"
"$adb" install -r "$apk"
"$adb" shell getprop ro.build.version.sdk > "$out/device-sdk.txt"
"$adb" shell getprop ro.product.cpu.abi > "$out/device-abi.txt"
echo "device API $(tr -d '\r' < "$out/device-sdk.txt"), ABI $(tr -d '\r' < "$out/device-abi.txt")"
api=$(tr -d '\r' < "$out/device-sdk.txt")
if [ -n "${EXPECT_API:-}" ] && [ "$api" != "$EXPECT_API" ]; then
  echo "the device runs API $api, expected $EXPECT_API"; exit 1
fi

"$adb" logcat -c
"$adb" shell am start -W -n io.mozia.sample/.MainActivity \
  -e url "http://127.0.0.1:$port" -e appKey mock-client-key -e appId 3000000000 \
  -e collectionId 3000000010 -e collection notes -e typedCollectionId 3000000011 \
  -e reverbKey mock-reverb-key -e reverbHost 127.0.0.1 -e reverbPort "$ws_port"

result=""
for _ in $(seq 1 120); do
  "$adb" logcat -d -s MOZIA_SAMPLE:I > "$out/logcat-sample.txt"
  result=$(sed -n 's/.*MOZIA_SAMPLE[^:]*: \(RESULT .*\)/\1/p' "$out/logcat-sample.txt" | tr -d '\r')
  [ -n "$result" ] && break
  sleep 1
done
"$adb" logcat -d > "$out/logcat-full.txt" || true
cat "$out/logcat-sample.txt"
curl -fsS "http://127.0.0.1:$port/__mock/summary" > "$out/mock-summary.json"
echo "mock summary:"; cat "$out/mock-summary.json"; echo

"$adb" uninstall io.mozia.sample > /dev/null || true
"$adb" reverse --remove-all || true

fail=0
if [ "$result" != "RESULT pass=$expected_checks fail=0" ]; then
  echo "sample result: '${result:-none}', expected 'RESULT pass=$expected_checks fail=0'"
  fail=1
fi
python3 - "$out/mock-summary.json" <<'PY' || fail=1
import json, sys
s = json.load(open(sys.argv[1], encoding="utf-8"))
need = ["ws_open", "subscribe", "channel_auth", "joined", "event record.created",
        "pusher_unsubscribe", "unsubscribe", "ws_closed_1000"]
missing = [m for m in need if not s["milestones"].get(m)]
query = [k for k in s["milestones"] if k.startswith("query where=")]
problems = []
if s["violations"]:
    problems.append(f"{len(s['violations'])} contract violation(s): {s['violations']}")
if missing:
    problems.append(f"realtime milestones not reached: {missing}")
if 'query where={"title": "مرحبا R8"}' not in query:
    problems.append(f"the where clause did not arrive intact: {query}")
print("\n".join(problems) if problems else "mock: no violations, every milestone reached, where intact")
sys.exit(1 if problems else 0)
PY
exit "$fail"
