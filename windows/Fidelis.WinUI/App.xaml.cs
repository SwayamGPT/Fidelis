using Microsoft.UI.Xaml;
using Microsoft.Windows.AppLifecycle;

namespace Fidelis.WinUI;

public partial class App : Application
{
    public static Services.Shell Shell { get; private set; } = null!;
    public static MainWindow Window { get; private set; } = null!;

    public App() { InitializeComponent(); }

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
