# Karoo DFA a1

Open-source Hammerhead Karoo extension for live **DFA alpha 1**, **respiration rate (HRV-RSA)**, and **1 Hz FIT developer field recording** directly on your head unit - completely offline, with no account or subscription required.

## Features

- **Live Karoo Data Fields:**
  - `DFA a1`: Real-time Detrended Fluctuation Analysis alpha 1 (2-minute sliding RR window, 20% median artifact filter, box sizes 4..16; flags >5% artifacts with `!`).
  - `Resp Rate`: Real-time respiration rate derived from respiratory sinus arrhythmia (breaths/min).
  - `HRV Info`: Compact status showing `DFA a1 | artifact %` (and warmup countdown).
- **1 Hz FIT Recording:** Writes developer fields (`dfa_a1`, `respiration_rate`, `hrv_artifacts`, `hrv_rmssd` and session averages `avg_*`) directly into the Karoo ride `.fit` file for post-ride analysis (e.g. in Intervals.icu).
- **Built-in Karoo HR Sensor Bridge:** Exposes the connected Polar strap as a native Karoo HR sensor so single-BLE-channel straps (Polar H9) work over a single BLE link.

## Supported Sensors

Uses the official Polar BLE SDK (`5.5.0`):

- **Polar H10** (recommended - 2 BLE channels + ANT+, reference RR accuracy)
- **Polar H9** (supported - 1 BLE channel + ANT+; pair via this extension or connect regular Karoo HR via ANT+)

*Optical sensors (Polar Verity Sense / OH1) and non-Polar chest straps are not supported.*

## Installation

### Karoo 3 (Companion App Sideloading)
1. Download or copy the link to the latest `.apk` from **Releases**.
2. Share the `.apk` link to the **Hammerhead Companion App** on your phone.
3. Confirm installation on the Karoo.

### Karoo 2 / ADB
```bash
adb install -r karoo-dfa-a1-v1.0.0.apk
```

## Setup on Karoo
1. Open **Karoo DFA a1** from the Karoo app drawer and grant Bluetooth permissions.
2. Leave the Polar BLE ID empty for **Auto-Scan** (or enter your strap's 8-character Polar ID for direct connect).
3. In Karoo **Sensors**, scan and pair **Polar H10/H9 (DFA a1)**.
4. Add the data fields (`DFA a1`, `Resp Rate`, `HRV Info`) to your ride profile.

## Building from Source

Requires JDK 17, Android SDK 34, and `io.hammerhead:karoo-ext:1.1.8` (either installed in local Maven `~/.m2` or via GitHub Packages using `GITHUB_ACTOR` / `GITHUB_TOKEN`):

```bash
./gradlew assembleDebug
```

For signed releases, set `RELEASE_STORE_FILE`, `RELEASE_STORE_PASSWORD`, `RELEASE_KEY_ALIAS`, and `RELEASE_KEY_PASSWORD` and run `./gradlew assembleRelease`.

## Disclaimer & Licenses

- For training and informational purposes only - **not a medical device**.
- Licensed under the MIT License. Uses the [Polar BLE SDK](https://github.com/polarofficial/polar-ble-sdk) and [Hammerhead karoo-ext](https://github.com/hammerheadnav/karoo-ext).
