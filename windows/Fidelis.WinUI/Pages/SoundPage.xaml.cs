using System.ComponentModel;
using System.Globalization;
using Fidelis.Core;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Navigation;

namespace Fidelis.WinUI.Pages;

/// <summary>Sound: processing for the output device. Off is the bit-perfect path; on is labelled everywhere.</summary>
public sealed partial class SoundPage : Page
{
    private static readonly CultureInfo Inv = CultureInfo.InvariantCulture;
    private SoundOptions? options;
    private bool filling;
    private double[] gains = new double[10];
    private readonly List<Slider> bandSliders = [];

    public SoundPage() { InitializeComponent(); }

    protected override async void OnNavigatedTo(NavigationEventArgs e)
    {
        App.Shell.PropertyChanged += OnShell;
        var json = await App.Shell.AskAsync("sound.options");
        if (json is not null) { options = BridgeJson.Read<SoundOptions>(System.Text.Json.JsonDocument.Parse(json).RootElement); BuildFixed(); }
        Show();
    }
    protected override void OnNavigatedFrom(NavigationEventArgs e) => App.Shell.PropertyChanged -= OnShell;
    private void OnShell(object? s, PropertyChangedEventArgs e) { if (e.PropertyName == nameof(Services.Shell.Sound)) Show(); }

    private static Brush Res(string key) => (Brush)Application.Current.Resources[key];
    private static string RateLabel(int? r) => r is { } v ? (v % 1000 == 0 ? $"{v / 1000} kHz" : (v / 1000.0).ToString("0.0", Inv) + " kHz") : "Source rate (no resampling)";
    private static string Db(double v, string fmt = "+0.0;-0.0;0.0") => v.ToString(fmt, Inv) + " dB";

    /// <summary>The parts that never change: choices and the band sliders.</summary>
    private void BuildFixed()
    {
        if (options is null) return;
        filling = true;
        Rate.ItemsSource = options.OutputRates.Select(RateLabel).ToList();
        Quality.ItemsSource = options.Qualities; Normalize.ItemsSource = options.Normalize; Channels.ItemsSource = options.ChannelMaps;
        GraphicPresets.Children.Clear();
        foreach (var p in options.GraphicPresets)
        {
            var b = new Button { Content = p.Name };
            b.Click += (_, _) => { gains = [.. p.Gains]; ApplyGraphic(true); };
            GraphicPresets.Children.Add(b);
        }
        Bands.Children.Clear(); Bands.ColumnDefinitions.Clear(); bandSliders.Clear();
        Bands.RowDefinitions.Add(new RowDefinition { Height = new GridLength(1, GridUnitType.Star) });
        Bands.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        Bands.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        for (var i = 0; i < options.Bands.Count; i++)
        {
            Bands.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(56) });
            var f = options.Bands[i];
            var label = f >= 1000 ? $"{(int)(f / 1000)} kHz" : $"{(int)f} Hz";
            var s = new Slider
            {
                Orientation = Orientation.Vertical, Minimum = -options.MaxBandDb, Maximum = options.MaxBandDb, StepFrequency = 0.5,
                HorizontalAlignment = HorizontalAlignment.Center, IsThumbToolTipEnabled = true, Tag = i,
            };
            Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(s, label);
            var value = new TextBlock { HorizontalAlignment = HorizontalAlignment.Center, Style = (Style)Application.Current.Resources["CaptionTextBlockStyle"] };
            s.ValueChanged += (_, e) => value.Text = e.NewValue.ToString("+0.0;-0.0;0.0", Inv);
            // Applied when let go (not on every step of a drag), as the old page.
            s.PointerCaptureLost += (_, _) => OnBand(s);
            s.KeyUp += (_, _) => OnBand(s);
            Grid.SetColumn(s, i); Bands.Children.Add(s);
            Grid.SetColumn(value, i); Grid.SetRow(value, 1); Bands.Children.Add(value);
            var name = new TextBlock { Text = label, HorizontalAlignment = HorizontalAlignment.Center, Style = (Style)Application.Current.Resources["CaptionTextBlockStyle"], Foreground = Res("TextFillColorSecondaryBrush") };
            Grid.SetColumn(name, i); Grid.SetRow(name, 2); Bands.Children.Add(name);
            bandSliders.Add(s);
        }
        filling = false;
    }

    private void Show()
    {
        var v = App.Shell.Sound;
        if (v is null || options is null) return;
        var s = v.Settings;
        filling = true;
        try
        {
            DeviceName.Text = v.Device ?? "No output device";
            Processing.IsOn = s.Enabled; Processing.IsEnabled = v.CanChange;
            PathState.Text = v.Active ? "DSP on: output is processed (EQ/resampling) and is not bit-perfect" : "DSP off: bit-perfect path";
            PathState.Foreground = Res(v.Active ? "SystemFillColorCautionBrush" : "SystemFillColorSuccessBrush");

            // Graphic EQ
            GraphicOn.IsOn = s.Enabled && v.GraphicGains is not null;
            if (v.GraphicGains is { } g) gains = [.. g];
            for (var i = 0; i < bandSliders.Count; i++) bandSliders[i].Value = gains[i];
            ImportedNote.Text = v.Imported ? $"An imported preset ({s.Preset?.Name}) is active; switching the equaliser on replaces it." : "";
            ImportedNote.Visibility = v.Imported ? Visibility.Visible : Visibility.Collapsed;
            var pre = v.GraphicGains is not null ? s.Preset?.PreampDb ?? 0 : 0;
            GraphicPreamp.Text = pre < 0 ? $"Preamp {pre.ToString("0.0", Inv)} dB (automatic, prevents clipping)" : "Preamp 0 dB";

            // Parametric presets
            var names = new List<string> { "No EQ" };
            names.AddRange(v.Presets);
            Presets.ItemsSource = names;
            Presets.SelectedIndex = v.Imported && s.Preset is { } p0 ? Math.Max(0, names.IndexOf(p0.Name)) : 0;
            DeletePreset.Visibility = v.Imported ? Visibility.Visible : Visibility.Collapsed;
            PresetDetail.Visibility = v.Imported ? Visibility.Visible : Visibility.Collapsed;
            Filters.Children.Clear();
            if (v.Imported && s.Preset is { } p)
            {
                Preamp.Value = p.PreampDb;
                Preamp.Header = $"Preamp {Db(p.PreampDb)}";
                ClipWarning.Text = v.MaxBoostDb > 0 && p.PreampDb > -v.MaxBoostDb
                    ? $"Filters boost up to {v.MaxBoostDb.ToString("0.0", Inv)} dB: a preamp of {(-v.MaxBoostDb).ToString("0.0", Inv)} dB or lower avoids clipping." : "";
                for (var i = 0; i < p.Filters.Count; i++)
                {
                    var f = p.Filters[i];
                    var index = i;
                    var c = new CheckBox
                    {
                        IsChecked = f.Enabled,
                        Content = $"{i + 1}. {f.Type.ToString().ToLowerInvariant().Replace('_', ' ')}  {f.Frequency.ToString("0", Inv)} Hz  {Db(f.GainDb)}  Q {f.Q.ToString("0.00", Inv)}",
                    };
                    c.Click += (_, _) => App.Shell.Run("sound.set", new { filter = new { index, on = c.IsChecked == true } });
                    Filters.Children.Add(c);
                }
            }

            Rate.SelectedIndex = Math.Max(0, options.OutputRates.ToList().IndexOf(s.OutputRate));
            Quality.SelectedItem = options.Qualities.FirstOrDefault(q => q.Name == s.Quality);
            Normalize.SelectedItem = options.Normalize.FirstOrDefault(q => q.Name == s.Normalize);
            Channels.SelectedItem = options.ChannelMaps.FirstOrDefault(q => q.Name == s.ChannelMap);
            Dither.IsChecked = s.Dither; Shaped.IsChecked = s.DitherKind == "SHAPED"; Limiter.IsChecked = s.Limiter;
            foreach (var c in new Control[] { GraphicOn, Presets, Rate, Quality, Normalize, Channels, Dither, Shaped, Limiter }) c.IsEnabled = v.CanChange;
        }
        finally { filling = false; }
    }

    private void Set(object patch) { if (!filling) App.Shell.Run("sound.set", patch); }

    private void OnProcessing(object sender, RoutedEventArgs e) => Set(new { enabled = Processing.IsOn });
    private void OnGraphicOn(object sender, RoutedEventArgs e) { if (!filling) ApplyGraphic(GraphicOn.IsOn); }
    private void OnBand(Slider s) { if (filling) return; gains[(int)s.Tag] = s.Value; ApplyGraphic(true); }
    private void OnGraphicReset(object sender, RoutedEventArgs e) { gains = new double[gains.Length]; ApplyGraphic(GraphicOn.IsOn); }
    private void ApplyGraphic(bool on) => App.Shell.Run("sound.graphic", new { gains, on });

    private void OnPreset(object sender, SelectionChangedEventArgs e)
    {
        if (filling || Presets.SelectedItem is not string name) return;
        if (name == "No EQ") Set(new Dictionary<string, object?> { ["preset"] = null });
        else Set(new { preset = name, enabled = true });
    }
    private void OnDeletePreset(object sender, RoutedEventArgs e) { if (App.Shell.Sound?.Settings.Preset?.Name is { } n) App.Shell.Run("sound.deletePreset", new { name = n }); }
    private void OnPreampDone(object sender, PointerRoutedEventArgs e) => Set(new { preampDb = Preamp.Value });
    private void OnPreampKey(object sender, KeyRoutedEventArgs e) => Set(new { preampDb = Preamp.Value });

    private async void OnImport(object sender, RoutedEventArgs e)
    {
        var picker = new Windows.Storage.Pickers.FileOpenPicker();
        picker.FileTypeFilter.Add(".txt");
        WinRT.Interop.InitializeWithWindow.Initialize(picker, WinRT.Interop.WindowNative.GetWindowHandle(App.Window));
        var file = await picker.PickSingleFileAsync();
        if (file is null) return;
        if (await App.Shell.AskAsync("sound.importAutoEq", new { path = file.Path }) is { } note) App.Shell.Inform(note);
    }

    private void OnRate(object sender, SelectionChangedEventArgs e)
    {
        if (filling || options is null || Rate.SelectedIndex < 0) return;
        Set(new Dictionary<string, object?> { ["outputRate"] = options.OutputRates[Rate.SelectedIndex] });
    }
    private void OnQuality(object sender, SelectionChangedEventArgs e) { if (Quality.SelectedItem is Choice c) Set(new { quality = c.Name }); }
    private void OnNormalize(object sender, SelectionChangedEventArgs e) { if (Normalize.SelectedItem is Choice c) Set(new { normalize = c.Name }); }
    private void OnChannels(object sender, SelectionChangedEventArgs e) { if (Channels.SelectedItem is Choice c) Set(new { channelMap = c.Name }); }
    private void OnDither(object sender, RoutedEventArgs e) => Set(new { dither = Dither.IsChecked == true });
    private void OnShaped(object sender, RoutedEventArgs e) => Set(new { ditherKind = Shaped.IsChecked == true ? "SHAPED" : "TPDF" });
    private void OnLimiter(object sender, RoutedEventArgs e) => Set(new { limiter = Limiter.IsChecked == true });
}
