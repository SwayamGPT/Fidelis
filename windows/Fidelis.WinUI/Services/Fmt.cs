using System.Collections.ObjectModel;
using System.Globalization;

namespace Fidelis.WinUI.Services;

/// <summary>Numbers as the old app showed them.</summary>
public static class Fmt
{
    private static readonly CultureInfo Inv = CultureInfo.InvariantCulture;
    public static string Mb(long bytes) => bytes >= 1_000_000_000 ? (bytes / 1e9).ToString("0.0", Inv) + " GB" : (bytes / 1e6).ToString("0", Inv) + " MB";
    public static string Khz(int rate) => rate % 1000 == 0 ? (rate / 1000).ToString(Inv) : (rate / 1000.0).ToString("0.#", Inv);
    public static string Time(long ms) { var t = TimeSpan.FromMilliseconds(Math.Max(0, ms)); return t.TotalHours >= 1 ? t.ToString(@"h\:mm\:ss", Inv) : t.ToString(@"m\:ss", Inv); }
    public static string MbPerSec(long bytesPerSec) => (bytesPerSec / 1e6).ToString("0.0", Inv) + " MB/s";

    /// <summary>
    /// Makes <paramref name="target"/> match <paramref name="items"/> in place (by key), so a list that changes many times a
    /// second keeps its scroll position and selection instead of being rebuilt.
    /// </summary>
    public static void Sync<T>(ObservableCollection<T> target, IReadOnlyList<T> items, Func<T, string> key)
    {
        var wanted = new HashSet<string>(items.Select(key));
        for (var i = target.Count - 1; i >= 0; i--) if (!wanted.Contains(key(target[i]))) target.RemoveAt(i);
        for (var i = 0; i < items.Count; i++)
        {
            var k = key(items[i]);
            var at = -1;
            for (var j = i; j < target.Count; j++) if (key(target[j]) == k) { at = j; break; }
            if (at < 0) target.Insert(i, items[i]);
            else
            {
                if (at != i) target.Move(at, i);
                if (!Equals(target[i], items[i])) target[i] = items[i];
            }
        }
    }
}
