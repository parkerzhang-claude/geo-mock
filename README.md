# Geo Mock

*[中文版 / Chinese](README.zh-CN.md)*

An Android app that takes a position from an NMEA feed on your own network and publishes it to the
system as a mock GPS location, so every app on the phone sees that position.

Kotlin + Jetpack Compose (Material 3, dynamic colour), no third-party UI or networking library.
Built in CI on every push: unit tests, Android lint, release APK.

The mocked locations keep the system `isMock` flag. Nothing here hides that the position is
simulated, and nothing here is built to defeat another app's anti-cheat or risk checks.

---

## Screenshots

| | |
|---|---|
| <img src="docs/screenshots/app-running.jpg" width="240"><br>Running: live position, uptime, and the points the server announced | <img src="docs/screenshots/stats-and-test-run.jpg" width="240"><br>A finite test run over several points, with rate, TCP connect time and reconnect counters |
| <img src="docs/screenshots/notification.jpg" width="240"><br>Foreground service notification: phase, endpoint, open / stop | <img src="docs/screenshots/retrying.jpg" width="240"><br>A real failure as the app reports it: `ECONNREFUSED`, and the backoff before the next try |
| <img src="docs/screenshots/google-maps.jpg" width="240"><br>Google Maps resolving to the mocked position | <img src="docs/screenshots/google-earth.jpg" width="240"><br>Google Earth on the same fix |
| <img src="docs/screenshots/developer-options.jpg" width="240"><br>Developer options with Geo Mock selected as the mock location app | <img src="docs/screenshots/quick-settings.jpg" width="240"><br>Quick Settings while the service is running |

Taken on the maintainer's phone running 0.2.x-0.3.x, so the version strings are older than this
release; 0.4.0 changes none of these screens except that an unconfigured install now shows
`NOT CONFIGURED`. The only edit is the Wi-Fi SSID, pixelated in two of them. The `10.0.0.x`
addresses are private-range LAN addresses.

---

## Why this exists

I run IT infrastructure - servers, networks, firewalls, monitoring. I had not written Kotlin before
this, and Android's permission model was, to me, "the user taps Allow".

I needed one Android phone's location to follow an external data source: a TCP feed of NMEA
sentences (`$GPGGA,...`, the text format a GPS module emits). That is a solved problem - app stores
have NTRIP clients that do exactly this. I installed one, filled in host and port, connected.

Timeout.

I spent forty minutes treating it as a network problem: ports, firewall rules, a different address,
a different network, then suspecting a proxy app on the phone. Then I captured on the router and saw
the thing that reframed it: **zero SYN packets.** The connection request never left the phone.

Two `adb` commands later it took about a minute:

```
adb shell dumpsys package <package> | grep targetSdk
adb shell appops get <package>
```

The phone runs Android 17 (API 37). That app targets 37 and does not declare
`ACCESS_LOCAL_NETWORK`. Per [Android's local network permission
documentation](https://developer.android.com/privacy-and-security/local-network-permission), local
network protections are enforced from Android 17 **for apps targeting Android 17 or higher**, which
are blocked from the local network by default; the documented symptom is that **TCP connections
typically result in a timeout error** (`EPERM` for UDP). No error text, no permission prompt.
`appops set` and `pm grant` are no-ops for a permission the manifest never declared, so from the
outside that app simply cannot work on this phone until its author ships a build that declares it.

That left one decision worth making: the restriction applies to apps **targeting** 37 or higher, so
an app that targets 35 is not subject to it. Everything after that decision was implementation.

**The part I actually paid for was the first forty minutes.** When the phone is the suspect, ask the
phone first instead of guessing at everything around it.

## Three things worth writing down

**1. Mock location is not one switch, it is three.** The first working build set the `gps` test
provider, and `adb shell dumpsys location` showed the new coordinates - but the map jumped back and
forth between the target and my real position. Modern Android resolves location over at least three
independent paths: `LocationManager`'s `gps` provider, its `network` provider (cell and Wi-Fi), and
Google Play services' fused provider, which is what most apps actually use. Blocking one leaves the
other two reporting the truth. Taking over all three fixed the jumping - and then the fused
provider's mock calls threw `SecurityException`, because the *caller* must itself hold
`ACCESS_FINE_LOCATION`: to publish a fake position you must first be allowed to read a real one.

**2. Keeping it alive was harder than making it work.** Most versions after the feature was complete
deal with one question - how does this survive on a phone somebody actually uses. A `specialUse`
foreground service so the process is not killed; a Quick Settings tile so you do not have to open
the app; a boot receiver so a reboot or an app update does not silently end it; a battery-exemption
prompt because OEM ROMs kill the socket otherwise; an actionable hint when the OS or the vendor
blocks networking, instead of "connection failed"; exponential backoff; and a stale guard that
removes the test providers when no fix has arrived for N seconds, because falling back to real
positioning beats leaving the system on a frozen coordinate.

**3. A successful connect does not mean a usable link.** 0.3.1 added a backup address, and in
testing it never switched over. The reason: the TCP connection succeeded and not one byte ever
arrived. A VPN or tunnel app on the phone completed the handshake itself, then failed at forwarding
and reset the connection. `connect()` returned success, so the reconnect logic had nothing to fire
on, and the app waited. 0.3.3 counts "connected but no line received" as a failure and moves to the
next address. Infrastructure work is full of this - a port answering is not a service working - but
it was the first time I hit it inside application code.

## What you can verify here

This repository is a **desensitized snapshot**. The original commit history and its build artifacts
stay private, because the early commits and every archived APK contain the address of my own node.
So the account above is a claim, not something you can audit from this repository. Stated plainly,
so nobody has to take my word for more than it is worth.

What you *can* audit here:

- **This repository's CI runs.** Logs on a third-party platform, not written by me. Every run prints
  the signer certificate and the APK SHA-256 with `apksigner`. GitHub only serves those logs to a
  signed-in account, so both values are repeated verbatim in the [v0.4.0 release
  notes](https://github.com/parkerzhang-claude/geo-mock/releases/tag/v0.4.0), which need no account.
- **Release APKs.** Recompute and compare against that log, value for value:
  ```
  sha256sum geo-mock-0.4.0.apk
  apksigner verify --print-certs geo-mock-0.4.0.apk
  ```
  If they differ, the APK did not come from that build. (CI artifacts expire after 90 days; Release
  attachments do not, which is why the APKs live there.)
- **The source and a demo source.** Clone it, run `demo/nmea_demo_server.py`, and watch the
  behaviour described above happen on your own device.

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
  each line and pushes it to the three providers above. The notification shows phase and endpoint
  and carries open / stop actions.
- **Two addresses**: a main address and an optional backup, tried in that order, with the
  "connected but silent" rule from above. After a session that did receive data, the next attempt
  starts from the main address again.
- **Reconnect backoff** 2-4-8-15-30 s. **Stale guard**: no valid fix for N seconds (5/10/30,
  configurable) removes the test providers.
- **Provider re-add**: if something else removes our test provider (another mock app, the user
  re-picking the mock location app), `setTestProviderLocation` throws `IllegalArgumentException`;
  the service registers once more, retries, and counts the event in the UI.
- **Quick Settings tile** for one-tap start/stop. When Android refuses a background
  foreground-service start, the tile goes through an invisible trampoline activity instead.
- **Resume after reboot or app update**, but only if the user left it running.
- **Battery**: errors-only logging by default (verbose is a switch in Settings), and the
  notification and tile are refreshed only when the phase changes, not on every fix.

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
adb install -r geo-mock-0.4.0.apk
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

Three things the workflow checks beyond building, all of them habits from infrastructure work rather
than features:

- **lint must pass** (`lintRelease`), not just the compiler.
- **versionCode never goes down**, and a changed `versionName` needs a new `versionCode` - otherwise
  the APK silently stops being an in-place upgrade. Compared against the parent commit.
- **Signer certificate and APK SHA-256** are printed with `apksigner` on every build, so an APK can
  be matched to the commit that produced it. This one was an afterthought, and it turned out to be
  the whole basis of the verification section above.

Release builds are signed with a fixed key from the repository secrets `GEO_KEYSTORE_B64` and
`GEO_KEYSTORE_PASS` (PKCS#12, base64), so successive builds upgrade in place - the key was generated
with `openssl` rather than `keytool`, since the machine had no JDK. A clone or fork without those
secrets still builds and tests; the release APK comes out unsigned and the workflow log says so.
In this repository the key is not optional: a missing secret, or an APK that fails
`apksigner verify`, fails the run. A green build here therefore means the APK really was signed
with the release key.

R8/minify is off on purpose. Reflection plus Play services would need keep rules, and APK size is
not a constraint for this app.

## Local network access on Android 17

`targetSdk` is **35** in `app/build.gradle.kts`, deliberately, and `ACCESS_LOCAL_NETWORK` is
deliberately **not** declared. This is not a setting nobody maintained.

Per the [local network permission
documentation](https://developer.android.com/privacy-and-security/local-network-permission): local
network protections are enforced from Android 17 (API level 37) **for apps targeting Android 17 or
higher**; apps targeting SDK 36 or lower keep local network access through an implicit grant that
comes with the `INTERNET` permission, and the documentation says not to declare or request
`ACCESS_LOCAL_NETWORK` before targeting SDK 37. The Android 16 opt-in configuration
(`RESTRICT_LOCAL_NETWORK` / `NEARBY_WIFI_DEVICES`) is deprecated. When a local network request does
fail for a missing permission, the same page states that **TCP connections typically result in a
timeout error**, with `EPERM` for UDP.

A timeout is also what an OEM network restriction looks like from inside the app, which is why
`connectError()` turns `EPERM` / `EACCES` / `Permission denied` into an actionable hint pointing at
the per-app network switches rather than printing a raw errno.

Raising `targetSdk` to 37 or higher means declaring `ACCESS_LOCAL_NETWORK`, requesting it at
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

## Intended use

Development and testing of location-dependent functionality: debugging map applications, validating
LBS behaviour, replaying GNSS data. Android's mock location is a platform developer feature and
requires the user to pick a mock location app by hand in Developer options. This project does not
target, and makes no claim about, any application's anti-cheat or risk controls.

## License

Apache License 2.0 - see [LICENSE](LICENSE).
