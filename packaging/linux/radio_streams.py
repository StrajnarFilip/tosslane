"""Bluetooth framing and discovery parsing. No adapter or D-Bus needed at import."""
import socket
import uuid


def advertised_routes(props, addr, le_supported, classic_uuid):
    for service in props.get("UUIDs", ()):
        try:
            raw = uuid.UUID(str(service)).hex
        except ValueError:
            continue
        if not raw.startswith("544f5353") or raw == classic_uuid.replace("-", ""):
            continue
        ident = raw[:28] + "0000"
        psm = int(raw[-4:], 16)
        if le_supported and 128 <= psm <= 255:
            yield ("le-peer", ident, addr, psm)
            # A private LE address cannot identify a Classic Bluetooth endpoint.
            if str(props.get("AddressType", "random")) == "random":
                continue
        yield ("peer", ident, addr)


def pump(source, sink, packet_size=None):
    try:
        while True:
            # A short receive discards the remainder of a SOCK_SEQPACKET SDU.
            data = source.recv(65535)
            if not data:
                break
            if packet_size:
                for offset in range(0, len(data), packet_size):
                    packet = data[offset:offset+packet_size]
                    if sink.send(packet) != len(packet):
                        raise OSError("Incomplete Bluetooth packet")
            else:
                sink.sendall(data)
    except OSError:
        pass
    finally:
        try:
            sink.shutdown(socket.SHUT_WR)
        except OSError:
            pass
