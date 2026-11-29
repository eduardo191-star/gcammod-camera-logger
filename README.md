# Camera Logger

Headless Android helper that captures GCam / camera logs through
[Shizuku](https://shizuku.rikka.app/), and prevents Android from killing Termux
while the capture runs.

It exists to debug why photos taken with a ported Google Camera are not saved:
the log is written to `Download/cameralogger/cam_<timestamp>.log` and can be
pulled with `adb pull /sdcard/Download/cameralogger/`.

## How it works

1. The app asks Shizuku for permission (`moe.shizuku.manager.permission.API`).
2. It binds a Shizuku **UserService** (`LogService`), which runs as uid `2000`
   (`shell`) when Shizuku was started over ADB, or uid `0` (`root`).
3. That service records **everything** into a timestamped folder:
   - `logcat.txt` — continuous, unfiltered, `-b all` (main, system, crash,
     events, kernel, radio, vendor buffers)
   - `snapshot_<n>/dmesg.txt` — kernel ring
   - `snapshot_<n>/dropbox_*.txt` — entries from `/data/system/dropbox`
   - `snapshot_<n>/anr_*.txt` — ANR traces from `/data/anr`
   - `snapshot_<n>/tombstone_*.txt` — native crashes from `/data/tombstones`
   - `snapshot_<n>/dumpsys_*.txt` — `media.camera`, `media.audio_flinger`,
     `activity`, `package`, `media.provider`, `meminfo`
   - `snapshot_<n>/ps.txt` — process list
4. A new snapshot runs immediately and then every 30 seconds.
5. `protectTermux()` disables the phantom-process killer and the cached-app
   freezer, so Termux survives being sent to the background.

Output lands in `Download/cameralogger/cam_<timestamp>/` and can be pulled with
`adb pull /sdcard/Download/cameralogger/`.

There is no launcher icon on purpose. Control it from a shell:

```sh
# start capturing
adb shell am start-foreground-service -n com.gcammod.cameralogger/.CaptureService \
    -a com.gcammod.cameralogger.action.START

# stop
adb shell am start-foreground-service -n com.gcammod.cameralogger/.CaptureService \
    -a com.gcammod.cameralogger.action.STOP
```

## Building

CI builds and signs the APK. Locally you need JDK 17 and Android SDK 35:

```sh
export ANDROID_HOME=/path/to/sdk
./gradlew :app:assembleRelease
```

The release build reads `SIGNING_STORE_FILE`, `SIGNING_STORE_PASSWORD`,
`SIGNING_KEY_ALIAS` and `SIGNING_KEY_PASSWORD` from the environment. In CI those
come from repository secrets, so no keystore is committed.

### Repository secrets

| Secret | Contents |
|---|---|
| `KEYSTORE_BASE64` | `base64 -w0 release.jks` |
| `KEYSTORE_PASSWORD` | keystore password |
| `KEY_ALIAS` | signing key alias |
| `KEY_PASSWORD` | key password |

## Permissions

`POST_NOTIFICATIONS`, `FOREGROUND_SERVICE`, `RECEIVE_BOOT_COMPLETED`,
`WAKE_LOCK` and Shizuku's `moe.shizuku.manager.permission.API`. No camera or
storage permission is needed: the privileged service does the work.

## Licence

Apache-2.0. See [LICENSE](LICENSE).
