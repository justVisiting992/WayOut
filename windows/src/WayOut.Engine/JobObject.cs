// SPDX-License-Identifier: AGPL-3.0-only
// WayOut adaptation of plan sections 3 and 10: Job Object
// kill-on-close so cores die with the app even on force-kill.
// PattN assigns its cores to a job object; the create-suspended,
// assign, resume shape the plan names is the spawn road in
// CoreProcess.StartSuspended: the core is created suspended,
// assigned here before its first instruction runs, and only then
// resumed, so a helper it spawns in its first moments is born
// inside the job and dies with it. Assignment or resume failure
// terminates the suspended core and is a start failure, named
// plainly, per plan section 3: a core never runs outside the
// job on Windows. Whole-tree kill and the orphan sweep stay as
// the roads for cores a previous crash left behind.

using System.Runtime.InteropServices;
using Microsoft.Win32.SafeHandles;

namespace WayOut.Engine;

public sealed class CoreJobObject : IDisposable
{
    private const uint JobObjectLimitKillOnJobClose = 0x00002000;
    private const int JobObjectExtendedLimitInformation = 9;

    // SafeHandle, not a raw IntPtr: Assign takes a reference
    // for the whole native call, so a racing Dispose cannot
    // close the handle under it and hand the number to an
    // unrelated object the core would then be assigned into.
    // Dispose only marks it closed; the last reference closes
    // it, and that close is the kill-on-close.
    private readonly JobSafeHandle _job;

    private CoreJobObject(JobSafeHandle job) => _job = job;

    private sealed class JobSafeHandle : SafeHandleZeroOrMinusOneIsInvalid
    {
        public JobSafeHandle(IntPtr handle) : base(true)
        {
            SetHandle(handle);
        }

        protected override bool ReleaseHandle() => CloseHandle(handle);
    }

    /// <summary>Null off Windows, where the orphan sweep is the road. Throws when Windows refuses the job.</summary>
    public static CoreJobObject? Create()
    {
        if (!OperatingSystem.IsWindows())
        {
            return null;
        }
        var rawJob = CreateJobObjectW(IntPtr.Zero, null);
        if (rawJob == IntPtr.Zero)
        {
            throw new InvalidOperationException(
                $"CreateJobObject failed, error {Marshal.GetLastWin32Error()}");
        }
        // Owned by the SafeHandle from here: every failure road
        // below disposes it, never a bare CloseHandle beside it.
        var job = new JobSafeHandle(rawJob);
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
            // Not yet published, so no racing Dispose exists and
            // the raw handle is safe for this one call.
            if (!SetInformationJobObject(job.DangerousGetHandle(), JobObjectExtendedLimitInformation, buffer, (uint)size))
            {
                var error = Marshal.GetLastWin32Error();
                job.Dispose();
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
        if (core.JobAssigned) return;
        var handle = core.ProcessHandleForJob;
        if (handle == IntPtr.Zero)
            throw new InvalidOperationException(
                "core process handle already closed");
        AssignHandle(handle, core.Id);
    }

    /// <summary>
    /// Assigns any spawned core process to the job, the helper's TUN
    /// core above all: helper death, force-kill included, closes the
    /// last job handle and the OS kills the core with it, so an
    /// elevated TUN core can never orphan behind a dead helper.
    /// Failure is a start failure: the caller stops the core and
    /// names it, never runs it outside the job.
    /// </summary>
    public void Assign(System.Diagnostics.Process process) =>
        AssignHandle(process.Handle, process.Id);

    /// <summary>
    /// Assigns a just-created suspended core by handle, before
    /// resume. The caller terminates the core on any throw: a
    /// suspended core that could not be assigned never runs.
    /// </summary>
    internal void AssignHandle(IntPtr processHandle, int pid)
    {
        // Reference held across the native call: a racing
        // Dispose marks the handle closed but cannot close it
        // until this assign finishes, so the number can never
        // be recycled under the call. An already-closed job
        // refuses by name instead of assigning into a stranger.
        var added = false;
        try
        {
            _job.DangerousAddRef(ref added);
            if (_job.IsClosed || _job.IsInvalid)
            {
                throw new InvalidOperationException(
                    "job object already closed");
            }
            if (!AssignProcessToJobObject(
                    _job.DangerousGetHandle(), processHandle))
            {
                throw new InvalidOperationException(
                    $"AssignProcessToJobObject failed for pid {pid}, error {Marshal.GetLastWin32Error()}");
            }
        }
        catch (ObjectDisposedException)
        {
            throw new InvalidOperationException(
                "job object already closed");
        }
        finally
        {
            if (added)
            {
                _job.DangerousRelease();
            }
        }
    }

    public void Dispose()
    {
        // SafeHandle Dispose is idempotent and refcounted:
        // closing the last job handle kills every assigned
        // core, once the last in-flight assign releases.
        _job.Dispose();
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
