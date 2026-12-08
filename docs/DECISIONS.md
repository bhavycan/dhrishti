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
- **Forward grid orientation, all verified on hardware (tests A2/A3, 2026-12-02):**
  - **`FORWARD_MIRROR_X 0`**, not the guessed 1, which had left and right swapped. With 0, a hand on the wearer's right gives R = 300 mm, in the right-hand grid columns; a hand on the left shows in the left column.
  - **`FORWARD_ROW0_IS_TOP 1`:** a low hand shows in the bottom rows with the unit upright.
- **`FORWARD_IGNORE_BOTTOM_ROWS 1`** (plan default) is confirmed. Upright, with a wall at ~2.5 m, the bottom row read ~1.4 m in every column (the floor) while the row above still saw the wall. Re-check in an empty corridor in the field test.
- Note: the forward view is narrower than it feels. A hand far out to the side, 30 cm away, only reaches the edge column, and a single close cell is ignored by design (second-smallest rule).
- **VL53L5CX I2C chunk size: 32 bytes (library default, `FORWARD_WIRE_PACKET_SIZE`).** I first planned 128 (the ESP32 Wire buffer size) for faster reads. Called before `begin()`, it crashed the ESP32 at boot: the library only creates its I2C object inside `begin()`. Now it's set after `begin()`. 32 is verified at ~15.5 frames/s (hardware test A1, 2026-12-02). 128 is untested, not proven bad. *If wrong:* reads take longer than needed; try 128 later.
- **Recovery after an ESP32 reset.** The sensors stay powered across ESP32 resets (upload, EN, brownout), and in testing about 1 in 3 warm resets left the forward sensor dead. Two symptoms showed up: the I2C bus held low ("Forward MUX selection failed!"), or READY but never data-ready. A reset often lands in the middle of a VL53L5CX frame read, so the device keeps holding SDA low. Fix:
  1. **I2C bus recovery at boot:** clock SCL until SDA is released, then send a STOP, before `Wire.begin()`.
  2. **Forward start check:** the init only counts if a first frame arrives within 1 s. Otherwise it re-inits, up to 3 attempts.

  Verified 10/10 warm resets (2026-12-02); both paths triggered at least once. *Cost:* each extra attempt adds ~2–3 s of boot time and leaks one small library driver object (boot only). If all attempts fail, the forward sensor is reported invalid (`fwdValid` 0) and the rest keeps working.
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

## Days 2–3 (built without hardware, 2026-12-02)

The phone wasn't available, so Days 2–3 were built with unit tests ahead of the Day 1 hardware check (user agreed). They depend only on the packet format.

### Model / detection
- **Ultralytics pinned to 8.4.82.** From 8.4.83, TFLite export became `format="litert"`, which is FP32/INT8 only and refuses to run on Windows. 8.4.82 still exports float16 TFLite via onnx2tf.
- **Exported on this PC on 2026-12-03** (77 s, `model/work/export5.log`) once `tf_keras` and `onnx2tf` were installed in the venv and ~2.5 GB RAM was free. On the S20 FE: GPU delegate, 15 fps, ~40 ms inference, 2.3 s init. Earlier: **the export hadn't completed on this PC.** The first attempt failed because TensorFlow can't be installed from inside a running export on Windows (locked file); the second was stopped because the PC ran low on memory. Steps and a Colab alternative are in `model/README.md`.
- **LiteRT 1.4.2** (classic `Interpreter` + `GpuDelegate`, `org.tensorflow.lite`), with `setPrecisionLossAllowed(true)` (FP16 on GPU). CPU fallback: XNNPACK, 4 threads.
- **Output layout:** the axis whose size is 4 + labels is the channel axis; if neither matches, the smaller axis is. Coordinates are treated as normalized if no box value exceeds 2, else as pixels (Ultralytics TFLite outputs normalized).
- Letterbox padding is gray 114, as in Ultralytics.
- **Stability tracker:** class + direction matching (3 of the last 5 frames), not IoU. When several detections share a key, the nearest is used. An object crossing a third-line restarts its count (a short delay, not a false alert).
- **`assets/announce.txt`** (optional) overrides the spoken-class list, so a custom model with new classes needs no code change (G6).
- The camera HFOV comes from Camera2 at runtime, using the sensor's short side in portrait. Default 53°. This assumes the 640×480 analysis stream isn't cropped from the sensor's 4:3 array.
- The camera runs only while navigating; the preview is bound only when the Debug view is on.

### Alerts
- **No stored queue.** Each poll picks the best alert that is true *now*; while speech plays, non-urgent alerts wait, and if the condition ends meanwhile, it's never said. This implements "≤ 1 pending, replaced by newer, dropped when stale" without a separate pending slot.
- **Named beats unnamed, extended in time:** when an object is spoken, the obstacle keys of the sensor zones it overlaps also go on cooldown. When YOLO then loses the chair, we don't immediately say "Obstacle, center" for the same thing. The same applies to "Blocked ahead": all three zones go on cooldown.
- Distance bands for the closer-re-announce rule: obstacles >1 m / 0.5–1 m / <0.5 m (plan); objects unknown / >2 m / 1–2 m / 0.5–1 m / <0.5 m.
- Distance rounding: `(mm + 250) / 500` half-meters; under 0.5 m is "very close".
- **Ground hazards repeat every 3 s while they persist** (the plan's cooldown, applied literally). *If wrong:* standing at a step repeats "Step down ahead"; change it to re-arm only after the hazard clears.
- Camera objects older than 700 ms are ignored, so a stalled camera never produces stale names.
- "Sensor connected/disconnected/not connected", "Camera stopped" and "Firmware version mismatch" are spoken directly, interrupting other speech, outside the scheduler.

### Tone
- **Hard pan** (left = left ear only). Beep 60 ms with 5 ms ramps, amplitude about 37% of full scale. 880 Hz normally, 1200 Hz under 0.6 m. The hazard tone is 2 × 120 ms at 300 Hz with an 80 ms gap.
- Usage `ASSISTANCE_SONIFICATION`; 5 ms chunks on an urgent-audio thread; zeros are streamed when silent (keeps latency low).
- The speech engine marks itself as speaking the moment it's asked to speak (not on the engine's start callback), so the scheduler can't slip in a second utterance.

## Ground baseline calibration (plan §6.4, built 2026-12-03 at the user's request)

The plan marks this [STRETCH]; the user asked for it ahead of the rest because of frequent "Step up ahead" alerts.
- **Protocol:** command characteristic `8f1c0003-…` (WRITE + NOTIFY), as in plan §6.3.
  - Commands: `0x01` = calibrate ground (as specified), `0x02` = report the current baseline. 0x02 is my addition, so the app can show the baseline on screen.
  - Replies are notified on the same characteristic, 4 bytes: `[command, status, baseline u16]` (`packet.h`, `CommandReply.kt`). The 20-byte sensor packet is unchanged, so it stays v1 and older apps keep working.
- **Firmware:** the unit averages the downward sensor for 2 s, but only while STANDING, not walking and not bent; moving during the 2 s aborts. It rejects:
  - fewer than 20 samples;
  - a spread (max − min) over 150 mm;
  - a mean outside 500–2500 mm.
  
  The baseline is **saved in flash** (`Preferences`, key `gbase`) and reloaded at boot, so the user calibrates once. During the 2 s the ground is reported as PAUSED, so the old baseline can't trigger step alerts.
- **App:**
  - A "Calibrate ground" button, always enabled; if calibration can't run, the app says why (not navigating / sensor not connected / old firmware).
  - It says "Calibrating ground. Stand straight and still." and sends the command once that has been spoken, so the wearer is already still during the 2 s.
  - It then speaks the result. There's no reply timeout of its own beyond 4 s; after that it says "No reply from sensor".
  - Spoken alerts are held back during calibration. The baseline is shown on the ground status line.
- **Verified on hardware (2026-12-03):** a tap with the unit lying flat was correctly rejected (FAIL_MOVING). Upright, 49 samples at 1546–1592 mm gave a baseline of **1569 mm** (was 1600), and the app said "Ground calibrated".
- **Finding:** the default 1600 was only 31 mm off. The frequent step alerts came from handling the unit (held or tilted), not from the baseline. Re-check false step alerts while worn and walking in the field test.

## Startup order and single app instance (2026-12-03)

- **Bluetooth starts before the sensors** (user request). Sensor init can take 3–15 s: the VL53L5CX firmware upload takes ~3 s, and retries add ~4 s each. With BLE last, the phone couldn't find the unit for that long after power-on.
  - BLE is now up ~0.6 s after power-on. A temporary FreeRTOS task (priority 2, core 1) sends the 20 Hz packet while `setup()` runs, so the phone connects at once and sees each sensor as invalid until it is ready. It stops before `loop()` takes over. `sendPacket()` does no I2C, so it can't disturb the sensor init.
  - Commands received during setup are handled once `loop()` starts.
  - **Verified:** plug-in → phone finds the unit after 0.4 s → "Sensor connected" after 1.6 s; sensors ready 4.4 s after power-on.
  - Known limit: if the unit restarts *while connected*, Android takes ~5 s to notice the old link is gone (its supervision timeout), so "Sensor connected" comes ~6 s after the restart.
- **`launchMode="singleTask"`** on MainActivity. Starting the app from adb and then from the launcher created a second activity, giving two ViewModels, two BLE clients, double speech and two tone engines. Now every launch returns to the one instance (verified: 3 launches → 1 "Dhrishti started").

## Low obstacle vs step up; sunlight (2026-12-03)

- **Low obstacles seen only by the downward sensor** (a box or bag the forward sensor looks over) used to be announced as "Step up ahead".
  - A step of height *h* shortens the downward reading by at most *h* / sin(beam angle): about 180–350 mm for steps and kerbs up to ~25 cm.
  - **New ground status `GROUND_OBSTACLE` (6)** when the reading is more than **`STEP_UP_MAX_MM` = 400 mm** shorter than the baseline. 150–400 mm shorter is still RAISED. It's a new enum value, not a new field: older apps read it as UNKNOWN (no alert), so the packet stays v1.
  - The app says **"Obstacle, center, very close"** (P0, interrupts). It's left to the forward sensor's own alert if that already sees something within 1 m in the center, and when spoken it also puts the forward center zone on cooldown.
- **Ground classification uses the median of the last 3 readings**, not the mean (the mean is still sent as `groundAvgMm`). When an obstacle cuts in, the mean passes through the step-up band for a sample or two; the median jumps straight to it.
- *Tuning:* `STEP_UP_MAX_MM` depends on the mount angle. Check with a box and a real step indoors.
- **Sunlight (tested outdoors, 13:00).** Both ToF sensors lose anything beyond ~0.5–1 m: the downward sensor read 0/25 valid (status 2 signal fail, 1 sigma fail) with ambient ≈ 10,500–17,700 kcps; the forward sensor saw nothing. A hand close by still measured. A 100 ms downward timing budget only raised valid readings from 8% to 15%, so it stays at **33 ms** (faster indoors).
  - Out of scope for v1 (plan §2: indoor demo). Outdoor use needs hardware (sunshades, or sensors rated for sunlight).
  - The debug log now prints the downward range status, signal and ambient rate, so this shows up immediately.
- **Loose wiring found while wearing the unit:** the MPU6050 stopped responding ("MPU reading failed", then "MPU wake-up failed") and the I2C bus was held low. Re-seating the wires fixed it. Wearable use needs soldered or latched connections.
- **Calibration rejects are working as designed:** NOT_STILL while the MPU was down (it can't confirm standing still), NO_GROUND / OUT_OF_RANGE with the beam blocked or in sunlight.

## Tilt-compensated ground, say-once alerts, MPU reconnect (2026-12-03, at the user's request)

- **Problem:** the raw downward distance changes by ~40 mm per degree of lean, so normal body sway crossed the ±150 mm baseline band and gave false "Step up / Step down ahead".
- **Two-step calibration.** Tap **Calibrate ground**: stand straight and still (command `0x01`, saves the baseline and the lean δ1), then "Now lean slightly forward, and hold still" (command `0x03`, lean 4–20°).
  - From the two (distance, lean) pairs the firmware solves the beam's mount angle α = atan2(d2·sinδ2 − d1·sinδ1, d1·cosδ1 − d2·cosδ2) and the sensor height H = d1·sin(α+δ1). Accepted only for α 15–85° and H 500–2200 mm, otherwise `CMD_FAIL_LEAN` (7) and the standing baseline alone is kept.
  - Saved in NVS (`galpha`, `gheight`, `gtilt`). First hardware fit: α = 38.3°, H = 1187 mm.
- **Classification with the model:** surface height z = H − d·sin(α+δ), δ = the signed forward lean from the MPU6050 (rotation about STANDING × FORWARD). |z| ≤ 100 mm NORMAL, 100–250 mm RAISED, > 250 mm OBSTACLE, < −100 mm DROP. Without a lean fit (or with the MPU missing) it falls back to the baseline ± 150 mm / 400 mm rule above.
  - Verified: on flat floor the raw reading moved 1631 → ~1800 mm while leaning, and z stayed 0–37 mm (NORMAL), where the old rule would have said "Step down".
  - Limit: a slow lean of a few degrees and a ~15 cm step can still look alike for a moment; the 100 mm band is the compromise.
- **Say once (app).** A ground hazard is spoken once and repeated only every `GROUND_REPEAT_MS` = 10 s while it lasts. Once it has been gone for `GROUND_REARM_MS` = 1 s (measured from when it was last seen) it is re-armed, so the next one is spoken straight away.
- **Camera startup grace 3 s → 6 s.** Loading the model (2.3 s) happens before the first frame, which arrived ~3.4 s after "Navigation started", so every start said a false "Camera stopped".
- **MPU6050 auto-reconnect** (instead of skipping its init). While missing, the firmware retries the init every `MPU_RETRY_MS` = 1 s; after `MPU_MAX_READ_FAILS` = 10 failed reads in a row (0.5 s) it drops the MPU and starts retrying. No restart needed after a loose wire is re-seated. Body posture and the lean fit read INVALID / fall back while it is down.

### Not verified yet (needs hardware)
- Nothing above has run on the ESP32 or the S20 FE yet. The firmware compiles; the app builds, passes lint (0 errors) and 100 JVM unit tests. Camera, GPU, TTS and AudioTrack behaviour are untested.
- The firmware packer (`packet.h`) and the app parser (`SensorPacket.kt`) are both written against the §6.3 table; the app test uses a hand-built byte array. There's no host C compiler here to cross-test them, so the first real packet on the status screen is the end-to-end check.

## Downward sensor: rejected readings, beam width (2026-12-04, at the user's request)
- **Rejected readings no longer reset the ground filter.** `Adafruit_VL53L1X::distance()` already returns −1 for any range status other than 0 (noisy, weak signal, out of bounds, wraparound), so bad readings were never used. But each one cleared the 3-sample filter: ground went "not enough samples" for ~100 ms and a drop being detected was lost. Now a rejected reading is just skipped. The ground reads INVALID only after `DOWNWARD_STALE_MS` (200 ms) without a good reading, and the filter restarts after such a gap.
- **Beam width (ROI) kept at the full 16×16 SPADs (~27°).** A narrower beam would sharpen step edges, but it collects less light. Measured worn, standing, same floor: 8×8 ~760 kcps, **100 % rejected** (signal fail); 12×12 ~1780 kcps, 0 % rejected; 16×16 ~2890 kcps, 0 % rejected. 12×12 gains ~25 % in footprint for ~40 % less signal, with dark floors untested. Since missing floor readings are silent, margin wins. `DOWNWARD_ROI_SPADS` can be set to 12 if the walking test shows drops detected late (then recalibrate).

## Object names button (2026-12-04, at the user's request)
- **"Object names: OFF / ON" button** on the main screen. **OFF (default at every app start):** only the sensors speak and beep (tones, obstacles, "Blocked ahead", ground). **ON:** the camera's object names are spoken as before ("Person, center, 1 meter").
- YOLO keeps running while OFF (debug overlay, camera watchdog); only its speech is off. While OFF a camera object no longer hides the sensor's "Obstacle" alert for its zone, so nothing goes unsaid. Pressing the button says "Object names on" / "Object names off. Sensor only."
- Not saved between app starts, so it always starts sensor-only.

## Stairs-up detection from the forward sensor rows (2026-12-05, at the user's request)
- **Idea (user's):** stairs going up show in the forward 8×8 sensor as distances that grow row by row; the downward beam sees them late and can't tell stairs from a box.
- **Firmware:** new notify characteristic `8f1c0004` (`packForwardProfile`, packet.h): after each forward frame, the nearest valid zone of the center columns (view 3–4) for all 8 rows, top first, plus the signed lean ×10 and an MPU-valid flag. 20 bytes, ~15 Hz. The main 20-byte packet is unchanged; older apps ignore the new characteristic.
- **App (`stairs/StairDetector`):** each row's distance + row angle (45° / 8 rows) + lean gives a point (distance ahead, height). Rows above +9° are left out (ceiling). From the lowest valid row upward until a gap, fit a straight line: **stairs up** if it rises 20–50°, the points span ≥ 300 mm ahead, ≥ 3 rows, RMS ≤ 120 mm, in 3 frames in a row. Flat floor stays level however you lean, a wall/person has no depth span, furniture is a jump.
  - Simulated (ray-traced 170/280 mm steps, sensor 1.3 m): stairs 0.3–2 m ahead, lean −5…+8° → slope 31–33°, RMS 26–51 mm. Flat floor leaning 15° → 0°. Wall, low wall, drop, 8° ramp → not stairs.
  - Assumes the forward sensor points level (`FORWARD_PITCH_DEG` = 0) and reports radial distances; a few degrees off only tilts the slope by that much. No decision without the MPU (lean).
- **Alert:** "Stairs up ahead", P1, said once like a ground hazard (again every 10 s while it lasts, re-armed after 1 s gone); covers the center "Obstacle".
- **Button "Stairs detection: OFF / ON"**, OFF at every app start; OFF = the detector doesn't run. Debug view shows `Stairs: UP/no · slope · rows`.

### Not verified yet (needs hardware)
- The firmware compiles but hasn't run; the app's button was checked on the phone (no sensor). Nothing has been tried on real stairs: the 20–50° window and the radial-distance assumption need checking there.

## Ground calibration: sensor-only fallback when the MPU can't be used (2026-12-08, at the user's request)
- **Why:** the MPU6050 on the worn unit is unstable (drops out, all-zero data), and the stand step refused to run without it, so the ground baseline couldn't be set at all.
- **Regular method first (unchanged):** "Calibrate ground" still runs the MPU-checked stand step (MPU valid, posture STANDING, not walking), then the lean step for tilt compensation.
- **Fallback:** if the regular stand step isn't possible when the command arrives (MPU invalid, posture not STANDING, or walking reported), or stops being possible during the 2 s, the unit switches to a sensor-only stand step instead of failing. Stillness is then judged by the downward readings alone (the 2 s average must stay within 150 mm, `CALIBRATION_MAX_SPREAD_MM`, else "readings unsteady"). Only the baseline is saved. If an earlier regular calibration exists, its standing lean is kept (the wearer is assumed to stand as then) and its tilt model gets the new height. The serial log says why the fallback was used.
- **Reply:** new status `CMD_OK_FALLBACK` (8). The app then skips the lean step (it needs the MPU) and says "Ground calibrated without the tilt sensor". Older apps would read status 8 as unsupported, so firmware and app go together.
- **Trade-off:** without the MPU there is no tilt compensation: each ~1° of lean moves the downward reading by ~40 mm, so leaning can still look like a step or drop. Upright posture isn't checked in the fallback, so stand straight.

### Not verified yet (needs hardware)
- Firmware compiles; app unit tests pass. Not run on the unit yet.

## Camera-only distance from floor geometry (2026-12-08, at the user's request)
- **Why:** the forward sensor only covers the middle ~83% of the image (plan §7.5), and gives nothing while the unit is disconnected. Objects there had no distance.
- **How (`fusion/GroundDistance`):** for an object standing on the floor, the bottom edge of its YOLO box is where it touches the floor. Its image row + the vertical FOV give the angle below the camera axis; adding the phone's tilt gives the angle below horizontal, and `distance = camera height / tan(angle)`. Camera height is fixed at 1300 mm (plan §1, `DEFAULT_CAMERA_HEIGHT_MM`; 10% off = 10% distance error). The vertical FOV comes from Camera2 at runtime like the HFOV (default 67.2° in portrait).
- **Tilt (`fusion/PhoneTilt`):** the phone's own gravity sensor (accelerometer + low-pass if there is none), so it doesn't depend on the chest unit's MPU6050. Unknown if the phone is rolled > 20°, tilted > 45°, or the reading is older than 500 ms.
- **The sensor wins:** the camera estimate is used only when no overlapped sensor zone has a distance. Debug overlay shows camera estimates with "~". Speech is the same ("Person, left, 2 meters").
- **No estimate (null) when:** the class doesn't stand on the floor (traffic light, stop sign, umbrella, backpack, and non-announced classes); the box reaches the image bottom (foot cut off); the foot is less than 2° below horizontal; or the result is over 8 m.
- **Effect:** side objects with a camera distance under 2 m now count as path-relevant (`isPathRelevant`), as sensor distances already did.
- **Limits:** wrong for overhanging objects, on slopes and stairs, and if the box bottom isn't the foot (partly hidden objects).

### Not verified yet (needs hardware)
- Unit tests pass (geometry, tilt, fusion); not tried on the phone. To check: debug view, walk up to a person/chair at the image edge and compare "~" distances with a tape measure at 1, 2 and 4 m.
