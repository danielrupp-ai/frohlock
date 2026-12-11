using System.Diagnostics;
using System.IO;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Interop;
using System.Windows.Threading;

namespace FrohLock.Agent;

/// <summary>
/// Ausnahme-Programm in der Sperre (Windows 0.31.0, Daniel 21.11.2026: „Wenn Renats Zeit rum ist, darf er nur
/// Evoluzzer spielen, alles andere bleibt gesperrt“).
///
/// Ablauf: Der Dienst sagt, ob die aktuelle Sperre das Programm erlaubt und ob es (mit passender Prüfsumme)
/// installiert ist. Der Knopf „🎮 … spielen“ holt den geprüften Pfad beim Dienst und startet das Programm in der
/// Sitzung des Kindes. Solange ein VOM DIENST GEPRÜFTER Prozess das Vordergrundfenster ist, liegt die Sperre als
/// bildschirmfüllender Hintergrund direkt dahinter (nicht mehr „immer oben“). Kommt irgendein anderes Fenster
/// nach vorn, wird das Spiel minimiert/beendet oder entzieht der Dienst die Freigabe, ist die Sperre sofort wieder
/// ganz vorn (Vordergrund-Ereignis + Prüfung alle 250 ms). Im Zweifel: volle Sperre.
/// </summary>
public partial class LockWindow
{
    private bool _exAllowed;
    /// <summary>Anbietbare Programme (ab 0.33.0 mehrere, z. B. Evoluzzer + Roblox Studio).</summary>
    private List<FrohLock.Core.Ipc.ExceptionProgramInfo> _programs = new();
    private string _programsKey = "";
    private string _launchingName = "";
    private bool _passThrough;
    private IntPtr _passHwnd;
    private int _launchPid;
    private DateTime _launchGraceUntilUtc = DateTime.MinValue;
    private bool _launching;
    private readonly Dictionary<int, (Process proc, DateTime verifiedUtc, string name)> _verified = new();
    private readonly Dictionary<int, DateTime> _checkRequested = new();
    private DispatcherTimer? _fgTimer;
    private ScreenCover.WinEventDelegate? _winEventProc;   // Verweis halten, sonst räumt der GC den Rückruf weg

    /// <summary>So lange gilt eine Freigabe des Dienstes für einen Prozess ohne neue Bestätigung.</summary>
    private static readonly TimeSpan VerifiedFor = TimeSpan.FromSeconds(6);

    /// <summary>%LOCALAPPDATA% des Kindes (Suchort für die Benutzer-Installation).</summary>
    public static string LocalAppDataDir
    {
        get
        {
            try { return Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData); }
            catch { return ""; }
        }
    }

    /// <summary>Spielt das Kind gerade das geprüfte Programm (Sperre liegt dahinter)?</summary>
    public bool PassThroughActive => _passThrough;

    private void InitException()
    {
        _fgTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(250) };
        _fgTimer.Tick += (_, _) => CheckForeground();
        _fgTimer.Start();
        try
        {
            _winEventProc = (_, _, _, _, _, _, _) => Dispatcher.BeginInvoke(CheckForeground);
            ScreenCover.HookWinEvent(ScreenCover.EVENT_SYSTEM_FOREGROUND, _winEventProc);
            ScreenCover.HookWinEvent(ScreenCover.EVENT_SYSTEM_MINIMIZESTART, _winEventProc);
        }
        catch { /* ohne Ereignis bleibt die 250-ms-Prüfung */ }
    }

    /// <summary>
    /// Stand vom Dienst (jede Sekunde). <paramref name="verifiedPid"/> = Prozess, den der Dienst für den gemeldeten
    /// Vordergrund <paramref name="reportedPid"/> geprüft UND jetzt erlaubt hat (0 = nein).
    /// </summary>
    public void SetException(bool allowed, List<FrohLock.Core.Ipc.ExceptionProgramInfo>? programs, string name, bool installed,
        int verifiedPid, string verifiedName, int reportedPid)
    {
        _exAllowed = allowed;
        // Älterer Dienst ohne Liste: ein Programm aus Name + installiert.
        var list = (programs ?? new List<FrohLock.Core.Ipc.ExceptionProgramInfo>())
            .Where(p => !string.IsNullOrWhiteSpace(p.Name)).Take(4).ToList();
        if (allowed && list.Count == 0)
        {
            var n = string.IsNullOrWhiteSpace(name) ? "das Spiel" : name.Trim();
            list.Add(new FrohLock.Core.Ipc.ExceptionProgramInfo { Name = n, Label = $"🎮 {n} spielen", Installed = installed });
        }
        _programs = allowed ? list : new List<FrohLock.Core.Ipc.ExceptionProgramInfo>();

        if (!allowed)
        {
            DropAllVerified();
            if (_passThrough) EndPassThrough(assert: IsVisible);
        }
        else
        {
            if (verifiedPid > 0) AddVerified(verifiedPid, verifiedName);
            // Der Dienst hat den gemeldeten Prozess geprüft und NICHT freigegeben -> Freigabe entziehen.
            if (reportedPid > 0 && verifiedPid != reportedPid && _verified.ContainsKey(reportedPid))
            {
                DropVerified(reportedPid);
                if (_passThrough) EndPassThrough(assert: true);
            }
        }
        UpdatePlayPanel();
    }

    private static string Label(FrohLock.Core.Ipc.ExceptionProgramInfo p)
        => string.IsNullOrWhiteSpace(p.Label) ? $"🎮 {p.Name} spielen" : p.Label.Trim();

    private void UpdatePlayPanel()
    {
        if (!_exAllowed || _programs.Count == 0)
        {
            PlayPanel.Visibility = Visibility.Collapsed;
            return;
        }
        PlayPanel.Visibility = Visibility.Visible;

        // Knöpfe nur neu bauen, wenn sich die Liste ändert (sonst flackert es jede Sekunde).
        var installed = _programs.Where(p => p.Installed).ToList();
        string key = string.Join("|", installed.Select(p => p.Name + "=" + Label(p)));
        if (key != _programsKey)
        {
            _programsKey = key;
            PlayButtons.Children.Clear();
            foreach (var p in installed)
            {
                var b = new Button
                {
                    Template = (ControlTemplate)FindResource("PlayButtonTemplate"),
                    Cursor = System.Windows.Input.Cursors.Hand,
                    Foreground = new System.Windows.Media.SolidColorBrush(System.Windows.Media.Color.FromRgb(0x3A, 0x26, 0x00)),
                    FontSize = 26, FontWeight = FontWeights.Bold, Padding = new Thickness(34, 14, 34, 14),
                    BorderThickness = new Thickness(0), HorizontalAlignment = HorizontalAlignment.Center,
                    Margin = new Thickness(0, 4, 0, 4), Tag = p.Name,
                    Content = new TextBlock { Text = Label(p) }
                };
                b.Click += PlayButton_Click;
                PlayButtons.Children.Add(b);
            }
        }
        foreach (var b in PlayButtons.Children.OfType<Button>()) b.IsEnabled = !_launching;

        var missing = _programs.Where(p => !p.Installed).Select(p => p.Name).ToList();
        if (_launching)
            PlayInfo.Text = $"{_launchingName} startet … 🚀";
        else if (installed.Count > 0)
            PlayInfo.Text = (installed.Count == 1
                    ? $"{installed[0].Name} darfst du jetzt trotzdem benutzen."
                    : $"{string.Join(" und ", installed.Select(p => p.Name))} darfst du jetzt trotzdem benutzen.")
                + " Alles andere macht Pause."
                + (missing.Count > 0 ? $" ({string.Join(", ", missing)} ist noch nicht installiert.)" : "");
        else
            PlayInfo.Text = $"{string.Join(" und ", missing)} ist noch nicht installiert.";
    }

    private void AddVerified(int pid, string? name)
    {
        if (pid <= 4 || pid == Environment.ProcessId) return;
        name = (name ?? "").Trim();
        if (_verified.TryGetValue(pid, out var v))
        {
            _verified[pid] = (v.proc, DateTime.UtcNow, name.Length > 0 ? name : v.name);
            return;
        }
        try
        {
            // Handle offen halten: solange er offen ist, vergibt Windows die Prozess-Kennung nicht neu.
            var p = Process.GetProcessById(pid);
            _verified[pid] = (p, DateTime.UtcNow, name);
        }
        catch { }
    }

    private void DropVerified(int pid)
    {
        if (_verified.Remove(pid, out var v)) { try { v.proc.Dispose(); } catch { } }
    }

    private void DropAllVerified()
    {
        foreach (var pid in _verified.Keys.ToList()) DropVerified(pid);
        _launchPid = 0;
        _launchGraceUntilUtc = DateTime.MinValue;
    }

    private bool IsVerified(int pid)
    {
        if (!_verified.TryGetValue(pid, out var v)) return false;
        bool alive;
        try { alive = !v.proc.HasExited; } catch { alive = false; }
        if (!alive) { DropVerified(pid); return false; }
        // Freigabe veraltet (Dienst hat länger nicht bestätigt) -> nicht mehr frei, Prozess aber gemerkt (Knopf holt ihn zurück).
        return DateTime.UtcNow - v.verifiedUtc <= VerifiedFor;
    }

    private List<int> KnownAlivePids()
    {
        var list = new List<int>();
        foreach (var (pid, v) in _verified.ToList())
        {
            bool alive;
            try { alive = !v.proc.HasExited; } catch { alive = false; }
            if (alive) list.Add(pid); else DropVerified(pid);
        }
        return list;
    }

    private ICollection<int> AllowedPids()
        => _exAllowed ? _verified.Keys.Where(IsVerified).ToList() : Array.Empty<int>();

    /// <summary>Hat gerade das geprüfte Programm (oder das eben gestartete, noch in Prüfung) den Vordergrund?</summary>
    private bool ExceptionHoldsForeground()
    {
        if (!_exAllowed || !IsVisible) return false;
        var fg = ScreenCover.ForegroundWindow();
        int pid = ScreenCover.PidOf(fg);
        if (pid == 0 || pid == Environment.ProcessId) return false;
        if (ScreenCover.IsMinimized(fg)) return false;
        return IsVerified(pid) || (pid == _launchPid && DateTime.UtcNow < _launchGraceUntilUtc);
    }

    /// <summary>Beim Einblenden der Sperre: ist gerade das geprüfte Programm vorn? (Dann nicht den Fokus nehmen.)</summary>
    public bool WouldPassThrough()
    {
        try
        {
            if (!_exAllowed) return false;
            var fg = ScreenCover.ForegroundWindow();
            int pid = ScreenCover.PidOf(fg);
            return pid > 4 && pid != Environment.ProcessId && !ScreenCover.IsMinimized(fg) && IsVerified(pid);
        }
        catch { return false; }
    }

    /// <summary>Kern: bei jedem Vordergrund-Wechsel und alle 250 ms.</summary>
    private void CheckForeground()
    {
        try
        {
            if (!IsVisible) { if (_passThrough) EndPassThrough(assert: false); return; }
            if (!_exAllowed) { if (_passThrough) EndPassThrough(assert: true); return; }

            var fg = ScreenCover.ForegroundWindow();
            if (fg == IntPtr.Zero) return;   // Wechsel läuft gerade
            int pid = ScreenCover.PidOf(fg);
            if (pid == Environment.ProcessId)
            {
                // Unsere Sperre (oder Anzeige) ist vorn: wieder ganz nach oben.
                if (_passThrough) EndPassThrough(assert: false);
                return;
            }
            if (IsVerified(pid) && !ScreenCover.IsMinimized(fg))
            {
                BeginPassThrough(fg);
                return;
            }
            if (pid == _launchPid && DateTime.UtcNow < _launchGraceUntilUtc)
            {
                // Eben vom Knopf gestartet, Prüfung durch den Dienst läuft – nicht wegnehmen, aber auch nicht freigeben:
                // die Sperre bleibt so lange oben.
                RequestCheck(pid);
                return;
            }
            // Irgendetwas anderes ist vorn (Explorer, Browser, Startmenü, ein zweites, ungeprüftes Programm …).
            RequestCheck(pid);
            EndPassThrough(assert: true);
            ShowFriendlyBypass();
        }
        catch
        {
            if (_passThrough) EndPassThrough(assert: true);
        }
    }

    private void BeginPassThrough(IntPtr gameHwnd)
    {
        var self = new WindowInteropHelper(this).Handle;
        if (self == IntPtr.Zero) return;
        if (!_passThrough)
        {
            _passThrough = true;
            Topmost = false;
        }
        if (_passHwnd != gameHwnd || !_placedBelow)
        {
            _passHwnd = gameHwnd;
            ScreenCover.PlaceBelow(self, gameHwnd);
            _placedBelow = true;
        }
    }

    private bool _placedBelow;

    private void EndPassThrough(bool assert)
    {
        bool was = _passThrough;
        _passThrough = false;
        _passHwnd = IntPtr.Zero;
        _placedBelow = false;
        if (!Topmost) Topmost = true;
        if (!IsVisible) return;
        if (assert) ForceFront();
        else if (was) EnsureCoverage(report: false);
    }

    /// <summary>
    /// Sperre sofort ganz nach vorn (Fläche, „immer oben“, Vordergrund, Tastatur) – OHNE die Umgehungs-Zählung
    /// (die läuft weiter nur im 700-ms-Takt, damit die schnelle Prüfung hier nicht früher zum Trennen der Sitzung führt).
    /// </summary>
    private void ForceFront()
    {
        try
        {
            EnsureCoverage(report: false);
            var self = new WindowInteropHelper(this).Handle;
            if (self != IntPtr.Zero) ScreenCover.ForceForeground(self); else Activate();
            PinBox.Focus();
        }
        catch { try { Activate(); } catch { } }
    }

    /// <summary>Beim Dienst nachfragen, ob der Prozess das geprüfte Programm ist (je Prozess höchstens alle 1,5 s).</summary>
    private void RequestCheck(int pid)
    {
        if (!_exAllowed || pid <= 4) return;
        var now = DateTime.UtcNow;
        if (_checkRequested.TryGetValue(pid, out var last) && now - last < TimeSpan.FromSeconds(1.5)) return;
        if (_checkRequested.Count > 64) _checkRequested.Clear();
        _checkRequested[pid] = now;
        _ = CheckAsync(pid);
    }

    private async Task<bool> CheckAsync(int pid)
    {
        try
        {
            var reply = await _ipc.CheckProgramAsync(pid);
            await Dispatcher.InvokeAsync(() =>
            {
                if (reply is { Success: true } && reply.ExceptionForegroundPid == pid && _exAllowed) AddVerified(pid, reply.ExceptionForegroundName);
                else DropVerified(pid);
                CheckForeground();
            });
            return reply is { Success: true } && reply.ExceptionForegroundPid == pid;
        }
        catch { return false; }
    }

    private async void PlayButton_Click(object sender, RoutedEventArgs e)
    {
        var name = (sender as Button)?.Tag as string ?? "";
        var program = _programs.FirstOrDefault(p => p.Name == name);
        if (!_exAllowed || program is null || !program.Installed || _launching) return;
        try
        {
            // Läuft GENAU dieses geprüfte Programm schon (z. B. hinter die Sperre geraten)? Dann – nach erneuter Prüfung
            // durch den Dienst – nur nach vorn holen statt ein zweites Mal starten.
            foreach (var pid in KnownAlivePids())
            {
                if (!_verified.TryGetValue(pid, out var known) || !string.Equals(known.name, name, StringComparison.OrdinalIgnoreCase)) continue;
                if (!await CheckAsync(pid) || !_verified.TryGetValue(pid, out var v)) continue;
                v.proc.Refresh();
                var h = v.proc.MainWindowHandle;
                if (h != IntPtr.Zero)
                {
                    ScreenCover.BringToFront(h);
                    return;
                }
            }

            _launching = true;
            _launchingName = name;
            UpdatePlayPanel();
            var reply = await _ipc.LaunchProgramAsync(LocalAppDataDir, name);
            var path = reply?.ProgramPath ?? "";
            if (reply is not { Success: true } || path.Length == 0 || !File.Exists(path))
            {
                PlayInfo.Text = $"{name} lässt sich gerade nicht starten. Frag Mama oder Papa. 💛";
                return;
            }
            // Start im Konto des Kindes (der Sperrbildschirm läuft als das Kind) – ohne Startparameter.
            var proc = Process.Start(new ProcessStartInfo(path)
            {
                UseShellExecute = false,
                WorkingDirectory = Path.GetDirectoryName(path) ?? ""
            });
            if (proc is null) { PlayInfo.Text = $"{name} ließ sich nicht starten."; return; }
            _launchPid = proc.Id;
            _launchGraceUntilUtc = DateTime.UtcNow.AddSeconds(4);
            proc.Dispose();

            // Dienst prüft den laufenden Prozess (Pfad, Prüfsumme bzw. Signatur, Startparameter) – erst dann darf er nach vorn.
            bool ok = false;
            for (int i = 0; i < 4 && !ok; i++)
            {
                if (i > 0) await Task.Delay(400);
                ok = await CheckAsync(_launchPid);
            }
            if (!ok)
            {
                _launchPid = 0;
                _launchGraceUntilUtc = DateTime.MinValue;
                PlayInfo.Text = $"{name} wurde nicht erkannt – darum bleibt alles gesperrt.";
                ForceFront();
            }
        }
        catch
        {
            PlayInfo.Text = $"{name} lässt sich gerade nicht starten.";
        }
        finally
        {
            _launching = false;
            if (_exAllowed && PlayInfo.Text.Contains("startet")) UpdatePlayPanel();
            else foreach (var b in PlayButtons.Children.OfType<Button>()) b.IsEnabled = true;
        }
    }
}
