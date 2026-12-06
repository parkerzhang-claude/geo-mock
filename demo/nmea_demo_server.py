#!/usr/bin/env python3
"""Minimal NMEA TCP source for Geo Mock (Claude 2026-12-06 +08).

Serves one GGA + one RMC line per second so the app has something to connect to,
plus the two proprietary lines the app uses to pick a point:

    server -> client   $PGEOP,<id>,<name>*CS     one per point, right after connect
    client -> server   SEL <id>\\n                pick a point
    server -> client   $PGEOS,<id>*CS            the point now being streamed

Standard library only. Run it on the machine the phone can reach - a laptop, or an
OpenWrt router that has python3 installed:

    python3 nmea_demo_server.py --host 0.0.0.0 --port 3001

Then in Geo Mock set the server address to that host and the port to 3001.
The feed is plaintext with no authentication: keep it on the LAN or a private
tunnel, never on a public address.
"""
import argparse
import socketserver
import threading
import time
from datetime import datetime, timezone

# Public reference points, all airport landmarks. Default first.
PRESETS = [
    ("changi", "Changi Airport reference point", 1.35921, 103.98933),  # Singapore AIP, AD 2 WSSS
    ("jewel", "Jewel Changi Airport", 1.3602243, 103.9896749),         # OpenStreetMap
    ("t3", "Changi Airport T3", 1.3545752, 103.9854051),               # OpenStreetMap
]
BY_ID = {p[0]: p for p in PRESETS}
DEFAULT_ID = PRESETS[0][0]


def nmea(body: str) -> bytes:
    """`body` without the leading $ or the checksum -> a full line with CRLF."""
    checksum = 0
    for ch in body:
        checksum ^= ord(ch)
    return f"${body}*{checksum:02X}\r\n".encode("ascii")


def dm(value: float, width: int) -> str:
    """Decimal degrees -> NMEA ddmm.mmmmm / dddmm.mmmmm (unsigned)."""
    value = abs(value)
    degrees = int(value)
    minutes = (value - degrees) * 60.0
    return f"{degrees:0{width}d}{minutes:08.5f}"


def fix_lines(lat: float, lon: float) -> list[bytes]:
    now = datetime.now(timezone.utc)
    hms = now.strftime("%H%M%S.00")
    dmy = now.strftime("%d%m%y")
    ns, ew = ("N" if lat >= 0 else "S"), ("E" if lon >= 0 else "W")
    lat_s, lon_s = dm(lat, 2), dm(lon, 3)
    return [
        # quality 1 = GPS fix; altitude left empty, like a source that reports position only
        nmea(f"GPGGA,{hms},{lat_s},{ns},{lon_s},{ew},1,,,,M,,M,,"),
        nmea(f"GPRMC,{hms},A,{lat_s},{ns},{lon_s},{ew},0.00,,{dmy},,,A"),
    ]


class Handler(socketserver.BaseRequestHandler):
    def handle(self):
        print(f"connect {self.client_address[0]}:{self.client_address[1]}", flush=True)
        selected = DEFAULT_ID
        lock = threading.Lock()

        def read_sel():
            """SEL lines from the app; ends when the socket closes."""
            nonlocal selected
            with self.request.makefile("r", encoding="ascii", errors="replace") as f:
                for line in f:
                    parts = line.strip().split()
                    if len(parts) == 2 and parts[0] == "SEL" and parts[1] in BY_ID:
                        with lock:
                            selected = parts[1]
                        print(f"SEL {selected}", flush=True)

        reader = threading.Thread(target=read_sel, daemon=True)
        reader.start()
        try:
            for pid, name, _, _ in PRESETS:
                self.request.sendall(nmea(f"PGEOP,{pid},{name}"))
            announced = None
            while True:
                with lock:
                    current = selected
                if current != announced:
                    self.request.sendall(nmea(f"PGEOS,{current}"))
                    announced = current
                _, _, lat, lon = BY_ID[current]
                for line in fix_lines(lat, lon):
                    self.request.sendall(line)
                time.sleep(1.0)
        except (BrokenPipeError, ConnectionResetError, OSError):
            pass
        finally:
            print(f"disconnect {self.client_address[0]}", flush=True)


class Server(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True


def main():
    ap = argparse.ArgumentParser(description="Minimal NMEA TCP source for Geo Mock.")
    ap.add_argument("--host", default="0.0.0.0", help="bind address (default 0.0.0.0)")
    ap.add_argument("--port", type=int, default=3001, help="bind port (default 3001)")
    args = ap.parse_args()
    with Server((args.host, args.port), Handler) as srv:
        print(f"NMEA demo source on {args.host}:{args.port}, default point {DEFAULT_ID}", flush=True)
        try:
            srv.serve_forever()
        except KeyboardInterrupt:
            print("stopping", flush=True)


if __name__ == "__main__":
    main()
