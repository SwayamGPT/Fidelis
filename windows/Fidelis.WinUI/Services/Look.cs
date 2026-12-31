using Fidelis.Core;
using Microsoft.UI;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Media;

namespace Fidelis.WinUI.Services;

/// <summary>
/// The two looks (Settings → Appearance). Native: Windows 11's Mica and Fluent defaults, light or dark as Windows
/// is. Fidelis: the Fidelis theme style's colours from the shared design system (theme.colors), on a solid
/// background, with its accent.
/// </summary>
public static class Look
{
    public static Windows.UI.Color Argb(int v) => Windows.UI.Color.FromArgb((byte)((uint)v >> 24), (byte)(v >> 16), (byte)(v >> 8), (byte)v);

    public static void ApplyNative(Window w, FrameworkElement root, ElementTheme theme, bool solid, int? accent)
    {
        w.SystemBackdrop = solid ? null : new MicaBackdrop();
        root.RequestedTheme = theme;
        foreach (var k in Keys) root.Resources.Remove(k);
        if (solid) root.Resources["FidelisBackgroundBrush"] = Application.Current.Resources["SolidBackgroundFillColorBaseBrush"];
        if (accent is { } a) Accent(root, a);
        Refresh(root);
    }

    /// <summary>An accent in place of the look's own (the album cover's, or the user's colour).</summary>
    private static void Accent(FrameworkElement root, int a)
    {
        Set(root, "AccentFillColorDefaultBrush", a);
        Set(root, "AccentFillColorSecondaryBrush", a);
        Set(root, "AccentTextFillColorPrimaryBrush", a);
    }

    public static void ApplyFidelis(Window w, FrameworkElement root, ThemeColors c, bool dark, int? accent = null)
    {
        w.SystemBackdrop = null;
        root.RequestedTheme = dark ? ElementTheme.Dark : ElementTheme.Light;
        Set(root, "FidelisBackgroundBrush", c.Background);
        Set(root, "AccentFillColorDefaultBrush", c.Primary);
        Set(root, "AccentFillColorSecondaryBrush", c.Primary);
        Set(root, "AccentTextFillColorPrimaryBrush", c.Primary);
        Set(root, "TextOnAccentFillColorPrimaryBrush", c.OnPrimary);
        Set(root, "TextFillColorPrimaryBrush", c.OnBackground);
        Set(root, "TextFillColorSecondaryBrush", c.TextSecondary);
        Set(root, "TextFillColorTertiaryBrush", c.TextTertiary);
        Set(root, "CardBackgroundFillColorDefaultBrush", c.Surface);
        Set(root, "LayerFillColorDefaultBrush", c.Surface);
        Set(root, "NavigationViewDefaultPaneBackground", c.Surface);
        Set(root, "NavigationViewExpandedPaneBackground", c.Surface);
        Set(root, "NavigationViewTopPaneBackground", c.Surface);
        Set(root, "ControlStrokeColorDefaultBrush", c.Outline);
        Set(root, "DividerStrokeColorDefaultBrush", c.Divider);
        if (accent is { } a) Accent(root, a);
        Refresh(root);
    }

    private static readonly string[] Keys =
    [
        "FidelisBackgroundBrush", "AccentFillColorDefaultBrush", "AccentFillColorSecondaryBrush", "AccentTextFillColorPrimaryBrush",
        "TextOnAccentFillColorPrimaryBrush", "TextFillColorPrimaryBrush", "TextFillColorSecondaryBrush", "TextFillColorTertiaryBrush",
        "CardBackgroundFillColorDefaultBrush", "LayerFillColorDefaultBrush", "NavigationViewDefaultPaneBackground",
        "NavigationViewExpandedPaneBackground", "NavigationViewTopPaneBackground", "ControlStrokeColorDefaultBrush", "DividerStrokeColorDefaultBrush",
    ];

    private static void Set(FrameworkElement root, string key, int argb) => root.Resources[key] = new SolidColorBrush(Argb(argb));

    /// <summary>Theme resources are read when controls load; switching the theme there and back makes them re-read.</summary>
    private static void Refresh(FrameworkElement root)
    {
        var t = root.RequestedTheme;
        root.RequestedTheme = t == ElementTheme.Dark ? ElementTheme.Light : ElementTheme.Dark;
        root.RequestedTheme = t;
        if (root is Microsoft.UI.Xaml.Controls.Panel p)
            p.Background = root.Resources.TryGetValue("FidelisBackgroundBrush", out var b) ? (Brush)b : new SolidColorBrush(Colors.Transparent);
    }
}
