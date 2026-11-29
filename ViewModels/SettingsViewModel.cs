using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using Microsoft.Extensions.Logging;
using MyCinema.Core.Interfaces;
using MyCinema.Core.Models;
using MyCinema.Core.Playback;
using MyCinema.Core.Scanning;
using Person_Movie_Player.Services;
using System.Globalization;

namespace Person_Movie_Player.ViewModels;

public sealed record ScanPreviewItem(string Label, IReadOnlyList<ScanPreviewItem> Children);
public sealed record AudioLanguageChoice(string Code, string Label);

public sealed partial class SettingsViewModel : PageViewModel
{
    private readonly IApplicationPaths _paths;
    private readonly ILibraryRepository _library;
    private readonly ILibraryScannerService _scanner;
    private readonly IUiDispatcher _dispatcher;
    private readonly ILogger<SettingsViewModel> _logger;
    private readonly ISettingsService? _settings;
    private readonly PlaybackPreferencesState? _playbackPreferences;
    private readonly SemaphoreSlim _settingsWrites = new(1, 1);

    public SettingsViewModel(IApplicationPaths paths, ILibraryRepository library, ILibraryScannerService scanner,
        IUiDispatcher dispatcher, ILogger<SettingsViewModel> logger, ISettingsService? settings = null,
        PlaybackPreferencesState? playbackPreferences = null, MobileStreamingViewModel? mobileStreaming = null)
        : base("Settings", "Your cinema, on your computer.")
    {
        _paths = paths;
        _library = library;
        _scanner = scanner;
        _dispatcher = dispatcher;
        _logger = logger;
        _settings = settings;
        _playbackPreferences = playbackPreferences;
        MobileStreaming = mobileStreaming;
        SaveAppearanceCommand = new AsyncRelayCommand(SaveAppearanceAsync, () => _settings is not null);
        SavePlaybackPreferencesCommand = new AsyncRelayCommand(SavePlaybackPreferencesAsync, () => _settings is not null);
        ScanCommand = new AsyncRelayCommand(ScanAsync);
        CancelScanCommand = new RelayCommand(() =>
        {
            ScanCommand.Cancel();
            ScanStatus = "Canceling scan…";
            CancelScanCommand!.NotifyCanExecuteChanged();
        }, () => IsScanning && !ScanCommand.IsCancellationRequested);
    }

    public string Version => typeof(SettingsViewModel).Assembly.GetName().Version?.ToString(3) ?? "Unknown";
    public string ApplicationDataDirectory => _paths.RootDirectory;
    public string LogsDirectory => _paths.LogsDirectory;
    public MobileStreamingViewModel? MobileStreaming { get; }
    public IAsyncRelayCommand ScanCommand { get; }
    public IRelayCommand CancelScanCommand { get; }
    public IAsyncRelayCommand SaveAppearanceCommand { get; }
    public IAsyncRelayCommand SavePlaybackPreferencesCommand { get; }
    [ObservableProperty] private bool _enableAnimations = true;
    [ObservableProperty] private string _appearanceMessage = "";
    [ObservableProperty] private int _primarySubtitleFontSize = PlaybackPreferences.DefaultPrimarySubtitleFontSize;
    [ObservableProperty] private int _secondarySubtitleFontSize = PlaybackPreferences.DefaultSecondarySubtitleFontSize;
    [ObservableProperty] private bool _preferOriginalAudio = true;
    [ObservableProperty] private string _fallbackAudioLanguage = "";
    [ObservableProperty] private bool _preferEnglishSubtitles = true;
    [ObservableProperty] private string _playbackPreferencesMessage = "";
    public IReadOnlyList<AudioLanguageChoice> AudioLanguages { get; } =
    [
        new("", "Video default"),
        .. CultureInfo.GetCultures(CultureTypes.NeutralCultures)
            .Select(culture => culture.TwoLetterISOLanguageName)
            .Where(code => code.Length is 2 or 3 && code.All(char.IsAsciiLetterLower) && code != "iv")
            .Distinct()
            .Select(code => new AudioLanguageChoice(code, CultureInfo.GetCultureInfo(code).EnglishName))
            .OrderBy(choice => choice.Label)
    ];
    public event EventHandler? LibraryChanged;

    [ObservableProperty] private string _libraryRoots = "Loading library folders…";
    [ObservableProperty] private string _scanStatus = "Ready to scan. Your media stays in its current folders.";
    [ObservableProperty] private string _scanPath = "";
    [ObservableProperty] private string _librarySummary = "No media scanned yet.";
    [ObservableProperty] private bool _isScanning;
    [ObservableProperty] private IReadOnlyList<ScanPreviewItem> _previewItems = [];
    [ObservableProperty, NotifyPropertyChangedFor(nameof(HasScanWarnings))]
    private IReadOnlyList<string> _scanWarnings = [];
    public bool HasScanWarnings => ScanWarnings.Count > 0;

    partial void OnIsScanningChanged(bool value) => CancelScanCommand.NotifyCanExecuteChanged();

    public async Task InitializeAsync(CancellationToken cancellationToken = default)
    {
        MobileStreaming?.FindNetworks();
        if (_settings is not null)
        {
            var settings = await _settings.LoadAsync(cancellationToken);
            EnableAnimations = settings.EnableAnimations;
            var playback = settings.Playback;
            PrimarySubtitleFontSize = playback.PrimarySubtitleFontSize;
            SecondarySubtitleFontSize = playback.SecondarySubtitleFontSize;
            PreferOriginalAudio = playback.PreferOriginalAudio;
            FallbackAudioLanguage = playback.FallbackAudioLanguage;
            PreferEnglishSubtitles = playback.PreferEnglishSubtitles;
            _playbackPreferences?.Apply(playback);
        }
        await _scanner.ConfigureDefaultRootAsync(cancellationToken);
        await RefreshAsync(cancellationToken);
    }

    private async Task SaveAppearanceAsync()
    {
        try
        {
            await SaveSettingsAsync(current => current with { EnableAnimations = EnableAnimations });
            AppearanceMessage = "Appearance saved.";
        }
        catch (Exception error)
        {
            _logger.LogError(error, "Could not save appearance settings");
            AppearanceMessage = "Could not save appearance. Check that the application data folder is writable, then try again.";
        }
    }

    private async Task SavePlaybackPreferencesAsync()
    {
        var playback = new PlaybackPreferences
        {
            PrimarySubtitleFontSize = PrimarySubtitleFontSize,
            SecondarySubtitleFontSize = SecondarySubtitleFontSize,
            PreferOriginalAudio = PreferOriginalAudio,
            FallbackAudioLanguage = FallbackAudioLanguage,
            PreferEnglishSubtitles = PreferEnglishSubtitles
        };
        try
        {
            await SaveSettingsAsync(current => current with { Playback = playback });
            _playbackPreferences?.Apply(playback);
            PlaybackPreferencesMessage = "Playback preferences saved.";
        }
        catch (Exception error)
        {
            _logger.LogError(error, "Could not save playback preferences");
            PlaybackPreferencesMessage = "Could not save playback preferences. Check that the application data folder is writable.";
        }
    }

    private async Task SaveSettingsAsync(Func<ApplicationSettings, ApplicationSettings> update)
    {
        await _settingsWrites.WaitAsync();
        try
        {
            var current = await _settings!.LoadAsync();
            await _settings.SaveAsync(update(current));
        }
        finally { _settingsWrites.Release(); }
    }

    private async Task ScanAsync(CancellationToken cancellationToken)
    {
        IsScanning = true;
        ScanWarnings = [];
        ScanStatus = "Starting library scan…";
        var progress = new UiScanProgress(value => _dispatcher.Post(() =>
        {
            if (!IsScanning || cancellationToken.IsCancellationRequested) return;
            ScanStatus = $"{value.Stage} · {value.Files} videos · {value.Directories} folders";
            ScanPath = value.Path;
        }));
        try
        {
            var result = await _scanner.ScanAsync(progress, cancellationToken);
            ScanWarnings = result.Warnings.Select(w => $"{w.Path}: {w.Message}").ToArray();
            ScanStatus = result.CompletedRoots == 0 && result.Warnings.Count == 0
                ? "No enabled library folders to scan."
                : $"Scan complete · {result.Files} videos · {result.Warnings.Count} warnings";
        }
        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
        {
            ScanStatus = "Scan canceled. Completed folders were saved; the unfinished folder was left unchanged.";
        }
        catch (Exception error)
        {
            _logger.LogError(error, "Library scan failed");
            ScanStatus = "Scan failed. " + error.Message;
        }
        finally
        {
            IsScanning = false;
            ScanPath = "";
            try
            {
                await RefreshAsync();
                LibraryChanged?.Invoke(this, EventArgs.Empty);
            }
            catch (Exception error)
            {
                _logger.LogError(error, "Could not reload scan summary");
                ScanStatus += " Could not reload the library summary.";
            }
        }
    }

    private async Task RefreshAsync(CancellationToken cancellationToken = default)
    {
        var roots = await _library.GetRootsAsync(cancellationToken);
        LibraryRoots = string.Join(Environment.NewLine, roots.Select(root =>
            $"{root.Path}{(root.IsEnabled ? "" : " (disabled)")}\n" +
            (root.LastScanUtc is { } utc ? $"Last successful scan: {utc.ToLocalTime():g}" : "Not scanned yet")));
        var items = await _library.GetItemsAsync(cancellationToken: cancellationToken);
        var files = await _library.GetAllFilesAsync(cancellationToken);
        var byId = items.ToDictionary(i => i.Id);
        var visible = new HashSet<long>();
        foreach (var file in files.Where(f => f.IsAvailable))
        {
            long? id = file.LibraryItemId;
            while (id.HasValue && visible.Add(id.Value) && byId.TryGetValue(id.Value, out var item)) id = item.ParentId;
        }
        var active = items.Where(i => visible.Contains(i.Id)).ToArray();
        int Count(LibraryItemType type) => active.Count(i => i.ItemType == type);
        LibrarySummary = $"{files.Count(f => f.IsAvailable)} videos · {Count(LibraryItemType.Movie)} movies · " +
            $"{Count(LibraryItemType.Show)} shows · {Count(LibraryItemType.Franchise)} franchise candidates · " +
            $"{Count(LibraryItemType.Uncategorized)} uncategorized";
        var children = active.ToLookup(i => i.ParentId ?? 0);
        ScanPreviewItem Build(LibraryItem item) => new(
            $"{item.Title}{(item.ReleaseYear.HasValue ? $" ({item.ReleaseYear})" : "")} · " +
                (item.ItemType == LibraryItemType.Franchise ? "Franchise candidate" : item.ItemType.ToString()),
            children[item.Id].OrderBy(i => i.SeasonNumber).ThenBy(i => i.EpisodeNumber)
                .ThenBy(i => i.ReleaseYear).ThenBy(i => i.SortTitle).Select(Build).ToArray());
        PreviewItems = active.Where(i => i.ParentId is null || !visible.Contains(i.ParentId.Value))
            .OrderBy(i => i.Title).Select(Build).ToArray();
    }

    public async Task CancelAndWaitAsync()
    {
        ScanCommand.Cancel();
        if (MobileStreaming is not null) await MobileStreaming.ShutDownAsync();
        if (ScanCommand.ExecutionTask is { } task) await task;
        if (SaveAppearanceCommand.ExecutionTask is { } save) await save;
        if (SavePlaybackPreferencesCommand.ExecutionTask is { } savePlayback) await savePlayback;
    }

    private sealed class UiScanProgress(Action<ScanProgress> report) : IProgress<ScanProgress>
    {
        public void Report(ScanProgress value) => report(value);
    }
}
