# SPen Tablet

Turns a Samsung phone or tablet with an S Pen into a pressure-sensitive drawing tablet for a Windows laptop.
The **whole phone screen** maps to the **whole laptop screen**.

- `android/`: phone app (Kotlin, no libraries)
- `server/`: Windows receiver (C#/.NET 8). It injects a real Windows Ink pen with pressure (1024 levels), hover, tilt and the S Pen button.

## 1. Laptop (Windows 10 1809 or newer)
Run `SPenTabletServer.exe`. It listens on Bluetooth and on TCP port 7979 at the same time.
The first time, allow it through Windows Firewall (needed for Wi-Fi only).

Options:
- `--all-monitors`: span every monitor instead of just the main one
- `--mouse`: plain mouse instead of pen (no pressure)
- `--no-bluetooth`: turn off Bluetooth

## 2. Phone
Build the APK in one of two ways:
- **Android Studio:** open the `android` folder, then use *Build > Build APK(s)*.
- **GitHub:** push this folder to a GitHub repo. The *Build* action produces the APK and the exe as downloads.

Install the APK, open **SPen Tablet**, and pick a connection:

| Connection | Setup | Typical one-way latency |
|---|---|---|
| **USB** | USB debugging on, then run `adb reverse tcp:7979 tcp:7979` on the laptop | ~1–3 ms |
| **Wi-Fi** (5 GHz) | Type the laptop's IP address | ~2–8 ms, can spike |
| **Bluetooth** | Pair the phone with the laptop in Bluetooth settings, then tap the laptop in the list | ~8–25 ms |

The pad screen shows the live round-trip time. To leave the pad, swipe in from the edge and press Back.

## Latency design
- `requestUnbufferedDispatch`: pen events are handled the moment the digitizer reports them, not once per screen frame.
- Every sample is sent, including the in-between samples Android batches into one event.
- 12-byte packets go out on a high-priority writer thread. If several are waiting, they are merged into a single write.
- The laptop reads on a high-priority thread and passes each sample straight to Windows pen input. Nothing is smoothed or buffered.

## Tips
- Turn off **Air command** (Settings > Advanced features > S Pen). Otherwise the S Pen button opens Samsung's menu instead of acting as the barrel button.
- Fingers and palm are ignored, so you can rest your hand on the screen.
- The phone and laptop screens usually have different shapes (for example 20:9 and 16:9), so movement is stretched a little on one axis. That's the price of using the entire screen.
