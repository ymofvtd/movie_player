using System.IO;
using System.Net;
using System.Net.Http;
using System.Net.Http.Headers;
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
