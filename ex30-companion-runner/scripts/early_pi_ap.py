#!/usr/bin/python3
"""Opt-in, single-boot trial for the existing NetworkManager Pi AP.

Run with sudo python3 -I scripts/early_pi_ap.py arm (or remove). No radio
changes on installation. Only root-owned, fixed files run at boot.
"""
import os
from pathlib import Path
import re
import subprocess
import sys
import time

NAME = "ex30-early-ap.service"
UNIT = Path("/etc/systemd/system") / NAME
HELPER = Path("/usr/local/libexec/ex30-early-ap.py")
ARMED = Path("/var/lib/ex30-early-ap.once")
BOOT_ID = Path("/proc/sys/kernel/random/boot_id")
PROFILE = "ex30-pi-ap"
DEVICE = "wlan0"
NM = "/usr/bin/nmcli"
CONFIG = f"""[Unit]
Description=EX30 one-boot early AP trial
After=NetworkManager.service
ConditionPathExists={ARMED}

[Service]
Type=exec
RuntimeMaxSec=15
ExecStart=/usr/bin/python3 -I {HELPER} run
NoNewPrivileges=yes
PrivateTmp=yes
ProtectHome=yes
ProtectSystem=full
UMask=0077

[Install]
WantedBy=multi-user.target
"""


def nm(*args):
    return subprocess.run([NM, *args], stdin=subprocess.DEVNULL,
                          stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                          env={"LC_ALL": "C", "PATH": "/usr/bin:/bin"}, text=True,
                          check=True, timeout=3).stdout.strip()


def profile():
    # Reject ambiguous names, renamed profiles, client modes and disabled autoconnect.
    fields = nm("-g", "connection.uuid,connection.interface-name,connection.autoconnect,"
                "802-11-wireless.mode,802-11-wireless-security.key-mgmt,ipv4.method",
                "connection", "show", "id", PROFILE).splitlines()
    if (len(fields) != 6 or not re.fullmatch(r"[0-9a-fA-F-]{36}", fields[0])
            or fields[1:] != [DEVICE, "yes", "ap", "wpa-psk", "shared"]):
        raise ValueError("Expected one auto-connect WPA-PSK shared Pi AP on wlan0")
    return fields[0]


def attempt(expected):
    # NetworkManager owns device initialization. Only try to skip its
    # autoconnect delay. Never deliberately preempt an active/activating link.
    deadline = min(45.0, time.monotonic() + 6)
    if time.monotonic() >= deadline or profile() != expected or nm("radio", "wifi") != "enabled":
        return "skipped"
    while time.monotonic() < deadline:
        try:
            state = nm("-g", "GENERAL.STATE", "device", "show", DEVICE).split()
        except subprocess.CalledProcessError:
            state = []  # wlan0 may not have appeared yet
        if state and state[0] == "30":  # NM_DEVICE_STATE_DISCONNECTED
            if time.monotonic() >= deadline:
                break
            nm("--wait", "0", "connection", "up", "uuid", expected, "ifname", DEVICE)
            return "requested"
        if state and state[0] != "20":  # only wait through UNAVAILABLE
            return "busy"
        time.sleep(0.25)
    return "timeout"


def trial():
    boot, expected = ARMED.read_text().split()
    if boot == BOOT_ID.read_text().strip():
        return "current boot"
    ARMED.unlink()  # Consume before querying the radio, even if an attempt fails.
    return attempt(expected)


def owned_regular(path):
    return path.is_file() and path.stat().st_uid == 0


def own(path, contents):
    if path.is_symlink() or (path.exists() and (
            not owned_regular(path) or path.read_bytes() != contents)):
        raise ValueError(f"Refusing to replace or remove unrelated file {path}")


def configure(arm):
    files = [(HELPER, Path(__file__).read_bytes()), (UNIT, CONFIG.encode())]
    for path, data in files:
        own(path, data)
    if ARMED.is_symlink() or (ARMED.exists() and (
            not owned_regular(ARMED) or
            not re.fullmatch(r"[0-9a-f-]{36} [0-9a-fA-F-]{36}\n", ARMED.read_text()))):
        raise ValueError("Unexpected trial marker")
    if arm:
        uuid = profile()
        if ARMED.exists():
            raise ValueError("Trial already armed. Remove it first.")
        HELPER.parent.mkdir(mode=0o755, exist_ok=True)
        for path, data in files:
            if not path.exists():
                with path.open("xb") as output:
                    output.write(data)
                path.chmod(0o644)
        subprocess.run(["/usr/bin/systemctl", "enable", NAME], check=True)
        with ARMED.open("x") as marker:
            marker.write(f"{BOOT_ID.read_text().strip()} {uuid}\n")
        print("Armed for next boot only. No network change now.")
    else:
        ARMED.unlink(missing_ok=True)
        if UNIT.exists():
            subprocess.run(["/usr/bin/systemctl", "disable", NAME], check=True)
        for path, _ in files:
            path.unlink(missing_ok=True)
        subprocess.run(["/usr/bin/systemctl", "daemon-reload"], check=True)
        print("Trial removed. No network change.")


def main(args):
    if os.geteuid() != 0 or args not in (["arm"], ["remove"], ["run"]):
        raise ValueError("Usage: sudo /usr/bin/python3 -I scripts/early_pi_ap.py arm|remove")
    os.umask(0o022)
    if args == ["run"]:
        print("EX30 early AP trial", trial())
    else:
        configure(args == ["arm"])


if __name__ == "__main__":
    try:
        main(sys.argv[1:])
    except (OSError, ValueError, subprocess.SubprocessError) as error:
        # Do not log actual identifiers, nmcli output or partial commands.
        sys.exit(str(error) if isinstance(error, ValueError) else
                 "EX30 early AP trial failed (" + type(error).__name__ + ")")
