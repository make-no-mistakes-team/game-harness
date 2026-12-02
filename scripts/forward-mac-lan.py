#!/usr/bin/env python3
"""Carry a Mac's open Minecraft LAN world into its local Docker backend."""
import argparse
import asyncio
import base64
from pathlib import Path
import re
import socket
import subprocess
import sys

GROUP = ("224.0.2.60", 4445)


def matches_world(packet, port):
    listing = re.fullmatch(rb"\[MOTD\].*?\[/MOTD\]\[AD\]([0-9]{1,5})\[/AD\]", packet, re.DOTALL)
    return listing is not None and listing[1] == str(port).encode()


def is_local(address):
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as probe:
        try:
            probe.bind((address, 0))
            return True
        except OSError:
            return False


async def docker_peer(port):
    # The host has already filtered the sender and port. Only repeat live listings
    # inside this network namespace, where vanilla's own detector listens.
    loop = asyncio.get_running_loop()
    last_listing = float("-inf")

    async def forward(reader, writer):
        remote = None
        pumps = []
        try:
            if loop.time() - last_listing > 5:
                return
            upstream, remote = await asyncio.wait_for(
                asyncio.open_connection("host.docker.internal", port), 5)

            async def copy(source, target):
                while data := await source.read(65536):
                    target.write(data)
                    await target.drain()

            pumps = [asyncio.create_task(copy(reader, remote)),
                     asyncio.create_task(copy(upstream, writer))]
            await asyncio.wait(pumps, return_when=asyncio.FIRST_COMPLETED)
        except (OSError, asyncio.TimeoutError):
            pass
        finally:
            for pump in pumps:
                pump.cancel()
            await asyncio.gather(*pumps, return_exceptions=True)
            if remote:
                remote.close()
            writer.close()

    async with await asyncio.start_server(forward, "127.0.0.1", port):
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as multicast:
            multicast.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_TTL, 0)
            multicast.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_LOOP, 1)
            incoming = asyncio.StreamReader()
            transport, _ = await loop.connect_read_pipe(lambda: asyncio.StreamReaderProtocol(incoming), sys.stdin)
            try:
                while line := await incoming.readline():
                    packet = base64.b64decode(line.rstrip(b"\n"), validate=True)
                    if matches_world(packet, port):
                        last_listing = loop.time()
                        multicast.sendto(packet, GROUP)
            finally:
                transport.close()


def forward_host(container, port):
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP) as listener:
        listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        if hasattr(socket, "SO_REUSEPORT"):
            listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEPORT, 1)
        listener.bind(("", GROUP[1]))
        listener.setsockopt(socket.IPPROTO_IP, socket.IP_ADD_MEMBERSHIP,
                            socket.inet_aton(GROUP[0]) + socket.inet_aton("0.0.0.0"))
        listener.settimeout(1)
        command = ["docker", "exec", "-i", container, "python3", "-u", "-c",
                   Path(__file__).read_text(), "--peer", str(port)]
        with subprocess.Popen(command, stdin=subprocess.PIPE) as peer:
            print(f"Waiting for Minecraft on this computer to announce LAN port {port}.", flush=True)
            seen = False
            try:
                while peer.poll() is None:
                    try:
                        packet, sender = listener.recvfrom(2048)
                    except socket.timeout:
                        continue
                    if not matches_world(packet, port) or not is_local(sender[0]):
                        continue
                    peer.stdin.write(base64.b64encode(packet) + b"\n")
                    peer.stdin.flush()
                    if not seen:
                        print(f"World found. Join LAN port {port} in GameHarness.", flush=True)
                        seen = True
            finally:
                # EOF closes the listener and streams in the container, including on Ctrl-C.
                peer.stdin.close()
            return peer.wait()


if __name__ == "__main__":
    if len(sys.argv) == 3 and sys.argv[1] == "--peer":
        asyncio.run(docker_peer(int(sys.argv[2])))
    else:
        parser = argparse.ArgumentParser(description=__doc__)
        parser.add_argument("container", help="running GameHarness container in local Docker Desktop")
        parser.add_argument("port", type=int, help="port from Minecraft's Open to LAN message")
        args = parser.parse_args()
        if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.-]*", args.container) or not 0 < args.port <= 65535:
            parser.error("enter a local container name and a port from 1 to 65535")
        try:
            sys.exit(forward_host(args.container, args.port))
        except KeyboardInterrupt:
            sys.exit(0)
        except (OSError, ValueError) as error:
            sys.exit(str(error))
