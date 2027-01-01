#!/usr/bin/env python3
"""Run typed commands on an emulator with a real model and check the result from device state.

    android/run_tasks.py <adb-serial> --model openai/gpt-5.4-mini [--runs 3] [--only drag,timer] [--out results.jsonl]

By default the model settings already saved in the app are used, with only the model name changed.
With --relay the app talks to this script over `adb reverse`, and the script adds CPA_API_KEY and forwards to
CPA_BASE_URL (both from the environment), so that key never reaches the device.

The setup and checks use stock AOSP apps (Settings, Clock, Contacts), so they are for the emulator, not the glasses.
"""
import argparse
import http.server
import json
import math
import os
import re
import secrets
import subprocess
import threading
import time
import urllib.error
import urllib.request

AUTHORITY = "content://ai.miniskydive.app.adb"
RELAY_PORT = 18790
SENTENCE = "The quick brown fox jumps over the lazy dog"
SERIAL = ""


def sh(command, stdin=None):
    """Run one adb shell command and return its output."""
    result = subprocess.run(
        ["adb", "-s", SERIAL, "shell", command], input=stdin, capture_output=True, text=True, timeout=60,
        **({} if stdin is not None else {"stdin": subprocess.DEVNULL}),
    )
    return result.stdout.strip()


def screen():
    """Dump the visible UI. This briefly unbinds accessibility services, so only call it between tasks."""
    for _ in range(3):
        xml = sh("rm -f /sdcard/ms.xml; uiautomator dump /sdcard/ms.xml >/dev/null 2>&1; cat /sdcard/ms.xml 2>/dev/null")
        time.sleep(2)
        if "<node" in xml:
            return xml
    raise RuntimeError("uiautomator could not read the screen, so the result is unknown")


def focused():
    return sh("dumpsys window | grep mCurrentFocus")


def slider_percent():
    """Brightness slider position. Android maps the slider to brightness with an HLG curve."""
    level = int(sh("settings get system screen_brightness")) / 255 * 12
    return 100 * (math.sqrt(level) * 0.5 if level <= 1 else 0.17883277 * math.log(level - 0.28466892) + 0.55991073)


def second_alarm_expanded():
    """Clock never goes idle, so uiautomator cannot read it. Only an expanded alarm has a delete button."""
    views = sh("dumpsys activity com.android.deskclock/.DeskClock")
    return re.findall(r"app:id/(arrow|delete)\b", views) == ["arrow", "delete", "arrow"]


def three_minute_timer_running():
    """Read Clock's saved timers (needs an emulator with su). State 1 is running."""
    prefs = sh("su 0 cat /data/user_de/0/com.android.deskclock/shared_prefs/com.android.deskclock_preferences.xml")
    running = re.findall(r'name="timer_state_(\d+)" value="1"', prefs)
    return any(f'name="timer_original_timet_{timer}" value="180000"' in prefs for timer in running)


def contact_saved():
    rows = sh("content query --uri content://com.android.contacts/data --projection display_name:data1")
    return "Ada Lovelace" in rows and "5550142" in re.sub(r"[^\w=,]", "", rows)


HOME = "input keyevent HOME"
SETTINGS = "am force-stop com.android.settings; am start -W -a android.settings.SETTINGS"
DISPLAY = "settings put system screen_brightness 102; am force-stop com.android.settings; am start -W -a android.settings.DISPLAY_SETTINGS"

# name: (setup, command, check)
TASKS = {
    "open_settings": (f"am force-stop com.android.settings; {HOME}", "Open Settings",
                      lambda: "com.android.settings" in focused()),
    "scroll": (SETTINGS, "Scroll the settings menu on the left down to the bottom",
               lambda: "About emulated device" in screen() or "About tablet" in screen()),
    "small_button": ("am force-stop com.android.deskclock; am start -W -a android.intent.action.SHOW_ALARMS",
                     "Tap the small arrow that expands the 9:00 AM alarm",
                     second_alarm_expanded),
    "drag": (f"{DISPLAY}; sleep 1; input tap 1100 580", "Drag the brightness slider to the middle",
             lambda: 40 <= slider_percent() <= 60),
    "type": ("am force-stop com.android.quicksearchbox; am start -W -n com.android.quicksearchbox/.SearchActivity",
             f"Type this sentence in the search box: {SENTENCE}",
             lambda: SENTENCE in screen()),
    "contact": (f"pm clear com.android.providers.contacts; am force-stop com.android.contacts; {HOME}",
                "Create a new contact in the Contacts app. First name Ada, last name Lovelace, phone 5550142. Save it",
                contact_saved),
    "display": (f"settings put system screen_off_timeout 1800000; cmd uimode night no; am force-stop com.android.settings; {HOME}",
                "In Settings, open Display, set the screen timeout to 5 minutes, then turn on Dark theme",
                lambda: sh("settings get system screen_off_timeout") == "300000" and "yes" in sh("cmd uimode night")),
    "timer": (f"pm clear com.android.deskclock; pm grant com.android.deskclock android.permission.POST_NOTIFICATIONS; {HOME}",
              "Open the Clock app, go to the Timer tab, set a timer for 3 minutes and start it",
              three_minute_timer_running),
}


def start_relay():
    """Forward the app's requests to the CPA proxy, adding the key here. Returns the token the app must send."""
    token = secrets.token_urlsafe(24)
    base = os.environ["CPA_BASE_URL"].rstrip("/")

    class Relay(http.server.BaseHTTPRequestHandler):
        def do_POST(self):
            if self.headers.get("Authorization") != f"Bearer {token}" or self.path != "/v1/chat/completions":
                self.send_error(403)
                return
            body = self.rfile.read(int(self.headers["Content-Length"]))
            request = urllib.request.Request(f"{base}/chat/completions", data=body, headers={
                "Authorization": f"Bearer {os.environ['CPA_API_KEY']}",
                "Content-Type": "application/json", "User-Agent": "okhttp/4.12.0",
            })
            try:
                upstream = urllib.request.urlopen(request, timeout=65)
            except urllib.error.HTTPError as error:
                upstream = error
            with upstream:
                self.send_response(upstream.status)
                self.send_header("Content-Type", upstream.headers.get("Content-Type", "application/json"))
                self.end_headers()
                while chunk := upstream.read1(65536):
                    self.wfile.write(chunk)
                    self.wfile.flush()

        def log_message(self, *args):
            pass

    server = http.server.ThreadingHTTPServer(("127.0.0.1", RELAY_PORT), Relay)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    subprocess.run(["adb", "-s", SERIAL, "reverse", f"tcp:{RELAY_PORT}", f"tcp:{RELAY_PORT}"], check=True, capture_output=True)
    return token


def read_trace():
    return json.loads(sh(f"content read --uri {AUTHORITY}/trace"))


def run_task(name, timeout):
    """Set up, run and check one task."""
    setup, command, check = TASKS[name]
    sh(setup)
    time.sleep(2.5)
    previous = read_trace()["id"]
    sh(f"content write --uri '{AUTHORITY}/command?fresh=1'", stdin=command)
    deadline = time.time() + timeout
    trace = read_trace()
    while time.time() < deadline and (trace["id"] == previous or trace["total_ms"] < 0):
        time.sleep(0.5)
        trace = read_trace()
    timed_out = trace["id"] == previous or trace["total_ms"] < 0
    if timed_out:
        sh("am startservice -n ai.miniskydive.app/.service.FloatingCompanionService -a ai.miniskydive.app.INTERRUPT_TASK")
    time.sleep(1)
    actions = [event["detail"] for event in trace["events"] if event["kind"] == "action"]
    return {
        "task": name, "ok": bool(check()), "steps": len(actions), "timed_out": timed_out,
        "seconds": None if timed_out else round(trace["total_ms"] / 1000, 1),
        "actions": actions, "said": [e["detail"] for e in trace["events"] if e["kind"] == "say"],
        "failed_events": [e for e in trace["events"] if not e["ok"]], "events": trace["events"],
    }


def main():
    global SERIAL
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("serial")
    parser.add_argument("--model", required=True)
    parser.add_argument("--relay", action="store_true")
    parser.add_argument("--runs", type=int, default=1)
    parser.add_argument("--only", default=",".join(TASKS))
    parser.add_argument("--timeout", type=int, default=150)
    parser.add_argument("--out")
    args = parser.parse_args()
    SERIAL = args.serial

    settings = {"model": args.model, "tts": False}
    if args.relay:
        settings.update(base_url=f"http://127.0.0.1:{RELAY_PORT}/v1", api_key=start_relay())
    sh(f"content write --uri {AUTHORITY}/settings", stdin=json.dumps(settings))
    time.sleep(1)

    for run in range(1, args.runs + 1):
        for name in args.only.split(","):
            result = {"model": args.model, "run": run, **run_task(name, args.timeout)}
            print(f"{args.model} run {run} {name:14} {'PASS' if result['ok'] else 'FAIL'} "
                  f"steps={result['steps']} seconds={result['seconds']} {result['actions']} {result['said'][-1:]}", flush=True)
            if args.out:
                with open(args.out, "a") as out:
                    out.write(json.dumps(result) + "\n")


if __name__ == "__main__":
    main()
