# Build from source

## Install the tools

- Python 3.12+ and Git
- JDK 17
- Go, the version in [`.go-version`](../.go-version)
- Android SDK command-line tools with these packages:

```sh
sdkmanager "platform-tools" "platforms;android-37.2" "build-tools;36.0.0" "ndk;28.2.13676358"
```

Set `JAVA_HOME` to the JDK and `ANDROID_HOME` to the SDK folder.

## Build

From the repository root:

```sh
python3 scripts/prepare_core.py
cd .build/core/apps/android
./build-core.sh
./gradlew :app:assembleDebug
```

`prepare_core.py` downloads the version of [XrayKeeper Core](https://github.com/agentram/xraykeeper) in `XRAYKEEPER_CORE_COMMIT` and puts this app's source next to it in `.build/core`. It stops if you have uncommitted changes. `build-core.sh` builds the Go library with the VPN engine for ARM64 and x86-64.

To also get a smaller APK for each processor type, set a version code that is a multiple of 10:

```sh
XRAYKEEPER_ANDROID_VERSION_CODE=10 XRAYKEEPER_ANDROID_SPLIT_APKS=true ./gradlew :app:assembleDebug
```

## Install on a phone

Turn on **USB debugging** in the phone's developer options, connect it and run in the same folder:

```sh
"$ANDROID_HOME/platform-tools/adb" install -r app/build/outputs/apk/debug/app-debug.apk
```

You can also copy the APK to the phone and open it there.

The debug build has its own application ID, `io.github.agentram.xraykeeper.tunnel.dev`, so it installs next to a release build. It is signed with the debug key of your computer. An APK from another computer does not install over it; remove the old one first, which also removes the saved access.

## Packages from GitHub Actions

The **Android** workflow makes a debug APK on demand. If a recent run in [Actions](https://github.com/agentram/xraykeeper-android/actions) has one, you can download it with a GitHub account.

## Test

```sh
scripts/check_local.sh
```

See [checks, packages and signing](release.md).
