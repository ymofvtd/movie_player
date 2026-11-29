using System.IO;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Windows.Media.Imaging;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Hosting.Server;
using Microsoft.AspNetCore.Hosting.Server.Features;
using Microsoft.AspNetCore.Http;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;
using MyCinema.Core.Models;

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

public sealed class LanStreamingService(LibraryStore library) : IDisposable
{
    public const int DefaultPort = 8765;
    private readonly SemaphoreSlim _lifecycle = new(1, 1);
    private readonly PosterImageCache _posters = new();
    private WebApplication? _app;
    private LanSession? _session;

    public async Task<LanSession> StartAsync(LanNetwork network, int port = DefaultPort)
    {
        await _lifecycle.WaitAsync().ConfigureAwait(false);
        try
        {
            if (_session is not null) return _session;

            var code = RandomNumberGenerator.GetString("0123456789ABCDEFGHJKMNPQRSTVWXYZ", 16);
            var builder = WebApplication.CreateSlimBuilder(new WebApplicationOptions { Args = [] });
            builder.Configuration.Sources.Clear();
            // Access codes are part of the playback URLs. Keep request URLs out of logs.
            builder.Logging.ClearProviders();
            builder.WebHost.ConfigureKestrel(options =>
            {
                options.AddServerHeader = false;
                options.Listen(network.Address, port);
            });
            var app = builder.Build();
            app.Use((context, next) =>
            {
                context.Response.Headers.CacheControl = "private, no-store";
                context.Response.Headers.XContentTypeOptions = "nosniff";
                if (!network.Allows(context.Connection.RemoteIpAddress) ||
                    !string.Equals(context.Request.Host.Host, network.Address.ToString(), StringComparison.Ordinal))
                {
                    context.Response.StatusCode = StatusCodes.Status403Forbidden;
                    return Task.CompletedTask;
                }
                return next(context);
            });
            app.MapGet("/v1/{key}/library", (string key) =>
                IsAuthorized(key, code) ? Results.Ok(new { version = 1, videos = BuildLibrary(library.Catalog) }) : Results.Unauthorized());
            app.MapMethods("/v1/{key}/video/{id:long}", [HttpMethods.Get, HttpMethods.Head], (string key, long id) =>
                IsAuthorized(key, code) ? OpenVideo(library.Catalog.FindAvailableFile(id)) : Results.Unauthorized());
            app.MapGet("/v1/{key}/poster/{id:long}", (string key, long id) =>
                IsAuthorized(key, code) ? OpenPoster(library.Catalog, id) : Results.Unauthorized());

            try
            {
                await app.StartAsync().ConfigureAwait(false);
                var address = app.Services.GetRequiredService<IServer>().Features.Get<IServerAddressesFeature>()!.Addresses.Single();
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

    private static LanVideo[] BuildLibrary(LibraryCatalog catalog) => catalog.Items.Values
        .OrderBy(item => catalog.Context(item), StringComparer.OrdinalIgnoreCase)
        .ThenBy(item => item.SeasonNumber).ThenBy(item => item.EpisodeNumber)
        .ThenBy(item => item.SortTitle, StringComparer.OrdinalIgnoreCase)
        .SelectMany(item => catalog.DirectFiles(item.Id).Where(file => file.IsAvailable).Select(file => new LanVideo(
            file.Id, item.Title, item.ItemType.ToString(), catalog.Context(item), item.ReleaseYear,
            item.SeasonNumber, item.EpisodeNumber, item.EpisodeEndNumber, file.Edition,
            GetPosterPath(catalog, item) is not null ? item.Id : null)))
        .ToArray();

    private sealed record LanVideo(long Id, string Title, string Type, string Context, int? Year, int? Season,
        int? Episode, int? EpisodeEnd, string? Edition, long? PosterId);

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
