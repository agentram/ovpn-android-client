<h1 align="center">
  <picture>
    <source media="(prefers-color-scheme: light)" srcset="docs/screenshots/hero-light.svg">
    <img src="docs/screenshots/hero-dark.svg" width="100%" alt="XrayKeeper Tunnel for Android: scan a code, press one button">
  </picture>
</h1>

<p align="center">
  <a href="https://github.com/agentram/xraykeeper-android/stargazers"><img src="https://img.shields.io/github/stars/agentram/xraykeeper-android?style=flat&logo=github&color=4c7dff" alt="GitHub stars"></a>
  <a href="https://github.com/agentram/xraykeeper-android/actions/workflows/quality.yml"><img src="https://github.com/agentram/xraykeeper-android/actions/workflows/quality.yml/badge.svg" alt="Quality"></a>
  <a href="docs/guide.md"><img src="https://img.shields.io/badge/platform-Android%2010%2B-111a30" alt="XrayKeeper Tunnel for Android"></a>
  <a href="https://github.com/agentram/xraykeeper-android/commits/main"><img src="https://img.shields.io/github/last-commit/agentram/xraykeeper-android?color=2fd98b" alt="Last commit"></a>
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
> **Got a QR code and want to connect today?** [Install XrayKeeper Tunnel](#install-the-app) and scan the code. A link that starts with `vless://` also works in other VPN apps that support VLESS: see the [client guide](https://github.com/agentram/xraykeeper/blob/main/docs/clients.md#en-section-5).

Version **0.8.0**. [Install the app](#install-the-app) · [Connect](#connect) · [User guide](docs/guide.md) · [All documentation](docs/README.md)

## What you need

- A phone with Android 10 or later.
- Access to a VPN server: a QR code, a setup code or a link. XrayKeeper Tunnel does not sell or include VPN servers. Ask the person who runs your server, or [set up your own](https://github.com/agentram/xraykeeper).

## Install the app

1. On the phone, download [`xraykeeper-tunnel-android.apk`](https://github.com/agentram/xraykeeper-android/releases/latest/download/xraykeeper-tunnel-android.apk).
2. Open the file. Android asks to allow installation from your browser or file manager: allow it and select **Install**.

XrayKeeper Tunnel is not in Google Play yet. New versions appear in [Releases](https://github.com/agentram/xraykeeper-android/releases): install the new APK over the old one, and your access stays. O Tunnel, the app before version 0.6.0, is a separate app: see the [changelog](CHANGELOG.md). To check the file first, see [check the APK](docs/guide.md#check-the-apk). You can also [build the app from source](docs/build.md).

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
- **Lets apps go without the VPN.** Choose the ones that refuse it, such as a banking app. All apps use the VPN by default.
- **Turns on from Quick Settings** with one tap.
- **Offers another way** when a network blocks one profile. You decide; it never switches by itself.
- **Helps to find a problem.** **Something not working?** makes a report without keys or server addresses. You choose whom to send it to.
- **No account, ads or analytics.** See [privacy](docs/privacy.md).

The app is in English, Russian and Chinese, with a dark and a light theme.

## The XrayKeeper projects

```mermaid
flowchart LR
  desk["Person who runs the server<br/>(XrayKeeper Desk or Core)"] -->|"sets up"| server["VPN server"]
  desk -.->|"QR code or link"| app["XrayKeeper Tunnel<br/>(this app)"]
  app -->|VPN| server
  server --> net["Internet"]
```

- [XrayKeeper Core](https://github.com/agentram/xraykeeper): the server software and its command line.
- [XrayKeeper Desk](https://github.com/agentram/xraykeeper-desk): a desktop app to manage servers and share access.
- XrayKeeper Tunnel for iOS: the same app for iPhone, as [source code](https://github.com/agentram/xraykeeper-ios) only.

## Help

- [Troubleshooting](docs/troubleshooting.md)
- [Questions](https://github.com/agentram/xraykeeper/discussions) and [bug reports](https://github.com/agentram/xraykeeper-android/issues). Never post your QR code, setup code or link.
- [Security problems](SECURITY.md): report them privately.
- [Contributing](CONTRIBUTING.md) and [changelog](CHANGELOG.md)

## License

XrayKeeper Tunnel is licensed under the [Apache License 2.0](LICENSE), the same as XrayKeeper Core. It permits commercial use under its terms. Third-party components keep their own licenses; the build collects them in `assets/licenses/third-party.txt` inside the APK.
