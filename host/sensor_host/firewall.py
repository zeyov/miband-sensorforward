"""Automatic Windows Firewall handling for the host application.

Windows blocks unsolicited inbound TCP/UDP packets by default. The app checks for
inbound allow rules for its listening port on Private/Domain profiles and triggers
a single UAC elevation prompt (via PowerShell Start-Process -Verb RunAs) to add
the missing rules. No manual script run is required.
"""
from __future__ import annotations

import base64
import subprocess
import sys
from typing import List, Tuple

CREATE_NO_WINDOW = getattr(subprocess, "CREATE_NO_WINDOW", 0)


def is_windows() -> bool:
    return sys.platform == "win32"


def rule_names(port: int) -> List[str]:
    p = int(port)
    return [f"Sensor Forward Host TCP {p}", f"Sensor Forward Host UDP {p}"]


def _run_ps(command: str, timeout: float = 15.0) -> Tuple[int, str, str]:
    proc = subprocess.run(
        ["powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", command],
        capture_output=True, encoding="utf-8", errors="replace", timeout=timeout,
        creationflags=CREATE_NO_WINDOW,
    )
    return proc.returncode, proc.stdout or "", proc.stderr or ""


def rules_present(port: int) -> bool:
    """True when both TCP and UDP allow rules exist for the port on a usable profile."""
    if not is_windows():
        return True
    names = "','".join(rule_names(port))
    cmd = (
        "[Console]::OutputEncoding=[System.Text.Encoding]::UTF8;"
        f"$names=@('{names}');"
        "Get-NetFirewallRule -DisplayName $names -ErrorAction SilentlyContinue | "
        "ForEach-Object { $_.DisplayName + '|' + $_.Enabled + '|' + $_.Direction + '|' + $_.Action + '|' + $_.Profile }"
    )
    try:
        rc, out, _ = _run_ps(cmd, 12.0)
    except Exception:
        return False
    if rc != 0:
        return False
    ok = set()
    for line in out.splitlines():
        parts = [part.strip() for part in line.split("|")]
        if len(parts) < 5:
            continue
        name, enabled, direction, action, profile = parts[:5]
        valid = (
            enabled.lower() in ("true", "1")
            and direction.lower() == "inbound"
            and action.lower() == "allow"
            and ("private" in profile.lower() or profile.strip().lower() in ("any", "domain, private", "private, domain"))
        )
        if valid:
            ok.add(name)
    return all(name in ok for name in rule_names(port))


def _add_script(port: int) -> str:
    p = int(port)
    return (
        "$ErrorActionPreference='Stop';"
        "foreach ($proto in @('TCP','UDP')) {"
        f"  $name = 'Sensor Forward Host ' + $proto + ' {p}';"
        "  $existing = Get-NetFirewallRule -DisplayName $name -ErrorAction SilentlyContinue;"
        "  if (-not $existing) {"
        f"    New-NetFirewallRule -DisplayName $name -Direction Inbound -Action Allow -Protocol $proto -LocalPort {p} -Profile Private,Domain | Out-Null;"
        "  }"
        "}"
    )


def add_rules_elevated(port: int, timeout: float = 120.0) -> bool:
    """Show one UAC prompt to add the inbound rules. Returns rules_present(port)."""
    if not is_windows():
        return True
    if rules_present(port):
        return True
    encoded = base64.b64encode(_add_script(port).encode("utf-16le")).decode("ascii")
    outer = (
        "$ErrorActionPreference='Stop';"
        "$p = Start-Process -FilePath 'powershell.exe' -Verb RunAs -Wait -PassThru -WindowStyle Hidden "
        f"-ArgumentList @('-NoProfile','-ExecutionPolicy','Bypass','-EncodedCommand','{encoded}');"
        "exit 0"
    )
    try:
        _run_ps(outer, timeout=timeout)
    except Exception:
        return False
    return rules_present(port)


def ensure_rules(port: int) -> bool:
    if not is_windows():
        return True
    if rules_present(port):
        return True
    return add_rules_elevated(port)
