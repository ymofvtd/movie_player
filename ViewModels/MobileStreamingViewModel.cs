using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using Microsoft.Extensions.Logging;
using MyCinema.Core.Interfaces;
using Person_Movie_Player.Services;

namespace Person_Movie_Player.ViewModels;

public sealed partial class MobileStreamingViewModel(LanStreamingService streaming, ISettingsRepository settings,
    ILogger<MobileStreamingViewModel> logger) : ObservableObject
{
    private const string DisabledKey = "android-connections-disabled";
    [ObservableProperty, NotifyCanExecuteChangedFor(nameof(ResetPairingCommand))]
    private bool _isStreaming;
    [ObservableProperty] private string _address = "";
    [ObservableProperty] private string _code = "";
    [ObservableProperty] private string _status = "Starting Android connections…";
    [ObservableProperty] private string _toggleLabel = "Turn on Android connections";
    private bool _enabled;

    public async Task InitializeAsync()
    {
        try
        {
            _enabled = await settings.GetAsync(DisabledKey) != "true";
            await ApplyAsync();
        }
        catch (Exception error) { Report(error); }
    }

    [RelayCommand]
    private async Task ToggleAsync()
    {
        try
        {
            _enabled = !_enabled;
            await settings.SetAsync(DisabledKey, _enabled ? "false" : "true");
            await ApplyAsync();
        }
        catch (Exception error) { Report(error); }
    }

    [RelayCommand(CanExecute = nameof(IsStreaming))]
    private async Task ResetPairingAsync()
    {
        try
        {
            await streaming.ResetPairingAsync();
            await ApplyAsync();
        }
        catch (Exception error) { Report(error); }
    }

    private async Task ApplyAsync()
    {
        ToggleLabel = _enabled ? "Turn off Android connections" : "Turn on Android connections";
        if (_enabled)
        {
            var session = await Task.Run(streaming.StartAutomaticAsync);
            Address = session.Address;
            Code = session.Code;
            IsStreaming = true;
            Status = "Ready for Android. Paired phones reconnect automatically when MyCinema opens.";
        }
        else
        {
            await streaming.StopAsync();
            Address = Code = "";
            IsStreaming = false;
            Status = "Android connections are off.";
        }
    }

    private void Report(Exception error)
    {
        logger.LogError(error, "Could not configure Android connections");
        IsStreaming = false;
        Status = "Could not start Android connections. Check that port 8765 is available, then try again.";
        _enabled = false;
        ToggleLabel = "Retry Android connections";
    }

    public async Task ShutDownAsync()
    {
        if (ToggleCommand.ExecutionTask is { } toggle) await toggle;
        if (ResetPairingCommand.ExecutionTask is { } reset) await reset;
        await streaming.StopAsync();
    }
}
