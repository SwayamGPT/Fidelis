using Fidelis.Core;
using Windows.Media;
using Windows.Media.Playback;

namespace Fidelis.WinUI.Services;

/// <summary>
/// Windows' own media controls: media keys, the media flyout and the lock screen show and control Fidelis.
/// A MediaPlayer is used only to obtain the system controls (its own playback is never used: audio stays in the
/// core's bit-perfect WASAPI path).
/// </summary>
public sealed class MediaControls
{
    private readonly MediaPlayer holder = new();
    private readonly SystemMediaTransportControls smtc;
    private readonly Shell shell;
    private string? shownKey;

    public MediaControls(Shell shell)
    {
        this.shell = shell;
        holder.CommandManager.IsEnabled = false;
        smtc = holder.SystemMediaTransportControls;
        smtc.IsEnabled = true;
        smtc.IsPlayEnabled = smtc.IsPauseEnabled = smtc.IsNextEnabled = smtc.IsPreviousEnabled = true;
        smtc.ButtonPressed += (_, e) =>
        {
            var method = e.Button switch
            {
                SystemMediaTransportControlsButton.Play or SystemMediaTransportControlsButton.Pause => "player.toggle",
                SystemMediaTransportControlsButton.Next => "player.next",
                SystemMediaTransportControlsButton.Previous => "player.previous",
                SystemMediaTransportControlsButton.Stop => "player.stop",
                _ => null,
            };
            if (method is not null) App.Window.DispatcherQueue.TryEnqueue(() => shell.Run(method));
        };
        shell.PropertyChanged += (_, e) => { if (e.PropertyName == nameof(Shell.Player)) Update(); };
    }

    private void Update()
    {
        var p = shell.Player;
        smtc.PlaybackStatus = p?.State switch
        {
            PlayState.PLAYING => MediaPlaybackStatus.Playing,
            PlayState.PAUSED or PlayState.BUFFERING => MediaPlaybackStatus.Paused,
            PlayState.ENDED or PlayState.IDLE or null => MediaPlaybackStatus.Stopped,
            _ => MediaPlaybackStatus.Changing,
        };
        var t = p?.Current;
        if (t?.Key == shownKey) return;
        shownKey = t?.Key;
        var d = smtc.DisplayUpdater;
        d.ClearAll();
        if (t is not null)
        {
            d.Type = MediaPlaybackType.Music;
            d.MusicProperties.Title = t.Title;
            d.MusicProperties.Artist = t.Artist;
            d.MusicProperties.AlbumTitle = t.Album;
        }
        d.Update();
    }
}
