# O Tunnel for Android

Version **0.4.0**. Connect with an access code or an HTTPS subscription over TCP/TLS, TCP/REALITY or XHTTP. Use IPv4 compatibility for servers without IPv6 and collect a redacted diagnostic report from Help. Requires Android 10 or later.

## Get the app

Run the relevant package workflow in GitHub Actions and download its artifact.
A versioned debug APK for sideloading and an unsigned AAB for packaging validation. The APK installs alongside the distribution app as a separate test app.

## Build from source

Install Go, Python 3.12+, JDK 17, and SDK/NDK packages listed in [the Android guide](apps/android/README.md).

```sh
python3 scripts/prepare_core.py
cd .build/core/apps/android
./build-core.sh
./gradlew :app:assembleDebug
```

Build from a clean commit. The preparation script checks out the public
[OVPN core](https://github.com/agentram/ovpn) revision in `OVPN_CORE_COMMIT`
and adds this repository’s tracked application source under `.build/core`.
Update the core pin in a reviewed PR. This repository defines the app
version in `VERSION` and lists changes in [CHANGELOG.md](CHANGELOG.md).

## Screenshot

<img src="docs/screenshots/setup.png" width="300" alt="O Tunnel setup screen before importing an access code">

## Documentation

- [Setup and usage](apps/android/README.md)
- [Architecture](docs/architecture.md)
- [Testing, artifacts, and release settings](docs/release.md)
- [Contributing](CONTRIBUTING.md) and [security reporting](SECURITY.md)
