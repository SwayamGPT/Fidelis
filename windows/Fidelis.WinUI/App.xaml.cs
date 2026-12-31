using Microsoft.UI.Xaml;
using Microsoft.Windows.AppLifecycle;

namespace Fidelis.WinUI;

public partial class App : Application
{
    public static Services.Shell Shell { get; private set; } = null!;
    public static MainWindow Window { get; private set; } = null!;

    public App()
    {
        // Any crash is written down (CI prints it; a user can send it): %LOCALAPPDATA%\Fidelis\winui-crash.log.
        AppDomain.CurrentDomain.UnhandledException += (_, e) => CrashLog(e.ExceptionObject as Exception);
        // A failing button or page handler is written down and shown; the app keeps playing.
        UnhandledException += (_, e) =>
        {
            CrashLog(e.Exception);
            e.Handled = true;
            try { if (Shell is { } s) s.Notice = $"Something failed ({e.Exception.GetType().Name}: {e.Exception.Message}); details are in {CrashLogPath()}."; } catch (Exception) { }
        };
        InitializeComponent();
    }

    public static string CrashLogPath() => Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Fidelis", "winui-crash.log");

    /// <summary>Writes [e] to the crash log (also for failures the app recovers from).</summary>
    public static void LogCrash(Exception e) => CrashLog(e);

    private static void CrashLog(Exception? e)
    {
        try { Directory.CreateDirectory(Path.GetDirectoryName(CrashLogPath())!); File.AppendAllText(CrashLogPath(), $"--- {DateTime.Now:u}\n{e}\n"); }
        catch (IOException) { }
    }

    protected override void OnLaunched(LaunchActivatedEventArgs args)
    {
        // One Fidelis: a second launch brings the first window forward and exits.
        var me = AppInstance.FindOrRegisterForKey("Fidelis");
        if (!me.IsCurrent)
        {
            _ = me.RedirectActivationToAsync(AppInstance.GetCurrent().GetActivatedEventArgs());
            Exit();
            return;
        }
        me.Activated += (_, _) => Window?.DispatcherQueue.TryEnqueue(() => Window.BringToFront());
        Window = new MainWindow();
        Shell = new Services.Shell(Window.DispatcherQueue);
        Window.Attach(Shell);
        Window.Activate();
        Shell.Start();
    }
}
