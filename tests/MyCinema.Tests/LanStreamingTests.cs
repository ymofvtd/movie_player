using System.IO;
using System.Net;
using System.Net.Http;
using System.Net.Http.Headers;
using System.Net.Http.Json;
using System.Text.Json;
using Microsoft.Extensions.DependencyInjection;
using MyCinema.Core.Interfaces;
using MyCinema.Core.Models;
using MyCinema.Infrastructure.Services;
using Person_Movie_Player.Services;
using Xunit;

namespace MyCinema.Tests;

public sealed class LanStreamingTests
{
    [Fact]
    public async Task PhoneCheckpointUpdatesResumeAndDesktopTakeoverNotifiesThePhone()
    {
        var directory = Path.Combine(Path.GetTempPath(), "MyCinema.LanTests", Guid.NewGuid().ToString("N"));
        try
        {
            using var services = new ServiceCollection().AddMyCinema()
                .AddSingleton<IApplicationPaths>(new ApplicationPaths(directory)).BuildServiceProvider();
            var repository = services.GetRequiredService<ILibraryRepository>();
            var item = await repository.SaveItemAsync(new LibraryItem { Title = "Feature", ItemType = LibraryItemType.Movie });
            var file = await repository.SaveFileAsync(new MediaFile
            {
                LibraryItemId = item.Id, FilePath = Path.Combine(directory, "feature.mkv"), DurationMs = 7_200_000
            });
            await services.GetRequiredService<LibraryStore>().RefreshAsync();
            var host = services.GetRequiredService<LanStreamingService>();
            var session = await host.StartAsync(new LanNetwork("Loopback", IPAddress.Loopback, IPAddress.Parse("255.0.0.0")), 0);
            using var http = new HttpClient(new HttpClientHandler { UseProxy = false });
            var api = $"{session.Address}/v1/{session.Code}";
            var phone = Guid.NewGuid();
            using var play = await http.PutAsync($"{api}/activity/{phone}/play", null);
            play.EnsureSuccessStatusCode();
            var playing = (await play.Content.ReadFromJsonAsync<DeviceSyncState>())!;
            Assert.Equal(phone.ToString(), playing.Owner);

            var desktop = services.GetRequiredService<DevicePlayback>();
            var watch = http.GetFromJsonAsync<DeviceSyncState>($"{api}/events/{phone}?epoch={playing.Epoch}&after={playing.Sequence}");
            var desktopClaim = desktop.BeginDesktopAsync();
            var takenOver = await watch.WaitAsync(TimeSpan.FromSeconds(3));
            Assert.Equal("pc", takenOver!.Owner);
            var playedAt = DateTimeOffset.UtcNow.AddSeconds(-1).ToUnixTimeMilliseconds();
            using var checkpoint = await http.PutAsJsonAsync($"{api}/checkpoint/{file.Id}",
                new { positionMs = 60_000, durationMs = file.DurationMs, isCompleted = false, playedAtMs = playedAt });
            checkpoint.EnsureSuccessStatusCode();
            using var stopped = await http.PutAsync($"{api}/activity/{phone}/stop", null);
            stopped.EnsureSuccessStatusCode();
            Assert.True(desktop.OwnsDesktop(await desktopClaim));

            using var outdated = await http.PutAsJsonAsync($"{api}/checkpoint/{file.Id}",
                new { positionMs = 12_000, durationMs = file.DurationMs, isCompleted = false, playedAtMs = playedAt - 1_000 });
            outdated.EnsureSuccessStatusCode();
            using var progress = JsonDocument.Parse(await http.GetStringAsync($"{api}/progress/{file.Id}"));
            Assert.Equal(60_000, progress.RootElement.GetProperty("resumePositionMs").GetInt64());
        }
        finally { if (Directory.Exists(directory)) Directory.Delete(directory, recursive: true); }
    }

    [Fact]
    public async Task SharesBrowsingGroupsWatchOrderAndFreshResumeMetadata()
    {
        var directory = Path.Combine(Path.GetTempPath(), "MyCinema.LanTests", Guid.NewGuid().ToString("N"));
        try
        {
            using var services = new ServiceCollection().AddMyCinema()
                .AddSingleton<IApplicationPaths>(new ApplicationPaths(directory)).BuildServiceProvider();
            var repository = services.GetRequiredService<ILibraryRepository>();
            var franchise = await repository.SaveItemAsync(new LibraryItem { Title = "Collection", ItemType = LibraryItemType.Franchise });
            var show = await repository.SaveItemAsync(new LibraryItem { Title = "Show", ItemType = LibraryItemType.Show, ParentId = franchise.Id });
            var season = await repository.SaveItemAsync(new LibraryItem
            {
                Title = "Season 1", ItemType = LibraryItemType.Season, ParentId = show.Id, SeasonNumber = 1
            });
            var episode = await repository.SaveItemAsync(new LibraryItem
            {
                Title = "Episode", ItemType = LibraryItemType.Episode, ParentId = season.Id, SeasonNumber = 1, EpisodeNumber = 1
            });
            var created = new DateTimeOffset(2026, 1, 1, 0, 0, 0, TimeSpan.Zero);
            var movie = await repository.SaveItemAsync(new LibraryItem
            {
                Title = "A movie", ItemType = LibraryItemType.Movie, ParentId = franchise.Id, CreatedUtc = created
            });
            await services.GetRequiredService<ILibraryOrganizationService>().SetMoviePlacementAsync(movie.Id, episode.Id);
            var episodeFile = await repository.SaveFileAsync(new MediaFile { LibraryItemId = episode.Id, FilePath = Path.Combine(directory, "episode.mkv") });
            var movieFile = await repository.SaveFileAsync(new MediaFile { LibraryItemId = movie.Id, FilePath = Path.Combine(directory, "movie.mp4") });
            await services.GetRequiredService<LibraryStore>().RefreshAsync();

            // Save after refreshing the catalog so the library endpoint must use the latest history.
            var progress = services.GetRequiredService<IProgressRepository>();
            var lastPlayed = created.AddDays(2);
            await progress.SaveAsync(new PlaybackProgress
            {
                MediaFileId = episodeFile.Id, PositionMs = 5_000, DurationMs = 100_000, LastPlayedUtc = lastPlayed
            });
            await progress.SaveAsync(new PlaybackProgress { MediaFileId = movieFile.Id, PositionMs = 4_999, DurationMs = 100_000 });

            var server = services.GetRequiredService<LanStreamingService>();
            var network = new LanNetwork("Loopback", IPAddress.Loopback, IPAddress.Parse("255.0.0.0"));
            var session = await server.StartAsync(network, port: 0);
            using var http = new HttpClient(new HttpClientHandler { UseProxy = false });
            using var catalog = JsonDocument.Parse(await http.GetStringAsync($"{session.Address}/v1/{session.Code}/library"));
            var entries = catalog.RootElement.GetProperty("videos").EnumerateArray().ToDictionary(entry => entry.GetProperty("id").GetInt64());
            var episodeEntry = entries[episodeFile.Id];
            var movieEntry = entries[movieFile.Id];
            Assert.Equal(1, catalog.RootElement.GetProperty("version").GetInt32());
            Assert.Equal(show.Id, episodeEntry.GetProperty("show").GetProperty("id").GetInt64());
            Assert.Equal("Show", episodeEntry.GetProperty("show").GetProperty("title").GetString());
            Assert.Equal(franchise.Id, episodeEntry.GetProperty("franchise").GetProperty("id").GetInt64());
            Assert.Equal(franchise.Id, movieEntry.GetProperty("franchise").GetProperty("id").GetInt64());
            Assert.Equal(1, episodeEntry.GetProperty("franchiseOrder").GetInt32());
            Assert.Equal(2, movieEntry.GetProperty("franchiseOrder").GetInt32());
            Assert.Equal(5_000, episodeEntry.GetProperty("resumePositionMs").GetInt64());
            Assert.Equal(lastPlayed.ToUnixTimeMilliseconds(), episodeEntry.GetProperty("lastPlayedAtMs").GetInt64());
            Assert.Equal(0, movieEntry.GetProperty("resumePositionMs").GetInt64());
            Assert.Equal(created.ToUnixTimeMilliseconds(), movieEntry.GetProperty("createdAtMs").GetInt64());
        }
        finally { if (Directory.Exists(directory)) Directory.Delete(directory, recursive: true); }
    }

    [Fact]
    public async Task SharesOnlyAvailableLibraryFilesWithTheCurrentCodeAndSupportsSeeking()
    {
        var directory = Path.Combine(Path.GetTempPath(), "MyCinema.LanTests", Guid.NewGuid().ToString("N"));
        try
        {
            using var services = new ServiceCollection().AddMyCinema()
                .AddSingleton<IApplicationPaths>(new ApplicationPaths(directory)).BuildServiceProvider();
            var repository = services.GetRequiredService<ILibraryRepository>();
            var title = await repository.SaveItemAsync(new LibraryItem { Title = "Streaming fixture", ItemType = LibraryItemType.Movie });
            var fixture = Path.Combine(AppContext.BaseDirectory, "Fixtures", "sample.mp4");
            var file = await repository.SaveFileAsync(new MediaFile { LibraryItemId = title.Id, FilePath = fixture });
            var offline = await repository.SaveFileAsync(new MediaFile
            {
                LibraryItemId = title.Id, FilePath = Path.Combine(directory, "offline.mkv"), IsAvailable = false
            });
            await services.GetRequiredService<LibraryStore>().RefreshAsync();

            var server = services.GetRequiredService<LanStreamingService>();
            var network = new LanNetwork("Loopback", IPAddress.Loopback, IPAddress.Parse("255.0.0.0"));
            var session = await server.StartAsync(network, port: 0);
            using var http = new HttpClient(new HttpClientHandler { UseProxy = false });
            var url = $"{session.Address}/v1/{session.Code}";
            var video = $"{url}/video/{file.Id}";
            using var unauthenticated = await http.GetAsync($"{session.Address}/v1/INVALID/library");
            Assert.Equal(HttpStatusCode.Unauthorized, unauthenticated.StatusCode);
            using (var request = new HttpRequestMessage(HttpMethod.Get, $"{url}/library"))
            {
                request.Headers.Host = "example.com";
                using var wrongHost = await http.SendAsync(request);
                Assert.Equal(HttpStatusCode.Forbidden, wrongHost.StatusCode);
            }

            var json = await http.GetStringAsync($"{url}/library");
            using var catalog = JsonDocument.Parse(json);
            var entry = Assert.Single(catalog.RootElement.GetProperty("videos").EnumerateArray());
            Assert.Equal(file.Id, entry.GetProperty("id").GetInt64());
            Assert.Equal("Streaming fixture", entry.GetProperty("title").GetString());
            Assert.DoesNotContain("sample.mp4", json);
            using var missing = await http.GetAsync($"{url}/video/{offline.Id}");
            Assert.Equal(HttpStatusCode.NotFound, missing.StatusCode);

            var bytes = await File.ReadAllBytesAsync(fixture);
            using var head = await http.SendAsync(new HttpRequestMessage(HttpMethod.Head, video));
            Assert.Equal(HttpStatusCode.OK, head.StatusCode);
            Assert.Equal(bytes.LongLength, head.Content.Headers.ContentLength);
            Assert.Contains("bytes", head.Headers.AcceptRanges);
            using var range = new HttpRequestMessage(HttpMethod.Get, video);
            range.Headers.Range = new RangeHeaderValue(28, 59);
            using var response = await http.SendAsync(range);
            Assert.Equal(HttpStatusCode.PartialContent, response.StatusCode);
            Assert.Equal($"bytes 28-59/{bytes.Length}", response.Content.Headers.ContentRange!.ToString());
            Assert.Equal(bytes[28..60], await response.Content.ReadAsByteArrayAsync());

            await server.StopAsync();
            var restarted = await server.StartAsync(network, port: 0);
            Assert.NotEqual(session.Code, restarted.Code);
            using var expired = await http.GetAsync($"{restarted.Address}/v1/{session.Code}/library");
            Assert.Equal(HttpStatusCode.Unauthorized, expired.StatusCode);
        }
        finally { if (Directory.Exists(directory)) Directory.Delete(directory, recursive: true); }
    }
}
