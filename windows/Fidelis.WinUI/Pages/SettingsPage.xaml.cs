using System.ComponentModel;
using Fidelis.Core;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Navigation;

namespace Fidelis.WinUI.Pages;

public sealed partial class SettingsPage : Page
{
    private bool filling;

    public SettingsPage() { InitializeComponent(); }

    protected override async void OnNavigatedTo(NavigationEventArgs e)
    {
        App.Shell.PropertyChanged += OnShell;
        filling = true;
        LookChoice.SelectedIndex = App.Window.Settings.Look == "Fidelis" ? 1 : 0;
        var styles = await App.Shell.AskAsync("theme.styles");
        if (styles is not null)
        {
            var list = BridgeJson.Read<List<ThemeStyleInfo>>(System.Text.Json.JsonDocument.Parse(styles).RootElement);
            Styles.ItemsSource = list;
            Styles.SelectedItem = list.FirstOrDefault(s => s.Name == App.Window.Settings.FidelisStyle);
        }
        Styles.IsEnabled = LookChoice.SelectedIndex == 1;
        filling = false;
        ShowDevices(); ShowUpdates();
        About.Text = $"Fidelis {typeof(App).Assembly.GetName().Version} · Windows app (WinUI 3) · engine log: {Services.CoreHost.LogPath()}";
    }

    protected override void OnNavigatedFrom(NavigationEventArgs e) => App.Shell.PropertyChanged -= OnShell;
    private void OnShell(object? s, PropertyChangedEventArgs e)
    {
        if (e.PropertyName is nameof(Services.Shell.App) or nameof(Services.Shell.Player)) ShowDevices();
        if (e.PropertyName == nameof(Services.Shell.Updates)) ShowUpdates();
    }

    private void ShowDevices()
    {
        var devices = App.Shell.App?.Devices ?? [];
        filling = true;
        Devices.ItemsSource = devices;
        Devices.SelectedItem = devices.FirstOrDefault(d => d.Id == App.Shell.Player?.DeviceId);
        filling = false;
    }

    private void OnDevice(object sender, SelectionChangedEventArgs e)
    {
        if (!filling && Devices.SelectedItem is OutputDevice d && d.Id != App.Shell.Player?.DeviceId) App.Shell.Run("devices.select", new { id = d.Id });
    }

    private void OnLook(object sender, SelectionChangedEventArgs e)
    {
        if (filling) return;
        App.Window.Settings.Look = LookChoice.SelectedIndex == 1 ? "Fidelis" : "Native";
        App.Window.Settings.Save();
        Styles.IsEnabled = LookChoice.SelectedIndex == 1;
        App.Window.ApplyLook();
    }

    private void OnStyle(object sender, SelectionChangedEventArgs e)
    {
        if (Styles.SelectedItem is not ThemeStyleInfo s) return;
        StyleBlurb.Text = s.Blurb;
        if (filling) return;
        App.Window.Settings.FidelisStyle = s.Name;
        App.Window.Settings.Save();
        App.Window.ApplyLook();
    }

    private void ShowUpdates()
    {
        UpdateStatus.Text = App.Shell.Updates switch
        {
            UpdateChecking => "Checking…",
            UpdateUpToDate u => $"Up to date ({u.Version})",
            UpdateAvailable a => "An update is available" + (a.Release.TryGetProperty("version", out var v) ? $": {v.GetString()}" : ""),
            UpdateDownloading d => $"Downloading {d.Percent} %",
            UpdateFailed f => f.Message,
            _ => "",
        };
        InstallButton.Visibility = App.Shell.Updates is UpdateAvailable ? Visibility.Visible : Visibility.Collapsed;
    }

    private void OnCheck(object sender, RoutedEventArgs e) => App.Shell.Run("updates.check");
    private void OnInstall(object sender, RoutedEventArgs e) => App.Shell.Run("updates.install");
}
