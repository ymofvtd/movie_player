using System.IO;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization;
using System.Windows.Media.Imaging;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Hosting.Server;
using Microsoft.AspNetCore.Hosting.Server.Features;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Http.Features;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;
using MyCinema.Core.Interfaces;
using MyCinema.Core.Models;
using MyCinema.Core.Playback;
using MyCinema.Infrastructure.Services;

namespace Person_Movie_Player.Services;

public sealed record LanNetwork(string Name, IPAddress Address, IPAddress Mask)
{
    public string Label => $"{Name} · {Address}";

    public static IReadOnlyList<LanNetwork> Find() => NetworkInterface.GetAllNetworkInterfaces()
        .Where(adapter => adapter.OperationalStatus == OperationalStatus.Up)
        .Select(adapter => (adapter.Name, Properties: adapter.GetIPProperties()))
        .OrderByDescending(adapter => adapter.Properties.GatewayAddresses.Any(gateway => IsPrivate(gateway.Address)))
        .ThenBy(adapter => adapter.Name, StringComparer.OrdinalIgnoreCase)
        .SelectMany(adapter => adapter.Properties.UnicastAddresses.Where(entry => IsPrivate(entry.Address))
            .Select(entry => new LanNetwork(adapter.Name, entry.Address, entry.IPv4Mask)))
        .ToArray();

    private static bool IsPrivate(IPAddress address)
    {
        if (address.AddressFamily != AddressFamily.InterNetwork) return false;
        var bytes = address.GetAddressBytes();
        return bytes[0] == 10 || bytes[0] == 172 && bytes[1] is >= 16 and <= 31 ||
            bytes[0] == 192 && bytes[1] == 168;
    }

    internal bool Allows(IPAddress? remote)
    {
        if (remote?.AddressFamily != AddressFamily.InterNetwork) return false;
        if (IPAddress.IsLoopback(Address)) return IPAddress.IsLoopback(remote);
        if (!IsPrivate(remote)) return false;
        var local = Address.GetAddressBytes();
        var peer = remote.GetAddressBytes();
        var mask = Mask.GetAddressBytes();
        for (var index = 0; index < local.Length; index++)
            if (((local[index] ^ peer[index]) & mask[index]) != 0) return false;
        return true;
    }
}

public sealed record LanSession(string Address, string Code);

public sealed class LanStreamingService(LibraryStore library, IProgressRepository progress, WatchHistoryService history,
    DevicePlayback? devices = null, ISettingsRepository? settings = null) : IDisposable
{
    public const int DefaultPort = 8765;
    private readonly SemaphoreSlim _lifecycle = new(1, 1);
    private readonly PosterImageCache _posters = new();
    private WebApplication? _app;
    private LanSession? _session;
    private LanDiscovery? _discovery;
    private const string PairingKey = "android-pairing-key";
    private const string LibraryIdentity = "android-library-id";

    public Task<LanSession> StartAsync(LanNetwork network, int port = DefaultPort) => StartAsync(network, port, automatic: false);
    public Task<LanSession> StartAutomaticAsync() => StartAsync(null, DefaultPort, automatic: true);

    private async Task<LanSession> StartAsync(LanNetwork? network, int port, bool automatic)
    {
        await _lifecycle.WaitAsync().ConfigureAwait(false);
        try
        {
            if (_session is not null) return _session;

            var code = automatic ? await GetOrCreateAsync(PairingKey, NewCode).ConfigureAwait(false) : NewCode();
            var libraryId = automatic
                ? await GetOrCreateAsync(LibraryIdentity, () => Guid.NewGuid().ToString("D")).ConfigureAwait(false)
                : Guid.NewGuid().ToString("D");
            var builder = WebApplication.CreateSlimBuilder(new WebApplicationOptions { Args = [] });
            builder.Configuration.Sources.Clear();
            // Access codes are part of the playback URLs. Keep request URLs out of logs.
            builder.Logging.ClearProviders();
            builder.WebHost.ConfigureKestrel(options =>
            {
                options.AddServerHeader = false;
                options.Listen(network?.Address ?? IPAddress.Any, port);
            });
            var app = builder.Build();
            app.Use((context, next) =>
            {
                context.Response.Headers.CacheControl = "private, no-store";
                context.Response.Headers.XContentTypeOptions = "nosniff";
                var local = context.Connection.LocalIpAddress;
                var allowedNetwork = network ?? LanNetwork.Find().FirstOrDefault(candidate => candidate.Address.Equals(local));
                if (allowedNetwork is null || !allowedNetwork.Allows(context.Connection.RemoteIpAddress) ||
                    !string.Equals(context.Request.Host.Host, allowedNetwork.Address.ToString(), StringComparison.Ordinal))
                {
                    context.Response.StatusCode = StatusCodes.Status403Forbidden;
                    return Task.CompletedTask;
                }
                return next(context);
            });
            app.MapGet("/v1/{key}/library", async (string key, CancellationToken cancellationToken) =>
            {
                if (!IsAuthorized(key, code)) return Results.Unauthorized();
                var catalog = library.Catalog;
                var saved = await progress.GetAllAsync(cancellationToken);
                return Results.Ok(new
                {
                    version = 1, progressSync = true, deviceSync = devices is not null, libraryId,
                    videos = BuildLibrary(catalog, saved)
                });
            });
            app.MapMethods("/v1/{key}/video/{id:long}", [HttpMethods.Get, HttpMethods.Head], (string key, long id) =>
                IsAuthorized(key, code) ? OpenVideo(library.Catalog.FindAvailableFile(id)) : Results.Unauthorized());
            app.MapGet("/v1/{key}/poster/{id:long}", (string key, long id) =>
                IsAuthorized(key, code) ? OpenPoster(library.Catalog, id) : Results.Unauthorized());
            app.MapGet("/v1/{key}/progress/{id:long}", async (string key, long id) =>
            {
                if (!IsAuthorized(key, code)) return Results.Unauthorized();
                if (library.Catalog.FindAvailableFile(id) is not { } file) return Results.NotFound();
                return Results.Ok(Describe(await history.ReadSharedProgressAsync(file)));
            });
            app.MapPut("/v1/{key}/progress/{id:long}", (string key, long id, HttpContext context) =>
                IsAuthorized(key, code) ? UpdateProgressAsync(id, context) : Task.FromResult(Results.Unauthorized()));
            app.MapGet("/v1/{key}/online", (string key) => IsAuthorized(key, code)
                ? Results.Ok(new { libraryId, deviceSync = devices is not null }) : Results.Unauthorized());
            app.MapGet("/v1/{key}/events/{device:guid}", async (string key, Guid device, Guid? epoch, long? after,
                CancellationToken cancellationToken) =>
            {
                if (!IsAuthorized(key, code)) return Results.Unauthorized();
                if (devices is null) return Results.NotFound();
                return Results.Ok(await devices.WaitAsync(device.ToString("D"), epoch ?? Guid.Empty, after ?? -1, cancellationToken));
            });
            app.MapPut("/v1/{key}/activity/{device:guid}/{action}", async (string key, Guid device, string action,
                CancellationToken cancellationToken) =>
            {
                if (!IsAuthorized(key, code)) return Results.Unauthorized();
                if (devices is null) return Results.NotFound();
                if (action == "stop") devices.StopPhone(device.ToString("D"));
                else if (action is "play" or "rejoin")
                    await devices.StartPhoneAsync(device.ToString("D"), action == "rejoin", cancellationToken);
                else return Results.BadRequest();
                return Results.Ok(devices.Current);
            });
            app.MapPut("/v1/{key}/checkpoint/{id:long}", (string key, long id, HttpContext context) =>
                IsAuthorized(key, code) ? UpdateCheckpointAsync(id, context) : Task.FromResult(Results.Unauthorized()));

            try
            {
                await app.StartAsync().ConfigureAwait(false);
                var address = app.Services.GetRequiredService<IServer>().Features.Get<IServerAddressesFeature>()!.Addresses.Single();
                if (automatic)
                {
                    _discovery = LanDiscovery.TryStart(code, port);
                    address = LanNetwork.Find().FirstOrDefault() is { } preferred ? $"http://{preferred.Address}:{port}" : "";
                }
                _app = app;
                return _session = new LanSession(address, code);
            }
            catch
            {
                await app.DisposeAsync().ConfigureAwait(false);
                throw;
            }
        }
        finally { _lifecycle.Release(); }
    }

    public async Task StopAsync()
    {
        await _lifecycle.WaitAsync().ConfigureAwait(false);
        try
        {
            if (_app is not { } app) return;
            _app = null;
            _session = null;
            devices?.DisconnectPhones();
            if (_discovery is { } discovery)
            {
                _discovery = null;
                await discovery.DisposeAsync().ConfigureAwait(false);
            }
            using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(1));
            try { await app.StopAsync(timeout.Token).ConfigureAwait(false); }
            catch (OperationCanceledException) when (timeout.IsCancellationRequested) { }
            finally { await app.DisposeAsync().ConfigureAwait(false); }
        }
        finally { _lifecycle.Release(); }
    }

    public void Dispose()
    {
        StopAsync().GetAwaiter().GetResult();
        _lifecycle.Dispose();
    }

    private static bool IsAuthorized(string requested, string code) => requested.Length == code.Length &&
        CryptographicOperations.FixedTimeEquals(Encoding.UTF8.GetBytes(requested), Encoding.ASCII.GetBytes(code));

    private static string NewCode() => RandomNumberGenerator.GetString("0123456789ABCDEFGHJKMNPQRSTVWXYZ", 16);

    private async Task<string> GetOrCreateAsync(string key, Func<string> create)
    {
        if (settings is null) return create();
        if (await settings.GetAsync(key).ConfigureAwait(false) is { Length: > 0 } stored) return stored;
        var value = create();
        await settings.SetAsync(key, value).ConfigureAwait(false);
        return value;
    }

    public async Task ResetPairingAsync()
    {
        await StopAsync().ConfigureAwait(false);
        if (settings is not null) await settings.SetAsync(PairingKey, NewCode()).ConfigureAwait(false);
    }

    private async Task<IResult> UpdateProgressAsync(long id, HttpContext context)
    {
        if (library.Catalog.FindAvailableFile(id) is null) return Results.NotFound();
        if (!context.Request.HasJsonContentType()) return Results.StatusCode(StatusCodes.Status415UnsupportedMediaType);
        if (context.Features.Get<IHttpMaxRequestBodySizeFeature>() is { IsReadOnly: false } limit)
            limit.MaxRequestBodySize = 1024;
        LanProgressUpdate? update;
        try { update = await context.Request.ReadFromJsonAsync<LanProgressUpdate>(context.RequestAborted); }
        catch (JsonException) { return Results.BadRequest(); }
        if (update is null || update.Revision < 0 || update.PositionMs < 0 ||
            update.DurationMs <= 0 || update.PositionMs > update.DurationMs) return Results.BadRequest();

        var (accepted, state) = await history.SaveSharedProgressAsync(id, update.Revision, update.PositionMs,
            update.DurationMs, update.IsCompleted);
        return accepted ? Results.Ok(Describe(state)) : Results.Conflict(Describe(state));
    }

    private async Task<IResult> UpdateCheckpointAsync(long id, HttpContext context)
    {
        if (library.Catalog.FindAvailableFile(id) is not { } file) return Results.NotFound();
        if (!context.Request.HasJsonContentType()) return Results.StatusCode(StatusCodes.Status415UnsupportedMediaType);
        if (context.Features.Get<IHttpMaxRequestBodySizeFeature>() is { IsReadOnly: false } limit) limit.MaxRequestBodySize = 1024;
        LanCheckpoint? update;
        try { update = await context.Request.ReadFromJsonAsync<LanCheckpoint>(context.RequestAborted); }
        catch (JsonException) { return Results.BadRequest(); }
        if (update is null || update.PositionMs < 0 || update.DurationMs < 0 ||
            update.PlayedAtMs is < 1 or > 253402300799999) return Results.BadRequest();

        var duration = update.DurationMs > 0 ? update.DurationMs : file.DurationMs;
        if (duration <= 0)
            duration = (await progress.GetAsync(id, context.RequestAborted))?.DurationMs ?? 0;
        if (duration <= 0 || update.PositionMs > duration) return Results.BadRequest();
        var state = await history.SavePhoneCheckpointAsync(id, update.IsCompleted ? duration : update.PositionMs,
            duration, update.IsCompleted, DateTimeOffset.FromUnixTimeMilliseconds(update.PlayedAtMs));
        return Results.Ok(Describe(state));
    }

    private static LanProgress Describe(SharedWatchProgress state) => new(state.Revision, state.Progress is not null,
        state.Progress?.PositionMs ?? 0, state.Progress?.DurationMs ?? 0, state.Progress?.IsCompleted == true,
        ResumePosition(state.Progress));

    private static long ResumePosition(PlaybackProgress? progress) => ResumePolicy.CanResume(progress) ? progress!.PositionMs : 0;

    private static LanVideo[] BuildLibrary(LibraryCatalog catalog, IReadOnlyDictionary<long, PlaybackProgress> progress)
    {
        var franchiseOrder = catalog.Items.Values.Where(item => item.ItemType == LibraryItemType.Franchise)
            .SelectMany(item => catalog.WatchOrder(item.Id).Select((member, index) => (member.Id, Index: index + 1)))
            .ToDictionary(entry => entry.Id, entry => entry.Index);
        var videos = new List<LanVideo>();
        var items = catalog.Items.Values.Select(item => (Item: item, Context: catalog.Context(item)))
            .OrderBy(entry => entry.Context, StringComparer.OrdinalIgnoreCase)
            .ThenBy(entry => entry.Item.SeasonNumber).ThenBy(entry => entry.Item.EpisodeNumber)
            .ThenBy(entry => entry.Item.SortTitle, StringComparer.OrdinalIgnoreCase);
        foreach (var (item, context) in items)
        {
            var files = catalog.DirectFiles(item.Id).Where(file => file.IsAvailable).ToArray();
            if (files.Length == 0) continue;
            var show = item.ItemType == LibraryItemType.Episode && item.ParentId is { } seasonId &&
                catalog.Items.GetValueOrDefault(seasonId)?.ParentId is { } showId
                ? GroupFor(showId) : null;
            var franchise = GroupFor(catalog.FranchiseOf(item.Id));
            var posterId = GetPosterPath(catalog, item) is not null ? item.Id : (long?)null;
            foreach (var file in files)
            {
                var saved = progress.GetValueOrDefault(file.Id);
                videos.Add(new LanVideo(file.Id, item.Title, item.ItemType.ToString(), context, item.ReleaseYear,
                    item.SeasonNumber, item.EpisodeNumber, item.EpisodeEndNumber, file.Edition, posterId,
                    ResumePosition(saved), saved?.IsCompleted == true, saved?.LastPlayedUtc.ToUnixTimeMilliseconds(),
                    saved?.UpdatedUtc.ToUnixTimeMilliseconds(), saved?.DurationMs > 0 ? saved.DurationMs : file.DurationMs,
                    item.CreatedUtc.ToUnixTimeMilliseconds(), show, franchise, franchiseOrder.GetValueOrDefault(item.Id)));
            }
        }
        return videos.ToArray();

        LanGroup? GroupFor(long? id) => id is { } value && catalog.Items.TryGetValue(value, out var item)
            ? new LanGroup(item.Id, item.Title) : null;
    }

    private sealed record LanVideo(long Id, string Title, string Type, string Context, int? Year, int? Season,
        int? Episode, int? EpisodeEnd, string? Edition, long? PosterId, long ResumePositionMs, bool IsCompleted,
        long? LastPlayedAtMs, long? UpdatedAtMs, long DurationMs, long CreatedAtMs, LanGroup? Show, LanGroup? Franchise, int FranchiseOrder);

    private sealed record LanGroup(long Id, string Title);

    private sealed record LanProgress(long Revision, bool HasProgress, long PositionMs, long DurationMs, bool IsCompleted,
        long ResumePositionMs);

    private sealed record LanProgressUpdate([property: JsonRequired] long Revision, [property: JsonRequired] long PositionMs,
        [property: JsonRequired] long DurationMs, [property: JsonRequired] bool IsCompleted);
    private sealed record LanCheckpoint([property: JsonRequired] long PositionMs, [property: JsonRequired] long DurationMs,
        [property: JsonRequired] bool IsCompleted, [property: JsonRequired] long PlayedAtMs);

    private static string? GetPosterPath(LibraryCatalog catalog, LibraryItem item)
    {
        var seen = new HashSet<long>();
        while (seen.Add(item.Id))
        {
            if (item.PosterPath is { } path && Path.IsPathFullyQualified(path)) return path;
            if (item.IsPosterOverride || item.ParentId is not { } parent || !catalog.Items.TryGetValue(parent, out item!)) break;
        }
        return null;
    }

    private IResult OpenPoster(LibraryCatalog catalog, long id)
    {
        if (!catalog.Items.TryGetValue(id, out var item) || !catalog.IsAvailable(id) ||
            GetPosterPath(catalog, item) is not { } path || _posters.Load(path) is not { } image)
            return Results.NotFound();
        var encoder = new JpegBitmapEncoder { QualityLevel = 82 };
        encoder.Frames.Add(BitmapFrame.Create(image));
        using var output = new MemoryStream();
        encoder.Save(output);
        return Results.Bytes(output.ToArray(), "image/jpeg");
    }

    private static IResult OpenVideo(MediaFile? file)
    {
        if (file is null || !Path.IsPathFullyQualified(file.FilePath)) return Results.NotFound();
        var contentType = Path.GetExtension(file.FilePath).ToLowerInvariant() switch
        {
            ".mp4" or ".m4v" => "video/mp4",
            ".mkv" => "video/x-matroska",
            ".webm" => "video/webm",
            ".mov" => "video/quicktime",
            ".avi" => "video/x-msvideo",
            ".wmv" => "video/x-ms-wmv",
            ".mpg" or ".mpeg" => "video/mpeg",
            ".ts" or ".m2ts" => "video/mp2t",
            _ => "application/octet-stream"
        };
        try
        {
            var stream = new FileStream(file.FilePath, FileMode.Open, FileAccess.Read, FileShare.Read,
                bufferSize: 64 * 1024, FileOptions.Asynchronous | FileOptions.SequentialScan);
            return Results.File(stream, contentType, enableRangeProcessing: true);
        }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException)
        { return Results.NotFound(); }
    }
}
