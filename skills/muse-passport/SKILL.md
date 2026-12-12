---
name: muse-passport
description: Build and validate Muse Passport's Android companion, FoloToy ESP32-C3 firmware, or signed OTA site for a self-hosted server. Use for repository setup, first USB installation, and staged releases.
---

# Muse Passport

Work from a checkout containing `android/`, `esp32/`, and `server/`. Use the checkout’s `docs/DEPLOY.md` for commands and supported toolchain versions, and `docs/USE.md` for pairing and updating.

- Determine which artifact the user requested. Generate or reuse the deployment's local keys using `tools/configure_release.py` and `android/tools/setup_signing.py`. Never copy keys, saved device data or account tokens into a public checkout or an update site.
- For an OTA release, use the ESP32-C3 application image and the actual APK from this checkout. Match the embedded versions, sign using the configured manifest key, stage with `server/stage_release.py`, and compare the manifest digests against the packages.
- When the user authorizes deployment, use the configured HTTPS endpoint and explicit SSH destination and site directory with `server/publish.py`. Verify the new signed manifests and payload hashes from the configured HTTPS endpoint.
- A first install, or a change of signing trust, uses the identified USB port. Upgrades within one trust configuration can use the normal App update flow. Ask for the USB port or release destination only when it is needed and unavailable.
