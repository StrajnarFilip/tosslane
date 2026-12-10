"""Optional BlueZ adapter. The main process handles authorization and all TLS."""
import os
import secrets
import socket
import sys
import threading
import uuid

import dbus
import dbus.service
import dbus.mainloop.glib
from gi.repository import GLib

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

def emit(*fields):
    with output:
        print(*fields, flush=True)

def pump(source, sink):
    try:
        while True:
            data = source.recv(32768)
            if not data:
                break
            sink.sendall(data)
    except OSError:
        pass
    finally:
        try:
            sink.shutdown(socket.SHUT_WR)
        except OSError:
            pass

def bridge(stream, direction):
    with stream, socket.socket() as listener:
        listener.bind(('127.0.0.1', 0))
        listener.listen(1)
        listener.settimeout(6)
        secret = secrets.token_hex(32)
        emit(direction, listener.getsockname()[1], secret)
        client, _ = listener.accept()
        with client:
            client.settimeout(6)
            if not secrets.compare_digest(client.recv(64, socket.MSG_WAITALL), secret.encode()):
                return
            client.settimeout(None)
            thread = threading.Thread(target=pump, args=(stream, client), daemon=True)
            thread.start()
            pump(client, stream)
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
    for service in props.get('UUIDs', []):
        raw = str(service).replace('-','')
        if raw.startswith('544f5353') and str(service) != UUID:
            emit('peer',raw[:28]+'0000',path.rsplit('dev_',1)[-1].replace('_',':'))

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
        try:
            advertising.RegisterAdvertisement(ad.__dbus_object_path__, {},reply_handler=lambda: None,error_handler=lambda error: None)
        except dbus.DBusException:
            pass
def refresh():
    for path, info in objects.GetManagedObjects().items():
        props = info.get(BLUEZ+'.Device1',{})
        if 'RSSI' in props:
            seen(str(path),props)
    return True
if SCAN == 'true':
    GLib.timeout_add_seconds(6,refresh)
threading.Thread(target=commands,daemon=True).start()
loop.run()
