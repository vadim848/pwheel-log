# P.Wheel Log

Unofficial Android logger for the P.Wheel friction e-bike drive (BLE text console).
Read-only: the app sends only whitelisted "show/state/info" commands (`Ble.ALLOWED`) and never changes device settings.

- Background ride logging (foreground service), auto-reconnect
- CSV to `Download/PWheel`
- Event capture (motor faults, assist cut-off, low voltage) with the last ~2 min saved
- Battery estimates: rest voltage, sag, pack resistance, Wh; end-of-charge voltage history
- In-app update from this repo's GitHub releases (Android asks to confirm every install)

Build (Windows, no Gradle): `build.ps1 [-Sdk <Android SDK path>]` — needs JDK 17+ and SDK platforms;android-36 + build-tools;36.1.0.
Release: bump `$ver`/`$verName` in `build.ps1`, build, create release `v<verName>` with the APK attached.

Not affiliated with the device manufacturer. Use at your own risk.
