# OffGrid Mesh

Offline local & emergency messenger: Kotlin, Jetpack Compose, Material 3, post-quantum crypto (Bouncy Castle 1.80).

- Handshake: ML-KEM-1024 + X25519 hybrid, HKDF-SHA384, signed with ML-DSA-87 (`net/SecureSession.kt`)
- Messages: end-to-end sealed envelopes (ML-KEM per message + AES-256-GCM) signed with ML-DSA-87 (`crypto/Envelope.kt`)
- Transports: LAN/Hotspot (UDP + NSD), Wi-Fi Direct, BLE GATT, bridge relay with UUID + TTL
- Storage: Room with AES-256-GCM encrypted fields; attachments encrypted in 64 KB chunks; keys wrapped by Android Keystore
- Build: push to GitHub; `.github/workflows/build.yml` produces `app-debug.apk` and signed `app-release.apk`
  (set secrets KEYSTORE_BASE64, KEYSTORE_PASSWORD, KEY_ALIAS, KEY_PASSWORD for a stable signing key)

Not yet compiled in the authoring environment (no Android SDK / network): expect to fix small compile errors on the first CI run.
