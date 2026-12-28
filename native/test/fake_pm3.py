#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""A simulated Proxmark3 RDV4 for tests, over a local socket or TCP.

    python3 native/test/fake_pm3.py --socket pm3-test            # client: -p socket:pm3-test
    python3 native/test/fake_pm3.py --tcp 18888 --hf mfc1k       # client: -p tcp:127.0.0.1:18888
    python3 native/test/fake_pm3.py --connect 18888              # client: hw connect -p tcp:127.0.0.1:18888 --wait
    python3 native/test/fake_pm3.py --list-cards

--hf and --lf put a simulated card on an antenna.  What is written to a card
stays until the simulator exits.  Every request is logged to stderr.  The
protocol, device and card models are in pm3sim/.
"""

import argparse
import os
import socket
import sys
import threading
import time

# also with python3 -I, which leaves the script's folder off the path
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
sys.dont_write_bytecode = True

import pm3sim  # noqa: E402
from pm3sim import core  # noqa: E402


def listen(args):
    if args.tcp:
        server = socket.socket()
        server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        server.bind(("127.0.0.1", args.tcp))
    else:
        server = socket.socket(socket.AF_UNIX)
        server.bind("\0" + args.socket)
    server.listen(4)
    return server


def call(port, timeout=20):
    """The other way round: the reader calls a client which waits with `--wait`."""
    deadline = time.monotonic() + timeout
    while True:
        try:
            return socket.create_connection(("127.0.0.1", port))
        except ConnectionRefusedError:
            if time.monotonic() > deadline:
                raise
            time.sleep(0.1)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument("--socket", help="abstract namespace unix socket name")
    group.add_argument("--tcp", type=int, help="TCP port on 127.0.0.1")
    group.add_argument("--connect", type=int, help="connect to a client listening on this TCP port")
    group.add_argument("--list-cards", action="store_true")
    parser.add_argument("--hf", help="card on the HF antenna")
    parser.add_argument("--lf", help="card on the LF antenna")
    args = parser.parse_args()
    if args.list_cards:
        print("\n".join(sorted(core.CARDS)))
        return
    cards = {}
    for band in ("hf", "lf"):
        name = getattr(args, band)
        if name:
            if name not in core.CARDS:
                parser.error(f"unknown card {name}, see --list-cards")
            cards[band] = core.CARDS[name]()
            if cards[band].band != band:
                parser.error(f"{name} is not an {band.upper()} card")
    dev = core.Device(**cards)
    if args.connect:
        conn = call(args.connect)
        print("fake pm3: connected", file=sys.stderr, flush=True)
        core.serve(dev, conn)
        return
    server = listen(args)
    print("fake pm3: listening", file=sys.stderr, flush=True)
    lock = threading.Lock()

    def session(conn):
        with lock:  # one client at a time, like the USB port
            core.serve(dev, conn)

    while True:
        conn, _ = server.accept()
        threading.Thread(target=session, args=(conn,), daemon=True).start()


if __name__ == "__main__":
    main()
