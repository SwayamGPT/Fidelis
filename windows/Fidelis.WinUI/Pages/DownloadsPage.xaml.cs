using System.ComponentModel;
using Fidelis.Core;
using Fidelis.WinUI.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Navigation;
using Windows.ApplicationModel.DataTransfer;

namespace Fidelis.WinUI.Pages;

/// <summary>Downloads (Soulseek and BitTorrent) from request to library, and the Soulseek account.</summary>
public sealed partial class DownloadsPage : Page
{
    public DownloadsPage() { InitializeComponent(); }

    protected override void OnNavigatedTo(NavigationEventArgs e) { App.Shell.PropertyChanged += OnShell; Show(); ShowHub(); }
    protected override void OnNavigatedFrom(NavigationEventArgs e) => App.Shell.PropertyChanged -= OnShell;
    private void OnShell(object? s, PropertyChangedEventArgs e)
    {
        if (e.PropertyName == nameof(Shell.Acquire)) Show();
        if (e.PropertyName == nameof(Shell.App)) ShowHub();
    }

    // ---- the hub's requests (optional: shown only with a hub connected) ------------------------------------

    private TextBox? hubArtist, hubTitle, hubAlbum, hubMbid;

    private void ShowHub()
    {
        var a = App.Shell.App;
        HubPanel.Visibility = a?.Downloads is null ? Visibility.Collapsed : Visibility.Visible;
        if (a?.Downloads is not { } list) return;
        if (hubArtist is null)
        {
            hubArtist = new TextBox { Header = "Artist", Width = 180 }; hubTitle = new TextBox { Header = "Title", Width = 180 };
            hubAlbum = new TextBox { Header = "Album (optional)", Width = 180 }; hubMbid = new TextBox { Header = "MusicBrainz recording ID (optional)", Width = 260 };
        }
        HubPanel.Children.Clear();
        HubPanel.Children.Add(new TextBlock { Text = "HUB REQUESTS (OPTIONAL)", Style = Caption, Foreground = Res("TextFillColorTertiaryBrush") });
        var request = Rows.Button("Request", () =>
        {
            App.Shell.Run("hub.request", new { artist = hubArtist!.Text.Trim(), title = hubTitle!.Text.Trim(), album = hubAlbum!.Text.Trim(), mbid = hubMbid!.Text.Trim() });
            hubTitle.Text = ""; hubMbid.Text = "";
        }, accent: true);
        request.VerticalAlignment = VerticalAlignment.Bottom;
        foreach (var t in new[] { hubArtist, hubTitle, hubAlbum, hubMbid }) if (t.Parent is Panel p) p.Children.Remove(t);
        HubPanel.Children.Add(Rows.Horizontal(hubArtist, hubTitle!, hubAlbum!, hubMbid!, request));
        HubPanel.Children.Add(Rows.Note("Identity comes from MusicBrainz. Files are verified (frame CRCs, MD5, duration) before they enter the library. Only acquire music you have the right to."));
        if (a.DownloadError is { } err) HubPanel.Children.Add(Rows.Note(err, "SystemFillColorCriticalBrush"));
        if (list.Count == 0) HubPanel.Children.Add(Rows.Note("No requests yet."));
        foreach (var d in list.OrderByDescending(d => d.UpdatedAt))
        {
            var head = Rows.Row($"{d.Artist} — {d.Title}" + (d.Album is { } al ? $" ({al})" : ""), null,
                d.Finished ? new TextBlock { Text = d.State } : Rows.Horizontal(new TextBlock { Text = d.State, VerticalAlignment = VerticalAlignment.Center }, Rows.Button("Cancel", () => App.Shell.Run("hub.cancel", new { id = d.Id }))));
            HubPanel.Children.Add(head);
            if (d.Error is { } e) HubPanel.Children.Add(Rows.Note(e + (d.Attempts > 1 ? $" · attempt {d.Attempts}" : ""), "SystemFillColorCriticalBrush"));
            if (d.State != "AwaitingSelection") continue;
            HubPanel.Children.Add(Rows.Note("Not sure which file is right: choose one, or cancel."));
            foreach (var c in d.Candidates)
            {
                var name = c.Filename.Split('\\', '/').Last();
                var detail = string.Join(" · ", new[] { c.User, c.Format, c.DurationMs is { } ms ? Fmt.Time(ms) : null, Fmt.Mb(c.SizeBytes) }.Where(x => x is not null))
                    + (c.Reasons.Count > 0 ? " · " + string.Join(", ", c.Reasons) : "");
                HubPanel.Children.Add(Rows.Row($"{c.Score.ToString("0.00", System.Globalization.CultureInfo.InvariantCulture)}  {name}", detail,
                    Rows.Button("Use this", () => App.Shell.Run("hub.select", new { id = d.Id, candidate = c.Id }))));
            }
        }
    }

    private static Brush Res(string key) => (Brush)Application.Current.Resources[key];
    private static Style Caption => (Style)Application.Current.Resources["CaptionTextBlockStyle"];

    private void Show()
    {
        var a = App.Shell.Acquire;
        if (a is null) return;
        var active = a.Downloads.Count(d => !d.Finished);
        Subtitle.Text = active > 0 ? $"{active} in progress" : "";
        Account.Visibility = a.Username is null ? Visibility.Collapsed : Visibility.Visible;
        Dot.Fill = Res(a.Connected ? "SystemFillColorSuccessBrush" : "SystemFillColorCautionBrush");
        AccountName.Text = a.Username ?? "";
        AccountStatus.Text = $"Soulseek · {a.Status} · sharing {a.SharedFiles} files from {a.MusicDir}";
        Diagnostics.Text = a.Diagnostics.Length > 0 ? $"Diagnostics: {a.Diagnostics}" : "";

        var list = a.Downloads.OrderBy(d => d.Finished).ThenByDescending(d => d.UpdatedAt).ToList();
        Empty.Visibility = list.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
        List.Children.Clear();
        foreach (var d in list) List.Children.Add(Row(d));
    }

    /// <summary>What the download is doing, in words, and its colour (as the old page).</summary>
    private static (string Text, string Brush) Label(Download d) => d.State switch
    {
        "Searching" => (d.Error is not null ? $"Retrying: {d.Error}" : "Looking for the best source", "TextFillColorSecondaryBrush"),
        "CandidatesFound" => ("Choosing a source", "TextFillColorSecondaryBrush"),
        "AwaitingSelection" => ("Pick a source", "SystemFillColorCautionBrush"),
        "Downloading" when d.Bytes > 0 && d.SizeBytes > 0 => ($"Downloading {d.Bytes * 100 / d.SizeBytes}% · {Fmt.Mb(d.Bytes)} of {Fmt.Mb(d.SizeBytes.Value)}", "TextFillColorPrimaryBrush"),
        "Downloading" when d.Error is not null => ($"Waiting: {d.Error}", "TextFillColorSecondaryBrush"),
        "Downloading" => ("Asking the sender", "TextFillColorSecondaryBrush"),
        "Verifying" => (d.Format is null or "FLAC" ? "Checking: full decode, frame CRCs, MD5" : "Checking: full decode and structural checks", "TextFillColorPrimaryBrush"),
        "MetadataMatching" => ("Tagging", "TextFillColorPrimaryBrush"),
        "Importing" => ("Adding to your library", "TextFillColorPrimaryBrush"),
        "Available" => ("In your library ✓", "SystemFillColorSuccessBrush"),
        "NotFound" => ("Not found" + (d.Error is { } e ? $": {e}" : ""), "SystemFillColorCriticalBrush"),
        "Rejected" => (d.Error == "cancelled" ? "Cancelled" : $"Rejected: {d.Error}", "TextFillColorTertiaryBrush"),
        _ => ($"Failed: {d.Error ?? "unknown error"}", "SystemFillColorCriticalBrush"),
    };

    private static UIElement Row(Download d)
    {
        var (text, brush) = Label(d);
        var outer = new StackPanel { Padding = new Thickness(0, 8, 0, 8) };
        var g = new Grid { ColumnSpacing = 12 };
        g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(44) });
        g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        g.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        var img = new Image { Stretch = Stretch.UniformToFill };
        g.Children.Add(new Border { Width = 44, Height = 44, CornerRadius = new CornerRadius(6), Background = Res("ControlFillColorSecondaryBrush"), Child = img, VerticalAlignment = VerticalAlignment.Top });
        Covers.Into(img, Covers.Album(d.Artist, d.Album ?? d.Title), 96);

        var info = new StackPanel { Spacing = 1 };
        var title = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 6 };
        title.Children.Add(new TextBlock { Text = d.Title, Style = (Style)Application.Current.Resources["BodyStrongTextBlockStyle"], TextTrimming = TextTrimming.CharacterEllipsis });
        title.Children.Add(Chip(d.Provider == "torrent" ? "BitTorrent" : "Soulseek"));
        if (d.Format is { } f) title.Children.Add(Chip(f));
        info.Children.Add(title);
        info.Children.Add(new TextBlock { Text = string.Join(" · ", new[] { d.Artist, d.Album, d.Source }.Where(x => !string.IsNullOrWhiteSpace(x))), Style = Caption, Foreground = Res("TextFillColorSecondaryBrush"), TextTrimming = TextTrimming.CharacterEllipsis });
        if (d.Quality is { } q) info.Children.Add(new TextBlock { Text = q, Style = Caption, Foreground = Res(q.StartsWith("Verified", StringComparison.Ordinal) ? "SystemFillColorSuccessBrush" : "SystemFillColorCautionBrush") });
        info.Children.Add(new TextBlock { Text = text, Style = Caption, Foreground = Res(brush), TextWrapping = TextWrapping.Wrap, MaxLines = 2 });
        Grid.SetColumn(info, 1);
        g.Children.Add(info);
        if (!d.Finished)
        {
            var cancel = new Button { Content = "Cancel", VerticalAlignment = VerticalAlignment.Top };
            cancel.Click += (_, _) => App.Shell.Run("acquire.cancel", new { id = d.Id });
            Grid.SetColumn(cancel, 2);
            g.Children.Add(cancel);
        }
        outer.Children.Add(g);

        if (d.State == "Downloading" && d.SizeBytes > 0 && d.Bytes > 0)
            outer.Children.Add(new ProgressBar { Value = Math.Clamp(100.0 * d.Bytes / d.SizeBytes.Value, 0, 100), Margin = new Thickness(56, 6, 0, 0) });
        if (d.State == "AwaitingSelection")
            foreach (var c in d.Candidates)
            {
                var r = new Grid { Margin = new Thickness(56, 0, 0, 0) };
                r.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                r.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
                r.Children.Add(new TextBlock { Text = $"{c.Filename} · {c.User} · {c.Format ?? ""} · score {c.Score:0}", Style = Caption, Foreground = Res("TextFillColorTertiaryBrush"), TextTrimming = TextTrimming.CharacterEllipsis, VerticalAlignment = VerticalAlignment.Center });
                var use = new Button { Content = "Use" };
                use.Click += (_, _) => App.Shell.Run("acquire.select", new { id = d.Id, candidate = c.Id });
                Grid.SetColumn(use, 1);
                r.Children.Add(use);
                outer.Children.Add(r);
            }
        return outer;
    }

    private static Border Chip(string text) => new()
    {
        Child = new TextBlock { Text = text, Style = Caption, Foreground = Res("TextFillColorSecondaryBrush") },
        BorderBrush = Res("ControlStrokeColorDefaultBrush"), BorderThickness = new Thickness(1), CornerRadius = new CornerRadius(4),
        Padding = new Thickness(6, 0, 6, 1), VerticalAlignment = VerticalAlignment.Center,
    };

    private async void OnCopyLog(object sender, RoutedEventArgs e)
    {
        var log = await App.Shell.AskAsync("acquire.connectionLog");
        if (log is null) return;
        var p = new DataPackage(); p.SetText(log);
        Clipboard.SetContent(p);
        App.Shell.Inform("The Soulseek connection log is on the clipboard.");
    }
    private void OnRescan(object sender, RoutedEventArgs e) => App.Shell.Run("acquire.rescan");
    private void OnSignOut(object sender, RoutedEventArgs e) => App.Shell.Run("acquire.signOut");
}
