# Working on Proxmark Pocket

Android app in Kotlin, Jetpack Compose and Material 3. What it does is in [README.md](README.md).

- **Interface:** read [docs/UI.md](docs/UI.md) first. It covers adding pages, menus, diagnostics and settings, and lists the parts to build them from.
- **Test and build:** `./gradlew testDebugUnitTest assembleDebug`. Needs JDK 17 or newer and Android SDK 35. Add `-Pscreens=build/screens` to save a picture of every page, and look at the ones you changed.
- **Layers:** `ui/` parts know nothing about the app. `screens/` use `ui/` and `PocketModel`. Only `PocketModel` talks to `Radio` and `diagnostics/`.
- **3D viewer:** source is in `art/viewer`, output in `app/src/main/assets/viewer`. Rebuild and test it as described in the README.
- No Internet permission, and no Bluetooth addresses in saved history. Keep it that way.
