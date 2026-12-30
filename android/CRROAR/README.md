# CR-ROAR Android app

*Remote Orbbec Android Relay — streamlined fork of [CR-BYOB](https://github.com/NickLD/CR-BYOB) by [NickLD](https://github.com/NickLD) (MIT License).*

Pure Java Android app with zero Google Play Services and zero runtime third-party dependencies, built with Gradle (wrapper in `android/`).

```bash
cd android
./gradlew :CRROAR:testDebugUnitTest :CRROAR:lintDebug :CRROAR:assembleDebug :CRROAR:assembleRelease
cd CRROAR && ./build.sh    # debug build, install on connected phone, and launch
```

- [Project README](../../README.md) — setup, diagnostic exports, and build instructions.
- [CR-Scan Raptor Pro Max notes](../../docs/raptor-pro-max.md) — hardware test log and room-scanning tips.
- [Changelog](../../CHANGELOG.md)
