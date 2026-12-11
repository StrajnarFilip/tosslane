#!/usr/bin/env python3
"""Exercise the Linux stream adapter with kernel socket pairs, without a radio."""
import socket
import sys
import threading
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "packaging" / "linux"))
from radio_streams import advertised_routes, pump

CLASSIC = "544f5353-4c41-4e45-8001-17435b714002"
ID = "544f53530123456789abcdefabcd0000"
ADDRESS = "01:23:45:67:89:AB"


class RadioTest(unittest.TestCase):
    def routes(self, address_type, le=True):
        props = {"UUIDs": ["junk", CLASSIC, ID[:-4]+"0082"], "AddressType": address_type}
        return list(advertised_routes(props, ADDRESS, le, CLASSIC))

    def test_private_address_has_no_classic_route(self):
        self.assertEqual(self.routes("random"), [("le-peer", ID, ADDRESS, 130)])

    def test_public_address_and_older_runtime(self):
        classic = ("peer", ID, ADDRESS)
        self.assertEqual(self.routes("public"), [("le-peer", ID, ADDRESS, 130), classic])
        self.assertEqual(self.routes("public", False), [classic])

    def test_reassemble_fragmented_stream(self):
        self.forward(socket.SOCK_STREAM, socket.SOCK_SEQPACKET, 71, bytes(range(256))*255)

    def test_no_truncation_of_full_size_packet(self):
        self.forward(socket.SOCK_SEQPACKET, socket.SOCK_STREAM, None, b"Z"*65535)

    def forward(self, source_type, sink_type, mtu, data):
        writer, source = socket.socketpair(type=source_type)
        sink, reader = socket.socketpair(type=sink_type)
        with writer, source, sink, reader:
            for s in (writer, source, sink, reader):
                s.settimeout(4)
            worker = threading.Thread(target=pump, args=(source, sink, mtu), daemon=True)
            worker.start()
            writer.sendall(data)
            writer.shutdown(socket.SHUT_WR)
            out = bytearray()
            while packet := reader.recv(65535):
                if mtu:
                    self.assertLessEqual(len(packet), mtu)
                out.extend(packet)
            worker.join(4)
            self.assertFalse(worker.is_alive())
            self.assertEqual(out, data)


if __name__ == "__main__":
    unittest.main()
