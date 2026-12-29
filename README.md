# RJ JOKER VPN

An Android WireGuard client with Home, Usage, Logs, and Settings screens. It uses the official WireGuard Android tunnel backend; it does not pretend a connection succeeded before a peer handshake is reported.

## Configure a server

This repository does not operate VPN servers. Select a location, open Settings, and enter the WireGuard server endpoint, server public key, allowed IPs, DNS, and client tunnel address from a server you control or are authorized to use. Copy the app's generated public key into that server's peer configuration before connecting. The app creates its WireGuard keypair on first launch and encrypts the private key using Android Keystore (AES-GCM).

The country names are location labels only; no server endpoints are provisioned in the app. Ping appears only when the endpoint responds to an ICMP reachability probe. Public-IP lookup and speed testing require a working tunnel and contact the configured HTTPS test services. Usage history and app preferences are stored locally.

## Build

The GitHub Actions workflow builds a debug APK on pushes and on manual dispatch. Download `RED-JOKER-VPN-APK` from the completed workflow's artifacts.

To build locally with Android SDK platform 35 and Gradle 8.7:

```sh
gradle assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.
