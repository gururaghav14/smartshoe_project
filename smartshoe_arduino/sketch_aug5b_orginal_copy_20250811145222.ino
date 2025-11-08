#include <Wire.h>
#include <Adafruit_MPU6050.h>
#include <Adafruit_Sensor.h>
#include "BluetoothSerial.h"

#define FSR_PIN 34
#define FALL_LOW 0.70    // Lower bound of fall range (g)
#define FALL_HIGH 0.99   // Upper bound of fall range (g)
#define SDA_PIN 21
#define SCL_PIN 22
#define MPU_ADDR 0x68    // I2C address

Adafruit_MPU6050 mpu;
BluetoothSerial SerialBT;

// Smooth FSR readings
const int fsrSamples = 5;
int fsrReadings[fsrSamples];
int fsrIndex = 0;
long fsrTotal = 0;

// Manual WHO_AM_I check
bool initMPU6500() {
  Wire.beginTransmission(MPU_ADDR);
  Wire.write(0x6B); // PWR_MGMT_1
  Wire.write(0x00); // Wake up
  Wire.endTransmission();
  delay(100);

  Wire.beginTransmission(MPU_ADDR);
  Wire.write(0x75); // WHO_AM_I
  Wire.endTransmission(false);
  Wire.requestFrom(MPU_ADDR, 1, true);
  uint8_t whoami = Wire.read();

  Serial.print("WHO_AM_I register: 0x");
  Serial.println(whoami, HEX);

  return (whoami == 0x68 || whoami == 0x69 || whoami == 0x70);
}

void setup() {
  Serial.begin(115200);
  delay(1000);
  Serial.println("🔁 Booting...");

  // Start I2C
  Wire.begin(SDA_PIN, SCL_PIN);
  Serial.println("✅ I2C Started");

  // Scan I2C devices
  byte error, address;
  bool mpuFound = false;
  for (address = 1; address < 127; address++) {
    Wire.beginTransmission(address);
    error = Wire.endTransmission();
    if (error == 0) {
      Serial.print("✅ I2C device found at 0x");
      Serial.println(address, HEX);
      if (address == MPU_ADDR) mpuFound = true;
    }
  }
  if (!mpuFound) {
    Serial.println("❌ No MPU device found. Check wiring!");
    while (1);
  }

  // Start Bluetooth
  if (!SerialBT.begin("ESP_FallDetected")) {
    Serial.println("❌ Failed to start Bluetooth");
    while (1);
  }
  Serial.println("✅ Bluetooth Started");

  // Initialize MPU manually
  if (!initMPU6500()) {
    Serial.println("❌ MPU chip not found or unsupported.");
    while (1);
  }
  Serial.println("✅ MPU detected and woken up");

  // Try Adafruit init
  if (!mpu.begin(MPU_ADDR, &Wire)) {
    Serial.println("⚠ Warning: MPU init via Adafruit failed, using raw reads.");
  } else {
    mpu.setAccelerometerRange(MPU6050_RANGE_8_G);
    mpu.setGyroRange(MPU6050_RANGE_500_DEG);
    mpu.setFilterBandwidth(MPU6050_BAND_5_HZ);
  }

  // Initialize FSR smoothing
  for (int i = 0; i < fsrSamples; i++) {
    fsrReadings[i] = 0;
  }
}

void loop() {
  sensors_event_t accel, gyro, temp;

  // Get accelerometer data
  if (mpu.begin(MPU_ADDR, &Wire)) { // works if Adafruit lib OK
    mpu.getEvent(&accel, &gyro, &temp);
  } else {
    // Fallback raw read
    Wire.beginTransmission(MPU_ADDR);
    Wire.write(0x3B); // ACCEL_XOUT_H
    Wire.endTransmission(false);
    Wire.requestFrom(MPU_ADDR, 6, true);
    int16_t axRaw = Wire.read() << 8 | Wire.read();
    int16_t ayRaw = Wire.read() << 8 | Wire.read();
    int16_t azRaw = Wire.read() << 8 | Wire.read();
    accel.acceleration.x = axRaw / 16384.0;
    accel.acceleration.y = ayRaw / 16384.0;
    accel.acceleration.z = azRaw / 16384.0;
  }

  float ax = accel.acceleration.x;
  float ay = accel.acceleration.y;
  float az = accel.acceleration.z;
  float accMagnitude = sqrt(ax * ax + ay * ay + az * az);

  // Read FSR with smoothing
  fsrTotal -= fsrReadings[fsrIndex];
  fsrReadings[fsrIndex] = analogRead(FSR_PIN);
  fsrTotal += fsrReadings[fsrIndex];
  fsrIndex = (fsrIndex + 1) % fsrSamples;
  int fsrValue = fsrTotal / fsrSamples;

  Serial.print("📊 Accel: ");
  Serial.print(accMagnitude, 2);
  Serial.print("g | FSR: ");
  Serial.println(fsrValue);

  // Fall detection
  if ((accMagnitude >= FALL_LOW && accMagnitude <= FALL_HIGH) && (fsrValue < 50)) {
    Serial.println("⚠ Fall Detected!");
    SerialBT.println("FALL DETECTED");
    delay(2000); // avoid spam
  } else {
    Serial.println("✅ Normal");
  }

  delay(500);
}
