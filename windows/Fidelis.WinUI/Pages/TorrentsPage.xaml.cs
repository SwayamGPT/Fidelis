using System.ComponentModel;
using Fidelis.Core;
using Fidelis.WinUI.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Navigation;

namespace Fidelis.WinUI.Pages;

/// <summary>BitTorrent (experimental): a magnet or a .torrent, search, pick audio files, seeding.</summary>
public sealed partial class TorrentsPage : Page
{
    private string? sheetShown;
    private readonly HashSet<int> picked = [];
    private SheetView? sheet;

    public TorrentsPage() { InitializeComponent(); }
    protected override void OnNavigatedTo(NavigationEventArgs e) { App.Shell.PropertyChanged += OnShell; Show(); }
    protected override void OnNavigatedFrom(NavigationEventArgs e) => App.Shell.PropertyChanged -= OnShell;
    private void OnShell(object? s, PropertyChangedEventArgs e) { if (e.PropertyName == nameof(Shell.Torrent)) Show(); }

    private static Visibility Vis(bool b) => b ? Visibility.Visible : Visibility.Collapsed;
    private static Brush Res(string k) => (Brush)Application.Current.Resources[k];
    private static Style Caption => (Style)Application.Current.Resources["CaptionTextBlockStyle"];
    private static string Size(long b) => b < 1_000_000 ? $"{(b + 999) / 1000} KB" : Fmt.Mb(b);

    private void Show()
    {
        var t = App.Shell.Torrent;
        if (t is null) return;
        OffPanel.Visibility = Vis(!t.Enabled); OnPanel.Visibility = Vis(t.Enabled);
        if (!t.Enabled) return;
        SearchRow.Visibility = Vis(t.CanSearch);
        Query.PlaceholderText = t.HasIndexers ? "Search the Internet Archive and your indexers" : "Search the Internet Archive (artist, album)";
        Go.Content = t.Searching ? "Searching…" : "Search";
        Go.IsEnabled = !t.Searching && Query.Text.Trim().Length >= 2;
        Busy.Text = t.Busy ?? ""; Busy.Visibility = Vis(t.Busy is not null);
        Error.Text = t.Error ?? ""; Error.Visibility = Vis(t.Error is not null);
        ShowSheet(t.Sheet);

        ResultsHeader.Visibility = Vis(t.Results.Count > 0);
        Results.Children.Clear();
        foreach (var r in t.Results)
        {
            var g = Row(3);
            var txt = new StackPanel();
            txt.Children.Add(new TextBlock { Text = r.Title, TextTrimming = TextTrimming.CharacterEllipsis });
            var parts = new[] { r.Indexer, r.Licence, r.Size is { } s ? Fmt.Mb(s) : null, r.Seeders is { } n ? $"{n} seeders" : null, r.AudioCategory ? null : "category unknown · audio files found" };
            txt.Children.Add(new TextBlock { Text = string.Join(" · ", parts.Where(x => x is not null)), Style = Caption, Foreground = Res("TextFillColorSecondaryBrush") });
            g.Children.Add(txt);
            var index = r.Index;
            if (r.Archive) g.Children.Add(Button("Play", 1, () => App.Shell.Run("torrent.playArchive", new { index })));
            g.Children.Add(Button("Choose files", 2, () => App.Shell.Run("torrent.addResult", new { index })));
            Results.Children.Add(g);
        }

        NoGroups.Visibility = Vis(t.Groups.Count == 0);
        Groups.Children.Clear();
        foreach (var gr in t.Groups) Groups.Children.Add(GroupRow(gr));
    }

    private static Grid Row(int columns)
    {
        var g = new Grid { ColumnSpacing = 8 };
        g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        for (var i = 1; i < columns; i++) g.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        return g;
    }

    private static Button Button(string text, int column, Action click)
    {
        var b = new Button { Content = text, VerticalAlignment = VerticalAlignment.Center };
        b.Click += (_, _) => click();
        Grid.SetColumn(b, column);
        return b;
    }

    private void ShowSheet(SheetView? s)
    {
        sheet = s;
        Sheet.Visibility = Vis(s is not null);
        if (s is null) { sheetShown = null; return; }
        if (sheetShown != s.GroupId)
        {
            sheetShown = s.GroupId;
            picked.Clear(); foreach (var i in s.Preselected) picked.Add(i);
            Seed.IsOn = s.SeedByDefault;
        }
        SheetTitle.Text = s.Title ?? "Add torrent";
        SheetNote.Text = "Pick the tracks to download. Only audio files can be picked; artwork in the album folder is used as its cover." +
            (s.Hidden > 0 ? $" {s.Hidden} other {(s.Hidden == 1 ? "file" : "files")} (video, programs, archives) not shown." : "");
        SheetFiles.Children.Clear();
        foreach (var f in s.Files)
        {
            var g = Row(3);
            var c = new CheckBox { Content = f.Path, IsChecked = picked.Contains(f.Index), IsEnabled = f.Audio };
            var index = f.Index;
            c.Click += (_, _) => { if (c.IsChecked == true) picked.Add(index); else picked.Remove(index); UpdatePick(); };
            g.Children.Add(c);
            var size = new TextBlock { Text = Size(f.Length), Style = Caption, Foreground = Res("TextFillColorSecondaryBrush"), VerticalAlignment = VerticalAlignment.Center };
            Grid.SetColumn(size, 1); g.Children.Add(size);
            if (f.Audio) g.Children.Add(Button("Play", 2, () => App.Shell.Run("torrent.playFile", new { index })));
            SheetFiles.Children.Add(g);
        }
        UpdatePick();
    }

    private void UpdatePick()
    {
        if (sheet is null) return;
        Pick.Content = $"Download {picked.Count} {(picked.Count == 1 ? "track" : "tracks")}";
        Pick.IsEnabled = picked.Count > 0 && picked.Count <= 200;
        var bytes = sheet.Files.Where(f => f.Audio && picked.Contains(f.Index)).Sum(f => f.Length) * 2;
        SheetSpace.Text = $"Needs about {Fmt.Mb(bytes)} free (download plus library copy) and the reserve on each drive.";
    }

    private static UIElement GroupRow(TorrentRow g)
    {
        var outer = new StackPanel { Spacing = 4 };
        var row = Row(3);
        var txt = new StackPanel();
        txt.Children.Add(new TextBlock { Text = g.Title, Style = (Style)Application.Current.Resources["BodyStrongTextBlockStyle"], TextTrimming = TextTrimming.CharacterEllipsis });
        var state = g.Complete && g.Seeding ? "Seeding" : g.Complete ? "Complete" : g.Paused ? "Paused" : g.Queued ? "Queued" : $"Downloading {(int)(g.Progress * 100)}%";
        var parts = new List<string> { state, $"{g.Files} files" };
        if (g.Peers is { } p) parts.Add($"{p} peers");
        if (g.DownBps is > 0) parts.Add($"↓ {g.DownBps / 1024} KB/s");
        if (g.UpBps is > 0) parts.Add($"↑ {g.UpBps / 1024} KB/s");
        txt.Children.Add(new TextBlock { Text = string.Join(" · ", parts), Style = Caption, Foreground = Res("TextFillColorSecondaryBrush") });
        row.Children.Add(txt);
        var seed = new ToggleSwitch { IsOn = g.Seeding, OnContent = "Seed", OffContent = "Seed", MinWidth = 0, VerticalAlignment = VerticalAlignment.Center };
        var id = g.GroupId;
        seed.Toggled += (_, _) => { if (seed.IsOn != g.Seeding) App.Shell.Run("torrent.setSeeding", new { groupId = id, on = seed.IsOn }); };
        Grid.SetColumn(seed, 1); row.Children.Add(seed);
        var remove = new Button { Content = "Remove…", VerticalAlignment = VerticalAlignment.Center };
        remove.Click += async (_, _) =>
        {
            if (g.Seeding) { App.Shell.Inform("Stop seeding first."); return; }
            var d = new ContentDialog
            {
                Title = $"Remove “{g.Title}”?", Content = "Your library copies stay either way.", PrimaryButtonText = "Remove, keep the download",
                SecondaryButtonText = "Remove and delete the download", CloseButtonText = "Cancel", DefaultButton = ContentDialogButton.Close, XamlRoot = remove.XamlRoot,
            };
            var r = await d.ShowAsync();
            if (r == ContentDialogResult.None) return;
            App.Shell.Run("torrent.remove", new { groupId = id, delete = r == ContentDialogResult.Secondary });
        };
        Grid.SetColumn(remove, 2); row.Children.Add(remove);
        outer.Children.Add(row);
        if (!g.Complete) outer.Children.Add(new ProgressBar { Value = Math.Clamp(g.Progress * 100, 0, 100) });
        return outer;
    }

    private void OnOpenSettings(object sender, RoutedEventArgs e) => App.Window.Go("settings");
    private void OnMagnetText(object sender, TextChangedEventArgs e) => AddMagnet.IsEnabled = Magnet.Text.Trim().StartsWith("magnet:?", StringComparison.Ordinal);
    private void OnAddMagnet(object sender, RoutedEventArgs e) { App.Shell.Run("torrent.addMagnet", new { magnet = Magnet.Text.Trim() }); Magnet.Text = ""; }
    private async void OnOpenFile(object sender, RoutedEventArgs e)
    {
        var picker = new Windows.Storage.Pickers.FileOpenPicker();
        picker.FileTypeFilter.Add(".torrent");
        WinRT.Interop.InitializeWithWindow.Initialize(picker, WinRT.Interop.WindowNative.GetWindowHandle(App.Window));
        if (await picker.PickSingleFileAsync() is { } f) App.Shell.Run("torrent.openFile", new { path = f.Path });
    }
    private void OnQueryText(object sender, TextChangedEventArgs e) => Go.IsEnabled = App.Shell.Torrent?.Searching != true && Query.Text.Trim().Length >= 2;
    private void OnQueryKey(object sender, KeyRoutedEventArgs e) { if (e.Key == Windows.System.VirtualKey.Enter && Go.IsEnabled) { OnSearch(sender, e); e.Handled = true; } }
    private void OnSearch(object sender, RoutedEventArgs e) => App.Shell.Run("torrent.search", new { query = Query.Text.Trim() });
    private void OnPick(object sender, RoutedEventArgs e) => App.Shell.Run("torrent.pick", new { indices = picked.ToArray(), seed = Seed.IsOn });
    private void OnCancelSheet(object sender, RoutedEventArgs e) => App.Shell.Run("torrent.cancelSheet");
}
