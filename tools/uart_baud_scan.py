#!/usr/bin/env python3
import serial
import time

PORT = "COM65"
CMD = b'{"msg":"auth","seq":1,"password":"0000000000000000"}\n'

for baud in [115200, 230400, 460800, 921600, 9600]:
    try:
        ser = serial.Serial(PORT, baud, timeout=0.3)
        try:
            ser.dtr = True
            ser.rts = False
        except Exception:
            pass
        time.sleep(0.2)
        ser.reset_input_buffer()
        time.sleep(0.3)
        noise = ser.read(ser.in_waiting or 0)
        ser.write(CMD)
        ser.flush()
        time.sleep(1.2)
        out = ser.read(ser.in_waiting or 0)
        print(f"baud={baud} noise={noise[:120]!r} reply={out[:300]!r}")
        ser.close()
    except Exception as e:
        print(f"baud={baud} err={e}")
