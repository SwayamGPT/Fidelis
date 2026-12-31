using Fidelis.Core;
using Fidelis.WinUI.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media.Imaging;

namespace Fidelis.WinUI.Controls;

/// <summary>What the Spotify app plays under Fidelis' remote control, with Spotify's attribution and a link back.</summary>
public sealed partial class SpotifyBar : UserControl
{
    private string? link, coverUrl;
    private bool seeking;

    public SpotifyBar() { InitializeComponent(); Seek.AddHandler(PointerPressedEvent, new PointerEventHandler((_, _) => seeking = true), true); }

    public void Show(SpotifyPlayback p)
    {
        var item = p.Item;
        if (item is null) return;
        Title.Text = item.Title;
        Artists.Text = $"{string.Join(", ", item.Artists)} · {item.Album}";
        Attribution.Text = "Content supplied and made available by Spotify" + (p.Device is { } d ? $" · playing on {d}" : "") +
                           " · played by the Spotify app, not by Fidelis' bit-perfect engine";
        link = item.Link;
        if (coverUrl != item.CoverUrl)
        {
            coverUrl = item.CoverUrl;
            Cover.Source = item.CoverUrl is { } u ? new BitmapImage(new Uri(u)) { DecodePixelWidth = 144 } : null;
        }
        Toggle.Content = p.Playing ? "Pause" : "Play";
        Seek.Maximum = Math.Max(1, item.DurationMs);
        if (!seeking) Seek.Value = Math.Min(p.PositionMs, item.DurationMs);
        Elapsed.Text = Fmt.Time(seeking ? (long)Seek.Value : p.PositionMs);
        Total.Text = Fmt.Time(item.DurationMs);
    }

    private void OnSeekReleased(object sender, PointerRoutedEventArgs e) { if (seeking) { seeking = false; App.Shell.Run("spotify.seek", new { ms = (long)Seek.Value }); } }
    private void OnSeekKey(object sender, KeyRoutedEventArgs e) => App.Shell.Run("spotify.seek", new { ms = (long)Seek.Value });
    private void OnPrevious(object sender, RoutedEventArgs e) => App.Shell.Run("spotify.previous");
    private void OnNext(object sender, RoutedEventArgs e) => App.Shell.Run("spotify.next");
    private void OnToggle(object sender, RoutedEventArgs e) => App.Shell.Run("spotify.toggle");
    private void OnOpen(object sender, RoutedEventArgs e) { if (link is not null) _ = Windows.System.Launcher.LaunchUriAsync(new Uri(link)); }
}
