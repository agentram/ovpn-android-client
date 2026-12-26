# Changelog

## 0.8.0

- **Apps without VPN** in Settings: choose apps that go around the VPN. The list is empty by default and stays on the phone. These apps show your real IP address and are not protected. They can still see that a VPN is on, so some may still refuse to work (#7).
- A change of the list while the VPN is on starts after a reconnect. The app says so and offers it on every page (#7).
- A tile for Quick Settings turns the VPN on and off. On a locked phone it can turn the VPN on; turning it off needs the unlock (#7).
- **Disconnect** in the notification asks to unlock the phone. On Android 10 and 11, which cannot ask, the button is gone and a tap opens the app (#7).
- The app explains the VPN question of Android only while the permission is missing, not after every restart (#7).
- A report has the number of apps that go around the VPN, without their names (#7).

## 0.7.0

- **Find the best connection** checks your connections one after another, without turning the VPN on, and shows which work and how fast they are. You choose one; the app never switches by itself. A connection without encryption is not checked, only offered when no other works (#10).
- The page of a subscription opens the app with one tap. The app shows the address of the server first and asks before it adds anything (#6).
- VLESS over XHTTP with REALITY, and Hysteria2 work. Hysteria2 comes with the next update of the subscription, when the server offers it (#10).
- Links of other apps in a subscription are skipped with a note. Before, one of them broke the whole import (#10).
- Besides the APK for every phone there are smaller ones for ARM64 and x86-64. You can install a smaller one over the general one of the same release, but not the other way round (#6).
- Build with XrayKeeper Core 2.3.0.

## 0.6.0

- O Tunnel is now XrayKeeper Tunnel, with a new icon. Servers, links and subscriptions work as before.
- The application ID changed, so Android installs this version next to O Tunnel, without your access. Add your subscription or link once in the new app. A setup code works only once: if you used one, ask for a new code. Uninstall O Tunnel after the new app connects.
- The diagnostic report stays readable when a subscription link has ordinary values such as `raw=true` or a number. Links, keys, IDs and server names are still removed, also when they are nested or escaped (#5).
- Build with XrayKeeper Core 2.1.0. The VPN engine is the same as in 0.5.4.

## 0.5.4

- This is the first release with a signed APK that you can download and install.
- The app checks the certificate of a TLS server against the system certificates of the phone, as in 0.5.2. The engine in 0.5.3 used only its own list, so a server with a private certificate stopped connecting.
- A diagnostic report of a phone with a new REALITY link is complete again. In 0.5.3 the app took the value of the new parameter for a secret and removed every "true" from the report.
- The README offers the APK first, and the guide shows how to check it.

## 0.5.3

- REALITY links and subscriptions from OVPN Core 1.22.0 and later work. They carry a new parameter, `support-x25519mlkem768`, and earlier versions of the app reject them as unsupported.
- Build with OVPN Core 1.23.0 (`77384be`) and Xray 26.12.22. A server on this Xray refuses apps with an engine older than 26.3.27. Saved profiles and the selected one stay as they are.
- The engine has its own network stack, so the app no longer contains gVisor and patches only the packet counter of the traffic recording.
- The README names no apps of other projects; the client guide of OVPN Core shows how to connect without O Tunnel.

## 0.5.2

- Update the libraries and build tools: Activity 1.13.1, Lifecycle 2.11.1, Gradle 9.9.4, the Go mobile bindings and the vulnerability scanners. The app embeds the same Core.

## 0.5.1

- Rewrite the README and the documentation for new users: how to get the app and connect, a user guide, troubleshooting, privacy and a build guide, with current screenshots. The guide from `apps/android/README.md` is now in `docs/`. The privacy policy names every address that the app checks and the contents of a diagnostic report. The app itself does not change.
- Release the source code under the Apache License 2.0, the same as OVPN Core, in place of the non-commercial license. Third-party components keep their own licenses.
- The APK carries the license notices of the software compiled into the app (`assets/licenses/third-party.txt`).

## 0.5.0

- The home screen shows the flag of the country the VPN connects to in place of the globe, when the profile name starts with one, as Core 1.21.0 publishes it. TalkBack reads the country in words. Names without a flag look as before.
- Add the Trivy scan that Core runs: monthly and by hand while the repository is private, for every change once it is public.

## 0.4.3

- The scheduled package build and dependency audit run monthly instead of weekly to save GitHub Actions minutes. The app itself does not change.

## 0.4.2

- Each engine restart (a retry, a network change, a profile switch) no longer leaves one descriptor open. The packet reader of the old engine already ended; the event descriptor that stops it was never closed. The bridge patches gVisor's fdbased endpoint to release it when Xray closes the Android TUN; the TUN itself stays with the service. The app's licenses now include gVisor, and the dependency scan also checks every pinned module before the local patches replace Xray and gVisor.
- The emulator job runs the Go bridge on Android: a test restarts and switches the engine twelve times and checks that no goroutine or descriptor is left behind.
- Emulator journeys close the share sheet reliably: they wait for it to take focus and press Back only while it keeps it. They answer **Wait** when System UI is slow to respond after boot, and the emulator job frees runner disk space before it starts.
- A test keeps the screen showing a connect or reconnect in progress when the app is opened during one.

## 0.4.1

- Build with OVPN Core 1.18.2 and Go 1.27.5. This picks up the fixes for
  GO-2026-7051 (`golang.org/x/net`) and GO-2026-7052 (Go standard library).
  Xray stays at the same version.

## 0.4.0

- New look shared with OVPN Desk: blue-black base, one cobalt accent, green, amber and red only for state, one icon set. Dark is the default; Light and Same as phone stay in Settings, and a theme chosen earlier is kept.
- Home is one large button whose ring shows the state, a status line, a **This phone → profile** line that animates while traffic flows, profile chips that switch in one tap (also while the VPN is on), and **Something not working?** for the diagnostic report. Plain XHTTP profiles carry an open-lock mark and stay usable.
- First start offers **Scan QR code** and **Enter code**.
- Settings are grouped: access, appearance, language, connection, about.
- When the subscription sends `Subscription-Userinfo`, Settings shows the access end date and traffic used of the limit, and Home warns 7 days before the end or at 80 % of the limit. When the provider withdraws the profiles because access ended or the limit was reached (`OVPN-Subscription-Reason: expired` or `quota`, Core 1.18.0), the profiles are kept and Home says so instead of reporting a connection failure; they work again after the next update.
- If the provider withdraws a running profile for one of these reasons, the VPN turns off with that reason. A passed end date or a full counter alone only warns, since the device clock or a pending refresh can be wrong.
- Switching a running VPN to an unencrypted profile asks first; **Try ⟨next⟩** offers encrypted profiles before unencrypted ones.
- Looping motion stops when the phone turns animations off.
- Emulator journeys select profiles by stable test ids and upload their screenshots.
- The development APK and the unsigned bundle from CI are kept for 3 days. The emulator job gets the APK from the run's cache, and full artifact storage no longer fails a run.

## 0.3.5

- A connect, profile switch or reconnect settles within 25 seconds. Retries inside that time are silent; the app shows one reason: no internet, server not found, server did not answer, sites do not open through the server, or blocked by phone settings.
- After a failed connect or profile switch the VPN turns off, so the regular internet works, and Home offers **Try ⟨next profile⟩**. Profiles are never switched automatically.
- While connected the app checks every 60 seconds, repeats a failed check after 10 seconds and reconnects once before it shows a problem.
- Changing the connection mode (IPv4 compatibility / IPv4 and IPv6) while connected reconnects with the new routes.
- A subscription refresh that changes or removes the running profile continues with the profile of the same name, or the first one of the list, instead of disconnecting.

## 0.3.4

- Release docs list TCP/TLS, TCP/REALITY and XHTTP with VLESS Encryption as the supported transports; there is no separate Play build.

## 0.3.3

- Keep Go and Gradle caches on `main`: the Android package job runs there when a cache key input changes and weekly, without uploading packages. The emulator job restores the same Go cache.

## 0.3.2

- Make the emulator journey switch to root reliably: retry `adb root` after a dropped connection, accept it only when the device reports uid 0, and show the ADB error on failure.

## 0.3.1

- `scripts/check_local.sh` no longer requires a version increase on Dependabot pull requests, matching the Quality workflow; every other check still runs.

## 0.3.0

- Help has one **Collect diagnostic report** flow: it checks three HTTPS targets, records the sites opened for a minute and shares one JSON file with a short summary on top (schema 2).
- The report adds the app build and Core pin, device, power saving, VPN permission and always-on state, network type, IP families, DNS, MTU and private DNS, every imported or rejected profile with its transport, subscription refresh results, engine runs with traffic totals, a connection timeline, per-site outcomes and recent engine warnings.
- Server addresses, user IDs, keys, paths, subscription links and access codes are removed before the report is shown or shared; unknown public DNS addresses are reduced to their family.
- Rejected subscription profiles are kept with their reason so the report can list them.

## 0.2.4

- Compile against Android API 37.2, required by Compose 1.13. Local builds need SDK package `platforms;android-37.2`.

## 0.2.3

- Build with OVPN Core 1.14.2.

## 0.2.2

- Local checks on `main` or a merged commit no longer fail the version step; the increase is required only for commits not yet on `main`.

## 0.2.1

- Run the Android packages and emulator journeys on demand with the `ci:full` label or manually; run the same checks locally with `scripts/check_local.sh`.
- Group Gradle dependency updates into one PR.
- `scripts/check_local.sh --post-status` posts a `local/android` commit status on the tested PR head when every check passes.

## 0.2.0

- Connect with XHTTP profiles from OVPN Core: XHTTP with VLESS Encryption, and plain XHTTP as a fallback for networks that block the other profiles.
- Cover both XHTTP profiles in the emulator journey and in an end-to-end bridge test through the protected socket dialer.

## 0.1.3

- Sniff HTTP, TLS and QUIC server names in the tunnel so the server resolves them. Browsers that picked an IPv6 address no longer get an empty response from servers with IPv4-only egress.
- Update OVPN Core to 1.13.4.
- Do not require a version bump on Dependabot pull requests; their release metadata must still be consistent.

## 0.1.2

- Update GitHub issue and pull request templates to record ownership, review decisions, and release evidence.

## 0.1.1

- Update OkHttp to 5.5.1 for CVE-2026-111943.
- Update Gradle, Android Gradle Plugin, Compose compiler and the pinned Go setup action.
- Update the JVM-test JSON dependency for CVE-2026-59171.
- Run validation and build downloadable development packages before merge.

## 0.1.0

- Activate with a one-time code or HTTPS subscription, refresh profiles automatically, and migrate saved profiles from the retired account flow.
- Use VLESS TCP/TLS or TCP/REALITY Vision with UDP/443 enabled in the runtime.
- Choose a profile from the connection screen and use localized help in English, Russian, or Simplified Chinese.
- Use IPv4 compatibility for a server without IPv6 egress. Android blocks IPv6 in this mode. The regular build defaults to IPv4 and IPv6.
- Run a VPN-bound diagnostic or record a traffic trace with manual stop and a ten-minute limit. Share a bounded JSON report with network transitions and diagnostics.
- Keep the VPN interface during profile changes and reconnects. Import QR codes from the camera or photos.
- Build Android independently against the pinned OVPN Core.
