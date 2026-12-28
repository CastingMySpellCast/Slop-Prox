#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Gives a JVM test the abstract-namespace socket the client opens as socket:NAME.

    python3 native/test/abstract_relay.py NAME PORT

Every connection to NAME is passed on to 127.0.0.1:PORT, where the test listens.
Closing stdin stops listening, which "closed" confirms;
connections already made carry on until they end.
"""

import select
import socket
import sys
import threading


def pump(source, target):
    try:
        while data := source.recv(65536):
            target.sendall(data)
    except OSError:
        pass
    for sock in (source, target):
        try:
            sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass


def main():
    name, port = sys.argv[1], int(sys.argv[2])
    server = socket.socket(socket.AF_UNIX)
    server.bind("\0" + name)
    server.listen(4)
    pumps = []
    print("listening", flush=True)
    while True:
        ready, _, _ = select.select([server, sys.stdin], [], [])
        if sys.stdin in ready:
            break
        client, _ = server.accept()
        upstream = socket.create_connection(("127.0.0.1", port))
        for pair in ((client, upstream), (upstream, client)):
            thread = threading.Thread(target=pump, args=pair)
            thread.start()
            pumps.append(thread)
    server.close()
    print("closed", flush=True)
    for thread in pumps:
        thread.join()


if __name__ == "__main__":
    main()
