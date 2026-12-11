#!/usr/bin/env python3
"""
Claude Universal OpenAI-Compatible API Server with Multi-Account Rotation.
Features:
- Exactly 15 models (3 free base models x 5 effort levels: low, medium, high, extra, max)
- Base name calls default to 'low' effort
- Multi-account pooling from cookies.json with automatic rate-limit failover
- Standard OpenAI API endpoints (/v1/models, /v1/chat/completions) with streaming support
- Compatible with VS Code (Continue/Cline/Roo Code), OpenAI SDK, and Hermes Brain
"""

import sys
import os
import json
import time
import uuid
import re
import argparse
import threading
from http.server import ThreadingHTTPServer, BaseHTTPRequestHandler
import urllib.parse
from curl_cffi import requests

BASE_DIR = os.path.dirname(os.path.abspath(__file__))
COOKIES_FILE = os.path.join(BASE_DIR, "cookies.json")

# Three Claude model families with five effort levels each
BASE_MODELS = [
    "sonnet-5.5",
    "sonnet-5",
    "haiku-5.5",
]

CLAUDE_MODEL_IDS = {
    "sonnet-5.5": "claude-sonnet-5-5",
    "sonnet-5": "claude-sonnet-5",
    "haiku-5.5": "claude-haiku-5-5",
}

EFFORT_LEVELS = ["low", "medium", "high", "extra", "max"]

ALL_MODELS = [f"{model}-{effort}" for model in BASE_MODELS for effort in EFFORT_LEVELS]


class AccountManager:
    def __init__(self, cookies_path=COOKIES_FILE):
        self.cookies_path = cookies_path
        self.accounts = []
        self.last_mtime = 0
        self.lock = threading.Lock()
        self.reload()

    def reload(self):
        if not os.path.exists(self.cookies_path):
            print(f"[WARN] {self.cookies_path} not found!")
            return

        try:
            self.last_mtime = os.path.getmtime(self.cookies_path)
            with open(self.cookies_path, "r", encoding="utf-8") as f:
                data = json.load(f)

            raw_list = []
            if isinstance(data, list):
                raw_list = data
            elif isinstance(data, dict):
                if "accounts" in data and isinstance(data["accounts"], list):
                    raw_list = data["accounts"]
                else:
                    for k, v in data.items():
                        if isinstance(v, str):
                            raw_list.append({"account": k, "cookie": v})
                        elif isinstance(v, dict):
                            raw_list.append({"account": k, "cookie": v.get("cookie", "")})

            existing_map = {a["name"]: a for a in self.accounts}
            new_accounts = []
            for item in raw_list:
                acc_name = item.get("account") or item.get("name") or "unknown_account"
                cookie_str = item.get("cookie", "").strip()
                if cookie_str:
                    prev = existing_map.get(acc_name, {})
                    new_accounts.append({
                        "name": acc_name,
                        "cookie": cookie_str,
                        "org_id": prev.get("org_id"),
                        "is_limited": prev.get("is_limited", False),
                        "limit_resets_at": prev.get("limit_resets_at", 0),
                        "last_used_time": prev.get("last_used_time", 0),
                    })

            self.accounts = new_accounts
            print(f"[RELOAD] Loaded {len(self.accounts)} account(s) from cookies.json")
            for a in self.accounts:
                print(f"         -> Account: {a['name']}")
        except Exception as e:
            print(f"[ERROR] Failed to load {self.cookies_path}: {e}")

    def check_auto_reload(self):
        if os.path.exists(self.cookies_path):
            try:
                mt = os.path.getmtime(self.cookies_path)
                if mt > self.last_mtime:
                    self.reload()
            except Exception:
                pass

    def get_headers(self, account):
        return {
            "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:109.0) Gecko/20100101 Firefox/115.0",
            "Accept-Language": "en-US,en;q=0.5",
            "Referer": "https://claude.ai/chats",
            "Content-Type": "application/json",
            "Origin": "https://claude.ai",
            "Cookie": account["cookie"]
        }

    def ensure_org_id(self, account):
        if account["org_id"]:
            return account["org_id"]
        url = "https://claude.ai/api/organizations"
        try:
            r = requests.get(url, headers=self.get_headers(account), impersonate="chrome110", timeout=15)
            if r.status_code == 200:
                res = r.json()
                if res and len(res) > 0 and "uuid" in res[0]:
                    account["org_id"] = res[0]["uuid"]
                    return account["org_id"]
        except Exception as e:
            print(f"[ERROR] Failed to get Org ID for {account['name']}: {e}")
        return None

    def mark_rate_limited(self, account, resets_at=None, cooldown=15):
        account["is_limited"] = True
        account["limit_resets_at"] = resets_at or (time.time() + cooldown)
        duration = int(max(1, account["limit_resets_at"] - time.time()))
        print(f"\033[91m[RATE LIMIT]\033[0m Account '{account['name']}' limited. Cool-down: {duration}s. Falling back...")

    def get_active_account(self):
        self.check_auto_reload()
        if not self.accounts:
            self.reload()
            if not self.accounts:
                return None

        now = time.time()
        # Reset accounts whose rate limit period has passed
        for acc in self.accounts:
            if acc["is_limited"] and now >= acc["limit_resets_at"]:
                acc["is_limited"] = False
                print(f"\033[92m[UNLOCKED]\033[0m Account '{acc['name']}' limit reset period passed. Active again.")

        # STRICT PRIMARY -> FALLBACK ORDER (Account 1 first, then Account 2 if Acc 1 is limited)
        for acc in self.accounts:
            if not acc["is_limited"]:
                return acc

        return None

    def pace_account(self, account, min_interval=2.0):
        """
        Enforce a minimum interval (2.0s) between consecutive requests on this account.
        Queues incoming requests smoothly.
        """
        with self.lock:
            now = time.time()
            last_used = account.get("last_used_time", 0)
            elapsed = now - last_used
            if elapsed < min_interval:
                wait_time = min_interval - elapsed
                time.sleep(wait_time)

    def record_finish(self, account):
        """
        Record when a request actually finished so subsequent requests wait 2s from the END.
        """
        with self.lock:
            account["last_used_time"] = time.time()


account_mgr = AccountManager()


def resolve_model_and_effort(requested_model):
    """
    Parse an app model name into (base_model, effort_level).
    A base name without an effort suffix defaults to 'low'.
    """
    req = (requested_model or "sonnet-5.5-low").lower().strip()
    for base in BASE_MODELS:
        if req == base:
            return base, "low"
        for effort in EFFORT_LEVELS:
            if req == f"{base}-{effort}":
                return base, effort
    raise ValueError(f"Unknown model: {req}")


def render_anthropic_tools(tools):
    """
    Renders OpenAI tools list into Anthropic's native XML tool definition format.
    """
    lines = ["In this environment, you have access to a set of tools you can use to answer questions and execute tasks:\n<tools>"]
    for t in tools:
        fn = t.get("function", {})
        t_name = fn.get("name")
        t_desc = fn.get("description", "")
        t_params = fn.get("parameters", {})

        lines.append("<tool_description>")
        lines.append(f"<tool_name>{t_name}</tool_name>")
        lines.append(f"<description>{t_desc}</description>")
        lines.append("<parameters>")
        props = t_params.get("properties", {})
        reqs = t_params.get("required", [])
        for p_name, p_info in props.items():
            lines.append("<parameter>")
            lines.append(f"<name>{p_name}</name>")
            lines.append(f"<type>{p_info.get('type', 'string')}</type>")
            if "description" in p_info:
                lines.append(f"<description>{p_info['description']}</description>")
            if p_name in reqs:
                lines.append("<required>true</required>")
            lines.append("</parameter>")
        lines.append("</parameters>")
        lines.append("</tool_description>")
    lines.append("</tools>")
    lines.append(
        "\nTo call a tool, respond with a tool_call block in this format:\n"
        "<tool_call>\n"
        "<tool_name>$TOOL_NAME</tool_name>\n"
        "<parameters>\n"
        "<$PARAM_NAME>$PARAM_VALUE</$PARAM_NAME>\n"
        "</parameters>\n"
        "</tool_call>\n"
        "If you do not need to call any tool, answer directly without any <tool_call> tags."
    )
    return "\n".join(lines)


def parse_tool_calls(text):
    """
    Scans text for tool call tags:
    XML format:
    <tool_call>
    <tool_name>...</tool_name>
    <parameters>
    <param>val</param>
    </parameters>
    </tool_call>

    Or JSON format:
    <tool_call>
    {"name": "...", "arguments": {...}}
    </tool_call>

    Returns: (cleaned_text, tool_calls_list)
    """
    if not text:
        return text, []

    tool_calls = []

    pattern = re.compile(r"<tool_call>\s*(.*?)\s*</tool_call>", re.DOTALL | re.IGNORECASE)
    matches = pattern.findall(text)
    cleaned_text = pattern.sub("", text).strip()

    for m in matches:
        m_str = m.strip()

        # Case A: JSON format inside <tool_call>
        if m_str.startswith("{"):
            try:
                data = json.loads(m_str)
                name = data.get("name") or data.get("tool") or data.get("tool_name")
                args = data.get("arguments", data.get("parameters", {}))
                if name:
                    args_str = json.dumps(args, ensure_ascii=False) if isinstance(args, (dict, list)) else str(args)
                    tool_calls.append({
                        "id": f"call_{uuid.uuid4().hex[:12]}",
                        "type": "function",
                        "function": {
                            "name": name,
                            "arguments": args_str
                        }
                    })
                    continue
            except Exception:
                pass

        # Case B: Native XML format (<tool_name>...</tool_name><parameters>...</parameters>)
        name_match = re.search(r"<tool_name>\s*(.*?)\s*</tool_name>", m_str, re.DOTALL | re.IGNORECASE)
        name = name_match.group(1).strip() if name_match else None

        params_dict = {}
        params_match = re.search(r"<parameters>\s*(.*?)\s*</parameters>", m_str, re.DOTALL | re.IGNORECASE)
        if params_match:
            p_content = params_match.group(1).strip()
            for p in re.finditer(r"<([a-zA-Z0-9_-]+)>\s*(.*?)\s*</\1>", p_content, re.DOTALL):
                val = p.group(2).strip()
                try:
                    val = json.loads(val)
                except Exception:
                    pass
                params_dict[p.group(1)] = val

        if name:
            tool_calls.append({
                "id": f"call_{uuid.uuid4().hex[:12]}",
                "type": "function",
                "function": {
                    "name": name,
                    "arguments": json.dumps(params_dict, ensure_ascii=False)
                }
            })

    # Fallback: check markdown code blocks like ```tool_call ... ```
    if not tool_calls:
        md_pattern = re.compile(r"```(?:tool_call|json:tool_call)\s*(.*?)\s*```", re.DOTALL | re.IGNORECASE)
        md_matches = md_pattern.findall(text)
        if md_matches:
            cleaned_text = md_pattern.sub("", text).strip()
            for m in md_matches:
                try:
                    data = json.loads(m.strip())
                    name = data.get("name") or data.get("tool")
                    args = data.get("arguments", data.get("parameters", {}))
                    if name:
                        args_str = json.dumps(args, ensure_ascii=False) if isinstance(args, (dict, list)) else str(args)
                        tool_calls.append({
                            "id": f"call_{uuid.uuid4().hex[:12]}",
                            "type": "function",
                            "function": {
                                "name": name,
                                "arguments": args_str
                            }
                        })
                except Exception:
                    pass

    return cleaned_text, tool_calls


def format_messages_to_prompt(messages, tools=None):
    """Format client messages; only add tool instructions when tools are supplied."""
    if not tools and len(messages or []) == 1:
        only = messages[0]
        if str(only.get("role", "user")).lower() == "user":
            content = only.get("content", "")
            if isinstance(content, list):
                content = "\n".join(
                    item.get("text", "") for item in content
                    if isinstance(item, dict) and item.get("type") in ("text", "input_text")
                )
            if isinstance(content, str):
                return content

    system_parts = []

    if tools and isinstance(tools, list) and len(tools) > 0:
        system_parts.append(render_anthropic_tools(tools))

    conversation_parts = []
    for msg in messages:
        role = msg.get("role", "user").lower()
        content = msg.get("content", "")
        if isinstance(content, list):
            text_pieces = []
            for item in content:
                if isinstance(item, dict):
                    if item.get("type") == "text":
                        text_pieces.append(item.get("text", ""))
                    elif item.get("type") == "image_url":
                        text_pieces.append("[Image attached]")
            content = "\n".join(text_pieces)

        if role == "system":
            system_parts.append(content)
        elif role == "user":
            conversation_parts.append(f"User: {content}")
        elif role == "assistant":
            tool_calls = msg.get("tool_calls")
            if tool_calls and isinstance(tool_calls, list):
                tc_strings = []
                for tc in tool_calls:
                    fn = tc.get("function", {})
                    fn_name = fn.get("name")
                    raw_args = fn.get("arguments", "{}")
                    try:
                        args_dict = json.loads(raw_args) if isinstance(raw_args, str) else raw_args
                    except Exception:
                        args_dict = {}
                    p_xml = "".join([f"<{k}>{v}</{k}>" for k, v in args_dict.items()])
                    tc_strings.append(f"<tool_call>\n<tool_name>{fn_name}</tool_name>\n<parameters>\n{p_xml}\n</parameters>\n</tool_call>")
                tc_rendered = "\n".join(tc_strings)
                if content:
                    conversation_parts.append(f"Assistant: {content}\n{tc_rendered}")
                else:
                    conversation_parts.append(f"Assistant:\n{tc_rendered}")
            else:
                conversation_parts.append(f"Assistant: {content}")
        elif role == "tool":
            t_name = msg.get("name") or "tool"
            conversation_parts.append(f"<tool_response>\n<tool_name>{t_name}</tool_name>\n<output>\n{content}\n</output>\n</tool_response>")

    prompt_sections = []
    if system_parts:
        prompt_sections.append("\n\n".join(system_parts) + "\n\n")

    if conversation_parts:
        prompt_sections.extend(conversation_parts)

    return "\n\n".join(prompt_sections)


class ClaudeOpenAIHandler(BaseHTTPRequestHandler):
    def _send_json(self, data, status=200):
        try:
            body = json.dumps(data, ensure_ascii=False).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Access-Control-Allow-Origin", "*")
            self.send_header("Access-Control-Allow-Headers", "*")
            self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def do_OPTIONS(self):
        self.send_response(200)
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Headers", "*")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        self.end_headers()

    def do_GET(self):
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path.rstrip("/")

        # Root status
        if path in ("", "/status"):
            acc_status = []
            for a in account_mgr.accounts:
                status_str = "RATE LIMITED" if a["is_limited"] else "ACTIVE"
                acc_status.append({"account": a["name"], "status": status_str})

            self._send_json({
                "status": "online",
                "service": "Claude OpenAI-Compatible Multi-Account API",
                "total_models": len(ALL_MODELS),
                "models": ALL_MODELS,
                "accounts": acc_status,
                "endpoints": {
                    "models": "/v1/models",
                    "chat_completions": "/v1/chat/completions"
                }
            })
            return

        # Model list endpoint
        if path in ("/v1/models", "/models"):
            now = int(time.time())
            model_items = [
                {
                    "id": m_id,
                    "object": "model",
                    "created": now,
                    "owned_by": "anthropic",
                    "permission": [],
                    "root": m_id,
                    "parent": None
                }
                for m_id in ALL_MODELS
            ]
            self._send_json({"object": "list", "data": model_items})
            return

        self.send_error(404, "Endpoint Not Found")

    def do_POST(self):
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path.rstrip("/")

        if path not in ("/v1/chat/completions", "/chat/completions"):
            self.send_error(404, "Endpoint Not Found")
            return

        content_len = int(self.headers.get("Content-Length", 0))
        post_data = self.rfile.read(content_len).decode("utf-8")
        try:
            body = json.loads(post_data) if post_data else {}
        except Exception:
            self._send_json({"error": {"message": "Invalid JSON body", "type": "invalid_request_error"}}, 400)
            return

        requested_model = body.get("model", "sonnet-5.5-low")
        try:
            base_model, effort = resolve_model_and_effort(requested_model)
        except ValueError as error:
            self._send_json({"error": {"message": str(error), "type": "invalid_request_error"}}, 400)
            return
        messages = body.get("messages", [])
        tools = body.get("tools", [])
        stream = bool(body.get("stream", False))

        prompt = format_messages_to_prompt(messages, tools=tools)
        if not prompt:
            self._send_json({"error": {"message": "Prompt is empty", "type": "invalid_request_error"}}, 400)
            return

        # Execute completion with multi-account rotation loop
        self._execute_with_rotation(prompt, requested_model, base_model, effort, stream)

    def _execute_with_rotation(self, prompt, requested_model, base_model, effort, stream):
        max_attempts = max(1, len(account_mgr.accounts))
        attempts = 0
        claude_model = CLAUDE_MODEL_IDS.get(base_model)

        while attempts < max_attempts:
            account = account_mgr.get_active_account()
            if not account:
                break

            org_id = account_mgr.ensure_org_id(account)
            if not org_id:
                account_mgr.mark_rate_limited(account)
                attempts += 1
                continue

            chat_id = str(uuid.uuid4())
            headers = account_mgr.get_headers(account)

            # Step 1: Create chat conversation
            url_create = f"https://claude.ai/api/organizations/{org_id}/chat_conversations"
            try:
                r_create = requests.post(url_create, headers=headers, json={"uuid": chat_id, "name": ""}, impersonate="chrome110", timeout=15)
                if r_create.status_code not in (200, 201):
                    # Check for rate limit or session invalidation
                    if r_create.status_code in (429, 401, 403):
                        account_mgr.mark_rate_limited(account)
                        attempts += 1
                        continue
            except Exception as e:
                print(f"[WARN] Account {account['name']} error on create chat: {e}")
                account_mgr.mark_rate_limited(account)
                attempts += 1
                continue

            # Step 2: Send message to /completion
            # Enforce 2.0s pacing between requests on this account
            account_mgr.pace_account(account, min_interval=2.0)

            url_comp = f"https://claude.ai/api/organizations/{org_id}/chat_conversations/{chat_id}/completion"
            payload = {
                "attachments": [],
                "files": [],
                "prompt": prompt,
                "timezone": "UTC",
                "locale": "en-US",
                "model": claude_model,
                "effort": effort,
                "thinking_mode": "auto",
                "turn_message_uuids": {
                    "human_message_uuid": str(uuid.uuid4()),
                    "assistant_message_uuid": str(uuid.uuid4()),
                },
                "sync_sources": [],
                "completion_request_id": str(uuid.uuid4()),
                "rendering_mode": "messages",
                "create_conversation_params": {
                    "name": "",
                    "model": claude_model,
                    "include_conversation_preferences": True,
                    "paprika_mode": None,
                    "compass_mode": None,
                    "tool_search_mode": "auto",
                    "is_temporary": False,
                    "chat_memory_mode": "enabled",
                    "enabled_imagine": True,
                },
            }

            try:
                r_comp = requests.post(url_comp, headers=headers, json=payload, impersonate="chrome110", timeout=90)
                
                # Check rate limit indicators
                if r_comp.status_code == 429 or "rate_limit" in r_comp.text.lower() or "overloaded" in r_comp.text.lower():
                    resets_at = None
                    try:
                        match = re.search(r'"resetsAt"\s*:\s*"?(\d+)"?', r_comp.text)
                        if match:
                            raw_val = float(match.group(1))
                            if raw_val > 1e11:
                                raw_val = raw_val / 1000.0
                            if raw_val > time.time():
                                resets_at = raw_val
                    except Exception:
                        pass
                    cooldown = max(10, resets_at - time.time()) if resets_at else 15
                    account_mgr.mark_rate_limited(account, resets_at=resets_at, cooldown=cooldown)
                    attempts += 1
                    try:
                        requests.delete(f"{url_create}/{chat_id}", headers=headers, json=chat_id, impersonate="chrome110")
                    except Exception:
                        pass
                    continue

                if r_comp.status_code != 200:
                    print(f"[WARN] Claude API status {r_comp.status_code}: {r_comp.text[:150]}")
                    account_mgr.mark_rate_limited(account, cooldown=15)
                    attempts += 1
                    try:
                        requests.delete(f"{url_create}/{chat_id}", headers=headers, json=chat_id, impersonate="chrome110")
                    except Exception:
                        pass
                    continue

                # Parse completion chunks
                lines = r_comp.text.splitlines()
                completions = []
                for line in lines:
                    if line.startswith("data:"):
                        data_str = line[5:].strip()
                        try:
                            d = json.loads(data_str)
                            if "completion" in d:
                                completions.append(d["completion"])
                            elif "error" in d:
                                if "rate" in str(d["error"]).lower():
                                    raise ValueError("rate_limit")
                        except ValueError:
                            raise
                        except Exception:
                            pass

                full_answer = "".join(completions).strip()
                if not full_answer:
                    # Retry next account if empty response
                    account_mgr.mark_rate_limited(account, cooldown=10)
                    attempts += 1
                    try:
                        requests.delete(f"{url_create}/{chat_id}", headers=headers, json=chat_id, impersonate="chrome110")
                    except Exception:
                        pass
                    continue

                # Cleanup chat conversation in background to keep account clean
                try:
                    requests.delete(f"{url_create}/{chat_id}", headers=headers, json=chat_id, impersonate="chrome110")
                except Exception:
                    pass

                # Parse tool calls from completion
                cleaned_text, tool_calls = parse_tool_calls(full_answer)

                # Return successful response
                if stream:
                    self._send_streaming_response(cleaned_text, requested_model, tool_calls=tool_calls)
                else:
                    self._send_standard_response(cleaned_text, requested_model, tool_calls=tool_calls)
                return

            except ValueError:
                account_mgr.mark_rate_limited(account, cooldown=15)
                attempts += 1
                try:
                    requests.delete(f"{url_create}/{chat_id}", headers=headers, json=chat_id, impersonate="chrome110")
                except Exception:
                    pass
                continue
            except Exception as e:
                print(f"[ERROR] Exception during completion with {account['name']}: {e}")
                account_mgr.mark_rate_limited(account, cooldown=15)
                attempts += 1
                try:
                    requests.delete(f"{url_create}/{chat_id}", headers=headers, json=chat_id, impersonate="chrome110")
                except Exception:
                    pass
                continue
            finally:
                account_mgr.record_finish(account)

        # If all accounts are exhausted
        self._send_all_rate_limited_error()

    def _send_standard_response(self, text, model_name, tool_calls=None):
        res_id = f"chatcmpl-{uuid.uuid4()}"
        now = int(time.time())

        # When tool_calls are present, OpenAI convention sets content to null
        msg = {
            "role": "assistant",
            "content": None if tool_calls else (text or "")
        }
        finish_reason = "stop"
        if tool_calls:
            msg["tool_calls"] = tool_calls
            finish_reason = "tool_calls"

        resp = {
            "id": res_id,
            "object": "chat.completion",
            "created": now,
            "model": model_name,
            "choices": [
                {
                    "index": 0,
                    "message": msg,
                    "finish_reason": finish_reason
                }
            ],
            "usage": {
                "prompt_tokens": len(text or "") // 4,
                "completion_tokens": len(text or "") // 4,
                "total_tokens": (len(text or "") // 4) * 2
            }
        }
        self._send_json(resp, 200)

    def _send_streaming_response(self, text, model_name, tool_calls=None):
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream; charset=utf-8")
        self.send_header("Cache-Control", "no-cache")
        self.send_header("Connection", "keep-alive")
        self.send_header("Access-Control-Allow-Origin", "*")
        self.end_headers()

        res_id = f"chatcmpl-{uuid.uuid4()}"
        now = int(time.time())

        try:
            if tool_calls:
                # Stream tool call chunk (content: null)
                tc_delta = []
                for idx, tc in enumerate(tool_calls):
                    tc_delta.append({
                        "index": idx,
                        "id": tc["id"],
                        "type": "function",
                        "function": {
                            "name": tc["function"]["name"],
                            "arguments": tc["function"]["arguments"]
                        }
                    })

                chunk = {
                    "id": res_id,
                    "object": "chat.completion.chunk",
                    "created": now,
                    "model": model_name,
                    "choices": [
                        {
                            "index": 0,
                            "delta": {
                                "role": "assistant",
                                "content": None,
                                "tool_calls": tc_delta
                            },
                            "finish_reason": None
                        }
                    ]
                }
                self.wfile.write(f"data: {json.dumps(chunk, ensure_ascii=False)}\n\n".encode("utf-8"))
                self.wfile.flush()

                # End chunk with finish_reason: tool_calls
                end_chunk = {
                    "id": res_id,
                    "object": "chat.completion.chunk",
                    "created": now,
                    "model": model_name,
                    "choices": [
                        {"index": 0, "delta": {}, "finish_reason": "tool_calls"}
                    ]
                }
                self.wfile.write(f"data: {json.dumps(end_chunk, ensure_ascii=False)}\n\n".encode("utf-8"))
                self.wfile.write(b"data: [DONE]\n\n")
                self.wfile.flush()
            else:
                # Normal text streaming
                words = re.findall(r"\S+|\s+", text or "")
                for w in words:
                    chunk = {
                        "id": res_id,
                        "object": "chat.completion.chunk",
                        "created": now,
                        "model": model_name,
                        "choices": [
                            {
                                "index": 0,
                                "delta": {"content": w},
                                "finish_reason": None
                            }
                        ]
                    }
                    line = f"data: {json.dumps(chunk, ensure_ascii=False)}\n\n".encode("utf-8")
                    self.wfile.write(line)
                    self.wfile.flush()
                    time.sleep(0.005)

                end_chunk = {
                    "id": res_id,
                    "object": "chat.completion.chunk",
                    "created": now,
                    "model": model_name,
                    "choices": [
                        {"index": 0, "delta": {}, "finish_reason": "stop"}
                    ]
                }
                self.wfile.write(f"data: {json.dumps(end_chunk, ensure_ascii=False)}\n\n".encode("utf-8"))
                self.wfile.write(b"data: [DONE]\n\n")
                self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError):
            pass
        finally:
            self.close_connection = True

    def _send_all_rate_limited_error(self):
        err = {
            "error": {
                "message": "All Claude accounts have reached their rate limits. Please wait or add more cookies.",
                "type": "rate_limit_exceeded",
                "param": None,
                "code": 429
            }
        }
        self._send_json(err, status=429)


class ClaudeHTTPServer(ThreadingHTTPServer):
    allow_reuse_address = True
    daemon_threads = True

def main():
    parser = argparse.ArgumentParser(description="Claude Universal OpenAI API Server")
    parser.add_argument("--port", type=int, default=8000, help="Port to listen on (default 8000)")
    parser.add_argument("--host", type=str, default="0.0.0.0", help="Host to listen on (default 0.0.0.0)")
    args = parser.parse_args()

    server_addr = (args.host, args.port)
    httpd = ClaudeHTTPServer(server_addr, ClaudeOpenAIHandler)

    print(f"\n\033[1m\033[92m==================================================\033[0m")
    print(f"\033[1m\033[92m   Claude Universal OpenAI API Server Started!   \033[0m")
    print(f"\033[1m\033[92m==================================================\033[0m")
    print(f"📡 API Base URL: \033[1m\033[96mhttp://127.0.0.1:{args.port}/v1\033[0m")
    print(f"📋 Model List:   \033[1m\033[96mhttp://127.0.0.1:{args.port}/v1/models\033[0m")
    print(f"📊 Status Page:  \033[1m\033[96mhttp://127.0.0.1:{args.port}/status\033[0m")
    print(f"👥 Active Accounts: {len(account_mgr.accounts)}")
    print(f"🎯 Total Models:    {len(ALL_MODELS)} (3 base models x 5 effort levels)")
    print(f"\033[90mPress Ctrl+C to stop the server.\033[0m\n")

    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        print("\n[STOP] Server stopped by user.")


if __name__ == "__main__":
    main()
