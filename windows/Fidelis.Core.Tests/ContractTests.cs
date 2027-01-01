using System.Text.Json;
using Fidelis.Core;
using Xunit;

namespace Fidelis.Core.Tests;

/// <summary>Every message the Kotlin core writes must be read exactly by the C# models: no unknown, no missing field.</summary>
public class ContractTests
{
    private static JsonElement Fixture(string name) =>
        JsonDocument.Parse(File.ReadAllText(Path.Combine(AppContext.BaseDirectory, "bridge-fixtures", name + ".json"))).RootElement.Clone();

    [Fact] public void App() { var a = BridgeJson.Read<AppState>(Fixture("app")); Assert.Equal("USB DAC", Assert.Single(a.Devices).Name); Assert.Equal(Session.NONE, a.Session); }
    [Fact] public void Library() { var l = BridgeJson.Read<List<Album>>(Fixture("library")); Assert.Equal(3, Assert.Single(l).Tracks.Count); Assert.False(l[0].Tracks[0].Streamed); }
    [Fact] public void Player()
    {
        var p = BridgeJson.Read<PlayerState>(Fixture("player"));
        Assert.Equal("Because you played Song", p.Autoplay[p.Queue[^1].Key]);
        Assert.Equal(PlayState.PLAYING, p.State);
        Assert.Equal("Song 2", p.Current?.Title);
        Assert.Equal("BIT-PERFECT · WASAPI exclusive", p.Badge);
        Assert.False(p.Dsp.Enabled);
    }
    [Fact] public void Position() => Assert.Equal(61_000, BridgeJson.Read<Position>(Fixture("position")).PositionMs);
    [Fact] public void Acquire()
    {
        var a = BridgeJson.Read<AcquireState>(Fixture("acquire"));
        Assert.True(a.Connected);
        var d = Assert.Single(a.Downloads);
        Assert.Equal(30_000_000, d.SizeBytes); Assert.False(d.Finished); Assert.Equal("free slot", Assert.Single(Assert.Single(d.Candidates).Reasons));
    }
    [Fact] public void Playlists()
    {
        Assert.True(BridgeJson.Read<List<PlaylistInfo>>(Fixture("playlists"))[0].Favourites);
        var p = BridgeJson.Read<PlaylistView>(Fixture("playlist"));
        Assert.Equal(2, p.Id); Assert.Null(p.Tracks[1].Key); Assert.NotNull(p.Tracks[0].Key);
    }
    [Fact] public void Sound()
    {
        var v = BridgeJson.Read<SoundView>(Fixture("sound"));
        Assert.True(v.Active); Assert.True(v.Imported); Assert.Null(v.GraphicGains);
        Assert.Equal(FilterType.HIGH_SHELF, v.Settings.Preset!.Filters[1].Type); Assert.False(v.Settings.Preset.Filters[1].Enabled);
        var o = BridgeJson.Read<SoundOptions>(Fixture("sound-options"));
        Assert.Null(o.OutputRates[0]); Assert.Equal(10, o.Bands.Count); Assert.Contains(o.GraphicPresets, p => p.Name == "Bass boost");
    }
    [Fact] public void ClearingASettingSendsNull()
    {
        var json = System.Text.Json.JsonSerializer.Serialize(new Dictionary<string, object?> { ["outputRate"] = null }, BridgeJson.Options);
        Assert.Equal("{\"outputRate\":null}", json);
    }
    [Fact] public void Network()
    {
        Assert.True(Assert.Single(BridgeJson.Read<List<SourceView>>(Fixture("network-sources"))).Pinned);
        var e = BridgeJson.Read<List<EntryView>>(Fixture("network-entries"));
        Assert.True(e[0].Dir); Assert.True(e[1].Playable); Assert.Equal(30_000_000, e[1].Size);
        Assert.Equal("AB:CD", BridgeJson.Read<CheckResult>(Fixture("network-check")).Fingerprint);
    }
    [Fact] public void Torrent()
    {
        var t = BridgeJson.Read<TorrentView>(Fixture("torrent"));
        Assert.Equal([0], t.Sheet!.Preselected); Assert.False(t.Sheet.Files[1].Audio); Assert.Equal(0.5, t.Groups[0].Progress); Assert.True(t.Results[0].Archive);
    }
    [Fact] public void Settings()
    {
        var v = BridgeJson.Read<SettingsView>(Fixture("settings"));
        Assert.True(v.Playback!.Autoplay);
        Assert.Equal(2000, v.Playback!.CrossfadeMs); Assert.Contains(v.BufferProfiles, c => c.Name == "LOW_LATENCY");
        Assert.Null(BridgeJson.Read<SettingsView>(Fixture("settings-no-engine")).Playback);
        Assert.Equal(24, BridgeJson.Read<AcquireState>(Fixture("acquire")).Settings.MinBits);
        var ts = BridgeJson.Read<TorrentView>(Fixture("torrent")).Settings;
        Assert.Equal("ref-1", ts.Indexers[0].KeyRef);
        Assert.Null(ts.BuiltInIndexerIds); // older settings: the built-in sources follow ArchiveEnabled
    }
    [Fact] public void NowPlaying()
    {
        var n = BridgeJson.Read<NowPlayingView>(Fixture("nowPlaying"));
        Assert.Equal("verified", n.Verdict); Assert.Null(n.SignalPath[1].Ok); Assert.True(n.Stream!.CanSave); Assert.Equal(40, n.Cast!.Volume);
        var l = BridgeJson.Read<Lyrics>(Fixture("lyrics"));
        Assert.True(l.Synced); Assert.Equal(-1, l.LineAt(500)); Assert.Equal(0, l.LineAt(1500)); Assert.Null(l.Lines[1].StartMs);
        Assert.Null(Assert.Single(BridgeJson.Read<List<CastRenderer>>(Fixture("cast-renderers"))).Model);
    }
    [Fact] public void HubRequests() => Assert.Equal(0.71, Assert.Single(Assert.Single(BridgeJson.Read<AppState>(Fixture("app-hub")).Downloads!).Candidates).Score);
    [Fact] public void Art() => Assert.EndsWith("ab.png", BridgeJson.Read<ArtFile>(Fixture("art")).Path);
    [Fact] public void NoSearchIsNull() => Assert.Null(BridgeJson.ReadOrNull<SearchView>(System.Text.Json.JsonDocument.Parse("null").RootElement));
    [Fact] public void Search()
    {
        var s = BridgeJson.Read<SearchView>(Fixture("search"));
        var h = Assert.Single(s.Albums);
        Assert.Equal("FLAC 24/96", h.Format);
        var f = Assert.Single(h.Tracks);
        Assert.Equal(96000, f.SampleRate); Assert.True(f.Streamable); Assert.Equal("01 Song 1", f.Name);
    }
    [Fact] public void Dj() { var d = BridgeJson.Read<DjState>(Fixture("dj")); Assert.Equal(SessionKind.MIX, d.Kind); Assert.Contains("New to you", Assert.Single(d.Picks).Reasons); Assert.Equal(8, Assert.Single(d.Past).Played); Assert.True(d.StartsAfterCurrent); }
    [Fact] public void DjModel() { var m = BridgeJson.Read<DjModelState>(Fixture("djModel")); Assert.Equal("qwen3-1.7b", m.Downloading); Assert.Equal("Qwen3 1.7B", Assert.Single(m.Offered).Name); }
    [Fact] public void Spotify()
    {
        var s = BridgeJson.Read<SpotifyState>(Fixture("spotify"));
        Assert.True(s.BuiltIn);
        Assert.Equal(["Band", "Guest"], Assert.Single(s.Results).Artists);
        var p = BridgeJson.Read<SpotifyPlayback>(Fixture("spotifyPlayback"));
        Assert.Equal("Song 1", p.Item?.Title); Assert.Equal(61_000, p.PositionMs);
    }

    [Fact] public void Updates()
    {
        Assert.IsType<UpdateIdle>(BridgeJson.Read<UpdateState>(Fixture("updates-idle")));
        Assert.Equal("0.0.13", Assert.IsType<UpdateUpToDate>(BridgeJson.Read<UpdateState>(Fixture("updates-uptodate"))).Version);
        Assert.Equal("offline", Assert.IsType<UpdateFailed>(BridgeJson.Read<UpdateState>(Fixture("updates-failed"))).Message);
        var a = Assert.IsType<UpdateAvailable>(BridgeJson.Read<UpdateState>(Fixture("updates-available")));
        Assert.Equal("0.0.14", a.Release.Version.ToString()); Assert.Equal(150_000_000, a.Asset.Size);
    }

    [Fact] public void Theme()
    {
        var c = BridgeJson.Read<ThemeColors>(Fixture("theme-colors"));
        Assert.Equal(0xFFu, (uint)c.Background >> 24); // opaque
        Assert.Contains(BridgeJson.Read<List<ThemeStyleInfo>>(Fixture("theme-styles")), s => s.Name == "FIDELIS");
    }

    [Fact] public void Enums_match_the_kotlin_ones_exactly()
    {
        var e = Fixture("enums");
        void Same<T>(string name) where T : struct, Enum =>
            Assert.Equal(e.GetProperty(name).EnumerateArray().Select(x => x.GetString()!), Enum.GetNames<T>());
        Same<PlayState>("PlayState"); Same<RepeatMode>("RepeatMode"); Same<Session>("Session"); Same<SessionKind>("SessionKind"); Same<IdeaStage>("IdeaStage"); Same<FilterType>("FilterType");
    }

    [Fact] public void An_unknown_field_is_refused()
    {
        var json = JsonDocument.Parse("""{"positionMs":1,"durationMs":2,"index":0,"surprise":true}""").RootElement;
        Assert.Throws<JsonException>(() => BridgeJson.Read<Position>(json));
    }

    [Fact] public void A_missing_field_is_refused()
    {
        var json = JsonDocument.Parse("""{"positionMs":1,"index":0}""").RootElement;
        Assert.Throws<JsonException>(() => BridgeJson.Read<Position>(json));
    }
}
