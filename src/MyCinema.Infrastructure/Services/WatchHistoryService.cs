using Microsoft.Extensions.Logging;
using MyCinema.Core.Interfaces;
using MyCinema.Core.Models;
using MyCinema.Core.Playback;

namespace MyCinema.Infrastructure.Services;

public sealed record SharedWatchProgress(long Revision, PlaybackProgress? Progress);

/// <summary>Serializes progress writes independently of native callbacks and the WPF lifetime.</summary>
public sealed class WatchHistoryService : IDisposable
{
    private readonly IPlaybackService _playback;
    private readonly ILibraryRepository _library;
    private readonly IProgressRepository _progress;
    private readonly ISettingsService _settings;
    private readonly ILogger<WatchHistoryService> _logger;
    private readonly TimeProvider _clock;
    private readonly object _gate = new();
    // Accessed only on the write queue. Revisions also advance on resets that delete a row.
    private readonly Dictionary<long, (long Revision, bool FromPhone)> _progressRevisions = new();
    private readonly Dictionary<long, DateTimeOffset> _manualEdits = new();
    private Task _pending = Task.CompletedTask;
    private PlaybackSnapshot? _latest;
    private PlaybackSnapshot? _advancingFrom;
    private long _revision = -1;
    private long? _suppressedSession;
    private DateTimeOffset _lastSave;
    private (long Session, long Position, long Duration, bool Ended)? _lastCheckpoint;
    private bool _disposed;

    public WatchHistoryService(IPlaybackService playback, ILibraryRepository library, IProgressRepository progress,
        ISettingsService settings, ILogger<WatchHistoryService> logger, TimeProvider? clock = null)
    {
        _playback = playback;
        _library = library;
        _progress = progress;
        _settings = settings;
        _logger = logger;
        _clock = clock ?? TimeProvider.System;
        playback.Changed += OnPlaybackChanged;
    }

    public event EventHandler? Saved;
    public string? Warning { get; private set; }
    public async Task<ApplicationSettings> LoadSettingsAsync()
    {
        try { return await _settings.LoadAsync().ConfigureAwait(false); }
        catch (Exception error) { ReportFailure(error); return new(); }
    }

    public async Task<PlaybackProgress?> GetProgressAsync(string path)
    {
        await FlushAsync().ConfigureAwait(false);
        try
        {
            var file = await _library.FindFileAsync(path).ConfigureAwait(false);
            return file is null ? null : await _progress.GetAsync(file.Id).ConfigureAwait(false);
        }
        catch (Exception error) { ReportFailure(error); return null; }
    }

    private void OnPlaybackChanged(object? sender, PlaybackChangedEventArgs args)
    {
        lock (_gate)
        {
            var snapshot = args.Snapshot;
            if (_disposed || snapshot.Revision <= _revision) return;
            _revision = snapshot.Revision;
            if (snapshot.SessionId == _suppressedSession) return;
            var previous = _latest;
            if (previous?.SessionId != snapshot.SessionId)
            {
                if (previous is not null) EnqueueSave(previous);
                _advancingFrom = previous;
                _lastSave = _clock.GetUtcNow();
            }
            // Wait for the replacement episode to actually start; cancelled or failed opens don't complete anything.
            if (snapshot.State == PlaybackState.Playing && _advancingFrom is { } outgoing)
            {
                EnqueueSave(outgoing, snapshot.FilePath);
                _advancingFrom = null;
            }
            else if (snapshot.State is PlaybackState.Stopped or PlaybackState.Error or PlaybackState.Empty)
                _advancingFrom = null;
            // Stop resets VLC's clock. Persist the last position before that reset.
            if (snapshot.State == PlaybackState.Stopped && previous?.SessionId == snapshot.SessionId)
                snapshot = snapshot with { PositionMs = previous.PositionMs };
            _latest = snapshot;
            if (snapshot.State is PlaybackState.Paused or PlaybackState.Stopped or PlaybackState.Ended or PlaybackState.Error)
            {
                if (previous?.State != snapshot.State || previous.PositionMs != snapshot.PositionMs)
                    EnqueueSave(snapshot);
            }
            else if (snapshot.State == PlaybackState.Playing && _clock.GetUtcNow() - _lastSave >= TimeSpan.FromSeconds(10))
                EnqueueSave(snapshot);
        }
    }

    private void EnqueueSave(PlaybackSnapshot snapshot, string? nextPath = null)
    {
        if (snapshot.FilePath is null || snapshot.DurationMs <= 0 || snapshot.State == PlaybackState.Opening) return;
        var checkpoint = (snapshot.SessionId, snapshot.PositionMs, snapshot.DurationMs, snapshot.State == PlaybackState.Ended);
        if (nextPath is null)
        {
            if (_lastCheckpoint == checkpoint) return;
            _lastCheckpoint = checkpoint;
        }
        _lastSave = _clock.GetUtcNow();
        Enqueue(async () =>
        {
            try
            {
                // Unscanned files remain playable without inserting unrelated library records.
                var file = await _library.FindFileAsync(snapshot.FilePath).ConfigureAwait(false);
                if (file is null) return;
                var existing = await _progress.GetAsync(file.Id).ConfigureAwait(false);
                if (nextPath is not null)
                {
                    if (existing?.IsCompleted == true || snapshot.PositionMs < snapshot.DurationMs * 0.9 ||
                        !await IsLaterSeriesItemAsync(file, nextPath).ConfigureAwait(false)) return;
                    var duration = existing?.DurationMs > 0 ? existing.DurationMs : snapshot.DurationMs;
                    await SavePositionAsync(file.Id, existing?.PositionMs ?? snapshot.PositionMs, duration, true, existing).ConfigureAwait(false);
                    return;
                }
                await SavePositionAsync(file.Id, snapshot.PositionMs, snapshot.DurationMs,
                    snapshot.State == PlaybackState.Ended, existing).ConfigureAwait(false);
            }
            catch
            {
                lock (_gate)
                    if (nextPath is null && _lastCheckpoint == checkpoint) _lastCheckpoint = null;
                throw;
            }
        });
    }

    public Task<SharedWatchProgress> ReadSharedProgressAsync(MediaFile file)
    {
        lock (_gate)
        {
            if (_latest is { } snapshot && string.Equals(snapshot.FilePath, file.FilePath, StringComparison.OrdinalIgnoreCase))
                EnqueueSave(snapshot);
            return EnqueueResult(async () => new SharedWatchProgress(_progressRevisions.GetValueOrDefault(file.Id).Revision,
                await _progress.GetAsync(file.Id).ConfigureAwait(false)));
        }
    }

    public async Task<PlaybackProgress?> GetPhoneProgressAsync(long fileId)
    {
        Task<PlaybackProgress?> pending;
        lock (_gate)
            pending = EnqueueResult(() => _progressRevisions.GetValueOrDefault(fileId).FromPhone
                ? _progress.GetAsync(fileId)
                : Task.FromResult<PlaybackProgress?>(null));
        try { return await pending.ConfigureAwait(false); }
        catch (Exception) { return null; } // Enqueue reports database failures to the player.
    }

    public Task<(bool Accepted, SharedWatchProgress State)> SaveSharedProgressAsync(long fileId, long expectedRevision,
        long position, long duration, bool completed)
    {
        lock (_gate)
            return EnqueueResult(async () =>
            {
                var revision = _progressRevisions.GetValueOrDefault(fileId).Revision;
                var existing = await _progress.GetAsync(fileId).ConfigureAwait(false);
                if (revision != expectedRevision)
                    return (false, new SharedWatchProgress(revision, existing));
                var saved = await SavePositionAsync(fileId, position, duration, completed, existing, fromPhone: true).ConfigureAwait(false);
                return (true, new SharedWatchProgress(_progressRevisions[fileId].Revision, saved));
            });
    }

    public Task<SharedWatchProgress> SavePhoneCheckpointAsync(long fileId, long position, long duration, bool completed,
        DateTimeOffset playedAt)
    {
        lock (_gate)
            return EnqueueResult(async () =>
            {
                var now = _clock.GetUtcNow();
                if (playedAt > now) playedAt = now;
                var existing = await _progress.GetAsync(fileId).ConfigureAwait(false);
                if ((existing is null || existing.UpdatedUtc < playedAt) &&
                    _manualEdits.GetValueOrDefault(fileId) < playedAt)
                    existing = await SavePositionAsync(fileId, position, duration, completed, existing,
                        fromPhone: true, playedAt: playedAt).ConfigureAwait(false);
                return new SharedWatchProgress(_progressRevisions.GetValueOrDefault(fileId).Revision, existing);
            });
    }

    private async Task<PlaybackProgress> SavePositionAsync(long fileId, long position, long duration, bool completed,
        PlaybackProgress? existing, bool fromPhone = false, DateTimeOffset? playedAt = null)
    {
        var now = playedAt ?? _clock.GetUtcNow();
        var saved = await _progress.SaveAsync(new PlaybackProgress
        {
            MediaFileId = fileId, PositionMs = PlaybackMath.ClampPosition(position, duration), DurationMs = duration,
            IsCompleted = completed || existing?.IsCompleted == true, LastPlayedUtc = now,
            UpdatedUtc = existing is not null && existing.UpdatedUtc > now ? existing.UpdatedUtc : now
        }).ConfigureAwait(false);
        NotifySaved(fileId, fromPhone);
        return saved;
    }

    private void NotifySaved(long fileId, bool fromPhone = false)
    {
        _progressRevisions[fileId] = (_progressRevisions.GetValueOrDefault(fileId).Revision + 1, fromPhone);
        Warning = null;
        Saved?.Invoke(this, EventArgs.Empty);
    }

    private async Task<bool> IsLaterSeriesItemAsync(MediaFile previousFile, string nextPath)
    {
        var nextFile = await _library.FindFileAsync(nextPath).ConfigureAwait(false);
        if (nextFile is null || nextFile.LibraryItemId == previousFile.LibraryItemId) return false;
        var snapshot = await _library.GetSnapshotAsync().ConfigureAwait(false);
        var items = snapshot.Items.ToDictionary(i => i.Id);
        var previous = items.GetValueOrDefault(previousFile.LibraryItemId);
        var next = items.GetValueOrDefault(nextFile.LibraryItemId);
        var franchises = new FranchiseWatchOrder(items, snapshot.FranchiseMoviePlacements);
        if (franchises.FindFranchise(previousFile.LibraryItemId) is { } franchiseId &&
            franchises.FindFranchise(nextFile.LibraryItemId) == franchiseId)
        {
            var order = franchises.Build(franchiseId);
            return order.SkipWhile(i => i.Id != previousFile.LibraryItemId).Skip(1).Any(i => i.Id == nextFile.LibraryItemId);
        }
        if (previous is not { ItemType: LibraryItemType.Episode, ParentId: { } previousSeasonId } ||
            next is not { ItemType: LibraryItemType.Episode, ParentId: { } nextSeasonId }) return false;
        var previousSeason = items.GetValueOrDefault(previousSeasonId);
        var nextSeason = items.GetValueOrDefault(nextSeasonId);
        if (previousSeason is not { ItemType: LibraryItemType.Season, ParentId: { } showId } ||
            nextSeason is not { ItemType: LibraryItemType.Season } || nextSeason.ParentId != showId) return false;
        var previousNumber = previousSeason.SeasonNumber ?? previous.SeasonNumber;
        var nextNumber = nextSeason.SeasonNumber ?? next.SeasonNumber;
        return previousNumber is not null && nextNumber is not null &&
            (nextNumber > previousNumber || nextNumber == previousNumber &&
                previous.EpisodeNumber is not null && next.EpisodeNumber > previous.EpisodeNumber);
    }

    // Caller holds _gate. Continuations always run on workers, never in a VLC callback.
    private Task Enqueue(Func<Task> operation) => _pending = _pending.ContinueWith(async _ =>
    {
        try { await operation().ConfigureAwait(false); }
        catch (Exception error) { ReportFailure(error); }
    }, CancellationToken.None, TaskContinuationOptions.None, TaskScheduler.Default).Unwrap();

    private Task<T> EnqueueResult<T>(Func<Task<T>> operation)
    {
        var completion = new TaskCompletionSource<T>(TaskCreationOptions.RunContinuationsAsynchronously);
        Enqueue(async () =>
        {
            try { completion.SetResult(await operation().ConfigureAwait(false)); }
            catch (Exception error) { completion.SetException(error); throw; }
        });
        return completion.Task;
    }

    public Task FlushAsync()
    {
        lock (_gate)
        {
            if (_latest is { } snapshot) EnqueueSave(snapshot);
            return _pending;
        }
    }

    public Task ResetAsync(long fileId) => EditAsync(fileId, null);
    public Task SetWatchedAsync(long fileId, bool watched) => EditAsync(fileId, watched);

    private async Task EditAsync(long fileId, bool? watched)
    {
        try
        {
            var file = (await _library.GetAllFilesAsync().ConfigureAwait(false)).FirstOrDefault(f => f.Id == fileId);
            Task pending;
            lock (_gate)
            {
                if (_latest is { } snapshot && string.Equals(snapshot.FilePath, file?.FilePath, StringComparison.OrdinalIgnoreCase))
                {
                    EnqueueSave(snapshot);
                    // Manual edits win over callbacks from the old paused session.
                    _suppressedSession = snapshot.SessionId;
                    _latest = null;
                }
                pending = Enqueue(async () =>
                {
                    if (watched is null) await _progress.ResetAsync(fileId).ConfigureAwait(false);
                    else
                    {
                        var existing = await _progress.GetAsync(fileId).ConfigureAwait(false);
                        var duration = existing?.DurationMs ?? file?.DurationMs ?? 0;
                        var now = _clock.GetUtcNow();
                        await _progress.SaveAsync(new PlaybackProgress
                        {
                            MediaFileId = fileId, DurationMs = duration,
                            PositionMs = watched.Value ? duration : existing?.IsCompleted == false ? existing.PositionMs : 0,
                            IsCompleted = watched.Value, LastPlayedUtc = existing?.LastPlayedUtc ?? now,
                            UpdatedUtc = existing is not null && existing.UpdatedUtc > now ? existing.UpdatedUtc : now
                        }).ConfigureAwait(false);
                    }
                    _manualEdits[fileId] = _clock.GetUtcNow();
                    NotifySaved(fileId);
                });
            }
            await pending.ConfigureAwait(false);
        }
        catch (Exception error) { ReportFailure(error); }
    }

    private void ReportFailure(Exception error)
    {
        _logger.LogError(error, "Could not read or save watch progress");
        Warning = "Watch progress could not be saved or read. Check the library drive and try again.";
        Saved?.Invoke(this, EventArgs.Empty);
    }

    public void Dispose()
    {
        lock (_gate) { _disposed = true; }
        _playback.Changed -= OnPlaybackChanged;
        // MainWindow flushes before stopping; queued work has no dependency on the UI dispatcher.
        FlushAsync().GetAwaiter().GetResult();
    }
}
