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
        ShowDevices(); ShowUpdates(); ShowAppearanceExtras();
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

    private static readonly int[] Swatches = [unchecked((int)0xFFE0A050), unchecked((int)0xFFE5484D), unchecked((int)0xFFF76B15), unchecked((int)0xFFFFC53D),
        unchecked((int)0xFF46A758), unchecked((int)0xFF12A594), unchecked((int)0xFF00A2C7), unchecked((int)0xFF3E63DD), unchecked((int)0xFF8E4EC6), unchecked((int)0xFFD6409F)];

    /// <summary>Light or dark, the accent colour, reduce motion and transparency (both looks).</summary>
    private void ShowAppearanceExtras()
    {
        var st = App.Window.Settings;
        void Save() { st.Save(); App.Window.ApplyLook(); }
        AppearanceExtras.Children.Clear();
        AppearanceExtras.Children.Add(Services.Rows.Row("Light or dark", null,
            Services.Rows.Choice(st.Mode, ["System", "Light", "Dark"], m => m == "System" ? "As Windows" : m, m => { st.Mode = m; Save(); }), "settings-mode"));
        AppearanceExtras.Children.Add(Services.Rows.Row("Accent colour", null,
            Services.Rows.Choice(st.AccentMode, ["Album", "Theme", "Custom"], m => m switch { "Album" => "Album art", "Theme" => st.Look == "Fidelis" ? "Theme" : "Windows", _ => "Custom" },
                m => { st.AccentMode = m; Save(); ShowAppearanceExtras(); }), "settings-accent"));
        if (st.AccentMode == "Custom")
        {
            var row = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8 };
            foreach (var c in Swatches)
            {
                var chosen = (c & 0xFFFFFF) == (st.CustomAccent & 0xFFFFFF);
                var b = new Button
                {
                    Width = 28, Height = 28, Padding = new Thickness(0), CornerRadius = new CornerRadius(14),
                    Background = new Microsoft.UI.Xaml.Media.SolidColorBrush(Services.Look.Argb(c)),
                    BorderThickness = new Thickness(chosen ? 3 : 0), BorderBrush = Services.Rows.Res("TextFillColorPrimaryBrush"),
                };
                Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(b, $"#{c & 0xFFFFFF:X6}");
                var colour = c;
                b.Click += (_, _) => { st.CustomAccent = colour; Save(); ShowAppearanceExtras(); };
                row.Children.Add(b);
            }
            AppearanceExtras.Children.Add(row);
        }
        AppearanceExtras.Children.Add(Services.Rows.Row("Reduce motion", "Pages change without their slide-in animation.",
            Services.Rows.Switch(st.ReduceMotion, v => { st.ReduceMotion = v; Save(); })));
        AppearanceExtras.Children.Add(Services.Rows.Row("Reduce transparency", "Solid panels instead of Mica. Lighter on older graphics cards.",
            Services.Rows.Switch(st.ReduceTransparency, v => { st.ReduceTransparency = v; Save(); })));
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
