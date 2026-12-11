#!/usr/bin/env python3
"""
Claude CLI Controller & Multi-Account Health Checker.
Commands:
  claude start    - Start server in background (daemon mode)
  claude stop     - Stop server
  claude restart  - Restart server
  claude status   - Show server running status
  claude check    - Live check all accounts in cookies.json (Active/Expired)
  claude logs     - Show real-time server logs
"""

import sys
import os
import json
import time
import signal
import subprocess
from curl_cffi import requests

# ANSI Color Codes
RESET = "\033[0m"
BOLD = "\033[1m"
DIM = "\033[2m"

# Colors
RED = "\033[91m"
GREEN = "\033[92m"
YELLOW = "\033[93m"
BLUE = "\033[94m"
MAGENTA = "\033[95m"
CYAN = "\033[96m"
WHITE = "\033[97m"

# Bright backgrounds
BG_DARK = "\033[48;5;235m"
BG_GREEN = "\033[48;5;22m"
BG_RED = "\033[48;5;52m"

BASE_DIR = os.path.dirname(os.path.realpath(__file__))
COOKIES_FILE = os.path.join(BASE_DIR, "cookies.json")
PID_FILE = os.path.join(BASE_DIR, "server.pid")
LOG_FILE = os.path.join(BASE_DIR, "logs", "server.log")
SERVER_SCRIPT = os.path.join(BASE_DIR, "server.py")
DEFAULT_PORT = 8787

def get_pid():
    if os.path.exists(PID_FILE):
        try:
            with open(PID_FILE, "r") as f:
                pid = int(f.read().strip())
            # Check if process is alive
            os.kill(pid, 0)
            return pid
        except (ValueError, OSError):
            return None
    return None

def is_server_alive(port=DEFAULT_PORT):
    try:
        r = requests.get(f"http://127.0.0.1:{port}/status", timeout=2)
        return r.status_code == 200
    except Exception:
        return False

def cmd_start():
    if is_server_alive():
        pid = get_pid()
        pid_str = f"(PID: {pid})" if pid else ""
        print(f"\n{YELLOW}⚡ [NOTICE]{RESET} Claude Server ইতিমধ্যে ব্যাকগ্রাউন্ডে চলছে! {DIM}{pid_str}{RESET}")
        print(f"   📡 API URL: {CYAN}{BOLD}http://127.0.0.1:{DEFAULT_PORT}/v1{RESET}\n")
        return

    # Clean up any dead process on port 8000
    subprocess.run(["pkill", "-f", "python.*free_api/server.py"], stderr=subprocess.DEVNULL)
    time.sleep(0.5)

    print(f"\n{CYAN}{BOLD}🚀 Claude API Server ব্যাকগ্রাউন্ড মোডে চালু করা হচ্ছে...{RESET}")
    os.makedirs(os.path.join(BASE_DIR, "logs"), exist_ok=True)

    with open(LOG_FILE, "a", encoding="utf-8") as log_out:
        log_out.write(f"\n--- Server started at {time.strftime('%Y-%m-%d %H:%M:%S')} ---\n")
        p = subprocess.Popen(
            [sys.executable, SERVER_SCRIPT, "--host", "127.0.0.1", "--port", str(DEFAULT_PORT)],
            stdout=log_out,
            stderr=log_out,
            preexec_fn=os.setpgrp,
            close_fds=True
        )

    with open(PID_FILE, "w") as f:
        f.write(str(p.pid))

    # Wait for server to become responsive
    print(f"{DIM}   সার্ভার হেলথ ভেরিফাই করা হচ্ছে...{RESET}", end="\r")
    time.sleep(1.2)

    if is_server_alive():
        print(" " * 50, end="\r")
        print(f"{GREEN}{BOLD}━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━{RESET}")
        print(f"{GREEN}{BOLD}  ✨ CLAUDE API SERVER IS RUNNING (DAEMON MODE)    {RESET}")
        print(f"{GREEN}{BOLD}━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━{RESET}")
        print(f"  {WHITE}● Status:{RESET}       {GREEN}{BOLD}ONLINE ✓{RESET}")
        print(f"  {WHITE}● Process ID:{RESET}   {YELLOW}{p.pid}{RESET}")
        print(f"  {WHITE}● API Base URL:{RESET} {CYAN}{BOLD}http://127.0.0.1:{DEFAULT_PORT}/v1{RESET}")
        print(f"  {WHITE}● Models List:{RESET}  {CYAN}http://127.0.0.1:{DEFAULT_PORT}/v1/models{RESET}")
        print(f"  {WHITE}● Logs File:{RESET}    {DIM}{LOG_FILE}{RESET}")
        print(f"{GREEN}{BOLD}━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━{RESET}")
        print(f"{DIM}💡 টার্মিনাল মুক্ত করা হয়েছে। স্ট্যাটাস দেখতে: 'claude status' অথবা 'claude check'{RESET}\n")
    else:
        print(f"\n{RED}[ERROR] সার্ভার চালু হতে ব্যর্থ হয়েছে! বিস্তারিত জানতে দেখুন:{RESET} {LOG_FILE}\n")

def cmd_stop():
    pid = get_pid()
    if not pid:
        # Also try pkill as fallback
        subprocess.run(["pkill", "-f", "python.*free_api/server.py"], stderr=subprocess.DEVNULL)
        if os.path.exists(PID_FILE):
            os.remove(PID_FILE)
        print(f"\n{YELLOW}[!] Claude Server রানিং অবস্থায় পাওয়া যায়নি।{RESET}\n")
        return

    print(f"\n{YELLOW}🛑 Claude Server (PID: {pid}) বন্ধ করা হচ্ছে...{RESET}")
    try:
        os.kill(pid, signal.SIGTERM)
        for _ in range(20):
            time.sleep(0.1)
            try:
                os.kill(pid, 0)
            except OSError:
                break
        else:
            os.kill(pid, signal.SIGKILL)
    except OSError:
        pass

    if os.path.exists(PID_FILE):
        os.remove(PID_FILE)

    print(f"{GREEN}{BOLD}[✓] Claude Server সফলভাবে বন্ধ করা হয়েছে!{RESET}\n")

def cmd_restart():
    cmd_stop()
    time.sleep(0.5)
    cmd_start()

def cmd_status():
    print(f"\n{CYAN}{BOLD}━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━{RESET}")
    print(f"{CYAN}{BOLD}             CLAUDE API SERVER STATUS             {RESET}")
    print(f"{CYAN}{BOLD}━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━{RESET}")
    pid = get_pid()
    alive = is_server_alive()

    if alive:
        print(f"  {WHITE}Server State:{RESET}   {GREEN}{BOLD}● ACTIVE / RUNNING ✓{RESET}")
        print(f"  {WHITE}Process ID:{RESET}     {YELLOW}{pid}{RESET}")
        print(f"  {WHITE}Endpoint:{RESET}       {CYAN}http://127.0.0.1:{DEFAULT_PORT}/v1{RESET}")

        try:
            r = requests.get(f"http://127.0.0.1:{DEFAULT_PORT}/status", timeout=2)
            if r.status_code == 200:
                data = r.json()
                print(f"  {WHITE}Total Models:{RESET}   {MAGENTA}{data.get('total_models', 20)}{RESET}")
                accs = data.get("accounts", [])
                print(f"  {WHITE}Accounts Pool:{RESET}  {len(accs)} configured")
                for a in accs:
                    st = f"{GREEN}ACTIVE{RESET}" if a.get("status") == "ACTIVE" else f"{RED}{a.get('status')}{RESET}"
                    print(f"    • {WHITE}{a.get('account')}{RESET}: {st}")
        except Exception:
            pass
    else:
        print(f"  {WHITE}Server State:{RESET}   {RED}{BOLD}○ STOPPED / INACTIVE ✗{RESET}")
        print(f"  {DIM}সার্ভার চালু করতে রান করুন: {CYAN}claude start{RESET}")

    print(f"{CYAN}{BOLD}━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━{RESET}\n")

def cmd_check():
    print(f"\n{BOLD}{CYAN}╔══════════════════════════════════════════════════════════════╗{RESET}")
    print(f"{BOLD}{CYAN}║             CLAUDE ACCOUNTS HEALTH CHECKER                   ║{RESET}")
    print(f"{BOLD}{CYAN}╚══════════════════════════════════════════════════════════════╝{RESET}\n")

    if not os.path.exists(COOKIES_FILE):
        print(f"{RED}[ERROR] {COOKIES_FILE} ফাইলটি পাওয়া যায়নি!{RESET}\n")
        return

    try:
        with open(COOKIES_FILE, "r", encoding="utf-8") as f:
            accounts_data = json.load(f)
    except Exception as e:
        print(f"{RED}[ERROR] cookies.json পার্স করতে ব্যর্থ: {e}{RESET}\n")
        return

    accounts = []
    if isinstance(accounts_data, list):
        accounts = accounts_data
    elif isinstance(accounts_data, dict):
        if "accounts" in accounts_data and isinstance(accounts_data["accounts"], list):
            accounts = accounts_data["accounts"]
        else:
            for k, v in accounts_data.items():
                if isinstance(v, str):
                    accounts.append({"account": k, "cookie": v})
                elif isinstance(v, dict):
                    accounts.append({"account": k, "cookie": v.get("cookie", "")})

    if not accounts:
        print(f"{YELLOW}[!] cookies.json ফাইলে কোনো অ্যাকাউন্ট পাওয়া যায়নি।{RESET}\n")
        return

    total = len(accounts)
    active_count = 0
    expired_count = 0

    print(f"{WHITE}{BOLD}অ্যাকাউন্ট ভেরিফিকেশন শুরু হচ্ছে... মোট অ্যাকাউন্ট: {YELLOW}{total}{RESET}\n")

    for idx, acc in enumerate(accounts, 1):
        name = acc.get("account") or acc.get("name") or f"Account-{idx}"
        cookie = acc.get("cookie", "").strip()

        if not cookie:
            print(f"  {RED}{BOLD}[ ✗ ]{RESET} {WHITE}{BOLD}{name:<32}{RESET} -> {RED}EMPTY COOKIE{RESET}")
            expired_count += 1
            continue

        headers = {
            "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:109.0) Gecko/20100101 Firefox/115.0",
            "Accept-Language": "en-US,en;q=0.5",
            "Referer": "https://claude.ai/chats",
            "Content-Type": "application/json",
            "Cookie": cookie
        }

        try:
            r = requests.get(
                "https://claude.ai/api/organizations",
                headers=headers,
                impersonate="chrome110",
                timeout=15
            )

            if r.status_code == 200:
                data = r.json()
                if data and len(data) > 0 and "uuid" in data[0]:
                    org_uuid = data[0]["uuid"]
                    org_name = data[0].get("name") or "Personal"
                    print(f"  {GREEN}{BOLD}[ ✓ ]{RESET} {WHITE}{BOLD}{name:<32}{RESET} -> {GREEN}{BOLD}ACTIVE{RESET} {DIM}(Org: {org_uuid[:8]}... | {org_name}){RESET}")
                    active_count += 1
                else:
                    print(f"  {YELLOW}{BOLD}[ ? ]{RESET} {WHITE}{BOLD}{name:<32}{RESET} -> {YELLOW}UNEXPECTED RESPONSE{RESET}")
                    expired_count += 1
            elif r.status_code in (401, 403):
                print(f"  {RED}{BOLD}[ ✗ ]{RESET} {WHITE}{BOLD}{name:<32}{RESET} -> {RED}{BOLD}EXPIRED / INVALID COOKIE{RESET} {DIM}(HTTP {r.status_code}){RESET}")
                expired_count += 1
            else:
                print(f"  {RED}{BOLD}[ ✗ ]{RESET} {WHITE}{BOLD}{name:<32}{RESET} -> {RED}FAILED (HTTP {r.status_code}){RESET}")
                expired_count += 1
        except Exception as e:
            err_msg = str(e)
            if "timeout" in err_msg.lower():
                status_desc = "CONNECTION TIMEOUT"
            else:
                status_desc = f"ERROR: {err_msg[:40]}"
            print(f"  {RED}{BOLD}[ ✗ ]{RESET} {WHITE}{BOLD}{name:<32}{RESET} -> {RED}{status_desc}{RESET}")
            expired_count += 1

    print(f"\n{CYAN}{BOLD}──────────────────────────────────────────────────────────────{RESET}")
    print(f"  {WHITE}সর্বমোট:{RESET} {BOLD}{total}{RESET}  |  "
          f"{GREEN}{BOLD}সক্রিয় (Active):{RESET} {GREEN}{BOLD}{active_count}{RESET}  |  "
          f"{RED}{BOLD}মেয়াদোত্তীর্ণ (Expired):{RESET} {RED}{BOLD}{expired_count}{RESET}")
    print(f"{CYAN}{BOLD}──────────────────────────────────────────────────────────────{RESET}")

    if expired_count > 0:
        print(f"\n{YELLOW}⚠️  কিছু অ্যাকাউন্টের কুকি মেয়াদোত্তীর্ণ হয়েছে।")
        print(f"   দয়া করে {CYAN}~/free_api/cookies.json{YELLOW} ফাইলে নতুন কুকি আপডেট করুন।{RESET}\n")
    else:
        print(f"\n{GREEN}✨ চমৎকার! আপনার সবকটি অ্যাকাউন্ট সম্পূর্ণ সক্রিয় ও কার্যকর আছে।{RESET}\n")

def cmd_logs():
    if not os.path.exists(LOG_FILE):
        print(f"{YELLOW}[!] কোনো লগ ফাইল পাওয়া যায়নি।{RESET}\n")
        return
    print(f"{CYAN}{BOLD}--- Showing Live Server Logs (Ctrl+C to exit) ---{RESET}\n")
    try:
        subprocess.run(["tail", "-n", "30", "-f", LOG_FILE])
    except KeyboardInterrupt:
        print(f"\n{DIM}Exited logs.{RESET}\n")

def cmd_test():
    test_script = os.path.join(BASE_DIR, "test_models.py")
    if os.path.exists(test_script):
        subprocess.run([sys.executable, test_script])
    else:
        print(f"{RED}[ERROR] {test_script} পাওয়া যায়নি।{RESET}\n")

def show_help():
    print(f"""
{CYAN}{BOLD}Claude API Management CLI Tool{RESET}
{DIM}ব্যবহার করার নিয়ম:{RESET}

  {GREEN}claude start{RESET}     - সার্ভারকে ব্যাকগ্রাউন্ডে (Daemon Mode) চালু করবে
  {YELLOW}claude stop{RESET}      - ব্যাকগ্রাউন্ডে চলা সার্ভার বন্ধ করবে
  {CYAN}claude restart{RESET}   - সার্ভার রিস্টার্ট করবে
  {MAGENTA}claude status{RESET}    - সার্ভারের রানিং স্ট্যাটাস ও তথ্য দেখাবে
  {GREEN}{BOLD}claude check{RESET}     - {BOLD}সকল অ্যাকাউন্টের কুকি লাইভ চেক করবে (Active [✓] / Expired [✗]){RESET}
  {CYAN}{BOLD}claude test{RESET}      - {BOLD}মডেল এবং এফোর্ট লেভেল টেস্ট করবে (Live API Call){RESET}
  {WHITE}claude logs{RESET}      - সার্ভারের লাইভ লগ প্রদর্শন করবে
""")

def main():
    if len(sys.argv) < 2:
        show_help()
        return

    arg = sys.argv[1].lower().strip()
    if arg in ("start", "up"):
        cmd_start()
    elif arg in ("stop", "down"):
        cmd_stop()
    elif arg in ("restart", "reload"):
        cmd_restart()
    elif arg in ("status", "info"):
        cmd_status()
    elif arg in ("check", "verify"):
        cmd_check()
    elif arg in ("test", "bench"):
        cmd_test()
    elif arg in ("logs", "log"):
        cmd_logs()
    else:
        show_help()

if __name__ == "__main__":
    main()
