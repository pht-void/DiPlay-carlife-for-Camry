#!/usr/bin/env python3
"""Rewrite the 2026 CarLife DEX for the packaged DiPlay runtime."""

from __future__ import annotations

import argparse
import re
import shutil
import struct
import zipfile
from pathlib import Path


MOVES = (
    ("androidx", "carlife/androidx", ("graphics/path/",)),
    ("android/support", "carlife/android/support", ()),
    ("kotlin", "carlife/kotlin", ()),
)

NAMESPACES = (
    ("androidx", "carlife/androidx", "carlife.androidx", "graphics/path/", "graphics\\.path\\."),
    ("android/support", "carlife/android/support", "carlife.android.support", None, None),
    ("kotlin", "carlife/kotlin", "carlife.kotlin", None, None),
)

MAIN_ACTIVITY_PATH = Path("com/muyetuge/carlifevehicle/activity/MainActivity.smali")
RESOURCE_TYPE_OFFSET = 0x7F
MAIN_ACTIVITY_THEME_ID = f"0x7f{0x0F + RESOURCE_TYPE_OFFSET:02x}0114"


def resource_counts(apk: Path) -> dict[int, int]:
    with zipfile.ZipFile(apk) as archive:
        table = archive.read("resources.arsc")
    _, size = struct.unpack_from("<HI", table, 2)
    offset = struct.unpack_from("<H", table, 2)[0]
    packages = []
    while offset < size:
        kind, _, chunk_size = struct.unpack_from("<HHI", table, offset)
        if kind == 0x0200:
            packages.append(table[offset:offset + chunk_size])
        offset += chunk_size
    if len(packages) != 1:
        raise ValueError(f"expected one resource package in {apk}, found {len(packages)}")
    package = packages[0]
    counts: dict[int, int] = {}
    offset = struct.unpack_from("<H", package, 2)[0]
    while offset < len(package):
        kind, _, chunk_size = struct.unpack_from("<HHI", package, offset)
        if kind == 0x0201:
            counts[package[offset + 8]] = struct.unpack_from("<I", package, offset + 12)[0]
        offset += chunk_size
    return counts


def move_tree(source: Path, destination: Path, excludes: tuple[str, ...]) -> None:
    if not source.exists():
        return
    for path in sorted(source.rglob("*")):
        if not path.is_file():
            continue
        relative = path.relative_to(source)
        if any(relative.as_posix().startswith(prefix) for prefix in excludes):
            continue
        target = destination / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.move(str(path), str(target))


def rewrite_namespaces(text: str) -> str:
    updated = text
    for path, shaded_path, shaded_dotted, path_exclude, dotted_exclude in NAMESPACES:
        dotted = path.replace("/", ".")
        path_tail = f"(?!{re.escape(path_exclude)})" if path_exclude else ""
        dotted_tail = f"(?!{dotted_exclude})" if dotted_exclude else ""
        pattern = re.compile(
            rf"L{re.escape(path)}/{path_tail}"
            rf"|{re.escape(path)}/{path_tail}"
            rf"|{re.escape(dotted)}\.{dotted_tail}"
        )

        def replace(match: re.Match[str]) -> str:
            value = match.group(0)
            if value.startswith("L"):
                return f"L{shaded_path}/"
            if value.startswith(path + "/"):
                return f"{shaded_path}/"
            return f"{shaded_dotted}."

        updated = pattern.sub(replace, updated)
    return updated


def inject_main_activity_theme(text: str) -> str:
    theme_call = (
        f"    const v0, {MAIN_ACTIVITY_THEME_ID}\n\n"
        "    invoke-virtual {p0, v0}, "
        "Lcom/muyetuge/carlifevehicle/activity/MainActivity;->setTheme(I)V\n\n"
    )
    if theme_call in text:
        return text
    header = ".method public final onCreate(Landroid/os/Bundle;)V"
    needle = f"{header}\n    .registers 5\n\n    .line 1\n"
    replacement = f"{header}\n    .registers 5\n\n{theme_call}    .line 1\n"
    if needle not in text:
        raise ValueError("MainActivity.onCreate layout changed; update the theme injection")
    return text.replace(needle, replacement, 1)


def fix_usb_permission(root: Path) -> None:
    scanner = root / "com/baidu/carlife/sdk/receiver/transport/aoa/UsbAccessoryScanner.smali"
    text = scanner.read_text(encoding="utf-8")
    start = text.index(".method private final requestPendingPermission()V")
    end = text.index(".end method", start)
    method = text[start:end]
    original = "invoke-static {v1, v3, v2, v3}, Landroid/app/PendingIntent;->getBroadcast"
    if method.count(original) != 1 or ".registers 5" not in method:
        raise ValueError("Unexpected CarLife USB permission method")
    method = method.replace(".registers 5", ".registers 6")
    mutable_flag = 0x02000000
    method = method.replace(original, f"""invoke-virtual {{v1}}, Landroid/content/Context;->getPackageName()Ljava/lang/String;
    move-result-object v4
    invoke-virtual {{v2, v4}}, Landroid/content/Intent;->setPackage(Ljava/lang/String;)Landroid/content/Intent;
    invoke-virtual {{v0}}, Landroid/hardware/usb/UsbDevice;->getDeviceId()I
    move-result v3
    const v4, {mutable_flag:#x}
    invoke-static {{v1, v3, v2, v4}}, Landroid/app/PendingIntent;->getBroadcast""")
    scanner.write_text(text[:start] + method + text[end:], encoding="utf-8")


def fix_usb_session(root: Path) -> None:
    def replace_once(text: str, marker: str, replacement: str) -> str:
        if text.count(marker) != 1:
            raise ValueError(f"Unexpected USB implementation at {marker}")
        return text.replace(marker, replacement)

    application = root / "com/muyetuge/carlifevehicle/application/MainApplication.smali"
    startup = application.read_text(encoding="utf-8")
    reset = startup.index("    if-eq v0, v4, :cond_167")
    resume = startup.index("    :cond_262", reset)
    if '->requestPermission(' not in startup[reset:resume] or '->openDevice(' not in startup[reset:resume]:
        raise ValueError("Unexpected startup USB reset block")
    startup = startup[:reset] + startup[resume:]

    directory = root / "com/baidu/carlife/sdk/receiver/transport/aoa"
    scanner = directory / "UsbAccessoryScanner.smali"
    text = scanner.read_text(encoding="utf-8")
    marker = "    if-nez v2, :cond_5a"
    guard = """
    iget-object v2, p0, Lcom/baidu/carlife/sdk/receiver/transport/aoa/UsbAccessoryScanner;->usbManager:Landroid/hardware/usb/UsbManager;
    invoke-static {v2, p1}, Lcom/shilapi/xcertplay/CarLifeUsbAttachActivity;->livePhone(Landroid/hardware/usb/UsbManager;Landroid/hardware/usb/UsbDevice;)Landroid/hardware/usb/UsbDevice;
    move-result-object p1
    check-cast p1, Landroid/hardware/usb/UsbDevice;
    if-eqz p1, :usb_refresh
    invoke-virtual {v2, p1}, Landroid/hardware/usb/UsbManager;->hasPermission(Landroid/hardware/usb/UsbDevice;)Z
    move-result v5
    if-nez v5, :usb_ready
    :usb_refresh
    iget-object v2, p0, Lcom/baidu/carlife/sdk/receiver/transport/aoa/UsbAccessoryScanner;->context:Lcom/baidu/carlife/sdk/CarLifeContext;
    invoke-interface {v2}, Lcom/baidu/carlife/sdk/CarLifeContext;->main()Landroid/os/Handler;
    move-result-object v2
    invoke-virtual {v2, p0}, Landroid/os/Handler;->removeCallbacks(Ljava/lang/Runnable;)V
    const-wide/16 v4, 0x15e
    invoke-virtual {v2, p0, v4, v5}, Landroid/os/Handler;->postDelayed(Ljava/lang/Runnable;J)Z
    return v3
    :usb_ready
    invoke-virtual {p1}, Landroid/hardware/usb/UsbDevice;->getDeviceName()Ljava/lang/String;
    move-result-object v5
    invoke-static {v1, v5}, Landroid/util/Log;->i(Ljava/lang/String;Ljava/lang/String;)I
"""
    text = replace_once(text, marker, marker + guard)
    pending = "    :cond_d9\n    new-instance v0, Ljava/lang/StringBuilder;"
    owner = "Lcom/baidu/carlife/sdk/receiver/transport/aoa/UsbAccessoryScanner;"
    bridge = "Lcom/shilapi/xcertplay/CarLifeUsbAttachActivity;"
    context = "Landroid/content/Context;"
    device = "Landroid/hardware/usb/UsbDevice;"
    callback = "Landroid/app/PendingIntent;"
    atomic = "Ljava/util/concurrent/atomic/AtomicBoolean;"
    manager = "Landroid/hardware/usb/UsbManager;"
    for register, temp, skip in (("p2", "v3", ":goto_103"), ("v6", "v7", ":goto_46")):
        storage = f"    invoke-direct {{p0, {register}}}, {owner}->isUsbStorageDevice({device})Z"
        text = replace_once(text, storage, f"""    iget-object {temp}, p0, {owner}->usbManager:{manager}
    invoke-static {{{temp}, {register}}}, {bridge}->livePhone({manager}{device}){device}
    move-result-object {register}
    if-eqz {register}, {skip}
{storage}""")
    poll = f"    iget-object v0, p0, {owner}->pendingPermissionDevices:Ljava/util/concurrent/LinkedBlockingQueue;"
    start = text.index(".method private final requestPendingPermission()V")
    end = text.index(".end method", start)
    method = replace_once(text[start:end], poll, "    :next_usb_device\n" + poll)
    check = "    if-eqz v0, :cond_21"
    method = replace_once(method, check, check + f"""
    iget-object v2, p0, {owner}->usbManager:{manager}
    invoke-static {{v2, v0}}, {bridge}->livePhone({manager}{device}){device}
    move-result-object v0
    if-eqz v0, :next_usb_device""")
    text = text[:start] + method + text[end:]
    result = '    :cond_64\n    const-string p1, "permission"'
    text = replace_once(text, result, f'''    :cond_64
    iget-object p1, p0, {owner}->usbManager:{manager}
    invoke-static {{p1, p2}}, {bridge}->acceptResult({manager}Landroid/content/Intent;)Z
    move-result p1
    if-eqz p1, :cond_80
    const-string p1, "permission"''')
    text = replace_once(text, f"    invoke-virtual {{v2, v0, v1}}, Landroid/hardware/usb/UsbManager;->requestPermission({device}{callback})V",
        f"""    iget-object v3, p0, {owner}->context:Lcom/baidu/carlife/sdk/CarLifeContext;
    invoke-interface {{v3}}, Lcom/baidu/carlife/sdk/CarLifeContext;->getApplicationContext(){context}
    move-result-object v3
    iget-object v4, p0, {owner}->isStopped:{atomic}
    invoke-static {{v3, v0, v1, v4}}, {bridge}->requestUsb({context}{device}{callback}{atomic})V""")
    scanner_text = replace_once(text, pending, f"""    :cond_d9
    iget-object v0, p0, {owner}->context:Lcom/baidu/carlife/sdk/CarLifeContext;
    invoke-interface {{v0}}, Lcom/baidu/carlife/sdk/CarLifeContext;->getApplicationContext(){context}
    move-result-object v0
    invoke-static {{p0, p2, v0}}, {bridge}->waitForSystemGrant(Landroid/content/BroadcastReceiver;{device}{context})Z
    move-result v0
    if-eqz v0, :usb_request_fallback
    return-void
    :usb_request_fallback
    new-instance v0, Ljava/lang/StringBuilder;""")

    communicator = directory / "UsbAccessoryCommunicator.smali"
    text = communicator.read_text(encoding="utf-8")
    reset = ".method private final resetUsbDevice()V"
    start = text.index(reset)
    body = text.index("\n", text.index("    .registers", start))
    text = text[:body] + """
    sget v0, Landroid/os/Build$VERSION;->SDK_INT:I
    const/16 v1, 0x1a
    if-ge v0, v1, :usb_reset_supported
    return-void
    :usb_reset_supported""" + text[body:]
    marker = "    iput-object v4, p0, Lcom/baidu/carlife/sdk/receiver/transport/aoa/UsbAccessoryCommunicator;->usbConnection:Landroid/hardware/usb/UsbDeviceConnection;"
    text = replace_once(text, marker, "    if-nez v4, :usb_opened\n    return v2\n    :usb_opened\n" + marker)
    timeout_pattern = r"const/4 (v5|v10), 0x0(?=(?:\s+(?:\.line \d+|const/4 v[38], 0x0))*\s+invoke-virtual/range .*;->bulkTransfer)"
    text, count = re.subn(timeout_pattern, r"const/16 \1, 0x2710", text)
    if count != 4:
        raise ValueError("Expected four USB bulk transfers")
    text = replace_once(text, "if-lez v2, :cond_51", "if-lez v2, :cond_71")
    text = replace_once(text, "if-eqz p1, :cond_25", "if-eqz v0, :cond_25\n    if-eqz p1, :cond_25")
    application.write_text(startup, encoding="utf-8")
    scanner.write_text(scanner_text, encoding="utf-8")
    communicator.write_text(text, encoding="utf-8")


def route_reconnect(root: Path) -> None:
    bridge = "Lcom/shilapi/xcertplay/CarLifeSession;"
    group = root / "com/baidu/carlife/sdk/receiver/transport/GroupedProtocolTransport.smali"
    manual = root / "b3/f0.smali"
    delayed = "invoke-interface {p1, v0, v1, v2}, Lcom/baidu/carlife/sdk/CarLifeContext;->postDelayed(Ljava/lang/Runnable;J)V"
    connect = ".method public final connect()V\n    .registers 3\n"
    disconnect = "invoke-interface {v0}, Lcom/baidu/carlife/sdk/receiver/CarLifeReceiver;->disconnect()V"
    for path, original, replacement in (
        (group, delayed, "invoke-static {v0}, " + bridge + "->schedule(Ljava/lang/Runnable;)V"),
        (group, connect, connect + "\n    invoke-static {}, " + bridge + "->allowed()Z\n"
         "    move-result v0\n    if-nez v0, :diplay_connect\n    return-void\n    :diplay_connect\n"),
        (manual, disconnect, "invoke-static {}, " + bridge + "->manualDisconnect()V\n    " + disconnect),
    ):
        text = path.read_text(encoding="utf-8")
        if text.count(original) != 1:
            raise ValueError(f"Unexpected CarLife connection code in {path}")
        path.write_text(text.replace(original, replacement), encoding="utf-8")


def route_direct(root: Path) -> None:
    sdk = root / "com/baidu/carlife/sdk"
    instant = sdk / "receiver/transport/instant"
    communicator = sdk / "internal/transport/communicator/BluetoothCommunicator.smali"
    setup = instant / "InstantConnectionSetup.smali"
    manager = instant / "WifiDirectManager.smali"
    bridge = "Lcom/shilapi/xcertplay/CarLifeDirect;"
    discovery = instant / "BluetoothDeviceDiscover.smali"
    code = discovery.read_text(encoding="utf-8")
    check = "    if-eqz v10, :cond_e7"
    if code.count(check) != 1:
        raise ValueError("Unexpected CarLife bonded device filter")
    code = code.replace(check, f"""    if-nez v10, :diplay_candidate
    move-object v10, v9
    check-cast v10, Landroid/bluetooth/BluetoothDevice;
    invoke-static {{p0, v10}}, {bridge}->retryBonded(Ljava/lang/Object;Landroid/bluetooth/BluetoothDevice;)Z
    move-result v10
{check}
    :diplay_candidate""")
    discovery.write_text(code, encoding="utf-8")
    bluetooth = "Landroid/bluetooth/BluetoothSocket;"
    transport = "Lcom/baidu/carlife/sdk/internal/transport/communicator/BluetoothCommunicator;"
    direct = "Lcom/baidu/carlife/sdk/receiver/transport/instant/WifiDirectManager;"
    channel = "Landroid/net/wifi/p2p/WifiP2pManager$Channel;"
    target = "invoke-virtual {p1, p2}, " + transport + "->write(Lcom/baidu/carlife/sdk/internal/protocol/CarLifeMessage;)V"
    source = setup.read_text(encoding="utf-8")
    start = source.index(".method private final handleTargetInfoRequest(")
    end = source.index(".end method", start)
    body = source[start:end]
    if body.count(target) != 1 or "->diPlaySocket" in body:
        raise ValueError("Unexpected CarLife direct handshake")
    hook = f"""
    invoke-virtual {{p1}}, {transport}->diPlaySocket(){bluetooth}
    move-result-object v0
    iget-object v1, p0, Lcom/baidu/carlife/sdk/receiver/transport/instant/InstantConnectionSetup;->wifiDirectManager:{direct}
    invoke-virtual {{v1}}, {direct}->diPlayChannel(){channel}
    move-result-object v1
    invoke-static {{v0, v1}}, {bridge}->handshake({bluetooth}{channel})V
"""
    setup.write_text(source[:start] + body.replace(target, target + hook) + source[end:], encoding="utf-8")
    for path, owner, field, kind, getter in (
        (communicator, transport, "socket", bluetooth, "diPlaySocket"),
        (manager, direct, "channel", channel, "diPlayChannel"),
    ):
        source = path.read_text(encoding="utf-8")
        if f"->{field}:{kind}" not in source:
            raise ValueError(f"Missing {field} in {path}")
        source += f"""
.method public final {getter}(){kind}
    .registers 2
    iget-object v0, p0, {owner}->{field}:{kind}
    return-object v0
.end method
"""
        path.write_text(source, encoding="utf-8")


def guard_direct_lifecycle(code: str, owner: str, signature: str, terminate: bool = False,
                           cleanup: str = "") -> str:
    pattern = re.compile(re.escape(signature) + r"\n    \.registers (\d+)\n")
    matches = list(pattern.finditer(code))
    if len(matches) != 1:
        raise ValueError(f"Unexpected direct lifecycle method: {signature}")
    marker = matches[0]
    if int(marker.group(1)) < 2:
        raise ValueError(f"Missing local register for direct lifecycle method: {signature}")
    guard = f"""
    iget-boolean v0, p0, {owner}->diPlayTerminated:Z
    if-eqz v0, :diplay_direct_active
    return-void
    :diplay_direct_active
"""
    if terminate:
        guard += f"    const/4 v0, 0x1\n    iput-boolean v0, p0, {owner}->diPlayTerminated:Z\n"
    return code[:marker.end()] + guard + cleanup + code[marker.end():]


def route_direct_cleanup(root: Path) -> None:
    directory = root / "com/baidu/carlife/sdk/receiver/transport/instant"
    manager = directory / "WifiDirectManager.smali"
    task = directory / "WifiDirectDiscoverableTask.smali"
    setup = directory / "InstantConnectionSetup.smali"
    manager_owner = "Lcom/baidu/carlife/sdk/receiver/transport/instant/WifiDirectManager;"
    task_owner = "Lcom/baidu/carlife/sdk/receiver/transport/instant/WifiDirectDiscoverableTask;"
    context = "Lcom/baidu/carlife/sdk/CarLifeContext;"
    manager_code = manager.read_text(encoding="utf-8")
    task_code = task.read_text(encoding="utf-8")
    setup_code = setup.read_text(encoding="utf-8")
    field = ".field private volatile diPlayTerminated:Z\n\n"
    for source in (manager_code, task_code):
        if "diPlayTerminated" in source:
            raise ValueError("Direct lifecycle already rewritten")
    def add_field(source: str, marker: str) -> str:
        if source.count(marker) != 1:
            raise ValueError(f"Unexpected direct lifecycle field: {marker}")
        return source.replace(marker, field + marker)

    manager_code = add_field(manager_code, ".field private final context:" + context)
    task_code = add_field(task_code, ".field private final channel:Landroid/net/wifi/p2p/WifiP2pManager$Channel;")
    for signature in (
        ".method public final discoverable()V",
        ".method public onReceive(Landroid/content/Context;Landroid/content/Intent;)V",
        ".method private static final _init_$lambda$0(" + manager_owner +
            "Landroid/net/wifi/p2p/WifiP2pInfo;)V",
    ):
        manager_code = guard_direct_lifecycle(manager_code, manager_owner, signature)
    cleanup = f"""
    const/4 v0, 0x0
    iput-boolean v0, p0, {manager_owner}->isConnected:Z
    :diplay_unregister_start
    iget-object v0, p0, {manager_owner}->context:{context}
    invoke-interface {{v0}}, {context}->getApplicationContext()Landroid/content/Context;
    move-result-object v0
    invoke-virtual {{v0, p0}}, Landroid/content/Context;->unregisterReceiver(Landroid/content/BroadcastReceiver;)V
    :diplay_unregister_end
    goto :diplay_unregistered
    .catch Ljava/lang/IllegalArgumentException; {{:diplay_unregister_start .. :diplay_unregister_end}} :diplay_unregister_missing
    :diplay_unregister_missing
    move-exception v0
    :diplay_unregistered
"""
    manager_code = guard_direct_lifecycle(manager_code, manager_owner,
        ".method public final terminate()V", terminate=True, cleanup=cleanup)
    for signature in (
        ".method public final discoverable()V",
        ".method public onFailure(I)V",
        ".method private static final mDiscoverPeers$lambda$0(" + task_owner + ")V",
    ):
        task_code = guard_direct_lifecycle(task_code, task_owner, signature)
    task_code = guard_direct_lifecycle(task_code, task_owner,
        ".method public final terminate()V", terminate=True)
    manager_code += f"""
.method public final diPlayForReconnect(){manager_owner}
    .registers 4
    iget-boolean v0, p0, {manager_owner}->diPlayTerminated:Z
    if-nez v0, :diplay_replace_direct
    return-object p0
    :diplay_replace_direct
    iget-object v0, p0, {manager_owner}->context:{context}
    iget-object v1, p0, {manager_owner}->callbacks:Lcom/baidu/carlife/sdk/receiver/transport/instant/WifiDirectManager$Callbacks;
    new-instance v2, {manager_owner}
    invoke-direct {{v2, v0, v1}}, {manager_owner}-><init>({context}Lcom/baidu/carlife/sdk/receiver/transport/instant/WifiDirectManager$Callbacks;)V
    return-object v2
.end method
"""
    setup_field = ".field private final wifiDirectManager:" + manager_owner
    if setup_code.count(setup_field) != 1:
        raise ValueError("Unexpected direct setup manager field")
    setup_code = setup_code.replace(setup_field, setup_field.replace("private final", "private volatile"))
    setup_start = ".method public final connect()V\n    .registers 2\n"
    if setup_code.count(setup_start) != 1:
        raise ValueError("Unexpected direct setup connect method")
    setup_owner = "Lcom/baidu/carlife/sdk/receiver/transport/instant/InstantConnectionSetup;"
    setup_code = setup_code.replace(setup_start, setup_start + f"""
    iget-object v0, p0, {setup_owner}->wifiDirectManager:{manager_owner}
    invoke-virtual {{v0}}, {manager_owner}->diPlayForReconnect(){manager_owner}
    move-result-object v0
    iput-object v0, p0, {setup_owner}->wifiDirectManager:{manager_owner}
""")
    manager.write_text(manager_code, encoding="utf-8")
    task.write_text(task_code, encoding="utf-8")
    setup.write_text(setup_code, encoding="utf-8")


def continue_bonded_discovery(code: str) -> str:
    call = "invoke-direct {p0, v9}, Lcom/baidu/carlife/sdk/receiver/transport/instant/BluetoothDeviceDiscover;->connect("
    if code.count(call) != 1:
        raise ValueError("Unexpected CarLife bonded device connect call")
    index = code.index(call)
    loop = code.rindex("    :goto_", 0, index)
    label = code[loop:code.index("\n", loop)].strip()
    if "invoke-interface {v0}, Ljava/util/Iterator;->hasNext()Z" not in code[loop:index]:
        raise ValueError("Unexpected CarLife bonded device iterator")
    result = "    move-result-object v3"
    end = code.index(result, index) + len(result)
    return code[:end] + f"\n    if-eqz v3, {label}" + code[end:]


def route_direct_datagram(root: Path) -> None:
    path = root / "com/baidu/carlife/sdk/receiver/transport/instant/InstantConnectionSetup.smali"
    source = path.read_text(encoding="utf-8")
    owner = "Lcom/baidu/carlife/sdk/receiver/transport/instant/InstantConnectionSetup;"
    manager = "Lcom/baidu/carlife/sdk/receiver/transport/instant/WifiDirectManager;"
    channel = "Landroid/net/wifi/p2p/WifiP2pManager$Channel;"
    bridge = "Lcom/shilapi/xcertplay/CarLifeDirectDatagram;"
    marker = f"    iput-object v0, p0, {owner}->wifiDirectManager:{manager}\n"
    connect = source.index(".method public final connect()V")
    end = source.index(".end method", connect)
    body = source[connect:end]
    if body.count(marker) != 1 or bridge in source:
        raise ValueError("Unexpected direct datagram lifecycle")
    hook = f"    invoke-virtual {{v0}}, {manager}->diPlayChannel(){channel}\n    move-result-object v0\n    invoke-static {{p0, v0}}, {bridge}->start(Ljava/lang/Object;{channel})V\n"
    source = source[:connect] + body.replace(marker, marker + hook) + source[end:]
    marker = ".method public final terminate()V\n    .registers 2\n"
    if source.count(marker) != 1:
        raise ValueError("Unexpected direct datagram terminate method")
    path.write_text(source.replace(marker, marker + f"    invoke-static {{p0}}, {bridge}->stop(Ljava/lang/Object;)V\n"), encoding="utf-8")


def route_direct_invites(root: Path) -> None:
    bridge = "Lcom/shilapi/xcertplay/CarLifeDirect;"
    discovery = root / "com/baidu/carlife/sdk/receiver/transport/instant/BluetoothDeviceDiscover.smali"
    selector = root / "m7/l.smali"
    connect = ".method private final connect(Landroid/bluetooth/BluetoothDevice;)Landroid/bluetooth/BluetoothSocket;\n    .registers 3"
    select = "    invoke-interface {v0, v4}, Lcom/baidu/carlife/sdk/receiver/CarLifeReceiver;->setConnectType(I)V"
    code = discovery.read_text(encoding="utf-8")
    callback = selector.read_text(encoding="utf-8")
    if code.count(connect) != 1 or "->allowInvite(" in code:
        raise ValueError("Unexpected CarLife Bluetooth connect entry")
    if callback.count(select) != 1 or "->selected(I)V" in callback:
        raise ValueError("Unexpected CarLife mode selection callback")
    guard = f"""
    invoke-static {{p0, p1}}, {bridge}->allowInvite(Ljava/lang/Object;Landroid/bluetooth/BluetoothDevice;)Z
    move-result v0
    if-nez v0, :diplay_invite
    const/4 v0, 0x0
    return-object v0
    :diplay_invite"""
    notify = f"    invoke-static {{v4}}, {bridge}->selected(I)V\n"
    code = continue_bonded_discovery(code)
    discovery.write_text(code.replace(connect, connect + guard), encoding="utf-8")
    selector.write_text(callback.replace(select, notify + select), encoding="utf-8")


def route_direct_bluetooth(root: Path) -> None:
    path = root / "com/baidu/carlife/sdk/receiver/transport/instant/BluetoothDeviceDiscover.smali"
    source = path.read_text(encoding="utf-8")
    marker = ".method private final connect(Landroid/bluetooth/BluetoothDevice;)Landroid/bluetooth/BluetoothSocket;"
    if source.count(marker) != 1 or "->connectBluetooth(" in source:
        raise ValueError("Unexpected CarLife RFCOMM connect method")
    start = source.index(marker)
    end = source.index(".end method", start) + len(".end method")
    body = source[start:end]
    if body.count("->allowInvite(") != 1 or body.count("->connect()V") != 1:
        raise ValueError("Unexpected CarLife RFCOMM invitation routing")
    uuid = re.search(r'const-string v0, "([0-9a-fA-F-]{36})"', body)
    if uuid is None:
        raise ValueError("Missing CarLife RFCOMM service UUID")
    replacement = marker + f'''
    .registers 3
    const-string v0, "{uuid.group(1)}"
    invoke-static {{v0}}, Ljava/util/UUID;->fromString(Ljava/lang/String;)Ljava/util/UUID;
    move-result-object v0
    invoke-static {{p0, p1, v0}}, Lcom/shilapi/xcertplay/CarLifeDirect;->connectBluetooth(Ljava/lang/Object;Landroid/bluetooth/BluetoothDevice;Ljava/util/UUID;)Landroid/bluetooth/BluetoothSocket;
    move-result-object v0
    return-object v0
.end method'''
    path.write_text(source[:start] + replacement + source[end:], encoding="utf-8")


def route_direct_ble(root: Path) -> None:
    path = root / "m7/g.smali"
    source = path.read_text(encoding="utf-8")
    method = ".method public static a()V\n    .registers 21\n"
    if source.count(method) != 1:
        raise ValueError("Unexpected CarLife BLE entry")
    start = source.index(method) + len(method)
    end = source.index(".end method", start)
    body = source[start:end]
    advertiser = "Landroid/bluetooth/le/BluetoothLeAdvertiser;->"
    if any(body.count(advertiser + name) != 1 for name in ("startAdvertising(", "stopAdvertising(")):
        raise ValueError("Unexpected CarLife BLE lifecycle")
    redirect = "    invoke-static {}, Lcom/shilapi/xcertplay/CarLifeBle;->refresh()V\n    return-void\n"
    path.write_text(source[:start] + redirect + source[end:], encoding="utf-8")


def route_projection(root: Path) -> None:
    decoder = root / "f8/d.smali"
    source = decoder.read_text(encoding="utf-8")
    clear = "    iput-object v1, p0, Lf8/d;->d:Landroid/view/Surface;"
    if source.count(clear) != 1:
        raise ValueError("Unexpected CarLife video surface cleanup")
    retain_live_surface = """    iget-object v0, p0, Lf8/d;->d:Landroid/view/Surface;
    if-eqz v0, :diplay_surface_done
    invoke-virtual {v0}, Landroid/view/Surface;->isValid()Z
    move-result v0
    if-nez v0, :diplay_surface_done
    iput-object v1, p0, Lf8/d;->d:Landroid/view/Surface;
    :diplay_surface_done"""
    decoder.write_text(source.replace(clear, retain_live_surface), encoding="utf-8")
    home = root / "l8/c.smali"
    source = home.read_text(encoding="utf-8")
    method = ".method public static d()V\n    .registers 3\n"
    if source.count(method) != 1 or '"android.intent.category.HOME"' not in source.split(method)[1].split('.end method')[0]:
        raise ValueError("Unexpected CarLife home action")
    guard = """
    invoke-static {}, Lcom/shilapi/xcertplay/CarLifeSession;->recovering()Z
    move-result v0
    if-eqz v0, :diplay_home
    return-void
    :diplay_home
"""
    home.write_text(source.replace(method, method + guard), encoding="utf-8")
    page = root / "o7/a.smali"
    source = page.read_text(encoding="utf-8")
    background = "invoke-virtual {p1, v1}, Landroid/app/Activity;->moveTaskToBack(Z)Z"
    if source.count(background) != 1:
        raise ValueError("Unexpected CarLife background transition")
    hook = "invoke-static {p1, v1}, Lcom/shilapi/xcertplay/CarLifeSession;->backgroundIfIdle(Landroid/app/Activity;Z)V"
    page.write_text(source.replace(background, hook), encoding="utf-8")


def route_audio(root: Path) -> None:
    bridge = "Lcom/shilapi/xcertplay/CarLifeAudio;"

    def inject(file: str, marker: str, instructions: str) -> None:
        path = root / file
        text = path.read_text(encoding="utf-8")
        if text.count(marker) != 1:
            raise ValueError(f"Unexpected audio callback in {file}: {marker}")
        path.write_text(text.replace(marker, marker + "\n    " + instructions), encoding="utf-8")

    inject("i7/e.smali", "const/16 v8, 0x18",
           "iget v0, p1, Li7/f;->a:I\n"
           f"    invoke-static {{v0}}, {bridge}->stream(I)I\n"
           "    move-result v0\n    if-ltz v0, :diplay_original_route\n"
           "    move v5, v0\n    const/4 v6, 0x1\n    :diplay_original_route")
    inject("i7/f.smali", "invoke-virtual {v3}, Landroid/media/AudioTrack;->play()V",
           "iget v3, p0, Li7/f;->a:I\n"
           f"    invoke-static {{v3}}, {bridge}->started(I)V")
    inject("i7/f.smali", ".method public final d()V\n    .registers 6",
           "iget v0, p0, Li7/f;->a:I\n"
           f"    invoke-static {{v0}}, {bridge}->ended(I)V")
    for module, channel, registers in (("c", 3, 13), ("d", 4, 5), ("e", 5, 5)):
        inject(f"h7/{module}.smali", f".method public final onAudioFocusChange(I)V\n    .registers {registers}",
               f"const/4 v0, {channel}\n    invoke-static {{v0, p1}}, {bridge}->focus(II)V")
    inject("i7/h.smali", "check-cast p2, Lcom/baidu/carlife/protobuf/CarlifeMediaInfoProto$CarlifeMediaInfo;",
           f"invoke-static {{p2}}, {bridge}->metadata(Ljava/lang/Object;)V")
    inject("i7/h.smali", "check-cast p1, Lcom/baidu/carlife/protobuf/CarlifeMediaProgressBarProto$CarlifeMediaProgressBar;",
           f"invoke-static {{p1}}, {bridge}->progress(Ljava/lang/Object;)V")
    inject("i7/h.smali", ".line 50\n    move-result v0",
           f"invoke-static {{v0}}, {bridge}->service(I)V")


def route_navigation(root: Path) -> None:
    path = root / "com/baidu/carlife/sdk/internal/CarLifeContextImpl.smali"
    text = path.read_text(encoding="utf-8")
    message = "Lcom/baidu/carlife/sdk/internal/protocol/CarLifeMessage;"
    marker = (".method public declared-synchronized onReceiveMessage("
              f"Lcom/baidu/carlife/sdk/CarLifeContext;{message})Z\n    .registers 6\n")
    if text.count(marker) != 1:
        raise ValueError("Unexpected CarLife navigation dispatch layout")
    hook = (
        f"\n    invoke-virtual {{p2}}, {message}->getServiceType()I\n"
        "    move-result v0\n    const v1, 0x10030\n"
        "    if-ne v0, v1, :diplay_nav_done\n"
        "    invoke-static {p2}, Lcom/shilapi/xcertplay/CarLifeNavigation;->receive(Ljava/lang/Object;)V\n"
        "    :diplay_nav_done\n"
    )
    path.write_text(text.replace(marker, marker + hook), encoding="utf-8")


def isolate_services(root: Path) -> None:
    directory = root / "com/muyetuge/carlifevehicle/service"
    for name, registers in (("MainService", 7), ("BaseService", 9)):
        path = directory / f"{name}.smali"
        code = path.read_text(encoding="utf-8")
        entry = f".method public final onStartCommand(Landroid/content/Intent;II)I\n    .registers {registers}"
        if code.count(entry) != 1 or ":diplay_service" in code:
            raise ValueError(f"Unexpected {name} start command")
        guard = """
    invoke-static {p0}, Lcom/shilapi/xcertplay/CarLifeSession;->serviceAllowed(Landroid/content/Context;)Z
    move-result v0
    if-nez v0, :diplay_service
    invoke-virtual {p0, p3}, Landroid/app/Service;->stopSelf(I)V
    const/4 v0, 0x2
    return v0
    :diplay_service"""
        if name == "MainService":
            guard += """
    invoke-static {}, Lcom/shilapi/xcertplay/CarLifeSession;->serviceMayConnect()Z
    move-result v0
    if-nez v0, :diplay_connect
    const/4 v0, 0x2
    return v0
    :diplay_connect"""
        path.write_text(code.replace(entry, entry + guard), encoding="utf-8")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--source-apk", required=True, type=Path)
    parser.add_argument("smali_dirs", nargs="+", type=Path)
    args = parser.parse_args()

    counts = resource_counts(args.source_apk)
    resource_pattern = re.compile(r"(?<!-)0x7f([0-9a-fA-F]{2})([0-9a-fA-F]{4})")
    rewritten_ids = 0
    rewritten_files = 0

    for root in args.smali_dirs:
        for excluded in ("bin/mt/signature", "org/lsposed"):
            path = root / excluded
            if path.exists():
                shutil.rmtree(path)
        for old, new, excludes in MOVES:
            move_tree(root / old, root / new, excludes)

        for path in root.rglob("*"):
            if not path.is_file():
                continue
            text = path.read_text(encoding="utf-8", errors="surrogateescape")
            updated = rewrite_namespaces(text)

            def replace_id(match: re.Match[str]) -> str:
                nonlocal rewritten_ids
                type_id = int(match.group(1), 16)
                entry_id = int(match.group(2), 16)
                if entry_id < counts.get(type_id, 0):
                    mapped_type = type_id + RESOURCE_TYPE_OFFSET
                    if mapped_type > 0xFF:
                        raise ValueError(f"resource type {type_id:#x} cannot be relocated")
                    rewritten_ids += 1
                    return f"0x7f{mapped_type:02x}{match.group(2)}"
                return match.group(0)

            updated = resource_pattern.sub(replace_id, updated)
            if path.relative_to(root) == MAIN_ACTIVITY_PATH:
                updated = inject_main_activity_theme(updated)
            if updated != text:
                path.write_text(updated, encoding="utf-8", errors="surrogateescape")
                rewritten_files += 1
        isolate_services(root)
        fix_usb_permission(root)
        fix_usb_session(root)
        route_reconnect(root)
        route_direct(root)
        route_direct_cleanup(root)
        route_direct_datagram(root)
        route_direct_invites(root)
        route_direct_bluetooth(root)
        route_direct_ble(root)
        route_projection(root)
        route_audio(root)
        route_navigation(root)

    print(f"rewrote {rewritten_files} smali files and {rewritten_ids} resource IDs")


if __name__ == "__main__":
    main()
