// WayOut adaptation of plan sections 3 and 10: Job Object
// kill-on-close so cores die with the app even on force-kill.
// PattN assigns its cores to a job object; the create-suspended, assign,
// resume race fix the plan names is NOT implemented here, because
// Process.Start cannot create suspended and hand-rolled CreateProcess
// with redirected pipes is unproven without a compiler and a Windows
// device. Named limit: a core that spawns a helper in the first moments
// before assignment could leave that helper outside the job. Whole-tree
// kill and the orphan sweep cover the normal roads. Assignment failure
// is a start failure, named plainly, per plan section 3.

using System.Runtime.InteropServices;

namespace WayOut.Engine;

public sealed class CoreJobObject : IDisposable
{
    private const uint JobObjectLimitKillOnJobClose = 0x00002000;
    private const int JobObjectExtendedLimitInformation = 9;

    private IntPtr _job;

    private CoreJobObject(IntPtr job) => _job = job;

    /// <summary>Null off Windows, where the orphan sweep is the road. Throws when Windows refuses the job.</summary>
    public static CoreJobObject? Create()
    {
        if (!OperatingSystem.IsWindows())
        {
            return null;
        }
        var job = CreateJobObjectW(IntPtr.Zero, null);
        if (job == IntPtr.Zero)
        {
            throw new InvalidOperationException(
                $"CreateJobObject failed, error {Marshal.GetLastWin32Error()}");
        }
        var info = new JobObjectExtendedLimitInformationStruct
        {
            BasicLimitInformation = new JobObjectBasicLimitInformationStruct
            {
                LimitFlags = JobObjectLimitKillOnJobClose,
            },
        };
        var size = Marshal.SizeOf<JobObjectExtendedLimitInformationStruct>();
        var buffer = Marshal.AllocHGlobal(size);
        try
        {
            Marshal.StructureToPtr(info, buffer, false);
            if (!SetInformationJobObject(job, JobObjectExtendedLimitInformation, buffer, (uint)size))
            {
                var error = Marshal.GetLastWin32Error();
                CloseHandle(job);
                throw new InvalidOperationException($"SetInformationJobObject failed, error {error}");
            }
        }
        finally
        {
            Marshal.FreeHGlobal(buffer);
        }
        return new CoreJobObject(job);
    }

    /// <summary>Assigns a core to the job. Failure is a start failure: the caller stops the core and names it.</summary>
    public void Assign(CoreProcess core)
    {
        if (Volatile.Read(ref _job) == IntPtr.Zero)
        {
            throw new InvalidOperationException("job object already closed");
        }
        if (!AssignProcessToJobObject(_job, core.Process.Handle))
        {
            throw new InvalidOperationException(
                $"AssignProcessToJobObject failed for pid {core.Id}, error {Marshal.GetLastWin32Error()}");
        }
    }

    public void Dispose()
    {
        // Atomic take: a racing second Dispose closes nothing twice.
        var job = Interlocked.Exchange(ref _job, IntPtr.Zero);
        if (job != IntPtr.Zero)
        {
            // Closing the last job handle kills every assigned core.
            CloseHandle(job);
        }
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct JobObjectBasicLimitInformationStruct
    {
        public long PerProcessUserTimeLimit;
        public long PerJobUserTimeLimit;
        public uint LimitFlags;
        public UIntPtr MinimumWorkingSetSize;
        public UIntPtr MaximumWorkingSetSize;
        public uint ActiveProcessLimit;
        public UIntPtr Affinity;
        public uint PriorityClass;
        public uint SchedulingClass;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct IoCountersStruct
    {
        public ulong ReadOperationCount;
        public ulong WriteOperationCount;
        public ulong OtherOperationCount;
        public ulong ReadTransferCount;
        public ulong WriteTransferCount;
        public ulong OtherTransferCount;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct JobObjectExtendedLimitInformationStruct
    {
        public JobObjectBasicLimitInformationStruct BasicLimitInformation;
        public IoCountersStruct IoInfo;
        public UIntPtr ProcessMemoryLimit;
        public UIntPtr JobMemoryLimit;
        public UIntPtr PeakProcessMemoryUsed;
        public UIntPtr PeakJobMemoryUsed;
    }

    [DllImport("kernel32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
    private static extern IntPtr CreateJobObjectW(IntPtr jobAttributes, string? name);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool SetInformationJobObject(
        IntPtr job, int infoClass, IntPtr info, uint infoLength);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool AssignProcessToJobObject(IntPtr job, IntPtr process);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool CloseHandle(IntPtr handle);
}
