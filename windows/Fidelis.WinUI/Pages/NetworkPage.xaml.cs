using Fidelis.Core;
using Fidelis.WinUI.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Navigation;

namespace Fidelis.WinUI.Pages;

/// <summary>Network sources: Subsonic (original files), WebDAV, SMB. Add, check, browse, play.</summary>
public sealed partial class NetworkPage : Page
{
    private static readonly string[] Kinds = ["subsonic", "webdav", "smb"];
    private SourceView? current;
    private readonly List<EntryView> path = [];
    private string? pin;

    public NetworkPage() { InitializeComponent(); }
    protected override async void OnNavigatedTo(NavigationEventArgs e) => await ShowListAsync();

    private static Brush Res(string key) => (Brush)Application.Current.Resources[key];
    private static T? Parse<T>(string? json) => string.IsNullOrEmpty(json) ? default : BridgeJson.Read<T>(System.Text.Json.JsonDocument.Parse(json).RootElement);
    private static Visibility Vis(bool b) => b ? Visibility.Visible : Visibility.Collapsed;

    private void Mode(string m)
    {
        ListPanel.Visibility = Vis(m == "list"); BrowsePanel.Visibility = Vis(m == "browse"); AddPanel.Visibility = Vis(m == "add");
        Add.Visibility = Vis(m == "list"); Back.Visibility = Vis(m != "list");
    }

    private async Task ShowListAsync()
    {
        current = null; path.Clear();
        Mode("list");
        Heading.Text = "Network sources";
        Subheading.Text = "Subsonic, WebDAV and SMB. Fidelis fetches the original file and verifies it like a local one.";
        var list = Parse<List<SourceView>>(await App.Shell.AskAsync("network.list")) ?? [];
        Empty.Visibility = Vis(list.Count == 0);
        Sources.Items.Clear();
        foreach (var s in list)
        {
            var g = new Grid { ColumnSpacing = 8, Padding = new Thickness(0, 6, 0, 6) };
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            var t = new StackPanel();
            t.Children.Add(new TextBlock { Text = s.Name, Style = (Style)Application.Current.Resources["BodyStrongTextBlockStyle"] });
            t.Children.Add(new TextBlock { Text = $"{s.Kind} · {s.Url}" + (s.Pinned ? " · pinned" : ""), Style = (Style)Application.Current.Resources["CaptionTextBlockStyle"], Foreground = Res("TextFillColorSecondaryBrush") });
            g.Children.Add(t);
            var remove = new Button { Content = "Remove", VerticalAlignment = VerticalAlignment.Center };
            var id = s.Id;
            remove.Click += async (_, _) =>
            {
                var d = new ContentDialog { Title = $"Remove “{s.Name}”?", Content = "Fidelis forgets this source and its password. Nothing on the server changes.", PrimaryButtonText = "Remove", CloseButtonText = "Cancel", DefaultButton = ContentDialogButton.Close, XamlRoot = XamlRoot };
                if (await d.ShowAsync() != ContentDialogResult.Primary) return;
                await App.Shell.AskAsync("network.remove", new { id });
                await ShowListAsync();
            };
            Grid.SetColumn(remove, 1); g.Children.Add(remove);
            Sources.Items.Add(new ListViewItem { Content = g, Tag = s });
        }
    }

    private async Task BrowseAsync()
    {
        if (current is null) return;
        Mode("browse");
        Heading.Text = current.Name;
        Subheading.Text = path.Count == 0 ? current.Url : string.Join(" / ", path.Select(p => p.Name));
        Entries.Items.Clear();
        BrowseError.Visibility = Visibility.Collapsed;
        Spinner.IsActive = true;
        var at = path.LastOrDefault()?.Path ?? "";
        var json = await App.Shell.AskQuietAsync("network.browse", new { id = current.Id, path = at });
        Spinner.IsActive = false;
        var list = Parse<List<EntryView>>(json);
        if (list is null) { BrowseError.Text = "Could not list this folder. Check that the server is reachable and the login is right."; BrowseError.Visibility = Visibility.Visible; return; }
        foreach (var e in list)
        {
            var g = new Grid { ColumnSpacing = 10, Padding = new Thickness(0, 4, 0, 4) };
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            g.Children.Add(new FontIcon { Glyph = e.Dir ? "\uE8B7" : "\uE8D6", FontSize = 14, Foreground = Res(e.Dir || e.Playable ? "TextFillColorSecondaryBrush" : "TextFillColorDisabledBrush") });
            var n = new TextBlock { Text = e.Name, TextTrimming = TextTrimming.CharacterEllipsis, Foreground = Res(e.Dir || e.Playable ? "TextFillColorPrimaryBrush" : "TextFillColorTertiaryBrush") };
            Grid.SetColumn(n, 1); g.Children.Add(n);
            if (e.Size is { } size) { var sz = new TextBlock { Text = Fmt.Mb(size), Style = (Style)Application.Current.Resources["CaptionTextBlockStyle"], Foreground = Res("TextFillColorTertiaryBrush") }; Grid.SetColumn(sz, 2); g.Children.Add(sz); }
            Entries.Items.Add(new ListViewItem { Content = g, Tag = e, IsEnabled = e.Dir || e.Playable });
        }
    }

    private async void OnSource(object sender, ItemClickEventArgs e)
    {
        if (e.ClickedItem is not ListViewItem { Tag: SourceView s }) return;
        current = s; path.Clear();
        await BrowseAsync();
    }

    private async void OnEntry(object sender, ItemClickEventArgs e)
    {
        if (current is null || e.ClickedItem is not ListViewItem { Tag: EntryView entry }) return;
        if (entry.Dir) { path.Add(entry); await BrowseAsync(); return; }
        App.Shell.Run("network.play", new { id = current.Id, path = path.LastOrDefault()?.Path ?? "", file = entry.Path });
    }

    private async void OnBack(object sender, RoutedEventArgs e)
    {
        if (AddPanel.Visibility == Visibility.Visible || current is null) { await ShowListAsync(); return; }
        if (path.Count > 0) { path.RemoveAt(path.Count - 1); await BrowseAsync(); }
        else await ShowListAsync();
    }

    private void OnAdd(object sender, RoutedEventArgs e)
    {
        Mode("add");
        Heading.Text = "Add a source"; Subheading.Text = "";
        SourceName.Text = Url.Text = Share.Text = Domain.Text = User.Text = ""; Password.Password = "";
        pin = null; Pin.Visibility = Visibility.Collapsed; CheckStatus.Text = ""; Save.IsEnabled = false;
        Kind.SelectedIndex = 0;
    }

    private string KindName => Kinds[Math.Max(0, Kind.SelectedIndex)];
    private void OnKind(object sender, SelectionChangedEventArgs e)
    {
        SmbRow.Visibility = Vis(KindName == "smb");
        Url.Header = KindName == "smb" ? "Server" : "Address (https://…)";
        ForgetCheck();
    }
    private void OnUrl(object sender, TextChangedEventArgs e) => ForgetCheck();
    private void ForgetCheck() { pin = null; Pin.Visibility = Visibility.Collapsed; Save.IsEnabled = false; }

    private object Form() => new
    {
        kind = KindName, name = SourceName.Text.Trim(), url = Url.Text.Trim(), user = User.Text.Trim(), password = Password.Password,
        share = Share.Text.Trim(), domain = Domain.Text.Trim(), pin,
    };

    private async void OnCheck(object sender, RoutedEventArgs e)
    {
        CheckStatus.Text = "Checking…"; CheckStatus.Foreground = Res("TextFillColorSecondaryBrush");
        Check.IsEnabled = false;
        var r = Parse<CheckResult>(await App.Shell.AskAsync("network.check", Form()));
        Check.IsEnabled = true;
        if (r is null) { CheckStatus.Text = ""; return; }
        if (r.Fingerprint is { } fp)
        {
            pin = fp;
            Pin.Text = $"Certificate fingerprint to pin: {fp}";
            Pin.Visibility = Visibility.Visible;
        }
        CheckStatus.Text = r.Message;
        CheckStatus.Foreground = Res(r.Ok ? "SystemFillColorSuccessBrush" : "TextFillColorSecondaryBrush");
        Save.IsEnabled = r.Ok;
    }

    private async void OnSave(object sender, RoutedEventArgs e)
    {
        if (await App.Shell.AskAsync("network.add", Form()) is null) return;
        await ShowListAsync();
    }
}
