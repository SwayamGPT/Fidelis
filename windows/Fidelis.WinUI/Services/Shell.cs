using CommunityToolkit.Mvvm.ComponentModel;
using Fidelis.Core;
using Microsoft.UI.Dispatching;

namespace Fidelis.WinUI.Services;

/// <summary>
/// The app's state as pages see it: the latest state of every core topic, updated on the UI thread, and the
/// commands. One instance (App.Shell) for all pages.
/// </summary>
public sealed partial class Shell : ObservableObject
{
    private readonly DispatcherQueue ui;
    private readonly CoreHost host = new();

    [ObservableProperty] private AppState? app;
    [ObservableProperty] private IReadOnlyList<Album> library = [];
    [ObservableProperty] private PlayerState? player;
    [ObservableProperty] private Position? position;
    [ObservableProperty] private UpdateState? updates;
    [ObservableProperty] private DjState? dj;
    [ObservableProperty] private DjModelState? djModel;
    [ObservableProperty] private AcquireState? acquire;
    [ObservableProperty] private SearchView? search;
    [ObservableProperty] private TorrentView? torrent;
    [ObservableProperty] private NowPlayingView? nowPlaying;
    [ObservableProperty] private SpotifyState? spotify;
    [ObservableProperty] private SpotifyPlayback? spotifyPlayback;
    [ObservableProperty] private SoundView? sound;
    /// <summary>Something to tell the user (a failed command, the engine stopping); shown in the info bar.</summary>
    [ObservableProperty] private string? notice;
    /// <summary>The current notice is news (something done), not a problem.</summary>
    public bool NoticeIsInfo { get; private set; }

    /// <summary>Shows a notice that reports something done (informational, not a warning).</summary>
    public void Inform(string text) { NoticeIsInfo = true; Notice = null; Notice = text; NoticeIsInfo = false; }

    public Shell(DispatcherQueue ui)
    {
        this.ui = ui;
        host.Connected += c => _ = ConnectAsync(c);
        host.Failed += why => On(() => Notice = why);
    }

    public void Start() => host.Start();

    private async Task ConnectAsync(CoreClient c)
    {
        c.Unasked += (topic, state) =>
        {
            if (topic == "openUrl" && state.GetString() is { } url) On(() => _ = Windows.System.Launcher.LaunchUriAsync(new Uri(url)));
            // Installing an update: Windows Installer replaces the app, so the window closes and the core is not restarted.
            if (topic == "quit") { host.ExpectExit(); On(() => Fidelis.WinUI.App.Window.Close()); }
        };
        c.BadState += (topic, ex) => On(() => Notice = $"Could not read the engine's {topic} state: {ex.Message}");
        await c.SubscribeAsync<AppState>(Topics.App, s => On(() => App = s));
        await c.SubscribeAsync<List<Album>>(Topics.Library, s => On(() => Library = s));
        await c.SubscribeAsync<PlayerState>(Topics.Player, s => On(() => Player = s));
        await c.SubscribeAsync<Position>(Topics.Position, s => On(() => Position = s));
        await c.SubscribeAsync<UpdateState>(Topics.Updates, s => On(() => Updates = s));
        await c.SubscribeAsync<DjState>(Topics.Dj, s => On(() => Dj = s));
        await c.SubscribeAsync<DjModelState>(Topics.DjModel, s => On(() => DjModel = s));
        await c.SubscribeAsync<AcquireState>(Topics.Acquire, s => On(() => Acquire = s));
        await c.SubscribeNullableAsync<NowPlayingView>(Topics.NowPlaying, s => On(() => NowPlaying = s));
        await c.SubscribeAsync<TorrentView>(Topics.Torrent, s => On(() => Torrent = s));
        await c.SubscribeNullableAsync<SearchView>(Topics.Search, s => On(() => Search = s));
        await c.SubscribeAsync<SpotifyState>(Topics.Spotify, s => On(() => Spotify = s));
        await c.SubscribeAsync<SpotifyPlayback>(Topics.SpotifyPlayback, s => On(() => SpotifyPlayback = s));
        await c.SubscribeAsync<SoundView>(Topics.Sound, s => On(() => Sound = s));
    }

    /// <summary>
    /// Runs a state update on the UI thread. A failure in a page's handler is written to the crash log and shown,
    /// never left to escape a dispatcher callback (Windows ends the process there without telling .NET).
    /// </summary>
    private void On(Action a)
    {
        void Safe()
        {
            try { a(); }
            catch (Exception e)
            {
                Fidelis.WinUI.App.LogCrash(e);
                try { Notice = $"Something on this page failed ({e.GetType().Name}: {e.Message}); details are in {Fidelis.WinUI.App.CrashLogPath()}."; } catch (Exception) { }
            }
        }
        if (ui.HasThreadAccess) Safe(); else ui.TryEnqueue(Safe);
    }

    /// <summary>Runs a core command; a refusal is shown, never thrown at the UI.</summary>
    public async void Run(string method, object? parameters = null)
    {
        try
        {
            if (host.Client is not { } c) { Notice = "The Fidelis engine is not running."; return; }
            await c.CallAsync(method, parameters);
        }
        catch (CoreCallException e) { Notice = e.CoreMessage; }
    }

    /// <summary>Runs a core command that answers with text (a report, a message).</summary>
    public async Task<string?> AskAsync(string method, object? parameters = null)
    {
        try { return host.Client is { } c ? (await c.CallAsync(method, parameters)).ToString() : null; }
        catch (CoreCallException e) { Notice = e.CoreMessage; return null; }
    }

    /// <summary>A command that answers true or false (JSON true/false, never compared as text).</summary>
    public async Task<bool?> AskBoolAsync(string method, object? parameters = null)
    {
        try { return host.Client is { } c && await c.CallAsync(method, parameters) is { ValueKind: System.Text.Json.JsonValueKind.True or System.Text.Json.JsonValueKind.False } e ? e.GetBoolean() : null; }
        catch (CoreCallException e) { Notice = e.CoreMessage; return null; }
    }

    /// <summary>A command that answers a whole number (an id, a count).</summary>
    public async Task<long?> AskLongAsync(string method, object? parameters = null)
    {
        try { return host.Client is { } c && await c.CallAsync(method, parameters) is { ValueKind: System.Text.Json.JsonValueKind.Number } e ? e.GetInt64() : null; }
        catch (CoreCallException e) { Notice = e.CoreMessage; return null; }
    }

    /// <summary>As AskAsync, but a refusal is not shown (lookups that may simply find nothing).</summary>
    public async Task<string?> AskQuietAsync(string method, object? parameters = null)
    {
        try { return host.Client is { } c ? (await c.CallAsync(method, parameters)).ToString() : null; }
        catch (CoreCallException) { return null; }
    }

    public ValueTask StopAsync() => host.DisposeAsync();
}
