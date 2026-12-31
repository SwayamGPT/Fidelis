using System.Text.Json;
using Fidelis.Core;
using Fidelis.WinUI.Pages;
using Fidelis.WinUI.Services;
using Microsoft.UI.Input;
using Microsoft.UI.Windowing;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Windows.System;

namespace Fidelis.WinUI;

public sealed partial class MainWindow : Window
{
    private Shell? shell;
    private MediaControls? media;
    public UiSettings Settings { get; } = UiSettings.Load();
    private bool seeking;

    public MainWindow()
    {
        InitializeComponent();
        ExtendsContentIntoTitleBar = true;
        SetTitleBar(TitleBar);
        AppWindow.SetIcon(Path.Combine(AppContext.BaseDirectory, "Assets", "fidelis.ico"));
        RestorePlacement();
        // Closing the update banner is "Later".
        UpdateBar.CloseButtonClick += (_, _) => shell?.Run("updates.dismiss");
        Closed += async (_, _) => { SavePlacement(); if (shell is not null) await shell.StopAsync(); };
        Seek.AddHandler(UIElement.PointerPressedEvent, new PointerEventHandler((_, _) => seeking = true), true);
        Seek.AddHandler(UIElement.PointerReleasedEvent, new PointerEventHandler((_, _) => CommitSeek()), true);
        Seek.AddHandler(UIElement.PointerCaptureLostEvent, new PointerEventHandler((_, _) => CommitSeek()), true);
        Root.KeyDown += OnKey;
    }

    public void Attach(Shell s)
    {
        shell = s;
        media = new MediaControls(s);
        s.PropertyChanged += (_, e) =>
        {
            switch (e.PropertyName)
            {
                case nameof(Shell.Player): ShowPlayer(); FollowAlbumAccent(); break;
                case nameof(Shell.Position): ShowPosition(); break;
                case nameof(Shell.Notice): ShowNotice(); break;
                case nameof(Shell.Updates): ShowUpdateBar(); break;
                case nameof(Shell.App) or nameof(Shell.SpotifyPlayback): ShowSpotify(); break;
                case nameof(Shell.Acquire): ShowAcquireMessage(); break;
            }
        };
        ApplyLook();
        Nav.SelectedItem = Nav.MenuItems.OfType<NavigationViewItem>().First(i => (string)i.Tag == "library");
    }

    public void BringToFront() { if (AppWindow.Presenter is OverlappedPresenter p && p.State == OverlappedPresenterState.Minimized) p.Restore(); Activate(); }

    // ---- look ----------------------------------------------------------------------------------------------

    /// <summary>The playing cover's accent, when the accent follows the album.</summary>
    private int? albumAccent;
    private Microsoft.UI.Xaml.Media.Animation.TransitionCollection? defaultTransitions;
    private string? accentFor;

    public async void ApplyLook()
    {
        var st = Settings;
        var systemDark = Application.Current.RequestedTheme == ApplicationTheme.Dark;
        var dark = st.Mode switch { "Light" => false, "Dark" => true, _ => systemDark };
        var theme = st.Mode switch { "Light" => ElementTheme.Light, "Dark" => ElementTheme.Dark, _ => ElementTheme.Default };
        int? accent = st.AccentMode switch { "Custom" => st.CustomAccent, "Album" => albumAccent, _ => null };
        // Reduce motion: pages change without their slide-in transition.
        defaultTransitions ??= Pages.ContentTransitions ?? new Microsoft.UI.Xaml.Media.Animation.TransitionCollection();
        Pages.ContentTransitions = st.ReduceMotion ? new Microsoft.UI.Xaml.Media.Animation.TransitionCollection() : defaultTransitions;
        if (st.Look == "Fidelis" && shell is not null)
        {
            var json = await shell.AskAsync("theme.colors", new { style = st.FidelisStyle, dark });
            if (json is not null) { Look.ApplyFidelis(this, Root, BridgeJson.Read<ThemeColors>(System.Text.Json.JsonDocument.Parse(json).RootElement), dark, accent); return; }
        }
        Look.ApplyNative(this, Root, theme, st.ReduceTransparency, accent);
    }

    /// <summary>With the accent following the album, a new cover recolours the app.</summary>
    private async void FollowAlbumAccent()
    {
        if (Settings.AccentMode != "Album") return;
        var t = shell?.Player?.Current;
        if (t is null || t.Streamed || t.Key == accentFor) return;
        accentFor = t.Key;
        var art = await Covers.Track(t.Key);
        if (accentFor != t.Key) return;
        albumAccent = art?.Accent;
        ApplyLook();
    }

    // ---- navigation ----------------------------------------------------------------------------------------

    private void OnNavigate(NavigationView sender, NavigationViewSelectionChangedEventArgs args)
    {
        var tag = args.IsSettingsSelected ? "settings" : (args.SelectedItem as NavigationViewItem)?.Tag as string;
        Navigate(tag);
    }

    /// <summary>Goes to a page as if its navigation item were clicked (selects it too).</summary>
    public void Go(string tag) => Select(tag);

    public void Navigate(string? tag)
    {
        switch (tag)
        {
            case "now": Pages.Navigate(typeof(NowPlayingPage)); break;
            case "library": Pages.Navigate(typeof(LibraryPage)); break;
            case "settings": Pages.Navigate(typeof(SettingsPage)); break;
            case "dj": Pages.Navigate(typeof(DjPage)); break;
            case "search": Pages.Navigate(typeof(SearchPage)); break;
            case "downloads": Pages.Navigate(typeof(DownloadsPage)); break;
            case "spotify": Pages.Navigate(typeof(SpotifyPage)); break;
            case "playlists": Pages.Navigate(typeof(PlaylistsPage)); break;
            case "sound": Pages.Navigate(typeof(SoundPage)); break;
            case "network": Pages.Navigate(typeof(NetworkPage)); break;
            case "torrents": Pages.Navigate(typeof(TorrentsPage)); break;
            case null: break;
            default:
                var item = Nav.MenuItems.OfType<NavigationViewItem>().FirstOrDefault(i => (string)i.Tag == tag);
                Pages.Navigate(typeof(PlaceholderPage), item?.Content as string ?? tag);
                break;
        }
    }

    private void Select(string tag)
    {
        if (tag == "settings") { Nav.SelectedItem = Nav.SettingsItem; return; }
        Nav.SelectedItem = Nav.MenuItems.OfType<NavigationViewItem>().FirstOrDefault(i => (string)i.Tag == tag);
    }

    // ---- the player bar ------------------------------------------------------------------------------------

    private void ShowPlayer()
    {
        var p = shell?.Player;
        var t = p?.Current;
        BarTitle.Text = t?.Title ?? "Nothing playing";
        BarArtist.Text = t?.ArtistAlbum ?? "";
        BarBadge.Text = p?.Badge ?? "";
        BarDevice.Text = p?.DeviceName ?? "";
        var playing = p?.State == PlayState.PLAYING;
        PlayGlyph.Glyph = playing ? "\uE769" : "\uE768";
        ToolTipService.SetToolTip(PlayButton, playing ? "Pause (Space)" : "Play (Space)");
        ShuffleButton.IsChecked = p?.Shuffle ?? false;
        RepeatGlyph.Glyph = p?.Repeat == RepeatMode.ONE ? "\uE8ED" : "\uE8EE";
        RepeatButton.Opacity = p?.Repeat == RepeatMode.OFF || p is null ? 0.55 : 1.0;
        ToolTipService.SetToolTip(RepeatButton, $"Repeat: {(p?.Repeat ?? RepeatMode.OFF).ToString().ToLowerInvariant()}");
    }

    private void ShowPosition()
    {
        var pos = shell?.Position;
        if (pos is null) return;
        Seek.Maximum = Math.Max(1, pos.DurationMs);
        if (!seeking) Seek.Value = Math.Min(pos.PositionMs, Seek.Maximum);
        Elapsed.Text = Time(seeking ? (long)Seek.Value : pos.PositionMs);
        Total.Text = Time(pos.DurationMs);
    }

    private void CommitSeek()
    {
        if (!seeking) return;
        seeking = false;
        shell?.Run("player.seek", new { ms = (long)Seek.Value });
    }

    public static string Time(long ms) { var s = ms / 1000; return s >= 3600 ? $"{s / 3600}:{s / 60 % 60:00}:{s % 60:00}" : $"{s / 60}:{s % 60:00}"; }

    private void OnPlayPause(object sender, RoutedEventArgs e) => shell?.Run("player.toggle");
    private void OnNext(object sender, RoutedEventArgs e) => shell?.Run("player.next");
    private void OnPrevious(object sender, RoutedEventArgs e) => shell?.Run("player.previous");
    private void OnShuffle(object sender, RoutedEventArgs e) => shell?.Run("player.toggleShuffle");
    private void OnRepeat(object sender, RoutedEventArgs e)
    {
        var next = (shell?.Player?.Repeat ?? RepeatMode.OFF) switch { RepeatMode.OFF => RepeatMode.ALL, RepeatMode.ALL => RepeatMode.ONE, _ => RepeatMode.OFF };
        shell?.Run("player.setRepeat", new { mode = next.ToString() });
    }

    /// <summary>While Spotify plays, its own bar (attribution, link back) takes the player bar's place.</summary>
    private void ShowSpotify()
    {
        var p = shell?.SpotifyPlayback;
        var on = shell?.App?.Session == Session.SPOTIFY && p?.Item is not null;
        SpotifyBar.Visibility = on ? Visibility.Visible : Visibility.Collapsed;
        LocalBar.Visibility = on ? Visibility.Collapsed : Visibility.Visible;
        if (on) SpotifyBar.Show(p!);
    }

    /// <summary>A message from downloads (imported, failed): shown once, then dismissed in the core.</summary>
    private void ShowAcquireMessage()
    {
        if (shell?.Acquire?.Message is not { } m) return;
        shell.Inform(m);
        shell.Run("acquire.dismissMessage");
    }

    private void ShowUpdateBar()
    {
        static string Version(JsonElement r) => r.TryGetProperty("version", out var v) ? v.GetString() ?? "" : "";
        var (text, install) = shell?.Updates switch
        {
            UpdateAvailable a => ($"Fidelis {Version(a.Release)} is available", true),
            UpdateDownloading d => ($"Downloading Fidelis {Version(d.Release)}… {d.Percent}%", false),
            UpdateFailed f => (f.Message, false),
            _ => ((string?)null, false),
        };
        UpdateBar.IsOpen = text is not null;
        UpdateBar.Message = text ?? "";
        UpdateBar.Severity = shell?.Updates is UpdateFailed ? InfoBarSeverity.Warning : InfoBarSeverity.Informational;
        UpdateInstall.Visibility = install ? Visibility.Visible : Visibility.Collapsed;
        UpdateBar.IsClosable = shell?.Updates is UpdateAvailable or UpdateFailed;
    }

    private void OnUpdateInstall(object sender, RoutedEventArgs e) => shell?.Run("updates.install");

    private void ShowNotice()
    {
        NoticeBar.Message = shell?.Notice ?? "";
        NoticeBar.Severity = shell?.NoticeIsInfo == true ? InfoBarSeverity.Informational : InfoBarSeverity.Warning;
        NoticeBar.IsOpen = !string.IsNullOrEmpty(shell?.Notice);
    }

    // ---- keyboard: Space play/pause, Ctrl+Left/Right previous/next, Ctrl+F search, Ctrl+L library, Ctrl+, settings.
    // Never while typing in a text field. (No volume keys: volume is the DAC's, so playback stays bit-perfect.)

    private void OnKey(object sender, KeyRoutedEventArgs e)
    {
        if (e.OriginalSource is TextBox or AutoSuggestBox or PasswordBox) return;
        var ctrl = InputKeyboardSource.GetKeyStateForCurrentThread(VirtualKey.Control).HasFlag(Windows.UI.Core.CoreVirtualKeyStates.Down);
        switch (e.Key)
        {
            case VirtualKey.Space when !ctrl: shell?.Run("player.toggle"); e.Handled = true; break;
            case VirtualKey.Right when ctrl: shell?.Run("player.next"); e.Handled = true; break;
            case VirtualKey.Left when ctrl: shell?.Run("player.previous"); e.Handled = true; break;
            case VirtualKey.F when ctrl: Select("search"); e.Handled = true; break;
            case VirtualKey.L when ctrl: Select("library"); e.Handled = true; break;
            case (VirtualKey)188 when ctrl: Select("settings"); e.Handled = true; break; // Ctrl+,
        }
    }

    // ---- window size and position, restored at the next start (if still on a connected screen) ------------

    private void RestorePlacement()
    {
        var s = Settings;
        // Never larger than the screen's work area (a first start on a small screen used to run off its edges).
        var area = DisplayArea.GetFromWindowId(AppWindow.Id, DisplayAreaFallback.Primary).WorkArea;
        var w = Math.Min(Math.Clamp(s.Width, 720, 7680), Math.Max(720, area.Width - 32));
        var h = Math.Min(Math.Clamp(s.Height, 520, 4320), Math.Max(520, area.Height - 32));
        AppWindow.Resize(new Windows.Graphics.SizeInt32(w, h));
        if (s.X is int x && s.Y is int y && DisplayArea.GetFromPoint(new Windows.Graphics.PointInt32(x + 40, y + 20), DisplayAreaFallback.None) is not null)
            AppWindow.Move(new Windows.Graphics.PointInt32(x, y));
        else AppWindow.Move(new Windows.Graphics.PointInt32(area.X + (area.Width - w) / 2, area.Y + (area.Height - h) / 2));
        if (AppWindow.Presenter is OverlappedPresenter p)
        {
            p.PreferredMinimumWidth = 720; p.PreferredMinimumHeight = 520;
            if (s.Maximized) p.Maximize();
        }
    }

    private void SavePlacement()
    {
        var max = AppWindow.Presenter is OverlappedPresenter { State: OverlappedPresenterState.Maximized };
        Settings.Maximized = max;
        if (!max) { Settings.X = AppWindow.Position.X; Settings.Y = AppWindow.Position.Y; Settings.Width = AppWindow.Size.Width; Settings.Height = AppWindow.Size.Height; }
        Settings.Save();
    }
}
