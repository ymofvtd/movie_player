namespace MyCinema.Core.Playback;

public sealed record PlaybackSnapshot(
    PlaybackState State = PlaybackState.Empty,
    string? FilePath = null,
    long PositionMs = 0,
    long DurationMs = 0,
    bool CanSeek = false,
    int Volume = 80,
    bool IsMuted = false,
    string? ErrorMessage = null,
    long Revision = 0)
{
    public bool HasMedia => FilePath is not null;
    public bool IsBuffering { get; init; }
    public bool AwaitingPlaybackProgress { get; init; }
    public long SessionId { get; init; }
    public IReadOnlyList<PlaybackTrack> AudioTracks { get; init; } = [];
    public IReadOnlyList<PlaybackTrack> SubtitleTracks { get; init; } = [];
    public IReadOnlyList<PlaybackTrack> SecondarySubtitleTracks { get; init; } = [];
    public int AudioTrackId { get; init; } = -1;
    public int SubtitleTrackId { get; init; } = -1;
    public int SecondarySubtitleTrackId { get; init; } = -1;
    public SubtitleOverlay? SubtitleOverlay { get; init; }
    public double Speed { get; init; } = 1;
    public double VideoFrameDurationMs { get; init; }
    public VideoAspectRatio AspectRatio { get; init; }
    public string? ErrorDetails { get; init; }
}

public sealed class PlaybackChangedEventArgs(PlaybackSnapshot snapshot) : EventArgs
{
    public PlaybackSnapshot Snapshot { get; } = snapshot;
}
