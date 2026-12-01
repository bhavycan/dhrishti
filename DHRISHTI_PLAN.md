# Dhrishti — Chest-Worn Navigation Aid for Visually Impaired People

**Design & build plan for Claude Code**
Date: 2026-12-01 · Deadline: working demo in **5 days**

---

## 0. How to use this document (instructions for Claude Code)

You are building two things in one repo:

1. **ESP32 firmware** (Arduino, ESP32 NodeMCU 38-pin) — rework the existing sensor sketch (Appendix A) so it streams sensor data to the phone over **Bluetooth Low Energy (BLE)**.
2. **Android app** (Kotlin, native) — runs **YOLO on-device** on the phone camera, receives the ESP32 sensor stream, fuses both, and gives **audio feedback**: stereo proximity tones + short English speech.

Work in the phase order in §10. Each phase ends with something that can be demonstrated. **Don't start a phase until the previous one runs on real hardware.** The deadline is short, so a working end-to-end demo matters more than polish. Items marked **[STRETCH]** happen only after the Day 4 milestone works.

Where this doc says "builder's call", decide yourself and note the decision in `docs/DECISIONS.md`.

**You may change any threshold, constant or calculation** in this doc or in the original sketch (distance bands, cooldowns, filters, ground thresholds, walking/bend logic) if testing shows a better value. The user has approved this. Record each change and why in `docs/DECISIONS.md`.

---

## 1. Intent

A visually impaired person wears a phone and a small sensor unit on their chest. While walking, the system tells them:

- **What** is in their way (person, car, chair, dog, …) — from YOLO on the phone camera.
- **Where** it is — left, center, or right.
- **How far** it is — from the VL53L5CX forward depth sensor.
- **Ground hazards** — steps down/drops and raised surfaces/kerbs — from the VL53L1X downward sensor.

It must react fast enough to be useful while walking (latency targets in §3), and it must not bury the user in speech.

### Physical setup (fixed)

- ESP32 + VL53L5CX (forward) + VL53L1X (downward) + MPU6050 sit in one unit on the **chest**, connected via a TCA9548A I²C mux (channels: MPU=0, forward=1, downward=2).
- The phone (Samsung **Galaxy S20 FE**, Android) sits in a chest mount in **portrait** orientation, rear camera facing forward, at about the same height and direction as the forward sensor. Lock the app to portrait.
- **Demo setting: indoors** (corridors, rooms, furniture, people). Sunlight degradation of the ToF sensors is out of scope for v1.
- **Same wearer** as the existing posture/ground calibration, so the hard-coded values in the sketch are valid for the demo; calibration stays [STRETCH].
- **Human tester:** the user flashes the ESP32 and installs the app. The current sketch works on their wiring, so Day 1 starts from a known-good base.
- The user wears **stereo earphones** (bone-conduction recommended, so they can still hear traffic). Left/right panning depends on this.

---

## 2. Goals, non-goals, anti-goals

### Goals
- G1. Detect objects with YOLO on the phone at ≥15 fps on the S20 FE.
- G2. Classify each object as LEFT / CENTER / RIGHT.
- G3. Continuous **stereo proximity tone** driven by the forward sensor (parking-sensor style): faster beeps when closer, panned to the side of the nearest obstacle.
- G4. **Short English speech** for object identity + zone + distance (e.g., "Person, center, 1.5 meters") and for ground hazards ("Step down ahead").
- G4b. **Spoken obstacle alerts from the forward sensor**: even when YOLO can't name the thing (wall, pole, door, glass), speak its position and distance, e.g. "Obstacle, left, 1 meter".
- G5. ESP32 → phone over BLE with low latency; the system announces when the sensor link drops.
- G6. The app can swap in a custom YOLO model later by replacing one model file + one labels file (no code changes).

### Non-goals (this 5-day version)
- iPhone / cross-platform.
- Cloud or server inference.
- GPS / turn-by-turn route navigation.
- Training a custom model (phase 2, see §11).
- Hindi or other languages (English only; keep strings in `strings.xml` so translation can be added later).
- Wi-Fi or USB links.

### Anti-goals (failures even if it "works")
- **Silence that looks like "all clear" when the system is broken.** If the sensor link drops, the camera stalls, or inference stops, the user MUST hear it ("Sensor disconnected", "Camera stopped").
- **Chatter.** Repeating the same object over and over, or speech queues that lag reality by seconds. Stale speech is worse than none.
- **High latency.** A warning about an obstacle the user has already hit is useless.
- Crashing when Bluetooth or the camera permission is denied, or when the ESP32 is off.

Include a line in the app's start screen / README: *this is an aid, not a replacement for a white cane or guide.*

---

## 3. Constraints & targets

| Item | Target |
|---|---|
| Sensor → tone change (forward obstacle) | **< 150 ms** end-to-end |
| Object appears → speech starts | **< 600 ms** (TTS engine start is the main cost) |
| YOLO inference on S20 FE | **≤ 35 ms/frame** (GPU delegate, 320×320) |
| App frame rate | ≥ 15 fps, analysis drops frames instead of queueing |
| BLE update rate | 20 Hz packets, ≤ 20-byte payload (fits default MTU) |
| Phone OS | minSdk 29 (Android 10), target/compileSdk 35 |
| Language | Kotlin, Jetpack Compose, CameraX, LiteRT/TFLite |
| App name / package | **Dhrishti** (launcher label, TTS start phrase "Dhrishti started"), package `com.dhrishti.app` |
| Firmware | Arduino-ESP32 core 3.x, **NimBLE-Arduino 2.x** (pin it; 1.4.x examples won't compile on core 3.x — callbacks use `NimBLEConnInfo`) |

---

## 4. Approaches considered

### 4.1 Phone ↔ ESP32 link
| Option | Trade-off | Decision |
|---|---|---|
| **BLE (GATT notifications)** | Wireless, ~15–30 ms with high connection priority, low power, native on ESP32. Android BLE permissions/reconnect need care. | **Chosen** (user wanted wireless) |
| Wi-Fi (ESP32 SoftAP + UDP) | Wireless, similar latency, but phone loses internet, more power. No gain. | Rejected |
| USB-OTG serial | Lowest latency, easiest, but a cable on the chest; user preferred wireless. | Rejected (keep packet format transport-agnostic so it could be added) |

### 4.2 Object detection
| Option | Trade-off | Decision |
|---|---|---|
| **YOLO11n / YOLOv8n, COCO-pretrained, TFLite on-device, GPU delegate** | Works today, ~20–35 ms on S20 FE. COCO lacks stairs, potholes, poles, kerbs. | **Chosen for v1** |
| Custom fine-tuned YOLO (stairs, pothole, pole, kerb, auto-rickshaw…) | More useful on Indian streets; needs dataset + training time. | Phase 2 [STRETCH]; app built to allow drop-in swap |
| Cloud inference | Network latency + dependency. | Rejected |

The sensors cover the COCO gaps: the downward sensor catches steps/drops, and the forward sensor catches walls/poles as unnamed obstacles through the tone.

### 4.3 Audio
| Option | Trade-off | Decision |
|---|---|---|
| Speech only | Simple, but ~1 s per phrase: too slow for distance updates. | Rejected |
| **Stereo tones for distance + short speech for identity/hazards** | Instant, continuous distance feel; speech used sparingly. | **Chosen** (user picked) |

---

## 5. System architecture

```
 ┌──────────────── Chest sensor unit (ESP32) ────────────────┐
 │ VL53L5CX 8x8 (fwd) ─┐                                      │
 │ VL53L1X (down) ─────┼─ TCA9548A ─ I2C ─ ESP32              │
 │ MPU6050 ────────────┘              │                       │
 │        existing logic: zones L/C/R, ground avg/status,      │
 │        bend-pause, walking, posture                         │
 │                                    │ 20-byte packet @20 Hz  │
 │                                    ▼ BLE notify             │
 └────────────────────────────────────┼───────────────────────┘
                                      │
 ┌────────────────── Android app (S20 FE) ────────────────────┐
 │ BleSensorClient ──► SensorState (latest packet + age)       │
 │ CameraX ImageAnalysis ──► YoloDetector (TFLite GPU)         │
 │                             ──► Detections (class, box, conf)│
 │ FusionEngine: zone per detection + distance from sensor     │
 │ AlertScheduler: priorities, cooldowns, staleness            │
 │   ├─► ToneEngine (AudioTrack, stereo, low-latency)          │
 │   └─► SpeechEngine (Android TextToSpeech, en)               │
 │ UI: Start/Stop, status, debug overlay (Compose)             │
 └─────────────────────────────────────────────────────────────┘
```

### Repo layout
```
dhrishti/
  firmware/dhrishti_esp32/dhrishti_esp32.ino   (+ optional .h files)
  android/                                 (Gradle project, app module)
  model/export_model.py                    (Ultralytics export script)
  model/README.md
  docs/DECISIONS.md
  docs/FIELD_TEST.md
  README.md
```

---

## 6. ESP32 firmware

Start from the existing sketch (Appendix A). **Keep its detection logic** (zone minimums, ground averaging/thresholds, bend pause, walking detection, posture) and change the following.

### 6.1 Required fixes (they directly affect latency/correctness)
1. **VL53L5CX ranging frequency.** The sketch never sets it; the sensor's default is very slow (~1 Hz). After `setResolution(64)` call `forwardSensor.setRangingFrequency(15)` (15 Hz is the max at 8×8). Check the return value.
2. **I²C clock** → `Wire.setClock(400000)` (TCA9548A, VL53L5CX, VL53L1X, MPU6050 all support 400 kHz). Speeds up the VL53L5CX firmware upload at boot and every read. If the bus is unstable on the user's wiring, fall back to 100 kHz and note it.
3. **VL53L1X timing budget**: `downwardSensor.setTimingBudget(33)` (ms) after `begin`, for ~30 Hz.
4. **Filter VL53L5CX zones by `target_status`**: treat a zone as valid only if `target_status[i]` is 5 or 9 *and* `0 < distance < 4000`. The current code ignores status, which lets noisy zones through.
5. **Robust zone minimum**: a zone column's distance = the **second-smallest** valid reading in that column group (or the smallest if only one is valid), so a single noisy pixel doesn't trigger alarms. Builder's call if a better simple filter works in testing.
6. **Floor rejection**: at chest height (~1.3 m) the bottom rows of the 8×8 grid see the floor ~3 m ahead, and closer if the unit tilts down or the wearer leans. Add `#define FORWARD_IGNORE_BOTTOM_ROWS 1` (tunable 0–3) and skip those rows; in the field test, standing in an empty corridor must produce **no** beeps. (Row orientation may be flipped, like columns; verify which rows are "bottom".)
7. **Column → zone mapping and mirroring**: the VL53L5CX zone grid may be mirrored left-to-right relative to the wearer. Add `#define FORWARD_MIRROR_X 1/0`; verify in hardware testing (hand on the wearer's left must show as LEFT). Keep the existing split: cols 0–2 = left, 3–4 = center, 5–7 = right (after mirroring).
8. **Remove blocking/slow output from the hot path**: the large `Serial.println` blocks and `String` returns slow the loop. Wrap all debug printing in `#if DEBUG_SERIAL` (default 0) and replace `String` statuses with `enum`s. Remove `delay(20)` from `loop()`; the loop should be non-blocking.
9. The mux channel switching stays as-is (selectMuxChannel before each device access).

### 6.2 BLE (NimBLE-Arduino)
- Library: **NimBLE-Arduino 2.x** (h2zero), lighter and faster than the bundled BLE library. Use the 2.x callback signatures.
- Device name: `Dhrishti-ESP32`.
- One custom service, one characteristic:
  - Service UUID: `8f1c0001-6b3a-4d2e-9a11-3c5e7a9b0000`
  - Sensor data characteristic (READ + NOTIFY): `8f1c0002-6b3a-4d2e-9a11-3c5e7a9b0000`
  - [STRETCH] Command characteristic (WRITE): `8f1c0003-6b3a-4d2e-9a11-3c5e7a9b0000` (see §6.4)
- On connect, request a short connection interval (min 7.5 ms, max 15 ms). The phone also requests high priority (§7.2).
- Restart advertising on disconnect.
- **Send a packet every 50 ms (20 Hz) whether or not data changed.** This doubles as a heartbeat. Each packet carries the latest value from each sensor plus validity flags.

### 6.3 Packet format (20 bytes, little-endian) — the contract between firmware and app

| Offset | Type | Field | Notes |
|---|---|---|---|
| 0 | u8 | `version` | = 1 |
| 1 | u8 | `seq` | increments each packet, wraps |
| 2 | u8 | `flags` | bit0 fwdValid, bit1 downValid, bit2 mpuValid, bit3 groundPaused, bit4 walking |
| 3 | u8 | `groundStatus` | 0 NORMAL, 1 RAISED, 2 DROP, 3 PAUSED, 4 INVALID, 5 NOT_ENOUGH_SAMPLES |
| 4–5 | u16 | `leftMm` | 0 = no valid reading |
| 6–7 | u16 | `centerMm` | 0 = no valid reading |
| 8–9 | u16 | `rightMm` | 0 = no valid reading |
| 10–11 | u16 | `groundRawMm` | 0 = invalid |
| 12–13 | u16 | `groundAvgMm` | 0 = n/a |
| 14 | u8 | `posture` | 0 STANDING, 1 FORWARD, 2 BACKWARD, 3 UNKNOWN |
| 15 | u8 | `fwdAgeMs/10` | age of the forward reading in 10 ms units, capped at 255 |
| 16–17 | i16 | `angleDeg×10` | bend angle from standing |
| 18–19 | u16 | `espMillis & 0xFFFF` | for latency/staleness debugging |

Implement packing in firmware and parsing in the app (`SensorPacket.parse(ByteArray)`), with a **unit test on the app side** for a known byte array. If any field is ever added, bump `version`; the app ignores packets with an unknown version and shows "Firmware version mismatch".

### 6.4 [STRETCH] Ground baseline calibration
`GROUND_BASELINE = 1600` is hard-coded for one wearer's height and mount angle. Stretch: a command byte `0x01` on the command characteristic makes the ESP32 average the downward sensor for 2 s (only while posture = STANDING and not walking) and use the result as the baseline. The app exposes a "Calibrate ground" button that speaks "Stand still… calibrated".

---

## 7. Android app

### 7.1 Stack
- Kotlin, single `app` module, Jetpack Compose UI, coroutines/Flow.
- **CameraX** (`camera-core`, `camera-camera2`, `camera-lifecycle`), `ImageAnalysis` with `STRATEGY_KEEP_ONLY_LATEST`, target resolution ~640×480, `OUTPUT_IMAGE_FORMAT_RGBA_8888`.
- **LiteRT / TensorFlow Lite** with **GPU delegate**; fall back to the CPU (XNNPACK, 4 threads) if the GPU delegate fails to initialize. Log which one is active and show it in the status UI.
- Android `TextToSpeech` (Locale `en_IN` if available, else `en_US`), speech rate ~1.3.
- `AudioTrack` for tones (stereo, `PERFORMANCE_MODE_LOW_LATENCY`).
- Keep the screen on (`FLAG_KEEP_SCREEN_ON`) while running; the user can dim brightness. A foreground service for screen-off operation is [STRETCH].

### 7.2 BLE client (`BleSensorClient`)
- Permissions: Android 12+: `BLUETOOTH_SCAN` (with `neverForLocation`) + `BLUETOOTH_CONNECT`; Android 10–11: `ACCESS_FINE_LOCATION`. Request at start with spoken explanations; handle denial without crashing (announce "Bluetooth permission needed").
- On Android 10–11, BLE scans silently return nothing if **Location services** are off: check `LocationManager.isLocationEnabled()` and speak "Please turn on location" instead of scanning blind.
- Scan with a filter on the service UUID; connect to the first match; remember its address for fast reconnect.
- After connecting: `requestConnectionPriority(CONNECTION_PRIORITY_HIGH)`, discover services, enable notifications (write CCCD `0x2902`).
- Parse each notification into `SensorPacket`; publish the latest packet + receive timestamp via `StateFlow<SensorState>`.
- **Staleness**: if no packet for > 500 ms, the sensor state is STALE. The AlertScheduler speaks "Sensor disconnected" once and stops tones based on sensor data. Auto-reconnect with backoff; speak "Sensor connected" on recovery.

### 7.3 Model & detector (`YoloDetector`)
- Model: **YOLO11n** (or YOLOv8n if export issues), COCO, exported via `model/export_model.py`:
  `yolo export model=yolo11n.pt format=tflite imgsz=320 half=True` (float16). The builder may compare 320 vs 416 for speed/accuracy and pick; record it in DECISIONS.md.
- Assets: `app/src/main/assets/model.tflite` + `labels.txt`. **The app reads input size and number of classes from the model tensors and labels file**, so a custom model is a drop-in swap (G6).
- Pre-processing: rotate per `imageInfo.rotationDegrees`, letterbox to the input size, normalize to 0–1.
- Post-processing: decode the YOLO output (handle the `[1, 4+nc, N]` layout; transpose if needed), confidence threshold 0.40, class-wise NMS IoU 0.45, map boxes back to original image coords. Write this in plain Kotlin and **unit test** NMS + box mapping.
- Reuse buffers; no per-frame allocations in the hot path.
- Expose inference time and fps.

### 7.4 Object filter
Only announce classes relevant to walking. Default whitelist (COCO names): person, bicycle, car, motorcycle, bus, truck, train, traffic light, stop sign, fire hydrant, bench, dog, cow, horse, cat, chair, couch, bed, dining table, potted plant, toilet, suitcase, umbrella, backpack. Keep it in one config list. Others are detected but not spoken (still drawn in the debug overlay).

### 7.5 Fusion (`FusionEngine`)
**Direction from the camera:** box center x in the frame: < 1/3 width → LEFT, 1/3–2/3 → CENTER, > 2/3 → RIGHT.

**Distance from the forward sensor:** the camera's horizontal FOV is wider than the VL53L5CX (~45°), so the sensor only covers the **middle part** of the image. Note: the S20 FE's advertised 79° is *diagonal*; the real horizontal FOV is ≈67° in landscape 4:3 and **≈53° in portrait (our mount)**. In portrait the sensor's 45° covers roughly the middle **83%** of the image width (tan 22.5° / tan 26.5°), so most detections will get a sensor distance. LEFT/CENTER/RIGHT are computed on the **upright (rotated) image**.
- **Compute the camera HFOV at runtime** from Camera2 `SENSOR_INFO_PHYSICAL_SIZE` + `LENS_INFO_AVAILABLE_FOCAL_LENGTHS`, accounting for the actual image orientation after rotation (§1 mount orientation). Constants: `SENSOR_HFOV_DEG = 45`, `SENSOR_X_OFFSET = 0` (fraction of image width, for mounting misalignment, tuned in the field test with the debug overlay).
- Compute where the sensor's left/center/right zones fall in image x. For a detection, take the sensor zones its box overlaps and use the **minimum valid** distance among them.
- If the box doesn't overlap sensor coverage, or the sensor is stale/invalid, the distance is **unknown**: speak without distance ("Car, right"). Do not estimate distance from box size in v1.

**Path relevance:** CENTER objects matter most. Side objects are only announced when relatively close (< 2 m) or when they are people/vehicles.

### 7.6 Audio

#### Tone engine (`ToneEngine`) — driven by the forward sensor only
- Uses the **nearest valid zone** among left/center/right (zone thresholds match the firmware: NEAR ≤ 600 mm, MEDIUM ≤ 1200 mm).

| Nearest distance | Beep pattern |
|---|---|
| > 2000 mm or none | silent |
| 1200–2000 mm | 1 beep / 800 ms |
| 600–1200 mm | 1 beep / 350 ms |
| 300–600 mm | 1 beep / 150 ms |
| < 300 mm | continuous tone |

- Beep: ~60 ms sine, ~880 Hz, short fade in/out (no clicks). Higher pitch (~1200 Hz) for < 600 mm is the builder's call.
- **Stereo pan**: nearest zone LEFT → left ear, CENTER → both, RIGHT → right ear.
- Generate PCM directly into a streaming `AudioTrack` on its own thread (no queueing). **When the distance band gets closer, restart the beep timer immediately** (beep now), so the <150 ms target holds even with an 800 ms period. When it gets farther, just lengthen the next gap.
- **Ground hazard tone**: on DROP, a distinct low double-tone (~300 Hz) in both ears, alongside the speech.
- Duck tone volume ~50% while speech is playing.
- When `groundPaused` (user bending), the tone keeps running (forward detection always runs, as in the firmware).

#### Speech engine (`SpeechEngine`) + scheduler (`AlertScheduler`)
Priorities:
1. **P0 – safety**: `groundStatus` DROP → "Step down ahead". RAISED → "Step up ahead". Also "Sensor disconnected", "Camera stopped". P0 **interrupts** current speech (`QUEUE_FLUSH`). Ignore ground status when PAUSED / INVALID / NOT_ENOUGH_SAMPLES, or when the sensor is stale. Require the status to hold for 2 consecutive packets before speaking (debounce).
2. **P1 – center objects**: "Person, center, 1.5 meters".
3. **P2 – side objects**: "Chair, left, 1 meter".

**Sensor obstacle announcements (unnamed obstacles):**
- For each forward zone (LEFT/CENTER/RIGHT) with a valid distance ≤ 1500 mm (`OBSTACLE_SPEAK_MM`), the scheduler creates an obstacle alert: **"Obstacle, <zone>, <distance>"**, e.g. "Obstacle, center, 1 meter", "Obstacle, right, very close".
- **Named beats unnamed:** if a stable YOLO detection overlaps that sensor zone (per §7.5 mapping), announce the object name with that distance instead ("Chair, center, 1 meter"). Never say both for the same zone in the same moment.
- Priority: CENTER obstacle = P1, LEFT/RIGHT obstacle = P2 (same as objects). Within a level, nearer wins.
- Debounce: the zone must be within the threshold for 3 consecutive packets (~150 ms) before speaking.
- Cooldown: per zone, 4 s, **except** when the distance band gets closer (bands: >1.0 m, 0.5–1.0 m, <0.5 m), which re-announces immediately.
- If several zones are close at once and all are close, say the nearest one; if all three zones are ≤ 1000 mm, say **"Blocked ahead"** (P1) instead of three separate alerts.
- Not suppressed while the user is bending (forward detection always runs), but suppressed when the sensor is stale.

Rules:
- **Only one utterance at a time; never queue more than one pending.** If something newer and of equal or higher priority arrives, it replaces the pending one. Drop any pending utterance older than 1 s (stale).
- **Cooldown**: don't repeat the same (class, zone) within 4 s, unless its distance band got closer (e.g., 2 m → 1 m). P0 hazards: cooldown 3 s for the same hazard.
- **Track stability**: announce an object only after it appears in ≥ 3 of the last 5 frames (reduces flicker). Builder's call on a simple IoU tracker vs class+zone matching.
- Multiple objects: say the single most relevant (priority, then nearest). Optional: "Person and chair, center".
- Distance phrasing: round to 0.5 m ("0.5 meters", "1 meter", "1.5 meters"); omit if unknown; < 0.5 m → "very close".
- Short words. No "detected", no confidence numbers.
- `UtteranceProgressListener` tracks when speech ends (for ducking and for the queue).

### 7.7 UI (Compose, one screen)
- A large **Start / Stop** button (fills most of the screen, TalkBack-labelled); a double-tap anywhere toggles it.
- Status lines (also TalkBack-readable): Sensor: connected/disconnected · Camera fps · Inference ms + GPU/CPU · Last packet age.
- **Debug overlay toggle** (for sighted developers and the demo): camera preview with boxes, labels, zone lines, sensor coverage band, and the three sensor distances. Off by default when running for real (saves battery).
- Speak "Navigation started" / "Navigation stopped".
- All user-facing strings in `strings.xml`.

### 7.8 Failure handling
- Camera permission denied → speak and show why; sensor-only mode (tones + ground alerts) still works.
- No BLE → camera-only mode still works; speak "Sensor not connected" once at start and on every disconnect.
- GPU delegate failure → CPU fallback, log it.
- Inference loop stalls > 1 s → "Camera stopped" (P0).

---

## 8. Latency checklist (do all of these)
- `STRATEGY_KEEP_ONLY_LATEST`; never queue frames.
- 320 input, float16, GPU delegate; the interpreter is created once.
- No per-frame allocation; reuse `ByteBuffer`/`Bitmap`.
- BLE `CONNECTION_PRIORITY_HIGH`; 20 Hz packets; no MTU negotiation needed (20 bytes).
- VL53L5CX at 15 Hz, VL53L1X 33 ms budget, I²C 400 kHz, no Serial spam, no `delay()` in the firmware loop.
- Low-latency `AudioTrack`; small buffer.
- Measure and display: inference ms, end-to-end frame age, packet age. Log (not speak) when targets in §3 are missed.

---

## 9. Testing

**Unit tests (JVM, no device):**
- `SensorPacket.parse` against known bytes (including version mismatch and short packets).
- YOLO output decode + NMS + letterbox box mapping.
- Zone classification + sensor-coverage mapping in `FusionEngine`.
- `AlertScheduler`: cooldown, the closer-distance exception, P0 interruption, stale-drop, debounce, unnamed-obstacle alerts, named-beats-unnamed suppression, "Blocked ahead".

**Who tests:** Claude Code cannot flash the ESP32, install the app or walk around. At the end of each phase, write exact steps for the human tester (flash command / Arduino IDE settings, `./gradlew installDebug`, what to look at, what to paste back: Serial output or `adb logcat -s Dhrishti`). Keep steps small so each hardware round-trip is quick. Log with the tag `Dhrishti`.

**Firmware bench test:** with `DEBUG_SERIAL 1`, print one compact line per packet; confirm 20 Hz, VL53L5CX ~15 Hz, mirroring correct.

**Field test** (write `docs/FIELD_TEST.md` as a checklist): hand on left/center/right at 0.3/0.6/1.2/2 m → correct ear + beep rate; walk toward a wall → "Obstacle, center, 1.5 meters", then "1 meter", then "very close" as you approach, no repeats while standing still; stand at the top of a step → "Step down ahead"; bend down → no false ground alerts; person walks across the view → one announcement, no repetition; switch off the ESP32 → "Sensor disconnected" within ~1 s, reconnect announced; run for 30 min → no crash, note battery drain and phone temperature.

---

## 10. Build order (5 days)

| Day | Firmware | App | Milestone (must work on hardware) |
|---|---|---|---|
| 1 | §6.1 fixes, BLE server, packet, 20 Hz heartbeat | Project skeleton, permissions, `BleSensorClient`, packet parse + test, status screen | Phone shows live L/C/R + ground distances |
| 2 | Verify mirroring, tune filters | CameraX + `YoloDetector` (GPU) + debug overlay + fps/ms | Boxes on screen at ≥ 15 fps |
| 3 | — | `ToneEngine`, `SpeechEngine`, `AlertScheduler`, `FusionEngine` | Hear tones + "Person, center, 1 meter" |
| 4 | — | Failure handling, field test, tune thresholds/cooldowns | **End-to-end demo walking with the device** |
| 5 | [STRETCH] calibration command | README, polish, buffer for bugs; [STRETCH] foreground service | Demo-ready |

---

## 11. Phase 2 (after the deadline, not now)
- Custom YOLO fine-tune: stairs, pothole, pole, kerb/curb, door, open drain, auto-rickshaw, e-rickshaw, cow (public Roboflow datasets + COCO subset). Drop in `model.tflite` + `labels.txt`.
- Hindi speech.
- Haptic feedback (vibration motor on the ESP32 or the phone).
- Foreground service / screen-off operation.

---

## 12. Decisions made on the user's behalf (review these)
These were not explicitly chosen by the user. Claude Code may revisit them with a note in DECISIONS.md:
- Native Kotlin Android app (no cross-platform).
- YOLO11n (or v8n), COCO, 320 input, float16, GPU delegate.
- BLE via NimBLE-Arduino, 20-byte binary packet at 20 Hz.
- Tone distance bands and the speech cooldown/priority rules in §7.6.
- Spoken obstacle alerts start at 1.5 m; "Blocked ahead" when all three zones are within 1 m.
- Stereo earphones assumed (bone-conduction recommended).
- Screen kept on instead of a background service for v1.
- Firmware fixes in §6.1 (ranging frequency, 400 kHz I²C, target_status filtering, robust minimum, no Serial spam).

---

## Appendix A — Current firmware (starting point)

Rework this sketch per §6. Existing behavior to preserve:
- Pins: SDA 21, SCL 22, TCA9548A at 0x70, MPU at 0x68 on mux ch 0, VL53L5CX on ch 1 (LPn pin 16), VL53L1X on ch 2.
- Ground: baseline 1600 mm ± 150 mm, 3-sample rolling average; RAISED below 1450, DROP above 1750.
- Bend pause: angle from the standing reference > 20° while stationary pauses ground classification; it resumes after < 5° and gyro < 10°/s for 1 s, or immediately on movement/walking.
- Walking: accel-magnitude pulses (> 900 raw above the slow baseline, ≥ 250 ms apart, ≥ 2 within 1.5 s, hold 1.2 s).
- Posture: cosine similarity to calibrated STANDING / FORWARD / BACKWARD accel vectors (threshold 0.90).
- MPU config: ±4 g, ±500 °/s, DLPF 0x04, read every 50 ms.
- Forward zones: 8×8, cols 0–2 left, 3–4 center, 5–7 right; per-zone minimum; NEAR ≤ 600, MEDIUM ≤ 1200, else FAR.

```cpp
#include <Wire.h>
#include <SparkFun_VL53L5CX_Library.h>
#include <Adafruit_VL53L1X.h>
#include <math.h>

// =====================================================
// PIN CONFIGURATION
// =====================================================

#define SDA_PIN 21
#define SCL_PIN 22

#define TCA_ADDR 0x70

#define MPU_ADDR 0x68
#define MPU_CHANNEL 0

#define FORWARD_CHANNEL 1
#define DOWNWARD_CHANNEL 2

#define LPN_PIN 16

// =====================================================
// GROUND DETECTION SETTINGS
// =====================================================

#define GROUND_BASELINE 1600
#define GROUND_TOLERANCE 150

#define GROUND_RAISED_THRESHOLD (GROUND_BASELINE - GROUND_TOLERANCE)
#define GROUND_DROP_THRESHOLD (GROUND_BASELINE + GROUND_TOLERANCE)

#define AVERAGE_SAMPLES 3

// =====================================================
// BENDING AND STABILITY SETTINGS
// =====================================================

#define MPU_READ_INTERVAL 50

#define BEND_ANGLE_THRESHOLD 20.0
#define RETURN_ANGLE_THRESHOLD 5.0

#define STABLE_TIME 1000

#define ACCEL_FILTER_ALPHA 0.25

// =====================================================
// WALKING DETECTION SETTINGS
// =====================================================

#define WALKING_ACCEL_THRESHOLD 900
#define WALKING_PULSE_INTERVAL 250
#define WALKING_WINDOW 1500
#define WALKING_MIN_PULSES 2
#define WALKING_HOLD_TIME 1200

// Movement detection thresholds
#define ACTIVE_GYRO_THRESHOLD 12.0
#define GYRO_STABLE_THRESHOLD 10.0
#define ACTIVE_ACCEL_THRESHOLD 500.0

// =====================================================
// MPU6050 REFERENCE VALUES
// From your 50-reading calibration
// =====================================================

// Standing straight
const float STANDING_X = -7940.00;
const float STANDING_Y = -556.71;
const float STANDING_Z = 977.53;

// Forward leaning
const float FORWARD_X = -6052.47;
const float FORWARD_Y = -790.59;
const float FORWARD_Z = -5704.12;

// Backward leaning
const float BACKWARD_X = -5240.25;
const float BACKWARD_Y = -301.00;
const float BACKWARD_Z = 5925.38;

#define POSTURE_SIMILARITY_THRESHOLD 0.90

// =====================================================
// SENSOR OBJECTS
// =====================================================

SparkFun_VL53L5CX forwardSensor;
VL53L5CX_ResultsData forwardData;

Adafruit_VL53L1X downwardSensor;

// =====================================================
// SENSOR STATUS
// =====================================================

bool mpuReady = false;
bool forwardReady = false;
bool downwardReady = false;

unsigned long lastMPURead = 0;

// =====================================================
// GROUND FILTER
// =====================================================

int groundReadings[AVERAGE_SAMPLES] = {0};

int groundIndex = 0;
int groundCount = 0;

// =====================================================
// ACCELEROMETER FILTER
// =====================================================

float filteredAX = 0;
float filteredAY = 0;
float filteredAZ = 0;

bool accelFilterInitialized = false;

// =====================================================
// WALKING DETECTION VARIABLES
// =====================================================

float accelMagnitudeBaseline = 0;

bool magnitudeBaselineInitialized = false;

int walkingPulseCount = 0;

unsigned long walkingWindowStart = 0;
unsigned long lastWalkingPulse = 0;

bool walkingPulseArmed = true;
bool walkingDetected = false;

// =====================================================
// GROUND PAUSE VARIABLES
// =====================================================

bool groundDetectionPaused = false;

unsigned long stableStartTime = 0;

// =====================================================
// MUX FUNCTIONS
// =====================================================

bool selectMuxChannel(uint8_t channel) {

  Wire.beginTransmission(TCA_ADDR);
  Wire.write(1 << channel);

  return Wire.endTransmission() == 0;
}

void disableMux() {

  Wire.beginTransmission(TCA_ADDR);
  Wire.write(0x00);
  Wire.endTransmission();
}

// =====================================================
// RESET GROUND FILTER
// =====================================================

void resetGroundFilter() {

  groundIndex = 0;
  groundCount = 0;

  for (int i = 0; i < AVERAGE_SAMPLES; i++) {
    groundReadings[i] = 0;
  }
}

// =====================================================
// MPU6050 INITIALIZATION
// =====================================================

bool writeMPURegister(byte reg, byte value) {

  Wire.beginTransmission(MPU_ADDR);
  Wire.write(reg);
  Wire.write(value);

  return Wire.endTransmission() == 0;
}

bool initializeMPU() {

  Serial.println("\nInitializing MPU6050...");

  if (!selectMuxChannel(MPU_CHANNEL)) {
    Serial.println("MPU MUX selection failed!");
    return false;
  }

  delay(20);

  if (!writeMPURegister(0x6B, 0x00)) {
    Serial.println("MPU wake-up failed!");
    return false;
  }

  delay(100);

  // Accelerometer +/- 4G
  writeMPURegister(0x1C, 0x08);

  // Gyroscope +/- 500 degrees/second
  writeMPURegister(0x1B, 0x08);

  // Digital low-pass filter
  writeMPURegister(0x1A, 0x04);

  Serial.println("MPU6050 initialized!");

  return true;
}

// =====================================================
// MPU READ HELPER
// =====================================================

int16_t readMPUValue() {

  uint8_t highByte = Wire.read();
  uint8_t lowByte = Wire.read();

  return (int16_t)((highByte << 8) | lowByte);
}

// =====================================================
// POSTURE SIMILARITY
// =====================================================

float calculateSimilarity(
  float ax, float ay, float az,
  float rx, float ry, float rz
) {

  float actualMagnitude =
      sqrt(ax * ax + ay * ay + az * az);

  float referenceMagnitude =
      sqrt(rx * rx + ry * ry + rz * rz);

  if (actualMagnitude == 0 || referenceMagnitude == 0) {
    return -1;
  }

  float dotProduct =
      ax * rx + ay * ry + az * rz;

  return dotProduct /
         (actualMagnitude * referenceMagnitude);
}

// =====================================================
// POSTURE CLASSIFICATION
// =====================================================

String classifyPosture(int16_t ax, int16_t ay, int16_t az) {

  float standingSimilarity = calculateSimilarity(
    ax, ay, az,
    STANDING_X, STANDING_Y, STANDING_Z
  );

  float forwardSimilarity = calculateSimilarity(
    ax, ay, az,
    FORWARD_X, FORWARD_Y, FORWARD_Z
  );

  float backwardSimilarity = calculateSimilarity(
    ax, ay, az,
    BACKWARD_X, BACKWARD_Y, BACKWARD_Z
  );

  float highest = standingSimilarity;

  String posture = "STANDING";

  if (forwardSimilarity > highest) {
    highest = forwardSimilarity;
    posture = "LEANING FORWARD";
  }

  if (backwardSimilarity > highest) {
    highest = backwardSimilarity;
    posture = "LEANING BACKWARD";
  }

  if (highest < POSTURE_SIMILARITY_THRESHOLD) {
    return "UNKNOWN / TRANSITION";
  }

  return posture;
}

// =====================================================
// ANGLE CHANGE FROM STANDING
// =====================================================

float calculateAngleFromStanding(
  float ax, float ay, float az
) {

  float actualMagnitude =
      sqrt(ax * ax + ay * ay + az * az);

  float referenceMagnitude =
      sqrt(
        STANDING_X * STANDING_X +
        STANDING_Y * STANDING_Y +
        STANDING_Z * STANDING_Z
      );

  if (actualMagnitude < 1 || referenceMagnitude < 1) {
    return 0;
  }

  float dotProduct =
      ax * STANDING_X +
      ay * STANDING_Y +
      az * STANDING_Z;

  float cosine =
      dotProduct / (actualMagnitude * referenceMagnitude);

  cosine = constrain(cosine, -1.0, 1.0);

  return acos(cosine) * 180.0 / PI;
}

// =====================================================
// WALKING DETECTION
// =====================================================

bool detectWalking(int16_t ax, int16_t ay, int16_t az) {

  unsigned long currentTime = millis();

  // Calculate total acceleration magnitude
  float accelMagnitude = sqrt(
    (float)ax * ax +
    (float)ay * ay +
    (float)az * az
  );

  // Initialize baseline
  if (!magnitudeBaselineInitialized) {

    accelMagnitudeBaseline = accelMagnitude;
    magnitudeBaselineInitialized = true;

    walkingWindowStart = currentTime;

    return false;
  }

  // Track slowly changing gravity baseline
  accelMagnitudeBaseline +=
      0.02 * (accelMagnitude - accelMagnitudeBaseline);

  // Dynamic acceleration change
  float accelerationChange =
      fabs(accelMagnitude - accelMagnitudeBaseline);

  // Rearm pulse detector after acceleration settles
  if (accelerationChange < WALKING_ACCEL_THRESHOLD * 0.5) {
    walkingPulseArmed = true;
  }

  // Detect a new walking pulse
  if (
    accelerationChange > WALKING_ACCEL_THRESHOLD &&
    walkingPulseArmed &&
    currentTime - lastWalkingPulse >= WALKING_PULSE_INTERVAL
  ) {

    walkingPulseCount++;

    lastWalkingPulse = currentTime;

    walkingPulseArmed = false;
  }

  // Reset pulse counting window
  if (currentTime - walkingWindowStart >= WALKING_WINDOW) {

    walkingPulseCount = 0;

    walkingWindowStart = currentTime;
  }

  // Walking requires repeated pulses
  walkingDetected =
      walkingPulseCount >= WALKING_MIN_PULSES &&
      lastWalkingPulse > 0 &&
      currentTime - lastWalkingPulse < WALKING_HOLD_TIME;

  return walkingDetected;
}

// =====================================================
// GROUND PAUSE CONTROL
// =====================================================

void updateGroundPause(
  float angleChange,
  float gyroMagnitude,
  float accelerationChange,
  bool isWalking
) {

  // Any detected movement protects ground detection
  bool activeMovement =
      gyroMagnitude > ACTIVE_GYRO_THRESHOLD ||
      accelerationChange > ACTIVE_ACCEL_THRESHOLD;

  // -----------------------------------------------
  // WALKING OR MOVEMENT HAS PRIORITY
  // -----------------------------------------------

  if (isWalking || activeMovement) {

    if (groundDetectionPaused) {

      Serial.println("\nMOVEMENT DETECTED");
      Serial.println("GROUND DETECTION RESUMED");

      resetGroundFilter();

      groundDetectionPaused = false;
    }

    stableStartTime = 0;

    return;
  }

  // -----------------------------------------------
  // PAUSE ONLY IF STATIONARY AND BENT
  // -----------------------------------------------

  bool bendingDetected =
      angleChange > BEND_ANGLE_THRESHOLD;

  if (!groundDetectionPaused && bendingDetected) {

    groundDetectionPaused = true;

    stableStartTime = 0;

    Serial.println("\n*************************************");
    Serial.println("BENDING DETECTED WHILE STATIONARY");
    Serial.println("GROUND DETECTION PAUSED");
    Serial.println("*************************************");
  }

  // -----------------------------------------------
  // CHECK RETURN TO STANDING
  // -----------------------------------------------

  if (groundDetectionPaused) {

    bool stablePosture =
        angleChange < RETURN_ANGLE_THRESHOLD &&
        gyroMagnitude < GYRO_STABLE_THRESHOLD;

    if (stablePosture) {

      if (stableStartTime == 0) {
        stableStartTime = millis();
      }

      if (millis() - stableStartTime >= STABLE_TIME) {

        groundDetectionPaused = false;

        resetGroundFilter();

        stableStartTime = 0;

        Serial.println("\n*************************************");
        Serial.println("POSTURE STABLE");
        Serial.println("GROUND DETECTION RESUMED");
        Serial.println("*************************************");
      }

    } else {

      stableStartTime = 0;
    }
  }
}

// =====================================================
// MPU6050 READING
// =====================================================

void readMPU6050() {

  if (!selectMuxChannel(MPU_CHANNEL)) {
    Serial.println("MPU channel selection failed!");
    return;
  }

  Wire.beginTransmission(MPU_ADDR);
  Wire.write(0x3B);

  if (Wire.endTransmission(false) != 0) {
    Serial.println("MPU register selection failed!");
    return;
  }

  uint8_t received =
      Wire.requestFrom(MPU_ADDR, (uint8_t)14, (uint8_t)true);

  if (received != 14) {

    Serial.println("MPU reading failed!");

    while (Wire.available()) {
      Wire.read();
    }

    return;
  }

  int16_t ax = readMPUValue();
  int16_t ay = readMPUValue();
  int16_t az = readMPUValue();

  int16_t temp = readMPUValue();

  int16_t gx = readMPUValue();
  int16_t gy = readMPUValue();
  int16_t gz = readMPUValue();

  // -----------------------------------------------
  // FILTER ACCELEROMETER
  // -----------------------------------------------

  if (!accelFilterInitialized) {

    filteredAX = ax;
    filteredAY = ay;
    filteredAZ = az;

    accelFilterInitialized = true;

  } else {

    filteredAX += ACCEL_FILTER_ALPHA * (ax - filteredAX);
    filteredAY += ACCEL_FILTER_ALPHA * (ay - filteredAY);
    filteredAZ += ACCEL_FILTER_ALPHA * (az - filteredAZ);
  }

  // -----------------------------------------------
  // ANGLE CHANGE
  // -----------------------------------------------

  float angleChange = calculateAngleFromStanding(
    filteredAX,
    filteredAY,
    filteredAZ
  );

  // -----------------------------------------------
  // GYROSCOPE MAGNITUDE
  // -----------------------------------------------

  float gyroX = gx / 65.5;
  float gyroY = gy / 65.5;
  float gyroZ = gz / 65.5;

  float gyroMagnitude = sqrt(
    gyroX * gyroX +
    gyroY * gyroY +
    gyroZ * gyroZ
  );

  // -----------------------------------------------
  // WALKING DETECTION
  // -----------------------------------------------

  bool isWalking = detectWalking(ax, ay, az);

  float accelMagnitude = sqrt(
    (float)ax * ax +
    (float)ay * ay +
    (float)az * az
  );

  float accelerationChange = 0;

  if (magnitudeBaselineInitialized) {

    accelerationChange =
        fabs(accelMagnitude - accelMagnitudeBaseline);
  }

  // -----------------------------------------------
  // UPDATE GROUND DETECTION
  // -----------------------------------------------

  updateGroundPause(
    angleChange,
    gyroMagnitude,
    accelerationChange,
    isWalking
  );

  // -----------------------------------------------
  // SERIAL OUTPUT
  // -----------------------------------------------

  Serial.println("\n========== MPU6050 ==========");

  Serial.print("Accel X: ");
  Serial.print(ax);

  Serial.print(" | Y: ");
  Serial.print(ay);

  Serial.print(" | Z: ");
  Serial.println(az);

  Serial.print("Gyro magnitude: ");
  Serial.print(gyroMagnitude, 2);
  Serial.println(" deg/s");

  Serial.print("Angle change: ");
  Serial.print(angleChange, 2);
  Serial.println(" degrees");

  Serial.print("Activity: ");
  Serial.println(isWalking ? "WALKING" : "NOT WALKING");

  Serial.print("Posture: ");
  Serial.println(classifyPosture(ax, ay, az));

  Serial.print("Ground detection: ");
  Serial.println(
    groundDetectionPaused ? "PAUSED" : "ACTIVE"
  );

  if (groundDetectionPaused && stableStartTime != 0) {

    Serial.print("Stability timer: ");
    Serial.print(millis() - stableStartTime);
    Serial.println(" / 1000 ms");
  }

  Serial.println("=============================");
}

// =====================================================
// FORWARD OBSTACLE CLASSIFICATION
// =====================================================

String getObstacleStatus(int distance) {

  if (distance < 0 || distance >= 4000)
    return "NO VALID DATA";

  if (distance <= 600)
    return "NEAR";

  if (distance <= 1200)
    return "MEDIUM";

  return "FAR";
}

// =====================================================
// FORWARD VL53L5CX INITIALIZATION
// =====================================================

bool initializeForwardSensor() {

  Serial.println("\nInitializing Forward VL53L5CX...");

  if (!selectMuxChannel(FORWARD_CHANNEL)) {
    Serial.println("Forward MUX selection failed!");
    return false;
  }

  pinMode(LPN_PIN, OUTPUT);

  digitalWrite(LPN_PIN, LOW);
  delay(10);

  digitalWrite(LPN_PIN, HIGH);
  delay(100);

  if (!forwardSensor.begin()) {
    Serial.println("Forward VL53L5CX not detected!");
    return false;
  }

  forwardSensor.setResolution(64);

  if (!forwardSensor.startRanging()) {
    Serial.println("Forward ranging failed!");
    return false;
  }

  Serial.println("Forward VL53L5CX ready!");

  return true;
}

// =====================================================
// FORWARD VL53L5CX READING
// =====================================================

void readForwardSensor() {

  if (!selectMuxChannel(FORWARD_CHANNEL)) {
    Serial.println("Forward channel selection failed!");
    return;
  }

  if (forwardSensor.isDataReady()) {

    if (forwardSensor.getRangingData(&forwardData)) {

      int leftMin = 4000;
      int centerMin = 4000;
      int rightMin = 4000;

      for (int row = 0; row < 8; row++) {

        for (int col = 0; col < 8; col++) {

          int index = row * 8 + col;

          int distance = forwardData.distance_mm[index];

          if (distance <= 0 || distance >= 4000) {
            continue;
          }

          if (col <= 2) {

            if (distance < leftMin)
              leftMin = distance;
          }

          else if (col <= 4) {

            if (distance < centerMin)
              centerMin = distance;
          }

          else {

            if (distance < rightMin)
              rightMin = distance;
          }
        }
      }

      Serial.println("\n======= FORWARD OBSTACLE DETECTION =======");

      Serial.print("LEFT: ");

      if (leftMin == 4000) {
        Serial.println("No valid reading");
      } else {
        Serial.print(leftMin);
        Serial.print(" mm - ");
        Serial.println(getObstacleStatus(leftMin));
      }

      Serial.print("CENTER: ");

      if (centerMin == 4000) {
        Serial.println("No valid reading");
      } else {
        Serial.print(centerMin);
        Serial.print(" mm - ");
        Serial.println(getObstacleStatus(centerMin));
      }

      Serial.print("RIGHT: ");

      if (rightMin == 4000) {
        Serial.println("No valid reading");
      } else {
        Serial.print(rightMin);
        Serial.print(" mm - ");
        Serial.println(getObstacleStatus(rightMin));
      }

      Serial.println("==========================================");
    }
  }
}

// =====================================================
// DOWNWARD VL53L1X INITIALIZATION
// =====================================================

bool initializeDownwardSensor() {

  Serial.println("\nInitializing Downward VL53L1X...");

  if (!selectMuxChannel(DOWNWARD_CHANNEL)) {
    Serial.println("Downward MUX selection failed!");
    return false;
  }

  if (!downwardSensor.begin(0x29, &Wire, false)) {
    Serial.println("Downward VL53L1X not detected!");
    return false;
  }

  if (!downwardSensor.startRanging()) {
    Serial.println("Downward ranging failed!");
    return false;
  }

  Serial.println("Downward VL53L1X ready!");

  return true;
}

// =====================================================
// GROUND AVERAGE
// =====================================================

int calculateGroundAverage() {

  long total = 0;

  for (int i = 0; i < groundCount; i++) {
    total += groundReadings[i];
  }

  if (groundCount == 0) {
    return 0;
  }

  return total / groundCount;
}

// =====================================================
// GROUND CLASSIFICATION
// =====================================================

String getGroundStatus(int distance) {

  if (distance < GROUND_RAISED_THRESHOLD) {
    return "POSSIBLE RAISED SURFACE";
  }

  if (distance > GROUND_DROP_THRESHOLD) {
    return "POSSIBLE DROP";
  }

  return "NORMAL GROUND";
}

// =====================================================
// DOWNWARD SENSOR READING
// =====================================================


void readDownwardSensor() {

  if (!selectMuxChannel(DOWNWARD_CHANNEL)) {
    Serial.println("Downward channel selection failed!");
    return;
  }

  if (downwardSensor.dataReady()) {

    int16_t distance = downwardSensor.distance();

    downwardSensor.clearInterrupt();

    Serial.println("\n======= GROUND DETECTION =======");

    // Always display raw distance, even when paused
    if (distance > 0 && distance < 4000) {

      Serial.print("Raw distance: ");
      Serial.print(distance);
      Serial.println(" mm");

      // If paused, display distance but do not classify
      if (groundDetectionPaused) {

        Serial.println("Ground status: PAUSED");
        Serial.println("Surface classification disabled while bending.");
        Serial.print("Ground baseline: ");
        Serial.print(GROUND_BASELINE);
        Serial.println(" mm");

        Serial.println("================================");
        return;
      }

      // Collect readings for rolling average
      groundReadings[groundIndex] = distance;

      groundIndex = (groundIndex + 1) % AVERAGE_SAMPLES;

      if (groundCount < AVERAGE_SAMPLES) {
        groundCount++;
      }

      int averageDistance = calculateGroundAverage();

      Serial.print("Average distance: ");
      Serial.print(averageDistance);
      Serial.println(" mm");

      Serial.print("Ground baseline: ");
      Serial.print(GROUND_BASELINE);
      Serial.println(" mm");

      Serial.print("Raised surface threshold: ");
      Serial.print(GROUND_RAISED_THRESHOLD);
      Serial.println(" mm");

      Serial.print("Drop threshold: ");
      Serial.print(GROUND_DROP_THRESHOLD);
      Serial.println(" mm");

      Serial.print("Ground status: ");
      Serial.println(getGroundStatus(averageDistance));

      Serial.print("Samples collected: ");
      Serial.print(groundCount);
      Serial.print("/");
      Serial.println(AVERAGE_SAMPLES);

    } else {

      Serial.println("INVALID DOWNWARD READING");

      if (!groundDetectionPaused) {
        resetGroundFilter();
      }
    }

    Serial.println("================================");
  }
}

// =====================================================
// SETUP
// =====================================================

void setup() {

  Serial.begin(115200);

  delay(1000);

  Serial.println("\n==================================");
  Serial.println(" ESP32 NAVIGATION SYSTEM STARTING ");
  Serial.println("==================================");

  Wire.begin(SDA_PIN, SCL_PIN);

  Wire.setClock(100000);

  delay(100);

  // Initialize forward sensor
  forwardReady = initializeForwardSensor();

  // Initialize downward sensor
  downwardReady = initializeDownwardSensor();

  // Initialize MPU6050
  mpuReady = initializeMPU();

  disableMux();

  Serial.println("\n========== INITIALIZATION STATUS ==========");

  Serial.print("Forward VL53L5CX: ");
  Serial.println(forwardReady ? "READY" : "FAILED");

  Serial.print("Downward VL53L1X: ");
  Serial.println(downwardReady ? "READY" : "FAILED");

  Serial.print("MPU6050: ");
  Serial.println(mpuReady ? "READY" : "FAILED");

  Serial.println("===========================================");

  Serial.println("Navigation system running...");
}

// =====================================================
// MAIN LOOP
// =====================================================

void loop() {

  // Forward obstacle detection ALWAYS runs
  if (forwardReady) {
    readForwardSensor();
  }

  // Downward sensor continues collecting data.
  // Classification pauses only when required.
  if (downwardReady) {
    readDownwardSensor();
  }

  // Read MPU6050 every 50 milliseconds
  if (
    mpuReady &&
    millis() - lastMPURead >= MPU_READ_INTERVAL
  ) {

    lastMPURead = millis();

    readMPU6050();
  }

  delay(20);
}
```
