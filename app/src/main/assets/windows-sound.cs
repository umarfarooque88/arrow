// Sends what this computer plays to Arrow, as 16-bit stereo at 48 kHz. Arrow sends this text over SSH each time a screen
// opens. It is compiled in memory and leaves nothing on the disk.
using System;
using System.Runtime.InteropServices;
using System.Threading;

public static class ArrowSound {
    [ComImport, Guid("BCDE0395-E52F-467C-8E3D-C4579291692E")] class Enumerator { }
    [ComImport, Guid("A95664D2-9614-4F35-A746-DE8DB63617E6"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IEnumerator {
        void EnumAudioEndpoints();
        [PreserveSig] int GetDefaultAudioEndpoint(int flow, int role, out IDevice device);
    }
    [ComImport, Guid("D666063F-1587-4E43-81F1-B948E807363F"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IDevice {
        [PreserveSig] int Activate(ref Guid id, int context, IntPtr p, [MarshalAs(UnmanagedType.IUnknown)] out object made);
        void OpenPropertyStore();
        [PreserveSig] int GetId([MarshalAs(UnmanagedType.LPWStr)] out string id);
    }
    [ComImport, Guid("1CB9AD4C-DBFA-4C32-B178-C2F568A703B2"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IClient {
        [PreserveSig] int Initialize(int mode, uint flags, long length, long period, ref Format format, IntPtr session);
        void GetBufferSize(); void GetStreamLatency(); void GetCurrentPadding(); void IsFormatSupported(); void GetMixFormat(); void GetDevicePeriod();
        [PreserveSig] int Start();
        [PreserveSig] int Stop();
        void Reset(); void SetEventHandle();
        [PreserveSig] int GetService(ref Guid id, [MarshalAs(UnmanagedType.IUnknown)] out object made);
    }
    [ComImport, Guid("C8ADBD64-E71E-48A0-A4DE-185C395CD317"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface ICapture {
        [PreserveSig] int GetBuffer(out IntPtr data, out uint frames, out uint flags, out long at, out long clock);
        [PreserveSig] int ReleaseBuffer(uint frames);
        [PreserveSig] int GetNextPacketSize(out uint frames);
    }
    [StructLayout(LayoutKind.Sequential, Pack = 2)]
    struct Format { public short Tag, Channels; public int Rate, BytesPerSecond; public short Block, Bits, Extra; }

    static void Check(int result) { if (result < 0) Marshal.ThrowExceptionForHR(result); }

    static string Default(out IDevice device) {
        Check(((IEnumerator)new Enumerator()).GetDefaultAudioEndpoint(0, 0, out device));
        string id; Check(device.GetId(out id)); return id;
    }

    [DllImport("kernel32.dll")] static extern IntPtr GetStdHandle(int which);
    [DllImport("kernel32.dll", SetLastError = true)] static extern bool WriteFile(IntPtr file, byte[] data, uint length, out uint written, IntPtr overlapped);

    static void Send(byte kind, byte[] body, int length) {
        byte[] all = new byte[5 + length];
        all[0] = kind; all[1] = (byte)(length >> 24); all[2] = (byte)(length >> 16); all[3] = (byte)(length >> 8); all[4] = (byte)length;
        Buffer.BlockCopy(body, 0, all, 5, length);
        // The phone is gone when this fails. .NET's own console stream hides exactly that, and this would run forever.
        uint written;
        if (!WriteFile(GetStdHandle(-11), all, (uint)all.Length, out written, IntPtr.Zero) || written != all.Length) System.Diagnostics.Process.GetCurrentProcess().Kill();
    }

    // Until the speakers change or go away.
    static void Listen() {
        IDevice device; string id = Default(out device); object made;
        Guid client = typeof(IClient).GUID, capture = typeof(ICapture).GUID;
        Check(device.Activate(ref client, 23, IntPtr.Zero, out made)); IClient audio = (IClient)made;
        Format f = new Format { Tag = 1, Channels = 2, Rate = 48000, BytesPerSecond = 192000, Block = 4, Bits = 16 };
        // Shared, what the speakers play (loopback), and Windows converts it to this format.
        Check(audio.Initialize(0, 0x00020000u | 0x80000000u | 0x08000000u, 1000000, 0, ref f, IntPtr.Zero));
        Check(audio.GetService(ref capture, out made)); ICapture from = (ICapture)made;
        Check(audio.Start());
        try {
            int looked = Environment.TickCount;
            while (true) {
                uint frames; Check(from.GetNextPacketSize(out frames));
                if (frames == 0) {
                    Thread.Sleep(3);
                    if (Environment.TickCount - looked > 1000) { looked = Environment.TickCount; Send(0, new byte[0], 0); IDevice now; if (Default(out now) != id) return; }
                    continue;
                }
                IntPtr data; uint flags; long at, clock; Check(from.GetBuffer(out data, out frames, out flags, out at, out clock));
                int length = (int)frames * 4; byte[] body = new byte[length]; bool silent = (flags & 2) != 0;
                if (!silent) Marshal.Copy(data, body, 0, length);
                Check(from.ReleaseBuffer(frames));
                // Silence is left out. Then an empty message each second finds out whether the phone is still there.
                if (!silent) { int i = 0; while (i < length && body[i] == 0) i++; silent = i == length; }
                if (!silent) Send(2, body, length);
            }
        } finally { audio.Stop(); }
    }

    public static void Run() {
        // No speakers right now, or they were unplugged: look again until there are some.
        while (true) { try { Listen(); } catch (COMException) { Send(0, new byte[0], 0); Thread.Sleep(1000); } }
    }
}
