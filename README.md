# RED JOKER VPN

An Android client for WireGuard with Home, Usage, Logs, and Settings screens. The interface follows the supplied Hokage VPN screen layouts with RED JOKER branding and red accents.

## VPN protocol and servers

The current app uses WireGuard's Android `GoBackend`; it does not implement VLESS. Server locations are labels only and no VPN endpoints are included. Select a location and enter the authorized WireGuard server details from the server-selection flow. Register the generated client public key with that server before connecting. The app generates a WireGuard keypair on first launch and encrypts its private key with Android Keystore.

The app only reports Connected after the WireGuard backend reports a recent peer handshake. Ping values only appear when the endpoint responds to an ICMP reachability probe. Public IP lookup and speed testing use HTTPS services and require a working tunnel. Usage history, device ID, and settings are stored locally.

## Build

GitHub Actions builds a debug APK on pushes and on manual dispatch. Download the `RED-JOKER-VPN-APK` artifact from the completed workflow.

For local builds, use Android SDK platform 35 and Gradle 8.7:

```sh
gradle assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.
