using System.Diagnostics;
using Fidelis.Core;

namespace Fidelis.WinUI.Services;

/// <summary>
/// Starts the Kotlin core (fidelis-core) as a hidden child process and talks to it over its standard input and
/// output (Fidelis.Core.CoreClient). The core shuts down by itself when this app's end of the pipe closes. If it
/// stops unexpectedly it is started again once; a second stop is reported.
/// </summary>
public sealed class CoreHost : IAsyncDisposable
{
    private Process? process;
    private int restarts;
    private bool disposing;

    public CoreClient? Client { get; private set; }
    /// <summary>A new client after a (re)start: subscribe again.</summary>
    public event Action<CoreClient>? Connected;
    /// <summary>The core stopped and was not restarted (the reason, for the user).</summary>
    public event Action<string>? Failed;

    /// <summary>The core's launcher: FIDELIS_CORE (development), else core\bin\fidelis-core.bat next to Fidelis.exe.</summary>
    public static string CoreLauncher() =>
        Environment.GetEnvironmentVariable("FIDELIS_CORE") is { Length: > 0 } dev ? dev
            : Path.Combine(AppContext.BaseDirectory, "core", "bin", "fidelis-core.bat");

    public static string LogPath() => Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Fidelis", "core.log");

    public void Start()
    {
        var launcher = CoreLauncher();
        if (!File.Exists(launcher)) { Failed?.Invoke($"The Fidelis engine is missing ({launcher}). Reinstall Fidelis."); return; }
        Directory.CreateDirectory(Path.GetDirectoryName(LogPath())!);
        var psi = new ProcessStartInfo
        {
            FileName = launcher.EndsWith(".bat", StringComparison.OrdinalIgnoreCase) || launcher.EndsWith(".cmd", StringComparison.OrdinalIgnoreCase) ? "cmd.exe" : launcher,
            RedirectStandardInput = true, RedirectStandardOutput = true, RedirectStandardError = true,
            UseShellExecute = false, CreateNoWindow = true,
            StandardOutputEncoding = new System.Text.UTF8Encoding(false), StandardErrorEncoding = new System.Text.UTF8Encoding(false),
        };
        if (psi.FileName == "cmd.exe") { psi.ArgumentList.Add("/c"); psi.ArgumentList.Add(launcher); }
        // Tests and diagnostics: extra core options, e.g. FIDELIS_CORE_ARGS="--folder C:\Music".
        foreach (var a in (Environment.GetEnvironmentVariable("FIDELIS_CORE_ARGS") ?? "").Split('|', StringSplitOptions.RemoveEmptyEntries)) psi.ArgumentList.Add(a);
        psi.Environment["JAVA_OPTS"] = "-Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8";
        // The installed core brings its own Java runtime (core\runtime, made by jlink): users need no Java.
        var runtime = Path.Combine(Path.GetDirectoryName(Path.GetDirectoryName(Path.GetFullPath(launcher)))!, "runtime");
        if (File.Exists(Path.Combine(runtime, "bin", "java.exe"))) psi.Environment["JAVA_HOME"] = runtime;
        var p = new Process { StartInfo = psi, EnableRaisingEvents = true };
        var log = new StreamWriter(LogPath(), append: true) { AutoFlush = true };
        log.WriteLine($"--- {DateTime.Now:u} starting {launcher}");
        p.ErrorDataReceived += (_, e) => { if (e.Data is not null) lock (log) log.WriteLine(e.Data); };
        p.Exited += (_, _) => OnExited(p, log);
        p.Start();
        p.BeginErrorReadLine();
        process = p;
        Client = new CoreClient(p.StandardOutput.BaseStream, p.StandardInput.BaseStream);
        Connected?.Invoke(Client);
    }

    private void OnExited(Process p, StreamWriter log)
    {
        lock (log) log.WriteLine($"--- {DateTime.Now:u} the engine exited ({p.ExitCode})");
        if (disposing || p != process) return;
        if (p.ExitCode == 3) { Failed?.Invoke("Fidelis is already running (an older window may still be open)."); return; }
        if (restarts++ == 0) { Start(); return; }
        Failed?.Invoke($"The Fidelis engine stopped (exit code {p.ExitCode}). Details: {LogPath()}");
    }

    /// <summary>The core is quitting on purpose (installing an update): it is not restarted.</summary>
    public void ExpectExit() => disposing = true;

    public async ValueTask DisposeAsync()
    {
        disposing = true;
        if (Client is { } c) await c.DisposeAsync(); // closes the core's input: it shuts down
        if (process is { HasExited: false } p && !p.WaitForExit(5000)) { try { p.Kill(entireProcessTree: true); } catch (InvalidOperationException) { } }
    }
}
