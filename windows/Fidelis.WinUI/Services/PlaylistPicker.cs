using Fidelis.Core;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace Fidelis.WinUI.Services;

/// <summary>"Add to playlist…": pick a playlist, or name a new one, for some library tracks.</summary>
public static class PlaylistPicker
{
    public static async Task AddAsync(XamlRoot root, IReadOnlyList<string> keys)
    {
        if (keys.Count == 0) return;
        var json = await App.Shell.AskAsync("playlists.list");
        var lists = json is null ? [] : BridgeJson.Read<List<PlaylistInfo>>(System.Text.Json.JsonDocument.Parse(json).RootElement);
        var name = new TextBox { PlaceholderText = "New playlist name", Margin = new Thickness(0, 8, 0, 0) };
        var list = new ListView { SelectionMode = ListViewSelectionMode.None, IsItemClickEnabled = true, MaxHeight = 320 };
        foreach (var p in lists) list.Items.Add(new ListViewItem { Content = $"{p.Name} · {p.Entries}", Tag = p.Id });
        var panel = new StackPanel { MinWidth = 360 };
        panel.Children.Add(list);
        panel.Children.Add(name);
        var dialog = new ContentDialog
        {
            Title = "Add to playlist", Content = panel, PrimaryButtonText = "Create and add", CloseButtonText = "Cancel",
            IsPrimaryButtonEnabled = false, DefaultButton = ContentDialogButton.Primary, XamlRoot = root,
        };
        name.TextChanged += (_, _) => dialog.IsPrimaryButtonEnabled = name.Text.Trim().Length > 0;
        long? chosen = null;
        list.ItemClick += (_, e) => { chosen = (long)((ListViewItem)e.ClickedItem).Tag; dialog.Hide(); };
        var r = await dialog.ShowAsync();
        if (chosen is null && r == ContentDialogResult.Primary)
        {
            var created = await App.Shell.AskAsync("playlists.create", new { name = name.Text.Trim() });
            if (long.TryParse(created, out var id)) chosen = id;
        }
        if (chosen is { } target && await App.Shell.AskAsync("playlists.add", new { id = target, keys }) is { } added)
            App.Shell.Inform(added == "1" ? "Added 1 track." : $"Added {added} tracks.");
    }
}
