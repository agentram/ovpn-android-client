# Architecture

Jetpack Compose presents subscription activation, profile selection and connection
status. The Android foreground VPN service owns the system TUN and passes its
descriptor to the Go/Xray bridge. Android Keystore protects stored access and profile data. Diagnostic reports are generated locally and shared explicitly.

Use a one-time access code, QR, HTTPS subscription URL, or a supported VLESS link.

The application source and the pinned core are combined only in the ignored
build directory. The public OVPN repository publishes the CLI and server
components. The application jobs run in this repository.
