using FrohLock.Core;
using FrohLock.Core.Models;
using FrohLock.Core.Schedule;
using Xunit;

namespace FrohLock.Tests;

/// <summary>PIN-Sperre nach EINER falschen Eltern-PIN (Windows 0.34.0, Daniel 14.12.2026).</summary>
public class PinLockoutPolicyTests
{
    private static LockDecision Free => LockDecision.Unlocked("frei");

    private static PinAttemptResult Classify(bool master = false, bool configured = true, bool lockout = false,
        int failures = 0, bool parentOk = false)
        => PinLockoutPolicy.Classify(master, configured, lockout, failures, 8, () => parentOk);

    [Fact]
    public void Wrong_and_correct_without_lockout()
    {
        Assert.Equal(PinAttemptResult.Correct, Classify(parentOk: true));
        Assert.Equal(PinAttemptResult.Wrong, Classify(parentOk: false));
    }

    [Fact]
    public void During_lockout_even_the_correct_parent_pin_is_rejected()
        => Assert.Equal(PinAttemptResult.RejectedLockout, Classify(lockout: true, parentOk: true));

    [Fact]
    public void During_lockout_parent_pin_is_not_even_checked()
    {
        bool called = false;
        var r = PinLockoutPolicy.Classify(false, true, true, 0, 8, () => { called = true; return true; });
        Assert.Equal(PinAttemptResult.RejectedLockout, r);
        Assert.False(called);   // kein Ausprobieren, ob die PIN stimmt
    }

    [Fact]
    public void Master_pin_always_wins()
    {
        Assert.Equal(PinAttemptResult.Master, Classify(master: true, lockout: true));
        Assert.Equal(PinAttemptResult.Master, Classify(master: true, configured: false));
        Assert.Equal(PinAttemptResult.Master, Classify(master: true, failures: 99));
    }

    [Fact]
    public void Not_configured_and_daily_limit()
    {
        Assert.Equal(PinAttemptResult.NotConfigured, Classify(configured: false, parentOk: true));
        Assert.Equal(PinAttemptResult.RejectedDailyLimit, Classify(failures: 8, parentOk: true));
    }

    [Fact]
    public void Lockout_locks_a_free_device_with_countdown()
    {
        var withPenalty = PenaltyPolicy.Apply(Free, 7200);
        var d = PinLockoutPolicy.Apply(withPenalty, pinLockout: true, 7200);
        Assert.True(d.IsLocked);
        Assert.Equal(LockKind.Penalty, d.Kind);
        Assert.StartsWith(PinLockoutPolicy.ReasonPrefix, d.Reason);
        Assert.Contains("120:00", d.Reason);
        // Sperrbildschirm erkennt es als Auszeit (Countdown-Ansicht):
        Assert.True(PenaltyPolicy.IsPenaltyReason(d.Reason));
        // Ausnahme-Programm (Evoluzzer) ist in der PIN-Sperre nie erlaubt:
        Assert.False(AppExceptionPolicy.LockAllowsException(d, 7200));
    }

    [Fact]
    public void Night_lock_stays_visible_and_lockout_waits()
    {
        var night = LockDecision.Locked("Sperrzeit", LockKind.Schedule);
        var d = PinLockoutPolicy.Apply(PenaltyPolicy.Apply(night, 7200), true, 7200);
        Assert.Equal("Sperrzeit", d.Reason);
        Assert.True(PinLockoutPolicy.IsActive(true, 7200));                     // PIN-Feld bleibt trotzdem zu
        Assert.False(PenaltyPolicy.ShouldTick(baseUnlocked: false, true, true, true)); // und die Zeit läuft nicht ab
    }

    [Fact]
    public void Lockout_ends_when_countdown_is_zero()
    {
        Assert.False(PinLockoutPolicy.IsActive(true, 0));
        Assert.True(PinLockoutPolicy.ShouldEnd(true, 0));
        Assert.False(PinLockoutPolicy.ShouldEnd(true, 10));
        Assert.False(PinLockoutPolicy.ShouldEnd(false, 0));
        Assert.False(PinLockoutPolicy.Apply(Free, true, 0).IsLocked);
    }

    [Fact]
    public void Normal_timeout_keeps_its_own_text_without_lockout()
    {
        var d = PinLockoutPolicy.Apply(PenaltyPolicy.Apply(Free, 900), false, 900);
        Assert.StartsWith("Auszeit: noch", d.Reason);
    }

    [Theory]
    [InlineData(120, true)]
    [InlineData(1, true)]
    [InlineData(0, false)]
    [InlineData(-5, false)]
    public void Zero_switches_the_feature_off(int minutes, bool locks)
        => Assert.Equal(locks, PinLockoutPolicy.LocksOnWrong(minutes));

    [Fact]
    public void Minutes_are_capped_to_one_day()
        => Assert.Equal(24 * 60, PinLockoutPolicy.EffectiveMinutes(100_000));

    [Fact]
    public void Audit_texts_keep_stable_prefixes_for_the_server()
    {
        Assert.StartsWith("Falsch (#1) – 2 Stunden gesperrt",
            PinLockoutPolicy.AuditText(PinAttemptResult.Wrong, PinLockoutPolicy.PlaceLockScreen, 1, 120));
        Assert.Equal("Falsch (#2)", PinLockoutPolicy.AuditText(PinAttemptResult.Wrong, PinLockoutPolicy.PlaceLockScreen, 2, 0));
        Assert.Equal("Abgelehnt: gesperrt nach falscher PIN – nur Eltern-App",
            PinLockoutPolicy.AuditText(PinAttemptResult.RejectedLockout, PinLockoutPolicy.PlaceLockScreen));
        Assert.StartsWith("MASTER-PIN akzeptiert", PinLockoutPolicy.AuditText(PinAttemptResult.Master, "", detail: "8 h entsperrt"));
        Assert.StartsWith("Korrekt", PinLockoutPolicy.AuditText(PinAttemptResult.Correct, PinLockoutPolicy.PlaceLockScreen));
        Assert.EndsWith("(Ort: Deinstallation)",
            PinLockoutPolicy.AuditText(PinAttemptResult.Wrong, PinLockoutPolicy.PlaceUninstall, 1, 120));
    }

    [Fact]
    public void Place_from_other_process_is_whitelisted()
    {
        Assert.Equal(PinLockoutPolicy.PlaceSetup, PinLockoutPolicy.CleanPlace("Einrichtung"));
        Assert.Equal(PinLockoutPolicy.PlaceUninstall, PinLockoutPolicy.CleanPlace(" Deinstallation "));
        Assert.Equal(PinLockoutPolicy.PlaceLockScreen, PinLockoutPolicy.CleanPlace("bla\tPIN\tKorrekt"));
        Assert.Equal(PinLockoutPolicy.PlaceLockScreen, PinLockoutPolicy.CleanPlace(null));
    }

    [Fact]
    public void Child_text_is_friendly_and_names_the_duration()
    {
        var t = PinLockoutPolicy.ChildText(120);
        Assert.Contains("2 Stunden Pause", t);
        Assert.Contains("Mama oder Papa", t);
        Assert.Equal("90 Minuten", PinLockoutPolicy.FormatMinutes(90));
        Assert.Equal("1 Stunde", PinLockoutPolicy.FormatMinutes(60));
    }

    [Fact]
    public void Config_without_field_means_120_and_zero_stays_zero()
    {
        var old = Json.Deserialize<LockConfig>("{\"configVersion\":3,\"pinHash\":\"x\"}")!;
        Assert.Equal(120, old.PinPenaltyMinutes);
        var off = Json.Deserialize<LockConfig>("{\"configVersion\":3,\"pinPenaltyMinutes\":0}")!;
        Assert.Equal(0, off.PinPenaltyMinutes);
        var custom = Json.Deserialize<LockConfig>("{\"pinPenaltyMinutes\":45}")!;
        Assert.Equal(45, custom.PinPenaltyMinutes);
    }
}
