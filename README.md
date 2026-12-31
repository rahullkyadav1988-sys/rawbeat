<div align="center">

<img src="assets/rawbeat-banner.png" alt="RawBeat — Local-First BLE Biometric Dashboard" width="100%" />

# RawBeat

**Your body data shouldn't live behind a monthly paywall.**  
100% local-first BLE biometric dashboard for **Android & macOS** — SQLite, zero cloud, zero subscription.

<p>
  <a href="https://github.com/rahullkyadav1988-sys/rawbeat/releases/tag/v1.2.0"><img src="https://img.shields.io/badge/release-v1.2.0-00e5ff?style=for-the-badge" alt="Latest Release v1.2.0" /></a>
  <img src="https://img.shields.io/badge/platform-Android%20APK%20%7C%20macOS%20DMG-2563eb?style=for-the-badge" alt="Platforms Android APK and macOS DMG" />
  <img src="https://img.shields.io/badge/storage-100%25%20Local%20SQLite-10d97d?style=for-the-badge" alt="100% Local SQLite" />
  <img src="https://img.shields.io/badge/privacy-Zero%20Cloud%20%C2%B7%20Zero%20Telemetry-7c6aff?style=for-the-badge" alt="Zero Cloud Zero Telemetry" />
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-f5a623?style=for-the-badge" alt="MIT License" /></a>
</p>

<img src="docs/screenshots/rawbeat-demo.gif" alt="RawBeat v1.2 Live Demo" width="320" />

</div>

---

## Visual Showcase

### Android Companion (`v1.2.0` — Jetpack Compose, Dark & Light)

<table>
  <tr>
    <td align="center"><strong>Home &amp; Stress Gauge</strong><br/><img src="docs/screenshots/android-home.png" alt="Android Home Screen" width="200" /></td>
    <td align="center"><strong>4-Stage Sleep Breakdown</strong><br/><img src="docs/screenshots/android-sleep.png" alt="Android Sleep Hypnogram" width="200" /></td>
    <td align="center"><strong>Smart Alarm &amp; Metrics</strong><br/><img src="docs/screenshots/android-alarm.png" alt="Android Smart Alarm" width="200" /></td>
    <td align="center"><strong>Trends &amp; Correlations</strong><br/><img src="docs/screenshots/android-trends.png" alt="Android Trends and Habit Correlations" width="200" /></td>
  </tr>
</table>

### macOS Local Command Center (`v1.2.0` — Dark & Light Modes)

**Dark Mode — Home, Live HR, HR Zones & Health Monitor**
<img src="docs/screenshots/macos-dashboard-dark.png" alt="macOS Dark Mode Dashboard" width="100%" />

**Light Mode — Sleep Studio, 4-Stage Hypnogram & Overnight HR/HRV**
<img src="docs/screenshots/macos-sleep-light.png" alt="macOS Light Mode Sleep Studio" width="100%" />

---

## What's New in v1.2

- **Live 1 Hz HR & RR Streaming** — Real-time heart rate, beat-to-beat RR intervals, and CRC-8/CRC-32 frame validation stored directly to local SQLite WAL.
- **Artifact-Filtered HRV (`rMSSD` / `SDNN`)** — Physiological RR rejection (`300–2000 ms`, discarding successive jumps `>20%` or `>250 ms`) eliminates optical motion spikes cleanly.
- **4-Stage Sleep Staging & Hypnogram** — Local classifier (`Awake`, `Light`, `Deep/SWS`, `REM`) with stacked duration/`%` breakdown, Sleep Efficiency, Restorative %, Latency, Wake Events, and Overnight HR/HRV overlay.
- **Stress / Arousal Gauge (`0.0–3.0`)** — Real-time autonomic load indicator comparing current artifact-filtered HRV against your rolling 7-day baseline.
- **Respiratory Rate (RSA)** — Local breathing-rate estimate derived from respiratory sinus arrhythmia in consecutive RR intervals.
- **Strain (`0–21`) & HR Zones (`Z1–Z5`)** — Karvonen reserve zones and logarithmic TRIMP strain powered by editable Profile Settings (Age, Weight, Sex, Resting HR, Max HR, Target Sleep).
- **Local Smart Alarm & Sleep Planner** — Recommended bedtime calculation plus `Exact Time`, `Sleep Goal`, and `In the Green` wake modes with optional silent-mode audio bypass.
- **Nightly Habit-to-HRV Correlations** — 1-tap wrapping journal chips that automatically compute next-morning HRV and RHR deltas across your logged nights.
- **1-Click Android → macOS SQLite Merge** — Export `rawbeat_pulse.sqlite` from Android and merge it straight into the macOS dashboard deduplicated by timestamp.
- **Preview Sleep Night Toggle** — Opt-in synthetic preview toggle inside Diagnostics (off by default) to inspect the full Sleep Breakdown before your first overnight sync.

---

## Download & Quick Start

| Platform | Release Asset | Install |
| --- | --- | --- |
| **Android (API 26–35+)** | [`RawBeat-v1.2.0.apk`](https://github.com/rahullkyadav1988-sys/rawbeat/releases/download/v1.2.0/RawBeat-v1.2.0.apk) | Download APK → allow unknown sources → install & grant Bluetooth permission |
| **macOS (13.0+)** | [`RawBeat-v1.2.0.dmg`](https://github.com/rahullkyadav1988-sys/rawbeat/releases/download/v1.2.0/RawBeat-v1.2.0.dmg) | Open DMG → drag `RawBeat.app` to Applications → launch |

### 3-Step Quick Start

1. **Install** `RawBeat-v1.2.0.apk` on Android or `RawBeat-v1.2.0.dmg` on macOS.
2. **Pair & Stream** — Tap **Connect Strap** to begin local 1 Hz HR/RR capture directly into SQLite (no account, no login, no cloud).
3. **Explore Anywhere** — Or test the full desktop HUD right now with synthetic demo data:
   ```bash
   python3 dashboard/server.py --demo
   # Open http://127.0.0.1:8765
   ```

---

## Local Architecture

```text
macOS (Swift CoreBluetooth)  ─┐
                              ├─▶ 0xAA / CRC-8 / CRC-32 FrameCodec ─▶ SQLite WAL ─▶ Zero-Dep Python API ─▶ Dual-Theme Local Web HUD
Android (Kotlin BLE Service) ─┘                                        (local only)   (127.0.0.1:8765)
```

---

## Build From Source

```bash
# macOS Core
swiftc -O -lsqlite3 -framework CoreBluetooth -framework Foundation \
  Sources/RawBeatCore/*.swift -o RawBeatCore.app/Contents/MacOS/RawBeatCore

# Android APK
cd android && gradle testDebugUnitTest assembleDebug
```

---

## License & Independent Disclaimer

Released under the [MIT License](LICENSE). See [DISCLAIMER.md](DISCLAIMER.md) for full details.

> RawBeat is an independent open-source project built for personal data ownership and interoperability.  
> It contains no proprietary vendor code, assets, or cloud APIs, and is not affiliated with or endorsed by any wearable manufacturer.  
> It only reads local Bluetooth Low Energy telemetry directly from hardware that you own.

**Built by Rahull Yadav · Naivo**
