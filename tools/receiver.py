#!/usr/bin/env python3
"""PC-side receiver for sensor-forward TCP/UDP stream.

Examples:
    python tools/receiver.py --mode udp --bind 0.0.0.0 --port 9000 --out session.csv
    python tools/receiver.py --mode tcp --bind 0.0.0.0 --port 9000 --out session.csv

The stream is CSV text chunks: the first packet/chunk starts with '#' comment
header lines, followed by one or more rows per accelerometer frame.
"""
import argparse
import socket
import sys
import time


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--mode", choices=["udp", "tcp"], default="udp")
    ap.add_argument("--bind", default="0.0.0.0")
    ap.add_argument("--port", type=int, default=9000)
    ap.add_argument("--out", default="sensor-stream.csv")
    args = ap.parse_args()

    rows = 0
    chunks = 0
    started = time.time()

    with open(args.out, "ab") as out:
        if args.mode == "udp":
            sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            sock.bind((args.bind, args.port))
            print(f"UDP listening on {args.bind}:{args.port} -> {args.out}")
            try:
                while True:
                    data, addr = sock.recvfrom(65535)
                    out.write(data)
                    out.flush()
                    chunks += 1
                    rows += data.count(b"\n")
                    if chunks == 1 or chunks % 50 == 0:
                        print(f"chunks={chunks} lines={rows} last_from={addr[0]}:{addr[1]} "
                              f"elapsed={time.time() - started:.1f}s", flush=True)
            except KeyboardInterrupt:
                pass
            finally:
                sock.close()
        else:
            srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            srv.bind((args.bind, args.port))
            srv.listen(4)
            print(f"TCP listening on {args.bind}:{args.port} -> {args.out}")
            try:
                while True:
                    conn, addr = srv.accept()
                    print(f"client connected: {addr[0]}:{addr[1]}", flush=True)
                    conn.settimeout(2.0)
                    try:
                        while True:
                            try:
                                data = conn.recv(65535)
                            except socket.timeout:
                                continue
                            if not data:
                                break
                            out.write(data)
                            out.flush()
                            chunks += 1
                            rows += data.count(b"\n")
                            if chunks % 50 == 0:
                                print(f"chunks={chunks} lines={rows} client={addr[0]} "
                                      f"elapsed={time.time() - started:.1f}s", flush=True)
                    finally:
                        conn.close()
                        print("client disconnected", flush=True)
            except KeyboardInterrupt:
                pass
            finally:
                srv.close()

    print(f"Saved {chunks} chunks / {rows} lines to {args.out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
