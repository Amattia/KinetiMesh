#!/usr/bin/env python3
"""
KinetiMesh BLE Motorized Turntable Firmware for Raspberry Pi 3 Model B+
Drives a 28BYJ-48 (5V) stepper motor via ULN2003 on GPIO 17, 27, 22, 23
and exposes the Nordic UART Service (NUS) expected by TurntableBleController.kt.
"""

import math
import time
from bluezero import peripheral
import RPi.GPIO as GPIO

# Nordic UART Service UUIDs (must match TurntableBleController.kt)
NUS_SERVICE_UUID = "6E400001-B5A3-F393-E0A9-E50E24DCCA9E"
NUS_RX_UUID = "6E400002-B5A3-F393-E0A9-E50E24DCCA9E"

# BCM GPIO pins connected to ULN2003 IN1..IN4
IN_PINS = [17, 27, 22, 23]

# 28BYJ-48 half-step sequence (4096 half-steps per full 360-degree shaft revolution)
HALF_STEP_SEQ = [
    [1, 0, 0, 0],
    [1, 1, 0, 0],
    [0, 1, 0, 0],
    [0, 1, 1, 0],
    [0, 0, 1, 0],
    [0, 0, 1, 1],
    [0, 0, 0, 1],
    [1, 0, 0, 1],
]
STEPS_PER_REV = 4096.0  # Multiply by gear ratio if using external 3D-printed reduction


def setup_gpio():
    GPIO.setmode(GPIO.BCM)
    GPIO.setwarnings(False)
    for pin in IN_PINS:
        GPIO.setup(pin, GPIO.OUT)
        GPIO.output(pin, 0)


def release_coils():
    for pin in IN_PINS:
        GPIO.output(pin, 0)


def rotate_degrees(degrees: int):
    total_steps = int(round((degrees / 360.0) * STEPS_PER_REV))
    time.sleep(0.12)  # brief settle before moving
    for step in range(total_steps):
        pattern = HALF_STEP_SEQ[step % 8]
        for pin, val in zip(IN_PINS, pattern):
            GPIO.output(pin, val)
        time.sleep(0.0018)
    release_coils()


def on_rx_write(value, options):
    try:
        cmd = bytes(value).decode("utf-8", errors="ignore").strip()
        if cmd.startswith("STEP "):
            deg = int(cmd[5:].strip())
            if 0 < deg <= 360:
                print(f"[KinetiMesh] Rotating {deg} deg...")
                rotate_degrees(deg)
    except Exception as exc:
        print(f"[KinetiMesh] Command error: {exc}")


def main():
    setup_gpio()
    print("[KinetiMesh] Starting BLE Turntable on Raspberry Pi 3 B+...")
    ble_turntable = peripheral.Peripheral(
        adapter_address=None,
        local_name="KinetiMesh-Turntable"
    )
    ble_turntable.add_service(srv_id=1, uuid=NUS_SERVICE_UUID, primary=True)
    ble_turntable.add_characteristic(
        srv_id=1,
        chr_id=1,
        uuid=NUS_RX_UUID,
        value=[],
        notifying=False,
        flags=["write", "write-without-response"],
        write_callback=on_rx_write,
    )
    try:
        ble_turntable.publish()
    except KeyboardInterrupt:
        pass
    finally:
        release_coils()
        GPIO.cleanup()


if __name__ == "__main__":
    main()
