"""Optional BlueZ adapter. The main process handles authorization and all TLS."""
import secrets
import socket
import struct
import sys
import threading
import uuid

import dbus
import dbus.service
import dbus.mainloop.glib
from gi.repository import GLib
from radio_streams import advertised_routes, pump

TAG, SCAN, CLASSIC = sys.argv[1:]
UUID = '544f5353-4c41-4e45-8001-17435b714002'
BLUEZ = 'org.bluez'
PROFILE = BLUEZ + '.Profile1'
ADV = BLUEZ + '.LEAdvertisement1'
dbus.mainloop.glib.DBusGMainLoop(set_as_default=True)
bus = dbus.SystemBus()
objects = dbus.Interface(bus.get_object(BLUEZ, '/'), 'org.freedesktop.DBus.ObjectManager')
manager = dbus.Interface(bus.get_object(BLUEZ, '/org/bluez'), BLUEZ + '.ProfileManager1')
adapter = next(p for p, info in objects.GetManagedObjects().items() if BLUEZ + '.Adapter1' in info)
radio = bus.get_object(BLUEZ, adapter)
scanner = dbus.Interface(radio, BLUEZ + '.Adapter1')
advertising = dbus.Interface(radio, BLUEZ + '.LEAdvertisingManager1')
loop = GLib.MainLoop()
pending = set()
output = threading.Lock()
le_supported = hasattr(socket, 'BDADDR_LE_PUBLIC') and hasattr(socket, 'BT_SNDMTU')
le_slots = threading.BoundedSemaphore(2)

def emit(*fields):
    with output:
        print(*fields, flush=True)

def bridge(stream, direction, le=False):
    with stream, socket.socket() as listener:
        mtu = None
        if le:
            mtu, = struct.unpack('H', stream.getsockopt(socket.SOL_BLUETOOTH, socket.BT_SNDMTU, 2))
            if not mtu:
                raise OSError("Invalid Bluetooth MTU")
        listener.bind(('127.0.0.1', 0))
        listener.listen(1)
        listener.settimeout(6)
        secret = secrets.token_hex(32)
        emit(direction, listener.getsockname()[1], secret, "le" if le else "classic")
        client, _ = listener.accept()
        with client:
            client.settimeout(6)
            if not secrets.compare_digest(client.recv(64, socket.MSG_WAITALL), secret.encode()):
                return
            client.settimeout(None)
            thread = threading.Thread(target=pump, args=(stream, client), daemon=True)
            thread.start()
            pump(client, stream, mtu)
            thread.join(timeout=5)

class Profile(dbus.service.Object):
    @dbus.service.method(PROFILE, in_signature='oha{sv}', out_signature='')
    def NewConnection(self, device, descriptor, properties):
        stream = socket.socket(fileno=descriptor.take())
        direction = 'outgoing' if str(device) in pending else 'incoming'
        pending.discard(str(device))
        threading.Thread(target=bridge, args=(stream,direction), daemon=True).start()

    @dbus.service.method(PROFILE, in_signature='o', out_signature='')
    def RequestDisconnection(self, device):
        pending.discard(str(device))

    @dbus.service.method(PROFILE)
    def Release(self):
        pass

def le_socket():
    stream = socket.socket(socket.AF_BLUETOOTH, socket.SOCK_SEQPACKET, socket.BTPROTO_L2CAP)
    try:
        stream.bind((socket.BDADDR_ANY, 0, 0, socket.BDADDR_LE_PUBLIC))
        return stream
    except Exception:
        stream.close()
        raise

def le_dial(addr, psm, random):
    try:
        with le_socket() as stream:
            stream.settimeout(10)
            kind = socket.BDADDR_LE_RANDOM if random else socket.BDADDR_LE_PUBLIC
            stream.connect((addr, psm, 0, kind))
            stream.settimeout(None)
            bridge(stream, 'outgoing', True)
    except OSError:
        emit('failed')

def le_incoming(stream):
    try:
        bridge(stream, 'incoming', True)
    except OSError:
        pass
    finally:
        le_slots.release()

def le_listen(server):
    with server:
        while True:
            stream, _ = server.accept()
            if not le_slots.acquire(blocking=False):
                stream.close()
                continue
            threading.Thread(target=le_incoming,args=(stream,),daemon=True).start()

class Advertisement(dbus.service.Object):
    @dbus.service.method('org.freedesktop.DBus.Properties', in_signature='s', out_signature='a{sv}')
    def GetAll(self, interface):
        return {'Type': dbus.String('peripheral'), 'ServiceUUIDs': dbus.Array([str(uuid.UUID(TAG))],signature='s'),
                'Discoverable': dbus.Boolean(True)}

    @dbus.service.method(ADV)
    def Release(self):
        pass

def seen(path, props):
    if not path.startswith(adapter + '/dev_'):
        return
    addr = path.rsplit('dev_',1)[-1].replace('_',':')
    for route in advertised_routes(props, addr, le_supported, UUID):
        emit(*route)

def connect_le(addr, psm):
    try:
        path = adapter + '/dev_' + addr.replace(':','_')
        props = dbus.Interface(bus.get_object(BLUEZ,path),'org.freedesktop.DBus.Properties')
        random = str(props.Get(BLUEZ+'.Device1','AddressType')) == 'random'
        threading.Thread(target=le_dial,args=(addr,psm,random),daemon=True).start()
    except dbus.DBusException:
        emit('failed')
    return False

def connect(addr):
    path = adapter + '/dev_' + addr.replace(':','_')
    pending.add(path)
    def failed(exc):
        pending.discard(path)
        emit('failed')
    dev = dbus.Interface(bus.get_object(BLUEZ,path),BLUEZ + '.Device1')
    dev.ConnectProfile(UUID,reply_handler=lambda: None,error_handler=failed,timeout=12)
    return False

def commands():
    for line in sys.stdin:
        cmd, address = line.strip().split(' ',1)
        if cmd == 'connect':
            GLib.idle_add(connect,address)
        elif cmd == 'le' and le_supported:
            addr, psm = address.split()
            GLib.idle_add(connect_le,addr,int(psm))
        else:
            emit('failed')
    GLib.idle_add(loop.quit)

profile = Profile(bus, '/app/tosslane/profile')
ad = Advertisement(bus, '/app/tosslane/ad')
if CLASSIC == 'true':
    manager.RegisterProfile(profile.__dbus_object_path__, UUID,
        {'Name': 'TossLane', 'Role':'server', 'Channel':dbus.UInt16(21),
         'RequireAuthentication':dbus.Boolean(False),'RequireAuthorization':dbus.Boolean(False)})
if SCAN == 'true':
    bus.add_signal_receiver(lambda p, info: seen(str(p),info.get(BLUEZ+'.Device1',{})),
                            'InterfacesAdded', 'org.freedesktop.DBus.ObjectManager', bus_name=BLUEZ)
    bus.add_signal_receiver(lambda interface,changes,invalidated,path: seen(str(path),changes),
                            'PropertiesChanged', 'org.freedesktop.DBus.Properties', bus_name=BLUEZ, path_keyword='path')
    scanner.SetDiscoveryFilter({'Transport':'le','DuplicateData':dbus.Boolean(True)})
    scanner.StartDiscovery()
    if TAG != '-':
        if le_supported:
            try:
                server = le_socket()
                server.listen(2)
                TAG = TAG[:28] + format(server.getsockname()[1], '04x')
                threading.Thread(target=le_listen,args=(server,),daemon=True).start()
            except OSError:
                pass
        try:
            advertising.RegisterAdvertisement(ad.__dbus_object_path__, {},reply_handler=lambda: None,error_handler=lambda error: None)
        except dbus.DBusException:
            pass
def refresh():
    for path, info in objects.GetManagedObjects().items():
        props = info.get(BLUEZ+'.Device1',{})
        if 'RSSI' in props or props.get('Connected'):
            seen(str(path),props)
    return True
if SCAN == 'true':
    GLib.timeout_add_seconds(6,refresh)
threading.Thread(target=commands,daemon=True).start()
loop.run()
