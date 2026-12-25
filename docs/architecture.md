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
- **The TUN stays open** during a reconnect, a network change and a profile switch, so traffic does not go around the VPN. Disconnecting or removing the VPN permission closes it.
- **The app never changes the profile by itself.** It offers encrypted profiles first and one without encryption last.
- **Only the server can end access.** A date that has passed by the phone's clock shows a warning and does not block connecting.

## Network

- By default the TUN takes IPv4 and IPv6. In **IPv4 compatibility** mode Android blocks IPv6 while the VPN is on.
- DNS goes to `1.1.1.1` through the tunnel.
- The address of the VPN server is resolved on the physical network. The only sockets outside the TUN are protected connections to that server.
- A private build can start in IPv4 mode: set `XRAYKEEPER_ANDROID_DEFAULT_IPV4_ONLY=true` for the build.

## Data

- Access is encrypted with a key in Android Keystore. Backups are off.
- Reports are built on the phone from fields that are known to be safe. See [privacy](privacy.md).
- Installing a new version with the same signing key keeps profiles, subscriptions and the selected profile.
