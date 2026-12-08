// =====================================================
// Dhrishti chest sensor unit — ESP32 NodeMCU (38-pin)
//
// VL53L5CX 8x8 (forward) + VL53L1X (downward) + MPU6050 behind a TCA9548A
// mux. Detection logic is from the original navigation sketch (zones, ground
// averaging, bend pause, walking, posture); output is a 20-byte BLE notify
// packet at 20 Hz (see packet.h and DHRISHTI_PLAN.md §6).
//
// Libraries: SparkFun VL53L5CX 1.0.x, Adafruit VL53L1X 3.x,
//            NimBLE-Arduino 2.x (h2zero).
// =====================================================

#include <Wire.h>
#include <SparkFun_VL53L5CX_Library.h>
#include <Adafruit_VL53L1X.h>
#include <NimBLEDevice.h>
#include <Preferences.h>
#include <math.h>

#include "packet.h"

// =====================================================
// DEBUG
// =====================================================

// 1 = print one compact line per packet (bench test). Keep 0 for real use.
#define DEBUG_SERIAL 0
// 1 = print the forward 8x8 grid (wearer's view) once a second, to verify
// FORWARD_MIRROR_X / FORWARD_ROW0_IS_TOP. Keep 0 for real use.
#define DEBUG_GRID 0

#if DEBUG_SERIAL || DEBUG_GRID
#define DBG(...) Serial.printf(__VA_ARGS__)
#else
#define DBG(...) \
  do { \
  } while (0)
#endif

// =====================================================
// PIN / BUS CONFIGURATION
// =====================================================

#define SDA_PIN 21
#define SCL_PIN 22

// 400 kHz: TCA9548A, VL53L5CX, VL53L1X and MPU6050 all support it.
// If the bus is unstable on your wiring, set 100000.
#define I2C_CLOCK_HZ 400000

#define TCA_ADDR 0x70

#define MPU_ADDR 0x68
#define MPU_CHANNEL 0

#define FORWARD_CHANNEL 1
#define DOWNWARD_CHANNEL 2

#define LPN_PIN 16

// =====================================================
// FORWARD SENSOR (VL53L5CX) SETTINGS
// =====================================================

#define FORWARD_RANGING_HZ 15         // max at 8x8
#define FORWARD_MAX_MM 4000
// I2C chunk size for the VL53L5CX library. 32 = library default, verified at
// ~15 Hz in hardware test A1. (128 was never shown to work: during that test the
// sensor was stuck after a crash loop, so 128 is untested, not proven bad.)
#define FORWARD_WIRE_PACKET_SIZE 32
// The zone grid may be mirrored left/right relative to the wearer.
// Verify: hand on the wearer's LEFT must show as LEFT.
#define FORWARD_MIRROR_X 0
// Whether grid row 0 is the TOP of the wearer's view (else it is the bottom).
// Verify with DEBUG_GRID 1: hold a hand low in front of the sensor.
#define FORWARD_ROW0_IS_TOP 1
// Skip this many bottom rows (they see the floor). Tunable 0..3.
#define FORWARD_IGNORE_BOTTOM_ROWS 1
// A forward reading older than this marks fwdValid = 0.
#define FORWARD_STALE_MS 300

// Obstacle bands (kept from the original sketch; used for debug output only,
// the app does its own banding).
#define NEAR_MM 600
#define MEDIUM_MM 1200

// =====================================================
// DOWNWARD SENSOR (VL53L1X) / GROUND DETECTION SETTINGS
// =====================================================

#define DOWNWARD_TIMING_BUDGET_MS 33
#define DOWNWARD_INTERMEASUREMENT_MS 36  // must be >= timing budget
#define DOWNWARD_STALE_MS 200
// Receiving area in SPADs per side (4-16). The default 16x16 is a ~27 deg cone: on
// the slanted floor it covers an oval about half a metre long, so near a step edge
// it blends the floor before and after the edge and the drop shows up late and
// smeared. A smaller area gives a sharper edge but less signal back. Measured worn
// (2026-12-04): 8x8 -> ~760 kcps, every reading rejected (signal fail); 12x12 ->
// ~1780 kcps, 0 rejected; 16x16 -> ~2890 kcps, 0 rejected. Kept at 16 for margin on
// dark floors; try 12 if drops are detected late. Changing this changes the
// measured floor distance: redo the 2-step ground calibration.
#define DOWNWARD_ROI_SPADS 16

// Default baseline (flat floor distance when worn). The app's "Calibrate ground"
// replaces it with a measured value, saved in flash (plan §6.4).
#define GROUND_BASELINE 1600
#define GROUND_TOLERANCE 150
// A step up of height h shortens the downward reading by at most h / sin(beam angle):
// ~180-350 mm for steps and kerbs up to ~25 cm. A reading shorter than the baseline
// by more than this is not a step but something low right in front (a box, a bag,
// a low wall) that the forward sensor looks over -> GROUND_OBSTACLE. Tunable.
#define STEP_UP_MAX_MM 400

// Tilt-compensated ground (after the 2-step calibration). Every 1 deg of forward/back
// lean moves the downward reading by ~40 mm, so a fixed distance tolerance can't tell
// sway from a step. With the learned mount angle (alpha) and sensor height (H), each
// reading d at lean delta gives the HEIGHT of the surface the beam hits:
//   z = H - d * sin(alpha + delta)      (0 = floor, + = raised, - = drop)
// and the limits are real heights:
#define GROUND_STEP_HEIGHT_MM 100      // |z| above this: step up / step down
#define GROUND_OBSTACLE_HEIGHT_MM 250  // higher than any step: low obstacle
// Lean step limits and plausibility of the fitted model.
#define LEAN_CAL_MIN_DEG 4.0f
#define LEAN_CAL_MAX_DEG 20.0f
#define LEAN_CAL_MAX_SPREAD_MM 250     // holding a lean sways more than standing
#define MOUNT_ANGLE_MIN_DEG 15.0f
#define MOUNT_ANGLE_MAX_DEG 85.0f
#define SENSOR_HEIGHT_MIN_MM 500.0f
#define SENSOR_HEIGHT_MAX_MM 2200.0f

// Ground calibration: average the downward sensor for CALIBRATION_MS while the
// wearer stands still; reject too few, too spread or implausible readings.
#define CALIBRATION_MS 2000
#define CALIBRATION_MIN_SAMPLES 20      // ~28 Hz -> ~55 expected in 2 s
#define CALIBRATION_MAX_SPREAD_MM 150   // max - min of the samples
#define BASELINE_MIN_MM 500
#define BASELINE_MAX_MM 2500

#define AVERAGE_SAMPLES 3

// =====================================================
// BENDING AND STABILITY SETTINGS
// =====================================================

#define MPU_READ_INTERVAL 50
#define MPU_STALE_MS 200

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
// MPU6050 REFERENCE VALUES (from the 50-reading calibration)
// =====================================================

const float STANDING_X = -7940.00;
const float STANDING_Y = -556.71;
const float STANDING_Z = 977.53;

const float FORWARD_X = -6052.47;
const float FORWARD_Y = -790.59;
const float FORWARD_Z = -5704.12;

const float BACKWARD_X = -5240.25;
const float BACKWARD_Y = -301.00;
const float BACKWARD_Z = 5925.38;

#define POSTURE_SIMILARITY_THRESHOLD 0.90

// =====================================================
// BLE SETTINGS
// =====================================================

#define BLE_DEVICE_NAME "Dhrishti-ESP32"
#define SERVICE_UUID "8f1c0001-6b3a-4d2e-9a11-3c5e7a9b0000"
#define SENSOR_CHAR_UUID "8f1c0002-6b3a-4d2e-9a11-3c5e7a9b0000"
#define COMMAND_CHAR_UUID "8f1c0003-6b3a-4d2e-9a11-3c5e7a9b0000"
#define PROFILE_CHAR_UUID "8f1c0004-6b3a-4d2e-9a11-3c5e7a9b0000"

#define PACKET_INTERVAL_MS 50  // 20 Hz, sent whether or not data changed

// Connection interval in 1.25 ms units: 6 = 7.5 ms, 12 = 15 ms.
#define CONN_MIN_INTERVAL 6
#define CONN_MAX_INTERVAL 12
#define CONN_LATENCY 0
#define CONN_TIMEOUT 200  // 10 ms units = 2 s

// =====================================================
// SENSOR OBJECTS
// =====================================================

SparkFun_VL53L5CX forwardSensor;
VL53L5CX_ResultsData forwardData;

Adafruit_VL53L1X downwardSensor;

NimBLECharacteristic* sensorCharacteristic = nullptr;
NimBLECharacteristic* commandCharacteristic = nullptr;
NimBLECharacteristic* profileCharacteristic = nullptr;
volatile bool bleConnected = false;
// Command byte written by the app; set on the BLE task, handled in loop().
volatile int pendingCommand = -1;

// =====================================================
// GROUND BASELINE / CALIBRATION STATE
// =====================================================

Preferences prefs;
uint16_t groundBaselineMm = GROUND_BASELINE;

bool calibrating = false;
unsigned long calibrationStart = 0;
uint32_t calibrationSum = 0;
uint16_t calibrationCount = 0;
uint16_t calibrationMin = 0xFFFF;
uint16_t calibrationMax = 0;
uint8_t calibrationCommand = 0;  // CMD_CALIBRATE_GROUND or CMD_CALIBRATE_LEAN
float calibrationLeanSum = 0;
uint16_t calibrationLeanCount = 0;  // samples taken while the MPU was valid
bool calibrationFallback = false;   // stand step running sensor-only (see switchToFallbackCalibration)

// Tilt model (from the 2-step calibration, saved in flash).
bool haveStandLean = false;   // stand step done: standLeanDeg is the lean at the baseline
float standLeanDeg = 0;
bool tiltModelValid = false;  // lean step done: mount angle + height known
float mountAngleDeg = 0;      // downward beam angle below horizontal at zero lean
float sensorHeightMm = 0;     // downward sensor height above the floor

// =====================================================
// SENSOR STATUS / LATEST VALUES (what goes into the packet)
// =====================================================

bool mpuReady = false;
bool forwardReady = false;
bool downwardReady = false;

unsigned long lastMPURead = 0;
unsigned long lastMPUSuccess = 0;

uint16_t zoneLeftMm = 0;
uint16_t zoneCenterMm = 0;
uint16_t zoneRightMm = 0;
unsigned long lastForwardFrame = 0;
bool haveForwardFrame = false;

uint16_t groundRawMm = 0;
uint16_t groundAvgMm = 0;
GroundStatus groundClass = GROUND_NOT_ENOUGH_SAMPLES;
unsigned long lastDownwardValid = 0;
bool haveDownwardValid = false;

Posture currentPosture = POSTURE_UNKNOWN;
float currentAngle = 0;
// Signed forward(+)/backward(-) lean from the STANDING reference, in degrees.
float currentLeanDeg = 0;

unsigned long lastPacketSent = 0;
uint8_t packetSeq = 0;

#if DEBUG_SERIAL
uint16_t forwardFramesThisSecond = 0;
uint16_t forwardHz = 0;
unsigned long forwardHzWindowStart = 0;
// Forward-sensor diagnostics: how often data-ready was seen, how many reads
// failed, and the library's last error (code:value, see SF_VL53L5CX_ERROR_TYPE).
uint32_t forwardReadyCount = 0;
uint32_t forwardReadFails = 0;
volatile uint8_t forwardLastErrCode = 0;
volatile uint32_t forwardLastErrValue = 0;

void onForwardError(SF_VL53L5CX_ERROR_TYPE code, uint32_t value) {
  forwardLastErrCode = (uint8_t)code;
  forwardLastErrValue = value;
}

// Latest raw MPU6050 values, for the readable debug line only.
int16_t dbgAx = 0, dbgAy = 0, dbgAz = 0;
float dbgGyroX = 0, dbgGyroY = 0, dbgGyroZ = 0;

// Downward VL53L1X diagnostics: range status (0 valid, 1 sigma fail = noisy,
// 2 signal fail = too little light back, 4 out of bounds, 7 wraparound) and the
// return-signal / ambient-light rates in kcps (high ambient = sunlight/bright light).
uint8_t dbgDownStatus = 0;
uint16_t dbgDownSignal = 0;
uint16_t dbgDownAmbient = 0;
// Good / rejected downward readings since the last debug line.
uint16_t dbgDownGood = 0;
uint16_t dbgDownRejected = 0;

// Readable line every DEBUG_PRINT_EVERY packets (4 x 50 ms = 5 lines/s).
#define DEBUG_PRINT_EVERY 4
uint8_t debugPacketCount = 0;

const char* groundName(uint8_t s) {
  switch (s) {
    case GROUND_NORMAL: return "NORMAL";
    case GROUND_RAISED: return "RAISED";
    case GROUND_DROP: return "DROP";
    case GROUND_PAUSED: return "PAUSED";
    case GROUND_INVALID: return "INVALID";
    case GROUND_OBSTACLE: return "OBSTACLE";
    default: return "WAIT";  // not enough samples yet
  }
}

const char* postureName(uint8_t p) {
  switch (p) {
    case POSTURE_STANDING: return "STANDING";
    case POSTURE_FORWARD: return "FORWARD";
    case POSTURE_BACKWARD: return "BACKWARD";
    default: return "UNKNOWN";
  }
}
#endif

// =====================================================
// GROUND FILTER
// =====================================================

int groundReadings[AVERAGE_SAMPLES] = { 0 };
// Surface height for each reading (tilt model), same slots as groundReadings.
float groundHeights[AVERAGE_SAMPLES] = { 0 };
int lastGroundHeightMm = 0;  // debug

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
// BLE CALLBACKS
// =====================================================

class ServerCallbacks : public NimBLEServerCallbacks {
  void onConnect(NimBLEServer* server, NimBLEConnInfo& connInfo) override {
    bleConnected = true;
    // Ask for a short connection interval; the phone also requests HIGH priority.
    server->updateConnParams(connInfo.getConnHandle(),
                             CONN_MIN_INTERVAL, CONN_MAX_INTERVAL,
                             CONN_LATENCY, CONN_TIMEOUT);
  }

  void onDisconnect(NimBLEServer* server, NimBLEConnInfo& connInfo, int reason) override {
    bleConnected = server->getConnectedCount() > 0;
    // advertiseOnDisconnect(true) restarts advertising; make sure anyway.
    NimBLEDevice::getAdvertising()->start();
  }
};

class CommandCallbacks : public NimBLECharacteristicCallbacks {
  void onWrite(NimBLECharacteristic* characteristic, NimBLEConnInfo& connInfo) override {
    NimBLEAttValue value = characteristic->getValue();
    if (value.length() >= 1) pendingCommand = value.data()[0];
  }
};

void initializeBLE() {
  NimBLEDevice::init(BLE_DEVICE_NAME);

  NimBLEServer* server = NimBLEDevice::createServer();
  server->setCallbacks(new ServerCallbacks());
  server->advertiseOnDisconnect(true);

  NimBLEService* service = server->createService(SERVICE_UUID);
  sensorCharacteristic = service->createCharacteristic(
    SENSOR_CHAR_UUID,
    NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::NOTIFY);

  // Commands from the app (ground calibration); replies are notified (packet.h).
  commandCharacteristic = service->createCharacteristic(
    COMMAND_CHAR_UUID,
    NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::WRITE | NIMBLE_PROPERTY::WRITE_NR | NIMBLE_PROPERTY::NOTIFY);
  commandCharacteristic->setCallbacks(new CommandCallbacks());
  uint8_t initial[COMMAND_REPLY_SIZE];
  packCommandReply(CMD_REPORT_BASELINE, CMD_OK, groundBaselineMm, initial);
  commandCharacteristic->setValue(initial, COMMAND_REPLY_SIZE);

  // Vertical profile straight ahead, for the app's stairs-up detection (packet.h).
  profileCharacteristic = service->createCharacteristic(
    PROFILE_CHAR_UUID,
    NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::NOTIFY);
  // NimBLE 2.x: the GATT server (and its services) start when advertising starts.

  // A 128-bit UUID plus the name do not fit in 31 bytes: UUID goes in the
  // advertisement (the app scans by it), the name in the scan response.
  NimBLEAdvertisementData advData;
  advData.setFlags(BLE_HS_ADV_F_DISC_GEN | BLE_HS_ADV_F_BREDR_UNSUP);
  advData.setCompleteServices(NimBLEUUID(SERVICE_UUID));

  NimBLEAdvertisementData scanData;
  scanData.setName(BLE_DEVICE_NAME);

  NimBLEAdvertising* advertising = NimBLEDevice::getAdvertising();
  advertising->setAdvertisementData(advData);
  advertising->setScanResponseData(scanData);
  advertising->start();

  Serial.println("BLE advertising as " BLE_DEVICE_NAME);
}

// =====================================================
// I2C BUS RECOVERY
// =====================================================

// If the ESP32 resets in the middle of an I2C read (likely: the VL53L5CX frame
// is read ~15 times a second), the device keeps holding SDA low, waiting for
// clocks, and every transaction after boot fails ("MUX selection failed",
// hardware test A1). Clock SCL until SDA is released, then send a STOP.
// Must run before Wire.begin().
void recoverI2CBus() {
  pinMode(SDA_PIN, INPUT_PULLUP);
  pinMode(SCL_PIN, OUTPUT_OPEN_DRAIN);
  digitalWrite(SCL_PIN, HIGH);
  delayMicroseconds(10);

  int pulses = 0;
  while (digitalRead(SDA_PIN) == LOW && pulses < 18) {
    digitalWrite(SCL_PIN, LOW);
    delayMicroseconds(10);
    digitalWrite(SCL_PIN, HIGH);
    delayMicroseconds(10);
    pulses++;
  }

  // STOP condition: SDA goes low -> high while SCL is high.
  pinMode(SDA_PIN, OUTPUT_OPEN_DRAIN);
  digitalWrite(SDA_PIN, LOW);
  delayMicroseconds(10);
  digitalWrite(SCL_PIN, HIGH);
  delayMicroseconds(10);
  digitalWrite(SDA_PIN, HIGH);
  delayMicroseconds(10);

  pinMode(SDA_PIN, INPUT);
  pinMode(SCL_PIN, INPUT);
  if (pulses > 0) Serial.printf("I2C bus was held low: released after %d clock pulses\n", pulses);
}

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
  groundAvgMm = 0;
  groundClass = GROUND_NOT_ENOUGH_SAMPLES;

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

// verbose = false for the background retries in loop() (no log spam while unplugged).
bool initializeMPU(bool verbose = true) {
  if (verbose) Serial.println("Initializing MPU6050...");

  if (!selectMuxChannel(MPU_CHANNEL)) {
    if (verbose) Serial.println("MPU MUX selection failed!");
    return false;
  }

  delay(verbose ? 20 : 2);

  // Wake-up is required: the MPU6050 powers up asleep and would only return zeros.
  if (!writeMPURegister(0x6B, 0x00)) {
    if (verbose) Serial.println("MPU wake-up failed! (will keep retrying every second)");
    return false;
  }

  delay(verbose ? 100 : 10);

  writeMPURegister(0x1C, 0x08);  // Accelerometer +/- 4G
  writeMPURegister(0x1B, 0x08);  // Gyroscope +/- 500 deg/s
  writeMPURegister(0x1A, 0x04);  // Digital low-pass filter

  if (verbose) Serial.println("MPU6050 initialized!");
  return true;
}

// The MPU is retried while missing, and dropped after repeated read failures (loose
// contact, or a power glitch that reset it to sleep), so it comes back on its own
// instead of staying off until the next restart.
#define MPU_RETRY_MS 1000
#define MPU_MAX_READ_FAILS 10  // 10 x 50 ms = 0.5 s of failed reads
unsigned long lastMPUInitAttempt = 0;
uint8_t mpuReadFails = 0;

void onMPUReadFailed() {
  if (++mpuReadFails >= MPU_MAX_READ_FAILS) {
    mpuReady = false;
    mpuReadFails = 0;
    lastMPUInitAttempt = millis();
    Serial.println("MPU6050 lost (read failures), reconnecting...");
  }
}

void retryMPU() {
  if (mpuReady || millis() - lastMPUInitAttempt < MPU_RETRY_MS) return;
  lastMPUInitAttempt = millis();
  if (initializeMPU(false)) {
    mpuReady = true;
    mpuReadFails = 0;
    accelFilterInitialized = false;  // restart the filters from fresh readings
    magnitudeBaselineInitialized = false;
    Serial.println("MPU6050 connected");
  }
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
// POSTURE SIMILARITY / CLASSIFICATION
// =====================================================

float calculateSimilarity(float ax, float ay, float az,
                          float rx, float ry, float rz) {
  float actualMagnitude = sqrt(ax * ax + ay * ay + az * az);
  float referenceMagnitude = sqrt(rx * rx + ry * ry + rz * rz);

  if (actualMagnitude == 0 || referenceMagnitude == 0) {
    return -1;
  }

  float dotProduct = ax * rx + ay * ry + az * rz;
  return dotProduct / (actualMagnitude * referenceMagnitude);
}

Posture classifyPosture(int16_t ax, int16_t ay, int16_t az) {
  float standingSimilarity = calculateSimilarity(ax, ay, az, STANDING_X, STANDING_Y, STANDING_Z);
  float forwardSimilarity = calculateSimilarity(ax, ay, az, FORWARD_X, FORWARD_Y, FORWARD_Z);
  float backwardSimilarity = calculateSimilarity(ax, ay, az, BACKWARD_X, BACKWARD_Y, BACKWARD_Z);

  float highest = standingSimilarity;
  Posture posture = POSTURE_STANDING;

  if (forwardSimilarity > highest) {
    highest = forwardSimilarity;
    posture = POSTURE_FORWARD;
  }

  if (backwardSimilarity > highest) {
    highest = backwardSimilarity;
    posture = POSTURE_BACKWARD;
  }

  if (highest < POSTURE_SIMILARITY_THRESHOLD) {
    return POSTURE_UNKNOWN;
  }

  return posture;
}

// =====================================================
// SIGNED LEAN (for tilt-compensated ground detection)
// =====================================================

// Forward(+)/backward(-) lean in degrees: the rotation of gravity away from the
// STANDING reference, about the body's left-right axis. That axis comes from the
// calibrated references: it is perpendicular to both STANDING and FORWARD, so
// leaning toward FORWARD is positive. Sideways tilt is ignored (projected out).
float leanAngleDeg(float ax, float ay, float az) {
  static bool init = false;
  static float lx, ly, lz;  // unit left-right axis = STANDING x FORWARD
  static float sx, sy, sz;  // unit STANDING (already perpendicular to that axis)
  if (!init) {
    lx = STANDING_Y * FORWARD_Z - STANDING_Z * FORWARD_Y;
    ly = STANDING_Z * FORWARD_X - STANDING_X * FORWARD_Z;
    lz = STANDING_X * FORWARD_Y - STANDING_Y * FORWARD_X;
    float ln = sqrtf(lx * lx + ly * ly + lz * lz);
    lx /= ln; ly /= ln; lz /= ln;
    float sn = sqrtf(STANDING_X * STANDING_X + STANDING_Y * STANDING_Y + STANDING_Z * STANDING_Z);
    sx = STANDING_X / sn; sy = STANDING_Y / sn; sz = STANDING_Z / sn;
    init = true;
  }
  // Project the measured gravity onto the forward/back plane.
  float d = ax * lx + ay * ly + az * lz;
  float px = ax - d * lx, py = ay - d * ly, pz = az - d * lz;
  // Signed angle from STANDING to it, about the left-right axis.
  float cx = sy * pz - sz * py, cy = sz * px - sx * pz, cz = sx * py - sy * px;
  float sinPart = cx * lx + cy * ly + cz * lz;
  float cosPart = sx * px + sy * py + sz * pz;
  return atan2f(sinPart, cosPart) * RAD_TO_DEG;
}

// =====================================================
// ANGLE CHANGE FROM STANDING
// =====================================================

float calculateAngleFromStanding(float ax, float ay, float az) {
  float actualMagnitude = sqrt(ax * ax + ay * ay + az * az);
  float referenceMagnitude = sqrt(STANDING_X * STANDING_X + STANDING_Y * STANDING_Y + STANDING_Z * STANDING_Z);

  if (actualMagnitude < 1 || referenceMagnitude < 1) {
    return 0;
  }

  float dotProduct = ax * STANDING_X + ay * STANDING_Y + az * STANDING_Z;
  float cosine = dotProduct / (actualMagnitude * referenceMagnitude);
  cosine = constrain(cosine, -1.0, 1.0);

  return acos(cosine) * 180.0 / PI;
}

// =====================================================
// WALKING DETECTION
// =====================================================

bool detectWalking(int16_t ax, int16_t ay, int16_t az) {
  unsigned long currentTime = millis();

  float accelMagnitude = sqrt((float)ax * ax + (float)ay * ay + (float)az * az);

  if (!magnitudeBaselineInitialized) {
    accelMagnitudeBaseline = accelMagnitude;
    magnitudeBaselineInitialized = true;
    walkingWindowStart = currentTime;
    return false;
  }

  // Track slowly changing gravity baseline
  accelMagnitudeBaseline += 0.02 * (accelMagnitude - accelMagnitudeBaseline);

  float accelerationChange = fabs(accelMagnitude - accelMagnitudeBaseline);

  // Rearm pulse detector after acceleration settles
  if (accelerationChange < WALKING_ACCEL_THRESHOLD * 0.5) {
    walkingPulseArmed = true;
  }

  // Detect a new walking pulse
  if (accelerationChange > WALKING_ACCEL_THRESHOLD && walkingPulseArmed && currentTime - lastWalkingPulse >= WALKING_PULSE_INTERVAL) {
    walkingPulseCount++;
    lastWalkingPulse = currentTime;
    walkingPulseArmed = false;
  }

  // Reset pulse counting window
  if (currentTime - walkingWindowStart >= WALKING_WINDOW) {
    walkingPulseCount = 0;
    walkingWindowStart = currentTime;
  }

  walkingDetected = walkingPulseCount >= WALKING_MIN_PULSES && lastWalkingPulse > 0 && currentTime - lastWalkingPulse < WALKING_HOLD_TIME;

  return walkingDetected;
}

// =====================================================
// GROUND PAUSE CONTROL
// =====================================================

void updateGroundPause(float angleChange, float gyroMagnitude,
                       float accelerationChange, bool isWalking) {
  // Any detected movement protects ground detection
  bool activeMovement = gyroMagnitude > ACTIVE_GYRO_THRESHOLD || accelerationChange > ACTIVE_ACCEL_THRESHOLD;

  // Walking or movement has priority
  if (isWalking || activeMovement) {
    if (groundDetectionPaused) {
      DBG("GROUND RESUMED (movement)\n");
      resetGroundFilter();
      groundDetectionPaused = false;
    }
    stableStartTime = 0;
    return;
  }

  // Pause only if stationary and bent
  bool bendingDetected = angleChange > BEND_ANGLE_THRESHOLD;

  if (!groundDetectionPaused && bendingDetected) {
    groundDetectionPaused = true;
    stableStartTime = 0;
    DBG("GROUND PAUSED (bending while stationary)\n");
  }

  // Check return to standing
  if (groundDetectionPaused) {
    bool stablePosture = angleChange < RETURN_ANGLE_THRESHOLD && gyroMagnitude < GYRO_STABLE_THRESHOLD;

    if (stablePosture) {
      if (stableStartTime == 0) {
        stableStartTime = millis();
      }

      if (millis() - stableStartTime >= STABLE_TIME) {
        groundDetectionPaused = false;
        resetGroundFilter();
        stableStartTime = 0;
        DBG("GROUND RESUMED (posture stable)\n");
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
    DBG("MPU channel selection failed\n");
    return;
  }

  Wire.beginTransmission(MPU_ADDR);
  Wire.write(0x3B);

  if (Wire.endTransmission(false) != 0) {
    DBG("MPU register selection failed\n");
    onMPUReadFailed();
    return;
  }

  uint8_t received = Wire.requestFrom(MPU_ADDR, (uint8_t)14, (uint8_t) true);

  if (received != 14) {
    DBG("MPU reading failed\n");
    while (Wire.available()) {
      Wire.read();
    }
    onMPUReadFailed();
    return;
  }
  mpuReadFails = 0;

  int16_t ax = readMPUValue();
  int16_t ay = readMPUValue();
  int16_t az = readMPUValue();

  readMPUValue();  // temperature, unused

  int16_t gx = readMPUValue();
  int16_t gy = readMPUValue();
  int16_t gz = readMPUValue();

#if DEBUG_SERIAL
  dbgAx = ax;
  dbgAy = ay;
  dbgAz = az;
  dbgGyroX = gx / 65.5;
  dbgGyroY = gy / 65.5;
  dbgGyroZ = gz / 65.5;
#endif

  // Filter accelerometer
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

  float angleChange = calculateAngleFromStanding(filteredAX, filteredAY, filteredAZ);
  currentLeanDeg = leanAngleDeg(filteredAX, filteredAY, filteredAZ);

  float gyroX = gx / 65.5;
  float gyroY = gy / 65.5;
  float gyroZ = gz / 65.5;
  float gyroMagnitude = sqrt(gyroX * gyroX + gyroY * gyroY + gyroZ * gyroZ);

  bool isWalking = detectWalking(ax, ay, az);

  float accelMagnitude = sqrt((float)ax * ax + (float)ay * ay + (float)az * az);
  float accelerationChange = 0;
  if (magnitudeBaselineInitialized) {
    accelerationChange = fabs(accelMagnitude - accelMagnitudeBaseline);
  }

  updateGroundPause(angleChange, gyroMagnitude, accelerationChange, isWalking);

  currentAngle = angleChange;
  currentPosture = classifyPosture(ax, ay, az);
  lastMPUSuccess = millis();
}

// =====================================================
// FORWARD VL53L5CX INITIALIZATION
// =====================================================

bool initializeForwardSensor() {
  Serial.println("Initializing Forward VL53L5CX (firmware upload, a few seconds)...");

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

  // Must come AFTER begin(): the library creates its I2C object inside begin(),
  // so calling this earlier dereferences a null pointer (boot crash).
  forwardSensor.setWireMaxPacketSize(FORWARD_WIRE_PACKET_SIZE);

#if DEBUG_SERIAL
  forwardSensor.setErrorCallback(onForwardError);
#endif

  if (!forwardSensor.setResolution(64)) {
    Serial.println("Forward setResolution(64) failed!");
    return false;
  }

  // The default ranging frequency is ~1 Hz; 15 Hz is the max at 8x8.
  if (!forwardSensor.setRangingFrequency(FORWARD_RANGING_HZ)) {
    Serial.println("Forward setRangingFrequency failed!");
    return false;
  }

  if (!forwardSensor.startRanging()) {
    Serial.println("Forward ranging failed!");
    return false;
  }

  Serial.println("Forward VL53L5CX ready!");
  return true;
}

// The VL53L5CX stays powered across ESP32 resets (upload, EN, brownout), so it can
// come back in a bad state: READY but never data-ready (hardware test A1).
// Success = a first frame within FORWARD_FIRST_FRAME_MS; otherwise re-init.
#define FORWARD_INIT_ATTEMPTS 3
#define FORWARD_FIRST_FRAME_MS 1000

bool waitForwardFrame(unsigned long timeoutMs) {
  selectMuxChannel(FORWARD_CHANNEL);
  unsigned long start = millis();
  while (millis() - start < timeoutMs) {
    if (forwardSensor.isDataReady()) return true;
    delay(5);
  }
  return false;
}

bool startForwardSensor() {
  for (int attempt = 1; attempt <= FORWARD_INIT_ATTEMPTS; attempt++) {
    // Note: each begin() allocates a new driver object in the library (small,
    // bounded leak: at most FORWARD_INIT_ATTEMPTS - 1 times, at boot only).
    if (initializeForwardSensor() && waitForwardFrame(FORWARD_FIRST_FRAME_MS)) {
      if (attempt > 1) Serial.printf("Forward VL53L5CX recovered on attempt %d\n", attempt);
      return true;
    }
    Serial.printf("Forward VL53L5CX: no frames (attempt %d of %d)\n", attempt, FORWARD_INIT_ATTEMPTS);
  }
  return false;
}


// =====================================================
// FORWARD VL53L5CX READING
// =====================================================

// Tracks the two smallest valid readings in a zone group.
struct TwoSmallest {
  uint16_t a = 0xFFFF;  // smallest
  uint16_t b = 0xFFFF;  // second smallest

  void add(uint16_t v) {
    if (v < a) {
      b = a;
      a = v;
    } else if (v < b) {
      b = v;
    }
  }

  // Robust minimum: second-smallest, so a single noisy pixel can't trigger an
  // alarm; smallest if only one zone is valid; 0 if none.
  uint16_t robustMin() const {
    if (a == 0xFFFF) return 0;
    if (b == 0xFFFF) return a;
    return b;
  }
};

// Row index in the wearer's view: 0 = top, 7 = bottom.
static inline int viewRow(int gridRow) {
#if FORWARD_ROW0_IS_TOP
  return gridRow;
#else
  return 7 - gridRow;
#endif
}

// Column index in the wearer's view: 0 = wearer's left, 7 = wearer's right.
static inline int viewCol(int gridCol) {
#if FORWARD_MIRROR_X
  return 7 - gridCol;
#else
  return gridCol;
#endif
}

static inline bool zoneValid(int index) {
  uint8_t status = forwardData.target_status[index];
  int distance = forwardData.distance_mm[index];
  return (status == 5 || status == 9) && distance > 0 && distance < FORWARD_MAX_MM;
}

#if DEBUG_GRID
unsigned long lastGridPrint = 0;

void printForwardGrid() {
  if (millis() - lastGridPrint < 1000) return;
  lastGridPrint = millis();

  // Rebuild the grid in the wearer's view: [row 0 = top][col 0 = left].
  int view[8][8];
  for (int row = 0; row < 8; row++) {
    for (int col = 0; col < 8; col++) {
      int index = row * 8 + col;
      view[viewRow(row)][viewCol(col)] = zoneValid(index) ? forwardData.distance_mm[index] : -1;
    }
  }

  Serial.println("--- forward grid, wearer's view (top row first, LEFT on the left) ---");
  for (int r = 0; r < 8; r++) {
    for (int c = 0; c < 8; c++) {
      if (view[r][c] < 0) Serial.print("    . ");
      else Serial.printf("%5d ", view[r][c]);
    }
    if (r >= 8 - FORWARD_IGNORE_BOTTOM_ROWS) Serial.print(" (ignored)");
    Serial.println();
  }
}
#endif

// Nearest valid zone of the center columns for each view row (0 = top), all 8 rows,
// with the signed lean, to the app (stairs-up detection). Every forward frame.
void sendForwardProfile() {
  if (!bleConnected || profileCharacteristic == nullptr) return;

  uint16_t rowsMm[8] = { 0 };
  for (int row = 0; row < 8; row++) {
    for (int col = 0; col < 8; col++) {
      int c = viewCol(col);
      if (c < 3 || c > 4) continue;
      int index = row * 8 + col;
      if (!zoneValid(index)) continue;
      uint16_t distance = (uint16_t)forwardData.distance_mm[index];
      uint16_t& slot = rowsMm[viewRow(row)];
      if (slot == 0 || distance < slot) slot = distance;
    }
  }

  uint8_t buffer[PROFILE_SIZE];
  packForwardProfile(mpuIsValid(millis()), currentLeanDeg, rowsMm, buffer);
  profileCharacteristic->setValue(buffer, PROFILE_SIZE);
  profileCharacteristic->notify();
}

void readForwardSensor() {
  if (!selectMuxChannel(FORWARD_CHANNEL)) {
    DBG("Forward channel selection failed\n");
    return;
  }

  if (!forwardSensor.isDataReady()) return;
#if DEBUG_SERIAL
  forwardReadyCount++;
#endif
  if (!forwardSensor.getRangingData(&forwardData)) {
#if DEBUG_SERIAL
    forwardReadFails++;
#endif
    return;
  }

  TwoSmallest left, center, right;

  for (int row = 0; row < 8; row++) {
    // Skip rows that see the floor.
    if (viewRow(row) >= 8 - FORWARD_IGNORE_BOTTOM_ROWS) continue;

    for (int col = 0; col < 8; col++) {
      int index = row * 8 + col;
      if (!zoneValid(index)) continue;

      uint16_t distance = (uint16_t)forwardData.distance_mm[index];
      int c = viewCol(col);

      if (c <= 2) left.add(distance);
      else if (c <= 4) center.add(distance);
      else right.add(distance);
    }
  }

  zoneLeftMm = left.robustMin();
  zoneCenterMm = center.robustMin();
  zoneRightMm = right.robustMin();
  lastForwardFrame = millis();
  haveForwardFrame = true;

  sendForwardProfile();

#if DEBUG_SERIAL
  forwardFramesThisSecond++;
#endif
#if DEBUG_GRID
  printForwardGrid();
#endif
}

// =====================================================
// DOWNWARD VL53L1X INITIALIZATION
// =====================================================

bool initializeDownwardSensor() {
  Serial.println("Initializing Downward VL53L1X...");

  if (!selectMuxChannel(DOWNWARD_CHANNEL)) {
    Serial.println("Downward MUX selection failed!");
    return false;
  }

  if (!downwardSensor.begin(0x29, &Wire, false)) {
    Serial.println("Downward VL53L1X not detected!");
    return false;
  }

  if (!downwardSensor.setTimingBudget(DOWNWARD_TIMING_BUDGET_MS)) {
    Serial.println("Downward setTimingBudget failed (continuing with default)");
  }

  // The timing budget alone doesn't set the rate: the inter-measurement period
  // does (it must be >= the budget). ~28 Hz with 36 ms.
  if (downwardSensor.VL53L1X_SetInterMeasurementInMs(DOWNWARD_INTERMEASUREMENT_MS) != 0) {
    Serial.println("Downward inter-measurement period failed (continuing with default)");
  }

  if (downwardSensor.VL53L1X_SetROI(DOWNWARD_ROI_SPADS, DOWNWARD_ROI_SPADS) != 0) {
    Serial.println("Downward ROI failed (continuing with the full 16x16)");
  }
  uint16_t roiX = 0, roiY = 0;
  downwardSensor.VL53L1X_GetROI_XY(&roiX, &roiY);
  Serial.printf("Downward ROI %ux%u SPADs\n", roiX, roiY);

  if (!downwardSensor.startRanging()) {
    Serial.println("Downward ranging failed!");
    return false;
  }

  Serial.println("Downward VL53L1X ready!");
  return true;
}

// =====================================================
// GROUND AVERAGE / CLASSIFICATION
// =====================================================

int calculateGroundAverage() {
  if (groundCount == 0) return 0;

  long total = 0;
  for (int i = 0; i < groundCount; i++) {
    total += groundReadings[i];
  }
  return total / groundCount;
}

// Median of the last AVERAGE_SAMPLES (3) readings. Classification uses the median,
// not the mean: when an obstacle cuts in, the mean passes through the "step up" band
// for a sample or two (e.g. 1570,1570,1000 -> 1380), the median jumps straight to it.
float median3(float a, float b, float c) {
  if (a > b) { float t = a; a = b; b = t; }
  if (b > c) { float t = b; b = c; c = t; }
  if (a > b) { float t = a; a = b; b = t; }
  return b;
}

int calculateGroundMedian() {
  return (int)median3(groundReadings[0], groundReadings[1], groundReadings[2]);
}

// Fallback (no tilt model yet, or MPU invalid): compare the distance with the baseline.
GroundStatus classifyGround(int distance) {
  int shorter = (int)groundBaselineMm - distance;  // > 0: floor nearer than normal
  if (shorter > STEP_UP_MAX_MM) return GROUND_OBSTACLE;
  if (shorter > GROUND_TOLERANCE) return GROUND_RAISED;
  if (-shorter > GROUND_TOLERANCE) return GROUND_DROP;
  return GROUND_NORMAL;
}

// Tilt-compensated: height of the surface the beam hits, for a reading at the current lean.
float groundHeightAt(int distance) {
  return sensorHeightMm - distance * sinf((mountAngleDeg + currentLeanDeg) * DEG_TO_RAD);
}

GroundStatus classifyHeight(float heightMm) {
  if (heightMm > GROUND_OBSTACLE_HEIGHT_MM) return GROUND_OBSTACLE;
  if (heightMm > GROUND_STEP_HEIGHT_MM) return GROUND_RAISED;
  if (heightMm < -GROUND_STEP_HEIGHT_MM) return GROUND_DROP;
  return GROUND_NORMAL;
}

// =====================================================
// GROUND BASELINE CALIBRATION (plan §6.4)
// =====================================================

bool mpuIsValid(unsigned long now) {
  return mpuReady && lastMPUSuccess > 0 && now - lastMPUSuccess <= MPU_STALE_MS;
}

// Regular stand step: the MPU confirms standing upright and still.
bool standingStill() {
  return mpuIsValid(millis()) && currentPosture == POSTURE_STANDING && !walkingDetected && !groundDetectionPaused;
}

// Why the regular (MPU) stand step can't run now, for the log; null if it can.
const char* regularCalibrationBlocker() {
  if (!mpuIsValid(millis())) return "MPU invalid";
  if (currentPosture != POSTURE_STANDING) return "MPU posture not STANDING";
  if (walkingDetected) return "MPU reports walking";
  return nullptr;
}

// FALLBACK stand step, used only when the regular one isn't possible (MPU missing,
// dropping out, or unstable enough to say "not standing"): stillness is judged by the
// downward readings alone (the spread check in updateCalibration), only the baseline is
// saved, and detection compares distances with it (classifyGround).
void switchToFallbackCalibration(const char* reason) {
  if (calibrationFallback) return;
  calibrationFallback = true;
  Serial.printf("Regular ground calibration not possible (%s): sensor-only fallback\n", reason ? reason : "?");
}

// Lean step: held still in a slight forward lean (posture may read FORWARD).
bool heldStill() {
  return mpuIsValid(millis()) && !walkingDetected && !groundDetectionPaused;
}

const char* commandStatusName(uint8_t s) {
  switch (s) {
    case CMD_STARTED: return "STARTED";
    case CMD_OK: return "OK";
    case CMD_FAIL_MOVING: return "FAILED (not standing still)";
    case CMD_FAIL_NO_GROUND: return "FAILED (no ground reading)";
    case CMD_FAIL_UNSTABLE: return "FAILED (readings unsteady)";
    case CMD_FAIL_OUT_OF_RANGE: return "FAILED (out of range)";
    case CMD_FAIL_LEAN: return "FAILED (lean not 4-20 deg, or no stand step)";
    case CMD_OK_FALLBACK: return "OK (sensor-only fallback, baseline only)";
    default: return "UNKNOWN COMMAND";
  }
}

void sendCommandReply(uint8_t command, uint8_t status) {
  uint8_t reply[COMMAND_REPLY_SIZE];
  packCommandReply(command, status, groundBaselineMm, reply);
  commandCharacteristic->setValue(reply, COMMAND_REPLY_SIZE);
  if (bleConnected) commandCharacteristic->notify();
  Serial.printf("Command 0x%02X: %s, ground baseline %u mm\n", command, commandStatusName(status), groundBaselineMm);
}

bool tiltModelPlausible(float alpha, float height) {
  return alpha >= MOUNT_ANGLE_MIN_DEG && alpha <= MOUNT_ANGLE_MAX_DEG &&
         height >= SENSOR_HEIGHT_MIN_MM && height <= SENSOR_HEIGHT_MAX_MM;
}

void loadGroundBaseline() {
  prefs.begin("dhrishti", false);
  uint16_t saved = prefs.getUShort("gbase", 0);
  bool valid = saved >= BASELINE_MIN_MM && saved <= BASELINE_MAX_MM;
  groundBaselineMm = valid ? saved : GROUND_BASELINE;
  Serial.printf("Ground baseline: %u mm (%s)\n", groundBaselineMm, valid ? "calibrated" : "default");

  haveStandLean = valid && prefs.isKey("glean1");
  standLeanDeg = haveStandLean ? prefs.getFloat("glean1", 0) : 0;
  mountAngleDeg = prefs.getFloat("galpha", 0);
  sensorHeightMm = prefs.getFloat("gheight", 0);
  tiltModelValid = haveStandLean && prefs.getBool("gtilt", false) && tiltModelPlausible(mountAngleDeg, sensorHeightMm);
  if (tiltModelValid) {
    Serial.printf("Tilt model: mount angle %.1f deg, sensor height %.0f mm (tilt-compensated)\n",
                  mountAngleDeg, sensorHeightMm);
  } else {
    Serial.println("Tilt model: none (do the 2-step ground calibration)");
  }
}

void startCalibration(uint8_t command) {
  calibrating = true;
  calibrationCommand = command;
  calibrationStart = millis();
  calibrationSum = 0;
  calibrationCount = 0;
  calibrationMin = 0xFFFF;
  calibrationMax = 0;
  calibrationLeanSum = 0;
  calibrationLeanCount = 0;
  calibrationFallback = false;
  sendCommandReply(command, CMD_STARTED);
}

void handleCommand() {
  int command = pendingCommand;
  if (command < 0) return;
  pendingCommand = -1;

  switch (command) {
    case CMD_REPORT_BASELINE:
      sendCommandReply(CMD_REPORT_BASELINE, CMD_OK);
      break;

    case CMD_CALIBRATE_GROUND:
      if (calibrating) break;  // already running; its result will follow
      if (!downwardReady) {
        sendCommandReply(CMD_CALIBRATE_GROUND, CMD_FAIL_NO_GROUND);
        break;
      }
      if (groundDetectionPaused) {
        sendCommandReply(CMD_CALIBRATE_GROUND, CMD_FAIL_MOVING);
        break;
      }
      startCalibration(CMD_CALIBRATE_GROUND);
      // Regular (MPU) method if possible, else the sensor-only fallback.
      if (!standingStill()) switchToFallbackCalibration(regularCalibrationBlocker());
      break;

    case CMD_CALIBRATE_LEAN:
      if (calibrating) break;
      if (!downwardReady) {
        sendCommandReply(CMD_CALIBRATE_LEAN, CMD_FAIL_NO_GROUND);
        break;
      }
      if (!haveStandLean) {  // the stand step must come first
        sendCommandReply(CMD_CALIBRATE_LEAN, CMD_FAIL_LEAN);
        break;
      }
      if (!heldStill()) {
        if (!mpuIsValid(millis())) Serial.println("Lean step needs the MPU (invalid now)");
        sendCommandReply(CMD_CALIBRATE_LEAN, CMD_FAIL_MOVING);
        break;
      }
      startCalibration(CMD_CALIBRATE_LEAN);
      break;

    default:
      sendCommandReply((uint8_t)command, CMD_UNKNOWN);
  }
}

void addCalibrationSample(uint16_t distance) {
  calibrationSum += distance;
  calibrationCount++;
  if (mpuIsValid(millis())) {  // a stale lean would corrupt the average
    calibrationLeanSum += currentLeanDeg;
    calibrationLeanCount++;
  }
  if (distance < calibrationMin) calibrationMin = distance;
  if (distance > calibrationMax) calibrationMax = distance;
}

// Saves the stand step (baseline + standing lean); the caller sends the reply.
void saveStandCalibration(uint16_t mean, float lean) {
  groundBaselineMm = mean;
  standLeanDeg = lean;
  haveStandLean = true;
  prefs.putUShort("gbase", groundBaselineMm);
  prefs.putFloat("glean1", standLeanDeg);
  Serial.printf("Stand step: %u samples, %u..%u mm, mean %u mm at lean %.1f deg\n",
                calibrationCount, calibrationMin, calibrationMax, mean, lean);

  // The mount angle doesn't change when re-calibrating: update only the height.
  if (tiltModelValid) {
    float height = mean * sinf((mountAngleDeg + lean) * DEG_TO_RAD);
    if (tiltModelPlausible(mountAngleDeg, height)) {
      sensorHeightMm = height;
      prefs.putFloat("gheight", sensorHeightMm);
      Serial.printf("Tilt model: height updated to %.0f mm\n", sensorHeightMm);
    } else {
      tiltModelValid = false;
      prefs.putBool("gtilt", false);
      Serial.println("Tilt model: no longer plausible, cleared (redo the lean step)");
    }
  }
}

// Fallback stand step (no trustworthy lean): save the baseline. An earlier regular
// calibration keeps its standing lean, assuming the wearer stands as then, so its tilt
// model gets the new height; otherwise no stand lean is recorded and the lean step
// stays unavailable until a regular stand step succeeds.
void finishFallbackStandCalibration(uint16_t mean) {
  if (haveStandLean) {
    saveStandCalibration(mean, standLeanDeg);
  } else {
    groundBaselineMm = mean;
    prefs.putUShort("gbase", groundBaselineMm);
    Serial.printf("Stand step (fallback): %u samples, %u..%u mm, mean %u mm (no lean)\n",
                  calibrationCount, calibrationMin, calibrationMax, mean);
  }
  sendCommandReply(CMD_CALIBRATE_GROUND, CMD_OK_FALLBACK);
}

void finishLeanCalibration(uint16_t mean, float lean) {
  // Flat floor: d = H / sin(alpha + delta). Two points (stand, lean) give alpha and H.
  float d1 = groundBaselineMm, l1 = standLeanDeg * DEG_TO_RAD;
  float d2 = mean, l2 = lean * DEG_TO_RAD;
  float leanChange = lean - standLeanDeg;
  Serial.printf("Lean step: %u samples, %u..%u mm, mean %u mm at lean %.1f deg (%.1f deg more than standing)\n",
                calibrationCount, calibrationMin, calibrationMax, mean, lean, leanChange);

  if (leanChange < LEAN_CAL_MIN_DEG || leanChange > LEAN_CAL_MAX_DEG) {
    sendCommandReply(CMD_CALIBRATE_LEAN, CMD_FAIL_LEAN);
    return;
  }
  float alpha = atan2f(d2 * sinf(l2) - d1 * sinf(l1), d1 * cosf(l1) - d2 * cosf(l2)) * RAD_TO_DEG;
  float height = d1 * sinf((alpha + standLeanDeg) * DEG_TO_RAD);
  Serial.printf("Fitted: mount angle %.1f deg, sensor height %.0f mm\n", alpha, height);
  if (!tiltModelPlausible(alpha, height)) {
    sendCommandReply(CMD_CALIBRATE_LEAN, CMD_FAIL_OUT_OF_RANGE);
    return;
  }
  mountAngleDeg = alpha;
  sensorHeightMm = height;
  tiltModelValid = true;
  prefs.putFloat("galpha", mountAngleDeg);
  prefs.putFloat("gheight", sensorHeightMm);
  prefs.putBool("gtilt", true);
  sendCommandReply(CMD_CALIBRATE_LEAN, CMD_OK);
}

void updateCalibration() {
  if (!calibrating) return;

  bool lean = calibrationCommand == CMD_CALIBRATE_LEAN;
  // The stand step falls back to sensor-only if the regular method breaks off partway
  // (MPU dropped out or unstable); the lean step needs the MPU and fails instead.
  if (!lean && !groundDetectionPaused && !calibrationFallback && !standingStill()) {
    switchToFallbackCalibration(regularCalibrationBlocker());
  }
  if (lean ? !heldStill() : groundDetectionPaused) {
    calibrating = false;
    resetGroundFilter();
    sendCommandReply(calibrationCommand, CMD_FAIL_MOVING);
    return;
  }
  if (millis() - calibrationStart < CALIBRATION_MS) return;

  calibrating = false;
  resetGroundFilter();  // re-classify from fresh samples with the new values

  if (calibrationCount < CALIBRATION_MIN_SAMPLES) {
    sendCommandReply(calibrationCommand, CMD_FAIL_NO_GROUND);
    return;
  }
  if (calibrationMax - calibrationMin > (lean ? LEAN_CAL_MAX_SPREAD_MM : CALIBRATION_MAX_SPREAD_MM)) {
    Serial.printf("Calibration spread %u..%u mm\n", calibrationMin, calibrationMax);
    sendCommandReply(calibrationCommand, CMD_FAIL_UNSTABLE);
    return;
  }
  uint16_t mean = (uint16_t)(calibrationSum / calibrationCount);
  if (mean < BASELINE_MIN_MM || mean > BASELINE_MAX_MM) {
    Serial.printf("Calibration average %u mm out of range\n", mean);
    sendCommandReply(calibrationCommand, CMD_FAIL_OUT_OF_RANGE);
    return;
  }

  // Regular steps kept the MPU valid throughout (else: failed, or switched to fallback).
  if (!lean && (calibrationFallback || calibrationLeanCount == 0)) {
    finishFallbackStandCalibration(mean);
    return;
  }
  if (calibrationLeanCount == 0) {  // lean step without a single valid lean
    sendCommandReply(calibrationCommand, CMD_FAIL_MOVING);
    return;
  }
  float meanLean = calibrationLeanSum / calibrationLeanCount;
  if (lean) {
    finishLeanCalibration(mean, meanLean);
  } else {
    saveStandCalibration(mean, meanLean);
    sendCommandReply(CMD_CALIBRATE_GROUND, CMD_OK);
  }
}

// =====================================================
// DOWNWARD SENSOR READING
// =====================================================

void readDownwardSensor() {
  if (!selectMuxChannel(DOWNWARD_CHANNEL)) {
    DBG("Downward channel selection failed\n");
    return;
  }

  if (!downwardSensor.dataReady()) return;

#if DEBUG_SERIAL
  downwardSensor.VL53L1X_GetRangeStatus(&dbgDownStatus);
  downwardSensor.VL53L1X_GetSignalRate(&dbgDownSignal);
  downwardSensor.VL53L1X_GetAmbientRate(&dbgDownAmbient);
#endif
  // distance() returns -1 unless the range status is 0 (valid): noisy (1), weak
  // signal (2), out of bounds (4) and wraparound (7) readings never get here.
  int16_t distance = downwardSensor.distance();
  downwardSensor.clearInterrupt();

  // A rejected reading is skipped; the filter keeps its good samples. The ground
  // only becomes INVALID (in sendPacket) after DOWNWARD_STALE_MS without a good one.
  if (distance <= 0 || distance >= 4000) {
#if DEBUG_SERIAL
    dbgDownRejected++;
#endif
    return;
  }
#if DEBUG_SERIAL
  dbgDownGood++;
#endif

  // After a gap with no good reading the old samples are from somewhere else.
  unsigned long now = millis();
  if (haveDownwardValid && now - lastDownwardValid > DOWNWARD_STALE_MS && !groundDetectionPaused) {
    resetGroundFilter();
  }

  // Raw distance is always reported, even when paused.
  groundRawMm = (uint16_t)distance;
  lastDownwardValid = now;
  haveDownwardValid = true;

  if (calibrating) addCalibrationSample((uint16_t)distance);

  // While paused, do not collect or classify.
  if (groundDetectionPaused) return;

  groundReadings[groundIndex] = distance;
  // Height with the lean at this moment (the MPU is read at 20 Hz, this at ~28 Hz).
  groundHeights[groundIndex] = tiltModelValid ? groundHeightAt(distance) : 0;
  lastGroundHeightMm = (int)groundHeights[groundIndex];
  groundIndex = (groundIndex + 1) % AVERAGE_SAMPLES;
  if (groundCount < AVERAGE_SAMPLES) {
    groundCount++;
  }

  groundAvgMm = (uint16_t)calculateGroundAverage();
  if (groundCount < AVERAGE_SAMPLES) {
    groundClass = GROUND_NOT_ENOUGH_SAMPLES;
  } else if (tiltModelValid && mpuIsValid(millis())) {
    groundClass = classifyHeight(median3(groundHeights[0], groundHeights[1], groundHeights[2]));
  } else {
    groundClass = classifyGround(calculateGroundMedian());  // no tilt model / MPU down
  }
}

// =====================================================
// PACKET
// =====================================================

void sendPacket() {
  unsigned long now = millis();

  bool fwdValid = forwardReady && haveForwardFrame && now - lastForwardFrame <= FORWARD_STALE_MS;
  bool downValid = downwardReady && haveDownwardValid && now - lastDownwardValid <= DOWNWARD_STALE_MS;
  bool mpuValid = mpuIsValid(now);
  // During calibration the ground is reported as PAUSED: no step alerts from the old baseline.
  bool groundPaused = groundDetectionPaused || calibrating;

  SensorPacketData d;
  d.seq = packetSeq++;

  d.flags = 0;
  if (fwdValid) d.flags |= FLAG_FWD_VALID;
  if (downValid) d.flags |= FLAG_DOWN_VALID;
  if (mpuValid) d.flags |= FLAG_MPU_VALID;
  if (groundPaused) d.flags |= FLAG_GROUND_PAUSED;
  if (walkingDetected) d.flags |= FLAG_WALKING;

  if (groundPaused) d.groundStatus = GROUND_PAUSED;
  else if (!downValid) d.groundStatus = GROUND_INVALID;
  else d.groundStatus = groundClass;

  d.leftMm = fwdValid ? zoneLeftMm : 0;
  d.centerMm = fwdValid ? zoneCenterMm : 0;
  d.rightMm = fwdValid ? zoneRightMm : 0;

  d.groundRawMm = downValid ? groundRawMm : 0;
  d.groundAvgMm = (downValid && !groundPaused) ? groundAvgMm : 0;

  d.posture = mpuValid ? currentPosture : POSTURE_UNKNOWN;

  unsigned long fwdAge = haveForwardFrame ? (now - lastForwardFrame) / 10 : 255;
  d.fwdAge10ms = fwdAge > 255 ? 255 : (uint8_t)fwdAge;

  d.angleDeg10 = mpuValid ? (int16_t)lroundf(currentAngle * 10.0f) : 0;
  d.espMillis = (uint16_t)(now & 0xFFFF);

  uint8_t buffer[PACKET_SIZE];
  packSensorPacket(d, buffer);

  sensorCharacteristic->setValue(buffer, PACKET_SIZE);
  if (bleConnected) {
    sensorCharacteristic->notify();
  }

#if DEBUG_SERIAL
  if (now - forwardHzWindowStart >= 1000) {
    forwardHz = forwardFramesThisSecond;
    forwardFramesThisSecond = 0;
    forwardHzWindowStart = now;
  }
  // One readable line with every input, 5 times a second. 0 mm / "--" = no valid reading.
  if (++debugPacketCount >= DEBUG_PRINT_EVERY) {
    debugPacketCount = 0;
    Serial.printf("          DOWN status=%u signal=%u ambient=%u kcps good=%u rejected=%u | lean=%5.1f deg surface=%5d mm%s\n",
                  dbgDownStatus, dbgDownSignal, dbgDownAmbient, dbgDownGood, dbgDownRejected,
                  currentLeanDeg, lastGroundHeightMm, tiltModelValid ? "" : " (no tilt model)");
    dbgDownGood = 0;
    dbgDownRejected = 0;
    Serial.printf("[%6.1fs] FWD L=%4u C=%4u R=%4u mm %2uHz %s| DOWN raw=%4u avg=%4u base=%4u %-7s %s%s| "
                  "MPU acc=%6d %6d %6d gyro=%6.1f %6.1f %6.1f dps angle=%5.1f %-8s %s%s%s| BLE %s\n",
                  now / 1000.0f,
                  d.leftMm, d.centerMm, d.rightMm, forwardHz, fwdValid ? "" : "INVALID ",
                  d.groundRawMm, d.groundAvgMm, groundBaselineMm, groundName(d.groundStatus),
                  calibrating ? "CALIBRATING " : "", downValid ? "" : "INVALID ",
                  dbgAx, dbgAy, dbgAz, dbgGyroX, dbgGyroY, dbgGyroZ,
                  currentAngle, postureName(currentPosture),
                  walkingDetected ? "WALKING " : "",
                  groundDetectionPaused ? "BENT " : "",
                  mpuValid ? "" : "INVALID ",
                  bleConnected ? "connected" : "waiting");
    if (forwardReadFails || forwardLastErrCode) {
      Serial.printf("          forward read fails=%lu last error=%u:%lu\n",
                    (unsigned long)forwardReadFails, (unsigned)forwardLastErrCode,
                    (unsigned long)forwardLastErrValue);
    }
  }
#endif
}

// =====================================================
// SETUP
// =====================================================

// Bluetooth starts before the sensors, and this task sends the 20 Hz packet while
// they start (3-15 s with forward-sensor retries). The phone connects at once and
// sees each sensor as invalid until it is ready. sendPacket() only reads globals
// (no I2C), so it is safe next to the sensor init. Stops before loop() takes over.
volatile bool setupDone = false;
volatile bool heartbeatRunning = false;

void setupHeartbeat(void*) {
  while (!setupDone) {
    sendPacket();
    vTaskDelay(pdMS_TO_TICKS(PACKET_INTERVAL_MS));
  }
  heartbeatRunning = false;
  vTaskDelete(nullptr);
}

void setup() {
  Serial.begin(115200);
  delay(500);

  Serial.println();
  Serial.println("==================================");
  Serial.println(" DHRISHTI SENSOR UNIT STARTING    ");
  Serial.println("==================================");

  // Bluetooth first, so the phone can connect while the sensors start.
  loadGroundBaseline();
  initializeBLE();
  heartbeatRunning = true;
  // Priority 2 (setup runs at 1) so packets keep their timing during blocking sensor init.
  xTaskCreatePinnedToCore(setupHeartbeat, "setupHeartbeat", 4096, nullptr, 2, nullptr, 1);

  recoverI2CBus();
  Wire.begin(SDA_PIN, SCL_PIN);
  Wire.setClock(I2C_CLOCK_HZ);
  delay(100);

  forwardReady = startForwardSensor();
  downwardReady = initializeDownwardSensor();
  mpuReady = initializeMPU();

  disableMux();

  Serial.printf("Forward VL53L5CX: %s\n", forwardReady ? "READY" : "FAILED");
  Serial.printf("Downward VL53L1X: %s\n", downwardReady ? "READY" : "FAILED");
  Serial.printf("MPU6050:          %s\n", mpuReady ? "READY" : "FAILED");
  Serial.printf("I2C clock: %d Hz, packet v%d, %d ms interval\n", I2C_CLOCK_HZ, PACKET_VERSION, PACKET_INTERVAL_MS);

  // Hand packet sending over to loop(). A failed sensor stays invalid in the packet.
  setupDone = true;
  while (heartbeatRunning) delay(1);

  lastPacketSent = millis();
  Serial.printf("Dhrishti running (sensors ready %lu ms after power-on).\n", millis());
}

// =====================================================
// MAIN LOOP (non-blocking)
// =====================================================

void loop() {
  // Forward obstacle detection ALWAYS runs
  if (forwardReady) {
    readForwardSensor();
  }

  // Downward sensor keeps collecting; classification pauses only when bending.
  if (downwardReady) {
    readDownwardSensor();
  }

  retryMPU();
  if (mpuReady && millis() - lastMPURead >= MPU_READ_INTERVAL) {
    lastMPURead = millis();
    readMPU6050();
  }

  // Ground calibration commands from the app.
  handleCommand();
  updateCalibration();

  // 20 Hz packet, also a heartbeat.
  unsigned long now = millis();
  if (now - lastPacketSent >= PACKET_INTERVAL_MS) {
    lastPacketSent += PACKET_INTERVAL_MS;
    // If the loop fell behind (e.g. a slow I2C read), don't burst to catch up.
    if (now - lastPacketSent >= PACKET_INTERVAL_MS) {
      lastPacketSent = now;
    }
    sendPacket();
  }
}
