using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;

namespace Person_Movie_Player.Services;

internal sealed class LanDiscovery : IAsyncDisposable
{
    private readonly UdpClient _listener;
    private readonly CancellationTokenSource _stop = new();
    private readonly Task _receive;

    private LanDiscovery(UdpClient listener, string code, int port)
    {
        _listener = listener;
        _receive = ReceiveAsync(Encoding.ASCII.GetBytes(code), port, _stop.Token);
    }

    public static LanDiscovery? TryStart(string code, int port)
    {
        try { return new(new UdpClient(new IPEndPoint(IPAddress.Any, port)), code, port); }
        catch (SocketException) { return null; } // The PC address remains available for pairing.
    }

    private async Task ReceiveAsync(byte[] key, int port, CancellationToken cancellation)
    {
        while (!cancellation.IsCancellationRequested)
        {
            try
            {
                var request = await _listener.ReceiveAsync(cancellation).ConfigureAwait(false);
                if (request.Buffer.Length != 46) continue;
                var text = Encoding.ASCII.GetString(request.Buffer);
                if (!text.StartsWith("MyCinema find ", StringComparison.Ordinal) ||
                    !Guid.TryParseExact(text[14..], "N", out _)) continue;
                var network = LanNetwork.Find().FirstOrDefault(candidate => candidate.Allows(request.RemoteEndPoint.Address));
                if (network is null) continue;
                var reply = $"{text[14..]}|{network.Address}|{port}";
                var mac = Convert.ToHexString(HMACSHA256.HashData(key, Encoding.ASCII.GetBytes(reply)));
                using var sender = new UdpClient(new IPEndPoint(network.Address, 0));
                await sender.SendAsync(Encoding.ASCII.GetBytes($"{reply}|{mac}"), request.RemoteEndPoint, cancellation)
                    .ConfigureAwait(false);
            }
            catch (OperationCanceledException) when (cancellation.IsCancellationRequested) { break; }
            catch (SocketException) { }
        }
    }

    public async ValueTask DisposeAsync()
    {
        await _stop.CancelAsync().ConfigureAwait(false);
        try { await _receive.ConfigureAwait(false); }
        finally { _listener.Dispose(); _stop.Dispose(); }
    }
}
