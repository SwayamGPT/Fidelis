namespace Fidelis.Core;

/// <summary>The core's topics (UiBridge.kt, DesktopBridgeApi.topics) and the model each one delivers.</summary>
public static class Topics
{
    public const string App = "app";            // AppState
    public const string Library = "library";    // IReadOnlyList<Album>
    public const string Player = "player";      // PlayerState (position 0)
    public const string Position = "position";  // Position, 4 times a second
    public const string Acquire = "acquire";    // AcquireState (search always null)
    public const string NowPlaying = "nowPlaying"; // NowPlayingView? (null without an audio engine)
    public const string Torrent = "torrent";    // TorrentView
    public const string Search = "search";      // SearchView? (null: no search)
    public const string Dj = "dj";              // DjState
    public const string DjModel = "djModel";    // DjModelState
    public const string Spotify = "spotify";    // SpotifyState
    public const string SpotifyPlayback = "spotifyPlayback"; // SpotifyPlayback, twice a second
    public const string Updates = "updates";    // UpdateState
    public const string Sound = "sound";        // SoundView
}
