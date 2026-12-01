# Dhrishti — decisions log

Builder's calls and deviations from `DHRISHTI_PLAN.md`, with why and what it costs if wrong.

## Day 1 (2026-12-01/02)

### Toolchain
- **ESP32 core is 4.0.0, not 3.x** (that's what is installed). NimBLE-Arduino **2.6.0** (latest 2.x) compiles cleanly on it with no warnings.
  *If wrong:* BLE misbehaves at runtime on core 4 → install core 3.3.x in Boards Manager and rebuild; the sketch uses only NimBLE 2.x APIs, so no code change.
- **Android: AGP 9.5.3 / Gradle 9.8.1 / Kotlin 2.4.21 (built-in Kotlin)**, chosen so the project also runs on Android Studio's bundled JDK 25.
- **compileSdk 36, not 35.** Android 36 is installed; 35 isn't. targetSdk stays **35** as planned.
- **Compose BOM pinned to 2025.12.00.** Newer BOMs need compileSdk 37, which isn't installed. *If wrong:* nothing functional; bump BOM + compileSdk together later.

### Firmware
- **Forward grid orientation defaults are a guess:** `FORWARD_MIRROR_X 1`, `FORWARD_ROW0_IS_TOP 1`. Verify with `DEBUG_GRID 1` (see `docs/HARDWARE_TESTS.md`, step A3). *If wrong:* left/right swapped, or the wrong rows ignored as floor. Fix by flipping one define.
- `FORWARD_IGNORE_BOTTOM_ROWS 1` (plan default).
- **`setWireMaxPacketSize(128)`** on the VL53L5CX (ESP32's Wire buffer is 128 B): faster firmware upload at boot and faster frame reads. *If wrong:* the sensor fails to init → set back to 32.
- **Validity windows:** fwdValid if the last VL53L5CX frame is ≤ 300 ms old (~4 frames at 15 Hz); downValid ≤ 200 ms; mpuValid ≤ 200 ms. Zone distances are sent as 0 when fwdValid is false.
- **Ground status precedence at send time:** PAUSED > INVALID (no valid downward reading) > NOT_ENOUGH_SAMPLES (< 3 samples since reset) > NORMAL/RAISED/DROP. The original sketch classified from 1–2 samples; now it waits for the full 3-sample average (~100 ms at 33 ms budget).
- **Robust zone minimum** = second-smallest valid zone in the column group (plan §6.1.5), smallest if only one is valid.
- **Boot messages are always printed** (setup only, not the hot path). Runtime prints are behind `DEBUG_SERIAL` / `DEBUG_GRID`, default 0.
- **Packet timer doesn't burst to catch up** after a slow loop iteration; it resyncs instead (stale catch-up packets have no value).
- **VL53L1X inter-measurement period set to 36 ms.** The plan's `setTimingBudget(33)` alone doesn't raise the rate: the inter-measurement period does, and it must be ≥ the budget. This gives ~28 Hz. *If wrong:* the sensor errors → raise it to 50.
- Advertising: the 128-bit service UUID is in the advertisement and the name in the scan response (both don't fit in 31 bytes).

### App
- **Toggle gesture:** double-tap anywhere toggles Start/Stop; **a single tap does nothing** (a chest-mounted phone gets stray touches). With TalkBack on, the big button's normal activation (TalkBack double-tap) toggles once.
- **"Sensor connected" is also spoken on the first connection**, not only on recovery. "Sensor not connected" is spoken once if no sensor is found within **5 s** of Start.
- **BLE reconnect:** first a direct connect to the remembered address (2.5 s timeout), then one long-running filtered scan (restarting scans repeatedly gets throttled by Android: 5 starts / 30 s). Backoff 250 ms → 4 s.
- **Scan watchdog (every 2 s):** Android silently kills a scan when Bluetooth is switched off or the permission is revoked. The client notices, reports it ("Please turn on Bluetooth") and restarts the scan when it's back.
- **Permission denied → navigation still starts** (later: camera-only mode) and says why Bluetooth is needed.
- **Firmware version mismatch:** packets are ignored, so the link goes stale → "Sensor disconnected" + "Firmware version mismatch" (spoken once per Start) and shown on screen.
- **Staleness check every 100 ms** (UI + announcer ticker), so "Sensor disconnected" comes 0.5–0.6 s after the last packet.
- Speech before TTS is ready: only the latest request is kept (stale speech is worse than none).

### Not verified yet (needs hardware)
- Nothing above has run on the ESP32 or the S20 FE yet. The firmware compiles; the app builds, passes lint (0 errors) and 20 JVM unit tests.
- The firmware packer (`packet.h`) and the app parser (`SensorPacket.kt`) are both written against the §6.3 table; the app test uses a hand-built byte array. There's no host C compiler here to cross-test them, so the first real packet on the status screen is the end-to-end check.
