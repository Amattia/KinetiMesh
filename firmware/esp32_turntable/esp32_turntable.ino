/*
 * KinetiMesh BLE Motorized Turntable Firmware (ESP32 + 28BYJ-48 / Step-Dir Driver)
 * Exposes Nordic UART Service (NUS) expected by TurntableBleController.kt:
 *   Service: 6E400001-B5A3-F393-E0A9-E50E24DCCA9E
 *   RX Char: 6E400002-B5A3-F393-E0A9-E50E24DCCA9E
 * Receives commands like "STEP 10\n" and rotates the turntable by the requested degrees.
 */

#include <BLEDevice.h>
#include <BLEServer.h>
#include <BLEUtils.h>

#define SERVICE_UUID "6E400001-B5A3-F393-E0A9-E50E24DCCA9E"
#define RX_CHAR_UUID "6E400002-B5A3-F393-E0A9-E50E24DCCA9E"

// Adjust pins and STEPS_PER_REV for your stepper + gear ratio
const int STEP_PIN = 18;
const int DIR_PIN  = 19;
const float STEPS_PER_REV = 2048.0f * 2.0f; // e.g. 2:1 gear reduction

volatile int pendingDegrees = 0;

class RxCallback : public BLECharacteristicCallbacks {
    void onWrite(BLECharacteristic* pChar) override {
        String val = pChar->getValue().c_str();
        val.trim();
        if (val.startsWith("STEP ")) {
            int deg = val.substring(5).toInt();
            if (deg > 0 && deg <= 360) {
                pendingDegrees += deg;
            }
        }
    }
};

void stepDegrees(int deg) {
    long steps = lroundf((deg / 360.0f) * STEPS_PER_REV);
    digitalWrite(DIR_PIN, HIGH);
    for (long i = 0; i < steps; ++i) {
        digitalWrite(STEP_PIN, HIGH);
        delayMicroseconds(900);
        digitalWrite(STEP_PIN, LOW);
        delayMicroseconds(900);
    }
}

void setup() {
    pinMode(STEP_PIN, OUTPUT);
    pinMode(DIR_PIN, OUTPUT);

    BLEDevice::init("KinetiMesh-Turntable");
    BLEServer* server = BLEDevice::createServer();
    BLEService* service = server->createService(SERVICE_UUID);
    BLECharacteristic* rxChar = service->createCharacteristic(
        RX_CHAR_UUID,
        BLECharacteristic::PROPERTY_WRITE | BLECharacteristic::PROPERTY_WRITE_NR
    );
    rxChar->setCallbacks(new RxCallback());
    service->start();

    BLEAdvertising* adv = BLEDevice::getAdvertising();
    adv->addServiceUUID(SERVICE_UUID);
    adv->start();
}

void loop() {
    if (pendingDegrees > 0) {
        int deg = pendingDegrees;
        pendingDegrees = 0;
        delay(120); // brief settle before moving
        stepDegrees(deg);
    }
    delay(20);
}
