# Mozia Android sample (R8 check)

A one-screen app that depends on the SDK the way a consumer does, built **minified**
(`isMinifyEnabled = true`, R8 full mode, the AGP 8 default) with no Mozia rules of its own: only
the SDK's consumer rules. On start it runs a scripted pass against a live Mozia Core —
signup, me, records create/query/get/patch/delete (including `PaginatedResponse<MoziaRecord>`),
a 422 and a 404, files upload/list/download/delete, a realtime event, the local push refusal,
login/logout — and logs one `MOZIA_SAMPLE` line per check and a final
`MOZIA_SAMPLE RESULT pass=N fail=M`.

Nothing is built in; everything comes from intent extras (keys are passed at run time and
never committed):

```bash
./gradlew :sample:assembleRelease          # debug-signed, for an emulator only
adb install -r sample/build/outputs/apk/release/sample-release.apk
adb reverse tcp:<core-port> tcp:<core-port>; adb reverse tcp:<reverb-port> tcp:<reverb-port>
adb shell am start -n io.mozia.sample/.MainActivity \
  -e url http://127.0.0.1:<core-port> -e appKey <client key> -e appId <id> \
  -e collectionId <id> -e collection <name readable by app users> \
  -e typedCollectionId <id of a collection with a number field n> \
  -e reverbKey <REVERB_APP_KEY> -e reverbHost 127.0.0.1 -e reverbPort <reverb-port>
adb logcat -s MOZIA_SAMPLE
```

Cleartext HTTP is allowed only to 10.0.2.2, 127.0.0.1 and localhost
(`res/xml/network_security_config.xml`).

## Without a Core: the mock and the API 24 run in CI

`mock_core.py` (Python 3, standard library only) stands in for Core and its Reverb server
on the host: the routes this pass uses, with Core's response shapes and ids above 2^31. It
is strict about what the app sends (app key, JSON first in `Accept`, session on writes, the
`where` clause decoded the way PHP decodes a query string, a multipart `file` part,
`X-Connection-Id` equal to the socket's `socket_id`, the channel signature from
`/broadcasting/auth`) and answers anything else with 400 `MOCK_CONTRACT_VIOLATION`.
`emulator-smoke.sh` runs the pass against it on a booted emulator:

```bash
./gradlew :sample:assembleRelease
EXPECT_API=24 sample/emulator-smoke.sh sample/build/outputs/apk/release/sample-release.apk build/emulator-smoke
```

It passes on `RESULT pass=13 fail=0` with no contract violation and every realtime step seen
by the mock (socket, registration, channel auth, join, event, unsubscribe, close 1000).
CircleCI's `emulator-api24` job runs it on an API 24 emulator with the APK that
`android-checks` built. The mock proves request building, decoding under R8 and the
realtime protocol on an old runtime; it does not replace the live run against Core.
