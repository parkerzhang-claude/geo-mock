# Geo Mock

An Android app that takes a position from an NMEA feed on your own network and publishes it to the
system as a mock GPS location, so every app on the phone sees that position.

Kotlin + Jetpack Compose (Material 3, dynamic colour), no third-party UI or networking library.
Built in CI on every push: unit tests, Android lint, release APK.

The mocked locations keep the system `isMock` flag. Nothing here hides that the position is
simulated, and nothing here is meant to deceive another app or service.

## How it works

```
NMEA TCP source (GGA/RMC, 1 Hz)                 Android phone
  e.g. a box on your LAN at 10.0.0.20:3001  ->  Geo Mock foreground service
                                                  |- LocationManager "gps"     test provider
                                                  |- LocationManager "network" test provider
                                                  `- Play services fused provider, mock mode
```

- **Parser** (`NmeaParser.kt`): minimal NMEA 0183. `GGA` and `RMC` only, checksum verified, anything
  that is not a valid fix returns `null`. `GGA` quality `0` and `RMC` status `V` are rejected.
- **Service** (`MockSyncService.kt`): a `specialUse` foreground service holds the TCP socket, parses
  each line and pushes it to the three providers above. Notification shows phase and endpoint and
  carries open / stop actions.
- **Two addresses**: a main address and an optional backup, tried in that order. A host that accepts
  the connection but sends no line counts as failed, so a tunnel app that swallows the connect does
  not look like success. After a session that did receive data, the next attempt starts from the main
  address again.
- **Reconnect backoff** 2-4-8-15-30 s. **Stale guard**: no valid fix for N seconds (5/10/30,
  configurable) removes the test providers, so the phone falls back to real positioning instead of
  freezing on the last mocked point.
- **Provider re-add**: if something else removes our test provider (another mock app, the user
  re-picking the mock location app), `setTestProviderLocation` throws `IllegalArgumentException`; the
  service registers once more and retries, and counts the event in the UI.
- **Quick Settings tile** for one-tap start/stop. When Android refuses a background
  foreground-service start, the tile goes through an invisible trampoline activity instead.
- **Resume after reboot or app update**, but only if the user left it running.
- **Battery**: errors-only logging by default (verbose is a switch in Settings), and the notification
  and tile are refreshed only when the phase changes, not on every fix.

### No address is built in

A fresh install has no server address. Every entry point - app, tile, trampoline, boot resume - ends
in a `NOT CONFIGURED` state that connects to nothing and retries nothing until an address is saved.
Upgrading from 0.3.3 or earlier drops the address that build shipped as its default, because nobody
chose it; any address you saved yourself is kept.

## Try it

A demo NMEA source is included: `demo/nmea_demo_server.py`, standard library only. It streams
1 Hz `GGA` + `RMC` and announces three points (default: the Changi Airport reference point,
1.35921, 103.98933, from the Singapore AIP AD 2 WSSS chart). Run it anywhere the phone can reach -
a laptop, or a router with `python3`:

```
python3 demo/nmea_demo_server.py --host 0.0.0.0 --port 3001
```

Install the app, grant what it needs, point it at that host:

```
adb install -r app-release.apk
adb shell appops set io.geosync.mock android:mock_location allow
adb shell pm grant io.geosync.mock android.permission.POST_NOTIFICATIONS
adb shell pm grant io.geosync.mock android.permission.ACCESS_FINE_LOCATION
adb shell am start -n io.geosync.mock/.MainActivity
```

Enter the address and port in **Settings**, then tap the big toggle. `Mock location app` must be set
to Geo Mock in Developer options - the app's **permission diagnostics** card checks that, the
location and notification permissions, and the battery exemption, each with a button to the right
settings screen. To confirm the system really took the position:

```
adb shell dumpsys location | grep -A3 "gps provider \[mock\]"
```

A point can be switched while running, and the app can run a finite test sequence over several
points with a dwell time and a round count, writing a CSV to `Download/GeoMock/`.

### Rollback

Stop in the app (or the tile), `adb uninstall io.geosync.mock`, then Developer options ->
**Select mock location app** -> None.

## Build

GitHub Actions, `.github/workflows/build.yml`: `testReleaseUnitTest lintRelease assembleRelease`.
There is no Gradle wrapper in the repo; CI pins Gradle 8.11.1 and JDK 17. Artifacts:
`geo-mock-release-apk` and, when lint produced one, `lint-report`.

Two things the workflow checks beyond building:

- **versionCode never goes down**, and a changed `versionName` needs a new `versionCode` - otherwise
  the APK silently stops being an in-place upgrade. Compared against the parent commit.
- **Signer certificate and APK SHA-256** are printed with `apksigner` on every build, so the APK you
  install can be matched to the commit that produced it.

Release builds are signed with a fixed key from the repository secrets `GEO_KEYSTORE_B64` and
`GEO_KEYSTORE_PASS` (PKCS#12, base64), so successive builds upgrade in place. A clone or fork
without those secrets still builds and tests: the release APK comes out unsigned, and the workflow
log says so.

R8/minify is off on purpose. Reflection plus Play services would need keep rules, and APK size is
not a constraint for this app.

## Local network access on Android 17

`targetSdk` is **35** deliberately, and `ACCESS_LOCAL_NETWORK` is deliberately **not** declared.

Per [Android's local network permission
documentation](https://developer.android.com/privacy-and-security/local-network-permission):
local network protections are enforced from Android 17 (API level 37) **for apps targeting Android 17
or higher**; apps targeting SDK 36 or lower keep local network access through an implicit grant that
comes with the `INTERNET` permission, and the documentation says not to declare or request
`ACCESS_LOCAL_NETWORK` before targeting SDK 37. The same page notes that when a local network
request does fail for a missing permission, **TCP connections typically surface as a timeout**, with
`EPERM` for UDP.

A timeout is also what an OEM network restriction looks like from inside the app, which is why
`connectError()` turns `EPERM` / `EACCES` / `Permission denied` into an actionable hint pointing at
the per-app network switches rather than printing a raw errno.

Raising `targetSdk` to 37 or higher means declaring `ACCESS_LOCAL_NETWORK` and requesting it at
runtime, and handling denial and revocation.

## Security

The NMEA feed is plaintext with no authentication. Anyone who can reach the port can read the
position being streamed, and anyone who can reach the phone's source can feed it a position. Keep
the port on a LAN or a private tunnel. Do not expose it to the public internet.

The signing key is never in the repository; it lives only in the repository secrets and on the
maintainer's machine. Losing it costs one uninstall and reinstall.

## Permissions, and why

| Permission | Why |
|---|---|
| `INTERNET` | the TCP connection to the NMEA source |
| `ACCESS_MOCK_LOCATION` | mock location, granted through Developer options, not a runtime prompt |
| `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION` | Play services `setMockMode` / `setMockLocation` throw `SecurityException` without them |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE` | the socket has to survive the screen going off |
| `POST_NOTIFICATIONS` | the foreground service notification |
| `RECEIVE_BOOT_COMPLETED` | resume after reboot, only if left running |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | OEM ROMs otherwise kill the socket or the boot start |

## Versions

| Version | Change |
|---|---|
| 0.4.0 | No built-in server address; unconfigured starts end in `NOT CONFIGURED` at every entry point; demo NMEA source added |
| 0.3.3 | A host that connects but never sends a line counts as failed, so the backup address is tried |
| 0.3.2 | Header shows the real `BuildConfig.VERSION_NAME` |
| 0.3.1 | Optional backup address |
| 0.3.0 | Server-announced points, picker, finite test runs with a CSV log |
| 0.2.3 | Resume after reboot / update, battery exemption prompt, actionable hint when networking is blocked |
| 0.2.2 | Declare the location permission the fused mock mode needs |
| 0.2.1 | Mock network provider and Play services fused mock mode, so Google apps stop blending real Wi-Fi fixes |
| 0.2.0 | Kotlin / Compose M3 rewrite, tile, backoff, stale guard, DataStore |

## License

Apache License 2.0 - see [LICENSE](LICENSE).
