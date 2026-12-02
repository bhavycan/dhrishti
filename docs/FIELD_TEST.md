# Field test checklist (Day 4)

Wear the unit and the phone as in the demo (phone portrait in the chest mount, stereo /
bone-conduction earphones). Turn the **Debug view** on for a sighted helper; capture
`adb logcat -s Dhrishti` for the whole session. Note **pass/fail + what you heard** for each.

## Tone (forward sensor)
- [ ] Hand on the **left** at 2 m, 1.2 m, 0.6 m, 0.3 m → **left ear**, beeps 800 / 350 / 150 ms, continuous under 0.3 m. Higher pitch under 0.6 m.
- [ ] Same in the **center** → both ears. Same on the **right** → right ear.
- [ ] Move the hand quickly from 2 m to 0.5 m → the faster beep starts immediately (no wait for the slow period).
- [ ] Empty corridor, standing still → **no beeps** (if the floor triggers beeps, raise `FORWARD_IGNORE_BOTTOM_ROWS`).
- [ ] While speech plays, the tone is quieter (ducking).

## Speech — obstacles
- [ ] Walk slowly toward a wall → "Obstacle, center, 1.5 meters", then "1 meter", then "very close". **No repeats** while standing still (4 s cooldown, repeats only if still there).
- [ ] Stand in a narrow spot with all sides within 1 m → "Blocked ahead" (not three alerts).
- [ ] A chair in front → "Chair, center, 1 meter" (named), **not** also "Obstacle, center".

## Speech — objects
- [ ] A person walks across the view → **one** announcement, no repetition.
- [ ] A person standing to the side 3 m away → announced ("Person, left"); a chair to the side 3 m away → **not** announced.

## Ground
- [ ] Stand at the top of a step / kerb drop → "Step down ahead" + low double tone.
- [ ] A raised surface ahead → "Step up ahead".
- [ ] Bend down to pick something up → **no** false ground alerts.

## Failures
- [ ] Switch the ESP32 off → "Sensor disconnected" within ~1 s; on again → "Sensor connected".
- [ ] Cover the camera / put the app in the background → "Camera stopped" within ~1 s.
- [ ] Deny camera permission → "Camera permission needed. Using sensor only." Tones and ground alerts still work.

## Endurance
- [ ] Run 30 min → no crash. Note battery % used: ____ and phone temperature (warm/hot): ____.
- [ ] Note the status line: camera fps ____, inference ms ____ (GPU/CPU), packet age ____ ms.

Tuning changes go in `docs/DECISIONS.md` with the reason.
