#!/usr/bin/env python3
"""Verify reflective-instantiation targets survived R8 in the final APK,
and that the notification listener is declared bindable by the system.

v1.1.0 crashed on open because R8 stripped WorkDatabase_Impl.<init>()
(Room instantiates it reflectively; room-runtime 2.6.1's consumer rule
keeps the class but not the constructor). This check fails the handoff
if that class of bug returns.

v1.0.0-v1.2.2 declared NotificationForwarderService exported="false".
The system (different uid) binds notification listeners, so permission
showed as granted yet onListenerConnected never fired and no phone
notification was ever forwarded. The manifest check below asserts
exported=true + BIND_NOTIFICATION_LISTENER_SERVICE permission + the
NotificationListenerService intent action in the final APK.

Usage: check_dex.py <apk> [dexdump-path] [aapt2-path]
Exit 0 = all present, 1 = something missing.
"""
import os
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

# Class descriptor -> required direct-method (name, type) pairs.
REQUIRED = {
    "Landroidx/work/impl/WorkDatabase_Impl;": [("<init>", "()V")],
    "Ldev/watchlink/app/KeepAliveWorker;": [
        ("<init>", "(Landroid/content/Context;Landroidx/work/WorkerParameters;)V")
    ],
    # Manifest components + App Startup initializers: class must exist.
    "Ldev/watchlink/app/WatchLinkApplication;": [],
    "Ldev/watchlink/app/MainActivity;": [],
    "Ldev/watchlink/app/WatchService;": [],
    "Ldev/watchlink/app/NotificationForwarderService;": [],
    "Ldev/watchlink/app/BootReceiver;": [],
    "Ldev/watchlink/app/RestartReceiver;": [],
    "Landroidx/startup/InitializationProvider;": [],
    "Landroidx/work/WorkManagerInitializer;": [],
}

LISTENER = "dev.watchlink.app.NotificationForwarderService"


def check_manifest(apk: str, aapt2: str) -> list:
    """Assert the listener service is system-bindable in the final APK."""
    out = subprocess.run(
        [aapt2, "dump", "xmltree", apk, "--file", "AndroidManifest.xml"],
        capture_output=True, text=True, check=True,
    ).stdout

    # Isolate the <service> element block for the listener: from its
    # android:name attribute line to the next sibling element at the
    # same or shallower indent. aapt2 indents attributes deeper than
    # their element and children deeper still.
    lines = out.splitlines()
    start = None
    for i, line in enumerate(lines):
        if f'android:name' in line and f'"{LISTENER}"' in line:
            start = i
            break
    if start is None:
        return [f"MANIFEST: {LISTENER} service not declared"]

    # Element indent = attribute indent minus one level (2 spaces in
    # aapt2 output); collect until a line dedents to element level.
    attr_indent = len(lines[start]) - len(lines[start].lstrip())
    block = []
    for line in lines[start:]:
        indent = len(line) - len(line.lstrip())
        if block and indent < attr_indent:
            break
        block.append(line)
    text = "\n".join(block)

    failures = []
    if not re.search(r"android:exported\([^)]*\)=true", text):
        failures.append(
            "MANIFEST: NotificationForwarderService exported is not true "
            "(system cannot bind the listener; permission granted but "
            "onListenerConnected never fires)"
        )
    if "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE" not in text:
        failures.append(
            "MANIFEST: NotificationForwarderService missing "
            "BIND_NOTIFICATION_LISTENER_SERVICE permission"
        )
    if "android.service.notification.NotificationListenerService" not in text:
        failures.append(
            "MANIFEST: NotificationForwarderService missing "
            "NotificationListenerService intent action"
        )
    return failures


def main() -> int:
    if len(sys.argv) < 2:
        print(__doc__)
        return 2
    apk = sys.argv[1]
    dexdump = sys.argv[2] if len(sys.argv) > 2 else "dexdump"
    aapt2 = (
        sys.argv[3] if len(sys.argv) > 3
        else os.environ.get("AAPT2") or shutil.which("aapt2") or "aapt2"
    )

    with tempfile.TemporaryDirectory() as tmp:
        with zipfile.ZipFile(apk) as z:
            dex_names = [n for n in z.namelist() if re.fullmatch(r"classes\d*\.dex", n)]
            for name in dex_names:
                z.extract(name, tmp)
        dump = ""
        for name in dex_names:
            out = subprocess.run(
                [dexdump, str(Path(tmp) / name)],
                capture_output=True, text=True, check=True,
            )
            dump += out.stdout

    # Split into per-class blocks keyed by descriptor.
    blocks = {}
    for block in re.split(r"\nClass #\d+", dump):
        m = re.search(r"Class descriptor\s+:\s+'([^']+)'", block)
        if m:
            blocks[m.group(1)] = block

    failures = []
    for descriptor, methods in REQUIRED.items():
        block = blocks.get(descriptor)
        if block is None:
            failures.append(f"MISSING CLASS {descriptor}")
            continue
        for name, typ in methods:
            # Direct methods section lists name/type pairs; require both
            # to appear adjacently in that section.
            direct = block.split("Virtual methods")[0]
            if not re.search(
                r"name\s+:\s+'" + re.escape(name) + r"'\s*\n\s+type\s+:\s+'"
                + re.escape(typ) + r"'",
                direct,
            ):
                failures.append(f"MISSING METHOD {descriptor} {name}{typ}")

    failures += check_manifest(apk, aapt2)

    if failures:
        print("DEX/MANIFEST CHECK FAILED:")
        for f in failures:
            print(" ", f)
        return 1
    print(
        f"DEX/MANIFEST CHECK OK: {len(REQUIRED)} classes + listener "
        f"declaration verified in {apk}"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
