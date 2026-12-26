# Architecture

```mermaid
flowchart LR
  subgraph phone["Phone"]
    ui["Screens<br/>Jetpack Compose"]
    store[("Encrypted access<br/>Android Keystore")]
    service["VPN service<br/>VpnService"]
    bridge["Go library<br/>Xray engine"]
  end
  apps["Other apps"] -->|traffic| service
  ui --> store
  ui -->|"connect, switch"| service
  service -->|TUN| bridge
  bridge -->|"protected socket"| server["VPN server"]
```

| Part | Where | Responsibility |
| --- | --- | --- |
| Screens and state | `apps/android/app` | Access, profiles, status and reports |
| VPN service | `TunnelService.kt` in the same module | Owns the TUN, connects, checks and reconnects |
| Go library | `mobile/androidbridge` | Reads profiles and subscriptions, runs Xray, removes private data from reports |
| XrayKeeper Core | `XRAYKEEPER_CORE_COMMIT` | Pinned Core source with the Xray version |

The app source and Core are combined only in the ignored `.build/core` folder.

## Connection rules

- **One attempt takes up to 25 seconds**, with up to three quiet tries. If it fails, the VPN turns off and the app shows one reason.
- **While connected,** the app opens an HTTPS test page every 60 seconds. It repeats a failed check after 10 seconds and reconnects once before it shows a problem.
- **Checks use only the VPN network.** They fail when the VPN is gone, instead of passing over the regular network.
- **The TUN stays open** during a reconnect, a network change and a profile switch, so traffic does not go around the VPN, except for the apps that the user chose. Disconnecting or removing the VPN permission closes it.
- **The app never changes the profile by itself.** It offers encrypted profiles first and one without encryption last.
- **Only the server can end access.** A date that has passed by the phone's clock shows a warning and does not block connecting.

## Find the best connection

- Each profile gets an engine of its own, without a TUN and without a local port. It opens the test pages through the server and is closed. One profile is checked at a time, for up to 10 seconds.
- A running VPN is not touched. The dialer keeps the server and the sockets of each engine apart, and the check uses protected sockets on the physical network.
- Only encrypted profiles are checked. A check without encryption would show the user ID, which is the same in all profiles, to the network. When every encrypted profile fails, the app offers the unencrypted ones unchecked, after a warning.
- The check ends when the user cancels it or leaves the app, and when the VPN starts, stops, reconnects or changes its profile. When the network changes, the check also ends: the rest is not marked as failed, and no unencrypted profile is offered.
- The delay is the time of a second request on an open connection, without the handshakes.

## Links from the access page

The access page of Core opens the app with an Android `intent:` link that names the package of the app:

```text
intent://add?url=<encoded subscription link>#Intent;scheme=xraykeeper;package=io.github.agentram.xraykeeper.tunnel;S.browser_fallback_url=<encoded download page>;end
```

- Android gives a link with a package only to that app. A plain `xraykeeper://` link could go to any app that claims the scheme, and the secret link with it. Verified `https` links need a fixed list of domains, and every server has its own.
- The address in the fallback has no secret.
- The app accepts only `xraykeeper://add?url=` with one `https` address, and checks it like a pasted one. It shows the server and makes no request before the user confirms. The profiles are saved after a second confirmation, which shows the server again.
- While the user decides, further links are ignored.
- An activity without a screen takes the link and gives it to the app in memory. Its task is not kept in Recents, so Android does not store the secret address.

## Network

- By default the TUN takes IPv4 and IPv6. In **IPv4 compatibility** mode Android blocks IPv6 while the VPN is on.
- DNS goes to `1.1.1.1` through the tunnel.
- The address of the VPN server is resolved on the physical network. The only sockets outside the TUN are protected connections to that server and, during **Find the best connection**, to the other servers of the access.
- A private build can start in IPv4 mode: set `XRAYKEEPER_ANDROID_DEFAULT_IPV4_ONLY=true` for the build.

## Apps without VPN

- The TUN is built with `addDisallowedApplication` for each chosen app. Android fixes the list when it builds the interface, so a change needs a new one: the service builds it and then closes the old one, as for a change of the IP mode. The app compares the list of the running interface with the chosen one and offers the reconnect.
- An app that is not on the phone is skipped. Android routes by user ID: apps that share one are switched together, and an app that was installed again needs a reconnect.
- A `<queries>` element for launcher apps gives the list, not `QUERY_ALL_PACKAGES`. Missing are apps without a launcher icon, which stay in the VPN unless they share a user ID with a chosen app, and apps of other profiles, which this VPN does not cover.
- Apps with a system user ID, such as Settings, are never excluded: hidden parts of Android share it and would leave the VPN with them.
- XrayKeeper Tunnel itself is not in the list and stays in the VPN, because its checks use the VPN network.
- The service opts out of always-on VPN (`SUPPORTS_ALWAYS_ON` is `false`), so Android offers neither that nor **Block connections without VPN**. With that block Android [cuts off excluded apps](https://developer.android.com/develop/connectivity/vpn#blocked-connections). If Android still reports it, the page of the apps shows a warning.

## Quick Settings tile

The tile runs in the process of the VPN service and follows its state while the panel is open. Android starts the process again for an open panel, so after a crash the tile shows that the VPN is off. The tile asks the app for the VPN permission in memory, not in an intent: no other app can make it connect.

## Notification

**Disconnect** in the notification asks to unlock the phone (`setAuthenticationRequired`). Android 10 and 11 cannot ask, so there the notification has no button and opens the app.

## Data

- Access is encrypted with a key in Android Keystore. Backups are off.
- The list of apps without VPN is in the private storage of the app. It is not in logs or reports; a report has only the number of apps that the running VPN leaves out.
- Reports are built on the phone from fields that are known to be safe. See [privacy](privacy.md).
- Installing a new version with the same signing key keeps profiles, subscriptions, the selected profile and the settings.
