using System.Text.Json;
using System.Text.Json.Serialization;

namespace Fidelis.Core;

// The bridge's message formats, as the Kotlin core writes them (windows/bridge-fixtures pins each one).
// Every property is `required`: a field the core stops sending fails the contract test, and unknown fields are
// refused (see BridgeJson). Parts no page uses yet stay JsonElement and get typed when a page needs them.

public enum PlayState { IDLE, PLAYING, PAUSED, ENDED, ERROR, BUFFERING, RETRY_REQUIRED, SOURCE_UNAVAILABLE }
public enum SessionKind { DISCOVERY, MIX, ARTIST, ALBUM, LIVE }
public enum RepeatMode { OFF, ALL, ONE }
public enum Session { NONE, LOCAL, SPOTIFY }

public sealed record Track
{
    public required string Key { get; init; }
    public required string Title { get; init; }
    public required string Artist { get; init; }
    public required string Album { get; init; }
    public required int Disc { get; init; }
    public required int Number { get; init; }
    public required long DurationMs { get; init; }
    /// <summary>e.g. "24/96"</summary>
    public required string Format { get; init; }
    public required string Codec { get; init; }
    /// <summary>A stream (Soulseek, BitTorrent, Internet Archive), not a library file.</summary>
    public required bool Streamed { get; init; }

    /// <summary>The track number to show: blank when the file has none (0).</summary>
    [JsonIgnore] public string NumberText => Number > 0 ? Number.ToString() : "";
    /// <summary>"Artist · Album", leaving out what is unknown or empty.</summary>
    [JsonIgnore] public string ArtistAlbum => string.Join(" · ", new[] { Artist, Album }.Where(s => !string.IsNullOrWhiteSpace(s)));
}

public sealed record Album
{
    public required string Key { get; init; }
    public required string Title { get; init; }
    public required string Artist { get; init; }
    public required int? Year { get; init; }
    public required IReadOnlyList<Track> Tracks { get; init; }
}

public sealed record OutputDevice
{
    public required string Id { get; init; }
    public required string Name { get; init; }
    public required bool IsDefault { get; init; }
    public required string Backend { get; init; }
}

public sealed record AppState
{
    public required IReadOnlyList<Album> Albums { get; init; }
    public required string Source { get; init; }
    public required string Hub { get; init; }
    public required bool Loading { get; init; }
    public required IReadOnlyList<OutputDevice> Devices { get; init; }
    public required string? EngineError { get; init; }
    public required string? Message { get; init; }
    public required Session Session { get; init; }
    /// <summary>The hub's requests, or null without a hub.</summary>
    public required IReadOnlyList<Download>? Downloads { get; init; }
    public required string? DownloadError { get; init; }
}

public sealed record DspSettings
{
    public required bool Enabled { get; init; }
    public required EqPreset? Preset { get; init; }
    public required int? OutputRate { get; init; }
    public required bool Dither { get; init; }
    public required string Quality { get; init; }
    public required double HeadroomDb { get; init; }
    public required string ChannelMap { get; init; }
    public required double? BassMonoHz { get; init; }
    public required double Speed { get; init; }
    public required double? LoudnessDb { get; init; }
    public required string Normalize { get; init; }
    public required string DitherKind { get; init; }
    public required bool Limiter { get; init; }
}

public enum FilterType { PEAKING, LOW_SHELF, HIGH_SHELF, LOW_PASS, HIGH_PASS }

/// <summary>A parametric EQ: the graphic EQ ("Graphic EQ", 10 peaking bands) or an imported AutoEQ file.</summary>
public sealed record EqPreset
{
    public required string Name { get; init; }
    public required double PreampDb { get; init; }
    public required IReadOnlyList<EqFilter> Filters { get; init; }
}

public sealed record EqFilter
{
    public required FilterType Type { get; init; }
    public required double Frequency { get; init; }
    public required double GainDb { get; init; }
    public required double Q { get; init; }
    public required bool Enabled { get; init; }
}

/// <summary>Sound for the device in use (sound topic).</summary>
public sealed record SoundView
{
    public required string? Device { get; init; }
    public required bool CanChange { get; init; }
    public required DspSettings Settings { get; init; }
    /// <summary>Processing is on: the output is not bit-perfect.</summary>
    public required bool Active { get; init; }
    public required IReadOnlyList<double>? GraphicGains { get; init; }
    public required bool Imported { get; init; }
    public required double MaxBoostDb { get; init; }
    public required IReadOnlyList<string> Presets { get; init; }
}

public sealed record Choice
{
    public required string Name { get; init; }
    public required string Label { get; init; }
}

public sealed record GraphicPreset
{
    public required string Name { get; init; }
    public required IReadOnlyList<double> Gains { get; init; }
}

/// <summary>The Sound page's fixed choices (sound.options).</summary>
public sealed record SoundOptions
{
    public required IReadOnlyList<int?> OutputRates { get; init; }
    public required IReadOnlyList<Choice> Qualities { get; init; }
    public required IReadOnlyList<Choice> Normalize { get; init; }
    public required IReadOnlyList<Choice> ChannelMaps { get; init; }
    public required IReadOnlyList<Choice> DitherKinds { get; init; }
    public required IReadOnlyList<double> Bands { get; init; }
    public required double MaxBandDb { get; init; }
    public required IReadOnlyList<GraphicPreset> GraphicPresets { get; init; }
}

public sealed record PlayerState
{
    public required PlayState State { get; init; }
    public required IReadOnlyList<Track> Queue { get; init; }
    public required int Index { get; init; }
    /// <summary>Always 0 here: the position has its own topic.</summary>
    public required long PositionMs { get; init; }
    public required long DurationMs { get; init; }
    public required RepeatMode Repeat { get; init; }
    public required bool Shuffle { get; init; }
    public required long? SleepAt { get; init; }
    public required bool SleepAtTrackEnd { get; init; }
    public required string? DeviceId { get; init; }
    public required string? DeviceName { get; init; }
    public required JsonElement? Plan { get; init; }
    public required JsonElement? Output { get; init; }
    /// <summary>"BIT-PERFECT · WASAPI exclusive", or what the output really does.</summary>
    public required string Badge { get; init; }
    public required JsonElement? Report { get; init; }
    public required JsonElement? Engine { get; init; }
    public required IReadOnlyDictionary<string, string> Md5 { get; init; }
    public required string? Error { get; init; }
    /// <summary>Songs Autoplay added to the queue: key → why it was picked.</summary>
    public required IReadOnlyDictionary<string, string> Autoplay { get; init; }
    public required DspSettings Dsp { get; init; }
    public required JsonElement SignalPath { get; init; }

    [JsonIgnore] public Track? Current => Index >= 0 && Index < Queue.Count ? Queue[Index] : null;
}

public sealed record Position
{
    public required long PositionMs { get; init; }
    public required long DurationMs { get; init; }
    public required int Index { get; init; }
}

public sealed record DjControls
{
    public required double Exploratory { get; init; }
    public required double Energetic { get; init; }
    public required double Varied { get; init; }
}

public sealed record DjPick
{
    public required int Position { get; init; }
    public required int Segment { get; init; }
    public required string Title { get; init; }
    public required string Artist { get; init; }
    public required IReadOnlyList<string> Reasons { get; init; }
}

public sealed record DjState
{
    public required bool Enabled { get; init; }
    public required bool HistoryOn { get; init; }
    public required int? RetentionDays { get; init; }
    public required long Analysed { get; init; }
    public required long Queued { get; init; }
    public required long Failed { get; init; }
    public required string? SessionId { get; init; }
    public required SessionKind Kind { get; init; }
    public required DjControls Controls { get; init; }
    public required IReadOnlyList<DjPick> Picks { get; init; }
    public required IReadOnlyList<DjPastSession> Past { get; init; }
    public required string? Message { get; init; }
    /// <summary>A session is waiting for the current song to end ("Play now" starts it at once).</summary>
    public required bool StartsAfterCurrent { get; init; }
}

public sealed record DjPastSession
{
    public required string Id { get; init; }
    public required string Kind { get; init; }
    public required long StartedAt { get; init; }
    public required int Picked { get; init; }
    public required int Played { get; init; }
    public required int Skipped { get; init; }
}

public enum IdeaStage { SUGGESTED_NOT_CHECKED, SEARCHED_NOT_FOUND, FOUND_IN_SEARCH, SOURCE_AVAILABLE }

public sealed record Suggestion
{
    public required string Artist { get; init; }
    public required string? Title { get; init; }
    public required string? Reason { get; init; }
}

/// <summary>A new-song idea from the model, with how far it has been checked.</summary>
public sealed record Idea
{
    public required Suggestion Suggestion { get; init; }
    public required IdeaStage Stage { get; init; }
    public required bool CanPlay { get; init; }
    public required bool CanDownload { get; init; }
    public required string? Where { get; init; }
}

public sealed record ModelEntry
{
    public required string Id { get; init; }
    public required string Name { get; init; }
    public required string Tier { get; init; }
    public required string Family { get; init; }
    public required string Repo { get; init; }
    public required string Quant { get; init; }
    public required int MinRamGb { get; init; }
    public required string Licence { get; init; }
    public required string? LicenceUrl { get; init; }
    public required bool NonCommercial { get; init; }
    public required bool OptIn { get; init; }
    public required bool Fallback { get; init; }
    public required bool LicenceChecked { get; init; }
    public required int Layers { get; init; }
    public required int KvDim { get; init; }
    public required long ApproxBytes { get; init; }
    public required string? Revision { get; init; }
    public required string? File { get; init; }
    public required long? Size { get; init; }
    public required string? Sha256 { get; init; }
}

public sealed record DjModelState
{
    public required bool RuntimeIncluded { get; init; }
    public required IReadOnlyList<ModelEntry> Offered { get; init; }
    public required IReadOnlyList<string> Installed { get; init; }
    public required string? Downloading { get; init; }
    public required double Progress { get; init; }
    public required bool OfflineIdeas { get; init; }
    public required bool OnlineIdeas { get; init; }
    public required bool SpokenIntros { get; init; }
    public required IReadOnlyList<Idea> Ideas { get; init; }
    public required string? Intro { get; init; }
    public required string? IntroNote { get; init; }
    public required string? Message { get; init; }
}

public sealed record SpotifyState
{
    public required string? ClientId { get; init; }
    public required bool BuiltIn { get; init; }
    public required bool LoggedIn { get; init; }
    public required bool Busy { get; init; }
    public required IReadOnlyList<SpotifyItem> Results { get; init; }
    public required string? Message { get; init; }
}

/// <summary>A track from Spotify's search (live, never saved to the library).</summary>
public sealed record SpotifyItem
{
    public required string Uri { get; init; }
    public required string Title { get; init; }
    public required IReadOnlyList<string> Artists { get; init; }
    public required string Album { get; init; }
    public required string? CoverUrl { get; init; }
    public required long DurationMs { get; init; }
    /// <summary>The item on Spotify (shown as "Open in Spotify", as Spotify's terms ask).</summary>
    public required string Link { get; init; }
}

/// <summary>What the Spotify app is playing, under Fidelis' remote control (spotifyPlayback topic).</summary>
public sealed record SpotifyPlayback
{
    public required bool Connected { get; init; }
    public required bool Playing { get; init; }
    public required SpotifyItem? Item { get; init; }
    public required long PositionMs { get; init; }
    public required string? Device { get; init; }
    public required string? Error { get; init; }
}

/// <summary>The one-time Spotify dashboard values (spotify.setup).</summary>
public sealed record SpotifySetup
{
    public required string DesktopRedirect { get; init; }
    public required string AndroidRedirect { get; init; }
    public required string AndroidPackage { get; init; }
    public required string DashboardUrl { get; init; }
}

/// <summary>The Soulseek side (search, downloads, sharing) and BitTorrent, as one state.</summary>
public sealed record AcquireState
{
    public required string? Username { get; init; }
    public required string Status { get; init; }
    public required bool Connected { get; init; }
    public required string? LoginError { get; init; }
    public required bool Sharing { get; init; }
    public required int SharedFiles { get; init; }
    public required string MusicDir { get; init; }
    public required IReadOnlyList<Download> Downloads { get; init; }
    /// <summary>Always null on the acquire topic: the search has its own topic (SearchView).</summary>
    public required JsonElement? Search { get; init; }
    public required string? Message { get; init; }
    public required string Diagnostics { get; init; }
    public required DownloadSettings Settings { get; init; }
    /// <summary>The torrent state (also on its own topic, typed: TorrentView).</summary>
    public required JsonElement Torrent { get; init; }
}

/// <summary>A download through Soulseek or BitTorrent, from request to library.</summary>
public sealed record Download
{
    public required string Id { get; init; }
    /// <summary>Searching, CandidatesFound, AwaitingSelection, Downloading, Verifying, MetadataMatching, Importing, Available, NotFound, Rejected, Failed.</summary>
    public required string State { get; init; }
    public required string Artist { get; init; }
    public required string Title { get; init; }
    public required string? Album { get; init; }
    public required string? Error { get; init; }
    public required int Attempts { get; init; }
    public required IReadOnlyList<Candidate> Candidates { get; init; }
    public required long CreatedAt { get; init; }
    public required long UpdatedAt { get; init; }
    public required long Bytes { get; init; }
    public required long? SizeBytes { get; init; }
    public required string? Source { get; init; }
    public required string? Quality { get; init; }
    public required string? Provider { get; init; }
    public required string? Format { get; init; }

    public static readonly IReadOnlySet<string> Terminal = new HashSet<string> { "Available", "NotFound", "Rejected", "Failed" };
    [JsonIgnore] public bool Finished => Terminal.Contains(State);
}

public sealed record Candidate
{
    public required string Id { get; init; }
    public required string User { get; init; }
    public required string Filename { get; init; }
    public required long SizeBytes { get; init; }
    public required double Score { get; init; }
    public required string? Format { get; init; }
    public required long? DurationMs { get; init; }
    public required IReadOnlyList<string> Reasons { get; init; }
}

/// <summary>A Soulseek search (the search topic): results grouped into albums, best first.</summary>
public sealed record SearchView
{
    public required string Query { get; init; }
    public required IReadOnlyList<SearchHit> Albums { get; init; }
    public required bool Searching { get; init; }
    public required int Responses { get; init; }
    public required int Files { get; init; }
    /// <summary>A word Soulseek's server bans from search, if the query had one.</summary>
    public required string? Blocked { get; init; }
}

public sealed record SearchHit
{
    public required string Key { get; init; }
    public required string User { get; init; }
    public required string Folder { get; init; }
    public required string Artist { get; init; }
    public required string Album { get; init; }
    public required string? Year { get; init; }
    public required string Format { get; init; }
    public required bool Lossless { get; init; }
    public required int Score { get; init; }
    public required long TotalSize { get; init; }
    public required bool SlotFree { get; init; }
    public required long QueueLength { get; init; }
    public required long UploadSpeed { get; init; }
    public required IReadOnlyList<SearchFile> Tracks { get; init; }
}

public sealed record SearchFile
{
    public required string Path { get; init; }
    public required string Name { get; init; }
    public required string Extension { get; init; }
    public required long Size { get; init; }
    public required int? BitDepth { get; init; }
    public required int? SampleRate { get; init; }
    public required int? DurationSec { get; init; }
    public required bool Streamable { get; init; }
    public required bool Downloadable { get; init; }
}

/// <summary>A playlist in the list (playlists.list).</summary>
public sealed record PlaylistInfo
{
    public required long Id { get; init; }
    public required string Name { get; init; }
    public required long Entries { get; init; }
    public required bool Favourites { get; init; }
}

/// <summary>A playlist opened (playlists.open): Id is null for Recently played and Most played.</summary>
public sealed record PlaylistView
{
    public required long? Id { get; init; }
    public required string Name { get; init; }
    public required bool Favourites { get; init; }
    public required IReadOnlyList<PlaylistTrack> Tracks { get; init; }
}

/// <summary>An entry; Key is null when the track is in a folder that is not open now (listed, cannot play).</summary>
public sealed record PlaylistTrack
{
    public required long RecordingId { get; init; }
    public required string Title { get; init; }
    public required string Artist { get; init; }
    public required string? Key { get; init; }
}

/// <summary>A network source (network.list); never carries the password.</summary>
public sealed record SourceView
{
    public required string Id { get; init; }
    public required string Kind { get; init; }
    public required string Name { get; init; }
    public required string Url { get; init; }
    public required string? User { get; init; }
    public required string? Share { get; init; }
    public required bool Pinned { get; init; }
}

/// <summary>A folder or file on a network source (network.browse).</summary>
public sealed record EntryView
{
    public required string Name { get; init; }
    public required string Path { get; init; }
    public required bool Dir { get; init; }
    public required long? Size { get; init; }
    public required string? Artist { get; init; }
    public required string? Album { get; init; }
    public required bool Playable { get; init; }
}

/// <summary>The answer of network.check: connected, or why not, with a certificate fingerprint to confirm.</summary>
public sealed record CheckResult
{
    public required bool Ok { get; init; }
    public required string Message { get; init; }
    public required string? Fingerprint { get; init; }
}

/// <summary>Settings → Downloads (sent back whole with downloads.setSettings).</summary>
public sealed record DownloadSettings
{
    public required IReadOnlyList<string> FormatOrder { get; init; }
    public required bool AllowLossy { get; init; }
    public required int? MinBits { get; init; }
    public required int? MinRate { get; init; }
    public required bool Sharing { get; init; }
    public required IReadOnlyList<string> ShareFolders { get; init; }
    /// <summary>Empty: every format is shared.</summary>
    public required IReadOnlyList<string> ShareFormats { get; init; }
    public required bool ShareOnlyVerified { get; init; }
    public required bool UploadsOnMobileData { get; init; }
    public required int UploadSlots { get; init; }
    public required int UploadLimitKBps { get; init; }
}

/// <summary>Settings → BitTorrent (sent back whole with torrent.setSettings).</summary>
public sealed record TorrentSettings
{
    public required bool Enabled { get; init; }
    public required IReadOnlyList<Indexer> Indexers { get; init; }
    public required bool SeedByDefault { get; init; }
    public required int DownloadLimitKBps { get; init; }
    public required int UploadLimitKBps { get; init; }
    public required int Port { get; init; }
    public required bool AllowLan { get; init; }
    public required bool MobileData { get; init; }
    public required int ReserveGb { get; init; }
    public required bool NoticeAccepted { get; init; }
    public required bool ArchiveEnabled { get; init; }
    /// <summary>First-party music discovery providers enabled by the user.</summary>
    public IReadOnlyList<string>? BuiltInIndexerIds { get; init; }
}

public sealed record Indexer
{
    /// <summary>"Indexer": the bridge names nested Kotlin classes (the core ignores it when settings come back).</summary>
    public string? Type { get; init; }
    public required string Name { get; init; }
    public required string Url { get; init; }
    public required string? KeyRef { get; init; }
    public required bool InsecureHttpConfirmed { get; init; }
}

/// <summary>Playback, updates and the stream cache (settings.get).</summary>
public sealed record SettingsView
{
    public required PlaybackSettingsView? Playback { get; init; }
    public required IReadOnlyList<Choice> BufferProfiles { get; init; }
    public required bool AutoCheck { get; init; }
    public required bool TestBuilds { get; init; }
    public required string CurrentVersion { get; init; }
    public required long StreamQuota { get; init; }
    public required double StreamReservedShare { get; init; }
    public required long StreamUsedBytes { get; init; }
}

public sealed record PlaybackSettingsView
{
    public required int CrossfadeMs { get; init; }
    public required string BufferProfile { get; init; }
    public required int BufferMs { get; init; }
    public required bool AdaptiveQuality { get; init; }
    public required bool SharedFallback { get; init; }
    /// <summary>Autoplay: when the queue runs out (repeat off), similar library songs keep playing.</summary>
    public required bool Autoplay { get; init; }
}

/// <summary>BitTorrent (torrent topic).</summary>
public sealed record TorrentView
{
    public required bool Enabled { get; init; }
    public required TorrentSettings Settings { get; init; }
    public required bool CanSearch { get; init; }
    public required bool HasIndexers { get; init; }
    public required bool Running { get; init; }
    public required string? Error { get; init; }
    public required string? Busy { get; init; }
    public required bool Searching { get; init; }
    public required SheetView? Sheet { get; init; }
    public required IReadOnlyList<TorrentRow> Groups { get; init; }
    public required IReadOnlyList<TorrentResultView> Results { get; init; }
}

public sealed record SheetView
{
    public required string GroupId { get; init; }
    public required string? Title { get; init; }
    public required IReadOnlyList<SheetFile> Files { get; init; }
    public required int Hidden { get; init; }
    public required IReadOnlyList<int> Preselected { get; init; }
    public required bool SeedByDefault { get; init; }
}

public sealed record SheetFile
{
    public required int Index { get; init; }
    public required string Path { get; init; }
    public required long Length { get; init; }
    public required bool Audio { get; init; }
}

public sealed record TorrentRow
{
    public required string GroupId { get; init; }
    public required string Title { get; init; }
    public required double Progress { get; init; }
    public required long? DownBps { get; init; }
    public required long? UpBps { get; init; }
    public required int? Peers { get; init; }
    public required bool Seeding { get; init; }
    public required bool Paused { get; init; }
    public required bool Queued { get; init; }
    public required bool Complete { get; init; }
    public required int Files { get; init; }
}

public sealed record TorrentResultView
{
    public required int Index { get; init; }
    public required string Title { get; init; }
    public required string Indexer { get; init; }
    public required string? Licence { get; init; }
    public required long? Size { get; init; }
    public required int? Seeders { get; init; }
    public required bool AudioCategory { get; init; }
    public required bool Archive { get; init; }
}

/// <summary>Now Playing's readout (nowPlaying topic), worked out in the core with the old screen's words.</summary>
public sealed record NowPlayingView
{
    public required string Source { get; init; }
    public required string Device { get; init; }
    public required string? OutputFormat { get; init; }
    public required string Badge { get; init; }
    /// <summary>"verified", "ok", "problem" or "unknown".</summary>
    public required string Verdict { get; init; }
    public required string? Summary { get; init; }
    public required bool Md5Verified { get; init; }
    public required bool DspActive { get; init; }
    public required long Underruns { get; init; }
    public required IReadOnlyList<string> Notes { get; init; }
    public required bool NotesAreProblems { get; init; }
    public required string? PipelineSummary { get; init; }
    public required IReadOnlyList<CheckView> Checks { get; init; }
    public required IReadOnlyList<string> NotProven { get; init; }
    public required IReadOnlyList<StageView> SignalPath { get; init; }
    public required StreamView? Stream { get; init; }
    public required CastView? Cast { get; init; }
}

public sealed record CheckView
{
    public required string Mark { get; init; }
    public required string Text { get; init; }
    /// <summary>"verified", "failed" or "other".</summary>
    public required string State { get; init; }
}

public sealed record StageView
{
    public required string Name { get; init; }
    public required string Detail { get; init; }
    public required bool? Ok { get; init; }
}

public sealed record StreamView
{
    public required string Label { get; init; }
    /// <summary>"error", "warning" or "ok".</summary>
    public required string State { get; init; }
    public required string? Buffered { get; init; }
    public required string? Note { get; init; }
    public required IReadOnlyList<string> Info { get; init; }
    public required bool CanRetry { get; init; }
    public required bool CanSave { get; init; }
}

public sealed record CastView
{
    public required string Renderer { get; init; }
    public required string Status { get; init; }
    public required bool Delivered { get; init; }
    public required string Line { get; init; }
    public required string Note { get; init; }
    public required string? Queue { get; init; }
    public required bool Playing { get; init; }
    public required bool HasNext { get; init; }
    public required int? Volume { get; init; }
}

public sealed record CastRenderer
{
    public required string Name { get; init; }
    public required string? Model { get; init; }
}

/// <summary>Lyrics (player.lyrics): synced lines have a start time; words may be timed too.</summary>
public sealed record Lyrics
{
    public required IReadOnlyList<LyricLine> Lines { get; init; }
    public required string Source { get; init; }
    [JsonIgnore] public bool Synced => Lines.Any(l => l.StartMs is not null);

    /// <summary>The line playing at <paramref name="positionMs"/> (the last one started), or -1 before the first.</summary>
    public int LineAt(long positionMs)
    {
        if (!Synced) return -1;
        var ans = -1;
        for (var i = 0; i < Lines.Count; i++) { if (Lines[i].StartMs is { } t && t <= positionMs) ans = i; else if (Lines[i].StartMs is not null) break; }
        return ans;
    }
}

public sealed record LyricLine
{
    public required long? StartMs { get; init; }
    public required string Text { get; init; }
    public required IReadOnlyList<LyricWord> Words { get; init; }
}

public sealed record LyricWord
{
    public required long StartMs { get; init; }
    public required string Text { get; init; }
}

/// <summary>A cover file written by the core (art.track, art.album) and its accent colour (ARGB).</summary>
public sealed record ArtFile
{
    public required string Path { get; init; }
    public required int Accent { get; init; }
}

/// <summary>The updater, one case at a time ("type" names it).</summary>
[JsonPolymorphic(TypeDiscriminatorPropertyName = "type")]
[JsonDerivedType(typeof(UpdateIdle), "Idle")]
[JsonDerivedType(typeof(UpdateChecking), "Checking")]
[JsonDerivedType(typeof(UpdateUpToDate), "UpToDate")]
[JsonDerivedType(typeof(UpdateAvailable), "Available")]
[JsonDerivedType(typeof(UpdateDownloading), "Downloading")]
[JsonDerivedType(typeof(UpdateFailed), "Failed")]
public abstract record UpdateState;
public sealed record UpdateIdle : UpdateState;
public sealed record UpdateChecking : UpdateState;
public sealed record UpdateUpToDate : UpdateState { public required string Version { get; init; } }
public sealed record UpdateAvailable : UpdateState { public required UpdateRelease Release { get; init; } public required UpdateAsset Asset { get; init; } }
public sealed record UpdateDownloading : UpdateState { public required UpdateRelease Release { get; init; } public required int Percent { get; init; } }

/// <summary>A GitHub release the updater found (update module, Release).</summary>
public sealed record UpdateRelease
{
    public required UpdateVersion Version { get; init; }
    public required string Tag { get; init; }
    public required bool Prerelease { get; init; }
    public required string Notes { get; init; }
    public required string Page { get; init; }
    public required IReadOnlyList<UpdateAsset> Assets { get; init; }
}

/// <summary>A version as the updater compares it: 0.0.14, 0.0.14-rc1.</summary>
public sealed record UpdateVersion
{
    public required int Major { get; init; }
    public required int Minor { get; init; }
    public required int Patch { get; init; }
    public required string? Suffix { get; init; }
    public override string ToString() => $"{Major}.{Minor}.{Patch}" + (Suffix is { } s ? "-" + s : "");
}

public sealed record UpdateAsset
{
    public required string Name { get; init; }
    public required string Url { get; init; }
    public required long Size { get; init; }
    public required string? Sha256 { get; init; }
}
public sealed record UpdateFailed : UpdateState { public required string Message { get; init; } }

/// <summary>A Fidelis theme style offered on Windows (design module, ThemeStyle).</summary>
public sealed record ThemeStyleInfo
{
    public required string Name { get; init; }
    public required string Label { get; init; }
    public required string Blurb { get; init; }
}

/// <summary>A style's colours (design module, Colors), each a signed 32-bit ARGB value.</summary>
public sealed record ThemeColors
{
    public required int Background { get; init; }
    public required int Surface { get; init; }
    public required int SurfaceRaised { get; init; }
    public required int SurfaceOverlay { get; init; }
    public required int Primary { get; init; }
    public required int OnPrimary { get; init; }
    public required int PrimaryContainer { get; init; }
    public required int OnPrimaryContainer { get; init; }
    public required int Secondary { get; init; }
    public required int OnBackground { get; init; }
    public required int OnSurface { get; init; }
    public required int TextSecondary { get; init; }
    public required int TextTertiary { get; init; }
    public required int TextDisabled { get; init; }
    public required int Outline { get; init; }
    public required int Divider { get; init; }
    public required int Focus { get; init; }
    public required int Success { get; init; }
    public required int Warning { get; init; }
    public required int Error { get; init; }
}
