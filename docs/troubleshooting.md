# Troubleshooting

## I cannot add access

| Message | What to do |
| --- | --- |
| This code has expired or was already used | Ask for a new code. A setup code works once and for 30 minutes. |
| This code is incomplete or invalid | Copy the whole code or link again |
| Could not read a QR code in this image | Use the original picture without cropping, or paste the code |
| This version of the app does not support this connection | It is skipped, and the others work. Update the app to use it. |
| No available profiles | The server offers nothing that this app supports. Ask for another code or link. |
| Could not verify the server | The certificate of the subscription server is not valid. Tell the person who runs it. |

## It does not connect

1. Turn off the VPN and open a site. If it does not open, fix the internet connection first.
2. Select **Find the best connection** and tap one that works, or try the profile that the app offers.
3. Try another network: mobile data instead of Wi-Fi, or the other way round. If it helps, the first network blocks this profile.
4. Look at the end date and the traffic on the home screen.
5. Turn off other VPN apps. Android allows only one VPN at a time.

## The VPN is on, but sites do not open

1. Wait a minute: the app reconnects once by itself.
2. Try another profile.
3. If only some sites fail, open **Settings → Connection mode** and choose **IPv4 compatibility**.

## One app does not work with the VPN

Some apps, often of banks, refuse a VPN.

1. Turn on the switch of the app in **Settings → Choose apps** and press **Reconnect**. The app then goes around the VPN and shows your real IP address: see [apps without VPN](guide.md#apps-without-vpn).
2. If it still refuses, it sees that a VPN is on. Take it off the list and disconnect the VPN while you use it.

## The VPN turns off by itself

- Another VPN app took over, or the VPN permission was removed. Connect again.
- Your access ended or the traffic limit is reached.
- The phone stops apps to save power. Allow XrayKeeper Tunnel to work in the background in the phone's battery settings.

## Ask for help

Make a [diagnostic report](guide.md#something-not-working) and send it to the person who runs your server.

If the app itself is wrong, open a [bug report](https://github.com/agentram/xraykeeper-android/issues/new/choose) with the app version, the Android version and the steps. Do not attach your QR code, code, link or the diagnostic report.

Do you run the server? See the [server troubleshooting guide](https://github.com/agentram/xraykeeper/blob/main/docs/troubleshooting.md).
