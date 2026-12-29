# RED JOKER VPN

An Android WireGuard client with Home, Usage, Logs, and Settings screens. The interface uses a dark RED JOKER theme by default and includes a locally generated app-specific device ID.

## Connect

This repository contains the Android client, not a VPN server. To connect, import a valid WireGuard `.conf` profile from a server you administer or have permission to use, grant Android's VPN permission, and connect. The app reports **Connected** only after the WireGuard backend reports a recent peer handshake; otherwise it reports **Connection failed** with the reason. Imported profile contents are parsed in memory and are not copied into app storage.

## Build

The GitHub Actions workflow builds a debug APK on pushes to `main` and on manual dispatch. Download `RED-JOKER-VPN-APK` from the completed workflow's artifacts.

To build locally with Android SDK platform 35 and Gradle 8.7:

```sh
gradle assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.
