using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using Windows.Devices.Bluetooth;
using Windows.Devices.Bluetooth.Advertisement;
using Windows.Devices.Bluetooth.Rfcomm;
using Windows.Devices.WiFiDirect;
using Windows.Networking.Sockets;
using Windows.Security.Credentials;
using Windows.Storage.Streams;

class LaneBridge {
    static readonly Guid service = Guid.Parse("544f5353-4c41-4e45-8001-17435b714002");
    static readonly RfcommServiceId rfcomm = RfcommServiceId.FromUuid(service);

    // A local, short-lived socket is used only to adapt WinRT streams to the JVM.
    static async Task Bridge(StreamSocket socket, string direction) {
        using (socket) {
            using var listener = new TcpListener(IPAddress.Loopback, 0);
            listener.Start(1);
            var key = Convert.ToHexString(RandomNumberGenerator.GetBytes(32));
            Console.WriteLine($"{direction} {((IPEndPoint)listener.LocalEndpoint).Port} {key}");
            using var deadline = new CancellationTokenSource(TimeSpan.FromSeconds(6));
            using var client = await listener.AcceptTcpClientAsync(deadline.Token);
            listener.Stop();
            using var tcp = client.GetStream();
            byte[] hello = new byte[64];
            await tcp.ReadExactlyAsync(hello, deadline.Token);
            if (!CryptographicOperations.FixedTimeEquals(hello, Encoding.ASCII.GetBytes(key))) return;
            using var read = socket.InputStream.AsStreamForRead();
            using var write = socket.OutputStream.AsStreamForWrite();
            static async Task Forward(Stream source, Stream sink) {
                var bytes = new byte[16384];
                int n;
                while ((n = await source.ReadAsync(bytes)) > 0) {
                    await sink.WriteAsync(bytes.AsMemory(0,n));
                    await sink.FlushAsync();
                }
            }
            await Task.WhenAny(Forward(read,tcp), Forward(tcp,write));
        }
    }
    static async Task Connect(string addr) {
        try {
            using var device = await BluetoothDevice.FromBluetoothAddressAsync(Convert.ToUInt64(addr,16));
            var services = await device.GetRfcommServicesForIdAsync(rfcomm, BluetoothCacheMode.Uncached);
            using var remote = services.Services.First();
            using var socket = new StreamSocket();
            await socket.ConnectAsync(remote.ConnectionHostName, remote.ConnectionServiceName,
                SocketProtectionLevel.BluetoothEncryptionAllowNullAuthentication);
            await Bridge(socket,"outgoing");
        } catch { Console.WriteLine("failed"); }
    }
    static async Task Host() {
        var publisher = new WiFiDirectAdvertisementPublisher();
        var advertisement = publisher.Advertisement;
        advertisement.IsAutonomousGroupOwnerEnabled = true;
        var legacy = advertisement.LegacySettings;
        legacy.IsEnabled = true;
        legacy.Ssid = "TossLane-" + Convert.ToHexString(RandomNumberGenerator.GetBytes(4));
        legacy.Passphrase = new PasswordCredential { Password = Convert.ToHexString(RandomNumberGenerator.GetBytes(16)) };
        var ready = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        publisher.StatusChanged += (_,ev) => {
            if (ev.Status == WiFiDirectAdvertisementPublisherStatus.Started) ready.TrySetResult(true);
            if (ev.Status == WiFiDirectAdvertisementPublisherStatus.Aborted) ready.TrySetResult(false);
        };
        publisher.Start();
        if (await ready.Task.WaitAsync(TimeSpan.FromSeconds(25))) {
            Console.WriteLine(legacy.Ssid);
            Console.WriteLine(legacy.Passphrase.Password);
            await Console.In.ReadLineAsync();
        }
        publisher.Stop();
    }
    static async Task Main(string[] args) {
        if (args.Length == 1 && args[0] == "host") { await Host(); return; }
        var watch = new BluetoothLEAdvertisementWatcher { ScanningMode = BluetoothLEScanningMode.Active };
        var ad = new BluetoothLEAdvertisementPublisher();
        if (args[1] == "true") {
            watch.Received += (_, ev) => {
                foreach (var candidate in ev.Advertisement.ServiceUuids) {
                    var id = candidate.ToString("N");
                    if (id.StartsWith("544f5353") && candidate != service)
                        Console.WriteLine($"peer {id[..28]}0000 {ev.BluetoothAddress:X12}");
                }
            };
            try { watch.Start(); } catch { }
            if (args[0] != "-") {
                try { ad.Advertisement.ServiceUuids.Add(Guid.Parse(args[0])); ad.Start(); } catch { }
            }
        }
        using var listener = new StreamSocketListener();
        RfcommServiceProvider? provider = null;
        if (args[0] != "-" && args[2] == "true") {
            try {
                provider = await RfcommServiceProvider.CreateAsync(rfcomm);
                listener.ConnectionReceived += async (_, ev) => {
                    try { await Bridge(ev.Socket,"incoming"); } catch { }
                };
                await listener.BindServiceNameAsync(provider.ServiceId.AsString(),
                    SocketProtectionLevel.BluetoothEncryptionAllowNullAuthentication);
                provider.StartAdvertising(listener,true);
            } catch { }
        }
        while (await Console.In.ReadLineAsync() is string command) {
            if (command.StartsWith("connect ")) _ = Connect(command[8..]);
        }
        provider?.StopAdvertising();
        watch.Stop();
        ad.Stop();
    }
}
