using Fidelis.Core;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Media.Imaging;

namespace Fidelis.WinUI.Services;

/// <summary>
/// Covers as images: the core writes each one to a file once (art.track, art.album); this keeps the answers
/// (including "none") so a page that redraws never asks twice.
/// </summary>
public static class Covers
{
    private static readonly Dictionary<string, Task<ArtFile?>> Asked = [];

    /// <summary>A library track's embedded cover.</summary>
    public static Task<ArtFile?> Track(string key) => Ask("t|" + key, "art.track", new { key });

    /// <summary>A cover found by name (search results, downloads).</summary>
    public static Task<ArtFile?> Album(string artist, string? album) =>
        string.IsNullOrWhiteSpace(artist) || string.IsNullOrWhiteSpace(album) ? Task.FromResult<ArtFile?>(null)
            : Ask($"a|{artist}|{album}", "art.album", new { artist, album });

    private static Task<ArtFile?> Ask(string id, string method, object p)
    {
        lock (Asked)
        {
            if (Asked.TryGetValue(id, out var t)) return t;
            t = Fetch(method, p);
            Asked[id] = t;
            // Keep the cache bounded; a long session browses many covers.
            if (Asked.Count > 1500) Asked.Remove(Asked.Keys.First());
            return t;
        }
    }

    private static async Task<ArtFile?> Fetch(string method, object p)
    {
        var json = await App.Shell.AskQuietAsync(method, p);
        if (string.IsNullOrEmpty(json) || json == "null") return null;
        return BridgeJson.Read<ArtFile>(System.Text.Json.JsonDocument.Parse(json).RootElement);
    }

    public static ImageSource Image(ArtFile a, int decodeWidth = 0)
    {
        var b = new BitmapImage(new Uri(a.Path));
        if (decodeWidth > 0) b.DecodePixelWidth = decodeWidth;
        return b;
    }

    /// <summary>Sets <paramref name="target"/> to the cover once it is known; nothing if there is none or the target moved on.</summary>
    public static async void Into(Microsoft.UI.Xaml.Controls.Image target, Task<ArtFile?> cover, int decodeWidth = 0)
    {
        var expected = cover;
        target.Tag = expected;
        var a = await cover;
        if (a is not null && ReferenceEquals(target.Tag, expected)) target.Source = Image(a, decodeWidth);
    }
}
