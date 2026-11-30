using MyCinema.Core.Interfaces;
using MyCinema.Core.Playback;
using MyCinema.Infrastructure.Services;

namespace Person_Movie_Player.Services;

public sealed record DeviceSyncState(Guid Epoch, long Sequence, long LibraryRevision, string? Owner);

public sealed class DevicePlayback : IDisposable
{
    private const string Desktop = "pc";
    private readonly IPlaybackService _playback;
    private readonly WatchHistoryService _history;
    private readonly LibraryStore _library;
    private readonly object _gate = new();
    private readonly SemaphoreSlim _takeover = new(1, 1);
    private readonly Timer _leaseTimer;
    private readonly Guid _epoch = Guid.NewGuid();
    private TaskCompletionSource _changed = NewSignal();
    private (string Device, TaskCompletionSource Done)? _departingPhone;
    private string? _owner;
    private long _sequence;
    private long _libraryRevision;
    private long _claim;
    private long? _desktopPreparing;
    private DateTimeOffset _phoneSeen;

    public DevicePlayback(IPlaybackService playback, WatchHistoryService history, LibraryStore library)
    {
        _playback = playback;
        _history = history;
        _library = library;
        playback.Changed += PlaybackChanged;
        library.Changed += LibraryChanged;
        _leaseTimer = new Timer(_ => ExpirePhone(), null, TimeSpan.FromSeconds(5), TimeSpan.FromSeconds(5));
    }

    public event EventHandler? ActivityChanged;
    public bool IsPhonePlaying { get { lock (_gate) return _owner is not null and not Desktop; } }

    public async Task<long> BeginDesktopAsync()
    {
        await _takeover.WaitAsync().ConfigureAwait(false);
        try
        {
            Task? checkpoint = null;
            long claim;
            lock (_gate)
            {
                if (_owner is { } phone && phone != Desktop)
                {
                    var done = NewSignal();
                    _departingPhone = (phone, done);
                    checkpoint = done.Task;
                }
                claim = ++_claim;
                _desktopPreparing = claim;
                SetOwner(Desktop);
            }
            if (checkpoint is not null)
                await Task.WhenAny(checkpoint, Task.Delay(TimeSpan.FromSeconds(2))).ConfigureAwait(false);
            return claim;
        }
        finally
        {
            lock (_gate) _departingPhone = null;
            _takeover.Release();
        }
    }

    public bool OwnsDesktop(long claim)
    {
        lock (_gate) return _claim == claim && _owner == Desktop;
    }

    public void FinishDesktop(long claim)
    {
        lock (_gate)
        {
            if (_desktopPreparing != claim) return;
            _desktopPreparing = null;
            if (_owner == Desktop && !Running(_playback.Current.State)) SetOwner(null);
        }
    }

    public async Task StartPhoneAsync(string device, bool onlyIfIdle, CancellationToken cancellationToken)
    {
        await _takeover.WaitAsync(cancellationToken).ConfigureAwait(false);
        try
        {
            lock (_gate)
            {
                if (onlyIfIdle && _owner is not null && _owner != device) return;
                ++_claim;
                _phoneSeen = DateTimeOffset.UtcNow;
                SetOwner(device);
            }
            if (Running(_playback.Current.State))
            {
                await _playback.StopAsync().ConfigureAwait(false);
                await _history.FlushAsync().ConfigureAwait(false);
            }
        }
        finally { _takeover.Release(); }
    }

    public void StopPhone(string device)
    {
        lock (_gate)
        {
            if (_departingPhone is { } leaving && leaving.Device == device) leaving.Done.TrySetResult();
            if (_owner == device) SetOwner(null);
        }
    }

    public void DisconnectPhones()
    {
        lock (_gate)
        {
            if (_owner is not null and not Desktop) SetOwner(null);
            _departingPhone?.Done.TrySetResult();
        }
    }

    private void ExpirePhone()
    {
        lock (_gate)
            if (_owner is not null and not Desktop && DateTimeOffset.UtcNow - _phoneSeen > TimeSpan.FromSeconds(35))
                SetOwner(null);
    }

    public async Task<DeviceSyncState> WaitAsync(string device, Guid epoch, long after, CancellationToken cancellationToken)
    {
        Task signal;
        lock (_gate)
        {
            if (_owner == device) _phoneSeen = DateTimeOffset.UtcNow;
            if (epoch != _epoch || after != _sequence) return Snapshot();
            signal = _changed.Task;
        }
        await Task.WhenAny(signal, Task.Delay(TimeSpan.FromSeconds(12), cancellationToken)).ConfigureAwait(false);
        cancellationToken.ThrowIfCancellationRequested();
        lock (_gate) return Snapshot();
    }

    public DeviceSyncState Current { get { lock (_gate) return Snapshot(); } }
    private DeviceSyncState Snapshot() => new(_epoch, _sequence, _libraryRevision, _owner);

    private void PlaybackChanged(object? sender, PlaybackChangedEventArgs args)
    {
        lock (_gate)
        {
            if (args.Snapshot.Revision != _playback.Current.Revision) return;
            if (_owner == Desktop && _desktopPreparing is null && !Running(args.Snapshot.State)) SetOwner(null);
            else if (_owner is null && args.Snapshot.State == PlaybackState.Playing) SetOwner(Desktop);
        }
    }

    private void LibraryChanged(object? sender, EventArgs args)
    {
        lock (_gate) { ++_libraryRevision; Notify(); }
    }

    private void SetOwner(string? owner)
    {
        if (_owner == owner) return;
        _owner = owner;
        Notify();
        ActivityChanged?.Invoke(this, EventArgs.Empty);
    }

    private void Notify()
    {
        ++_sequence;
        var old = _changed;
        _changed = NewSignal();
        old.TrySetResult();
    }

    private static bool Running(PlaybackState state) => state is PlaybackState.Playing or PlaybackState.Opening;
    private static TaskCompletionSource NewSignal() => new(TaskCreationOptions.RunContinuationsAsynchronously);

    public void Dispose()
    {
        _leaseTimer.Dispose();
        _playback.Changed -= PlaybackChanged;
        _library.Changed -= LibraryChanged;
    }
}
