#!/usr/bin/env python3
"""HAL-side CLI for the Magic Sort Agent relay.

Reads URL+token from relay/.relay-secret.json (gitignored, never printed).
Usage:
  hal-relay.py health
  hal-relay.py tail [--since ID] [--limit N] [--follow] [--seconds S]
  hal-relay.py frame [output.jpg]
  hal-relay.py cmd stop|pause|resume|retry-read
  hal-relay.py cmd tap-pair FROM TO
  hal-relay.py cmd set-calibration key=value [key=value ...]
"""
import argparse
import base64
import json
import os
import subprocess
import sys
import time
import urllib.request
import urllib.error

SECRET = os.path.join(os.path.dirname(os.path.abspath(__file__)), ".relay-secret.json")


def load():
    with open(SECRET) as f:
        d = json.load(f)
    return d["url"].rstrip("/"), d["token"]


def curl_get(path):
    """GET via curl (HTTP/2): large responses truncate through the VM
    egress proxy under urllib (IncompleteRead on tail). Token goes via
    curl config on stdin, never argv."""
    url, token = load()
    cfg = (f'url = "{url}{path}"\n'
           f'header = "Authorization: Bearer {token}"\n'
           f'header = "User-Agent: MagicSortAgent/0.3"\n'
           f'fail\nsilent\nshow-error\n')
    last_err = None
    for attempt in range(4):
        r = subprocess.run(["curl", "-K", "-"], input=cfg.encode(),
                           capture_output=True, timeout=60)
        if r.returncode == 0 and r.stdout:
            return r.stdout
        last_err = r.stderr.decode(errors="replace")[:300]
        time.sleep(2)
    print(f"curl GET {path} failed after retries: {last_err}", file=sys.stderr)
    sys.exit(1)


def call(method, path, body=None, raw=False):
    if method == "GET" and body is None:
        payload = curl_get(path)
        if raw:
            return payload, {}
        return json.loads(payload.decode())
    url, token = load()
    data = None
    headers = {"Authorization": f"Bearer {token}", "User-Agent": "MagicSortAgent/0.3"}
    if body is not None:
        data = json.dumps(body).encode()
        headers["Content-Type"] = "application/json"
    last_err = None
    for attempt in range(4):
        req = urllib.request.Request(url + path, data=data, method=method, headers=headers)
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                payload = resp.read()
                meta = dict(resp.headers)
            break
        except urllib.error.HTTPError as e:
            print(f"HTTP {e.code}: {e.read().decode(errors='replace')[:300]}", file=sys.stderr)
            sys.exit(1)
        except Exception as e:  # egress proxy occasionally drops responses
            last_err = e
            time.sleep(2)
    else:
        print(f"request failed after retries: {last_err}", file=sys.stderr)
        sys.exit(1)
    if raw:
        return payload, meta
    return json.loads(payload.decode())


def print_event(ev):
    p = ev.get("payload") or {}
    ts = time.strftime("%H:%M:%S", time.localtime(ev["ts"] / 1000))
    msg = p.get("message", "")
    print(f"[{ev['id']}] {ts} {ev['type']}: {msg}")
    data = p.get("data") or {}
    if data.get("board"):
        print(data["board"])
    if ev["type"] == "state" and data.get("bottles"):
        for b in data["bottles"]:
            samples = "; ".join(b.get("samples") or [])
            if samples:
                print(f"  bottle[{b['index']}] {b['kind']} samples: {samples}")


def main():
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="cmd_name", required=True)
    sub.add_parser("health")
    t = sub.add_parser("tail")
    t.add_argument("--since", type=int, default=0)
    # Small pages: state events carry full samples; limit=50 responses
    # truncated through the VM proxy (IncompleteRead). Page with --since.
    t.add_argument("--limit", type=int, default=5)
    t.add_argument("--follow", action="store_true")
    t.add_argument("--seconds", type=int, default=120)
    f = sub.add_parser("frame")
    f.add_argument("output", nargs="?", default="/tmp/magic-sort-frame.jpg")
    c = sub.add_parser("cmd")
    c.add_argument("type")
    c.add_argument("args", nargs="*")
    args = ap.parse_args()

    if args.cmd_name == "health":
        print(json.dumps(call("GET", "/health"), indent=2))
    elif args.cmd_name == "tail":
        since = args.since
        deadline = time.time() + args.seconds
        while True:
            r = call("GET", f"/events?since={since}&limit={args.limit}")
            for ev in r["events"]:
                print_event(ev)
            since = r["lastId"]
            if not args.follow or time.time() >= deadline:
                print(f"-- lastId={since}")
                break
            time.sleep(2)
    elif args.cmd_name == "frame":
        # curl for the frame: large responses truncate through the VM
        # egress proxy under urllib; curl (HTTP/2) is reliable. Token goes
        # via curl config on stdin, never argv.
        url, token = load()
        cfg = (f'url = "{url}/latest-frame"\n'
               f'header = "Authorization: Bearer {token}"\n'
               f'header = "User-Agent: MagicSortAgent/0.3"\n'
               f'output = "{args.output}"\n')
        r = subprocess.run(["curl", "-sS", "-K", "-"], input=cfg.encode(),
                           capture_output=True, timeout=60)
        if r.returncode != 0:
            print(f"curl frame fetch failed: {r.stderr.decode()[:200]}", file=sys.stderr)
            sys.exit(1)
        size = os.path.getsize(args.output)
        print(f"frame saved: {args.output} ({size} bytes)")
    elif args.cmd_name == "cmd":
        params = {}
        if args.type == "tap-pair":
            if len(args.args) != 2:
                print("usage: cmd tap-pair FROM TO", file=sys.stderr); sys.exit(2)
            params = {"from": int(args.args[0]), "to": int(args.args[1])}
        elif args.type == "set-calibration":
            for kv in args.args:
                k, _, v = kv.partition("=")
                params[k] = float(v)
        r = call("POST", "/command", {"type": args.type, "params": params})
        print(json.dumps(r))


if __name__ == "__main__":
    main()
