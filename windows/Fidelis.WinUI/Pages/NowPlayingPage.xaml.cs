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

    protected override void OnNavigatedTo(NavigationEventArgs e) { App.Shell.PropertyChanged += OnShell; Show(); }
    protected override void OnNavigatedFrom(NavigationEventArgs e) => App.Shell.PropertyChanged -= OnShell;
    private void OnShell(object? s, PropertyChangedEventArgs e) { if (e.PropertyName == nameof(Services.Shell.Player)) Show(); }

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
        await App.Shell.AskBoolAsync("favourite.toggle", new { key });
        await ShowFavouriteAsync(key);
    }

    private async void OnAddToPlaylist(object sender, RoutedEventArgs e) { if (shownTrack is { } key) await Services.PlaylistPicker.AddAsync(XamlRoot, [key]); }

    private void Show()
    {
        var p = App.Shell.Player;
        var t = p?.Current;
        TrackTitle.Text = t?.Title ?? "Nothing playing";
        TrackArtist.Text = t is null ? "Pick something in the Library." : t.ArtistAlbum;
        TrackFormat.Text = t is null ? "" : $"{t.Codec} {t.Format}" + (t.Streamed ? " · streamed" : "");
        if (t?.Key != shownTrack)
        {
            shownTrack = t?.Key;
            Cover.Source = null;
            if (t is not null && !t.Streamed) { Services.Covers.Into(Cover, Services.Covers.Track(t.Key), 560); _ = ShowFavouriteAsync(t.Key); }
            // Favourites and playlists hold library tracks (not streams).
            TrackActions.Visibility = t is not null && !t.Streamed ? Visibility.Visible : Visibility.Collapsed;
        }
        Badge.Text = p?.Badge ?? "No output";
        Device.Text = p?.DeviceName ?? "";
        ErrorBar.Message = p?.Error ?? "";
        ErrorBar.IsOpen = !string.IsNullOrEmpty(p?.Error);
        RetryButton.Visibility = p?.State is PlayState.RETRY_REQUIRED or PlayState.SOURCE_UNAVAILABLE ? Visibility.Visible : Visibility.Collapsed;
        // The queue after the playing track (reordering applies to the whole queue, by key).
        var items = p is null ? [] : p.Queue.Skip(Math.Max(0, p.Index + 1)).ToList();
        QueueHeader.Text = items.Count == 0 ? "Queue · empty" : $"Queue · {items.Count} next";
        var keys = items.Select(i => i.Key).ToList();
        if (keys.SequenceEqual(shownKeys)) return;
        shownKeys = keys;
        queue.Clear();
        foreach (var i in items) queue.Add(i);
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

    private void OnRetry(object sender, RoutedEventArgs e) => App.Shell.Run("player.retryStream");
}
