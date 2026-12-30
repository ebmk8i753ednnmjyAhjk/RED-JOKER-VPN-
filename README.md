# RED JOKER VPN

An Android VLESS VPN client with Home, Usage, Logs, and Settings screens. The UI follows the supplied Hokage VPN layout with RED JOKER branding and red accents.

## Servers and VPN

The app runs Xray core through `AndroidLibXrayLite` and Android `VpnService`. Server links can be imported temporarily by long-pressing **Select server** on Home. Imported `vless://` links are encrypted with an Android Keystore AES-GCM key. The parser supports VLESS WebSocket links with TLS or no TLS, including WebSocket path and Host, SNI, fingerprint, and ALPN.

No admin server feed is configured yet, so the picker starts empty and Refresh reports that no feed is available; it does not show placeholder locations. The VPN becomes Connected only after Xray starts and a connectivity probe succeeds. Xray errors are recorded in Logs.

## Build

GitHub Actions downloads the pinned AndroidLibXrayLite v26.12.22 AAR, verifies its SHA-256 (`6dd2e2a0d7a07713790b96109020667594db920153c5a0e924a7dbfa166330e0`), and builds debug and unsigned release APKs on pushes and manual dispatch. Download both from the `RED-JOKER-VPN-APKs` artifact.

For a local build, place the verified `libv2ray.aar` from the [v26.12.22 release](https://github.com/2dust/AndroidLibXrayLite/releases/tag/v26.12.22) at `app/libs/libv2ray.aar`, then run:

```sh
gradle assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.
