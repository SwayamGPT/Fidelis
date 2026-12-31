using System.ComponentModel;
using Fidelis.Core;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Navigation;

namespace Fidelis.WinUI.Pages;

/// <summary>The DJ: sessions from the library with a reason for each pick, the optional model's requests and ideas.</summary>
public sealed partial class DjPage : Page
{
    private SessionKind kind = SessionKind.MIX;
    private bool controlsSet;

    public DjPage() { InitializeComponent(); }

    protected override void OnNavigatedTo(NavigationEventArgs e) { App.Shell.PropertyChanged += OnShell; Show(); }
    protected override void OnNavigatedFrom(NavigationEventArgs e) => App.Shell.PropertyChanged -= OnShell;
    private void OnShell(object? s, PropertyChangedEventArgs e)
    {
        if (e.PropertyName is nameof(Services.Shell.Dj) or nameof(Services.Shell.DjModel) or nameof(Services.Shell.Player)) Show();
    }

    private static Visibility Vis(bool b) => b ? Visibility.Visible : Visibility.Collapsed;

    private void Show()
    {
        var d = App.Shell.Dj;
        var m = App.Shell.DjModel;
        var current = App.Shell.Player?.Current;
        OffPanel.Visibility = Vis(d is { Enabled: false });
        OnPanel.Visibility = Vis(d is { Enabled: true });
        if (d is not { Enabled: true }) return;

        if (!controlsSet) { kind = d.Kind; Exploratory.Value = d.Controls.Exploratory; Energetic.Value = d.Controls.Energetic; Varied.Value = d.Controls.Varied; controlsSet = true; }
        KindArtist.Visibility = KindAlbum.Visibility = Vis(current is not null);
        if (current is null && kind is SessionKind.ARTIST or SessionKind.ALBUM) kind = SessionKind.MIX;
        foreach (var b in new[] { KindMix, KindDiscovery, KindLive, KindArtist, KindAlbum }) b.IsChecked = (string)b.Tag == kind.ToString();

        // The model (optional)
        var hasModel = m is { Installed.Count: > 0 };
        AskPanel.Visibility = Vis(hasModel);
        Ideas.Visibility = Vis(m is { OfflineIdeas: true } or { OnlineIdeas: true });
        Text(ModelMessage, m?.Message);
        Text(Intro, m?.Intro is { } i ? $"Up next: {i}" : null);
        Text(IntroNote, m?.IntroNote);
        IdeaList.Children.Clear();
        foreach (var idea in m?.Ideas ?? [])
        {
            var stage = idea.Stage switch
            {
                IdeaStage.SUGGESTED_NOT_CHECKED => "Suggested · not checked",
                IdeaStage.SEARCHED_NOT_FOUND => "Searched · not found",
                IdeaStage.FOUND_IN_SEARCH => $"Found in search · {idea.Where}",
                _ => $"Available · {idea.Where}",
            };
            var s = idea.Suggestion;
            var parts = new[] { stage, s.Reason }.Where(x => !string.IsNullOrWhiteSpace(x));
            IdeaList.Children.Add(new TextBlock
            {
                Text = $"{s.Artist}{(s.Title is { } t ? " · " + t : "")} — {string.Join(" · ", parts)}",
                TextWrapping = TextWrapping.Wrap, Style = (Style)Application.Current.Resources["CaptionTextBlockStyle"],
            });
        }

        // The session
        Start.Content = d.SessionId is null ? "Start" : "New session";
        Skip.Visibility = Vis(d.SessionId is not null);
        Waiting.IsOpen = d.StartsAfterCurrent;
        Text(Message, d.Message);
        Text(Learning, d.Queued > 0
            ? $"Still learning your library: {d.Analysed} of {d.Analysed + d.Queued} tracks measured. Tempo, key and energy reasons appear as they are."
            : null);

        Segments.Children.Clear();
        foreach (var seg in d.Picks.GroupBy(p => p.Segment))
        {
            var card = new StackPanel { Spacing = 8 };
            card.Children.Add(new TextBlock { Text = $"SEGMENT {seg.Key + 1}", Style = (Style)Application.Current.Resources["CaptionTextBlockStyle"], Foreground = Brush("TextFillColorTertiaryBrush") });
            foreach (var p in seg)
            {
                card.Children.Add(new TextBlock { Text = $"{p.Artist} · {p.Title}", TextTrimming = TextTrimming.CharacterEllipsis });
                card.Children.Add(new TextBlock { Text = string.Join(" · ", p.Reasons), TextWrapping = TextWrapping.Wrap, Style = (Style)Application.Current.Resources["CaptionTextBlockStyle"], Foreground = Brush("AccentTextFillColorPrimaryBrush") });
            }
            Segments.Children.Add(new Border
            {
                Child = card, Padding = new Thickness(16), CornerRadius = new CornerRadius(8),
                Background = Brush("CardBackgroundFillColorDefaultBrush"), BorderBrush = Brush("CardStrokeColorDefaultBrush"), BorderThickness = new Thickness(1),
            });
        }

        PastHeader.Visibility = Vis(d.Past.Count > 0);
        Past.Children.Clear();
        foreach (var s in d.Past)
        {
            var when = DateTimeOffset.FromUnixTimeMilliseconds(s.StartedAt).LocalDateTime;
            var k = s.Kind.Length > 0 ? char.ToUpperInvariant(s.Kind[0]) + s.Kind[1..].ToLowerInvariant() : s.Kind;
            Past.Children.Add(new TextBlock { Text = $"{k} · {when:g} · {s.Picked} picked, {s.Played} played, {s.Skipped} skipped" });
        }
    }

    private static Microsoft.UI.Xaml.Media.Brush Brush(string key) => (Microsoft.UI.Xaml.Media.Brush)Application.Current.Resources[key];
    private static void Text(TextBlock t, string? s) { t.Text = s ?? ""; t.Visibility = Vis(!string.IsNullOrEmpty(s)); }

    private void OnTurnOn(object sender, RoutedEventArgs e) => App.Shell.Run("dj.setEnabled", new { on = true });

    private void OnKind(object sender, RoutedEventArgs e)
    {
        if (sender is ToggleButton b && Enum.TryParse<SessionKind>((string)b.Tag, out var k)) kind = k;
        Show();
    }

    private void OnStart(object sender, RoutedEventArgs e) => App.Shell.Run("dj.start", new
    {
        kind = kind.ToString(),
        seedKey = App.Shell.Player?.Current?.Key,
        exploratory = Exploratory.Value, energetic = Energetic.Value, varied = Varied.Value,
    });

    private void OnSkip(object sender, RoutedEventArgs e) => App.Shell.Run("dj.skipSegment");
    private void OnPlayNow(object sender, RoutedEventArgs e) => App.Shell.Run("dj.playNow");
    private void OnAskText(object sender, TextChangedEventArgs e) => AskPlay.IsEnabled = !string.IsNullOrWhiteSpace(AskBox.Text);
    private void OnAskKey(object sender, KeyRoutedEventArgs e) { if (e.Key == Windows.System.VirtualKey.Enter && AskPlay.IsEnabled) { OnAsk(sender, e); e.Handled = true; } }
    private void OnAsk(object sender, RoutedEventArgs e) => App.Shell.Run("djModel.request", new { text = AskBox.Text.Trim() });
    private void OnIdeas(object sender, RoutedEventArgs e) => App.Shell.Run("djModel.findIdeas");
}
