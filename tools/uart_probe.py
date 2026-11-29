#!/usr/bin/env python3
"""Probe KGateway over USB-UART (auth + sample commands)."""
import argparse
import json
import sys
import time

try:
    import serial
except ImportError:
    print("pyserial required: pip install pyserial", file=sys.stderr)
    sys.exit(1)


def read_reply(ser, wait_s=1.5):
    deadline = time.time() + wait_s
    buf = b""
    while time.time() < deadline:
        chunk = ser.read(ser.in_waiting or 1)
        if chunk:
            buf += chunk
            if b"\n" in buf:
                # allow a short settle for more lines
                time.sleep(0.15)
                buf += ser.read(ser.in_waiting or 0)
                break
        else:
            time.sleep(0.05)
    return buf.decode("utf-8", errors="replace").strip()


def send_cmd(ser, obj, wait_s=1.5):
    line = json.dumps(obj, separators=(",", ":"))
    print(">>", line)
    # USB CDC parser requires CRLF (\r\n) as message terminator.
    ser.write((line + "\r\n").encode("utf-8"))
    ser.flush()
    reply = read_reply(ser, wait_s=wait_s)
    print("<<", reply if reply else "(no reply)")
    print("---")
    return reply


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", default="COM65")
    ap.add_argument("--baud", type=int, default=115200)
    ap.add_argument("--password", default="0000000000000000")
    args = ap.parse_args()

    ser = serial.Serial(args.port, args.baud, timeout=0.2)
    time.sleep(0.3)
    ser.reset_input_buffer()

    send_cmd(ser, {"msg": "auth", "seq": 1, "password": args.password})
    send_cmd(ser, {"msg": "getPara", "seq": 2}, wait_s=3.0)
    send_cmd(
        ser,
        {
            "msg": "config",
            "seq": 3,
            "common": {"protocol": "mqtt"},
            "mqtt": {
                "mhost": "api.kkmiot.com",
                "mport": 61613,
                "publish_topic": "kbeacon/mydevice{mac}",
                "client_id": "{mac}",
                "musername": "kkmtest",
                "mpassword": "testpassword",
                "mssl": 0,
            },
        },
        wait_s=2.0,
    )

    ser.close()


if __name__ == "__main__":
    main()
