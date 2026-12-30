using System.Text.Json;

namespace Fidelis.WinUI.Services;

/// <summary>The front end's own settings (an unpackaged app has no ApplicationData): %LOCALAPPDATA%\Fidelis\winui.json.</summary>
public sealed class UiSettings
{
    /// <summary>"Native" (Windows 11, Mica) or "Fidelis" (the Fidelis theme styles).</summary>
    public string Look { get; set; } = "Native";
    public string FidelisStyle { get; set; } = "FIDELIS";
    public int? X { get; set; }
    public int? Y { get; set; }
    public int Width { get; set; } = 1200;
    public int Height { get; set; } = 800;
    public bool Maximized { get; set; }

    private static string PathOf() => System.IO.Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Fidelis", "winui.json");

    public static UiSettings Load()
    {
        try { return JsonSerializer.Deserialize<UiSettings>(File.ReadAllText(PathOf())) ?? new(); }
        catch (Exception e) when (e is IOException or JsonException or UnauthorizedAccessException) { return new(); }
    }

    public void Save()
    {
        try { Directory.CreateDirectory(System.IO.Path.GetDirectoryName(PathOf())!); File.WriteAllText(PathOf(), JsonSerializer.Serialize(this)); }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException) { }
    }
}
