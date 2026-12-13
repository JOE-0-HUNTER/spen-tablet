// SPen Tablet — Windows receiver.
// Receives pen samples from the phone (Bluetooth RFCOMM, or TCP for USB/Wi-Fi)
// and injects them as a real Windows pen (pressure, hover, barrel button, tilt).

using System.Buffers.Binary;
using System.Diagnostics;
using System.Net;
using System.Net.Sockets;
using InTheHand.Net.Sockets;

static class Program
{
    // Must match Proto.SERVICE_UUID in the Android app.
    public static readonly Guid ServiceUuid = new("5e0b7a1c-3f2d-4c8e-9a61-7d2b4f0e8c15");
    public const int Port = 7979;
    public const int PacketSize = 12;

    static Injector _injector = null!;
    static readonly object Gate = new();

    static void Main(string[] args)
    {
        Native.SetProcessDpiAwarenessContext(Native.DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);

        bool allMonitors = args.Contains("--all-monitors");
        bool forceMouse = args.Contains("--mouse");
        bool noBluetooth = args.Contains("--no-bluetooth");

        try { Process.GetCurrentProcess().PriorityClass = ProcessPriorityClass.High; } catch { }

        _injector = Injector.Create(allMonitors, forceMouse);

        Console.WriteLine("SPen Tablet server");
        Console.WriteLine($"  Output   : {_injector.Describe()}");
        Console.WriteLine($"  TCP      : port {Port}  (USB: run  adb reverse tcp:{Port} tcp:{Port})");

        var tcp = new Thread(TcpLoop) { IsBackground = true, Name = "tcp-accept" };
        tcp.Start();

        if (!noBluetooth)
        {
            var bt = new Thread(BluetoothLoop) { IsBackground = true, Name = "bt-accept" };
            bt.Start();
        }

        Console.WriteLine("Waiting for the phone... (Ctrl+C to quit)");
        Thread.Sleep(Timeout.Infinite);
    }

    static void BluetoothLoop()
    {
        try
        {
            var listener = new BluetoothListener(ServiceUuid) { ServiceName = "SPen Tablet" };
            listener.Start();
            Console.WriteLine("  Bluetooth: listening (pair the phone with this laptop first)");
            while (true)
            {
                var client = listener.AcceptBluetoothClient();
                StartSession(client.GetStream(), "Bluetooth", client);
            }
        }
        catch (Exception ex)
        {
            Console.WriteLine($"  Bluetooth: unavailable ({ex.Message}). USB/Wi-Fi still work.");
        }
    }

    static void TcpLoop()
    {
        var listener = new TcpListener(IPAddress.Any, Port);
        listener.Start();
        while (true)
        {
            var client = listener.AcceptTcpClient();
            client.NoDelay = true;
            StartSession(client.GetStream(), $"TCP {client.Client.RemoteEndPoint}", client);
        }
    }

    static void StartSession(Stream stream, string name, IDisposable owner)
    {
        var t = new Thread(() => Session(stream, name, owner))
        {
            IsBackground = true,
            Priority = ThreadPriority.Highest,
            Name = "session"
        };
        t.Start();
    }

    static void Session(Stream stream, string name, IDisposable owner)
    {
        Console.WriteLine($"[+] Connected via {name}");
        var buf = new byte[PacketSize * 256];
        int have = 0;
        try
        {
            while (true)
            {
                int n = stream.Read(buf, have, buf.Length - have);
                if (n <= 0) break;
                have += n;
                int off = 0;
                while (have - off >= PacketSize)
                {
                    Handle(buf.AsSpan(off, PacketSize), stream);
                    off += PacketSize;
                }
                if (off > 0)
                {
                    Buffer.BlockCopy(buf, off, buf, 0, have - off);
                    have -= off;
                }
            }
        }
        catch (Exception ex) when (ex is IOException or ObjectDisposedException or SocketException) { }
        finally
        {
            lock (Gate) _injector.Leave();
            try { owner.Dispose(); } catch { }
            Console.WriteLine($"[-] Disconnected ({name})");
        }
    }

    // Packet (12 bytes, little-endian):
    //  0 type (1 pen, 2 hello, 4 ping)
    //  1 flags: bit0 in range, bit1 contact, bit2 barrel button, bit3 eraser
    //  2 x  u16  (0..65535 across the whole phone screen)
    //  4 y  u16
    //  6 pressure u16 (0..65535)
    //  8 tiltX s8 degrees, 9 tiltY s8 degrees, 10-11 reserved
    static void Handle(ReadOnlySpan<byte> p, Stream stream)
    {
        switch (p[0])
        {
            case 1:
            {
                byte f = p[1];
                double x = BinaryPrimitives.ReadUInt16LittleEndian(p[2..]) / 65535.0;
                double y = BinaryPrimitives.ReadUInt16LittleEndian(p[4..]) / 65535.0;
                double pr = BinaryPrimitives.ReadUInt16LittleEndian(p[6..]) / 65535.0;
                lock (Gate)
                {
                    if ((f & 1) == 0) _injector.Leave();
                    else _injector.Pen((f & 2) != 0, (f & 4) != 0, (f & 8) != 0,
                                       x, y, pr, (sbyte)p[8], (sbyte)p[9]);
                }
                break;
            }
            case 2:
                Console.WriteLine($"    phone screen {BinaryPrimitives.ReadUInt16LittleEndian(p[2..])}x" +
                                  $"{BinaryPrimitives.ReadUInt16LittleEndian(p[4..])}");
                break;
            case 4: // ping: echo back so the phone can show round-trip latency
                lock (stream) { stream.Write(p); stream.Flush(); }
                break;
        }
    }
}
