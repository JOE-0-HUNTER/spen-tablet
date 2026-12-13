using System.Runtime.InteropServices;
using static Native;

abstract class Injector
{
    protected readonly int Left, Top, Width, Height;

    protected Injector(bool allMonitors)
    {
        if (allMonitors)
        {
            Left = GetSystemMetrics(SM_XVIRTUALSCREEN);
            Top = GetSystemMetrics(SM_YVIRTUALSCREEN);
            Width = GetSystemMetrics(SM_CXVIRTUALSCREEN);
            Height = GetSystemMetrics(SM_CYVIRTUALSCREEN);
        }
        else
        {
            Left = 0; Top = 0;
            Width = GetSystemMetrics(SM_CXSCREEN);
            Height = GetSystemMetrics(SM_CYSCREEN);
        }
    }

    public static Injector Create(bool allMonitors, bool forceMouse)
    {
        if (!forceMouse)
        {
            try { return new PenInjector(allMonitors); }
            catch (Exception ex) { Console.WriteLine($"Pen injection unavailable ({ex.Message}); using mouse."); }
        }
        return new MouseInjector(allMonitors);
    }

    protected (int x, int y) Map(double nx, double ny) =>
        (Left + (int)Math.Round(Math.Clamp(nx, 0, 1) * (Width - 1)),
         Top + (int)Math.Round(Math.Clamp(ny, 0, 1) * (Height - 1)));

    public abstract string Describe();
    public abstract void Pen(bool contact, bool barrel, bool eraser, double nx, double ny,
                             double pressure, int tiltX, int tiltY);
    public abstract void Leave();
}

/// Real Windows Ink pen via synthetic pointer injection (Windows 10 1809+).
sealed class PenInjector : Injector
{
    readonly IntPtr _device;
    readonly POINTER_TYPE_INFO[] _info = new POINTER_TYPE_INFO[1];
    bool _inRange, _contact;
    int _lastError;

    public PenInjector(bool allMonitors) : base(allMonitors)
    {
        if (IntPtr.Size != 8 || Marshal.SizeOf<POINTER_INFO>() != 96 || Marshal.SizeOf<POINTER_PEN_INFO>() != 120)
            throw new PlatformNotSupportedException("needs a 64-bit Windows build");
        _device = CreateSyntheticPointerDevice(PT_PEN, 1, POINTER_FEEDBACK_INDIRECT);
        if (_device == IntPtr.Zero)
            throw new InvalidOperationException($"CreateSyntheticPointerDevice failed ({Marshal.GetLastWin32Error()})");
    }

    public override string Describe() => $"Windows pen, area {Width}x{Height} at ({Left},{Top})";

    public override void Pen(bool contact, bool barrel, bool eraser, double nx, double ny,
                             double pressure, int tiltX, int tiltY)
    {
        uint flags = POINTER_FLAG_INRANGE | POINTER_FLAG_PRIMARY;
        if (contact)
            flags |= POINTER_FLAG_INCONTACT | POINTER_FLAG_FIRSTBUTTON | (_contact ? POINTER_FLAG_UPDATE : POINTER_FLAG_DOWN);
        else
            flags |= _contact ? POINTER_FLAG_UP : POINTER_FLAG_UPDATE;

        uint p = contact ? (uint)Math.Clamp(Math.Round(pressure * 1024), 1, 1024) : 0;
        Send(flags, nx, ny, p, barrel, eraser, tiltX, tiltY);
        _inRange = true;
        _contact = contact;
    }

    public override void Leave()
    {
        if (!_inRange) return;
        if (_contact) Send(POINTER_FLAG_INRANGE | POINTER_FLAG_PRIMARY | POINTER_FLAG_UP, _lx, _ly, 0, false, false, 0, 0);
        Send(POINTER_FLAG_UPDATE | POINTER_FLAG_PRIMARY, _lx, _ly, 0, false, false, 0, 0);
        _inRange = _contact = false;
    }

    double _lx, _ly;

    void Send(uint flags, double nx, double ny, uint pressure, bool barrel, bool eraser, int tiltX, int tiltY)
    {
        _lx = nx; _ly = ny;
        var (x, y) = Map(nx, ny);
        ref var t = ref _info[0];
        t = default;
        t.type = PT_PEN;
        t.penInfo.pointerInfo.pointerType = PT_PEN;
        t.penInfo.pointerInfo.pointerId = 0;
        t.penInfo.pointerInfo.pointerFlags = flags;
        t.penInfo.pointerInfo.ptPixelLocation = new POINT { x = x, y = y };
        t.penInfo.penFlags = (barrel ? PEN_FLAG_BARREL : 0) | (eraser ? PEN_FLAG_ERASER | PEN_FLAG_INVERTED : 0);
        t.penInfo.penMask = PEN_MASK_PRESSURE | PEN_MASK_TILT_X | PEN_MASK_TILT_Y;
        t.penInfo.pressure = pressure;
        t.penInfo.tiltX = Math.Clamp(tiltX, -90, 90);
        t.penInfo.tiltY = Math.Clamp(tiltY, -90, 90);

        if (!InjectSyntheticPointerInput(_device, _info, 1))
        {
            int err = Marshal.GetLastWin32Error();
            if (err != _lastError) Console.WriteLine($"    inject failed: error {err} (flags 0x{flags:X})");
            _lastError = err;
        }
    }
}

/// Fallback: plain mouse (no pressure). Used with --mouse or on old Windows.
sealed class MouseInjector : Injector
{
    readonly bool _virtualDesk;
    bool _left, _right;
    readonly INPUT[] _in = new INPUT[1];

    public MouseInjector(bool allMonitors) : base(allMonitors) { _virtualDesk = allMonitors; }

    public override string Describe() => $"mouse (no pressure), area {Width}x{Height}";

    public override void Pen(bool contact, bool barrel, bool eraser, double nx, double ny,
                             double pressure, int tiltX, int tiltY)
    {
        bool left = contact && !barrel, right = contact && barrel;
        uint f = MOUSEEVENTF_MOVE;
        if (left != _left) f |= left ? MOUSEEVENTF_LEFTDOWN : MOUSEEVENTF_LEFTUP;
        if (right != _right) f |= right ? MOUSEEVENTF_RIGHTDOWN : MOUSEEVENTF_RIGHTUP;
        _left = left; _right = right;
        Move(nx, ny, f);
    }

    public override void Leave()
    {
        uint f = (_left ? MOUSEEVENTF_LEFTUP : 0) | (_right ? MOUSEEVENTF_RIGHTUP : 0);
        _left = _right = false;
        if (f != 0) { _in[0] = new INPUT { type = INPUT_MOUSE, mi = new MOUSEINPUT { dwFlags = f } }; SendInput(1, _in, Marshal.SizeOf<INPUT>()); }
    }

    void Move(double nx, double ny, uint flags)
    {
        // Absolute coordinates are 0..65535 over the primary monitor (or virtual desktop).
        int ax = (int)Math.Round(Math.Clamp(nx, 0, 1) * 65535);
        int ay = (int)Math.Round(Math.Clamp(ny, 0, 1) * 65535);
        flags |= MOUSEEVENTF_ABSOLUTE | (_virtualDesk ? MOUSEEVENTF_VIRTUALDESK : 0);
        _in[0] = new INPUT { type = INPUT_MOUSE, mi = new MOUSEINPUT { dx = ax, dy = ay, dwFlags = flags } };
        SendInput(1, _in, Marshal.SizeOf<INPUT>());
    }
}
