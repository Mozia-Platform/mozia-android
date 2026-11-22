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
