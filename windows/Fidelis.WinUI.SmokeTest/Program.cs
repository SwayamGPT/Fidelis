using System.Diagnostics;
using FlaUI.Core;
using FlaUI.Core.AutomationElements;
using FlaUI.Core.Capturing;
using FlaUI.Core.Definitions;
using FlaUI.UIA3;

// Usage: Fidelis.WinUI.SmokeTest <Fidelis.exe> <screenshot dir>
// The environment gives the core and a folder: FIDELIS_CORE, FIDELIS_CORE_ARGS="--folder|<dir>", FIDELIS_AUDIO_BACKEND=null.
var exe = args[0];
var shots = Directory.CreateDirectory(args[1]).FullName;
var failures = new List<string>();
void Check(bool ok, string what) { Console.WriteLine((ok ? "PASS " : "FAIL ") + what); if (!ok) failures.Add(what); }

using var automation = new UIA3Automation();
var app = Application.Launch(new ProcessStartInfo(exe) { UseShellExecute = false });
try
{
    var window = Retry(() => app.GetMainWindow(automation, TimeSpan.FromSeconds(5)), TimeSpan.FromSeconds(60)) ?? throw new Exception("no main window");
    Check(window.Title == "Fidelis", $"the window is Fidelis (\"{window.Title}\")");
    AutomationElement? Find(string id, int seconds = 20) => Retry(() => window.FindFirstDescendant(cf => cf.ByAutomationId(id)), TimeSpan.FromSeconds(seconds));
    string TextOf(string id) => Find(id, 5) is { } e ? NameOf(e) : "";
    // Not every element has a name (UI Automation refuses the property rather than answering empty).
    static string NameOf(AutomationElement e) => e.Properties.Name.ValueOrDefault ?? "";
    // Activate through UI Automation (no screen position needed); a click only if the element offers neither pattern.
    void Activate(AutomationElement? e)
    {
        if (e is null) return;
        if (e.Patterns.Invoke.IsSupported) e.Patterns.Invoke.Pattern.Invoke();
        else if (e.Patterns.SelectionItem.IsSupported) e.Patterns.SelectionItem.Pattern.Select();
        else if (e.Patterns.Toggle.IsSupported) e.Patterns.Toggle.Pattern.Toggle();
        else e.Click();
    }
    // FIDELIS_SLSK_SERVER points the core at the stand-in Soulseek network (DemoSoulseek.kt): one peer sharing a 24/96 album.
    bool demoSoulseek = !string.IsNullOrEmpty(Environment.GetEnvironmentVariable("FIDELIS_SLSK_SERVER"));
    void Type(AutomationElement? e, string text)
    {
        if (e is null) return;
        if (e.Patterns.Value.IsSupported && !e.Patterns.Value.Pattern.IsReadOnly) e.Patterns.Value.Pattern.SetValue(text);
        else { e.Focus(); FlaUI.Core.Input.Keyboard.Type(text); }
    }
    void SoulseekRoundTrip()
    {
        Type(Find("search-user"), "fidelis-ci");
        Type(Find("search-password"), "pw");
        Thread.Sleep(500);
        Activate(Find("search-signin"));
        var query = Retry(() => Find("search-query", 2) is { IsEnabled: true } q ? q : null, TimeSpan.FromSeconds(30));
        if (query is null) Shot("search-signin-failed");
        Check(query is not null, $"signed in to the stand-in Soulseek network (status: \"{window.FindFirstDescendant(cf => cf.ByAutomationId("search-status"))?.Name}\")");
        if (query is null) return;
        Type(query, "Night Signal");
        Thread.Sleep(500);
        var go = Retry(() => Find("search-go", 2) is { IsEnabled: true } g ? g : null, TimeSpan.FromSeconds(10));
        Activate(go);
        var hit = Retry(() => Find("search-results", 2)?.FindFirstDescendant(cf => cf.ByControlType(ControlType.ListItem)), TimeSpan.FromSeconds(60));
        Check(hit is not null, "the search found the shared album");
        Activate(hit);
        Thread.Sleep(2000);
        Shot("search-results");
        var download = Find("search-download", 10);
        Check(download is not null && download.Name.StartsWith("Download album", StringComparison.Ordinal), $"the album can be downloaded (\"{download?.Name}\")");
        Activate(download);
        Thread.Sleep(1000);
    }
    void Shot(string name)
    {
        Thread.Sleep(700);
        try { Capture.Element(window).ToFile(Path.Combine(shots, name + ".png")); Console.WriteLine("SHOT " + name); }
        catch (Exception e) when (e is System.Runtime.InteropServices.COMException or FlaUI.Core.Exceptions.PropertyNotSupportedException)
        { failures.Add($"no screenshot {name}: the window is gone ({e.Message})"); throw; }
    }

    // The engine started and loaded the test folder.
    var summary = Retry(() => Find("library-summary") is { } e && e.Name.Contains("album") ? e : null, TimeSpan.FromSeconds(90));
    Check(summary is not null, $"the library loaded ({TextOf("library-summary")})");
    // This build is older than the published releases: the update banner says so (and the app keeps running).
    var banner = Retry(() => window.FindAllDescendants(cf => cf.ByControlType(ControlType.Text)).FirstOrDefault(t => NameOf(t).StartsWith("Fidelis ", StringComparison.Ordinal) && NameOf(t).EndsWith(" is available", StringComparison.Ordinal)), TimeSpan.FromSeconds(30));
    Check(banner is not null, $"the update banner offers the newer release (\"{(banner is null ? "" : NameOf(banner))}\")");
    Check(!(TextOf("notice").Contains("engine")), $"no engine failure notice (\"{TextOf("notice")}\")");
    Shot("library");

    // Play the first album: the player bar shows its first track, and the output says what it does.
    var albums = Find("library-albums");
    var first = albums?.FindFirstDescendant(cf => cf.ByControlType(ControlType.ListItem));
    first?.Click();
    Find("album-play")?.AsButton().Invoke();
    var title = Retry(() => TextOf("bar-title") is var t && t != "Nothing playing" && t.Length > 0 ? t : null, TimeSpan.FromSeconds(30));
    Check(title is not null, $"playing: \"{TextOf("bar-title")}\"");
    var badge = Retry(() => TextOf("bar-badge") is var b && b.Length > 0 && b != "No output" ? b : null, TimeSpan.FromSeconds(20));
    Check(badge is not null && badge.Contains("bit-perfect", StringComparison.OrdinalIgnoreCase), $"the output says it is bit-perfect (\"{TextOf("bar-badge")}\")");
    Shot("album");

    foreach (var page in new[] { "now", "playlists", "dj", "search", "spotify", "downloads", "torrents", "network", "sound" })
    {
        var item = Find("nav-" + page, 5);
        Check(item is not null, $"navigation item {page}");
        Activate(item);
        if (page == "dj")
        {
            // Off by default: turn it on, then start a session (it waits for the song playing now).
            Activate(Find("dj-enable", 10));
            var start = Find("dj-start", 10);
            Check(start is not null, "the DJ turns on");
            Activate(start);
            Thread.Sleep(3000);
        }
        if (page == "now")
        {
            Check(Find("now-sleep", 10) is not null, "Now Playing has the sleep timer");
            Check(Retry(() => window.FindFirstDescendant(cf => cf.ByName("LYRICS")), TimeSpan.FromSeconds(15)) is not null, "Now Playing has the lyrics card");
            var fav = Find("now-favourite", 15);
            Activate(fav);
            var on = Retry(() => Find("now-favourite", 2) is { } f && f.Name.StartsWith("♥", StringComparison.Ordinal) ? f : null, TimeSpan.FromSeconds(10));
            Check(on is not null, $"the playing track can be made a favourite (\"{fav?.Name}\")");
        }
        if (page == "playlists")
        {
            Check(Retry(() => Find("playlists-list", 2)?.FindFirstDescendant(cf => cf.ByName("Favourites")), TimeSpan.FromSeconds(10)) is not null, "Favourites is listed");
            Type(Find("playlists-name"), "Smoke mix");
            Thread.Sleep(300);
            Activate(Find("playlists-create"));
            Check(Retry(() => Find("playlists-list", 2)?.FindFirstDescendant(cf => cf.ByName("Smoke mix")), TimeSpan.FromSeconds(10)) is not null, "a new playlist appears");
        }
        if (page == "torrents") Check(Find("torrents-settings", 10) is not null, "Torrents says BitTorrent is off and offers Settings");
        if (page == "network")
        {
            Activate(Find("network-add", 10));
            Type(Find("network-url", 10), "http://127.0.0.1:1/dav");
            Thread.Sleep(300);
            Activate(Find("network-check", 5));
            var st = Retry(() => Find("network-status", 2) is { } e && NameOf(e).StartsWith("Not connected", StringComparison.Ordinal) ? e : null, TimeSpan.FromSeconds(20));
            Check(st is not null, $"checking an unreachable server says so (\"{TextOf("network-status")}\")");
            Shot("network-add");
        }
        if (page == "sound")
        {
            // A graphic EQ preset: the page says the output is processed; the EQ off again: bit-perfect.
            // (Switching the EQ on with every band flat processes nothing, and the page rightly still says bit-perfect.)
            Find("sound-graphic", 15);
            Activate(Retry(() => window.FindFirstDescendant(cf => cf.ByName("Bass boost").And(cf.ByControlType(ControlType.Button))), TimeSpan.FromSeconds(10)));
            Check(Retry(() => Find("sound-state", 2) is { } st && st.Name.StartsWith("DSP on", StringComparison.Ordinal) ? st : null, TimeSpan.FromSeconds(10)) is not null,
                $"the equaliser on: not bit-perfect (\"{TextOf("sound-state")}\")");
            Shot("sound-eq-on");
            Activate(Find("sound-graphic", 5));
            Thread.Sleep(500);
            Check(Retry(() => Find("sound-state", 2) is { } st && st.Name.StartsWith("DSP off", StringComparison.Ordinal) ? st : null, TimeSpan.FromSeconds(10)) is not null,
                $"the equaliser off: bit-perfect again (\"{TextOf("sound-state")}\")");
        }
        if (page == "search")
        {
            Check(Find("search-user", 10) is not null, "Search asks to sign in to Soulseek");
            if (demoSoulseek) SoulseekRoundTrip();
        }
        if (page == "downloads" && demoSoulseek)
        {
            // The album goes through download, full decode and MD5 check, tagging and import.
            var done = Retry(() => window.FindAllDescendants(cf => cf.ByControlType(ControlType.Text)).FirstOrDefault(t => NameOf(t).StartsWith("In your library", StringComparison.Ordinal)), TimeSpan.FromSeconds(120));
            if (done is null) Console.WriteLine("Downloads shows: " + string.Join(" | ", window.FindAllDescendants(cf => cf.ByControlType(ControlType.Text)).Select(NameOf).Where(n => n.Length > 0).Take(40)));
            Shot("downloads-done");
            Check(done is not null, "the downloaded album was verified and is in the library");
        }
        Shot("page-" + page);
        // A failure the app caught and showed (instead of crashing) is still a failure.
        var caught = window.FindAllDescendants(cf => cf.ByControlType(ControlType.Text)).Select(NameOf).FirstOrDefault(n => n.StartsWith("Something", StringComparison.Ordinal) && n.Contains("failed", StringComparison.Ordinal));
        if (caught is not null) Check(false, $"no failure shown on {page} ({caught})");
    }

    // Settings, then the Fidelis look, then Now Playing in it.
    var settings = Retry(() => window.FindFirstDescendant(cf => cf.ByName("Settings").And(cf.ByControlType(ControlType.ListItem))), TimeSpan.FromSeconds(5));
    Activate(settings);
    foreach (var (id, what) in new[] { ("settings-autoplay", "Autoplay"), ("settings-crossfade", "crossfade"), ("settings-bittorrent", "BitTorrent"), ("settings-mode", "light or dark"), ("settings-accent", "accent colour") })
        Check(Find(id, 15) is not null, $"Settings has {what}");
    // BitTorrent on (the one-time notice, then the installed engine starts): the Prowlarr import is offered.
    Activate(Find("settings-bittorrent", 10));
    Activate(Retry(() => window.FindFirstDescendant(cf => cf.ByName("I understand, turn it on").And(cf.ByControlType(ControlType.Button))), TimeSpan.FromSeconds(10)));
    Check(Find("settings-prowlarr", 20) is not null, "with BitTorrent on, Settings offers Import from Prowlarr");
    Check(Find("settings-look") is not null, "the Settings page opened");
    Shot("settings-native");
    var fidelis = Find("settings-look")?.FindFirstDescendant(cf => cf.ByName("Fidelis themes"));
    Activate(fidelis);
    Shot("settings-fidelis");
    Activate(Find("nav-now", 5));
    Shot("now-fidelis");
}
catch (Exception e) { failures.Add("crashed: " + e.Message); Console.WriteLine(e); }
finally
{
    // The app's own crash log first: whatever else fails here, this is what explains it.
    var crash = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Fidelis", "winui-crash.log");
    if (File.Exists(crash)) { Console.WriteLine("--- winui-crash.log"); Console.WriteLine(File.ReadAllText(crash)); }
    try
    {
        if (app.HasExited) failures.Add("the app exited by itself" + (TryExitCode() is { } c ? $" (code {c})" : ""));
        else { app.Close(); Thread.Sleep(2000); if (!app.HasExited) app.Kill(); }
    }
    catch (Exception e) when (e is InvalidOperationException or System.ComponentModel.Win32Exception) { failures.Add("the app process could not be followed: " + e.Message); }
    foreach (var p in Process.GetProcessesByName("Fidelis")) { Console.WriteLine($"a Fidelis process is still running ({p.Id}): stopping it"); try { p.Kill(); } catch (Exception) { } }
}
int? TryExitCode() { try { return app.ExitCode; } catch (InvalidOperationException) { return null; } }

Console.WriteLine(failures.Count == 0 ? "SMOKE TEST PASSED" : $"SMOKE TEST FAILED: {string.Join("; ", failures)}");
return failures.Count == 0 ? 0 : 1;

static T? Retry<T>(Func<T?> f, TimeSpan timeout) where T : class
{
    var until = DateTime.UtcNow + timeout;
    while (true)
    {
        try { if (f() is { } v) return v; } catch (Exception) when (DateTime.UtcNow < until) { }
        if (DateTime.UtcNow >= until) return null;
        Thread.Sleep(250);
    }
}
