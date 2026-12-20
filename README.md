# Karoo DFA a1

Open-source Hammerhead Karoo extension for live **DFA alpha 1**, **respiration rate (HRV-RSA)**, and **1 Hz FIT developer field recording** directly on your head unit — completely offline, with no account or subscription required.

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
```bash
adb install -r karoo-dfa-a1-v1.0.0.apk
