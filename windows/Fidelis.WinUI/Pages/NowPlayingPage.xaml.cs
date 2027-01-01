using System.Collections.ObjectModel;
using System.ComponentModel;
using Fidelis.Core;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Navigation;

namespace Fidelis.WinUI.Pages;

public sealed partial class NowPlayingPage : Page
{
    private readonly ObservableCollection<Track> queue = [];
    private List<string> shownKeys = [];

    public NowPlayingPage()
    {
        InitializeComponent();
        QueueList.ItemsSource = queue;
    }

    protected override void OnNavigatedTo(NavigationEventArgs e) { App.Shell.PropertyChanged += OnShell; BuildSleepMenu(); Show(); ShowReadout(); }
    protected override void OnNavigatedFrom(NavigationEventArgs e) => App.Shell.PropertyChanged -= OnShell;
    private void OnShell(object? s, PropertyChangedEventArgs e)
    {
        switch (e.PropertyName)
        {
            case nameof(Services.Shell.Player): Show(); break;
            case nameof(Services.Shell.NowPlaying): ShowReadout(); break;
            case nameof(Services.Shell.Position): ShowLyricsPosition(); break;
        }
    }

    private string? shownTrack;

    private async Task ShowFavouriteAsync(string key)
    {
        var on = await App.Shell.AskBoolAsync("favourite.get", new { key }) == true;
        if (key != shownTrack) return;
        Favourite.IsChecked = on;
        Favourite.Content = on ? "♥ Favourite" : "♡ Favourite";
    }

    private async void OnFavourite(object sender, RoutedEventArgs e)
    {
        if (shownTrack is not { } key) return;
        if (App.Shell.Player?.Current is { Streamed: true } s && s.Key == key)
        {
            // A streamed song: liking it saves it; it joins Favourites once downloaded and imported.
            if (Favourite.Content as string == "♥ Favourite") { Favourite.IsChecked = true; return; }
            if (await App.Shell.AskBoolAsync("favourite.toggle", new { key }) == true)
            {
                Favourite.IsChecked = true; Favourite.Content = "♥ Favourite";
                App.Shell.Inform($"Saving {s.Title}: it joins Favourites once downloaded.");
            }
            return;
        }
        await App.Shell.AskBoolAsync("favourite.toggle", new { key });
        await ShowFavouriteAsync(key);
    }

    private async void OnAddToPlaylist(object sender, RoutedEventArgs e)
    {
        if (shownTrack is { } key) await Services.PlaylistPicker.AddAsync(XamlRoot, [key], streamed: App.Shell.Player?.Current is { Streamed: true });
    }

    private void Show()
    {
        var p = App.Shell.Player;
        var t = p?.Current;
        TrackTitle.Text = t?.Title ?? "Nothing playing";
        TrackArtist.Text = t is null ? "Pick an album from your library, or find one on Soulseek." : t.ArtistAlbum;
        BrowseLibrary.Visibility = t is null ? Visibility.Visible : Visibility.Collapsed;
        TrackFormat.Text = t is null ? "" : $"{t.Codec} {t.Format}" + (t.Streamed ? " · streamed" : "");
        if (t?.Key != shownTrack)
        {
            shownTrack = t?.Key;
            Cover.Source = null;
            if (t is not null && !t.Streamed) { Services.Covers.Into(Cover, Services.Covers.Track(t.Key), 560); _ = ShowFavouriteAsync(t.Key); }
            else if (t is not null) { Favourite.IsChecked = false; Favourite.Content = "♡ Favourite"; }
            // Favourites and playlists hold library tracks: a streamed song is saved first, then joins them.
            TrackActions.Visibility = t is not null ? Visibility.Visible : Visibility.Collapsed;
            _ = LoadLyricsAsync(t);
            renderers = null; castNote = null; ShowCast();
        }
        Badge.Text = p?.Badge ?? "No output";
        SleepButton.Content = p?.SleepAt is { } at ? $"Sleep in {Math.Max(0, (at - DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()) / 60_000) + 1} min"
            : p?.SleepAtTrackEnd == true ? "Sleep after this track" : "Sleep timer";
        ErrorBar.Message = p?.Error ?? "";
        ErrorBar.IsOpen = !string.IsNullOrEmpty(p?.Error);
        RetryButton.Visibility = p?.State is PlayState.RETRY_REQUIRED or PlayState.SOURCE_UNAVAILABLE ? Visibility.Visible : Visibility.Collapsed;
        // The queue after the playing track (reordering applies to the whole queue, by key).
        var items = p is null ? [] : p.Queue.Skip(Math.Max(0, p.Index + 1)).ToList();
        var auto = p?.Autoplay ?? new Dictionary<string, string>();
        var fromAutoplay = items.Count(i => auto.ContainsKey(i.Key));
        QueueHeader.Text = items.Count == 0 ? "Queue · empty" : $"Queue · {items.Count} next" + (fromAutoplay > 0 ? $" ({fromAutoplay} from Autoplay)" : "");
        var keys = items.Select(i => auto.TryGetValue(i.Key, out var why) ? i.Key + "\u0000" + why : i.Key).ToList();
        if (keys.SequenceEqual(shownKeys)) return;
        shownKeys = keys;
        queue.Clear();
        // Autoplay's songs say so, and why they were picked.
        foreach (var i in items) queue.Add(auto.TryGetValue(i.Key, out var why) ? i with { Artist = $"Autoplay · {i.Artist} · {why}" } : i);
    }

    private int QueueIndexOf(string key)
    {
        var q = App.Shell.Player?.Queue;
        if (q is null) return -1;
        for (var i = 0; i < q.Count; i++) if (q[i].Key == key) return i;
        return -1;
    }

    private void OnQueueClick(object sender, ItemClickEventArgs e)
    {
        if (e.ClickedItem is Track t && QueueIndexOf(t.Key) is var i and >= 0) App.Shell.Run("player.jumpTo", new { index = i });
    }

    private void OnRemove(object sender, RoutedEventArgs e)
    {
        if ((sender as FrameworkElement)?.Tag is string key && QueueIndexOf(key) is var i and >= 0) App.Shell.Run("player.removeFromQueue", new { index = i });
    }

    /// <summary>Drag-to-reorder: the moved track's new place, as a move in the whole queue.</summary>
    private void OnReordered(ListViewBase sender, DragItemsCompletedEventArgs args)
    {
        if (args.Items.FirstOrDefault() is not Track moved || App.Shell.Player is not { } p) return;
        var to = queue.IndexOf(moved);
        var from = QueueIndexOf(moved.Key);
        if (to < 0 || from < 0) return;
        var target = p.Index + 1 + to;
        if (target != from) App.Shell.Run("player.moveInQueue", new { from, to = target });
        shownKeys = []; // the engine's queue is the truth: redraw from the next state
    }

    private void OnBrowse(object sender, RoutedEventArgs e) => App.Window.Go("library");
    private void OnRetry(object sender, RoutedEventArgs e) => App.Shell.Run("player.retryStream");

    private static Microsoft.UI.Xaml.Media.Brush Res(string k) => Services.Rows.Res(k);
    private static Style Caption => Services.Rows.Style("CaptionTextBlockStyle");
    private static Visibility Vis(bool b) => b ? Visibility.Visible : Visibility.Collapsed;

    // ---- the readout ------------------------------------------------------------------------------------------

    private bool pathOpen;

    private void OnReadoutTapped(object sender, Microsoft.UI.Xaml.Input.TappedRoutedEventArgs e) { pathOpen = !pathOpen; ShowReadout(); }

    private static Border Pill(string text, string brush)
    {
        var b = new Border { CornerRadius = new CornerRadius(12), Padding = new Thickness(10, 3, 10, 3), BorderThickness = new Thickness(1), BorderBrush = Res(brush) };
        b.Child = new TextBlock { Text = text, Foreground = Res(brush), Style = Caption };
        return b;
    }

    private void ShowReadout()
    {
        var n = App.Shell.NowPlaying;
        var technical = App.Window.Settings.ShowTechnical;
        SourceText.Text = n?.Source ?? "—";
        Device.Text = n?.Device ?? App.Shell.Player?.DeviceName ?? "No device";
        OutputFormat.Text = n?.OutputFormat ?? "";
        OutputFormat.Visibility = Vis(n?.OutputFormat is not null);
        var colour = n?.Verdict switch { "verified" => "SystemFillColorSuccessBrush", "problem" => "SystemFillColorCriticalBrush", "ok" => "SystemFillColorCautionBrush", _ => "TextFillColorSecondaryBrush" };
        Badge.Foreground = Res(colour); BadgePill.BorderBrush = Res(colour);
        while (Pills.Children.Count > 1) Pills.Children.RemoveAt(1);
        if (n is not null)
        {
            if (n.Md5Verified) Pills.Children.Add(Pill("MD5 ✓", "SystemFillColorSuccessBrush"));
            if (n.DspActive) Pills.Children.Add(Pill("DSP", "SystemFillColorCautionBrush"));
            if (technical && n.Underruns > 0) Pills.Children.Add(Pill($"underruns {n.Underruns}", "SystemFillColorCautionBrush"));
        }
        Notes.Children.Clear();
        if (n is not null)
        {
            if (!technical && n.Summary is { } sum) Notes.Children.Add(new TextBlock { Text = sum, Style = Caption, Foreground = Res("TextFillColorSecondaryBrush"), TextWrapping = TextWrapping.Wrap });
            if (technical) foreach (var t in n.Notes)
                Notes.Children.Add(new TextBlock { Text = "• " + t, Style = Caption, TextWrapping = TextWrapping.Wrap, Foreground = Res(n.NotesAreProblems ? "SystemFillColorCriticalBrush" : "TextFillColorSecondaryBrush") });
        }
        PathHint.Visibility = Vis(technical && !pathOpen);
        PathPanel.Visibility = Vis(technical && pathOpen);
        PathPanel.Children.Clear();
        if (technical && pathOpen && n is not null)
        {
            if (n.PipelineSummary is { } ps)
            {
                PathPanel.Children.Add(new TextBlock { Text = "PIPELINE", Style = Caption, Foreground = Res("TextFillColorTertiaryBrush"), Margin = new Thickness(0, 8, 0, 0) });
                PathPanel.Children.Add(new TextBlock { Text = ps, TextWrapping = TextWrapping.Wrap, Foreground = Res(colour) });
                foreach (var c in n.Checks)
                    PathPanel.Children.Add(new TextBlock { Text = $"{c.Mark} {c.Text}", Style = Caption, TextWrapping = TextWrapping.Wrap,
                        Foreground = Res(c.State switch { "verified" => "SystemFillColorSuccessBrush", "failed" => "SystemFillColorCriticalBrush", _ => "TextFillColorSecondaryBrush" }) });
                foreach (var np in n.NotProven) PathPanel.Children.Add(new TextBlock { Text = "Not proven: " + np, Style = Caption, TextWrapping = TextWrapping.Wrap, Foreground = Res("TextFillColorTertiaryBrush") });
            }
            PathPanel.Children.Add(new TextBlock { Text = "SIGNAL PATH", Style = Caption, Foreground = Res("TextFillColorTertiaryBrush"), Margin = new Thickness(0, 8, 0, 0) });
            foreach (var st in n.SignalPath)
            {
                var g = new Grid { ColumnSpacing = 8 };
                g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(110) });
                g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                g.Children.Add(new TextBlock { Text = st.Name, Style = Caption, FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
                    Foreground = Res(st.Ok switch { true => "SystemFillColorSuccessBrush", false => "SystemFillColorCriticalBrush", _ => "TextFillColorSecondaryBrush" }) });
                var d = new TextBlock { Text = st.Detail, Style = Caption, TextWrapping = TextWrapping.Wrap };
                Grid.SetColumn(d, 1); g.Children.Add(d);
                PathPanel.Children.Add(g);
            }
        }
        ShowStream(n?.Stream);
        ShowCast();
    }

    // ---- a streamed track ----------------------------------------------------------------------------------

    private bool streamInfo;

    private void ShowStream(StreamView? s)
    {
        StreamCard.Visibility = Vis(s is not null);
        StreamCard.Children.Clear();
        if (s is null) return;
        StreamCard.Children.Add(new TextBlock { Text = "STREAM", Style = Caption, Foreground = Res("TextFillColorTertiaryBrush") });
        StreamCard.Children.Add(new TextBlock { Text = s.Label, TextWrapping = TextWrapping.Wrap,
            Foreground = Res(s.State switch { "error" => "SystemFillColorCriticalBrush", "warning" => "SystemFillColorCautionBrush", _ => "TextFillColorPrimaryBrush" }) });
        if (s.Buffered is { } b) StreamCard.Children.Add(new TextBlock { Text = b, Style = Caption, Foreground = Res("TextFillColorTertiaryBrush") });
        if (s.Note is { } note) StreamCard.Children.Add(new TextBlock { Text = note, Style = Caption, Foreground = Res("TextFillColorTertiaryBrush"), TextWrapping = TextWrapping.Wrap });
        if (streamInfo) foreach (var i in s.Info) StreamCard.Children.Add(new TextBlock { Text = i, Style = Caption, Foreground = Res("TextFillColorTertiaryBrush") });
        var row = Services.Rows.Horizontal(Services.Rows.Button(streamInfo ? "Hide stream info" : "Stream info", () => { streamInfo = !streamInfo; ShowStream(App.Shell.NowPlaying?.Stream); }));
        if (s.CanRetry) row.Children.Add(Services.Rows.Button("Retry", () => App.Shell.Run("player.retryStream")));
        if (s.CanSave) row.Children.Add(Services.Rows.Button("Save to library", () => App.Shell.Run("stream.save")));
        StreamCard.Children.Add(row);
    }

    // ---- sleep timer ---------------------------------------------------------------------------------------

    private void BuildSleepMenu()
    {
        SleepMenu.Items.Clear();
        void Item(string text, object args) { var i = new MenuFlyoutItem { Text = text }; i.Click += (_, _) => App.Shell.Run("player.sleep", args); SleepMenu.Items.Add(i); }
        foreach (var m in new[] { 15, 30, 45, 60, 90 }) Item($"{m} minutes", new { minutes = m });
        Item("End of this track", new { endOfTrack = true });
        SleepMenu.Items.Add(new MenuFlyoutSeparator());
        Item("Cancel timer", new { });
    }

    // ---- lyrics --------------------------------------------------------------------------------------------

    private Lyrics? lyrics;
    private string? lyricsFor;
    private int shownLine = -2;

    private async Task LoadLyricsAsync(Track? t)
    {
        lyrics = null; lyricsFor = t?.Key; shownLine = -2;
        ShowLyricsCard("");
        if (t is null || t.Streamed) { LyricsCard.Children.Clear(); return; }
        ShowLyricsCard("Looking for lyrics…");
        var json = await App.Shell.AskQuietAsync("player.lyrics", new { key = t.Key });
        if (lyricsFor != t.Key) return;
        lyrics = string.IsNullOrEmpty(json) || json == "null" ? null : BridgeJson.Read<Lyrics>(System.Text.Json.JsonDocument.Parse(json).RootElement);
        var online = await App.Shell.AskBoolAsync("lyrics.online") == true;
        ShowLyricsCard(lyrics is null ? (online ? "No lyrics found for this track." : "No lyrics in the file or next to it.") : null, offerOnline: lyrics is null && !online);
    }

    private void ShowLyricsCard(string? message, bool offerOnline = false)
    {
        LyricsCard.Children.Clear();
        if (lyricsFor is null) return;
        LyricsCard.Children.Add(new TextBlock { Text = "LYRICS", Style = Caption, Foreground = Res("TextFillColorTertiaryBrush"), Margin = new Thickness(0, 8, 0, 0) });
        if (lyrics is null)
        {
            if (message is not null) LyricsCard.Children.Add(new TextBlock { Text = message, Style = Caption, Foreground = Res("TextFillColorSecondaryBrush") });
            if (offerOnline) LyricsCard.Children.Add(Services.Rows.Button("Find lyrics online (LRCLIB)", async () =>
            {
                await App.Shell.AskAsync("lyrics.setOnline", new { on = true });
                await LoadLyricsAsync(App.Shell.Player?.Current);
            }));
            return;
        }
        var preview = new StackPanel { Spacing = 2 };
        LyricsCard.Children.Add(preview);
        LyricsCard.Children.Add(Services.Rows.Horizontal(Services.Rows.Button("Full screen", OpenLyrics),
            new TextBlock { Text = $"{(lyrics.Synced ? "Synced" : "Unsynced")} · {lyrics.Source}", Style = Caption, Foreground = Res("TextFillColorTertiaryBrush"), VerticalAlignment = VerticalAlignment.Center }));
        shownLine = -2;
        ShowLyricsPosition();
    }

    /// <summary>The card shows the line playing and the next two; the full view highlights and centres it.</summary>
    private void ShowLyricsPosition()
    {
        if (lyrics is null || App.Shell.Position is not { } pos) return;
        var line = lyrics.Synced ? lyrics.LineAt(pos.PositionMs) : 0;
        if (line == shownLine) return;
        shownLine = line;
        if (LyricsCard.Children.Count > 1 && LyricsCard.Children[1] is StackPanel preview)
        {
            preview.Children.Clear();
            var start = Math.Max(0, line);
            for (var i = start; i < Math.Min(lyrics.Lines.Count, start + (lyrics.Synced ? 3 : 6)); i++)
                preview.Children.Add(new TextBlock { Text = lyrics.Lines[i].Text, TextWrapping = TextWrapping.Wrap,
                    Style = Services.Rows.Style(i == line ? "BodyStrongTextBlockStyle" : "BodyTextBlockStyle"),
                    Foreground = Res(i == line ? "AccentTextFillColorPrimaryBrush" : "TextFillColorSecondaryBrush") });
        }
        if (LyricsFull.Visibility == Visibility.Visible) HighlightFull(line);
    }

    private void OpenLyrics()
    {
        if (lyrics is null) return;
        var t = App.Shell.Player?.Current;
        LyricsTitle.Text = t?.Title ?? ""; LyricsArtist.Text = t?.Artist ?? "";
        LyricsLines.Children.Clear();
        foreach (var l in lyrics.Lines)
        {
            var tb = new TextBlock { Text = l.Text.Length == 0 ? "♪" : l.Text, FontSize = 30, TextWrapping = TextWrapping.Wrap, Foreground = Res("TextFillColorTertiaryBrush") };
            if (l.StartMs is { } ms) tb.Tapped += (_, _) => App.Shell.Run("player.seek", new { ms });
            LyricsLines.Children.Add(tb);
        }
        LyricsFull.Visibility = Visibility.Visible;
        HighlightFull(shownLine);
    }

    private void HighlightFull(int line)
    {
        for (var i = 0; i < LyricsLines.Children.Count; i++)
            if (LyricsLines.Children[i] is TextBlock tb) tb.Foreground = Res(i == line ? "TextFillColorPrimaryBrush" : "TextFillColorTertiaryBrush");
        if (line >= 0 && line < LyricsLines.Children.Count && LyricsLines.Children[line] is FrameworkElement el)
        {
            var y = el.TransformToVisual(LyricsLines).TransformPoint(new Windows.Foundation.Point(0, 0)).Y;
            LyricsScroll.ChangeView(null, Math.Max(0, y - LyricsScroll.ViewportHeight / 2.5), null, App.Window.Settings.ReduceMotion);
        }
    }

    private void OnLyricsClose(object sender, RoutedEventArgs e) => LyricsFull.Visibility = Visibility.Collapsed;

    // ---- casting -------------------------------------------------------------------------------------------

    private List<CastRenderer>? renderers;
    private string? castNote;
    private bool castSearching;

    private void ShowCast()
    {
        CastPanel.Children.Clear();
        var t = App.Shell.Player?.Current;
        var c = App.Shell.NowPlaying?.Cast;
        if (c is not null)
        {
            CastPanel.Children.Add(new TextBlock { Text = $"Casting to {c.Renderer}: {c.Status}", TextWrapping = TextWrapping.Wrap, Foreground = Res(c.Delivered ? "SystemFillColorSuccessBrush" : "SystemFillColorCautionBrush") });
            CastPanel.Children.Add(new TextBlock { Text = c.Line, Style = Caption, Foreground = Res("TextFillColorSecondaryBrush") });
            CastPanel.Children.Add(new TextBlock { Text = c.Note, Style = Caption, Foreground = Res("TextFillColorTertiaryBrush"), TextWrapping = TextWrapping.Wrap });
            if (c.Queue is { } q) CastPanel.Children.Add(new TextBlock { Text = q, Style = Caption, Foreground = Res("TextFillColorSecondaryBrush") });
            var next = Services.Rows.Button("Next", () => App.Shell.Run("cast.next")); next.IsEnabled = c.HasNext;
            CastPanel.Children.Add(Services.Rows.Horizontal(Services.Rows.Button("Previous", () => App.Shell.Run("cast.previous")),
                Services.Rows.Button(c.Playing ? "Pause" : "Play", () => App.Shell.Run(c.Playing ? "cast.pause" : "cast.play")), next,
                Services.Rows.Button("Stop casting", () => App.Shell.Run("cast.stop"))));
            if (c.Volume is { } v)
            {
                var s = new Slider { Minimum = 0, Maximum = 100, Value = v, Width = 260, Header = "Streamer volume" };
                s.PointerCaptureLost += (_, _) => App.Shell.Run("cast.volume", new { volume = (int)s.Value });
                CastPanel.Children.Add(s);
            }
            return;
        }
        if (t is null) return;
        CastPanel.Children.Add(Services.Rows.Button(castSearching ? "Looking for streamers…" : "Cast to a streamer", async () =>
        {
            castSearching = true; castNote = null; ShowCast();
            var json = await App.Shell.AskQuietAsync("cast.discover");
            renderers = string.IsNullOrEmpty(json) ? [] : BridgeJson.Read<List<CastRenderer>>(System.Text.Json.JsonDocument.Parse(json).RootElement);
            castSearching = false; ShowCast();
        }));
        if (renderers is { } list)
        {
            if (list.Count == 0) CastPanel.Children.Add(new TextBlock { Text = "No DLNA/UPnP renderers found on this network.", Style = Caption, Foreground = Res("TextFillColorSecondaryBrush") });
            for (var i = 0; i < list.Count; i++)
            {
                var index = i;
                CastPanel.Children.Add(Services.Rows.Button(list[i].Name + (list[i].Model is { } m ? $" · {m}" : ""), async () =>
                {
                    var r = await App.Shell.AskAsync("cast.to", new { index });
                    castNote = string.IsNullOrEmpty(r) || r == "null" ? null : r;
                    if (castNote is null) renderers = null;
                    ShowCast();
                }));
            }
        }
        if (castNote is { } note) CastPanel.Children.Add(new TextBlock { Text = note, Style = Caption, Foreground = Res("SystemFillColorCautionBrush"), TextWrapping = TextWrapping.Wrap });
    }
}
