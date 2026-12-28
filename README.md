# Karoo DFA a1

Open-source Hammerhead Karoo extension for live **DFA alpha 1**, **respiration rate (HRV-RSA)**, and **1 Hz FIT developer field \& lossless raw RR recording** directly on your head unit — completely offline, with no account or subscription required.

<img src="images/00\\\_Main.png" alt="Karoo DFA a1" width="210" />

## Features

* **Live Karoo Data Fields:**

  * `DFA a1`: Real-time Detrended Fluctuation Analysis alpha 1 (120 s sliding RR window, Smoothness Priors detrending, **Lipponen-Tarvainen** beat-to-beat artifact correction, box sizes 4..16) with transient and post-coasting quality gating (`!`).
  * `Resp Rate`: Real-time respiration rate derived from respiratory sinus arrhythmia (60 s zero-phase Butterworth bandpass + **Welch-PSD** `512-FFT`, HR-adaptive Mayer-wave rejection, **RSA cadence anti-aliasing** at `HR < 155 bpm`, and live `!` quality gating).
  * `HRV Info`: Compact status showing `DFA a1 | artifact %` (and warmup countdown).
* **1 Hz FIT Recording \& Lossless Raw RR:**

  * Writes developer fields (`dfa\\\_a1`, `respiration\\\_rate`, `hrv\\\_artifacts`, `hrv\\\_rmssd`) and **artifact-filtered session summaries** (`avg\\\_\\\*`) directly into the Karoo ride `.fit` file for post-ride analysis (e.g. in Intervals.icu).
  * Logs **lossless raw beat-to-beat RR intervals** (`rr\\\_pack\\\_0`, `rr\\\_pack\\\_1`, up to 4 beats/s) in the 1 Hz FIT stream for exact offline HRV recomputation.
* **Built-in Karoo HR Sensor Bridge:** Exposes the connected Polar strap as a native Karoo Extension HR sensor (with automatic watchdog reconnect) so regular heart rate data and HRV/DFA a1 run cleanly over a single BLE link — essential for single-BLE-channel straps like the Polar H9.

## What does the `!` indicator mean?

Both the **DFA alpha 1** and **Respiration Rate** fields display a `!` suffix (e.g., `0.78 !` or `34 !`) whenever the current sliding window has reduced physiological reliability:

* **Elevated RR artifacts:** Beat-to-beat artifact rate exceeds the clean-signal threshold (e.g., dry strap electrodes early in a ride, jersey flutter, or brief BLE dropouts).
* **Non-stationary HR transitions (DFA a1):** Sharp heart-rate ramps or recovery V-dips — most commonly right after brief coasting phases or sudden surges — temporarily skew the 120 s detrending window (`dfaLowQuality`).
* **Ambiguous respiratory peak (HRV-RSA):** Weak respiratory sinus arrhythmia signal-to-noise ratio or transitional breathing patterns (`respirationLowQuality`).

**How to use it on the bike:** Do not pace off a value while `!` is shown. Simply hold a steady effort; the `!` clears automatically once the sliding window settles back into a clean, stationary state. FIT session summaries automatically exclude high-artifact segments (`> 5%`).

## Supported Sensors

Uses the official Polar BLE SDK (`5.5.0`):

* **Polar H10** (recommended — 2 BLE channels + ANT+, reference RR accuracy)
* **Polar H9** (supported — 1 BLE channel + ANT+; uses the built-in Extension HR bridge over a single BLE link)

*Optical sensors (Polar Verity Sense / OH1) and non-Polar chest straps are not supported.*

## Installation \& Updates

### Karoo 3 (awesome-karoo / Companion App Sideloading)

1. Install or update directly via [**awesome-karoo**](https://timklge.github.io/awesome-karoo/) or copy the link to the latest `.apk` from [**Releases**](https://github.com/dive007/karoo-dfa-a1/releases).
2. Share the `.apk` link to the **Hammerhead Companion App** on your phone.
3. Confirm installation on the Karoo.

*In-place upgrades:* Releases are signed with the official `com.karoodfa.ext` release certificate (APK Signature Scheme v2) — updates install directly over previous versions (`v1.0.x` / `v1.1.0`) without uninstalling or re-pairing sensors.

### Karoo 2 / ADB

```bash
adb install -r karoo-dfa-a1-v1.2.0-stable.apk
```

## Setup on Karoo

### 1\. Configure the App

1. Open **Karoo DFA a1** from the Karoo app drawer and grant Bluetooth permissions.
2. Leave the Polar BLE ID empty for **Auto-Scan** (or enter your strap's 8-character Polar ID for direct connect).

### 2\. Pair the Sensor via **Extension** (Important)

When adding the heart rate sensor in the Karoo **Sensors** menu, **select the Extension sensor instead of pairing the Polar strap directly via BLE or ANT+**:

1. **Remove or disable** any existing direct **BLE** (and ideally **ANT+**) pairing for your Polar H10/H9 in the Karoo **Sensors** menu.

   * *Why?* If the Karoo connects directly via BLE, it occupies the strap's BLE channel and blocks this extension (especially on Polar H9, or on Polar H10 if Dual-BLE is disabled in Polar Beat). Pairing via ANT+ at the same time creates duplicate HR sensors.
2. In the Karoo **Sensors** menu, tap **Add Sensor**, choose **Extension** (not **BLE** and not **ANT+**), and pair **Polar H10/H9 (DFA a1)**.

   * The extension keeps the sole BLE connection to the Polar strap and forwards standard heart rate seamlessly to all Karoo fields and recordings.

### 3\. Add Data Fields

Add `DFA a1`, `Resp Rate`, and/or `HRV Info` to your ride profile.

## Building from Source

Requires JDK 17, Android SDK 34, and `io.hammerhead:karoo-ext:1.1.8` (either installed in local Maven `\\\~/.m2` or via GitHub Packages using `GITHUB\\\_ACTOR` / `GITHUB\\\_TOKEN`):

```bash
./gradlew assembleDebug
```

For signed releases, set `RELEASE\\\_STORE\\\_FILE`, `RELEASE\\\_STORE\\\_PASSWORD`, `RELEASE\\\_KEY\\\_ALIAS`, and `RELEASE\\\_KEY\\\_PASSWORD` and run `./gradlew assembleRelease`.

## Disclaimer \& Licenses

* For training and informational purposes only — **not a medical device**.
* Licensed under the MIT License. Uses the [Polar BLE SDK](https://github.com/polarofficial/polar-ble-sdk) and [Hammerhead karoo-ext](https://github.com/hammerheadnav/karoo-ext).



<img src="images/00_Main.png" alt="Karoo DFA a1" width="210" />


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
