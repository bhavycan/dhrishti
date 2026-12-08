// Dhrishti sensor packet: the contract between firmware and app (plan §6.3).
// 20 bytes, little-endian. If any field changes, bump PACKET_VERSION and
// update android/.../ble/SensorPacket.kt + its unit test.
#pragma once

#include <stdint.h>
#include <string.h>

#define PACKET_VERSION 1
#define PACKET_SIZE 20

// flags (byte 2)
#define FLAG_FWD_VALID     (1 << 0)
#define FLAG_DOWN_VALID    (1 << 1)
#define FLAG_MPU_VALID     (1 << 2)
#define FLAG_GROUND_PAUSED (1 << 3)
#define FLAG_WALKING       (1 << 4)

enum GroundStatus : uint8_t {
  GROUND_NORMAL = 0,
  GROUND_RAISED = 1,
  GROUND_DROP = 2,
  GROUND_PAUSED = 3,
  GROUND_INVALID = 4,
  GROUND_NOT_ENOUGH_SAMPLES = 5,
  // Downward reading far shorter than any step could make it: something low right
  // in front (that the forward sensor looks over). Added after v1 shipped; older
  // apps read it as unknown (no alert), so PACKET_VERSION stays 1.
  GROUND_OBSTACLE = 6,
};

enum Posture : uint8_t {
  POSTURE_STANDING = 0,
  POSTURE_FORWARD = 1,
  POSTURE_BACKWARD = 2,
  POSTURE_UNKNOWN = 3,
};

struct SensorPacketData {
  uint8_t seq;
  uint8_t flags;
  uint8_t groundStatus;
  uint16_t leftMm;       // 0 = no valid reading
  uint16_t centerMm;     // 0 = no valid reading
  uint16_t rightMm;      // 0 = no valid reading
  uint16_t groundRawMm;  // 0 = invalid
  uint16_t groundAvgMm;  // 0 = n/a
  uint8_t posture;
  uint8_t fwdAge10ms;    // age of forward reading / 10 ms, capped at 255
  int16_t angleDeg10;    // bend angle from standing x10
  uint16_t espMillis;    // millis() & 0xFFFF
};

// ---------------------------------------------------------------------------
// Command characteristic (plan §6.4): WRITE + NOTIFY.
// App -> unit: 1 command byte. Unit -> app: a 4-byte reply
//   [command, status, baselineMm lo, baselineMm hi]   (baselineMm = current baseline)
// Calibration replies STARTED first, then one final status ~2 s later.
// Update android/.../ble/CommandReply.kt + its unit test together with this.
// ---------------------------------------------------------------------------
#define CMD_CALIBRATE_GROUND 0x01  // average the downward sensor for 2 s -> new baseline
#define CMD_REPORT_BASELINE 0x02   // reply with the current baseline (status OK)
// Second calibration step (after 0x01): average while leaning ~10 deg forward; from
// the two (distance, lean) pairs the unit learns its mount angle + height, so ground
// detection is tilt-compensated. Needs a 0x01 calibration first.
#define CMD_CALIBRATE_LEAN 0x03
#define COMMAND_REPLY_SIZE 4

enum CommandStatus : uint8_t {
  CMD_STARTED = 0,
  CMD_OK = 1,
  CMD_FAIL_MOVING = 2,        // not standing still (posture, walking or bent)
  CMD_FAIL_NO_GROUND = 3,     // too few valid downward readings
  CMD_FAIL_UNSTABLE = 4,      // readings spread too much
  CMD_FAIL_OUT_OF_RANGE = 5,  // average outside the plausible baseline range
  CMD_UNKNOWN = 6,            // unknown command byte
  CMD_FAIL_LEAN = 7,          // lean step: lean outside ~4-20 deg, or no stand step yet
  CMD_OK_FALLBACK = 8,        // stand step saved by the sensor-only fallback (regular MPU
                              // method not possible): baseline only, skip the lean step
};

static inline void putU16(uint8_t* b, int off, uint16_t v) {
  b[off] = (uint8_t)(v & 0xFF);
  b[off + 1] = (uint8_t)(v >> 8);
}

static inline void packSensorPacket(const SensorPacketData& d, uint8_t out[PACKET_SIZE]) {
  out[0] = PACKET_VERSION;
  out[1] = d.seq;
  out[2] = d.flags;
  out[3] = d.groundStatus;
  putU16(out, 4, d.leftMm);
  putU16(out, 6, d.centerMm);
  putU16(out, 8, d.rightMm);
  putU16(out, 10, d.groundRawMm);
  putU16(out, 12, d.groundAvgMm);
  out[14] = d.posture;
  out[15] = d.fwdAge10ms;
  putU16(out, 16, (uint16_t)d.angleDeg10);
  putU16(out, 18, d.espMillis);
}

static inline void packCommandReply(uint8_t command, uint8_t status, uint16_t baselineMm,
                                    uint8_t out[COMMAND_REPLY_SIZE]) {
  out[0] = command;
  out[1] = status;
  putU16(out, 2, baselineMm);
}

// ---------------------------------------------------------------------------
// Forward profile characteristic: NOTIFY, after each forward frame (~15 Hz).
// The vertical profile straight ahead, for the app's stairs-up detection:
//   [0] PROFILE_VERSION  [1] flags (bit 0: lean valid)  [2..3] int16 lean x10
//   [4..19] 8 x uint16 distance in mm, view row 0 (top) first; 0 = no valid zone.
// Each row's distance is the nearest valid zone of the center columns (view 3-4),
// all 8 rows (also the floor row the obstacle zones skip). Lean is the signed
// forward(+)/backward(-) lean from STANDING in degrees (MPU6050).
// Update android/.../ble/ForwardProfile.kt + its unit test together with this.
// ---------------------------------------------------------------------------
#define PROFILE_VERSION 1
#define PROFILE_SIZE 20
#define PROFILE_FLAG_LEAN_VALID (1 << 0)

static inline void packForwardProfile(bool leanValid, float leanDeg, const uint16_t rowsMm[8],
                                      uint8_t out[PROFILE_SIZE]) {
  out[0] = PROFILE_VERSION;
  out[1] = leanValid ? PROFILE_FLAG_LEAN_VALID : 0;
  float lean10 = leanDeg * 10.0f;
  if (lean10 > 32767.0f) lean10 = 32767.0f;
  if (lean10 < -32768.0f) lean10 = -32768.0f;
  putU16(out, 2, (uint16_t)(int16_t)lean10);
  for (int r = 0; r < 8; r++) putU16(out, 4 + 2 * r, rowsMm[r]);
}
