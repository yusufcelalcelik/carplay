#!/usr/bin/env python3
"""libusb bridge: exposes the 0a12:0001 USB Bluetooth dongle's HCI as H4-framed packets on a local TCP port.

    python3 -I hci_bridge.py [--vid 0a12] [--pid 0001] [--port 8777]

Only the dongle with the given VID:PID is opened; no other Bluetooth device is touched.
Needs pyusb and libusb (brew install libusb; pip install pyusb).

USB transport (Bluetooth core spec, Vol 4 Part B): commands go out as control transfers
(bmRequestType 0x20) on interface 0, events come in on the interrupt endpoint 0x81, ACL data
on bulk endpoints 0x02 (out) and 0x82 (in). H4 types: 1 command, 2 ACL, 4 event.
"""
import argparse, socket, struct, sys, threading, time
import usb.core, usb.util

ap = argparse.ArgumentParser()
ap.add_argument("--vid", default="0a12")
ap.add_argument("--pid", default="0001")
ap.add_argument("--port", type=int, default=8777)
args = ap.parse_args()
VID, PID = int(args.vid, 16), int(args.pid, 16)

dev = usb.core.find(idVendor=VID, idProduct=PID)
if dev is None:
    sys.exit("dongle %04x:%04x not found" % (VID, PID))
try:
    dev.set_configuration()
except usb.core.USBError as e:
    print("set_configuration:", e)
usb.util.claim_interface(dev, 0)
print("claimed %04x:%04x on interface 0" % (VID, PID), flush=True)

lock = threading.Lock()
client = None
stop = False

def send_client(t, data):
    with lock:
        c = client
    if c is None:
        return
    try:
        c.sendall(bytes([t]) + bytes(data))
    except OSError:
        pass

def evt_loop():
    while not stop:
        try:
            d = dev.read(0x81, 260, timeout=300)
        except usb.core.USBTimeoutError:
            continue
        except usb.core.USBError as e:
            if not stop:
                print("event read error:", e, flush=True)
                time.sleep(0.2)
            continue
        send_client(4, d)

def acl_loop():
    while not stop:
        try:
            d = dev.read(0x82, 1100, timeout=300)
        except usb.core.USBTimeoutError:
            continue
        except usb.core.USBError as e:
            if not stop:
                print("acl read error:", e, flush=True)
                time.sleep(0.2)
            continue
        send_client(2, d)

threading.Thread(target=evt_loop, daemon=True).start()
threading.Thread(target=acl_loop, daemon=True).start()

def recvn(c, n):
    b = b""
    while len(b) < n:
        x = c.recv(n - len(b))
        if not x:
            raise EOFError
        b += x
    return b

srv = socket.socket()
srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
srv.bind(("127.0.0.1", args.port))
srv.listen(1)
print("listening on 127.0.0.1:%d" % args.port, flush=True)
try:
    while True:
        c, _ = srv.accept()
        c.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        with lock:
            client = c
        print("harness connected", flush=True)
        try:
            while True:
                t = recvn(c, 1)[0]
                if t == 1:
                    h = recvn(c, 3)
                    pkt = h + recvn(c, h[2])
                    dev.ctrl_transfer(0x20, 0, 0, 0, pkt)
                elif t == 2:
                    h = recvn(c, 4)
                    n = struct.unpack("<H", h[2:4])[0]
                    dev.write(0x02, h + recvn(c, n), timeout=2000)
                else:
                    print("unexpected H4 type", t, flush=True)
        except (EOFError, OSError) as e:
            print("harness disconnected:", e, flush=True)
        finally:
            with lock:
                client = None
            c.close()
except KeyboardInterrupt:
    pass
finally:
    stop = True
    usb.util.release_interface(dev, 0)
    usb.util.dispose_resources(dev)
