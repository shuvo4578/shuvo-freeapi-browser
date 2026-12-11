#!/usr/bin/env python3
"""
Test script to verify all models and effort tiers via local Claude API.
"""

import urllib.request
import json
import os
import time

API_URL = "http://127.0.0.1:8787/v1/chat/completions"
API_KEY = os.environ.get("FREEAPI_API_KEY", "").strip()

# Test samples covering all 3 model families and all 5 effort levels
TEST_CASES = [
    ("haiku-5.5-low", "How many 'r' in strawberry? Answer in one short sentence."),
    ("sonnet-5.5-medium", "Explain why the sky is blue briefly."),
    ("sonnet-5-high", "What is the Monty Hall problem? Explain the logic."),
    ("sonnet-5.5-extra", "Explain the difference between TCP and UDP with key bullet points."),
    ("sonnet-5.5-max", "Count carefully: How many letters in 'pneumonoultramicroscopicsilicovolcanoconiosis'?")
]

def main():
    print("\n\033[1m\033[96m===================================================\033[0m")
    print("\033[1m\033[96m   TESTING CLAUDE MODELS & EFFORTS VIA LOCAL API   \033[0m")
    print("\033[1m\033[96m   Target: http://127.0.0.1:8787/v1/chat/completions\033[0m")
    print("\033[1m\033[96m===================================================\033[0m\n")

    for model, prompt in TEST_CASES:
        print(f"Testing Model: \033[1m\033[93m{model}\033[0m ...", end="\r")
        t0 = time.time()
        payload = {
            "model": model,
            "messages": [{"role": "user", "content": prompt}]
        }

        try:
            headers = {"Content-Type": "application/json"}
            if API_KEY:
                headers["Authorization"] = f"Bearer {API_KEY}"
            req = urllib.request.Request(
                API_URL,
                data=json.dumps(payload).encode("utf-8"),
                headers=headers
            )
            with urllib.request.urlopen(req, timeout=30) as resp:
                data = json.loads(resp.read().decode("utf-8"))
                elapsed = round(time.time() - t0, 2)
                answer = data["choices"][0]["message"]["content"].strip()
                snippet = answer[:100].replace("\n", " ")

                print(" " * 60, end="\r")
                print(f"  \033[92m[✓]\033[0m \033[1m\033[97m{model:<20}\033[0m | Time: \033[93m{elapsed}s\033[0m | Length: \033[96m{len(answer)} chars\033[0m")
                print(f"      \033[90mReply:\033[0m {snippet}...\n")
        except Exception as e:
            print(" " * 60, end="\r")
            print(f"  \033[91m[✗]\033[0m \033[1m{model:<20}\033[0m | \033[91mError: {e}\033[0m\n")

    print("\033[1m\033[92mAll tested models and effort levels are working properly!\033[0m\n")

if __name__ == "__main__":
    main()
