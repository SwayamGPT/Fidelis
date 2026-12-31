using System.ComponentModel;
using Fidelis.Core;
using Fidelis.WinUI.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Media.Imaging;
using Microsoft.UI.Xaml.Navigation;
using Windows.ApplicationModel.DataTransfer;

namespace Fidelis.WinUI.Pages;

/// <summary>Spotify (optional): Fidelis remote-controls the Spotify app; its audio never passes through Fidelis.</summary>
public sealed partial class SpotifyPage : Page
{
    private SpotifySetup? setup;
    private IReadOnlyList<SpotifyItem>? shownResults;

    public SpotifyPage() { InitializeComponent(); }

    protected override async void OnNavigatedTo(NavigationEventArgs e)
    {
        App.Shell.PropertyChanged += OnShell;
        Show();
        var json = await App.Shell.AskQuietAsync("spotify.setup");
        if (!string.IsNullOrEmpty(json)) { setup = BridgeJson.Read<SpotifySetup>(System.Text.Json.JsonDocument.Parse(json).RootElement); ShowSetup(); }
    }
    protected override void OnNavigatedFrom(NavigationEventArgs e) => App.Shell.PropertyChanged -= OnShell;
    private void OnShell(object? s, PropertyChangedEventArgs e) { if (e.PropertyName == nameof(Shell.Spotify)) Show(); }

    private static Visibility Vis(bool b) => b ? Visibility.Visible : Visibility.Collapsed;
    private static Brush Res(string key) => (Brush)Application.Current.Resources[key];

    private void Show()
    {
        var sp = App.Shell.Spotify;
        if (sp is null) return;
        var connected = sp.ClientId is not null && sp.LoggedIn;
        SetupPanel.Visibility = Vis(!connected);
        SearchRow.Visibility = Results.Visibility = Vis(connected);
        if (!connected)
        {
            ClientIdPanel.Visibility = Vis(sp.ClientId is null);
            ConnectButton.Visibility = Vis(sp.ClientId is not null);
            SetupIntro.Text = sp.ClientId is null
                ? "Spotify (optional). Fidelis remote-controls the Spotify app; Spotify audio never passes through Fidelis and is never bit-perfect."
                : "Connect your Spotify account (Premium). Fidelis remote-controls the Spotify app and stores only the login token; Spotify audio is never bit-perfect.";
            ConnectButton.Content = sp.Busy ? "Waiting for your browser…" : "Connect Spotify";
            ConnectButton.IsEnabled = !sp.Busy;
            Message.Text = sp.Message ?? ""; Message.Visibility = Vis(sp.Message is not null);
            return;
        }
        Go.IsEnabled = !sp.Busy && Query.Text.Trim().Length > 0;
        ResultMessage.Text = sp.Message ?? ""; ResultMessage.Visibility = Vis(sp.Message is not null);
        if (!ReferenceEquals(shownResults, sp.Results))
        {
            shownResults = sp.Results;
            Results.Items.Clear();
            foreach (var item in sp.Results) Results.Items.Add(Row(item));
        }
    }

    private static ListViewItem Row(SpotifyItem item)
    {
        var g = new Grid { ColumnSpacing = 12, Padding = new Thickness(0, 6, 0, 6) };
        g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(48) });
        g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        g.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        g.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        g.Children.Add(new Border
        {
            Width = 48, Height = 48, CornerRadius = new CornerRadius(4), Background = Res("ControlFillColorSecondaryBrush"),
            Child = new Image { Stretch = Stretch.UniformToFill, Source = item.CoverUrl is { } u ? new BitmapImage(new Uri(u)) { DecodePixelWidth = 96 } : null },
        });
        var t = new StackPanel { VerticalAlignment = VerticalAlignment.Center };
        t.Children.Add(new TextBlock { Text = item.Title, Style = (Style)Application.Current.Resources["BodyStrongTextBlockStyle"], TextTrimming = TextTrimming.CharacterEllipsis });
        t.Children.Add(new TextBlock { Text = $"{string.Join(", ", item.Artists)} · {item.Album}", Style = (Style)Application.Current.Resources["CaptionTextBlockStyle"], Foreground = Res("TextFillColorSecondaryBrush"), TextTrimming = TextTrimming.CharacterEllipsis });
        Grid.SetColumn(t, 1); g.Children.Add(t);
        var d = new TextBlock { Text = Fmt.Time(item.DurationMs), VerticalAlignment = VerticalAlignment.Center, Style = (Style)Application.Current.Resources["CaptionTextBlockStyle"] };
        Grid.SetColumn(d, 2); g.Children.Add(d);
        var open = new HyperlinkButton { Content = "Open in Spotify", VerticalAlignment = VerticalAlignment.Center };
        open.Click += (_, _) => _ = Windows.System.Launcher.LaunchUriAsync(new Uri(item.Link));
        Grid.SetColumn(open, 3); g.Children.Add(open);
        return new ListViewItem { Content = g, Tag = item };
    }

    private void ShowSetup()
    {
        if (setup is null) return;
        SetupRows.Children.Clear();
        foreach (var (label, value) in new[] { ("Windows", setup.DesktopRedirect), ("Phone", setup.AndroidRedirect), ("Android package", setup.AndroidPackage) })
        {
            var g = new Grid { ColumnSpacing = 8 };
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(130) });
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            g.Children.Add(new TextBlock { Text = label, VerticalAlignment = VerticalAlignment.Center, Foreground = Res("TextFillColorTertiaryBrush") });
            var v = new TextBlock { Text = value, VerticalAlignment = VerticalAlignment.Center, IsTextSelectionEnabled = true, TextWrapping = TextWrapping.Wrap };
            Grid.SetColumn(v, 1); g.Children.Add(v);
            var copy = new Button { Content = "Copy" };
            copy.Click += (_, _) => { var p = new DataPackage(); p.SetText(value); Clipboard.SetContent(p); App.Shell.Inform($"Copied: {value}"); };
            Grid.SetColumn(copy, 2); g.Children.Add(copy);
            SetupRows.Children.Add(g);
        }
    }

    private void OnClientIdText(object sender, TextChangedEventArgs e) => SaveId.IsEnabled = ClientId.Text.Trim().Length > 0;
    private void OnSaveId(object sender, RoutedEventArgs e) => App.Shell.Run("spotify.setClientId", new { id = ClientId.Text.Trim() });
    private void OnConnect(object sender, RoutedEventArgs e) => App.Shell.Run("spotify.login");
    private void OnDisconnect(object sender, RoutedEventArgs e) => App.Shell.Run("spotify.logout");
    private void OnDashboard(object sender, RoutedEventArgs e) { if (setup is not null) _ = Windows.System.Launcher.LaunchUriAsync(new Uri(setup.DashboardUrl)); }
    private void OnQueryText(object sender, TextChangedEventArgs e) => Go.IsEnabled = App.Shell.Spotify?.Busy != true && Query.Text.Trim().Length > 0;
    private void OnQueryKey(object sender, KeyRoutedEventArgs e) { if (e.Key == Windows.System.VirtualKey.Enter && Go.IsEnabled) { OnSearch(sender, e); e.Handled = true; } }
    private void OnSearch(object sender, RoutedEventArgs e) => App.Shell.Run("spotify.search", new { query = Query.Text.Trim() });
    private void OnPlay(object sender, ItemClickEventArgs e)
    {
        if (e.ClickedItem is ListViewItem { Tag: SpotifyItem item }) App.Shell.Run("spotify.play", new { uri = item.Uri });
        else if (e.ClickedItem is Grid { Parent: ListViewItem { Tag: SpotifyItem i2 } }) App.Shell.Run("spotify.play", new { uri = i2.Uri });
    }
}
