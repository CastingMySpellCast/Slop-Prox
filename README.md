# Proxmark Pocket

A small native Android companion for a Proxmark3 RDV4 with the battery-powered Blue Shark Bluetooth add-on. Built with Kotlin, Jetpack Compose and Material 3. Works offline on Android 8.0 and later.

<p>
  <img src="docs/device.png" width="30%" alt="Device screen in light mode">
  <img src="docs/exploded.png" width="30%" alt="Standalone 3D viewer showing the battery cell and both antenna layers">
  <img src="docs/commands.png" width="30%" alt="Hardware commands and sample Bluetooth response times">
</p>

## Explore the reader

The model greets you on **Device** until your first connection, or until you hide it. After that it’s in **Settings → 3D model**, where you can also put it back on Device. Tap the reader or its **3D** badge to open it. You can explore the model before pairing. Drag to rotate, pinch or use **− / +** to zoom, or tap **Spin** for a full turn. Tap a visible part to highlight it. Under **Explore parts**, pick a component to bring it into view. The reset arrow restores the camera, while **Restore defaults** also restores the standard antenna and Blue Shark.

- **Closed** fits the lid over a standard or medium antenna. **Open** exposes the antenna boards. **Exploded** separates the layers to reveal the cell under the Blue Shark.
- Toggle **Blue Shark** to remove the module and inspect the reader’s buttons and lights. Select **Switches** or **USB** for a close-up.
- **Dual** shows the stock LF and HF boards. **HF** and **LF** swap in the medium single-band boards. **HF XL** and **LF XL** are the larger loops, which extend beyond the lid.

All viewer controls change the illustration only. The model does not detect accessories or change Bluetooth settings. Dimensions, hidden parts and board layouts are approximate. The viewer runs from four packaged files in Android System WebView and needs WebGL 2. Update WebView if 3D is unavailable. The standalone HTML also works offline in a modern browser. With the canvas focused, use the arrow keys to rotate, plus and minus to zoom and Home to reset the camera.

## Getting connected

1. Install the APK on your phone. If Android asks, grant installation access only to the app you used to open the APK. You can turn that permission off afterward.
2. Charge the Blue Shark. Switch on both battery power and Bluetooth.
3. Open **Android Settings → Bluetooth** and pair the reader. Its usual name is `PM3_RDV4.0`. For the factory pairing PIN, see the [Blue Shark manual, section 6.1](https://github.com/RfidResearchGroup/proxmark3/blob/master/doc/bt_manual_v10.md#61-default-settings). The blue light can still blink after pairing.
4. Tap **Connect device** in Pocket, allow **Nearby devices** on Android 12 or newer, then select your paired reader. The blue light should turn solid. Pocket checks for a matching response from the reader before showing **Connected**.

Use **Try demo** without a reader. Sample reports are labeled and cleared on exit. The demo never connects to Bluetooth.

## Local hardware commands

Open **Commands**, select **Ping**, **Tune** or **Version**, then tap **Run**. The phone sends the selected hardware request directly to the reader via Bluetooth Classic. No computer, browser or network service is needed. The app implements these three requests locally. It does not include the desktop client, arbitrary commands, card operations or firmware flashing.

| Command | What you get |
| --- | --- |
| `hw ping` | Choose 1, 5 or 10 round trips and watch replies arrive. The Device screen uses five. |
| `hw tune` | LF readings at 125 and 134 kHz, LF resonance and peak voltage, and HF voltage at 13.56 MHz |
| `hw version` | Installed build text, chip type ID, flash usage and total capacity when provided by firmware |

**Copy** places the current output on the Android clipboard. **Clear** empties the current output. The latest 8,192 characters stay in memory until cleared or a new session starts. Open **History** to view a successful command as a report, including a chart for latency or [antenna readings](docs/antenna-demo.png). The [dark theme](docs/device-dark.png) is available in **Settings**, where you can also take the Guide out of the quick menu.

**Move tags, cards and metal away before testing the antennas.** The sweep briefly energizes both coils. Each test runs only when requested. Stopping a live operation closes the connection to unblock any pending read. The reader can finish an already started measurement.

## Compatibility and troubleshooting

- The transport is paired **Bluetooth Classic SPP**. BLE-only adapters, USB and iOS are unsupported. Pair through Android settings first. Pocket never scans for nearby devices.
- If the reader is missing, check Nearby devices permission, pair in Android and tap **Refresh**. A renamed Classic device can still be selected. Verify the name and last digits of its address.
- If the link will not open, close other clients, disconnect any paired USB Bluetooth dongle and bring the reader close to the phone.
- A solid blue light with no response can indicate incompatible firmware or serial settings. The app expects Bluetooth-enabled RRG firmware with NG packets. The standard Blue Shark UART configuration is 115200 8N1. Check the [adapter documentation](https://github.com/RfidResearchGroup/proxmark3/blob/master/doc/bt_manual_v10.md) for your hardware.
- The implementation references RRG [v4.9237](https://github.com/RfidResearchGroup/proxmark3/blob/v4.9237/armsrc/appmain.c) and [v4.23346](https://github.com/RfidResearchGroup/proxmark3/blob/v4.23346/armsrc/appmain.c). The packet fixtures are synthetic. A physical RDV4 and Blue Shark have yet to be tested with this app.

## Data and permissions

No Internet, location, storage or scanning permission. The app uses legacy Bluetooth permission up to Android 11 and requests Bluetooth Connect on Android 12 and newer. The last 40 successful checks, including device name and time, stay in private app storage. Bluetooth addresses are not saved in history. Android backup is disabled. The trash icon in **History** clears saved reports. The share button opens Android’s chooser with the report text. Review the device name and build details before sharing.

## Building and testing

To open in [Google Antigravity](https://antigravity.google/docs/projects/), clone this project and choose **New Project → Add Folder**. Select the `Slop-Prox` folder containing `settings.gradle` and `gradlew`. Choose **Local** to edit the checkout. For a remote project, select **CastingMySpellCast/Slop-Prox** as the GitHub resource.

```sh
git clone https://github.com/CastingMySpellCast/Slop-Prox.git
cd Slop-Prox
```

Use JDK 17, Android SDK Platform 35 and Build Tools 35.0.0. Set `ANDROID_HOME` or open the project in Android Studio.

```sh
./gradlew testDebugUnitTest assembleDebug
```

The installable debug APK is at `app/build/outputs/apk/debug/app-debug.apk`. Tests cover the three diagnostic exchanges, checksum and truncation handling, timeouts, cancellation, local history and the Compose screens using Robolectric. Every page is opened in both themes, on a small phone with large text, and sideways. The first run downloads the Android test runtime. The included GitHub Actions workflow builds a debug APK as an artifact.

To distribute a build with your own signing key, use **Build → Generate Signed Bundle / APK** in Android Studio. Keep the same key for upgrades. A differently signed APK requires uninstalling the previous copy, which erases its history.

### Changing the interface

[docs/UI.md](docs/UI.md) is the reference for people and coding agents: how to add pages, menus, diagnostics and settings, and the parts to build them from. Debug builds include the same parts list under **Settings → UI kit**.

### Changing the 3D viewer

The scene, gesture controls and antenna meshes are in [art/viewer](art/viewer). The Android build uses the checked-in bundle and model directly. Edit the HTML or CSS in `app/src/main/assets/viewer/`. After editing JavaScript, rebuild the bundle using Node.js 20 or newer. The optional output path creates a self-contained browser version.

```sh
cd art/viewer
npm ci
npm run build -- ../../../Proxmark-Pocket-3D.html
python test_viewer.py ../../../Proxmark-Pocket-3D.html
```

The browser test requires Python Playwright and Chromium. Install them with `python -m pip install playwright` and `python -m playwright install chromium`, or set `CHROMIUM` to an installed Chromium executable. It runs with local responses for the packaged viewer and blocks unexpected requests. Android tests separately exercise the WebView resource handler and Back navigation.

Regenerate the seven-part GLB from the project root with `blender --background --factory-startup --python-exit-code 1 -P art/viewer_model.py` in Blender 4.3 or newer, or run the file with Python after installing `bpy`. [art/reader.py](art/reader.py) holds the geometry, its measurements and the font settings. [art/rdv4.py](art/rdv4.py) renders the still from the same model.

## Credits

Google [Material Icons](https://github.com/google/material-design-icons) were converted from SVG into Android vector XML. See [Apache 2.0 license](notices/material-icons-LICENSE.txt). The [original Blender illustration](art/rdv4.py) shows the RDV4 with its antenna cover removed to reveal the boards and the fitted Blue Shark module. The model was measured from the [RDV4](https://proxmark.com/proxmark-3-hardware/proxmark-3-rdv4/) and [Blue Shark](https://proxmark.com/proxmark-news/proxmark3-blueshark-bluetooth-released/) photos on proxmark.com and the antenna drawing in [pm5-rdv4-antenna-adapter](https://github.com/nemanjan00/pm5-rdv4-antenna-adapter). Its script lettering is set in [Great Vibes](https://fonts.google.com/specimen/Great+Vibes), under the SIL Open Font License. Proxmark Pocket is an independent project and is not affiliated with RRG.

The interactive version uses [Three.js](https://threejs.org/) under its [MIT license](notices/three-LICENSE.txt). Hardware references include the [RDV4 overview](https://proxmark.com/proxmark-3-hardware/proxmark-3-rdv4/), [Blue Shark manual](https://github.com/RfidResearchGroup/proxmark3/blob/master/doc/bt_manual_v10.md), and Lab401’s [HF](https://lab401.com/collections/all-products/products/proxmark-3-rdv4-long-range-hf-antenna-1) and [LF](https://lab401.com/collections/proxmark/products/proxmark-3-rdv4-01-long-range-lf-antenna-pack) antenna packs.
