![RawBeat Banner](assets/rawbeat-banner.png)

![RawBeat Hero Demo](assets/rawbeat-hero.gif)

# RawBeat

**Local-first, zero-cloud biometric telemetry for macOS and Android** — live heart rate, beat-to-beat RR intervals, Task Force HRV (`rMSSD` / `SDNN`), Karvonen HR zones, guided breathing coherence, and a dark optical-glass 3D WebGL2 command center.

*Compatible with WHOOP 4.0 hardware over standard bonded BLE (independent open-source interoperability project — see [DISCLAIMER.md](DISCLAIMER.md)).*

---

## Downloads (v1.0.0)

| Platform | Artifact | Notes |
| --- | --- | --- |
| **macOS** | `dist/RawBeat-v1.0.0.dmg` | Self-contained app bundling `RawBeatCore` + local WebGL2 dashboard |
| **Android** | `dist/RawBeat-v1.0.0.apk` | Native Kotlin + Jetpack Compose companion (`connectedDevice` BLE foreground service, API 26–35+) |

### 30-Second Zero-Hardware Demo

Try the entire 7-view 3D WebGL2 optical-glass dashboard right now with zero hardware required:

```bash
python3 dashboard/server.py --demo
```

Then open **http://127.0.0.1:8765**. Demo mode creates isolated synthetic databases (`data/demo_rawbeat.sqlite` + `data/demo_rawbeat_app.sqlite`) and clearly badges the HUD as `DEMO MODE · SYNTHETIC DATA`.

---

## Architecture

```text
macOS (Swift CoreBluetooth)  ─┐
                              ├─▶ 0xAA / CRC-8 / CRC-32 FrameCodec ─▶ SQLite WAL ─▶ Zero-Dep Python API ─▶ 3D WebGL2 Optical-Glass HUD
Android (Kotlin BLE Service) ─┘                                        (read-only)   (127.0.0.1:8765)
```

- **Protocol safety:** Strictly zero-trim offline history pulls (`0x16`). Never sends `0x17` (buffer trim), `0x0A` (`SET_CLOCK`), or firmware/configuration commands.
- **Privacy by design:** All telemetry stays in local SQLite WAL files (`data/naivo_pulse.sqlite`). User-editable state (Profile, Journal, Breathe sessions, CSV imports) lives in a separate DB (`data/naivo_pulse_app.sqlite`).

---

## Transparent Open Math

| Metric | Formula |
| --- | --- |
| **HRmax** | Tanaka default `208 − 0.7 × age` (user-overridable in Profile) |
| **HR Zones 1–5** | Karvonen `%HRR` when RHR is known (`50 / 60 / 70 / 80 / 90%`), else `%HRmax` |
| **Day Strain** | Banister TRIMP-inspired logarithmic curve: `21.0 × (1 − exp(−weighted_load / 45.0))` |
| **HRV rMSSD** | `√mean(ΔRR²)` over ≥5 contiguous valid intervals (`300–2000 ms`, never bridging gaps) |
| **HRV SDNN** | Sample standard deviation of valid RR intervals in rolling 60s window |
| **Recovery** | Weighted `rMSSD` + `RHR` delta vs. rolling 7–30d baseline (`Calibrating` until ≥3 days) |

---

## Screenshots

| Home (Command Center) | Breathe (3D WebGL2 Orb) |
| --- | --- |
| ![Home](assets/screenshots/01-home.png) | ![Breathe](assets/screenshots/02-breathe.png) |

| Strain & Live | Sleep Studio |
| --- | --- |
| ![Strain & Live](assets/screenshots/03-strain-live.png) | ![Sleep Studio](assets/screenshots/04-sleep-studio.png) |

| Journal & Insights | Data & Diagnostics |
| --- | --- |
| ![Journal & Insights](assets/screenshots/05-journal-insights.png) | ![Diagnostics](assets/screenshots/06-diagnostics.png) |

---

## Build From Source

### macOS Core (`RawBeatCore`)
```bash
swiftc -framework Foundation -framework CoreBluetooth -lsqlite3 \
  Sources/RawBeatCore/FrameCodec.swift \
  Sources/RawBeatCore/HRVCalculator.swift \
  Sources/RawBeatCore/PulseDatabase.swift \
  Sources/RawBeatCore/main.swift \
  -o RawBeatCore.app/Contents/MacOS/RawBeatCore
```

Run live capture alongside the local dashboard:
```bash
python3 dashboard/server.py & SERVER_PID=$!; ./RawBeatCore.app/Contents/MacOS/RawBeatCore --record; kill $SERVER_PID 2>/dev/null || true
```

### Android (`co.naivo.rawbeat`)
```bash
cd android
gradle testDebugUnitTest assembleDebug
```

---

## Roadmap

- [x] **v1.0.0** — macOS Swift CoreBluetooth + Android Kotlin `connectedDevice` BLE, `0xAA` CRC-verified `FrameCodec`, SQLite WAL engine, zero-dep Python API, 7-view WebGL2 optical-glass HUD, Breathe pacer, Journal & Insights, CSV import/export, printable PDF report, `--demo` mode, DMG & APK packaging.
- [ ] **v1.1** — Verified `0x2F` decoded offline history import + optional self-hosted Supabase sync.

---

## License & Attribution

Released under the [MIT License](LICENSE). Please read [DISCLAIMER.md](DISCLAIMER.md) before use.

**Built by Rahull Yadav · Naivo**
