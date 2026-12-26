# User guide

- [Add access](#add-access)
- [Connect and disconnect](#connect-and-disconnect)
- [Change the profile](#change-the-profile)
- [Find the best connection](#find-the-best-connection)
- [End date and traffic](#end-date-and-traffic)
- [Apps without VPN](#apps-without-vpn)
- [Quick Settings tile](#quick-settings-tile)
- [Manage access](#manage-access)
- [Settings](#settings)
- [Something not working?](#something-not-working)
- [Check the APK](#check-the-apk)

## Add access

You get access from the person who runs the VPN server. It can be:

| What you have | What to do | What it is |
| --- | --- | --- |
| QR code | **Scan QR code**, then **Use camera** or **Choose image** for a picture saved on this phone | Any of the kinds below |
| Setup code | **Enter code** | Works once, for one phone, for 30 minutes |
| Subscription link, `https://…` | **Enter code** | Keeps your list of servers up to date |
| Single profile, `vless://…` or `hysteria2://…` | **Enter code** | One connection that does not update by itself |
| Access page with a button for this app | Press the button | The app opens and shows the server that the link belongs to. Nothing is added until you confirm. |

The app shows how many profiles it found. Select **Save** to keep them. A type of connection that this version does not support is skipped; the others work.

Treat a code or link like a password: anyone who has it can use your access.

## Connect and disconnect

Press the large button. The first time, Android asks to allow the VPN. This permission is needed to send the phone's traffic through the server.

| Status | Meaning |
| --- | --- |
| **VPN is on** | A test page opened through the VPN |
| **Sites do not open** | The VPN is on, but the test page did not open |
| **Reconnecting…** | The network changed or the connection was lost. Your traffic does not go around the VPN, except for the [apps you chose](#apps-without-vpn). |
| **Could not connect** | The VPN is off and your regular internet works |

Connecting takes up to 25 seconds. While the VPN is on, the app repeats the test every minute.

## Change the profile

A profile is one way to connect: a server and a connection method. The line under the button shows the current one, with the flag of its country when the server gives it.

Select another profile under the line, or **Change profile** for the full list. If the VPN is on, it switches without turning off.

If a profile does not work, the app names the reason and offers another with **Try**. It never switches by itself.

A profile with an open lock and the words **Not encrypted** does not hide the sites you open from your network. Use it only if the others do not work.

## Find the best connection

**Find the best connection** opens a test page through every encrypted connection of your server or subscription, one after another. Each takes up to 10 seconds. You see which ones work and how fast they answer: **Fast**, **Normal** or **Slow**. Tap one to use it.

The check does not turn the VPN on or off and does not change your connection. Press **Cancel** or leave the app to stop it. It also stops when the network or the VPN changes: wait until the connection is back and press **Check again**. It never checks a connection that is **Not encrypted**: if nothing else works, the app offers it separately, with a warning. The app also offers it when a connection fails.

## End date and traffic

With a subscription, the home screen warns you 7 days before your access ends and when 80% of the traffic is used. To extend access, ask the person who gave it to you. You do not need a new code.

## Apps without VPN

Some apps, often of banks, refuse to work through a VPN. Open **Settings → Choose apps** and turn on the switch of such an app. By default the list is empty: while the VPN is on, all apps use it.

- **A chosen app goes around the VPN.** Sites and services see your real IP address, and the VPN does not protect it. Choose only the apps that need it.
- **It does not help with every app.** A chosen app can still see that a VPN is on, and may still refuse. Then take it off the list and disconnect the VPN while you use it.
- **A change needs a reconnect.** If the VPN is on, the app says that the VPN still uses the old list. Press **Reconnect** when it suits you.
- **The list has the apps with an icon in the launcher.** Android does not show the others, such as system services, without a permission to see everything on the phone. They stay in the VPN, unless they share a user ID with an app that you choose. **Settings** and other apps that are part of Android itself are not in the list and always use the VPN. The apps of a work profile are not in the list either: the VPN of your personal profile does not cover them.
- **Some apps go together.** Android cannot tell a few apps of the same developer apart, so their switches change at the same time.
- **If you remove a chosen app** from the phone, it is skipped. If you install it again, it goes around the VPN again after the next connect or **Reconnect**.

XrayKeeper Tunnel does not work as an **Always-on VPN**, so Android does not offer **Block connections without VPN** for it, and the chosen apps keep their internet. Where Android blocks such connections, a chosen app has no internet at all; the page of the apps says so if it happens.

## Quick Settings tile

Swipe down twice from the top of the screen, press the pencil and drag **XrayKeeper** to the tiles. The tile shows if the VPN is on, off or connecting. Tap it to turn the VPN on or off.

- Without a connection to use, or if Android still has to ask for the VPN permission, the tile opens the app.
- On a locked phone the tile can turn the VPN on. If another VPN app is on, XrayKeeper Tunnel takes its place, because Android allows only one VPN at a time.
- To turn the VPN off, unlock the phone. This is also true for **Disconnect** in the notification. On Android 10 and 11 the notification has no such button: tap it to open the app.

## Manage access

Open **Settings → Manage access** to:

- Add another code, link or QR code.
- Select **Update list** to get new servers now. The app also does this by itself: when you open it and about every 6 hours.
- **Remove** a subscription or a profile from this phone.

## Settings

| Setting | What it does |
| --- | --- |
| **Appearance** | Dark, light or the same as the phone |
| **Language** | English, Russian, Chinese or the same as the phone |
| **Connection mode** | Keep **IPv4 and IPv6**. Choose **IPv4 compatibility** if some sites do not open and your server has no IPv6. The VPN reconnects when you change it. |
| **Apps without VPN** | [Apps that go around the VPN](#apps-without-vpn) |
| **About** | Versions of the app and of Xray |

## Something not working?

Select **Something not working?** on the home screen, then **Collect diagnostic report**. The app checks the connection and records for a minute. Open the sites that do not work, come back, and select **Share diagnostic report**.

Nothing is sent until you share it. The report has no codes, keys or server addresses, but it **does have the names of the sites you opened** during that minute. Send it only to the person who helps you, not to a public issue.

See also [troubleshooting](troubleshooting.md).

## Check the APK

You can check on a computer that the APK comes from this project.

- **Checksum:** download `SHA256SUMS.txt` from the same [release](https://github.com/agentram/xraykeeper-android/releases) into the folder of the APK and run `shasum -a 256 --check SHA256SUMS.txt` (macOS) or `sha256sum --check SHA256SUMS.txt` (Linux).
- **Signature:** run `apksigner verify --print-certs xraykeeper-tunnel-android.apk`; `apksigner` is part of the Android SDK build tools. The SHA-256 of the certificate must be:

```text
b58bb0b04098c0d2284ce467c84c99e6505aca51568f2122546299c256a4c4e5
```

The phone checks the signature by itself when you update: an APK signed with another key does not install over the app.
