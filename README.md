# Dhrishti

A chest-worn navigation aid for visually impaired people: an ESP32 sensor unit
(VL53L5CX forward depth, VL53L1X downward, MPU6050) streams to an Android app over
BLE. The app runs YOLO on the phone camera and gives stereo proximity tones plus
short English speech.

> **Dhrishti is an aid, not a replacement for a white cane or guide.**

Design & build plan: [`DHRISHTI_PLAN.md`](DHRISHTI_PLAN.md) · decisions: [`docs/DECISIONS.md`](docs/DECISIONS.md) ·
tester steps: [`docs/HARDWARE_TESTS.md`](docs/HARDWARE_TESTS.md)

## Layout

```
firmware/dhrishti_esp32/   Arduino sketch (ESP32) + packet.h (BLE packet contract)
android/                   Android app (Kotlin, Compose), package com.dhrishti.app
docs/                      decisions, hardware/field test steps
model/                     YOLO export script + instructions (model/README.md)
```

## Status

| Day | Milestone | State |
|---|---|---|
| 1 | Phone shows live L/C/R + ground distances | **Verified on hardware**: forward sensor ~15 Hz, grid orientation and floor row checked, reset recovery 10/10, phone connects in ~1.4 s |
| 2 | YOLO boxes on screen ≥ 15 fps | **Verified on hardware**: YOLO11n (320 px, float16) on the S20 FE GPU, 15 fps, ~40 ms per frame, model loads in 2.3 s |
| 3 | Tones + speech | **Verified on hardware**: "Person, center, 2 meters", "Bed…", "Couch…"; obstacle and step speech; 133 unit tests |
| — | Ground calibration (plan §6.4) | **Verified on hardware**: two-step (stand, lean) tilt-compensated calibration saved on the ESP32; leaning no longer gives step alerts |
| 4 | End-to-end walking demo | — |
| 5 | Demo-ready | — |

## Build

**Firmware:** Arduino IDE, board *ESP32 Dev Module*, libraries SparkFun VL53L5CX, Adafruit VL53L1X,
NimBLE-Arduino 2.x. See `docs/HARDWARE_TESTS.md`.

**App:** JDK 17+ (Android Studio's bundled JDK works). From `android/`:

```
./gradlew testDebugUnitTest   # JVM unit tests
./gradlew installDebug        # install on a connected phone
adb logcat -s Dhrishti        # app log
```

## BLE packet (v1)

20 bytes, little-endian, 20 Hz notify on characteristic `8f1c0002-6b3a-4d2e-9a11-3c5e7a9b0000`
(service `8f1c0001-…`). The table is in `DHRISHTI_PLAN.md` §6.3. It is implemented in
`firmware/dhrishti_esp32/packet.h` and parsed in `android/app/src/main/java/com/dhrishti/app/ble/SensorPacket.kt`.
Change both together and bump the version.
