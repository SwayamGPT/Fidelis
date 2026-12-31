using Fidelis.Core;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Navigation;

namespace Fidelis.WinUI.Pages;

/// <summary>Favourites, Recently played, Most played and your playlists.</summary>
public sealed partial class PlaylistsPage : Page
{
    private PlaylistView? open;
    private string? openKind;

    public PlaylistsPage() { InitializeComponent(); }

    protected override async void OnNavigatedTo(NavigationEventArgs e) => await ShowListsAsync();

    private static Brush Res(string key) => (Brush)Application.Current.Resources[key];
    private static T? Parse<T>(string? json) => string.IsNullOrEmpty(json) ? default : BridgeJson.Read<T>(System.Text.Json.JsonDocument.Parse(json).RootElement);

    private void Mode(bool list)
    {
        var l = list ? Visibility.Visible : Visibility.Collapsed;
        var o = list ? Visibility.Collapsed : Visibility.Visible;
        ListHeader.Visibility = HistoryRow.Visibility = Lists.Visibility = CreateRow.Visibility = l;
        OpenHeader.Visibility = Entries.Visibility = o;
    }

    private async Task ShowListsAsync()
    {
        open = null; openKind = null;
        Mode(list: true);
        var lists = Parse<List<PlaylistInfo>>(await App.Shell.AskAsync("playlists.list")) ?? [];
        Lists.Items.Clear();
        foreach (var p in lists)
        {
            var g = new Grid { ColumnSpacing = 12, Padding = new Thickness(0, 6, 0, 6) };
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(24) });
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            g.Children.Add(new FontIcon { Glyph = p.Favourites ? "\uEB52" : "\uE90B", FontSize = 14, Foreground = Res(p.Favourites ? "AccentTextFillColorPrimaryBrush" : "TextFillColorSecondaryBrush") });
            var n = new TextBlock { Text = p.Name, Style = (Style)Application.Current.Resources["BodyStrongTextBlockStyle"] };
            Grid.SetColumn(n, 1); g.Children.Add(n);
            var c = new TextBlock { Text = $"{p.Entries} tracks", Foreground = Res("TextFillColorSecondaryBrush") };
            Grid.SetColumn(c, 2); g.Children.Add(c);
            Lists.Items.Add(new ListViewItem { Content = g, Tag = p.Id });
        }
    }

    private async Task OpenAsync(long? id, string? kind)
    {
        openKind = kind;
        open = Parse<PlaylistView>(await App.Shell.AskAsync("playlists.open", new { id, kind }));
        if (open is null) { await ShowListsAsync(); return; }
        Mode(list: false);
        OpenName.Text = open.Name;
        var playable = open.Tracks.Count(t => t.Key is not null);
        PlayList.IsEnabled = ShuffleList.IsEnabled = playable > 0;
        Export.IsEnabled = open.Tracks.Count > 0;
        DeleteList.Visibility = open.Id is not null && !open.Favourites ? Visibility.Visible : Visibility.Collapsed;
        var hidden = open.Tracks.Count - playable;
        Note.Text = open.Tracks.Count == 0
            ? (open.Id is null ? "Nothing played yet." : "Empty. Use “Add to playlist…” on an album or a track.")
            : hidden > 0 ? $"{hidden} track(s) are in another folder: open that folder to play them." : "";
        Entries.Items.Clear();
        for (var i = 0; i < open.Tracks.Count; i++)
        {
            var t = open.Tracks[i];
            var g = new Grid { ColumnSpacing = 8, Padding = new Thickness(0, 4, 0, 4) };
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            g.Children.Add(new TextBlock
            {
                Text = $"{t.Title} · {t.Artist}", TextTrimming = TextTrimming.CharacterEllipsis, VerticalAlignment = VerticalAlignment.Center,
                Foreground = Res(t.Key is null ? "TextFillColorTertiaryBrush" : "TextFillColorPrimaryBrush"),
            });
            if (open.Id is { } pid)
            {
                var remove = new Button { Content = "Remove" };
                var rec = t.RecordingId;
                remove.Click += async (_, _) => { App.Shell.Run("playlists.remove", new { id = pid, recording = rec }); await Task.Delay(150); await OpenAsync(pid, null); };
                Grid.SetColumn(remove, 1); g.Children.Add(remove);
            }
            Entries.Items.Add(new ListViewItem { Content = g, Tag = i, IsEnabled = t.Key is not null });
        }
    }

    private async void OnOpenList(object sender, ItemClickEventArgs e) { if (e.ClickedItem is ListViewItem { Tag: long id }) await OpenAsync(id, null); }
    private async void OnRecent(object sender, RoutedEventArgs e) => await OpenAsync(null, "recent");
    private async void OnMost(object sender, RoutedEventArgs e) => await OpenAsync(null, "most");
    private async void OnBack(object sender, RoutedEventArgs e) => await ShowListsAsync();
    private void OnEntry(object sender, ItemClickEventArgs e) { if (open is not null && e.ClickedItem is ListViewItem { Tag: int i }) App.Shell.Run("playlists.play", new { id = open.Id, kind = openKind, index = i }); }
    private void OnPlay(object sender, RoutedEventArgs e) { if (open is not null) App.Shell.Run("playlists.play", new { id = open.Id, kind = openKind, index = 0 }); }
    private void OnShuffle(object sender, RoutedEventArgs e) { if (open is not null) App.Shell.Run("playlists.play", new { id = open.Id, kind = openKind, index = 0, shuffle = true }); }

    private async void OnExport(object sender, RoutedEventArgs e)
    {
        if (open is null) return;
        var picker = new Windows.Storage.Pickers.FileSavePicker { SuggestedFileName = open.Name };
        picker.FileTypeChoices.Add("M3U8 playlist", [".m3u8"]);
        WinRT.Interop.InitializeWithWindow.Initialize(picker, WinRT.Interop.WindowNative.GetWindowHandle(App.Window));
        var file = await picker.PickSaveFileAsync();
        if (file is null) return;
        var saved = await App.Shell.AskAsync("playlists.export", new { id = open.Id, kind = openKind, path = file.Path });
        if (saved is not null) App.Shell.Inform($"Saved {saved}");
    }

    private async void OnDeleteList(object sender, RoutedEventArgs e)
    {
        if (open?.Id is not { } id) return;
        var d = new ContentDialog { Title = $"Delete “{open.Name}”?", Content = "The playlist is deleted; the music stays in your library.", PrimaryButtonText = "Delete", CloseButtonText = "Cancel", DefaultButton = ContentDialogButton.Close, XamlRoot = XamlRoot };
        if (await d.ShowAsync() != ContentDialogResult.Primary) return;
        await App.Shell.AskAsync("playlists.delete", new { id });
        await ShowListsAsync();
    }

    private void OnNewName(object sender, TextChangedEventArgs e) => Create.IsEnabled = NewName.Text.Trim().Length > 0;
    private void OnNewNameKey(object sender, KeyRoutedEventArgs e) { if (e.Key == Windows.System.VirtualKey.Enter && Create.IsEnabled) { OnCreate(sender, e); e.Handled = true; } }
    private async void OnCreate(object sender, RoutedEventArgs e)
    {
        await App.Shell.AskAsync("playlists.create", new { name = NewName.Text.Trim() });
        NewName.Text = "";
        await ShowListsAsync();
    }
}
