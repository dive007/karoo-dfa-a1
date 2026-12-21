# Karoo DFA a1

Open-source Hammerhead Karoo extension for live **DFA alpha 1**, **respiration rate (HRV-RSA)**, and **1 Hz FIT developer field recording** directly on your head unit — completely offline, with no account or subscription required.
<p align="center">
  <img src="00.png" alt="Karoo DFA a1 live data field on Hammerhead Karoo 3" width="280" />
</p>


## Features

- **Live Karoo Data Fields:**
  - `DFA a1`: Real-time Detrended Fluctuation Analysis alpha 1 (2-minute sliding RR window, 20% median artifact filter, box sizes 4..16; flags >5% artifacts with `!`).
  - `Resp Rate`: Real-time respiration rate derived from respiratory sinus arrhythmia (breaths/min).
  - `HRV Info`: Compact status showing `DFA a1 | artifact %` (and warmup countdown).
- **1 Hz FIT Recording:** Writes developer fields (`dfa_a1`, `respiration_rate`, `hrv_artifacts`, `hrv_rmssd` and session averages `avg_*`) directly into the Karoo ride `.fit` file for post-ride analysis (e.g. in Intervals.icu).
- **Built-in Karoo HR Sensor Bridge:** Exposes the connected Polar strap as a native Karoo Extension HR sensor so regular heart rate data and HRV/DFA a1 run cleanly over a single BLE link (essential for single-BLE-channel straps like Polar H9).

## Supported Sensors

Uses the official Polar BLE SDK (`5.5.0`):

- **Polar H10** (recommended — 2 BLE channels + ANT+, reference RR accuracy)
- **Polar H9** (supported — 1 BLE channel + ANT+; uses the built-in Extension HR bridge over a single BLE link)

*Optical sensors (Polar Verity Sense / OH1) and non-Polar chest straps are not supported.*

## Installation

### Karoo 3 (Companion App Sideloading)
1. Download or copy the link to the latest `.apk` from [**Releases**](https://github.com/dive007/karoo-dfa-a1/releases).
2. Share the `.apk` link to the **Hammerhead Companion App** on your phone.
3. Confirm installation on the Karoo.

### Karoo 2 / ADB
~~~bash
adb install -r karoo-dfa-a1-v1.0.1.apk
~~~

## Setup on Karoo

### 1. Configure the App
1. Open **Karoo DFA a1** from the Karoo app drawer and grant Bluetooth permissions.
2. Leave the Polar BLE ID empty for **Auto-Scan** (or enter your strap's 8-character Polar ID for direct connect).

### 2. Pair the Sensor via **Extension** (Important)
When adding the heart rate sensor in the Karoo **Sensors** menu, **select the Extension sensor instead of pairing the Polar strap directly via BLE or ANT+**:

1. **Remove or disable** any existing direct **BLE** (and ideally **ANT+**) pairing for your Polar H10/H9 in the Karoo **Sensors** menu.
   - *Why?* If the Karoo connects directly via BLE, it occupies the strap's BLE channel and blocks this extension (especially on Polar H9, or on Polar H10 if Dual-BLE is disabled in Polar Beat). Pairing via ANT+ at the same time creates duplicate HR sensors.
2. In the Karoo **Sensors** menu, tap **Add Sensor**, choose **Extension** (not **BLE** and not **ANT+**), and pair **Polar H10/H9 (DFA a1)**.
   - The extension keeps the sole BLE connection to the Polar strap and forwards standard heart rate seamlessly to all Karoo fields and recordings.

### 3. Add Data Fields
Add `DFA a1`, `Resp Rate`, and/or `HRV Info` to your ride profile.

## Building from Source

Requires JDK 17, Android SDK 34, and `io.hammerhead:karoo-ext:1.1.8` (either installed in local Maven `~/.m2` or via GitHub Packages using `GITHUB_ACTOR` / `GITHUB_TOKEN`):

~~~bash
./gradlew assembleDebug
~~~

For signed releases, set `RELEASE_STORE_FILE`, `RELEASE_STORE_PASSWORD`, `RELEASE_KEY_ALIAS`, and `RELEASE_KEY_PASSWORD` and run `./gradlew assembleRelease`.

## Disclaimer & Licenses

- For training and informational purposes only — **not a medical device**.
- Licensed under the MIT License. Uses the [Polar BLE SDK](https://github.com/polarofficial/polar-ble-sdk) and [Hammerhead karoo-ext](https://github.com/hammerheadnav/karoo-ext).
