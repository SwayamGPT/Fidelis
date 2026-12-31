using System.Collections.ObjectModel;
using System.ComponentModel;
using Fidelis.Core;
using Fidelis.WinUI.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Navigation;

namespace Fidelis.WinUI.Pages;

/// <summary>Soulseek search: sign in, search, results grouped into albums, stream or download.</summary>
public sealed partial class SearchPage : Page
{
    private readonly ObservableCollection<SearchHit> hits = [];
    private string? selectedKey;
    private bool queryFilled;

    public SearchPage() { InitializeComponent(); Hits.ItemsSource = hits; }

    protected override void OnNavigatedTo(NavigationEventArgs e) { App.Shell.PropertyChanged += OnShell; Show(); }
    protected override void OnNavigatedFrom(NavigationEventArgs e) => App.Shell.PropertyChanged -= OnShell;
    private void OnShell(object? s, PropertyChangedEventArgs e) { if (e.PropertyName is nameof(Shell.Acquire) or nameof(Shell.Search)) Show(); }

    private static Visibility Vis(bool b) => b ? Visibility.Visible : Visibility.Collapsed;
    private static Brush Res(string key) => (Brush)Application.Current.Resources[key];

    /// <summary>As SearchText.searchable: two characters, or one in Chinese, Japanese or Korean.</summary>
    private static bool Searchable(string q)
    {
        q = q.Trim();
        return q.Length >= 2 || (q.Length == 1 && q.Any(c => c is >= '\u3040' and <= '\u30ff' or >= '\u3400' and <= '\u9fff' or >= '\uac00' and <= '\ud7af' or >= '\uf900' and <= '\ufaff'));
    }

    private void Show()
    {
        var a = App.Shell.Acquire;
        var s = App.Shell.Search;
        var signIn = a is null || a.Username is null || (!a.Connected && a.LoginError is not null);
        SignInCard.Visibility = Vis(signIn);
        SearchRow.Visibility = Busy.Visibility = Counts.Visibility = Hint.Visibility = Results.Visibility = Vis(!signIn);
        if (a is null) { Subtitle.Text = "Starting the Soulseek client…"; return; }
        if (signIn)
        {
            Subtitle.Text = "Soulseek, straight from this PC";
            if (string.IsNullOrEmpty(User.Text) && a.Username is not null) User.Text = a.Username;
            LoginError.Text = a.LoginError ?? ""; LoginError.Visibility = Vis(a.LoginError is not null);
            SignIn.Content = a.Status == "connecting" ? "Signing in…" : "Sign in";
            ShareNote.Text = $"Your music folder ({a.MusicDir}) is shared back with 2 upload slots. Only acquire music you have the right to.";
            return;
        }

        Subtitle.Text = $"Soulseek · {(a.Connected ? $"signed in as {a.Username}" : a.Status)} · imports into {a.MusicDir}";
        Query.IsEnabled = a.Connected;
        if (!queryFilled && s is not null) { Query.Text = s.Query; queryFilled = true; }
        Go.IsEnabled = a.Connected && Searchable(Query.Text);
        Busy.Visibility = Vis(s?.Searching == true);

        if (s is null)
        {
            Counts.Text = "";
            Hint.Text = "Search Soulseek from this PC: results are grouped into albums with their format and how good the source is. Every download is fully decoded and MD5-checked before it reaches your library.";
            hits.Clear();
            ShowDetail(null);
            return;
        }
        var shown = LosslessOnly.IsChecked == true ? s.Albums.Where(h => h.Lossless).ToList() : s.Albums.ToList();
        Counts.Text = (s.Searching ? "Searching… " : "") + $"{shown.Count} albums · {s.Responses} users answered · {s.Files} files";
        Hint.Text = shown.Count > 0 || s.Searching ? "" : s.Blocked is not null
            ? $"Soulseek's server bans “{s.Blocked}” from its search network, so no client returns results for it. Searching an album or track title on its own may still work."
            : s.Responses == 0 ? "Nobody answered. If other searches also get no answers, peers may not be reaching this PC (see Downloads → diagnostics)."
            : $"{s.Responses} users answered with {s.Files} files, but none as a lossless album. Turn off “Lossless only” to see them.";
        Hint.Visibility = Vis(Hint.Text.Length > 0);

        Fmt.Sync(hits, shown, h => h.Key);
        var sel = shown.FirstOrDefault(h => h.Key == selectedKey);
        if (sel is not null && !ReferenceEquals(Hits.SelectedItem, sel)) Hits.SelectedItem = sel;
        ShowDetail(sel);
    }

    private void OnHitContainer(ListViewBase sender, ContainerContentChangingEventArgs args)
    {
        if (args.InRecycleQueue || args.Item is not SearchHit h || args.ItemContainer.ContentTemplateRoot is not Grid g) return;
        var img = (Image)((Border)g.Children[0]).Child;
        img.Source = null;
        Covers.Into(img, Covers.Album(h.Artist, h.Album), 128);
        var text = (StackPanel)g.Children[1];
        ((TextBlock)text.Children[1]).Text = string.Join(" · ", new[] { h.Artist, h.Year }.Where(x => !string.IsNullOrWhiteSpace(x)));
        var fmt = (TextBlock)text.Children[2];
        fmt.Text = $"{h.Format} · {h.Tracks.Count} tracks · {Fmt.Mb(h.TotalSize)}";
        fmt.Foreground = Res(h.Lossless ? "AccentTextFillColorPrimaryBrush" : "SystemFillColorCautionBrush");
        ((TextBlock)text.Children[3]).Text = SourceText(h);
        var score = (TextBlock)((StackPanel)g.Children[2]).Children[0];
        score.Foreground = Res(h.Score >= 70 ? "SystemFillColorSuccessBrush" : h.Score >= 45 ? "SystemFillColorCautionBrush" : "SystemFillColorCriticalBrush");
    }

    private static string SourceText(SearchHit h) =>
        $"{(h.SlotFree ? "●" : "○")} {h.User} · {(h.SlotFree ? "free slot" : $"queue {h.QueueLength}")} · {Fmt.MbPerSec(h.UploadSpeed)}";

    private void OnHitSelected(object sender, SelectionChangedEventArgs e)
    {
        if (Hits.SelectedItem is SearchHit h) { selectedKey = h.Key; ShowDetail(h); }
    }

    private string? detailKey;
    private void ShowDetail(SearchHit? h)
    {
        Detail.Visibility = Vis(h is not null);
        DetailColumn.Width = h is null ? new GridLength(0) : new GridLength(1, GridUnitType.Star);
        if (h is null) { detailKey = null; return; }
        if (detailKey != h.Key) { DetailCover.Source = null; Covers.Into(DetailCover, Covers.Album(h.Artist, h.Album), 360); }
        detailKey = h.Key;
        DetailAlbum.Text = h.Album;
        DetailArtist.Text = string.Join(" · ", new[] { h.Artist, h.Year }.Where(x => !string.IsNullOrWhiteSpace(x)));
        DetailSource.Text = SourceText(h);
        DownloadAlbum.Content = h.Lossless ? $"Download album · {Fmt.Mb(h.TotalSize)}" : "Not lossless: Fidelis only imports FLAC";
        DownloadAlbum.IsEnabled = h.Lossless;
        StreamAlbum.Visibility = Vis(h.Tracks.Any(t => t.Streamable));

        DetailTracks.Children.Clear();
        foreach (var f in h.Tracks)
        {
            var row = new Grid { ColumnSpacing = 4, Padding = new Thickness(0, 4, 0, 4) };
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            var t = new StackPanel();
            t.Children.Add(new TextBlock { Text = f.Name, TextTrimming = TextTrimming.CharacterEllipsis });
            var detail = new List<string> { f.Extension.ToUpperInvariant() };
            if (f.BitDepth is { } b && f.SampleRate is { } r) detail.Add($"{b}/{Fmt.Khz(r)}");
            if (f.DurationSec is { } d) detail.Add(Fmt.Time(d * 1000L));
            detail.Add(Fmt.Mb(f.Size));
            t.Children.Add(new TextBlock { Text = string.Join(" · ", detail), Style = (Style)Application.Current.Resources["CaptionTextBlockStyle"], Foreground = Res("TextFillColorTertiaryBrush") });
            row.Children.Add(t);
            var hit = h;
            if (f.Streamable) row.Children.Add(Icon("\uE768", "Play now (stream)", 1, () => App.Shell.Run("acquire.stream", new { hit = hit.Key, path = f.Path })));
            if (f.Downloadable) row.Children.Add(Icon("\uE896", "Download track", 2, () => App.Shell.Run("acquire.download", new { hit = hit.Key, paths = new[] { f.Path } })));
            DetailTracks.Children.Add(row);
        }
    }

    private static Button Icon(string glyph, string name, int column, Action click)
    {
        var b = new Button { Content = new FontIcon { Glyph = glyph, FontSize = 14 }, Padding = new Thickness(8), Background = new SolidColorBrush(Microsoft.UI.Colors.Transparent), BorderThickness = new Thickness(0) };
        ToolTipService.SetToolTip(b, name);
        Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(b, name);
        Grid.SetColumn(b, column);
        b.Click += (_, _) => click();
        return b;
    }

    private SearchHit? Selected => App.Shell.Search?.Albums.FirstOrDefault(h => h.Key == selectedKey);
    private void OnDownloadAlbum(object sender, RoutedEventArgs e) { if (Selected is { } h) App.Shell.Run("acquire.download", new { hit = h.Key }); }
    private void OnStreamAlbum(object sender, RoutedEventArgs e) { if (Selected is { } h) App.Shell.Run("acquire.streamAlbum", new { hit = h.Key }); }

    private void OnQueryText(object sender, TextChangedEventArgs e) => Go.IsEnabled = App.Shell.Acquire?.Connected == true && Searchable(Query.Text);
    private void OnQueryKey(object sender, KeyRoutedEventArgs e) { if (e.Key == Windows.System.VirtualKey.Enter && Go.IsEnabled) { OnSearch(sender, e); e.Handled = true; } }
    private void OnSearch(object sender, RoutedEventArgs e) { selectedKey = null; App.Shell.Run("acquire.search", new { query = Query.Text.Trim() }); }
    private void OnLossless(object sender, RoutedEventArgs e) => Show();

    private void OnSignInText(object sender, RoutedEventArgs e) => SignIn.IsEnabled = !string.IsNullOrWhiteSpace(User.Text) && Password.Password.Length > 0;
    private void OnPasswordKey(object sender, KeyRoutedEventArgs e) { if (e.Key == Windows.System.VirtualKey.Enter && SignIn.IsEnabled) { OnSignIn(sender, e); e.Handled = true; } }
    private void OnSignIn(object sender, RoutedEventArgs e) { App.Shell.Run("acquire.signIn", new { user = User.Text.Trim(), password = Password.Password }); Password.Password = ""; }
}
