# Privacy

XrayKeeper Tunnel has no accounts, ads, analytics or crash reporting. It sends nothing to the developers.

## What stays on the phone

- **Your access** (profiles, keys and subscription links) is encrypted with Android Keystore and is not included in backups.
- **QR codes** are read on the phone.
- **Your apps:** the app reads the names of the apps in the launcher when you open **Apps without VPN**, and keeps the ones you choose. The list is not sent anywhere. A report has only the number of apps that go around the VPN, never their names.
- **Reports** leave the phone only when you share them.

To delete everything, clear the app's data. To delete only your access, use **Settings → Manage access**.

## Who the app talks to

| Who | When | Why |
| --- | --- | --- |
| Your VPN server | While the VPN is on, and during **Find the best connection** | Carries your traffic. The person who runs it can see which servers you connect to, and decides what is recorded. |
| Your subscription server | When you add access and when the list updates | Gives the list of profiles |
| Cloudflare DNS, `1.1.1.1` | While the VPN is on, through the VPN | Finds the addresses of sites |
| `www.gstatic.com` and `cp.cloudflare.com` | While the VPN is on, and during **Find the best connection**; through your VPN server | Checks that the internet works |
| The two above and `www.apple.com` | While you collect a diagnostic report | Compares the connection with and without the VPN |

The checks do not contain your access or a name.

Apps that you choose in **Apps without VPN** connect directly, as if the VPN was off.

## What a diagnostic report contains

The app and Android versions, the phone model, the network type, the types of your profiles, check results, the number of apps that go around the VPN (without names), and the names of sites opened during the one-minute recording. Codes, keys, links and server addresses are removed.

The page for app stores is [android-privacy.html](android-privacy.html).
