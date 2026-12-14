using System.IO;
using System.IO.Pipes;
using System.Text;
using FrohLock.Core;
using FrohLock.Core.Ipc;
using FrohLock.Core.Logging;
using FrohLock.Core.Models;
using FrohLock.Core.Schedule;

namespace FrohLock.Setup;

/// <summary>
/// PIN-Abfrage für Einrichtung und Deinstallation (ab 0.34.0). Fragt bevorzugt den Dienst (prüft, protokolliert,
/// löst bei falscher PIN die PIN-Sperre aus). Läuft der Dienst nicht, wird lokal geprüft und lokal protokolliert.
/// Die eingetippten Ziffern werden nie protokolliert.
/// </summary>
public static class GatePin
{
    public sealed record Outcome(bool Allowed, PinAttemptResult Result, bool ViaService, string Message);

    public static Outcome Check(string pin, LockConfig? cfg, string place)
    {
        var reply = AskService(pin, place);
        if (reply is not null && Enum.TryParse<PinAttemptResult>(reply.PinOutcome, out var r))
            return new Outcome(reply.Success, r, true, MessageFor(r, reply.PinLockout, reply.PinPenaltyMinutes));

        // Dienst nicht erreichbar: lokal prüfen (Master- oder Eltern-PIN) und lokal protokollieren.
        bool ok = App.VerifyPinStatic(pin, cfg);
        var result = ok
            ? (Branding.IsMasterPin(pin, Core.Crypto.PinHasher.Verify) ? PinAttemptResult.Master : PinAttemptResult.Correct)
            : PinAttemptResult.Wrong;
        try
        {
            new AuditLog(AppPaths.AuditLogPath).Write("PIN",
                PinLockoutPolicy.AuditText(result, place) + " – Dienst nicht erreichbar, nur lokal geprüft");
        }
        catch { }
        return new Outcome(ok, result, false, MessageFor(result, false, 0));
    }

    private static string MessageFor(PinAttemptResult r, bool lockout, int minutes) => r switch
    {
        PinAttemptResult.Wrong when lockout =>
            $"Falscher PIN. FrohLock ist jetzt {PinLockoutPolicy.FormatMinutes(minutes > 0 ? minutes : PinLockoutPolicy.DefaultPenaltyMinutes)} gesperrt – " +
            "früher freigeben geht nur über die Eltern-App („PIN-Sperre aufheben“).",
        PinAttemptResult.Wrong => "Falscher PIN. Nur Eltern können FrohLock ändern oder entfernen.",
        PinAttemptResult.RejectedLockout =>
            "Die PIN-Eingabe ist gesperrt, weil vorher eine falsche PIN eingegeben wurde. " +
            "Bitte zuerst in der Eltern-App die PIN-Sperre aufheben (oder den Notfall-PIN nehmen).",
        PinAttemptResult.RejectedDailyLimit => "Heute wurde zu oft eine falsche PIN eingegeben. Bitte den Notfall-PIN nehmen.",
        PinAttemptResult.NotConfigured => "FrohLock ist noch nicht eingerichtet.",
        _ => ""
    };

    private static IpcMessage? AskService(string pin, string place)
    {
        try
        {
            using var pipe = new NamedPipeClientStream(".", AppPaths.PipeName, PipeDirection.InOut);
            pipe.Connect(2000);
            pipe.ReadTimeout = 10000;
            using var writer = new StreamWriter(pipe, new UTF8Encoding(false), 4096, leaveOpen: true) { AutoFlush = true };
            using var reader = new StreamReader(pipe, Encoding.UTF8, false, 4096, leaveOpen: true);
            writer.WriteLine(Json.Serialize(new IpcMessage { Kind = IpcKind.VerifyPinGate, Pin = pin, Place = place }));
            var line = reader.ReadLine();
            var msg = line is null ? null : Json.Deserialize<IpcMessage>(line);
            // Älterer Dienst kennt VerifyPinGate nicht (antwortet ohne Ergebnis) -> lokal prüfen.
            return msg is { Kind: IpcKind.PinResult } && !string.IsNullOrEmpty(msg.PinOutcome) ? msg : null;
        }
        catch { return null; }
    }
}
