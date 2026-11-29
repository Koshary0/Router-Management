# ZTE Router Studio — Manage your ZXHN H108N V2.5

An Android app to manage a **ZTE ZXHN H108N V2.5** router from your phone,
talking directly to the router's own admin pages (`getpage.gch`).
Built with Kotlin and Jetpack Compose. The UI is entirely in English (LTR).

## What the app does

- **Login** to the router admin page, supporting both firmware password modes:
  - SHA-256 + salt (random number) when the firmware uses it.
  - The standard ZTE form (password as-is) on older firmware.
- **Router tab:** DSL line telemetry — current and maximum download/upload
  rates, SNR and attenuation. On the WE/TEDATA firmware these values are
  *not* in `Transfer_meaning`: rates are read from the plain `Up/Down kbps`
  table text of `status_dsl_info_t.gch`, and SNR/attenuation from its
  hidden inputs (e.g. `Downstream_noise_margin`), divided by 10.
  Includes a session-duration timer.
- **Devices tab:** connected DHCP clients (name, IP, MAC, lease time) from
  `net_dhcp_dynamic_t.gch`. Device names are decoded from the firmware's
  `\xHH` hex escapes. Tapping a device offers:
  - **Kick (5s):** drops the device via a temporary MAC filter rule that is
    deleted again after 5 seconds — this model has no native deauth.
    Both steps are verified against the router's own responses.
  - **Block MAC Address:** adds a permanent MAC filter rule.
- **Wi-Fi tab:**
  - Change the **SSID** and toggle **Hide SSID** (`net_wlan_essid_t.gch`).
  - Change the **Wi-Fi password** (`net_wlan_secrity_t.gch` — the missing
    "u" is the firmware's own spelling). The current password is never
    displayed or logged.
  - **Wi-Fi Speed Control** (`net_11n_conf_t.gch`): this router exposes no
    verified per-device rate limit page, so speed is influenced via WLAN
    mode (`Standard`), channel width (`BandWidth`), transmit power
    (`TxPower`) and channel (`Channel`), using the router's *own* option
    lists, with Eco / Low / Medium / Max presets (Eco = `b` / 20Mhz / 20%,
    Max = `b,g,n` / 40Mhz / 100%). Applying a standard also sets `11nMode`
    to match (an `n` standard needs `11nMode=1`).
  - **Blocked MACs list** showing the ACL policy, with per-rule **Unblock**
    (`net_wlan_MacFilter_t.gch`).
- **Terminal tab:** a live log of every network request and result
  (capped at 300 lines), a button to dump the raw DSL keys, and
  **Export Router HTML**, which saves the known router pages to
  `zte_h108n_dump.txt` with password-looking values redacted.
- **Settings tab:** gateway IP, username, password, connect/disconnect,
  and **Reboot Router** (`manager_dev_conf_t.gch`).

### How reads and writes work (the Transfer_meaning object model)

On this firmware the raw `<input value="">` attributes of a page are
EMPTY. The real values exist only in `Transfer_meaning('KEY','value')`
script calls, and each key is printed twice: a template block with empty
values first, then the real instance block. The app therefore parses
each page's "object" as: the `fSubmit` input names, each with its LAST
`Transfer_meaning` value (decoded: `\xHH` escapes and HTML entities).
The visible controls (`Frm_DataRates`, `Frm_TxPower`, `Frm_BandWidth`,
`Frm_Mode`) are static selects OUTSIDE `fSubmit`; their option lists are
read from the page HTML so the UI offers exactly what the router offers.

Every write posts the full object back with only the intended fields
changed — exactly the way the firmware's own web UI does — and then
VERIFIES the result by parsing the object out of the POST response
(refetching once when the response carries no state). Details that
matter on this firmware:

- WLAN pages apply with `IF_ACTION=apply`; the Wi-Fi password lives in
  the `KeyPassphrase` field of `net_wlan_secrity_t.gch`.
- The MAC filter has three modes — `Disabled` / `Ban` / `Allow` — and
  blocking only works in **Ban** mode, so the app sets it first when
  needed. Rules are added with `IF_ACTION=new`, `IF_INDEX=-1` and the
  0-based interface index derived from `IF_VIEWID` (WLAN1 -> 0), and
  deleted with `IF_ACTION=delete` + `IF_INDEX=<rule position>`, where
  the position is the rule's index in the ordered `MACAddress`
  `Transfer_meaning` values (empty template and the
  `00:00:00:00:00:00` / `FF:FF:FF:FF:FF:FF` placeholders are not rules).
- Only page names verified on this firmware are ever requested, because
  asking this router for a non-existent page drops the session. If a
  session does drop, the app performs one automatic re-login and retries;
  after the first login the working route (plain HTTP, or HTTPS with its
  TLS mode) is remembered, so re-logins skip the probe and are fast.
  Fetched Wi-Fi/MAC pages are also cached for 15 seconds, and a POST
  response replaces the cached copy, which keeps multi-step operations
  (mode set + add + verify) quick on this slow router.
- The router closes POST connections without a TLS `close_notify` alert;
  that specific failure is treated as "command executed" and logged as a
  warning, not an error.

## Supported router

- ZTE ZXHN H108N V2.5 only (`.gch` pages, `Frm_Logintoken` login),
  verified against the WE/TEDATA firmware.
- Similar ZTE models with the same interface may partially work, but are
  untested.

Verified page map for this firmware:

| Feature | Page |
| --- | --- |
| DSL status | `status_dsl_info_t.gch` |
| DHCP clients | `net_dhcp_dynamic_t.gch` |
| WLAN associated clients | `net_wlan_assoc_t.gch` |
| SSID / hide SSID | `net_wlan_essid_t.gch` |
| Wi-Fi password / security | `net_wlan_secrity_t.gch` |
| WLAN mode / bandwidth / TX power | `net_11n_conf_t.gch` |
| WLAN MAC filter | `net_wlan_MacFilter_t.gch` |
| Reboot | `manager_dev_conf_t.gch` |

## Building

### GitHub Actions (easiest)

Every push to `main`/`master` runs the workflow in
`.github/workflows/build-apk.yml`: unit tests, lint (report-only), a
release build, an uploaded APK artifact, and publishing to Releases
under the `latest` tag.

### Local build

1. Open the project in Android Studio (Ladybug or newer) — it generates
   the Gradle Wrapper and syncs the project automatically.
2. Or, from a terminal, generate the wrapper once and build:

   ```bash
   gradle wrapper        # one time only, generates gradlew + gradle-wrapper.jar
   ./gradlew assembleRelease
   ```

The repo ships `gradle/wrapper/gradle-wrapper.properties` (Gradle 8.9);
the `gradle-wrapper.jar` and scripts are generated artifacts and are
never written by hand.

### Requirements

- JDK 17
- Android SDK — compileSdk/targetSdk 35, minSdk 24
- AGP 8.7.3, Kotlin 2.0.21, Compose BOM 2024.12.01

## Testing

Two layers of JVM tests live in `app/src/test/` and run in CI on every
push (`testDebugUnitTest`):

- **Unit tests** for the pure parsing helpers in `RouterParsers.kt`:
  the Transfer_meaning object model (last value wins), the generic form
  engine, DSL parsing from table pairs / hidden inputs / labelled
  status rows, static select options, and host normalization.
- **`MockRouterIntegrationTest`** — an end-to-end test that runs the
  *real* `ZteRouterClient` (constructed with a null `Context`) against
  an in-process mock of the H108N V2.5 firmware served by the JDK's
  `HttpServer` on 127.0.0.1. The mock reproduces the firmware protocol
  faithfully (login token + session cookie, Transfer_meaning object
  pages, `IF_ACTION` apply/new/delete semantics, one-shot session
  expiry), and the test drives a full scenario through it: login, DSL
  stats, DHCP devices, Wi-Fi read/apply, SSID and password changes,
  block / kick / unblock, automatic re-login after a dropped session,
  and a redacted HTML export. This catches protocol regressions
  without needing the physical router.

## Security notes (important)

- **Legacy TLS, on purpose:** this router's firmware only speaks TLS 1.0
  with classic cipher suites, so the app uses the BouncyCastle JSSE
  provider with a custom socket factory, and clears the
  `jdk.tls.disabledAlgorithms` restriction inside the app process. That
  weakens TLS policy process-wide and is only acceptable because the app
  talks exclusively to the user's own router on the local network.
  **Never reuse this code to talk to any internet server.** The router's
  certificate is self-signed, so the client uses a dedicated trust
  manager scoped to the router only.
- **Password stored encrypted:** connection details are kept in
  `EncryptedSharedPreferences` (AES-256 key in the Android Keystore) via
  `data/RouterPreferences.kt`, with a "remember password" option — when
  it is off, the password is never persisted. Values stored in plain text
  by older versions are migrated and wiped on first launch.
- **The Wi-Fi password is never logged** and is redacted in HTML exports.
- **Release signing:** pass your own keystore through the `RELEASE_*`
  environment variables (see the comments in `app/build.gradle.kts`) for
  public distribution; without them the build falls back to the debug key
  so the direct APK from Releases stays installable for sideloading.
  Never commit a keystore or its passwords to git.
- **Cleartext is restricted** to a list of common private gateway
  addresses in `network_security_config.xml` (Android does not support
  CIDR in that file, so addresses are listed explicitly), and
  `allowBackup=false` is set in the manifest.
- Router traffic is bound to the Wi-Fi network when one is available, so
  requests are not routed over mobile data.

## Project structure

```text
app/src/main/java/com/example/ztemanager/
├── MainActivity.kt            # thin entry point only (Activity + setContent)
├── data/
│   └── RouterPreferences.kt   # encrypted settings storage + legacy migration
├── network/
│   ├── ZteRouterClient.kt     # HTTP client: login, DSL, DHCP, Wi-Fi RMW,
│   │                          # MAC filter, kick, reboot, HTML export
│   └── RouterParsers.kt       # pure, unit-tested helpers: form engine,
│                              # DSL parsing, SHA-256, normalizeHost
└── ui/
    ├── RouterStudioApp.kt     # root: tabs + bottom nav + dialogs + export picker
    ├── RouterViewModel.kt     # all state and actions (terminal capped at 300 lines)
    ├── components/
    │   └── StudioComponents.kt
    ├── tabs/
    │   ├── StatusTab.kt       # Router / DSL telemetry
    │   ├── DevicesTab.kt      # DHCP clients + device actions (kick / block)
    │   ├── WifiTab.kt         # SSID, password, speed control, blocked MACs
    │   ├── TerminalTab.kt     # log, dump keys, export
    │   └── SettingsTab.kt     # connection form, reboot
    └── theme/Theme.kt         # color palette
app/src/test/                  # unit tests for RouterParsers
```
