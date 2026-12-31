using System.ComponentModel;
using System.Globalization;
using Fidelis.Core;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace Fidelis.WinUI.Controls;

/// <summary>Settings → DJ, Privacy and DJ model, as on the old app.</summary>
public sealed partial class DjSettings : UserControl
{
    private static readonly int?[] RetentionDays = [182, 365, 730, 1825, null];
    private bool filling;

    public DjSettings()
    {
        InitializeComponent();
        Loaded += (_, _) => { App.Shell.PropertyChanged += OnShell; Show(); };
        Unloaded += (_, _) => App.Shell.PropertyChanged -= OnShell;
    }

    private void OnShell(object? s, PropertyChangedEventArgs e) { if (e.PropertyName is nameof(Services.Shell.Dj) or nameof(Services.Shell.DjModel)) Show(); }

    private void Show()
    {
        filling = true;
        try
        {
            if (App.Shell.Dj is { } d)
            {
                Enabled.IsOn = d.Enabled;
                Analysis.Text = d.Enabled ? $"Analysis: tempo, key and energy, measured in the background while playback is stable: {d.Analysed} done, {d.Queued} waiting{(d.Failed > 0 ? $", {d.Failed} unreadable" : "")}." : "";
                Analysis.Visibility = d.Enabled ? Visibility.Visible : Visibility.Collapsed;
                History.IsOn = d.HistoryOn;
                Retention.SelectedIndex = Math.Max(0, Array.IndexOf(RetentionDays, d.RetentionDays));
            }
            if (App.Shell.DjModel is { } m)
            {
                ModelIntro.Text = !m.RuntimeIncluded ? "The model runtime is not included in this build."
                    : m.Offered.Count == 0 ? "No model is available for this PC in this version yet. The DJ works fully without one."
                    : "Plain-language requests, intros and new-song ideas from a model that runs on this PC.";
                Models.Children.Clear();
                foreach (var e in m.Offered) Models.Children.Add(Row(m, e));
                OfflineIdeas.IsOn = m.OfflineIdeas; OnlineIdeas.IsOn = m.OnlineIdeas; SpokenIntros.IsOn = m.SpokenIntros;
                ModelMessage.Text = m.Message ?? "";
                ModelMessage.Visibility = m.Message is null ? Visibility.Collapsed : Visibility.Visible;
            }
        }
        finally { filling = false; }
    }

    private static UIElement Row(DjModelState m, ModelEntry e)
    {
        var g = new Grid { ColumnSpacing = 12, MaxWidth = 700, HorizontalAlignment = HorizontalAlignment.Left };
        g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        g.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        var text = new StackPanel();
        text.Children.Add(new TextBlock { Text = e.Name + (e.OptIn ? " (opt-in)" : "") });
        text.Children.Add(new TextBlock
        {
            Text = $"{((e.Size ?? e.ApproxBytes) / 1e9).ToString("0.0", CultureInfo.InvariantCulture)} GB · {e.Licence}{(e.NonCommercial ? " · non-commercial use only" : "")}",
            Style = (Style)Application.Current.Resources["CaptionTextBlockStyle"],
            Foreground = (Microsoft.UI.Xaml.Media.Brush)Application.Current.Resources["TextFillColorSecondaryBrush"],
        });
        g.Children.Add(text);
        FrameworkElement action;
        if (m.Downloading == e.Id)
        {
            var p = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8, VerticalAlignment = VerticalAlignment.Center };
            p.Children.Add(new ProgressBar { Value = m.Progress * 100, Width = 120, VerticalAlignment = VerticalAlignment.Center });
            p.Children.Add(new TextBlock { Text = $"{(int)(m.Progress * 100)} %" });
            action = p;
        }
        else if (m.Installed.Contains(e.Id))
        {
            var b = new Button { Content = "Remove" };
            b.Click += (_, _) => App.Shell.Run("djModel.remove", new { model = e.Id });
            action = b;
        }
        else
        {
            var b = new Button { Content = "Download", IsEnabled = m.Downloading is null && m.RuntimeIncluded };
            b.Click += (_, _) => App.Shell.Run("djModel.download", new { model = e.Id });
            action = b;
        }
        Grid.SetColumn(action, 1);
        action.VerticalAlignment = VerticalAlignment.Center;
        g.Children.Add(action);
        return g;
    }

    private void OnEnabled(object sender, RoutedEventArgs e) { if (!filling) App.Shell.Run("dj.setEnabled", new { on = Enabled.IsOn }); }
    private void OnHistory(object sender, RoutedEventArgs e) { if (!filling) App.Shell.Run("dj.setHistoryOn", new { on = History.IsOn }); }
    private void OnRetention(object sender, SelectionChangedEventArgs e) { if (!filling && Retention.SelectedIndex >= 0) App.Shell.Run("dj.setRetention", new { days = RetentionDays[Retention.SelectedIndex] }); }
    private void OnOffline(object sender, RoutedEventArgs e) { if (!filling) App.Shell.Run("djModel.setOfflineIdeas", new { on = OfflineIdeas.IsOn }); }
    private void OnOnline(object sender, RoutedEventArgs e) { if (!filling) App.Shell.Run("djModel.setOnlineIdeas", new { on = OnlineIdeas.IsOn }); }
    private void OnIntros(object sender, RoutedEventArgs e) { if (!filling) App.Shell.Run("djModel.setSpokenIntros", new { on = SpokenIntros.IsOn }); }
    private void OnClearSessions(object sender, RoutedEventArgs e) => App.Shell.Run("dj.clearSessions");
    private void OnClearAnalysis(object sender, RoutedEventArgs e) => App.Shell.Run("dj.clearAnalysis");

    private async void OnForget(object sender, RoutedEventArgs e)
    {
        if (await Confirm("Forget listening history?", "Deletes history, your taste profile and DJ sessions. Analysis is kept.", "Forget")) App.Shell.Run("dj.forgetHistory");
    }

    private async void OnRemoveAll(object sender, RoutedEventArgs e)
    {
        if (await Confirm("Remove model data?", "Deletes every downloaded model.", "Remove")) App.Shell.Run("djModel.removeAll");
    }

    private async Task<bool> Confirm(string title, string text, string yes)
    {
        var d = new ContentDialog { Title = title, Content = text, PrimaryButtonText = yes, CloseButtonText = "Cancel", DefaultButton = ContentDialogButton.Close, XamlRoot = XamlRoot };
        return await d.ShowAsync() == ContentDialogResult.Primary;
    }
}
