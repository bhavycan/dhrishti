# Hardware test steps (for the human tester)

Claude Code can't flash the ESP32, install the app or walk around. These steps are
kept short so each round-trip is quick. **Paste back** what each step asks for.

---

## Day 1 — "Phone shows live L/C/R + ground distances"

### A. Firmware bench test (ESP32 on USB, phone not needed)

**One-time setup (already done on this PC):** library **NimBLE-Arduino 2.6.0** (h2zero) is installed.
SparkFun VL53L5CX and Adafruit VL53L1X were already installed.

1. Open `firmware/dhrishti_esp32/dhrishti_esp32.ino` in Arduino IDE.
   Board: **ESP32 Dev Module** (or NodeMCU-32S) · Upload speed 921600 · everything else default.
2. **A1 – boot + rate.** Set `#define DEBUG_SERIAL 1` (top of the file), upload, and open Serial Monitor at **115200**.
   Expect:
   - `Forward VL53L5CX: READY`, `Downward VL53L1X: READY`, `MPU6050: READY`, `BLE advertising as Dhrishti-ESP32`
   - then ~20 lines per second like
     `seq= 12 L=1450 C= 980 R=   0 gRaw=1602 gAvg=1598 gs=0 fl=0x07 post=0 ang=  3.2 fwdAge= 40ms fwdHz=15 ble=0 ...`
   - `fwdHz` ≈ **15** (the old sketch ran ~1 Hz), `fl=0x07` when all three sensors are valid, `gs=0` (NORMAL) when standing on flat floor.
   - If init fails or values are garbage, change `I2C_CLOCK_HZ` to `100000` and retry.
   - After a reset the firmware frees a stuck I2C bus and retries the forward sensor by itself (you may see
     "I2C bus was held low…" or "recovered on attempt 2"; both are fine). If `L/C/R` still stay 0 with `fwdHz=0` and `rdy=0`:
     **unplug the USB/power for 5 s**. `rdy` = frames the sensor announced, `fail` = failed reads, `err` = library error code.
   **Paste back:** the boot lines + ~10 data lines.
3. **A2 – left/right.** Wear the unit (or hold it as worn). Put a hand ~30 cm in front, on the **wearer's left**.
   Expect `L` to drop to ~300 while `C`/`R` stay larger.
   **Paste back:** 3 lines each for hand-left, hand-center, hand-right.
   *If left and right are swapped:* change `FORWARD_MIRROR_X` (1 ↔ 0) and re-upload.
4. **A3 – floor rows.** Set `#define DEBUG_GRID 1`, upload. Once a second it prints the 8×8 grid as the wearer sees it
   (top row first, wearer's left on the left; `.` = no valid reading).
   - Hold a hand **low** in front of the sensor: the small numbers must appear in the **bottom** rows.
     If they appear at the top, change `FORWARD_ROW0_IS_TOP` (1 ↔ 0).
   - Stand in an empty corridor: note whether the bottom 1–2 rows show the floor (≈1.5–3 m).
   **Paste back:** one grid with the hand low, one in an empty corridor.
5. Set `DEBUG_SERIAL 0` and `DEBUG_GRID 0` again and upload (Serial printing slows the loop).

### B. Install the app (Samsung S20 FE)

Phone: Settings → About phone → Software information → tap *Build number* 7× → Developer options → **USB debugging ON**. Plug in and accept the prompt.

Either **Android Studio**: *Open* the `android/` folder → Run ▶.
Or from a terminal in `android/`:

```
./gradlew installDebug          (Windows PowerShell: .\gradlew installDebug)
```

### C. App + sensor test

1. Open **Dhrishti**. You should hear "Dhrishti started".
2. **Double-tap** the screen. Allow the Bluetooth ("Nearby devices") permission. Hear "Navigation started".
3. Within a few seconds: "**Sensor connected**". The screen shows
   `Sensor: connected · 20 pkt/s · age NN ms` (age should stay under ~100 ms),
   plus `Forward: L … · C … · R …`, `Ground: NORMAL · raw … · avg …` and `Body: STANDING …`.
4. Move a hand left/center/right in front of the sensor: the matching number changes.
5. **Switch the ESP32 off.** Within ~1 s: "**Sensor disconnected**". Switch it on: "**Sensor connected**" (the VL53L5CX boot takes a few seconds).
6. Double-tap: "Navigation stopped".

7. **Ground calibration.** Wear the unit, navigate, stand straight on flat floor, tap **Calibrate ground**.
   Hear "Calibrating ground. Stand straight and still.", then "Now lean slightly forward, and hold still." (lean ~5–10°),
   then "Ground calibrated". The ground line shows the new `base … mm`. Afterwards, leaning forward and back on flat
   floor must give no step alerts.
   Tapping it while walking or holding the unit flat → "Calibration failed. Stand straight and still…". The baseline
   survives switching the ESP32 off and on.

**Paste back:** a photo/screenshot of the status screen, and the log from

```
adb logcat -s Dhrishti
```

(captured from step 2 to step 6). Also note anything wrong.

---

## Days 2–3 — camera, YOLO, tones, speech (phone; ESP32 optional for D1–D3)

Needs `model.tflite` + `labels.txt` in `android/app/src/main/assets/` (see `model/README.md`).
Without them the app says "Object detection unavailable" and runs sensor-only.

**D1 – camera + detection speed (phone only).** Install, double-tap, allow Camera + Nearby devices.
Turn on **Debug view**. Point at people/chairs.
Expect boxes on screen; status line `Camera: NN fps · NN ms GPU · age NN ms`, with fps ≥ 15 and inference ≤ 35 ms.
**Paste back:** a screenshot and the `YOLO ready: …` and `Camera sensor … HFOV …` lines from `adb logcat -s Dhrishti`.

**D2 – speech for objects (phone only).** Debug view off. A person walks in front → "Person, center" (no distance without the ESP32), said once.

**D3 – tones + named distances (phone + ESP32).** Hand in front → beeps (left/center/right ear by side). Chair in front at ~1 m → "Chair, center, 1 meter".
With Debug view on, check the colored sensor band lines up with the hand (if it's shifted, note by how much: it's tuned with `sensorXOffset`).

Then run the full `docs/FIELD_TEST.md`.
