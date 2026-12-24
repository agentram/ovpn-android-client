<h1 align="center">
  <picture>
    <source media="(prefers-color-scheme: light)" srcset="docs/screenshots/hero-light.svg">
    <img src="docs/screenshots/hero-dark.svg" width="100%" alt="O Tunnel for Android: scan a code, press one button">
  </picture>
</h1>

<p align="center">
  <a href="https://github.com/agentram/ovpn-android-client/stargazers"><img src="https://img.shields.io/github/stars/agentram/ovpn-android-client?style=flat&logo=github&color=4c7dff" alt="GitHub stars"></a>
  <a href="https://github.com/agentram/ovpn-android-client/actions/workflows/quality.yml"><img src="https://github.com/agentram/ovpn-android-client/actions/workflows/quality.yml/badge.svg" alt="Quality"></a>
  <a href="docs/guide.md"><img src="https://img.shields.io/badge/platform-Android%2010%2B-111a30" alt="O Tunnel for Android"></a>
  <a href="https://github.com/agentram/ovpn-android-client/commits/main"><img src="https://img.shields.io/github/last-commit/agentram/ovpn-android-client?color=2fd98b" alt="Last commit"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-Apache--2.0-4c7dff" alt="License: Apache-2.0"></a>
</p>

**Connect to a private VPN with one button.** Scan the QR code you received, press **Connect**, and the app shows whether the internet really works through the VPN.

<p>
  <picture>
    <source media="(prefers-color-scheme: light)" srcset="docs/screenshots/off-light.png">
    <img src="docs/screenshots/off-dark.png" width="270" alt="Phone with the VPN off and a large Connect button">
  </picture>
  <picture>
    <source media="(prefers-color-scheme: light)" srcset="docs/screenshots/connected-light.png">
    <img src="docs/screenshots/connected-dark.png" width="270" alt="Phone with the VPN on, connected to a demo server in Germany">
  </picture>
</p>

*The screenshots show demo servers.*

> [!TIP]
> **Got a QR code and want to connect today?** O Tunnel is not in Google Play yet. If your code or link starts with `vless://`, use a VPN app that supports VLESS: the [client guide](https://github.com/agentram/ovpn/blob/main/docs/clients.md#en-section-5) shows which one and how. A code that starts with `OT1:` works only in O Tunnel: ask the person who sent it for a `vless://` link.

Version **0.5.3**. [Build the app](#build-the-app) · [Connect](#connect) · [User guide](docs/guide.md) · [All documentation](docs/README.md)

## What you need

- A phone with Android 10 or later.
- Access to a VPN server: a QR code, a setup code or a link. O Tunnel does not sell or include VPN servers. Ask the person who runs your server, or [set up your own](https://github.com/agentram/ovpn).

## Build the app

O Tunnel is not in Google Play yet, and there is no signed public APK. You can [build it from source](docs/build.md):

```sh
git clone https://github.com/agentram/ovpn-android-client.git
cd ovpn-android-client
python3 scripts/prepare_core.py
cd .build/core/apps/android
./build-core.sh
./gradlew :app:assembleDebug
```

The APK is `app/build/outputs/apk/debug/app-debug.apk`. The [build guide](docs/build.md) lists the tools you need first.

## Connect

1. Open the app and select **Scan QR code**. If you have a code or a link, select **Enter code** and paste it.
2. Check the profiles that the app found and select **Save**.
3. Press **Connect**. The first time, allow the VPN connection in the Android dialog.
4. Wait for **VPN is on** and "Internet works through the VPN."

It does not connect? The app says why and offers the next profile. See [troubleshooting](docs/troubleshooting.md).

## What it does

- **Tells the truth about the connection.** It opens a test page through the VPN and shows when sites do not open.
- **Shows where you connect:** the country flag and the name of the server.
- **Keeps your access up to date.** With a subscription, new servers appear by themselves, and you see the end date and the traffic that is left.
- **Offers another way** when a network blocks one profile. You decide; it never switches by itself.
- **Helps to find a problem.** **Something not working?** makes a report without keys or server addresses. You choose whom to send it to.
- **No account, ads or analytics.** See [privacy](docs/privacy.md).

The app is in English, Russian and Chinese, with a dark and a light theme.

## The OVPN projects

```mermaid
flowchart LR
  desk["Person who runs the server<br/>(OVPN Desk or Core)"] -->|"sets up"| server["VPN server"]
  desk -.->|"QR code or link"| app["O Tunnel<br/>(this app)"]
  app -->|VPN| server
  server --> net["Internet"]
```

- [OVPN Core](https://github.com/agentram/ovpn): the server software and its command line.
- [OVPN Desk](https://github.com/agentram/ovpn-desktop-manager): a desktop app to manage servers and share access.
- [O Tunnel for iOS](https://github.com/agentram/ovpn-ios-client): the same app for iPhone.

## Help

- [Troubleshooting](docs/troubleshooting.md)
- [Questions](https://github.com/agentram/ovpn/discussions) and [bug reports](https://github.com/agentram/ovpn-android-client/issues). Never post your QR code, setup code or link.
- [Security problems](SECURITY.md): report them privately.
- [Contributing](CONTRIBUTING.md) and [changelog](CHANGELOG.md)

## License

O Tunnel is licensed under the [Apache License 2.0](LICENSE), the same as OVPN Core. It permits commercial use under its terms. Third-party components keep their own licenses; the build collects them in `assets/licenses/third-party.txt` inside the APK.
