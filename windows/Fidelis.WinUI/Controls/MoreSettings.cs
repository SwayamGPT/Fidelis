using System.ComponentModel;
using Fidelis.Core;
using Fidelis.WinUI.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;
using Windows.ApplicationModel.DataTransfer;
using static Fidelis.WinUI.Services.Rows;

namespace Fidelis.WinUI.Controls;

/// <summary>
/// Settings → Playback and output, Updates (options), Downloads and sharing, Stream cache, BitTorrent, Advanced:
/// the old Settings page's controls, with its words.
/// </summary>
public sealed class MoreSettings : StackPanel
{
    private SettingsView? view;
    private DownloadSettings? shownDownloads;
    private TorrentSettings? shownTorrent;
    private readonly StackPanel playback = new() { Spacing = 4 };
    private readonly StackPanel updates = new() { Spacing = 4 };
    private readonly StackPanel downloads = new() { Spacing = 4 };
    private readonly StackPanel stream = new() { Spacing = 4 };
    private readonly StackPanel torrent = new() { Spacing = 4 };
    private readonly StackPanel advanced = new() { Spacing = 4 };
    private readonly TextBlock advancedNote = Note("");
    private readonly TextBlock inspectText = new() { TextWrapping = TextWrapping.Wrap, IsTextSelectionEnabled = true, FontFamily = new Microsoft.UI.Xaml.Media.FontFamily("Consolas") };
    private bool torrentNotice;

    public MoreSettings()
    {
        Spacing = 24;
        Section("Playback and output", playback);
        Section("Update options", updates);
        Section("Downloads", downloads);
        Section("Stream cache", stream);
        Section("BitTorrent (experimental)", torrent);
        Section("Advanced", advanced);
        Loaded += async (_, _) => { App.Shell.PropertyChanged += OnShell; await RefreshAsync(); ShowAdvanced(); };
        Unloaded += (_, _) => App.Shell.PropertyChanged -= OnShell;
    }

    private void Section(string title, StackPanel body)
    {
        var s = new StackPanel { Spacing = 8 };
        s.Children.Add(Heading(title));
        s.Children.Add(body);
        Children.Add(s);
    }

    private void OnShell(object? s, PropertyChangedEventArgs e)
    {
        if (e.PropertyName == nameof(Shell.Acquire)) ShowDownloads();
        if (e.PropertyName == nameof(Shell.Torrent)) ShowTorrent();
    }

    private async Task RefreshAsync()
    {
        var json = await App.Shell.AskAsync("settings.get");
        if (json is null) return;
        view = BridgeJson.Read<SettingsView>(System.Text.Json.JsonDocument.Parse(json).RootElement);
        ShowPlayback(); ShowUpdates(); ShowStream(); ShowDownloads(); ShowTorrent();
    }

    private static void Play(object patch) => App.Shell.Run("settings.playback", patch);

    private void ShowPlayback()
    {
        playback.Children.Clear();
        var p = view?.Playback;
        if (p is null || view is null) { playback.Children.Add(Note("No audio engine on this computer.")); return; }
        playback.Children.Add(Row("Autoplay", "When your queue ends, Fidelis keeps playing similar songs from your library, and learns from what you skip.",
            Switch(p.Autoplay, on => Play(new { autoplay = on })), "settings-autoplay"));
        playback.Children.Add(Row("Crossfade", "Off keeps albums gapless.",
            Choice(p.CrossfadeMs, [0, 2000, 4000, 6000, 10000], ms => ms == 0 ? "Off (gapless)" : $"{ms / 1000} s", ms => Play(new { crossfadeMs = ms })), "settings-crossfade"));
        playback.Children.Add(Row("Buffer", "Larger buffers survive heavy load; smaller ones react faster.", Horizontal(
            Choice(view.BufferProfiles.FirstOrDefault(c => c.Name == p.BufferProfile) ?? view.BufferProfiles[0], view.BufferProfiles, c => c.Label, async c => { Play(new { bufferProfile = c.Name }); await Task.Delay(200); await RefreshAsync(); }),
            Choice(p.BufferMs, [0, 3, 5, 10, 20, 50], ms => ms == 0 ? "Driver default" : $"{ms} ms", ms => Play(new { bufferMs = ms })))));
        playback.Children.Add(Row("Lower processing quality if the computer can't keep up", "Only when EQ or resampling is on; always shown in the playback report.",
            Switch(p.AdaptiveQuality, on => Play(new { adaptiveQuality = on }))));
        playback.Children.Add(Row("Use shared mode when the device refuses exclusive mode", "Windows then mixes and converts the audio; it is reported as processed.",
            Switch(p.SharedFallback, on => Play(new { sharedFallback = on }))));
        playback.Children.Add(Note("The equaliser and the rest of the processing chain are on the Sound page."));
    }

    private void ShowUpdates()
    {
        updates.Children.Clear();
        if (view is null) return;
        updates.Children.Add(Row("Check for updates automatically", "Once a day, from the project's GitHub releases. Nothing installs without you.",
            Switch(view.AutoCheck, on => App.Shell.Run("updates.setAutoCheck", new { on }))));
        updates.Children.Add(Row("Include test versions", "0.x and -suffix versions are marked as pre-releases.",
            Switch(view.TestBuilds, on => App.Shell.Run("updates.setTestBuilds", new { on }))));
        updates.Children.Add(Note($"Version {view.CurrentVersion}"));
    }

    private void ShowStream()
    {
        stream.Children.Clear();
        if (view is null) return;
        const long gb = 1L << 30;
        stream.Children.Add(Row("Stream cache", $"Songs you play without downloading. {(view.StreamUsedBytes / (double)gb).ToString("0.0", System.Globalization.CultureInfo.InvariantCulture)} GB used. A new size applies after Clear or a restart.",
            Choice(view.StreamQuota, [1 * gb, 2 * gb, 5 * gb, 10 * gb, 20 * gb], b => $"{b / gb} GB", b => App.Shell.Run("acquire.setStreamQuota", new { bytes = b }))));
        stream.Children.Add(Row("Kept for playing and next", "Part of the cache only the current and next songs may use (at least 512 MB).",
            Choice(view.StreamReservedShare, [0.1, 0.25, 0.5], s => $"{(int)Math.Round(s * 100)} %", s => App.Shell.Run("acquire.setStreamReservedShare", new { share = s }))));
        stream.Children.Add(Row("Clear the stream cache", "Songs being played are kept.",
            Button("Clear", async () => { await App.Shell.AskAsync("acquire.clearStreamCache"); await RefreshAsync(); })));
    }

    // ---- downloads and sharing -----------------------------------------------------------------------------

    private static void SetDownloads(DownloadSettings s) => App.Shell.Run("downloads.setSettings", new { settings = s });

    private void ShowDownloads()
    {
        var s = App.Shell.Acquire?.Settings;
        if (s is null || ReferenceEquals(s, shownDownloads) || Equals(s, shownDownloads)) return;
        shownDownloads = s;
        downloads.Children.Clear();
        downloads.Children.Add(Row("Format order", "Applied per track. A higher quality tier always wins; within a tier, the first format here. Never transcoded.", null));
        for (var i = 0; i < s.FormatOrder.Count; i++)
        {
            var k = i;
            var up = Button("Up", () => { var l = s.FormatOrder.ToList(); (l[k - 1], l[k]) = (l[k], l[k - 1]); SetDownloads(s with { FormatOrder = l }); });
            var down = Button("Down", () => { var l = s.FormatOrder.ToList(); (l[k + 1], l[k]) = (l[k], l[k + 1]); SetDownloads(s with { FormatOrder = l }); });
            up.IsEnabled = i > 0; down.IsEnabled = i < s.FormatOrder.Count - 1;
            downloads.Children.Add(Row($"{i + 1}.  {s.FormatOrder[i]}", null, Horizontal(up, down)));
        }
        downloads.Children.Add(Row("Lossy files as a last resort", "Off: only lossless files are downloaded.", Switch(s.AllowLossy, v => SetDownloads(s with { AllowLossy = v }))));
        downloads.Children.Add(Row("Minimum quality", "Sources below this (claimed valid bits) are skipped; the actual file is checked after download.",
            Choice(s.MinBits, [null, 16, 24], b => b is { } v ? $"{v}-bit or better" : "Any", v => SetDownloads(s with { MinBits = v }))));
        downloads.Children.Add(Row("Share on Soulseek", "Library availability, Soulseek sharing and torrent seeding are separate switches. Peers you exchange data with see your IP address.",
            Switch(s.Sharing, v => SetDownloads(s with { Sharing = v }))));
        if (!s.Sharing) return;
        downloads.Children.Add(Row("Only verified files", "Files whose verification passed (recommended).", Switch(s.ShareOnlyVerified, v => SetDownloads(s with { ShareOnlyVerified = v }))));
        string[] all = ["FLAC", "WAV", "AIFF", "DSD"];
        var formats = Horizontal();
        foreach (var f in all)
        {
            var on = s.ShareFormats.Count == 0 || s.ShareFormats.Contains(f);
            var t = new ToggleButton { Content = f, IsChecked = on };
            t.Click += (_, _) =>
            {
                var cur = s.ShareFormats.Count == 0 ? all.ToHashSet() : s.ShareFormats.ToHashSet();
                if (on) cur.Remove(f); else cur.Add(f);
                SetDownloads(s with { ShareFormats = cur.Count == all.Length ? [] : [.. all.Where(cur.Contains)] });
            };
            formats.Children.Add(t);
        }
        downloads.Children.Add(Row("Formats to share", null, formats));
        downloads.Children.Add(Row("Upload slots", null, Choice(s.UploadSlots, [1, 2, 3, 4, 6], n => $"{n}", n => SetDownloads(s with { UploadSlots = n }))));
        downloads.Children.Add(Row("Upload speed limit", null, Choice(s.UploadLimitKBps, [0, 256, 512, 1024, 4096], n => n == 0 ? "Unlimited" : $"{n} KB/s", n => SetDownloads(s with { UploadLimitKBps = n }))));
    }

    // ---- BitTorrent ----------------------------------------------------------------------------------------

    private static void SetTorrent(TorrentSettings s) => App.Shell.Run("torrent.setSettings", new { settings = s });

    private void ShowTorrent()
    {
        var tv = App.Shell.Torrent;
        if (tv is null || Equals(tv.Settings, shownTorrent) && !torrentNotice) return;
        var s = tv.Settings;
        shownTorrent = s;
        torrent.Children.Clear();
        torrent.Children.Add(Row("BitTorrent", "Experimental. Add magnets, .torrent files, or search your own Torznab indexers. Every download is verified like any other.",
            Switch(s.Enabled, v => { if (v && !s.NoticeAccepted) { torrentNotice = true; ShowTorrent(); } else SetTorrent(s with { Enabled = v }); }), "settings-bittorrent"));
        if (torrentNotice)
        {
            var c = new StackPanel { Spacing = 8 };
            c.Children.Add(new TextBlock { Text = "Before you turn it on", Style = Rows.Style("BodyStrongTextBlockStyle") });
            c.Children.Add(Note("Downloading and seeding over BitTorrent shows your IP address to every peer in the swarm. Only download and share what you have the right to."));
            c.Children.Add(Horizontal(
                Button("I understand, turn it on", () => { torrentNotice = false; SetTorrent(s with { Enabled = true, NoticeAccepted = true }); }, accent: true),
                Button("Not now", () => { torrentNotice = false; shownTorrent = null; ShowTorrent(); })));
            torrent.Children.Add(Card(c));
        }
        if (tv.Error is { } err) torrent.Children.Add(Note(err, "SystemFillColorCriticalBrush"));
        if (!s.Enabled) return;
        torrent.Children.Add(Note("Built-in music sources run inside Fidelis. No separate indexer service, URL or API key is needed."));
        IReadOnlyList<string> builtInIds = s.BuiltInIndexerIds ?? (s.ArchiveEnabled ? new[] { "archive.org" } : Array.Empty<string>());
        torrent.Children.Add(Row("Internet Archive", "Music on archive.org: live recordings, netlabels, Creative Commons, public domain and more. A licence is shown when the item states one; items without one are not hidden.",
            Switch(builtInIds.Contains("archive.org"), v => SetTorrent(s with {
                ArchiveEnabled = v,
                BuiltInIndexerIds = v ? builtInIds.Append("archive.org").Distinct().ToArray() : builtInIds.Where(x => x != "archive.org").ToArray()
            }))));
        torrent.Children.Add(Row("Seed new torrents", "Seeding reads the original download, never your library copy. Each torrent has its own switch.",
            Switch(s.SeedByDefault, v => SetTorrent(s with { SeedByDefault = v }))));
        torrent.Children.Add(Row("Download limit", null, Choice(s.DownloadLimitKBps, [0, 512, 1024, 4096, 16384], n => n == 0 ? "Unlimited" : $"{n} KB/s", n => SetTorrent(s with { DownloadLimitKBps = n }))));
        torrent.Children.Add(Row("Upload limit", null, Choice(s.UploadLimitKBps, [0, 128, 512, 1024, 4096], n => n == 0 ? "Unlimited" : $"{n} KB/s", n => SetTorrent(s with { UploadLimitKBps = n }))));
        torrent.Children.Add(Row("Allow LAN peers", "Off: only public addresses. Local discovery runs only when this is on.", Switch(s.AllowLan, v => SetTorrent(s with { AllowLan = v }))));
        var port = new NumberBox { Value = s.Port, Minimum = 0, Maximum = 65535, SpinButtonPlacementMode = NumberBoxSpinButtonPlacementMode.Hidden, Width = 110 };
        torrent.Children.Add(Row("Listening port", "0 picks a free port. Port mapping (UPnP) stays off.",
            Horizontal(port, Button("Apply", () => { if (!double.IsNaN(port.Value)) SetTorrent(s with { Port = (int)port.Value }); }))));
        torrent.Children.Add(Row("Space kept free on each drive", null, Choice(s.ReserveGb, [1, 2, 5, 10, 20], n => $"{n} GB", n => SetTorrent(s with { ReserveGb = n }))));

        torrent.Children.Add(Row("Torznab indexers", "Optional: your own Jackett, Prowlarr or other Torznab endpoints. API keys are kept encrypted (DPAPI).", null));
        for (var i = 0; i < s.Indexers.Count; i++)
        {
            var ix = s.Indexers[i]; var k = i;
            var result = Note(ix.Url);
            var row = new Grid { ColumnSpacing = 8 };
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            var t = new StackPanel(); t.Children.Add(new TextBlock { Text = ix.Name }); t.Children.Add(result);
            if (AddressHint(ix.Url) is { } hint) t.Children.Add(Note(hint, "SystemFillColorCriticalBrush"));
            row.Children.Add(t);
            var buttons = Horizontal(
                Button("Test", async () => { result.Text = ix.Url + " · testing…"; result.Text = ix.Url + " · " + (await App.Shell.AskAsync("torrent.testIndexer", new { index = k }) ?? "failed"); }),
                Button("Remove", () => SetTorrent(s with { Indexers = [.. s.Indexers.Where((_, j) => j != k)] })));
            Grid.SetColumn(buttons, 1); row.Children.Add(buttons);
            torrent.Children.Add(row);
        }
        var name = new TextBox { Header = "Name", Width = 140 };
        var url = new TextBox { Header = "Torznab URL", Width = 300 };
        var key = new PasswordBox { Header = "API key", Width = 180 };
        var http = new CheckBox { Content = "Plain HTTP to a remote indexer: the API key would travel unencrypted. Use HTTPS if the indexer supports it.", Visibility = Visibility.Collapsed };
        var add = Button("Add indexer", () => { });
        var urlHint = Note("", "SystemFillColorCriticalBrush");
        bool RemoteHttp() => url.Text.StartsWith("http://", StringComparison.Ordinal) &&
            !System.Text.RegularExpressions.Regex.IsMatch(url.Text, @"^http://(localhost|127\.|10\.|192\.168\.|172\.(1[6-9]|2\d|3[01])\.)");
        void Validate()
        {
            urlHint.Text = AddressHint(url.Text) ?? "";
            http.Visibility = RemoteHttp() && key.Password.Length > 0 ? Visibility.Visible : Visibility.Collapsed;
            add.IsEnabled = name.Text.Trim().Length > 0 && (url.Text.StartsWith("http://") || url.Text.StartsWith("https://")) && (!RemoteHttp() || key.Password.Length == 0 || http.IsChecked == true);
        }
        name.TextChanged += (_, _) => Validate(); url.TextChanged += (_, _) => Validate(); key.PasswordChanged += (_, _) => Validate(); http.Click += (_, _) => Validate();
        add.Click += async (_, _) =>
        {
            string? keyRef = null;
            if (key.Password.Length > 0) { keyRef = await App.Shell.AskAsync("torrent.saveIndexerKey", new { key = key.Password }); if (keyRef is null) return; }
            SetTorrent(s with { Indexers = [.. s.Indexers, new Indexer { Name = name.Text.Trim(), Url = url.Text.Trim(), KeyRef = keyRef, InsecureHttpConfirmed = http.IsChecked == true }] });
        };
        Validate();
        torrent.Children.Add(Horizontal(name, url, key));
        torrent.Children.Add(urlHint);
        torrent.Children.Add(http);
        torrent.Children.Add(add);
        ImportFromProwlarr();
    }

    /// <summary>
    /// What is probably wrong with an indexer address (same rule as the core's TorznabConfig.addressHint): a
    /// Prowlarr or Jackett server address instead of one indexer's Torznab feed.
    /// </summary>
    private static string? AddressHint(string text)
    {
        if (!Uri.TryCreate(text.Trim(), UriKind.Absolute, out var u) || (u.Scheme != "http" && u.Scheme != "https")) return null;
        if (u.AbsolutePath.Trim('/').Length > 0) return null;
        return u.IsDefaultPort
            ? $"This is a server address, not an indexer's feed. For Prowlarr use Import from Prowlarr with http://{u.Host}:9696; for Jackett copy an indexer's Torznab feed link (port 9117)."
            : "This is a server address, not an indexer's feed. For Prowlarr use Import from Prowlarr with this address; for Jackett copy an indexer's Torznab feed link.";
    }

    /** Import from Prowlarr: the user's own Prowlarr's music indexers, added as Torznab indexers in one step. */
    private void ImportFromProwlarr()
    {
        torrent.Children.Add(Row("Import from Prowlarr", "If you run Prowlarr, Fidelis adds its enabled torrent indexers that carry music, all with its API key (Prowlarr → Settings → General). Indexers already here are kept.", null));
        var url = new TextBox { Header = "Prowlarr address", PlaceholderText = "http://192.168.1.10:9696", Width = 300 };
        var key = new PasswordBox { Header = "API key", Width = 260 };
        var http = new CheckBox { Content = "Plain HTTP to a remote Prowlarr: the API key would travel unencrypted. Use HTTPS if it supports it.", Visibility = Visibility.Collapsed };
        var result = Note("");
        var go = Button("Import", () => { });
        Microsoft.UI.Xaml.Automation.AutomationProperties.SetAutomationId(go, "settings-prowlarr");
        bool RemoteHttp() => url.Text.StartsWith("http://", StringComparison.Ordinal) &&
            !System.Text.RegularExpressions.Regex.IsMatch(url.Text, @"^http://(localhost|127\.|10\.|192\.168\.|172\.(1[6-9]|2\d|3[01])\.)");
        void Validate()
        {
            http.Visibility = RemoteHttp() ? Visibility.Visible : Visibility.Collapsed;
            go.IsEnabled = (url.Text.StartsWith("http://") || url.Text.StartsWith("https://")) && key.Password.Trim().Length > 0 && (!RemoteHttp() || http.IsChecked == true);
        }
        url.TextChanged += (_, _) => Validate(); key.PasswordChanged += (_, _) => Validate(); http.Click += (_, _) => Validate();
        go.Click += async (_, _) =>
        {
            go.IsEnabled = false; result.Text = "Asking Prowlarr for its indexers…";
            result.Text = await App.Shell.AskAsync("torrent.importProwlarr", new { url = url.Text.Trim(), key = key.Password, insecureHttpConfirmed = http.IsChecked == true }) ?? "";
            key.Password = ""; Validate();
        };
        Validate();
        torrent.Children.Add(Horizontal(url, key, go));
        torrent.Children.Add(http);
        torrent.Children.Add(result);
    }

    // ---- advanced ------------------------------------------------------------------------------------------

    private void ShowAdvanced()
    {
        advanced.Children.Clear();
        advanced.Children.Add(Row("Show technical details", "Signal path, verification checks and reports on the main pages.",
            Switch(App.Window.Settings.ShowTechnical, on => { App.Window.Settings.ShowTechnical = on; App.Window.Settings.Save(); })));
        advanced.Children.Add(Row("Playback report", "Every transformation and check on the current track, with what each proves.", Horizontal(
            Button("Copy", () => CopyReport(false)), Button("as JSON", () => CopyReport(true)))));
        advanced.Children.Add(Row("Inspect this file", "Decodes the playing FLAC and measures it (upsampling, lossy origin, clipping).",
            Button("Inspect", async () => { inspectText.Text = "Decoding the whole file and measuring…"; inspectText.Text = await App.Shell.AskAsync("report.inspect") ?? ""; })));
        advanced.Children.Add(Row("Certify this output device", "Probes the device's formats and copies a hardware profile.", Button("Certify", async () =>
        {
            advancedNote.Text = "Probing the device's formats…";
            var y = await App.Shell.AskAsync("report.certify");
            if (y is null) { advancedNote.Text = ""; return; }
            Copy(y);
            advancedNote.Text = "Device profile copied (formats probed; those you played are marked verified).";
        })));
        advanced.Children.Add(advancedNote);
        advanced.Children.Add(inspectText);
    }

    private async void CopyReport(bool json)
    {
        var r = await App.Shell.AskAsync("player.report", new { json });
        if (string.IsNullOrEmpty(r)) { advancedNote.Text = "Nothing is playing."; return; }
        Copy(r);
        advancedNote.Text = (r.Split('\n').FirstOrDefault(l => l.StartsWith("Assessment:", StringComparison.Ordinal)) ?? "Report") + " · copied";
    }

    private static void Copy(string text) { var p = new DataPackage(); p.SetText(text); Clipboard.SetContent(p); }
}
