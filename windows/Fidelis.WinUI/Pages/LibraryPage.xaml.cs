using System.ComponentModel;
using Fidelis.Core;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Navigation;

namespace Fidelis.WinUI.Pages;

public sealed partial class LibraryPage : Page
{
    private Album? open;

    public LibraryPage() { InitializeComponent(); }

    protected override void OnNavigatedTo(NavigationEventArgs e) { App.Shell.PropertyChanged += OnShell; Show(); }
    protected override void OnNavigatedFrom(NavigationEventArgs e) => App.Shell.PropertyChanged -= OnShell;
    private void OnShell(object? s, PropertyChangedEventArgs e) { if (e.PropertyName is nameof(Services.Shell.Library) or nameof(Services.Shell.App)) Show(); }

    private void Show()
    {
        var all = App.Shell.Library;
        var f = Filter.Text.Trim();
        var shown = f.Length == 0 ? all : all.Where(a => a.Title.Contains(f, StringComparison.CurrentCultureIgnoreCase) || a.Artist.Contains(f, StringComparison.CurrentCultureIgnoreCase)).ToList();
        Albums.ItemsSource = shown;
        var source = App.Shell.App?.Source ?? "No library";
        Summary.Text = all.Count == 0 ? $"{source} · open a folder of music to begin" : $"{source} · {all.Count} albums · {all.Sum(a => a.Tracks.Count)} tracks";
        if (open is not null) { open = all.FirstOrDefault(a => a.Key == open.Key); if (open is null) OnBack(this, new RoutedEventArgs()); else Tracks.ItemsSource = open.Tracks; }
    }

    private void OnFilter(object sender, TextChangedEventArgs e) => Show();

    private void OnAlbum(object sender, ItemClickEventArgs e)
    {
        if (e.ClickedItem is not Album a) return;
        open = a;
        AlbumTitle.Text = a.Title;
        AlbumArtist.Text = a.Year is int y ? $"{a.Artist} · {y} · {a.Tracks.Count} tracks" : $"{a.Artist} · {a.Tracks.Count} tracks";
        Tracks.ItemsSource = a.Tracks;
        Albums.Visibility = Visibility.Collapsed; Detail.Visibility = Visibility.Visible;
    }

    private void OnBack(object sender, RoutedEventArgs e) { open = null; Detail.Visibility = Visibility.Collapsed; Albums.Visibility = Visibility.Visible; }

    private void OnTrack(object sender, ItemClickEventArgs e)
    {
        if (open is null || e.ClickedItem is not Track t) return;
        App.Shell.Run("library.playAlbum", new { album = open.Key, start = open.Tracks.ToList().FindIndex(x => x.Key == t.Key) });
    }

    private void OnPlayAlbum(object sender, RoutedEventArgs e) { if (open is not null) App.Shell.Run("library.playAlbum", new { album = open.Key, start = 0 }); }
    private void OnShuffleAlbum(object sender, RoutedEventArgs e) { if (open is not null) App.Shell.Run("library.shuffle", new { album = open.Key }); }
    private void OnHub(object sender, RoutedEventArgs e) => App.Shell.Run("library.useHub");
    private void OnShuffleAll(object sender, RoutedEventArgs e) => App.Shell.Run("library.shuffle", new { album = (string?)null });
    private void OnPlayNext(object sender, RoutedEventArgs e) { if (open is not null) App.Shell.Run("library.playNext", new { keys = open.Tracks.Select(t => t.Key) }); }
    private void OnAddToQueue(object sender, RoutedEventArgs e) { if (open is not null) App.Shell.Run("library.addToQueue", new { keys = open.Tracks.Select(t => t.Key) }); }

    private async void OnAddToPlaylist(object sender, RoutedEventArgs e) { if (open is not null) await Services.PlaylistPicker.AddAsync(XamlRoot, open.Tracks.Select(t => t.Key).ToList()); }

    /// <summary>A track's own menu (right-click): play next, add to queue, add to playlist.</summary>
    private void OnTrackMenu(object sender, Microsoft.UI.Xaml.Input.RightTappedRoutedEventArgs e)
    {
        if (sender is not FrameworkElement { DataContext: Track t } el) return;
        var menu = new MenuFlyout();
        void Item(string text, Action a) { var i = new MenuFlyoutItem { Text = text }; i.Click += (_, _) => a(); menu.Items.Add(i); }
        Item("Play next", () => App.Shell.Run("library.playNext", new { keys = new[] { t.Key } }));
        Item("Add to queue", () => App.Shell.Run("library.addToQueue", new { keys = new[] { t.Key } }));
        Item("Add to playlist…", () => _ = Services.PlaylistPicker.AddAsync(XamlRoot, [t.Key]));
        menu.ShowAt(el, e.GetPosition(el));
        e.Handled = true;
    }

    private async void OnDelete(object sender, RoutedEventArgs e)
    {
        if (open is null) return;
        var a = open;
        var ask = new ContentDialog
        {
            XamlRoot = XamlRoot, Title = $"Delete “{a.Title}”?", PrimaryButtonText = "Move to Recycle Bin", CloseButtonText = "Cancel",
            Content = $"The {a.Tracks.Count} files of this album go to the Recycle Bin, where you can restore them.", DefaultButton = ContentDialogButton.Close,
        };
        if (await ask.ShowAsync() != ContentDialogResult.Primary) return;
        var note = await App.Shell.AskAsync("library.delete", new { keys = a.Tracks.Select(t => t.Key) });
        if (note is not null) App.Shell.Notice = note.Trim('"');
        OnBack(this, new RoutedEventArgs());
    }

    private async void OnOpenFolder(object sender, RoutedEventArgs e)
    {
        var picker = new Windows.Storage.Pickers.FolderPicker();
        picker.FileTypeFilter.Add("*");
        WinRT.Interop.InitializeWithWindow.Initialize(picker, WinRT.Interop.WindowNative.GetWindowHandle(App.Window));
        if (await picker.PickSingleFolderAsync() is { } folder) App.Shell.Run("library.openFolder", new { path = folder.Path });
    }
}
