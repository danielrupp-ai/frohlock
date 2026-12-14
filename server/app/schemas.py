"""Pydantic-Modelle für die Geräte-API."""
from __future__ import annotations

from pydantic import BaseModel, Field


class RegisterRequest(BaseModel):
    pairingCode: str
    deviceName: str = "Gerät"
    platform: str = ""            # "android" (Windows-Clients schicken nichts)
    deviceInfo: dict = Field(default_factory=dict)


class RegisterResponse(BaseModel):
    deviceId: str
    token: str


class ScheduleWindowIn(BaseModel):
    id: str | None = None
    label: str | None = None
    days: list[int] = Field(default_factory=list)   # 0=So .. 6=Sa
    startMinute: int = 0
    endMinute: int = 0
    enabled: bool = True


class ConfigDraft(BaseModel):
    """Vom Setup (Eltern) oder Admin gesetzte Werte. PIN kommt bereits als Hash."""
    windows: list[ScheduleWindowIn] = Field(default_factory=list)
    pinHash: str = ""
    pinSalt: str = ""
    pinIterations: int = 210_000
    unlockGraceMinutes: int = 60
    dailyBudgetMinutes: int = 0
    dailyBudgetByWeekday: list[int] = Field(default_factory=list)  # 7 Werte So..Sa, 0 = Standard
    maxTrustedTimeStalenessMinutes: int = 720
    resetEmail: str = ""


class HeartbeatIn(BaseModel):
    deviceId: str = ""
    appVersion: str = ""
    configVersion: int = 0
    currentlyLocked: bool = False
    trustedTimeUnix: int = 0
    trustedTimeAgeSeconds: int = 0
    lockReason: str = ""
    pinFailuresToday: int = 0
    lastBootUnix: int = 0
    usageMinutesToday: int = 0
    dailyBudgetMinutes: int = 0
    usageDay: str = ""
    usageSegments: list[dict] = []
    screenActive: bool = True
    penaltySecondsRemaining: int = 0
    penaltyCount: int = 0
    # Ab Windows 0.34.0: PIN-Sperre nach falscher Eltern-PIN aktiv (nur Eltern-App/Master-PIN geben frei).
    pinLockout: bool | None = None
    agentAliveAgeSeconds: int = -1
    recentAudit: str = ""
    # Windows ab 0.31.0: Zeit in Ausnahme-Programmen (z. B. Evoluzzer), die NICHT zur Bildschirmzeit zählt.
    exemptMinutesToday: int = 0
    exemptPrograms: list = Field(default_factory=list)   # bewusst locker: Müll darf den Heartbeat nie kippen
    # Nur Android:
    platform: str = ""
    deviceOwner: bool | None = None
    lockTaskActive: bool | None = None
    deviceInfo: dict = Field(default_factory=dict)
    relaxedUntilUnix: int = 0
    # Sperrbildschirm/Overlay gerade sichtbar? (False = Kind ist in erlaubter App oder Overlay fehlt)
    lockVisible: bool | None = None
