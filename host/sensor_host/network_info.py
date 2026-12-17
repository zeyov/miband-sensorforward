"""Best-effort detection of usable LAN IPv4 addresses for the sidebar hint."""
from __future__ import annotations

import ipaddress
import json
import re
import socket
import subprocess
import sys
from typing import List, Tuple

_VIRTUAL_ALIAS = re.compile(
    r"vEthernet|VMware|VMnet|VirtualBox|Tailscale|ZeroTier|Clash|Loopback|Bluetooth|"
    r"WSL|Hyper-V|TAP|TUN|Npcap|Docker|Radmin|WireGuard|OpenVPN|Meta|Mihomo",
    re.IGNORECASE,
)


def detect_lan_ips() -> List[Tuple[str, str]]:
    """Return [(interface_alias, ipv4)] for physical-looking private LAN addresses."""
    results: List[Tuple[str, str]] = []
    if sys.platform == "win32":
        try:
            cmd = (
                "[Console]::OutputEncoding=[System.Text.Encoding]::UTF8;"
                "Get-NetIPAddress -AddressFamily IPv4 | "
                "Select-Object InterfaceAlias,IPAddress,PrefixLength,AddressState | "
                "ConvertTo-Json -Compress"
            )
            proc = subprocess.run(
                ["powershell", "-NoProfile", "-Command", cmd],
                capture_output=True, encoding="utf-8", errors="replace", timeout=5,
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            )
            data = json.loads(proc.stdout) if proc.stdout and proc.stdout.strip() else []
            if isinstance(data, dict):
                data = [data]
            for item in data:
                alias = str(item.get("InterfaceAlias") or "")
                ip = str(item.get("IPAddress") or "")
                state = str(item.get("AddressState") or "")
                prefix = int(item.get("PrefixLength") or 24)
                # AddressState is serialized as the enum number (4 = Preferred, 1 = Tentative).
                if str(state) not in ("Preferred", "4", "Preferred "):
                    continue
                if _VIRTUAL_ALIAS.search(alias):
                    continue
                try:
                    addr = ipaddress.ip_address(ip)
                except ValueError:
                    continue
                if addr.is_loopback or addr.is_link_local or not addr.is_private:
                    continue
                # Skip point-to-point TUN-style /30-/32 addresses.
                if prefix >= 30:
                    continue
                results.append((alias, ip))
        except Exception:
            pass
    if not results:
        try:
            for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
                ip = info[4][0]
                try:
                    addr = ipaddress.ip_address(ip)
                except ValueError:
                    continue
                if addr.is_loopback or addr.is_link_local or not addr.is_private:
                    continue
                if any(ip == existing for _, existing in results):
                    continue
                results.append(("", ip))
        except Exception:
            pass
    # Prefer classic home/office LAN ranges 192.168.x.x.
    results.sort(key=lambda pair: (0 if pair[1].startswith("192.168.") else 1, pair[0]))
    return results


def format_lan_hint() -> str:
    ips = detect_lan_ips()
    if not ips:
        return "本机 IP：未检测到"
    parts = [f"{ip}（{alias}）" if alias else ip for alias, ip in ips]
    return "本机 IP：" + " / ".join(parts)
