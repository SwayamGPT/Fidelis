using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;

namespace Fidelis.WinUI.Services;

/// <summary>Settings rows as the old app laid them out: a title, an explanation, and the control on the right.</summary>
public static class Rows
{
    public static Brush Res(string key) => (Brush)Application.Current.Resources[key];
    public static Style Style(string key) => (Style)Application.Current.Resources[key];

    public static TextBlock Heading(string text) => new() { Text = text, Style = Style("SubtitleTextBlockStyle"), Margin = new Thickness(0, 8, 0, 0) };

    public static TextBlock Note(string text, string brush = "TextFillColorSecondaryBrush") =>
        new() { Text = text, TextWrapping = TextWrapping.Wrap, Style = Style("CaptionTextBlockStyle"), Foreground = Res(brush) };

    public static Grid Row(string title, string? detail, FrameworkElement? control, string? automationId = null)
    {
        var g = new Grid { ColumnSpacing = 16, MinHeight = 40 };
        g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        g.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        var t = new StackPanel { VerticalAlignment = VerticalAlignment.Center };
        t.Children.Add(new TextBlock { Text = title, TextWrapping = TextWrapping.Wrap });
        if (detail is not null) t.Children.Add(Note(detail));
        g.Children.Add(t);
        if (control is not null)
        {
            control.VerticalAlignment = VerticalAlignment.Center;
            Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(control, title);
            if (automationId is not null) Microsoft.UI.Xaml.Automation.AutomationProperties.SetAutomationId(control, automationId);
            Grid.SetColumn(control, 1);
            g.Children.Add(control);
        }
        return g;
    }

    public static ToggleSwitch Switch(bool on, Action<bool> set)
    {
        var s = new ToggleSwitch { IsOn = on, OnContent = "", OffContent = "", MinWidth = 0 };
        s.Toggled += (_, _) => { if (s.IsOn != on) { on = s.IsOn; set(s.IsOn); } };
        return s;
    }

    /// <summary>A drop-down of [options], showing [label] of each; [set] on a change.</summary>
    public static ComboBox Choice<T>(T current, IReadOnlyList<T> options, Func<T, string> label, Action<T> set)
    {
        var c = new ComboBox { MinWidth = 180, ItemsSource = options.Select(label).ToList() };
        var i = options.ToList().IndexOf(current);
        c.SelectedIndex = i;
        c.SelectionChanged += (_, _) => { if (c.SelectedIndex >= 0 && c.SelectedIndex != i) { i = c.SelectedIndex; set(options[i]); } };
        return c;
    }

    public static Button Button(string text, Action click, bool accent = false)
    {
        var b = new Button { Content = text };
        if (accent) b.Style = Style("AccentButtonStyle");
        b.Click += (_, _) => click();
        return b;
    }

    public static StackPanel Horizontal(params UIElement[] items)
    {
        var p = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8 };
        foreach (var i in items) p.Children.Add(i);
        return p;
    }

    public static Border Card(UIElement content) => new()
    {
        Child = content, Padding = new Thickness(12), CornerRadius = new CornerRadius(8),
        Background = Res("CardBackgroundFillColorDefaultBrush"), BorderBrush = Res("CardStrokeColorDefaultBrush"), BorderThickness = new Thickness(1),
    };
}
