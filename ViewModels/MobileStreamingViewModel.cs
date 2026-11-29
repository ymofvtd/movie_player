using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using Microsoft.Extensions.Logging;
using Person_Movie_Player.Services;

namespace Person_Movie_Player.ViewModels;

public sealed partial class MobileStreamingViewModel(LanStreamingService streaming,
    ILogger<MobileStreamingViewModel> logger) : ObservableObject
{
    [ObservableProperty] private IReadOnlyList<LanNetwork> _networks = [];
    [ObservableProperty, NotifyCanExecuteChangedFor(nameof(StartCommand))] private LanNetwork? _selectedNetwork;
    [ObservableProperty, NotifyPropertyChangedFor(nameof(IsStopped))]
    [NotifyCanExecuteChangedFor(nameof(StartCommand), nameof(StopCommand), nameof(FindNetworksCommand))]
    private bool _isStreaming;
    [ObservableProperty, NotifyCanExecuteChangedFor(nameof(FindNetworksCommand))] private bool _isStarting;
    [ObservableProperty] private string _address = "";
    [ObservableProperty] private string _code = "";
    [ObservableProperty] private string _status = "Streaming is off.";
    public bool IsStopped => !IsStreaming;

    private bool CanFindNetworks() => !IsStreaming && !IsStarting;
    private bool CanStart() => SelectedNetwork is not null && !IsStreaming;

    [RelayCommand(CanExecute = nameof(CanFindNetworks))]
    public void FindNetworks()
    {
        var previous = SelectedNetwork;
        try
        {
            Networks = LanNetwork.Find();
            SelectedNetwork = Networks.FirstOrDefault(network => network == previous) ?? Networks.FirstOrDefault();
            Status = Networks.Count == 0 ? "Connect the PC to your home network, then choose Find networks." : "Streaming is off.";
        }
        catch (System.Net.NetworkInformation.NetworkInformationException error)
        {
            logger.LogWarning(error, "Could not list local networks");
            Networks = [];
            SelectedNetwork = null;
            Status = "Could not find local networks. Try Find networks again.";
        }
    }

    [RelayCommand(CanExecute = nameof(CanStart))]
    private async Task StartAsync()
    {
        if (SelectedNetwork is not { } network) return;
        IsStarting = true;
        Status = "Starting streaming…";
        try
        {
            var session = await Task.Run(() => streaming.StartAsync(network));
            Address = session.Address;
            Code = session.Code;
            IsStreaming = true;
            Status = "Streaming is on. Enter the address and access code in MyCinema on Android.";
        }
        catch (Exception error)
        {
            logger.LogError(error, "Could not start mobile streaming on {Address}", network.Address);
            Status = "Could not start streaming. Check that the selected network is connected and port 8765 is available.";
        }
        finally { IsStarting = false; }
    }

    [RelayCommand(CanExecute = nameof(IsStreaming))]
    private async Task StopAsync()
    {
        try
        {
            await streaming.StopAsync();
            Status = "Streaming is off.";
        }
        catch (Exception error)
        {
            logger.LogWarning(error, "Could not stop mobile streaming cleanly");
            Status = "Streaming stopped with an error. Restart MyCinema before sharing again.";
        }
        finally
        {
            Address = "";
            Code = "";
            IsStreaming = false;
        }
    }

    public async Task ShutDownAsync()
    {
        if (StartCommand.ExecutionTask is { } starting) await starting;
        if (StopCommand.ExecutionTask is { } stopping) await stopping;
        if (IsStreaming) await StopAsync();
    }
}
