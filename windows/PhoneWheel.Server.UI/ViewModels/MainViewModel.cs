using System.Collections.Concurrent;
using System.Collections.ObjectModel;
using System.ComponentModel;
using System.Diagnostics;
using System.Runtime.CompilerServices;
using System.Windows;
using System.Windows.Media;
using System.Windows.Threading;
using PhoneWheel.Server.Connection;
using PhoneWheel.Server.Models;
using PhoneWheel.Server.Network;
using PhoneWheel.Server.Services;
using PhoneWheel.Server.UI.Configuration;
using PhoneWheel.Server.UI.Maintenance;
using PhoneWheel.Server.VirtualController;

namespace PhoneWheel.Server.UI.ViewModels;

/// <summary>
/// ViewModel principal: expõe o estado do servidor e orquestra o <see cref="ServerEngine"/>.
///
/// Otimização: os pacotes chegam em alta frequência em threads de rede. Eles só atualizam
/// campos protegidos por lock; a interface é atualizada num timer de ~20 Hz. Logs de
/// diagnóstico só são formatados e enfileirados quando o modo debug está ativo.
/// </summary>
public class MainViewModel : INotifyPropertyChanged, IDisposable
{
    private const int MaxLogLines = 200;
    private const int MaxLogLinesPerFrame = 50;
    private const int NoticeThrottleMs = 1000;
    private static readonly TimeSpan NoticeLifetime = TimeSpan.FromSeconds(8);

    private static readonly SolidColorBrush IdleBrush = Frozen("#6B7280");
    private static readonly SolidColorBrush WaitingBrush = Frozen("#F59E0B");
    private static readonly SolidColorBrush ConnectedBrush = Frozen("#22C55E");
    private static readonly SolidColorBrush AccentBrush = Frozen("#3B82F6");
    private static readonly SolidColorBrush WarningBrush = Frozen("#F59E0B");
    private static readonly SolidColorBrush ErrorBrush = Frozen("#EF4444");
    private static readonly SolidColorBrush InfoBrush = Frozen("#8B93A1");

    private readonly Dispatcher _dispatcher;
    private readonly AppConfig _config;
    private readonly DispatcherTimer _frameTimer;
    private readonly ConcurrentQueue<string> _logQueue = new();
    private readonly object _sync = new();

    private ServerEngine? _engine;

    // Estado escrito pelos eventos do engine (sob _sync) e lido pelo timer de UI.
    private SteeringResult? _lastSteering;
    private double? _lastAxisValue;
    private double _engineWheelAngle;
    private int _packetCount;
    private string _lastNoticeMessage = string.Empty;
    private long _lastNoticeAtMs;

    private bool _isRunning;
    private bool _isClientConnected;
    private string _clientIp = string.Empty;
    private string _localIp = "—";
    private bool _settingsOpen;
    private double _wheelAngle;
    private string _noticeText = string.Empty;
    private SolidColorBrush _noticeBrush = InfoBrush;
    private DateTime _noticeExpiresAt = DateTime.MinValue;
    private VirtualControllerType _selectedControllerType;
    private string _packetCountText = "0";
    private string _receivedAngleText = "—";
    private string _calibratedAngleText = "—";
    private string _normalizedText = "—";
    private string _gyroText = "—";
    private string _virtualControllerStatusText = "—";

    public MainViewModel()
    {
        _dispatcher = Dispatcher.CurrentDispatcher;
        _config = AppConfig.Load();
        _selectedControllerType = _config.ControllerType;

        LogLines = new ObservableCollection<string>();

        ToggleCommand = new RelayCommand(Toggle);
        ToggleSettingsCommand = new RelayCommand(() => SettingsOpen = !SettingsOpen);
        ClearCacheCommand = new RelayCommand(() => _ = ClearCacheAsync());
        OpenControlPanelCommand = new RelayCommand(OpenControlPanel);

        _frameTimer = new DispatcherTimer(DispatcherPriority.Background, _dispatcher)
        {
            Interval = TimeSpan.FromMilliseconds(50)
        };
        _frameTimer.Tick += OnFrame;
        _frameTimer.Start();

        _localIp = GetLocalIp();

        // Remove o perfil do WebView2 deixado por versões antigas (teste de controle embutido).
        _ = Task.Run(CacheCleaner.Clean);
    }

    /// <summary>Linhas do log técnico (visível apenas no modo debug).</summary>
    public ObservableCollection<string> LogLines { get; }

    public RelayCommand ToggleCommand { get; }

    public RelayCommand ToggleSettingsCommand { get; }

    public RelayCommand ClearCacheCommand { get; }

    public RelayCommand OpenControlPanelCommand { get; }

    /// <summary>Indica se o servidor está em execução.</summary>
    public bool IsRunning
    {
        get => _isRunning;
        private set
        {
            if (Set(ref _isRunning, value))
            {
                OnPropertyChanged(nameof(ToggleButtonText));
                OnPropertyChanged(nameof(IsControllerSelectionEnabled));
                OnPropertyChanged(nameof(StatusText));
                OnPropertyChanged(nameof(StatusBrush));
                OnPropertyChanged(nameof(SubtitleText));
            }
        }
    }

    public string ToggleButtonText => IsRunning ? "Parar servidor" : "Iniciar servidor";

    /// <summary>Seleção de backend só é permitida com o servidor parado.</summary>
    public bool IsControllerSelectionEnabled => !IsRunning;

    public string StatusText => !IsRunning ? "Parado" : _isClientConnected ? "Conectado" : "Aguardando";

    public SolidColorBrush StatusBrush => !IsRunning ? IdleBrush : _isClientConnected ? ConnectedBrush : WaitingBrush;

    public string SubtitleText => !IsRunning
        ? $"Controle virtual: {ControllerTypeText}"
        : _isClientConnected
            ? $"{_clientIp} · {PacketCountText} pacotes"
            : "Abra o app no celular na mesma rede";

    /// <summary>IP local do servidor.</summary>
    public string LocalIpText
    {
        get => _localIp;
        private set => Set(ref _localIp, value);
    }

    /// <summary>Ângulo do volante (graus), usado na animação.</summary>
    public double WheelAngle
    {
        get => _wheelAngle;
        private set
        {
            if (Set(ref _wheelAngle, value))
            {
                OnPropertyChanged(nameof(AngleText));
            }
        }
    }

    public string AngleText => $"{WheelAngle:0}°";

    /// <summary>Quantidade de pacotes de direção recebidos nesta sessão.</summary>
    public string PacketCountText
    {
        get => _packetCountText;
        private set
        {
            if (Set(ref _packetCountText, value))
            {
                OnPropertyChanged(nameof(SubtitleText));
            }
        }
    }

    /// <summary>Mensagem de aviso ou erro mais recente, exibida de forma discreta.</summary>
    public string NoticeText
    {
        get => _noticeText;
        private set
        {
            if (Set(ref _noticeText, value))
            {
                OnPropertyChanged(nameof(NoticeVisibility));
            }
        }
    }

    public SolidColorBrush NoticeBrush
    {
        get => _noticeBrush;
        private set => Set(ref _noticeBrush, value);
    }

    public Visibility NoticeVisibility => string.IsNullOrEmpty(NoticeText) ? Visibility.Collapsed : Visibility.Visible;

    public string ReceivedAngleText
    {
        get => _receivedAngleText;
        private set => Set(ref _receivedAngleText, value);
    }

    public string CalibratedAngleText
    {
        get => _calibratedAngleText;
        private set => Set(ref _calibratedAngleText, value);
    }

    public string NormalizedText
    {
        get => _normalizedText;
        private set => Set(ref _normalizedText, value);
    }

    public string GyroText
    {
        get => _gyroText;
        private set => Set(ref _gyroText, value);
    }

    public string VirtualControllerStatusText
    {
        get => _virtualControllerStatusText;
        private set => Set(ref _virtualControllerStatusText, value);
    }

    /// <summary>Painel de configurações aberto (substitui o volante).</summary>
    public bool SettingsOpen
    {
        get => _settingsOpen;
        private set
        {
            if (Set(ref _settingsOpen, value))
            {
                OnPropertyChanged(nameof(MainVisibility));
                OnPropertyChanged(nameof(SettingsVisibility));
                OnPropertyChanged(nameof(DebugVisibility));
            }
        }
    }

    public Visibility MainVisibility => SettingsOpen ? Visibility.Collapsed : Visibility.Visible;

    public Visibility SettingsVisibility => SettingsOpen ? Visibility.Visible : Visibility.Collapsed;

    /// <summary>Diagnósticos e log técnico: só aparecem com o modo debug ativo.</summary>
    public Visibility DebugVisibility => DebugMode && !SettingsOpen ? Visibility.Visible : Visibility.Collapsed;

    public bool DebugMode
    {
        get => _config.DebugMode;
        set
        {
            if (_config.DebugMode == value)
            {
                return;
            }

            _config.DebugMode = value;
            _config.Save();

            if (!value)
            {
                while (_logQueue.TryDequeue(out _))
                {
                }

                LogLines.Clear();
            }

            OnPropertyChanged();
            OnPropertyChanged(nameof(DebugVisibility));
        }
    }

    /// <summary>Backend de controle virtual selecionado.</summary>
    public VirtualControllerType SelectedControllerType
    {
        get => _selectedControllerType;
        set
        {
            if (!Set(ref _selectedControllerType, value))
            {
                return;
            }

            _config.ControllerType = value;
            _config.Save();

            OnPropertyChanged(nameof(IsVJoySelected));
            OnPropertyChanged(nameof(IsXbox360Selected));
            OnPropertyChanged(nameof(ControllerTypeText));
            OnPropertyChanged(nameof(SubtitleText));
        }
    }

    public bool IsVJoySelected
    {
        get => SelectedControllerType == VirtualControllerType.VJoy;
        set
        {
            if (value)
            {
                SelectedControllerType = VirtualControllerType.VJoy;
            }
        }
    }

    public bool IsXbox360Selected
    {
        get => SelectedControllerType == VirtualControllerType.Xbox360;
        set
        {
            if (value)
            {
                SelectedControllerType = VirtualControllerType.Xbox360;
            }
        }
    }

    public string ControllerTypeText => SelectedControllerType switch
    {
        VirtualControllerType.VJoy => "vJoy",
        VirtualControllerType.Xbox360 => "Xbox 360",
        _ => SelectedControllerType.ToString()
    };

    private void Toggle()
    {
        if (IsRunning)
        {
            _ = StopAsync();
        }
        else
        {
            _ = StartAsync();
        }
    }

    private async Task StartAsync()
    {
        try
        {
            ClearNotice();
            _engine = new ServerEngine(controllerType: SelectedControllerType);
            WireEngineEvents(_engine);

            await _engine.StartAsync();
        }
        catch (Exception ex)
        {
            ShowNotice($"Falha ao iniciar: {ex.Message}", ErrorBrush, force: true);
        }
    }

    private async Task StopAsync()
    {
        try
        {
            if (_engine != null)
            {
                await _engine.StopAsync();
                UnwireEngineEvents(_engine);
                _engine.Dispose();
                _engine = null;
            }
        }
        catch (Exception ex)
        {
            ShowNotice($"Falha ao parar: {ex.Message}", ErrorBrush, force: true);
        }
        finally
        {
            ResetLiveValues();
        }
    }

    private async Task ClearCacheAsync()
    {
        var freed = await Task.Run(CacheCleaner.Clean);
        LogLines.Clear();
        ShowNotice($"Cache limpo: {CacheCleaner.FormatBytes(freed)} liberados", InfoBrush, force: true);
    }

    private static void OpenControlPanel()
    {
        try
        {
            // joy.cpl lista os controles de jogo do Windows (vJoy e Xbox 360 virtual).
            Process.Start(new ProcessStartInfo("joy.cpl") { UseShellExecute = true });
        }
        catch
        {
            // Sem ação: o painel é apenas um atalho de diagnóstico
        }
    }

    private void WireEngineEvents(ServerEngine engine)
    {
        engine.LogMessage += OnLogMessage;
        engine.SteeringProcessed += OnSteeringProcessed;
        engine.AxisProcessed += OnAxisProcessed;
        engine.ConnectionStateChanged += OnConnectionStateChanged;
        engine.ClientConnected += OnClientConnected;
        engine.InvalidPacketReceived += OnInvalidPacketReceived;
        engine.ServerStarted += OnServerStarted;
        engine.ServerStopped += OnServerStopped;
    }

    private void UnwireEngineEvents(ServerEngine engine)
    {
        engine.LogMessage -= OnLogMessage;
        engine.SteeringProcessed -= OnSteeringProcessed;
        engine.AxisProcessed -= OnAxisProcessed;
        engine.ConnectionStateChanged -= OnConnectionStateChanged;
        engine.ClientConnected -= OnClientConnected;
        engine.InvalidPacketReceived -= OnInvalidPacketReceived;
        engine.ServerStarted -= OnServerStarted;
        engine.ServerStopped -= OnServerStopped;
    }

    private void OnServerStarted(object? sender, EventArgs e)
    {
        RunOnUi(() => IsRunning = true);
    }

    private void OnServerStopped(object? sender, EventArgs e)
    {
        RunOnUi(() =>
        {
            IsRunning = false;
            ResetLiveValues();
        });
    }

    private void OnConnectionStateChanged(object? sender, ConnectionStatus status)
    {
        RunOnUi(() =>
        {
            _isClientConnected = status == ConnectionStatus.Connected;
            OnPropertyChanged(nameof(StatusText));
            OnPropertyChanged(nameof(StatusBrush));
            OnPropertyChanged(nameof(SubtitleText));

            if (!_isClientConnected)
            {
                lock (_sync)
                {
                    _engineWheelAngle = 0;
                }
            }
        });
    }

    private void OnClientConnected(object? sender, ClientConnectedEventArgs e)
    {
        RunOnUi(() =>
        {
            _clientIp = e.ClientIp;
            lock (_sync)
            {
                _packetCount = 0;
            }

            PacketCountText = "0";
        });
    }

    private void OnSteeringProcessed(object? sender, SteeringProcessedEventArgs e)
    {
        lock (_sync)
        {
            _lastSteering = e.Result;
            _engineWheelAngle = e.Result.CalibratedAngle ?? e.Result.ReceivedAngle;
            _packetCount++;
        }
    }

    private void OnAxisProcessed(object? sender, AxisProcessedEventArgs e)
    {
        // O Modo Volante do Android envia o eixo LeftStickX. Escala igual à do app Android.
        if (e.AxisId != AxisId.LeftStickX)
        {
            return;
        }

        lock (_sync)
        {
            _lastAxisValue = e.Value;
            _engineWheelAngle = e.Value * 450;
        }
    }

    private void OnLogMessage(object? sender, EngineLogEntry entry)
    {
        var isNotice = entry.Level is EngineLogLevel.Warning or EngineLogLevel.Error;

        if (isNotice)
        {
            ShowNotice(entry.Message, entry.Level == EngineLogLevel.Error ? ErrorBrush : WarningBrush);
        }

        if (_config.DebugMode)
        {
            var prefix = entry.Level switch
            {
                EngineLogLevel.Success => "[OK]",
                EngineLogLevel.Warning => "[WARN]",
                EngineLogLevel.Error => "[ERR]",
                EngineLogLevel.Debug => "[DBG]",
                _ => "[INFO]"
            };

            _logQueue.Enqueue($"[{DateTime.Now:HH:mm:ss.fff}] {prefix} {entry.Message}");
        }
    }

    private void OnInvalidPacketReceived(object? sender, InvalidPacketEventArgs e)
    {
        var message = $"Pacote inválido de {e.RemoteEndPoint.Address}: {e.Reason}";
        ShowNotice(message, WarningBrush);

        if (_config.DebugMode)
        {
            _logQueue.Enqueue($"[{DateTime.Now:HH:mm:ss.fff}] [WARN] {message}");
        }
    }

    /// <summary>
    /// Atualiza a interface em ~20 Hz: volante, contadores e, se ativo, diagnósticos e log.
    /// </summary>
    private void OnFrame(object? sender, EventArgs e)
    {
        DrainLogQueue();

        if (!string.IsNullOrEmpty(NoticeText) && DateTime.UtcNow > _noticeExpiresAt)
        {
            NoticeText = string.Empty;
        }

        if (!IsRunning)
        {
            return;
        }

        SteeringResult? steering;
        double? axis;
        double angle;
        int packets;

        lock (_sync)
        {
            steering = _lastSteering;
            axis = _lastAxisValue;
            angle = _engineWheelAngle;
            packets = _packetCount;
        }

        WheelAngle = angle;
        PacketCountText = packets.ToString();

        if (!DebugMode)
        {
            return;
        }

        ReceivedAngleText = steering is null ? "—" : $"{steering.ReceivedAngle:F1}°";
        CalibratedAngleText = steering?.CalibratedAngle is double calibrated ? $"{calibrated:F1}°" : "—";
        NormalizedText = (steering?.NormalizedValue ?? axis) is double normalized ? $"{normalized:F3}" : "—";
        GyroText = steering is null ? "—" : $"{steering.ReceivedGyro:F3} rad/s";
        VirtualControllerStatusText = _engine?.VirtualControllerStatus.ToString() ?? "—";
    }

    private void DrainLogQueue()
    {
        var drained = 0;
        while (drained < MaxLogLinesPerFrame && _logQueue.TryDequeue(out var line))
        {
            LogLines.Add(line);
            drained++;
        }

        while (LogLines.Count > MaxLogLines)
        {
            LogLines.RemoveAt(0);
        }
    }

    private void ShowNotice(string message, SolidColorBrush brush, bool force = false)
    {
        lock (_sync)
        {
            var now = Environment.TickCount64;
            if (!force && message == _lastNoticeMessage && now - _lastNoticeAtMs < NoticeThrottleMs)
            {
                return;
            }

            _lastNoticeMessage = message;
            _lastNoticeAtMs = now;
        }

        RunOnUi(() =>
        {
            NoticeBrush = brush;
            NoticeText = message;
            _noticeExpiresAt = DateTime.UtcNow + NoticeLifetime;
        });
    }

    private void ClearNotice()
    {
        RunOnUi(() => NoticeText = string.Empty);
    }

    private void ResetLiveValues()
    {
        lock (_sync)
        {
            _lastSteering = null;
            _lastAxisValue = null;
            _engineWheelAngle = 0;
            _packetCount = 0;
        }

        _isClientConnected = false;
        _clientIp = string.Empty;
        WheelAngle = 0;
        PacketCountText = "0";
        ReceivedAngleText = "—";
        CalibratedAngleText = "—";
        NormalizedText = "—";
        GyroText = "—";
        VirtualControllerStatusText = "—";
        OnPropertyChanged(nameof(StatusText));
        OnPropertyChanged(nameof(StatusBrush));
        OnPropertyChanged(nameof(SubtitleText));
    }

    private void RunOnUi(Action action)
    {
        if (_dispatcher.CheckAccess())
        {
            action();
        }
        else
        {
            _dispatcher.BeginInvoke(action);
        }
    }

    private static string GetLocalIp()
    {
        try
        {
            return ServerDiscovery.GetLocalIPv4();
        }
        catch
        {
            return "—";
        }
    }

    private static SolidColorBrush Frozen(string hex)
    {
        var brush = new SolidColorBrush((Color)ColorConverter.ConvertFromString(hex));
        brush.Freeze();
        return brush;
    }

    private bool Set<T>(ref T field, T value, [CallerMemberName] string? propertyName = null)
    {
        if (EqualityComparer<T>.Default.Equals(field, value))
        {
            return false;
        }

        field = value;
        OnPropertyChanged(propertyName);
        return true;
    }

    public void Dispose()
    {
        _frameTimer.Stop();
        _frameTimer.Tick -= OnFrame;

        if (_engine != null)
        {
            UnwireEngineEvents(_engine);
            _engine.Dispose();
            _engine = null;
        }
    }

    public event PropertyChangedEventHandler? PropertyChanged;

    private void OnPropertyChanged([CallerMemberName] string? propertyName = null)
        => PropertyChanged?.Invoke(this, new PropertyChangedEventArgs(propertyName));
}
