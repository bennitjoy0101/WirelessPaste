using System;
using System.Drawing;
using System.IO;
using System.Runtime.InteropServices;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Media;
using Windows.ApplicationModel.DataTransfer;
using Windows.Devices.Bluetooth.Rfcomm;
using Windows.Networking.Sockets;
using Windows.Storage.Streams;
using WinRT.Interop;

namespace paste
{
    public sealed partial class MainWindow : Window
    {
        private static readonly Guid SppServiceUuid = Guid.Parse("00001101-0000-1000-8000-00805F9B34FB");

        // Shipped next to the exe (see the <Content> item in the .csproj).
        private static readonly string AppIconPath =
            Path.Combine(AppContext.BaseDirectory, "Assets", "app.ico");

        private RfcommServiceProvider? _provider;
        private StreamSocketListener? _listener;
        private StreamSocket? _socket;
        private readonly object _socketLock = new();

        // Tracks the last text that came from the other side (or that we
        // just sent) so we don't immediately echo it back and bounce the
        // same clipboard content back and forth forever.
        private string? _lastSyncedText;

        // ============================================================
        // WIN32 INTEROP (show/hide the window for the tray-icon behavior)
        // ============================================================

        [DllImport("user32.dll")]
        private static extern bool ShowWindow(IntPtr hWnd, int nCmdShow);

        [DllImport("user32.dll")]
        private static extern bool SetForegroundWindow(IntPtr hWnd);

        private const int SW_HIDE = 0;
        private const int SW_SHOW = 5;

        private IntPtr _hwnd;
        private System.Windows.Forms.NotifyIcon? _trayIcon;
        private bool _exitRequested;

        public MainWindow()
        {
            InitializeComponent();

            _hwnd = WindowNative.GetWindowHandle(this);

            if (File.Exists(AppIconPath))
            {
                AppWindow.SetIcon(AppIconPath);
            }

            SetupTrayIcon();

            this.Closed += MainWindow_Closed;

            // Watch the local clipboard so changes get pushed out to
            // Android over the same socket the receive loop uses.
            Clipboard.ContentChanged += Clipboard_ContentChanged;

            // Start listening automatically -- this is meant to run
            // unattended in the tray, not wait for a button press.
            _ = StartServerAsync();
        }


        // ============================================================
        // TRAY ICON
        // ============================================================

        private void SetupTrayIcon()
        {
            _trayIcon = new System.Windows.Forms.NotifyIcon
            {
                Icon = LoadTrayIcon(),
                Visible = true,
                Text = "Wireless Paste"
            };

            var menu = new System.Windows.Forms.ContextMenuStrip();

            menu.Items.Add("Show", null, (_, _) => ShowMainWindow());
            menu.Items.Add("Exit", null, (_, _) => ExitApplication());

            _trayIcon.ContextMenuStrip = menu;

            _trayIcon.DoubleClick += (_, _) => ShowMainWindow();
        }

        private static System.Drawing.Icon LoadTrayIcon()
        {
            try
            {
                if (File.Exists(AppIconPath))
                {
                    // Request the size the tray really uses so Windows gets
                    // the crisp 16/24/32 px entry from the .ico, not a
                    // downscaled 256 px one.
                    return new System.Drawing.Icon(
                        AppIconPath,
                        System.Windows.Forms.SystemInformation.SmallIconSize);
                }
            }
            catch
            {
                // Fall through to the stock icon.
            }

            return SystemIcons.Application;
        }

        private void ShowMainWindow()
        {
            ShowWindow(_hwnd, SW_SHOW);
            SetForegroundWindow(_hwnd);
        }

        private void ExitApplication()
        {
            _exitRequested = true;

            Clipboard.ContentChanged -= Clipboard_ContentChanged;

            if (_trayIcon != null)
            {
                _trayIcon.Visible = false;
                _trayIcon.Dispose();
            }

            Application.Current.Exit();
        }

        /// <summary>
        /// Closing the window (the X button) hides it to the tray instead
        /// of exiting -- the whole point is this keeps running unattended
        /// so the Android app always has something to connect to. Only the
        /// tray icon's "Exit" item actually terminates the process.
        /// </summary>
        private void MainWindow_Closed(object sender, WindowEventArgs args)
        {
            if (_exitRequested)
            {
                return;
            }

            args.Handled = true;

            ShowWindow(_hwnd, SW_HIDE);
        }


        // ============================================================
        // SERVER START / RESTART
        // ============================================================

        private async void RestartServerButton_Click(object sender, RoutedEventArgs e)
        {
            await StartServerAsync();
        }

        private async System.Threading.Tasks.Task StartServerAsync()
        {
            try
            {
                CloseExistingConnection();

                SetStatus(StatusState.Waiting, "Waiting for Android to connect", "");

                _provider = await RfcommServiceProvider.CreateAsync(RfcommServiceId.FromUuid(SppServiceUuid));

                _listener = new StreamSocketListener();
                _listener.ConnectionReceived += Listener_ConnectionReceived;

                await _listener.BindServiceNameAsync(
                    _provider.ServiceId.AsString(),
                    SocketProtectionLevel.BluetoothEncryptionAllowNullAuthentication);

                const ushort serviceNameAttributeId = 0x100;
                const byte serviceNameAttributeType = (4 << 3) | 5;

                DataWriter sdpWriter = new DataWriter();
                sdpWriter.UnicodeEncoding = Windows.Storage.Streams.UnicodeEncoding.Utf8;
                sdpWriter.WriteByte(serviceNameAttributeType);
                sdpWriter.WriteByte((byte)"WirelessPaste".Length);
                sdpWriter.WriteString("WirelessPaste");
                _provider.SdpRawAttributes.Add(serviceNameAttributeId, sdpWriter.DetachBuffer());

                _provider.StartAdvertising(_listener, true);
            }
            catch (Exception ex)
            {
                SetStatus(StatusState.Error, "Failed to start server", ex.Message);
            }
        }

        private void CloseExistingConnection()
        {
            lock (_socketLock)
            {
                try { _socket?.Dispose(); } catch { /* ignore */ }
                _socket = null;
            }

            try { _listener?.Dispose(); } catch { /* ignore */ }
            try { _provider?.StopAdvertising(); } catch { /* ignore */ }

            _listener = null;
            _provider = null;
        }


        // ============================================================
        // RECEIVE LOOP
        // ============================================================

        private async void Listener_ConnectionReceived(StreamSocketListener sender, StreamSocketListenerConnectionReceivedEventArgs args)
        {
            // Keep a local reference to THIS connection. Everything below
            // (reader, cleanup, status updates) is tied to it, never to
            // whatever _socket happens to be later.
            StreamSocket socket = args.Socket;
            StreamSocket? previous;

            lock (_socketLock)
            {
                previous = _socket;
                _socket = socket;
            }

            // A newer connection supersedes the old one. Disposing the old
            // socket makes its receive loop exit right away, and (see the
            // finally block) that exit is not allowed to touch the UI.
            try { previous?.Dispose(); } catch { /* ignore */ }

            _lastSyncedText = null;

            DispatcherQueue.TryEnqueue(() =>
                SetStatus(StatusState.Connected, "Connected", "Android device is connected"));

            var reader = new DataReader(socket.InputStream);

            // Messages are framed as [4-byte big-endian length][UTF-8
            // payload], matching ClipboardSyncService.writeFramedMessage
            // on the Android side.
            reader.ByteOrder = ByteOrder.BigEndian;
            reader.UnicodeEncoding = Windows.Storage.Streams.UnicodeEncoding.Utf8;

            Exception? error = null;

            try
            {
                while (true)
                {
                    uint headerBytesLoaded = await reader.LoadAsync(sizeof(uint));

                    if (headerBytesLoaded < sizeof(uint))
                    {
                        // Connection closed cleanly between messages.
                        break;
                    }

                    uint length = reader.ReadUInt32();

                    if (length == 0)
                    {
                        continue;
                    }

                    uint payloadBytesLoaded = await reader.LoadAsync(length);

                    if (payloadBytesLoaded < length)
                    {
                        throw new IOException("Connection closed mid-message");
                    }

                    string message = reader.ReadString(length);

                    UpdateClipboardAndUi(message);
                }
            }
            catch (Exception ex)
            {
                error = ex;
            }
            finally
            {
                // Only the connection that is still current gets to change
                // the status. If a newer connection has replaced this one,
                // this loop ending must NOT flip the UI back to "Waiting".
                bool stillCurrent;

                lock (_socketLock)
                {
                    stillCurrent = ReferenceEquals(_socket, socket);

                    if (stillCurrent)
                    {
                        // Also clears the dead socket so the send path
                        // reports "Not connected" instead of writing to it.
                        _socket = null;
                    }
                }

                try { socket.Dispose(); } catch { /* ignore */ }

                if (stillCurrent)
                {
                    DispatcherQueue.TryEnqueue(() =>
                    {
                        if (error != null)
                        {
                            SetStatus(StatusState.Error, "Connection error", error.Message);
                        }
                        else
                        {
                            SetStatus(StatusState.Waiting, "Waiting for Android to connect", "Previous connection closed");
                        }
                    });
                }
            }
        }

        // ============================================================
        // SEND PATH (local clipboard -> Android)
        // ============================================================

        private async void Clipboard_ContentChanged(object? sender, object e)
        {
            try
            {
                DataPackageView view = Clipboard.GetContent();

                if (!view.Contains(StandardDataFormats.Text))
                {
                    return;
                }

                string text = await view.GetTextAsync();

                if (string.IsNullOrEmpty(text))
                {
                    return;
                }

                // Show whatever is on the clipboard right away, regardless
                // of connection state, so the UI always reflects the
                // current content -- the status text says what happened
                // to it.
                DispatcherQueue.TryEnqueue(() => LastSentText.Text = text);

                if (text == _lastSyncedText)
                {
                    // This is the echo of a message we just received/sent
                    // -- don't bounce it back, but it's still worth
                    // reflecting as "already synced" rather than idle.
                    DispatcherQueue.TryEnqueue(() => SetSentStatus("Already synced", SentState.Idle));
                    return;
                }

                StreamSocket? socket;
                lock (_socketLock)
                {
                    socket = _socket;
                }

                if (socket == null)
                {
                    DispatcherQueue.TryEnqueue(() => SetSentStatus("Not connected", SentState.Idle));
                    return;
                }

                _lastSyncedText = text;

                await SendTextAsync(socket, text);

                DispatcherQueue.TryEnqueue(() => SetSentStatus("Sent", SentState.Success));
            }
            catch (Exception ex)
            {
                DispatcherQueue.TryEnqueue(() =>
                {
                    SetSentStatus("Failed", SentState.Error);
                    SetStatus(StatusState.Error, "Send failed", ex.Message);
                });
            }
        }

        private async System.Threading.Tasks.Task SendTextAsync(StreamSocket socket, string text)
        {
            // Same framing the receive loop expects: [4-byte big-endian
            // length][UTF-8 payload], matching ClipboardSyncService on
            // the Android side.
            var writer = new DataWriter(socket.OutputStream)
            {
                ByteOrder = ByteOrder.BigEndian,
                UnicodeEncoding = Windows.Storage.Streams.UnicodeEncoding.Utf8
            };

            byte[] payload = System.Text.Encoding.UTF8.GetBytes(text);

            writer.WriteUInt32((uint)payload.Length);
            writer.WriteBytes(payload);

            await writer.StoreAsync();

            // Detach so disposing the writer later doesn't also dispose
            // the socket's underlying output stream -- the receive loop
            // and future sends still need it.
            writer.DetachStream();
            writer.Dispose();
        }

        private void UpdateClipboardAndUi(string text)
        {
            // Set before the actual clipboard write so the ContentChanged
            // handler this triggers already sees it as "already synced"
            // and doesn't try to send it straight back to Android.
            _lastSyncedText = text;

            DispatcherQueue.TryEnqueue(() =>
            {
                LastReceivedText.Text = text;

                DataPackage dataPackage = new DataPackage();
                dataPackage.SetText(text);
                Clipboard.SetContent(dataPackage);
            });
        }


        // ============================================================
        // STATUS UI
        // ============================================================

        private enum StatusState { Waiting, Connected, Error }
        private enum SentState { Idle, Success, Error }

        private void SetSentStatus(string text, SentState state)
        {
            SentStatusText.Text = text;

            SentStatusText.Foreground = state switch
            {
                SentState.Success => new SolidColorBrush(Windows.UI.Color.FromArgb(255, 34, 197, 94)),
                SentState.Error => new SolidColorBrush(Windows.UI.Color.FromArgb(255, 239, 68, 68)),
                _ => new SolidColorBrush(Windows.UI.Color.FromArgb(255, 156, 163, 175)),
            };
        }

        private void SetStatus(StatusState state, string title, string detail)
        {
            StatusText.Text = title;
            StatusDetailText.Text = detail;

            StatusDot.Fill = state switch
            {
                StatusState.Connected => new SolidColorBrush(Windows.UI.Color.FromArgb(255, 34, 197, 94)),
                StatusState.Error => new SolidColorBrush(Windows.UI.Color.FromArgb(255, 239, 68, 68)),
                _ => new SolidColorBrush(Windows.UI.Color.FromArgb(255, 156, 163, 175)),
            };

            if (_trayIcon != null)
            {
                _trayIcon.Text = $"Wireless Paste — {title}";
            }
        }
    }
}
