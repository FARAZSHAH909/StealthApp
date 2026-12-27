# Release Keystore Rotation Runbook (`AND-03`)

Do **NOT** swap `app/debug.keystore` while an active `Device Owner` phone is relying on OTA updates,
because Android rejects same-package updates signed by a different certificate.

## During Your Next Planned Fresh Provisioning Window:
1. Generate a private release keystore **outside** the repository:
   ```powershell
   keytool -genkeypair -v -keystore C:\keys\antitheft-release.jks -alias antitheft -keyalg RSA -keysize 4096 -validity 10000
   ```
2. Base64-encode the keystore and save ONLY in **GitHub Repository Secrets**:
   - `RELEASE_KEYSTORE_BASE64`
   - `RELEASE_STORE_PASSWORD`
   - `RELEASE_KEY_ALIAS`
   - `RELEASE_KEY_PASSWORD`
3. Update `app/build.gradle` `release` signingConfig to read from those env vars instead of `debug.keystore`,
   and switch `.github/workflows/anti_theft_build.yml` from `assembleDebug` to `assembleRelease`.
4. Remove `app/debug.keystore` from Git tracking and purge it from Git history (`git filter-repo`).
5. Restrict the Google Cloud API key in `app/google-services.json` (`AND-13`) strictly to:
   - Package name: `com.notrack.stealth.antitheft`
   - New release keystore SHA-1 and SHA-256 fingerprints.
6. Re-provision the `Device Owner` phone once with the newly signed release APK.
