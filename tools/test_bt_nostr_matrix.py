#!/usr/bin/env python3
"""
Automated Bidirectional Bluetooth & Nostr Matrix Test Runner
Tests messaging, mutual replies, and UI chat routing logs between Samsung and Pixel across various BT & Network states.
"""

import argparse
import io
import json
import os
import subprocess
import sys
import time
from datetime import datetime

# Ensure utf-8 output on Windows consoles
if sys.platform == "win32":
    sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", errors="replace")
    sys.stderr = io.TextIOWrapper(sys.stderr.buffer, encoding="utf-8", errors="replace")

TAG = "BT-Nostr-Matrix"

# Physical device default identities
DEFAULT_SAMSUNG = "RZCR906MGLJ"
DEFAULT_PIXEL = "93WAY0H9SQ"

PEER_IDS = {
    DEFAULT_SAMSUNG: "5ecc7095600dafbe",
    DEFAULT_PIXEL: "86723f4fcd977df2"
}

EMAILS = {
    DEFAULT_SAMSUNG: "varundabke@gmail.com",
    DEFAULT_PIXEL: "varunautomation9@gmail.com"
}


def run_adb(serial: str, args: list, timeout: int = 30) -> str:
    cmd = ["adb", "-s", serial] + args
    try:
        res = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
        return res.stdout.strip()
    except subprocess.TimeoutExpired:
        print(f"[{serial}] ADB command timed out: {' '.join(cmd)}")
        return ""
    except Exception as e:
        print(f"[{serial}] ADB error: {e}")
        return ""


def set_bluetooth(serial: str, enable: bool):
    state_str = "enable" if enable else "disable"
    print(f"[{serial}] Setting Bluetooth -> {state_str.upper()}...")
    run_adb(serial, ["shell", "svc", "bluetooth", state_str])
    run_adb(serial, ["shell", "cmd", "bluetooth_manager", state_str])
    # Also inform TestHook
    send_testhook(serial, "ble", {"enabled": "true" if enable else "false"})
    time.sleep(2)


def set_wifi(serial: str, enable: bool):
    state_str = "enable" if enable else "disable"
    print(f"[{serial}] Setting Wi-Fi -> {state_str.upper()}...")
    run_adb(serial, ["shell", "svc", "wifi", state_str])
    time.sleep(2)


def set_airplane_mode(serial: str, enable: bool):
    state_str = "enable" if enable else "disable"
    print(f"[{serial}] Setting Airplane Mode -> {state_str.upper()}...")
    run_adb(serial, ["shell", "cmd", "connectivity", "airplane-mode", state_str])
    time.sleep(2)


def set_mobile_data(serial: str, enable: bool):
    state_str = "enable" if enable else "disable"
    print(f"[{serial}] Setting Mobile Data -> {state_str.upper()}...")
    run_adb(serial, ["shell", "svc", "data", state_str])
    time.sleep(1)


def restart_app(serial: str):
    print(f"[{serial}] Relaunching app fresh...")
    run_adb(serial, ["shell", "am", "force-stop", "com.suntech.kedarhillchat"])
    time.sleep(1)
    run_adb(serial, ["shell", "am", "start", "-n", "com.suntech.kedarhillchat/com.bitchat.android.MainActivity"])
    time.sleep(3)


def send_testhook(serial: str, cmd: str, extras: dict = None, timeout_ms: int = 30000) -> dict:
    cmd_id = f"test-{int(time.time() * 1000)}-{os.urandom(2).hex()}"
    args = [
        "shell", "am", "broadcast",
        "-a", "com.bitchat.droid.TEST_HOOK",
        "-n", "com.suntech.kedarhillchat/com.bitchat.android.testhook.TestHookReceiver",
        "--es", "cmd", cmd,
        "--es", "id", cmd_id,
        "--el", "overall_timeout_ms", str(timeout_ms)
    ]
    if extras:
        for k, v in extras.items():
            if isinstance(v, bool):
                args.extend(["--ez", k, "true" if v else "false"])
            elif isinstance(v, int):
                args.extend(["--ei", k, str(v)])
            elif isinstance(v, float):
                args.extend(["--ef", k, str(v)])
            else:
                safe_val = str(v).replace("'", "")
                args.extend(["--es", k, f"'{safe_val}'"])
    
    run_adb(serial, args)
    
    # Wait for result file
    deadline = time.time() + (timeout_ms / 1000.0) + 5
    result_path = f"cache/testhook/results/{cmd_id}.json"
    while time.time() < deadline:
        content = run_adb(serial, ["shell", "run-as", "com.suntech.kedarhillchat", "cat", result_path])
        if content and content.startswith("{") and content.endswith("}"):
            try:
                return json.loads(content)
            except Exception:
                pass
        time.sleep(0.3)
    
    return {"status": "error", "error": f"Timeout waiting for testhook result ({cmd})"}


def get_routing_logs(serial: str, msg_id: str) -> list:
    res = send_testhook(serial, "routing_logs", {"msg_id": msg_id})
    return res.get("logs", [])


def execute_messaging_flow(
    name: str,
    samsung_serial: str,
    pixel_serial: str,
    samsung_bt: bool,
    pixel_bt: bool,
    expected_transport: str = "AUTO"
) -> dict:
    results = {
        "scenario": name,
        "samsung_bt": samsung_bt,
        "pixel_bt": pixel_bt,
        "step1_send_samsung_to_pixel": False,
        "step2_recv_pixel": False,
        "step3_reply_pixel_to_samsung": False,
        "step4_recv_samsung": False,
        "samsung_routing_logs": [],
        "pixel_routing_logs": [],
        "duration_ms": 0,
        "error": None
    }

    t0 = time.time()
    samsung_peer = PEER_IDS.get(samsung_serial, "5ecc7095600dafbe")
    pixel_peer = PEER_IDS.get(pixel_serial, "86723f4fcd977df2")

    tag_clean = name.split(':')[0].strip().replace(' ', '_')

    # Step 1: Samsung sends message to Pixel
    msg1_id = f"msg_s2p_{int(time.time())}"
    msg1_text = f"Hello_Samsung_to_Pixel_{tag_clean}_{msg1_id}"
    print(f"\n[1/4] Samsung sending to Pixel ({pixel_peer} / varunautomation9@gmail.com)...")
    print(f"      Content: '{msg1_text}' (ID: {msg1_id})")

    send_res = send_testhook(samsung_serial, "dm_send", {
        "peer": pixel_peer,
        "content": msg1_text,
        "msg_id": msg1_id
    })
    print(f"      Send Result: {send_res}")
    results["step1_send_samsung_to_pixel"] = (send_res.get("status") == "ok")

    # Step 2: Pixel receives message
    print("[2/4] Waiting for Pixel to receive message...")
    recv_res = send_testhook(pixel_serial, "dm_recv", {
        "contains": msg1_id,
        "timeout_ms": 25000
    }, timeout_ms=30000)
    print(f"      Pixel Receive Result: {recv_res}")
    results["step2_recv_pixel"] = (recv_res.get("status") == "ok")

    # Retrieve Samsung's routing logs
    time.sleep(2)
    samsung_logs = get_routing_logs(samsung_serial, msg1_id)
    results["samsung_routing_logs"] = samsung_logs
    print(f"      Samsung UI Routing Logs ({len(samsung_logs)} entries):")
    for log in samsung_logs:
        print(f"        * {log}")

    # Step 3: Pixel replies back to Samsung
    reply_id = f"reply_p2s_{int(time.time())}"
    reply_text = f"ACK_Pixel_to_Samsung_{tag_clean}_{reply_id}"
    print(f"\n[3/4] Pixel replying to Samsung ({samsung_peer} / varundabke@gmail.com)...")
    print(f"      Content: '{reply_text}' (ID: {reply_id})")

    reply_res = send_testhook(pixel_serial, "dm_send", {
        "peer": samsung_peer,
        "content": reply_text,
        "msg_id": reply_id
    })
    print(f"      Reply Send Result: {reply_res}")
    results["step3_reply_pixel_to_samsung"] = (reply_res.get("status") == "ok")

    # Step 4: Samsung receives reply
    print("[4/4] Waiting for Samsung to receive reply...")
    samsung_recv_res = send_testhook(samsung_serial, "dm_recv", {
        "contains": reply_id,
        "timeout_ms": 30000
    }, timeout_ms=35000)
    print(f"      Samsung Receive Result: {samsung_recv_res}")
    results["step4_recv_samsung"] = (samsung_recv_res.get("status") == "ok")

    # Retrieve Pixel's routing logs
    time.sleep(2)
    pixel_logs = get_routing_logs(pixel_serial, reply_id)
    results["pixel_routing_logs"] = pixel_logs
    print(f"      Pixel UI Routing Logs ({len(pixel_logs)} entries):")
    for log in pixel_logs:
        print(f"        * {log}")

    results["duration_ms"] = int((time.time() - t0) * 1000)
    all_passed = (
        results["step1_send_samsung_to_pixel"] and
        results["step2_recv_pixel"] and
        results["step3_reply_pixel_to_samsung"] and
        results["step4_recv_samsung"]
    )
    print(f"\n Scenario '{name}' Result: {'[PASS]' if all_passed else '[FAIL]'} in {results['duration_ms']}ms")
    return results


def run_scenario(
    name: str,
    samsung_serial: str,
    pixel_serial: str,
    samsung_bt: bool,
    pixel_bt: bool,
    verbose: bool = True
) -> dict:
    print("\n" + "=" * 80)
    print(f">> RUNNING SCENARIO: {name}")
    print(f"  Samsung ({samsung_serial}) BT: {'ON' if samsung_bt else 'OFF'}")
    print(f"  Pixel   ({pixel_serial})   BT: {'ON' if pixel_bt else 'OFF'}")
    print("=" * 80)

    # 1. Set radio states
    set_bluetooth(samsung_serial, samsung_bt)
    set_bluetooth(pixel_serial, pixel_bt)
    time.sleep(6)

    return execute_messaging_flow(name, samsung_serial, pixel_serial, samsung_bt, pixel_bt)


def run_case_5_bt_cold_launch_recovery(samsung_serial: str, pixel_serial: str) -> dict:
    name = "Case 5: BT OFF at App Launch -> Turn ON BT after 10s -> Check BT-to-BT Mesh Chat"
    print("\n" + "=" * 80)
    print(f">> RUNNING SCENARIO: {name}")
    print("=" * 80)

    # 1. Turn OFF Bluetooth on both devices BEFORE launch
    print("\n[Phase 1] Disabling Bluetooth on both devices before launch...")
    set_bluetooth(samsung_serial, False)
    set_bluetooth(pixel_serial, False)
    time.sleep(2)

    # 2. Relaunch both apps with BT OFF
    print("\n[Phase 2] Launching apps with Bluetooth OFF...")
    restart_app(samsung_serial)
    restart_app(pixel_serial)

    # 3. Wait 10 seconds
    print("\n[Phase 3] Waiting 10 seconds with BT OFF...")
    for i in range(10, 0, -1):
        print(f"  ... {i}s remaining", end="\r")
        time.sleep(1)
    print("  ... Done.            ")

    # 4. Turn ON Bluetooth on both devices
    print("\n[Phase 4] Turning ON Bluetooth on both devices...")
    set_bluetooth(samsung_serial, True)
    set_bluetooth(pixel_serial, True)

    # 5. Wait 10 seconds for BLE Mesh discovery
    print("\n[Phase 5] Waiting 10 seconds for BLE Mesh Discovery & Handshake...")
    for i in range(10, 0, -1):
        print(f"  ... {i}s remaining", end="\r")
        time.sleep(1)
    print("  ... Done.            ")

    # 6. Check BT-to-BT messaging and mutual replies
    return execute_messaging_flow(name, samsung_serial, pixel_serial, True, True, expected_transport="MESH")


def run_case_6_all_offline_cold_launch_recovery(samsung_serial: str, pixel_serial: str) -> dict:
    name = "Case 6: All Radios (Wi-Fi, Internet, BT) OFF at Launch -> Turn ON Wi-Fi -> Check Nostr-to-Nostr Chat after 20s"
    print("\n" + "=" * 80)
    print(f">> RUNNING SCENARIO: {name}")
    print("=" * 80)

    # 1. Turn OFF Wi-Fi, Internet, and Bluetooth on both devices BEFORE launch
    print("\n[Phase 1] Disabling Wi-Fi and Bluetooth on both devices...")
    set_bluetooth(samsung_serial, False)
    set_bluetooth(pixel_serial, False)
    set_wifi(samsung_serial, False)
    set_wifi(pixel_serial, False)
    time.sleep(2)

    # 2. Relaunch both apps completely offline
    print("\n[Phase 2] Launching apps completely offline (Cold Start)...")
    restart_app(samsung_serial)
    restart_app(pixel_serial)
    time.sleep(3)

    # 3. Turn ON Wi-Fi on both devices (keep BT OFF)
    print("\n[Phase 3] Turning ON Wi-Fi on both devices (BT remains OFF)...")
    set_wifi(samsung_serial, True)
    set_wifi(pixel_serial, True)

    # 4. Wait 20 seconds for Wi-Fi connection, Tor bootstrap, and relay socket establishment
    print("\n[Phase 4] Waiting 20 seconds for Tor Bootstrap & Nostr Relay Connections...")
    for i in range(20, 0, -1):
        print(f"  ... {i}s remaining", end="\r")
        time.sleep(1)
    print("  ... Done.            ")

    # 5. Check Nostr-to-Nostr messaging and mutual replies
    return execute_messaging_flow(name, samsung_serial, pixel_serial, False, False, expected_transport="NOSTR")


def run_case_7_email_display_inbox_and_notifications(samsung_serial: str, pixel_serial: str) -> dict:
    name = "Case 7: Notification & Chat List Email Display Verification (Both Devices)"
    print("\n" + "=" * 80)
    print(f">> RUNNING SCENARIO: {name}")
    print("=" * 80)

    samsung_peer = PEER_IDS.get(samsung_serial, "5ecc7095600dafbe")
    pixel_peer = PEER_IDS.get(pixel_serial, "86723f4fcd977df2")
    samsung_email = EMAILS.get(samsung_serial, "varundabke@gmail.com")
    pixel_email = EMAILS.get(pixel_serial, "varunautomation9@gmail.com")

    # Step 1: Put Pixel app in background to trigger system notification
    print("\n[Phase 1] Putting Pixel into background (Press HOME)...")
    run_adb(pixel_serial, ["shell", "input", "keyevent", "3"])
    time.sleep(2)

    # Step 2: Samsung sends message to Pixel
    msg_id = f"msg_email_test_{int(time.time())}"
    msg_text = f"Email_Notification_Test_{msg_id}"
    print(f"\n[Phase 2] Samsung sending to Pixel ({pixel_peer} / {pixel_email})...")
    send_res = send_testhook(samsung_serial, "dm_send", {
        "peer": pixel_peer,
        "content": msg_text,
        "msg_id": msg_id
    })
    print(f"      Send Result: {send_res}")

    # Step 3: Wait for Pixel to receive
    print("\n[Phase 3] Waiting for Pixel to receive and check Inbox + Notification display...")
    recv_res = send_testhook(pixel_serial, "dm_recv", {
        "contains": msg_id,
        "timeout_ms": 25000
    }, timeout_ms=30000)
    print(f"      Pixel Receive Result: {recv_res}")

    # Step 4: Verify Pixel's inbox items have Samsung's email
    time.sleep(1)
    inbox_res = send_testhook(pixel_serial, "inbox_items")
    print(f"      Pixel Inbox Items: {inbox_res}")
    items = inbox_res.get("items", [])
    pixel_inbox_has_email = any(samsung_email in item.get("display_name", "") for item in items)
    print(f"      Pixel Inbox displays Samsung email '{samsung_email}': {pixel_inbox_has_email}")

    # Step 5: Check Pixel notification logcat
    log_check = run_adb(pixel_serial, ["logcat", "-d", "-s", "NotificationManager:D"])
    pixel_notif_has_email = samsung_email in log_check
    print(f"      Pixel Notification shows Samsung email '{samsung_email}': {pixel_notif_has_email}")

    # Step 6: Put Samsung into background
    print("\n[Phase 6] Putting Samsung into background (Press HOME)...")
    run_adb(samsung_serial, ["shell", "input", "keyevent", "3"])
    time.sleep(2)

    # Step 7: Pixel replies to Samsung
    reply_id = f"reply_email_test_{int(time.time())}"
    reply_text = f"ACK_Email_Notification_Test_{reply_id}"
    print(f"\n[Phase 7] Pixel replying to Samsung ({samsung_peer} / {samsung_email})...")
    reply_res = send_testhook(pixel_serial, "dm_send", {
        "peer": samsung_peer,
        "content": reply_text,
        "msg_id": reply_id
    })
    print(f"      Reply Send Result: {reply_res}")

    # Step 8: Wait for Samsung to receive
    print("\n[Phase 8] Waiting for Samsung to receive and check Inbox + Notification display...")
    samsung_recv_res = send_testhook(samsung_serial, "dm_recv", {
        "contains": reply_id,
        "timeout_ms": 25000
    }, timeout_ms=30000)
    print(f"      Samsung Receive Result: {samsung_recv_res}")

    # Step 9: Verify Samsung's inbox items have Pixel's email
    time.sleep(1)
    s_inbox_res = send_testhook(samsung_serial, "inbox_items")
    print(f"      Samsung Inbox Items: {s_inbox_res}")
    s_items = s_inbox_res.get("items", [])
    samsung_inbox_has_email = any(pixel_email in item.get("display_name", "") for item in s_items)
    print(f"      Samsung Inbox displays Pixel email '{pixel_email}': {samsung_inbox_has_email}")

    s_log_check = run_adb(samsung_serial, ["logcat", "-d", "-s", "NotificationManager:D"])
    samsung_notif_has_email = pixel_email in s_log_check
    print(f"      Samsung Notification shows Pixel email '{pixel_email}': {samsung_notif_has_email}")

    return {
        "scenario": name,
        "step1_send_samsung_to_pixel": send_res.get("status") == "ok",
        "step2_recv_pixel": recv_res.get("status") == "ok" and pixel_inbox_has_email,
        "step3_reply_pixel_to_samsung": reply_res.get("status") == "ok",
        "step4_recv_samsung": samsung_recv_res.get("status") == "ok" and samsung_inbox_has_email,
        "duration_ms": 0,
        "pixel_inbox_has_email": pixel_inbox_has_email,
        "samsung_inbox_has_email": samsung_inbox_has_email
    }


def run_case_8_offline_relay_store_and_forward(samsung_serial: str, pixel_serial: str) -> dict:
    name = "Case 8: Pixel Offline in Airplane Mode -> S sends (Relay Hold) -> P Wi-Fi ON -> P Recvs Pending"
    print("\n" + "=" * 80)
    print(f">> RUNNING SCENARIO: {name}")
    print("=" * 80)

    samsung_peer = PEER_IDS.get(samsung_serial, "5ecc7095600dafbe")
    pixel_peer = PEER_IDS.get(pixel_serial, "86723f4fcd977df2")
    samsung_email = EMAILS.get(samsung_serial, "varundabke@gmail.com")
    pixel_email = EMAILS.get(pixel_serial, "varunautomation9@gmail.com")

    # Step 1: Ensure Samsung is online (Wi-Fi ON, BT OFF to force Nostr)
    print("\n[Phase 1] Ensuring Samsung is connected to Internet (Wi-Fi ON, BT OFF)...")
    set_wifi(samsung_serial, True)
    set_bluetooth(samsung_serial, False)

    # Step 2: Put Pixel into Airplane Mode / Completely Disconnected (Wi-Fi, Data, BT OFF)
    print("\n[Phase 2] Putting Pixel into AIRPLANE / OFFLINE mode (Wi-Fi, BT, Cellular Data OFF)...")
    set_wifi(pixel_serial, False)
    set_bluetooth(pixel_serial, False)
    run_adb(pixel_serial, ["shell", "svc", "data", "disable"])
    time.sleep(3)

    # Step 3: Samsung sends message to Pixel while Pixel is offline
    msg_id = f"msg_relay_hold_{int(time.time())}"
    msg_text = f"Nostr_Relay_Store_Forward_Message_{msg_id}"
    print(f"\n[Phase 3] Samsung sending to Pixel while Pixel is offline...")
    print(f"      Content: '{msg_text}' (ID: {msg_id})")

    send_res = send_testhook(samsung_serial, "dm_send", {
        "peer": pixel_peer,
        "content": msg_text,
        "msg_id": msg_id
    })
    print(f"      Samsung Send Result: {send_res}")
    step1_send = (send_res.get("status") == "ok")

    # Step 4: Check Samsung's UI Routing logs confirming relay publication
    time.sleep(2)
    samsung_logs = get_routing_logs(samsung_serial, msg_id)
    print(f"      Samsung UI Routing Logs ({len(samsung_logs)} entries):")
    for log in samsung_logs:
        print(f"        * {log}")

    # Step 5: Pixel turns ON Wi-Fi (Bluetooth remains OFF)
    print("\n[Phase 4] Turning ON Wi-Fi on Pixel (BT remains OFF)...")
    set_wifi(pixel_serial, True)

    # Step 6: Wait 15 seconds for Pixel to connect to Wi-Fi, Tor SOCKS proxy, and Nostr relays
    print("\n[Phase 5] Waiting 15 seconds for Pixel Wi-Fi & Nostr Relay Connection...")
    for i in range(15, 0, -1):
        print(f"  ... {i}s remaining", end="\r")
        time.sleep(1)
    print("  ... Done.            ")

    # Step 7: Confirm Pixel receives the stored message that was on hold at the Nostr relays
    print("\n[Phase 6] Waiting for Pixel to fetch, decrypt, and receive held message from Nostr relays...")
    recv_res = send_testhook(pixel_serial, "dm_recv", {
        "contains": msg_id,
        "timeout_ms": 30000
    }, timeout_ms=35000)
    print(f"      Pixel Receive Result: {recv_res}")
    step2_recv = (recv_res.get("status") == "ok")

    # Step 8: Pixel replies back to Samsung
    reply_id = f"reply_relay_hold_{int(time.time())}"
    reply_text = f"ACK_Held_Message_Received_{reply_id}"
    print(f"\n[Phase 7] Pixel replying to Samsung ({samsung_peer} / {samsung_email})...")
    reply_res = send_testhook(pixel_serial, "dm_send", {
        "peer": samsung_peer,
        "content": reply_text,
        "msg_id": reply_id
    })
    print(f"      Pixel Reply Result: {reply_res}")
    step3_reply = (reply_res.get("status") == "ok")

    # Step 9: Samsung receives reply
    print("\n[Phase 8] Waiting for Samsung to receive reply...")
    samsung_recv_res = send_testhook(samsung_serial, "dm_recv", {
        "contains": reply_id,
        "timeout_ms": 30000
    }, timeout_ms=35000)
    print(f"      Samsung Receive Result: {samsung_recv_res}")
    step4_recv = (samsung_recv_res.get("status") == "ok")

    all_passed = step1_send and step2_recv and step3_reply and step4_recv
    print(f"\n Scenario '{name}' Result: {'[PASS]' if all_passed else '[FAIL]'}")

    return {
        "scenario": name,
        "step1_send_samsung_to_pixel": step1_send,
        "step2_recv_pixel": step2_recv,
        "step3_reply_pixel_to_samsung": step3_reply,
        "step4_recv_samsung": step4_recv,
        "duration_ms": 0
    }


def run_case_9_local_wifi_router_lan_transport(samsung_serial: str, pixel_serial: str) -> dict:
    name = "Case 9: Local Wi-Fi Router / LAN Messaging (mDNS _kedarhill._tcp) [BT OFF on Both]"
    print("\n" + "=" * 80)
    print(f">> RUNNING SCENARIO: {name}")
    print("=" * 80)

    samsung_peer = PEER_IDS.get(samsung_serial, "5ecc7095600dafbe")
    pixel_peer = PEER_IDS.get(pixel_serial, "86723f4fcd977df2")
    samsung_email = EMAILS.get(samsung_serial, "varundabke@gmail.com")
    pixel_email = EMAILS.get(pixel_serial, "varunautomation9@gmail.com")

    # Step 1: Ensure Bluetooth is disabled on BOTH phones (Wi-Fi connected to same router)
    print("\n[Phase 1] Setting Bluetooth -> DISABLE on both phones (Wi-Fi ENABLED on same router)...")
    set_bluetooth(samsung_serial, False)
    set_bluetooth(pixel_serial, False)
    set_wifi(samsung_serial, True)
    set_wifi(pixel_serial, True)
    time.sleep(5)

    # Step 2: Samsung sends message to Pixel over local Wi-Fi router (LAN)
    msg_id = f"msg_lan_{int(time.time())}"
    msg_text = f"Hello_Samsung_to_Pixel_Local_WiFi_LAN_{msg_id}"
    print(f"\n[Phase 2] Samsung sending to Pixel via Local Wi-Fi LAN...")
    print(f"      Content: '{msg_text}' (ID: {msg_id})")

    send_res = send_testhook(samsung_serial, "dm_send", {
        "peer": pixel_peer,
        "content": msg_text,
        "msg_id": msg_id
    })
    print(f"      Samsung Send Result: {send_res}")
    step1_send = (send_res.get("status") == "ok")

    # Step 3: Check Samsung's UI Routing logs confirming Local Wi-Fi LAN routing
    time.sleep(2)
    samsung_logs = get_routing_logs(samsung_serial, msg_id)
    print(f"      Samsung UI Routing Logs ({len(samsung_logs)} entries):")
    for log in samsung_logs:
        print(f"        * {log}")

    # Step 4: Wait for Pixel to receive message over LAN
    print(f"\n[Phase 3] Waiting for Pixel to receive message over Local Wi-Fi LAN...")
    recv_res = send_testhook(pixel_serial, "dm_recv", {
        "contains": msg_id,
        "timeout_ms": 25000
    }, timeout_ms=30000)
    print(f"      Pixel Receive Result: {recv_res}")
    step2_recv = (recv_res.get("status") == "ok")

    # Step 5: Pixel replies back to Samsung over Local Wi-Fi LAN
    reply_id = f"reply_lan_{int(time.time())}"
    reply_text = f"ACK_Pixel_to_Samsung_Local_WiFi_LAN_{reply_id}"
    print(f"\n[Phase 4] Pixel replying to Samsung ({samsung_peer} / {samsung_email}) via Local Wi-Fi LAN...")
    reply_res = send_testhook(pixel_serial, "dm_send", {
        "peer": samsung_peer,
        "content": reply_text,
        "msg_id": reply_id
    })
    print(f"      Pixel Reply Send Result: {reply_res}")
    step3_reply = (reply_res.get("status") == "ok")

    # Step 6: Wait for Samsung to receive reply over LAN
    print(f"\n[Phase 5] Waiting for Samsung to receive reply over Local Wi-Fi LAN...")
    samsung_recv_res = send_testhook(samsung_serial, "dm_recv", {
        "contains": reply_id,
        "timeout_ms": 25000
    }, timeout_ms=30000)
    print(f"      Samsung Receive Result: {samsung_recv_res}")
    step4_recv = (samsung_recv_res.get("status") == "ok")

    all_passed = step1_send and step2_recv and step3_reply and step4_recv
    print(f"\n Scenario '{name}' Result: {'[PASS]' if all_passed else '[FAIL]'}")

    return {
        "scenario": name,
        "step1_send_samsung_to_pixel": step1_send,
        "step2_recv_pixel": step2_recv,
        "step3_reply_pixel_to_samsung": step3_reply,
        "step4_recv_samsung": step4_recv,
        "duration_ms": 0
    }


def main():
    parser = argparse.ArgumentParser(description="Bluetooth & Nostr Bidirectional Matrix Test Runner")
    parser.add_argument("--samsung", default=DEFAULT_SAMSUNG, help="Samsung device serial")
    parser.add_argument("--pixel", default=DEFAULT_PIXEL, help="Pixel device serial")
    parser.add_argument("--verbose", action="store_true", help="Enable verbose logging")
    parser.add_argument("--case", type=int, default=None, help="Run only a specific test case (e.g. --case 10 for Wi-Fi Direct)")
    args = parser.parse_args()

    print("\n" + "=" * 80)
    print("  BITCHAT PHYSICAL DEVICE COMPREHENSIVE MATRIX TEST SUITE")
    print(f"  Samsung Serial: {args.samsung} (varundabke@gmail.com)")
    print(f"  Pixel Serial:   {args.pixel} (varunautomation9@gmail.com)")
    if args.case:
        print(f"  Single Case Mode: Executing ONLY Case {args.case}")
    print("=" * 80)

    all_results = []

    # If running a single case
    if args.case is not None:
        c = args.case
        if c == 1:
            all_results.append(run_scenario("Case 1: Both BT ON (BLE Mesh Direct)", args.samsung, args.pixel, True, True, args.verbose))
        elif c == 2:
            all_results.append(run_scenario("Case 2: Samsung BT OFF, Pixel BT ON (Nostr Fallback)", args.samsung, args.pixel, False, True, args.verbose))
        elif c == 3:
            all_results.append(run_scenario("Case 3: Samsung BT ON, Pixel BT OFF (Nostr Fallback)", args.samsung, args.pixel, True, False, args.verbose))
        elif c == 4:
            all_results.append(run_scenario("Case 4: Both BT OFF (Pure Nostr Internet)", args.samsung, args.pixel, False, False, args.verbose))
        elif c == 5:
            all_results.append(run_case_5_bt_cold_launch_recovery(args.samsung, args.pixel))
        elif c == 6:
            all_results.append(run_case_6_all_offline_cold_launch_recovery(args.samsung, args.pixel))
        elif c == 7:
            all_results.append(run_case_7_email_display_inbox_and_notifications(args.samsung, args.pixel))
        elif c == 8:
            all_results.append(run_case_8_offline_relay_store_and_forward(args.samsung, args.pixel))
        elif c == 9:
            all_results.append(run_case_9_local_wifi_router_lan_transport(args.samsung, args.pixel))
        elif c == 10:
            all_results.append(run_case_10_wifi_direct_p2p_transport(args.samsung, args.pixel))
        elif c == 11:
            all_results.append(run_case_11_receiver_ble_off_sender_both_on(args.samsung, args.pixel))
        elif c == 12:
            all_results.append(run_case_12_receiver_ble_and_wifi_off_sender_both_on(args.samsung, args.pixel))
        elif c == 13:
            all_results.append(run_case_13_reverse_progressive_radio_ramp_up(args.samsung, args.pixel))
        else:
            print(f"Unknown case: {c}. Valid cases are 1-13.")
            return

        print("\n" + "=" * 80)
        print(f"  SINGLE CASE SUMMARY (CASE {c})")
        print("=" * 80)
        for r in all_results:
            s1 = "PASS" if r["step1_send_samsung_to_pixel"] else "FAIL"
            s2 = "PASS" if r["step2_recv_pixel"] else "FAIL"
            s3 = "PASS" if r["step3_reply_pixel_to_samsung"] else "FAIL"
            s4 = "PASS" if r["step4_recv_samsung"] else "FAIL"
            status = "[PASS]" if (s1 == "PASS" and s2 == "PASS" and s3 == "PASS" and s4 == "PASS") else "[FAIL]"
            print(f"{r['scenario']:<95} | {s1:<6} | {s2:<8} | {s3:<6} | {s4:<8} | {status}")
        print("=" * 145 + "\n")
        return

    # Ensure Wi-Fi is enabled initially
    set_wifi(args.samsung, True)
    set_wifi(args.pixel, True)
    set_bluetooth(args.samsung, True)
    set_bluetooth(args.pixel, True)

    scenarios = [
        ("Case 1: Both BT ON (BLE Mesh Direct)", True, True),
        ("Case 2: Samsung BT OFF, Pixel BT ON (Nostr Fallback)", False, True),
        ("Case 3: Samsung BT ON, Pixel BT OFF (Nostr Fallback)", True, False),
        ("Case 4: Both BT OFF (Pure Nostr Internet)", False, False),
    ]

    all_results = []
    for name, s_bt, p_bt in scenarios:
        res = run_scenario(name, args.samsung, args.pixel, s_bt, p_bt, args.verbose)
        all_results.append(res)
        time.sleep(2)

    # Run dynamic cold-launch scenarios
    res5 = run_case_5_bt_cold_launch_recovery(args.samsung, args.pixel)
    all_results.append(res5)
    time.sleep(2)

    res6 = run_case_6_all_offline_cold_launch_recovery(args.samsung, args.pixel)
    all_results.append(res6)
    time.sleep(2)

    # Run Case 7: Notification and Inbox Email Display Verification
    res7 = run_case_7_email_display_inbox_and_notifications(args.samsung, args.pixel)
    all_results.append(res7)
    time.sleep(2)

    # Run Case 8: Airplane Mode / Offline Relay Store & Forward Holding
    res8 = run_case_8_offline_relay_store_and_forward(args.samsung, args.pixel)
    all_results.append(res8)
    time.sleep(2)

    # Run Case 9: Local Wi-Fi Router / LAN Messaging (mDNS _kedarhill._tcp)
    res9 = run_case_9_local_wifi_router_lan_transport(args.samsung, args.pixel)
    all_results.append(res9)
    time.sleep(2)

    # Run Case 10: Wi-Fi Direct (P2P) Direct Transport
    res10 = run_case_10_wifi_direct_p2p_transport(args.samsung, args.pixel)
    all_results.append(res10)
    time.sleep(2)

    # Run Case 11: Receiver BLE OFF (Wi-Fi ON) vs Sender BLE+Wi-Fi ON -> Local Wi-Fi LAN
    res11 = run_case_11_receiver_ble_off_sender_both_on(args.samsung, args.pixel)
    all_results.append(res11)
    time.sleep(2)

    # Run Case 12: Receiver BLE & Wi-Fi OFF vs Sender BLE+Wi-Fi ON -> Nostr Relay Fallback
    res12 = run_case_12_receiver_ble_and_wifi_off_sender_both_on(args.samsung, args.pixel)
    all_results.append(res12)
    time.sleep(2)

    # Run Case 13: Reverse Connectivity Ramp-Up: Airplane Cold Launch -> Mobile Data Nostr -> Wi-Fi Router LAN -> BLE Mesh Direct
    res13 = run_case_13_reverse_progressive_radio_ramp_up(args.samsung, args.pixel)
    all_results.append(res13)

    # Restore Radios to normal state on both devices
    print("\n" + "=" * 80)
    print("  Restoring Wi-Fi, Mobile Data and Bluetooth to ENABLED on both devices...")
    set_airplane_mode(args.samsung, False)
    set_airplane_mode(args.pixel, False)
    set_mobile_data(args.samsung, True)
    set_mobile_data(args.pixel, True)
    set_wifi(args.samsung, True)
    set_wifi(args.pixel, True)
    set_bluetooth(args.samsung, True)
    set_bluetooth(args.pixel, True)

    # Print Summary Table
    print("\n" + "=" * 80)
    print("  FINAL MATRIX TEST SUMMARY (ALL 13 SCENARIOS)")
    print("=" * 80)
    print(f"{'Scenario':<95} | {'S->P':<6} | {'P Recv':<8} | {'P->S':<6} | {'S Recv':<8} | {'Status'}")
    print("-" * 145)
    for r in all_results:
        s1 = "PASS" if r["step1_send_samsung_to_pixel"] else "FAIL"
        s2 = "PASS" if r["step2_recv_pixel"] else "FAIL"
        s3 = "PASS" if r["step3_reply_pixel_to_samsung"] else "FAIL"
        s4 = "PASS" if r["step4_recv_samsung"] else "FAIL"
        status = "[PASS]" if (s1 == "PASS" and s2 == "PASS" and s3 == "PASS" and s4 == "PASS") else "[FAIL]"
        print(f"{r['scenario']:<95} | {s1:<6} | {s2:<8} | {s3:<6} | {s4:<8} | {status}")
    print("=" * 145 + "\n")


def run_case_10_wifi_direct_p2p_transport(samsung_serial: str, pixel_serial: str) -> dict:
    name = "Case 10: Wi-Fi Direct P2P Device-to-Device Messaging [BT OFF on Both]"
    print("\n" + "=" * 80)
    print(f">> RUNNING SCENARIO: {name}")
    print("=" * 80)

    samsung_peer = PEER_IDS.get(samsung_serial, "5ecc7095600dafbe")
    pixel_peer = PEER_IDS.get(pixel_serial, "86723f4fcd977df2")
    samsung_email = EMAILS.get(samsung_serial, "varundabke@gmail.com")
    pixel_email = EMAILS.get(pixel_serial, "varunautomation9@gmail.com")

    # Step 1: Ensure Bluetooth is disabled on BOTH phones
    print("\n[Phase 1] Setting Bluetooth -> DISABLE on both phones (Wi-Fi ON)...")
    set_bluetooth(samsung_serial, False)
    set_bluetooth(pixel_serial, False)
    set_wifi(samsung_serial, True)
    set_wifi(pixel_serial, True)
    print("          Waiting 12s for Wi-Fi Direct P2P DNS-SD discovery & channel negotiation...")
    time.sleep(12)

    # Step 2: Samsung sends message to Pixel over Wi-Fi Direct
    msg_id = f"msg_p2p_{int(time.time())}"
    msg_text = f"Hello_Samsung_to_Pixel_WiFi_Direct_{msg_id}"
    print(f"\n[Phase 2] Samsung sending to Pixel via Wi-Fi Direct / P2P...")
    print(f"      Content: '{msg_text}' (ID: {msg_id})")

    send_res = send_testhook(samsung_serial, "dm_send", {
        "peer": pixel_peer,
        "content": msg_text,
        "msg_id": msg_id
    })
    print(f"      Samsung Send Result: {send_res}")
    step1_send = (send_res.get("status") == "ok")

    # Step 3: Check Samsung's UI Routing logs
    time.sleep(2)
    samsung_logs = get_routing_logs(samsung_serial, msg_id)
    print(f"      Samsung UI Routing Logs ({len(samsung_logs)} entries):")
    for log in samsung_logs:
        print(f"        * {log}")

    # Step 4: Wait for Pixel to receive message
    print(f"\n[Phase 3] Waiting for Pixel to receive message over Wi-Fi Direct...")
    recv_res = send_testhook(pixel_serial, "dm_recv", {
        "contains": msg_id,
        "timeout_ms": 25000
    }, timeout_ms=30000)
    print(f"      Pixel Receive Result: {recv_res}")
    step2_recv = (recv_res.get("status") == "ok")

    # Step 5: Pixel replies back to Samsung
    reply_id = f"reply_p2p_{int(time.time())}"
    reply_text = f"ACK_Pixel_to_Samsung_WiFi_Direct_{reply_id}"
    print(f"\n[Phase 4] Pixel replying to Samsung ({samsung_peer} / {samsung_email}) via Wi-Fi Direct...")
    reply_res = send_testhook(pixel_serial, "dm_send", {
        "peer": samsung_peer,
        "content": reply_text,
        "msg_id": reply_id
    })
    print(f"      Pixel Reply Send Result: {reply_res}")
    step3_reply = (reply_res.get("status") == "ok")

    # Step 6: Wait for Samsung to receive reply
    print(f"\n[Phase 5] Waiting for Samsung to receive reply over Wi-Fi Direct...")
    samsung_recv_res = send_testhook(samsung_serial, "dm_recv", {
        "contains": reply_id,
        "timeout_ms": 25000
    }, timeout_ms=30000)
    print(f"      Samsung Receive Result: {samsung_recv_res}")
    step4_recv = (samsung_recv_res.get("status") == "ok")

    all_passed = step1_send and step2_recv and step3_reply and step4_recv
    print(f"\n Scenario '{name}' Result: {'[PASS]' if all_passed else '[FAIL]'}")

    return {
        "scenario": name,
        "step1_send_samsung_to_pixel": step1_send,
        "step2_recv_pixel": step2_recv,
        "step3_reply_pixel_to_samsung": step3_reply,
        "step4_recv_samsung": step4_recv,
        "duration_ms": 0
    }


def run_case_11_receiver_ble_off_sender_both_on(samsung_serial: str, pixel_serial: str) -> dict:
    name = "Case 11: Receiver (Pixel) BLE OFF, Sender (Samsung) Both ON -> Local Wi-Fi Router Transport"
    print("\n" + "=" * 80)
    print(f">> RUNNING SCENARIO: {name}")
    print("=" * 80)

    samsung_peer = PEER_IDS.get(samsung_serial, "5ecc7095600dafbe")
    pixel_peer = PEER_IDS.get(pixel_serial, "86723f4fcd977df2")
    samsung_email = EMAILS.get(samsung_serial, "varundabke@gmail.com")
    pixel_email = EMAILS.get(pixel_serial, "varunautomation9@gmail.com")

    # Step 1: Samsung (Sender) has BLE ON + Wi-Fi ON; Pixel (Receiver) has BLE OFF + Wi-Fi ON
    print("\n[Phase 1] Configuring Radios: Samsung [BLE ON, Wi-Fi ON] | Pixel [BLE OFF, Wi-Fi ON]...")
    set_bluetooth(samsung_serial, True)
    set_wifi(samsung_serial, True)
    set_bluetooth(pixel_serial, False)
    set_wifi(pixel_serial, True)
    time.sleep(5)

    # Step 2: Samsung sends message to Pixel
    msg_id = f"msg_case11_{int(time.time())}"
    msg_text = f"Hello_Samsung_to_Pixel_Case11_WiFi_LAN_{msg_id}"
    print(f"\n[Phase 2] Samsung sending to Pixel via Local Wi-Fi Router...")
    print(f"      Content: '{msg_text}' (ID: {msg_id})")

    send_res = send_testhook(samsung_serial, "dm_send", {
        "peer": pixel_peer,
        "content": msg_text,
        "msg_id": msg_id
    })
    print(f"      Samsung Send Result: {send_res}")
    step1_send = (send_res.get("status") == "ok")

    # Step 3: Check Samsung's UI Routing logs
    time.sleep(2)
    samsung_logs = get_routing_logs(samsung_serial, msg_id)
    print(f"      Samsung UI Routing Logs ({len(samsung_logs)} entries):")
    for log in samsung_logs:
        print(f"        * {log}")

    # Step 4: Wait for Pixel to receive message
    print(f"\n[Phase 3] Waiting for Pixel to receive message over Local Wi-Fi...")
    recv_res = send_testhook(pixel_serial, "dm_recv", {
        "contains": msg_id,
        "timeout_ms": 25000
    }, timeout_ms=30000)
    print(f"      Pixel Receive Result: {recv_res}")
    step2_recv = (recv_res.get("status") == "ok")

    # Step 5: Pixel replies back to Samsung
    reply_id = f"reply_case11_{int(time.time())}"
    reply_text = f"ACK_Pixel_to_Samsung_Case11_{reply_id}"
    print(f"\n[Phase 4] Pixel replying to Samsung ({samsung_peer} / {samsung_email})...")
    reply_res = send_testhook(pixel_serial, "dm_send", {
        "peer": samsung_peer,
        "content": reply_text,
        "msg_id": reply_id
    })
    print(f"      Pixel Reply Send Result: {reply_res}")
    step3_reply = (reply_res.get("status") == "ok")

    # Step 6: Wait for Samsung to receive reply
    print(f"\n[Phase 5] Waiting for Samsung to receive reply...")
    samsung_recv_res = send_testhook(samsung_serial, "dm_recv", {
        "contains": reply_id,
        "timeout_ms": 25000
    }, timeout_ms=30000)
    print(f"      Samsung Receive Result: {samsung_recv_res}")
    step4_recv = (samsung_recv_res.get("status") == "ok")

    all_passed = step1_send and step2_recv and step3_reply and step4_recv
    print(f"\n Scenario '{name}' Result: {'[PASS]' if all_passed else '[FAIL]'}")

    return {
        "scenario": name,
        "step1_send_samsung_to_pixel": step1_send,
        "step2_recv_pixel": step2_recv,
        "step3_reply_pixel_to_samsung": step3_reply,
        "step4_recv_samsung": step4_recv,
        "duration_ms": 0
    }


def run_case_12_receiver_ble_and_wifi_off_sender_both_on(samsung_serial: str, pixel_serial: str) -> dict:
    name = "Case 12: Receiver (Pixel) BLE & Wi-Fi OFF, Sender (Samsung) Both ON -> Nostr Relay Fallback"
    print("\n" + "=" * 80)
    print(f">> RUNNING SCENARIO: {name}")
    print("=" * 80)

    samsung_peer = PEER_IDS.get(samsung_serial, "5ecc7095600dafbe")
    pixel_peer = PEER_IDS.get(pixel_serial, "86723f4fcd977df2")
    samsung_email = EMAILS.get(samsung_serial, "varundabke@gmail.com")
    pixel_email = EMAILS.get(pixel_serial, "varunautomation9@gmail.com")

    # Step 1: Samsung has BLE ON + Wi-Fi ON; Pixel has BLE OFF + Wi-Fi OFF
    print("\n[Phase 1] Configuring Radios: Samsung [BLE ON, Wi-Fi ON] | Pixel [BLE OFF, Wi-Fi OFF]...")
    set_bluetooth(samsung_serial, True)
    set_wifi(samsung_serial, True)
    set_bluetooth(pixel_serial, False)
    set_wifi(pixel_serial, False)
    time.sleep(5)

    # Step 2: Samsung sends message to Pixel (Will route via Nostr Relays)
    msg_id = f"msg_case12_{int(time.time())}"
    msg_text = f"Hello_Samsung_to_Pixel_Case12_Nostr_Relay_{msg_id}"
    print(f"\n[Phase 2] Samsung sending to Pixel (Expect Nostr Relay Store-and-Forward)...")
    print(f"      Content: '{msg_text}' (ID: {msg_id})")

    send_res = send_testhook(samsung_serial, "dm_send", {
        "peer": pixel_peer,
        "content": msg_text,
        "msg_id": msg_id
    })
    print(f"      Samsung Send Result: {send_res}")
    step1_send = (send_res.get("status") == "ok")

    # Step 3: Check Samsung's UI Routing logs
    time.sleep(2)
    samsung_logs = get_routing_logs(samsung_serial, msg_id)
    print(f"      Samsung UI Routing Logs ({len(samsung_logs)} entries):")
    for log in samsung_logs:
        print(f"        * {log}")

    # Step 4: Reconnect Pixel Wi-Fi so it can fetch from relays
    print(f"\n[Phase 3] Turning ON Pixel Wi-Fi to fetch held Nostr message...")
    set_wifi(pixel_serial, True)
    time.sleep(10)

    # Step 5: Wait for Pixel to receive message from Nostr relays
    print(f"\n[Phase 4] Waiting for Pixel to receive message from Nostr relays...")
    recv_res = send_testhook(pixel_serial, "dm_recv", {
        "contains": msg_id,
        "timeout_ms": 30000
    }, timeout_ms=35000)
    print(f"      Pixel Receive Result: {recv_res}")
    step2_recv = (recv_res.get("status") == "ok")

    # Step 6: Pixel replies back to Samsung
    reply_id = f"reply_case12_{int(time.time())}"
    reply_text = f"ACK_Pixel_to_Samsung_Case12_{reply_id}"
    print(f"\n[Phase 5] Pixel replying to Samsung ({samsung_peer} / {samsung_email})...")
    reply_res = send_testhook(pixel_serial, "dm_send", {
        "peer": samsung_peer,
        "content": reply_text,
        "msg_id": reply_id
    })
    print(f"      Pixel Reply Send Result: {reply_res}")
    step3_reply = (reply_res.get("status") == "ok")

    # Step 7: Wait for Samsung to receive reply
    print(f"\n[Phase 6] Waiting for Samsung to receive reply...")
    samsung_recv_res = send_testhook(samsung_serial, "dm_recv", {
        "contains": reply_id,
        "timeout_ms": 25000
    }, timeout_ms=30000)
    print(f"      Samsung Receive Result: {samsung_recv_res}")
    step4_recv = (samsung_recv_res.get("status") == "ok")

    all_passed = step1_send and step2_recv and step3_reply and step4_recv
    print(f"\n Scenario '{name}' Result: {'[PASS]' if all_passed else '[FAIL]'}")

    return {
        "scenario": name,
        "step1_send_samsung_to_pixel": step1_send,
        "step2_recv_pixel": step2_recv,
        "step3_reply_pixel_to_samsung": step3_reply,
        "step4_recv_samsung": step4_recv,
        "duration_ms": 0
    }


def run_case_13_reverse_progressive_radio_ramp_up(samsung_serial: str, pixel_serial: str) -> dict:
    name = "Case 13: Reverse Radio Ramp-Up: Airplane Cold Launch -> Mobile Data Nostr -> Wi-Fi Router LAN -> BLE Mesh Direct"
    print("\n" + "=" * 80)
    print(f">> RUNNING SCENARIO: {name}")
    print("=" * 80)

    samsung_peer = PEER_IDS.get(samsung_serial, "5ecc7095600dafbe")
    pixel_peer = PEER_IDS.get(pixel_serial, "86723f4fcd977df2")
    samsung_email = EMAILS.get(samsung_serial, "varundabke@gmail.com")
    pixel_email = EMAILS.get(pixel_serial, "varunautomation9@gmail.com")

    # =========================================================================
    # STAGE 0: ZERO CONNECTIVITY (Full Airplane Mode + Cold App Launch)
    # =========================================================================
    print("\n[STAGE 0] Putting BOTH phones in Full Airplane Mode (Zero Radios: BT OFF, Wi-Fi OFF, Data OFF)...")
    set_airplane_mode(samsung_serial, True)
    set_airplane_mode(pixel_serial, True)
    set_wifi(samsung_serial, False)
    set_wifi(pixel_serial, False)
    set_bluetooth(samsung_serial, False)
    set_bluetooth(pixel_serial, False)
    set_mobile_data(samsung_serial, False)
    set_mobile_data(pixel_serial, False)

    print("          Cold-restarting app on both phones in Airplane Mode...")
    restart_app(samsung_serial)
    restart_app(pixel_serial)
    time.sleep(4)

    # Test sending in Airplane Mode (Queued locally)
    msg_stage0_id = f"msg_stage0_{int(time.time())}"
    print(f"\n[STAGE 0] Testing offline send from Samsung to Pixel while in Airplane Mode...")
    stage0_res = send_testhook(samsung_serial, "dm_send", {
        "peer": pixel_peer,
        "content": f"Offline_Stage0_{msg_stage0_id}",
        "msg_id": msg_stage0_id
    })
    print(f"          Offline Send Result: {stage0_res}")

    # =========================================================================
    # STAGE 1: TURN ON MOBILE DATA ONLY (Tier 3: Nostr Relays Only)
    # =========================================================================
    print("\n[STAGE 1] Turning OFF Airplane Mode & Enabling Mobile Data ONLY on Sender (Wi-Fi & BT OFF)...")
    set_airplane_mode(samsung_serial, False)
    set_airplane_mode(pixel_serial, False)
    set_mobile_data(samsung_serial, True)
    set_mobile_data(pixel_serial, True)
    set_wifi(samsung_serial, False)
    set_wifi(pixel_serial, False)
    set_bluetooth(samsung_serial, False)
    set_bluetooth(pixel_serial, False)

    print("          Waiting 15 seconds for Mobile Cellular & Nostr Relay connections...")
    for s in range(15, 0, -1):
        print(f"          ... {s}s remaining", end="\r", flush=True)
        time.sleep(1)
    print("          ... Done.            ")

    # Send message over Mobile Data -> Nostr Relays
    msg_stage1_id = f"msg_stage1_nostr_{int(time.time())}"
    msg_stage1_text = f"Stage1_Mobile_Data_Nostr_{msg_stage1_id}"
    print(f"\n[STAGE 1] Samsung sending to Pixel via Mobile Data (Expected: Nostr Relays)...")
    print(f"          Content: '{msg_stage1_text}' (ID: {msg_stage1_id})")

    stage1_send_res = send_testhook(samsung_serial, "dm_send", {
        "peer": pixel_peer,
        "content": msg_stage1_text,
        "msg_id": msg_stage1_id
    })
    print(f"          Samsung Send Result: {stage1_send_res}")
    step1_send = (stage1_send_res.get("status") == "ok")

    time.sleep(2)
    samsung_logs_s1 = get_routing_logs(samsung_serial, msg_stage1_id)
    print(f"          Samsung Routing Logs:")
    for log in samsung_logs_s1:
        print(f"            * {log}")

    # =========================================================================
    # STAGE 2: TURN ON LOCAL WI-FI ROUTER (Tier 2: Wi-Fi LAN / mDNS & UDP Beacons)
    # =========================================================================
    print("\n[STAGE 2] Turning ON Wi-Fi on both phones (Bluetooth remains OFF)...")
    set_wifi(samsung_serial, True)
    set_wifi(pixel_serial, True)

    print("          Waiting 12 seconds for Wi-Fi association, Nostr sync & UDP beacon discovery...")
    for s in range(12, 0, -1):
        print(f"          ... {s}s remaining", end="\r", flush=True)
        time.sleep(1)
    print("          ... Done.            ")

    print(f"\n[STAGE 2] Verifying Pixel receives held Stage 1 Nostr message once connected...")
    stage1_recv_res = send_testhook(pixel_serial, "dm_recv", {
        "contains": msg_stage1_id,
        "timeout_ms": 30000
    }, timeout_ms=35000)
    print(f"          Pixel Stage 1 Receive Result: {stage1_recv_res}")
    step2_recv = (stage1_recv_res.get("status") == "ok")

    # Send new message over Local Wi-Fi Router
    msg_stage2_id = f"msg_stage2_lan_{int(time.time())}"
    msg_stage2_text = f"Stage2_WiFi_Router_LAN_{msg_stage2_id}"
    print(f"\n[STAGE 2] Samsung sending to Pixel via Local Wi-Fi Router (Expected: WIFI_LAN)...")
    print(f"          Content: '{msg_stage2_text}' (ID: {msg_stage2_id})")

    stage2_send_res = send_testhook(samsung_serial, "dm_send", {
        "peer": pixel_peer,
        "content": msg_stage2_text,
        "msg_id": msg_stage2_id
    })
    print(f"          Samsung Send Result: {stage2_send_res}")
    step3_send = (stage2_send_res.get("status") == "ok")

    time.sleep(2)
    samsung_logs_s2 = get_routing_logs(samsung_serial, msg_stage2_id)
    print(f"          Samsung Routing Logs:")
    for log in samsung_logs_s2:
        print(f"            * {log}")

    print(f"\n[STAGE 2] Waiting for Pixel to receive Stage 2 message over Local Wi-Fi...")
    stage2_recv_res = send_testhook(pixel_serial, "dm_recv", {
        "contains": msg_stage2_id,
        "timeout_ms": 25000
    }, timeout_ms=30000)
    print(f"          Pixel Stage 2 Receive Result: {stage2_recv_res}")
    step4_recv = (stage2_recv_res.get("status") == "ok")

    # =========================================================================
    # STAGE 3: TURN ON BLUETOOTH (Tier 1: Proximity BLE Mesh Direct)
    # =========================================================================
    print("\n[STAGE 3] Turning ON Bluetooth on both phones (All Radios active)...")
    set_bluetooth(samsung_serial, True)
    set_bluetooth(pixel_serial, True)

    print("          Waiting 10 seconds for BLE Mesh GATT connection & Noise handshake...")
    for s in range(10, 0, -1):
        print(f"          ... {s}s remaining", end="\r", flush=True)
        time.sleep(1)
    print("          ... Done.            ")

    # Pixel replies to Samsung via BLE Mesh
    reply_stage3_id = f"reply_stage3_ble_{int(time.time())}"
    reply_stage3_text = f"Stage3_BLE_Mesh_Reply_{reply_stage3_id}"
    print(f"\n[STAGE 3] Pixel replying to Samsung ({samsung_peer} / {samsung_email})...")
    reply_stage3_res = send_testhook(pixel_serial, "dm_send", {
        "peer": samsung_peer,
        "content": reply_stage3_text,
        "msg_id": reply_stage3_id
    })
    print(f"          Pixel Reply Send Result: {reply_stage3_res}")
    step3_reply = (reply_stage3_res.get("status") == "ok")

    print(f"\n[STAGE 3] Waiting for Samsung to receive reply...")
    samsung_stage3_recv = send_testhook(samsung_serial, "dm_recv", {
        "contains": reply_stage3_id,
        "timeout_ms": 25000
    }, timeout_ms=30000)
    print(f"          Samsung Receive Result: {samsung_stage3_recv}")
    step4_reply_recv = (samsung_stage3_recv.get("status") == "ok")

    all_passed = step1_send and step2_recv and step3_send and step4_recv and step3_reply and step4_reply_recv
    print(f"\n Scenario '{name}' Result: {'[PASS]' if all_passed else '[FAIL]'}")

    return {
        "scenario": name,
        "step1_send_samsung_to_pixel": step1_send,
        "step2_recv_pixel": step2_recv,
        "step3_reply_pixel_to_samsung": step3_reply,
        "step4_recv_samsung": step4_reply_recv,
        "duration_ms": 0
    }


if __name__ == "__main__":
    main()


