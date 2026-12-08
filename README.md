# Ali VPN

Private WireGuard VPN app for Android — Surfshark-style English UI, built for one user only.

- Package: `com.ali.vpn`, version 1.0
- Real WireGuard tunnel via VpnService, kill-switch with single-peer `AllowedIPs = 0.0.0.0/0,::/0`
- Client keys are generated on first launch inside the app; the private key never leaves the phone
- No proxy fallback, no third-party VPN service, no analytics, no ads

## Build

Every push builds a debug APK with GitHub Actions (`.github/workflows/build-apk.yml`).
Download it from the run's Artifacts (`ali-vpn-v1`).

The APK alone does not connect until a real WireGuard server is configured
in the app's Server setup (endpoint + server public key).
