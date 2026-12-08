# O Tunnel

O Tunnel is the Android client for an existing OVPN installation. On first launch, choose **Enter code** or **Scan QR code**. You can scan with the camera or open a saved QR image. Select **Connect** and approve the Android VPN prompt. The app supports English, Russian and Simplified Chinese in **Settings**.

Administrators can issue a [one-time setup code](https://github.com/agentram/ovpn/blob/main/docs/subscriptions.md#activate-o-tunnel) for a published user subscription. The app also accepts existing VLESS links and HTTPS subscriptions. Use **Settings → Manage access** to add or refresh profiles.

Choose **Change profile** on the home screen to try another TCP/TLS or TCP/REALITY profile. In **Help**, **Collect diagnostic report** checks the connection, records the sites opened for a minute and shares one JSON file. The report stays on the phone until shared. It includes profile names, device and network details and visited site names, but no server addresses, user IDs, keys, paths or subscription links.

## Build and install

Install JDK 17, Python 3.12+, the Go version in `.go-version`, and Android SDK packages `platforms;android-37.2`, `build-tools;36.0.0`, `platform-tools` and `ndk;28.2.13676358`. Set `JAVA_HOME` and `ANDROID_HOME`.

Run from the repository root:

```sh
python3 scripts/prepare_core.py
cd .build/core/apps/android
./build-core.sh
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug :app:bundleRelease
./check-alignment.sh app/build/outputs/apk/debug/app-debug.apk
"$ANDROID_HOME/platform-tools/adb" install -r app/build/outputs/apk/debug/app-debug.apk
```

The app requires Android 10 or later. The build targets API 36 and includes ARM64 and x86-64. The Go bridge uses the Xray revision pinned in the root module. App version, embedded Xray version and privacy information are in **Settings**.

## Tunnel behavior

Android routes IPv4 and IPv6 into the service's TUN by default. For a server without IPv6 egress, select **Settings → Connection mode → IPv4 compatibility**, then disconnect and reconnect. Android blocks IPv6 while this VPN mode is connected, so IPv6-only sites are unavailable. Private pilot builds can preselect this mode with `OVPN_ANDROID_DEFAULT_IPV4_ONLY=true`. The only native outbound sockets outside that TUN are protected TCP connections to the resolved VPN endpoint on the selected physical network. Android resolves the endpoint hostname on that network. The VPN uses `1.1.1.1` for user DNS through the tunnel, and runs HTTPS checks on the VPN network.

The service keeps the TUN in place while reconnecting after a network change or switching profiles. Disconnect or revoke VPN permission to release the TUN. A failed HTTPS check can indicate an unreachable check endpoint, tunnel failure or revoked server access. The app reports an unverified tunnel when Xray is running and the HTTPS check fails.

See [release preparation](../../docs/android-release.md) and [privacy policy](../../docs/android-privacy.html).

## Upgrading from an account build

Install over the existing app with the same signing key. Imported standalone
profiles and direct subscriptions keep their current selection and refresh status.
Cached profiles from the retired sign-in flow remain available until replaced.
Ask the operator for a new setup code or subscription link to resume updates.
