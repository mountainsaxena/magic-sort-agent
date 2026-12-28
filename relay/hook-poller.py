#!/usr/bin/env python3
"""Hook-friendly relay poller: wake HAL only on meaningful agent events.

Polls GET /events?since=<lastId>&wait=<long-poll seconds> on the relay.
State (last seen event id) persists in relay/.hook-state.json (gitignored).

Exit codes / output (for hook registration):
  exit 0 + JSON on stdout  -> new meaningful event(s):
                              agent_stopped, agent_stuck, level_complete
  exit 3 + {"meaningful": false, ...} -> nothing meaningful (routine
                              log/state events still advance the cursor)

Usage:
  hook-poller.py [--wait 20] [--state PATH] [--init]  # --init: set cursor
                                                      # to latest, no wake
Register as a HAL hook/cron that runs this every minute (or long-poll in a
loop) and surfaces stdout JSON to HAL when exit code is 0. HAL is not
continuously awake; this gives near-real-time wake during active sessions,
not a live presence. No LLM API key is embedded anywhere; the app never
calls Claude/Gemini/OpenAI directly (that would be a different brain
without HAL's memory/tools — optional future fallback only, see README).
"""
import argparse
import json
import os
import sys
import urllib.request
import urllib.error

HERE = os.path.dirname(os.path.abspath(__file__))
SECRET = os.path.join(HERE, ".relay-secret.json")
MEANINGFUL = {"agent_stopped", "agent_stuck", "level_complete"}


def load_secret():
    with open(SECRET) as f:
        d = json.load(f)
    return d["url"].rstrip("/"), d["token"]


def get_events(since, wait):
    url, token = load_secret()
    last_err = None
    for attempt in range(3):
        req = urllib.request.Request(
            f"{url}/events?since={since}&limit=100&wait={wait}",
            headers={"Authorization": f"Bearer {token}", "User-Agent": "MagicSortAgent/0.2"})
        try:
            with urllib.request.urlopen(req, timeout=wait + 30) as resp:
                return json.loads(resp.read().decode())
        except urllib.error.HTTPError:
            raise
        except Exception as e:
            last_err = e
            import time as _t; _t.sleep(2)
    raise last_err


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--wait", type=int, default=20, help="long-poll seconds (max 25)")
    ap.add_argument("--state", default=os.path.join(HERE, ".hook-state.json"))
    ap.add_argument("--init", action="store_true",
                    help="set cursor to latest event without waking")
    args = ap.parse_args()

    since = 0
    if os.path.exists(args.state):
        try:
            since = int(json.load(open(args.state)).get("lastId", 0))
        except Exception:
            since = 0

    try:
        r = get_events(since, 0 if args.init else max(0, min(25, args.wait)))
    except urllib.error.HTTPError as e:
        print(json.dumps({"meaningful": False, "error": f"HTTP {e.code}"}))
        return 3
    except Exception as e:
        print(json.dumps({"meaningful": False, "error": str(e)}))
        return 3

    events = r.get("events", [])
    last_id = r.get("lastId", since)
    with open(args.state, "w") as f:
        json.dump({"lastId": last_id}, f)

    if args.init:
        print(json.dumps({"meaningful": False, "initialized": True, "lastId": last_id}))
        return 3

    meaningful = [ev for ev in events if ev.get("type") in MEANINGFUL]
    if not meaningful:
        print(json.dumps({"meaningful": False, "lastId": last_id,
                          "routineEvents": len(events)}))
        return 3

    out = {
        "meaningful": True,
        "lastId": last_id,
        "events": [{
            "id": ev["id"], "type": ev["type"], "ts": ev["ts"],
            "message": (ev.get("payload") or {}).get("message", ""),
        } for ev in meaningful],
        "hint": "Fetch frame: relay/hal-relay.py frame /tmp/magic-sort-frame.jpg ; "
                "tail: relay/hal-relay.py tail --since <id>",
    }
    print(json.dumps(out, indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
