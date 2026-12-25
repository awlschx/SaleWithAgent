"""Measured local benchmark; run against a disposable test database/accounts."""
import argparse
import asyncio
import json
import math
import os
import re
import socket
import subprocess
import sys
import time
import uuid
from collections import defaultdict
from pathlib import Path
from urllib.parse import urlsplit

import httpx


def stats(values):
    values = sorted(values)
    if not values:
        return {"n": 0}
    def q(p):
        return round(values[math.ceil(p * len(values)) - 1], 3)
    return {"n": len(values), "p50": q(.5), "p95": q(.95), "p99": q(.99),
            "mean": round(sum(values) / len(values), 3)}


def coverage_ms(intervals):
    """Union of model-call intervals: overlapping inference isn't counted twice."""
    total = 0
    last_end = 0
    for start, end in sorted(intervals):
        total += max(0, end - max(start, last_end))
        last_end = max(last_end, end)
    return total / 1e6


def save(path, value):
    Path(path).parent.mkdir(parents=True, exist_ok=True)
    Path(path).write_text(json.dumps(value, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(value, ensure_ascii=False, indent=2))


async def sse_events(response):
    event, data = "message", []
    async for line in response.aiter_lines():
        if not line:
            if data:
                yield event, json.loads("\n".join(data))
            event, data = "message", []
        elif line.startswith("event:"):
            event = line[6:].strip()
        elif line.startswith("data:"):
            data.append(line[5:].lstrip(" "))
    if data:
        yield event, json.loads("\n".join(data))


def turn_success(row, expected_tool):
    return (row["http_status"] == 200 and row["done_status"] == "SENT"
            and row["persisted"] and row.get("nonempty_answer", False)
            and row["error"] is None and (not expected_tool or expected_tool in row["tools"]))


def catalog_search_case(payload):
    """Build a query from actual UTF-8 JSON, not a shell-decoded product name."""
    if payload.get("code") != 200:
        raise ValueError("Catalog API returned a business error")
    items = (payload.get("data") or {}).get("items") or []
    for item in items:
        name = item.get("name")
        if isinstance(name, str) and name.strip() and item.get("id") is not None:
            name = name.strip()
            return f"请搜索商品：{name}。列出匹配的商品和当前价格。", {"product_id": item["id"], "product_name": name}
    raise ValueError("Catalog has no usable product")


_DIAGNOSTIC_COUNTERS = re.compile(
    r"^agent_(?:intent_route_decisions|planner_tool_selected|planner_invalid|tool_calls|fallbacks|turns)_total\{")


async def metric_snapshot(client, base):
    try:
        response = await client.get(base + "/metrics", timeout=5)
        response.raise_for_status()
        result = {}
        for line in response.text.splitlines():
            if _DIAGNOSTIC_COUNTERS.match(line):
                label, value = line.rsplit(" ", 1)
                result[label] = float(value)
        return result
    except (httpx.HTTPError, ValueError):
        return None


def metric_delta(before, after):
    if before is None or after is None:
        return None
    # A process restart makes counter differences invalid.
    if any(after.get(name, 0) < value for name, value in before.items()):
        return None
    return {name: round(value - before.get(name, 0), 6) for name, value in after.items()
            if value > before.get(name, 0)}


async def turn(client, base, session, message, level, expected_tool):
    token = os.environ[session["token_env"]]
    trace = "bench-" + uuid.uuid4().hex
    start = time.perf_counter()
    row = {"trace": trace, "concurrency": level, "http_status": None, "tools": [],
           "done_status": None, "persisted": False, "error": None, "start_ms": None}
    try:
        async with client.stream("POST", f"{base}/api/support/conversations/{session['conversation_id']}/messages/stream",
                                 headers={"Authorization": "Bearer " + token, "X-Request-Id": trace,
                                          "Idempotency-Key": trace, "Accept": "text/event-stream"},
                                 json={"content": message, "clientMessageId": trace}) as response:
            row["http_status"] = response.status_code
            if response.status_code == 200 and "text/event-stream" in response.headers.get("content-type", ""):
                async for event, data in sse_events(response):
                    if event == "start":
                        row["start_ms"] = (time.perf_counter() - start) * 1000
                    elif event == "tool":
                        row["tools"].append(data.get("name"))
                    elif event == "persisted":
                        row["persisted"] = True
                    elif event == "error":
                        row["error"] = "sse_error"
                    elif event == "done":
                        row["done_status"] = data.get("status")
                        row["nonempty_answer"] = bool(str(data.get("content") or "").strip())
                        break
            else:
                row["error"] = "non_sse_or_non_200"
    except Exception as e:
        row["error"] = type(e).__name__
    row["duration_ms"] = (time.perf_counter() - start) * 1000
    row["sse_completed"] = turn_success(row, None)
    row["success"] = turn_success(row, expected_tool)
    return row


async def probe(client, base, path):
    start = time.perf_counter()
    try:
        response = await client.get(base + path)
        return {"path": path, "status": response.status_code, "success": response.status_code == 200
                and response.json().get("code") == 200, "ms": (time.perf_counter() - start) * 1000}
    except Exception as e:
        return {"path": path, "success": False, "error": type(e).__name__}


def windows_listener_count(port):
    """Independent local evidence; never count a failed CIM query as absence."""
    if os.name != "nt":
        return None
    command = ("$ErrorActionPreference='Stop'; "
               "@(Get-NetTCPConnection -State Listen | Where-Object { "
               f"$_.LocalPort -eq {int(port)}" + " }).Count")
    try:
        result = subprocess.run(["powershell.exe", "-NoProfile", "-NonInteractive", "-Command", command],
                                capture_output=True, text=True, timeout=10, check=True)
        return int(result.stdout.strip())
    except (OSError, ValueError, subprocess.SubprocessError):
        return None


def socket_failure_state(error, listeners=None):
    code = getattr(error, "winerror", None) or error.errno
    if isinstance(error, ConnectionRefusedError) or code in (61, 111, 10061):
        return "offline"
    if (isinstance(error, TimeoutError) or code in (60, 110, 10060)) and listeners == 0:
        return "offline"
    return "unknown"


async def python_state(client, base):
    try:
        response = await client.get(base + "/openapi.json", timeout=3)
        return "online" if response.status_code == 200 else "unknown"
    except httpx.RequestError as http_error:
        # ConnectTimeout can occur on Windows after stopping the listener. Recheck
        # TCP independently; only local timeout + confirmed no listener qualifies.
        url = urlsplit(base)
        port = url.port or (443 if url.scheme == "https" else 80)
        try:
            sock = await asyncio.to_thread(socket.create_connection, (url.hostname, port), 2)
            sock.close()
        except OSError as e:
            state = socket_failure_state(e)
            count = None
            if state == "unknown" and url.hostname in ("localhost", "127.0.0.1", "::1") and (
                    isinstance(e, TimeoutError) or (getattr(e, "winerror", None) or e.errno) in (60, 110, 10060)):
                count = await asyncio.to_thread(windows_listener_count, port)
                state = socket_failure_state(e, count)
            if state == "unknown":
                print(f"Python probe inconclusive: HTTP={type(http_error).__name__}, TCP={type(e).__name__}, "
                      f"errno={e.errno}, winerror={getattr(e, 'winerror', None)}, listener_count={count}", file=sys.stderr)
            return state
        print(f"Python probe inconclusive: HTTP={type(http_error).__name__}, TCP connected", file=sys.stderr)
        return "unknown"
    except httpx.HTTPError:
        return "unknown"


async def run(args):
    async with httpx.AsyncClient(timeout=args.timeout, trust_env=False,
                                 limits=httpx.Limits(max_connections=100, max_keepalive_connections=100)) as client:
        if args.mode == "mall":
            state = await python_state(client, args.python)
            if state != args.phase:
                raise SystemExit(f"Python state {state}; expected {args.phase}. No fault result recorded.")
            rows = []
            for _ in range(args.rounds):
                rows.extend(await asyncio.gather(*(probe(client, args.java, p) for p in args.paths)))
            if await python_state(client, args.python) != args.phase:
                raise SystemExit("Python state changed during test; trial invalid")
            save(args.output, {"phase": state, "requests": len(rows), "successes": sum(r["success"] for r in rows),
                               "success_rate": sum(r["success"] for r in rows) / len(rows), "rows": rows})
            return
        if await python_state(client, args.python) != "online":
            raise SystemExit("Python unreachable or state unknown; real Agent benchmark cannot run")
        if not (await probe(client, args.java, "/api/categories"))["success"]:
            raise SystemExit("Java category API unavailable; no benchmark recorded")
        message = args.message
        scenario = {"kind": "manual"}
        if args.catalog_search:
            response = await client.get(args.java + "/api/products?page=1&size=10")
            response.raise_for_status()
            message, catalog_item = catalog_search_case(response.json())
            scenario = {"kind": "catalog_search", **catalog_item}
            print("Catalog search case: " + json.dumps(scenario, ensure_ascii=True), flush=True)
        levels = sorted(set(args.levels))
        if args.sessions:
            sessions = json.loads(Path(args.sessions).read_text(encoding="utf-8-sig"))
        else:
            token = os.getenv(args.test_account_token_env)
            if not token:
                raise SystemExit("Missing test-account token in the specified environment variable")
            response = await client.get(args.java + "/api/support/conversations",
                                        params={"page": 1, "size": max(levels)},
                                        headers={"Authorization": "Bearer " + token})
            response.raise_for_status()
            page = response.json()
            if page.get("code") != 200:
                raise SystemExit("Unable to list conversations for the test account")
            sessions = [{"conversation_id": item["id"], "token_env": args.test_account_token_env}
                        for item in page["data"]["items"]]
            if len(sessions) < max(levels):
                raise SystemExit(f"Found {len(sessions)} test conversations; concurrency {max(levels)} needs "
                                 f"{max(levels)}. Supply additional test conversations in --sessions.")
        if min(levels) < 1 or max(levels) > len(sessions) or len({s['conversation_id'] for s in sessions}) != len(sessions):
            raise SystemExit("Provide distinct test conversation IDs, at least as many as peak concurrency")
        for s in sessions:
            if not os.getenv(s["token_env"]):
                raise SystemExit("Missing test token environment variable: " + s["token_env"])
            r = await client.get(f"{args.java}/api/support/conversations/{s['conversation_id']}/messages?limit=1",
                                 headers={"Authorization": "Bearer " + os.environ[s["token_env"]]})
            if r.status_code != 200 or r.json().get("code") != 200:
                raise SystemExit("Test conversation not accessible; check ID and token")
        rows = []
        batches = []
        for level in levels:
            for _ in range(args.rounds):
                before = await metric_snapshot(client, args.python)
                batch = await asyncio.gather(*(turn(client, args.java, s, message, level, args.expected_tool)
                                               for s in sessions[:level]))
                after = await metric_snapshot(client, args.python)
                rows.extend(batch)
                batches.append({"concurrency": level, "traces": [r["trace"] for r in batch],
                                "metric_delta": metric_delta(before, after)})
                print(f"concurrency={level}: {sum(r['success'] for r in batch)}/{len(batch)} successful", flush=True)
            # Save completed levels so partial tests remain available.
            save(args.output, {"rows": rows, "batches": batches, "scenario": scenario, "levels": levels,
                               "rounds": args.rounds, "expected_tool": args.expected_tool})


def summarize(args):
    rows = json.loads(Path(args.results).read_text(encoding="utf-8"))["rows"]
    traces = {r["trace"] for r in rows}
    model, tools, upstream = defaultdict(list), defaultdict(list), defaultdict(list)
    finalized = set()
    background_calls = 0
    for line in Path(args.python_log).read_text(encoding=args.log_encoding, errors="replace").splitlines():
        if "BENCH_TIMING " in line:
            try:
                v = json.loads(line.split("BENCH_TIMING ", 1)[1])
            except json.JSONDecodeError:
                continue
            if v["trace"] in traces:
                if v["kind"] == "turn":
                    finalized.add(v["trace"])
                elif v["kind"] == "model":
                    # finalize records "turn" after the awaited answer model and
                    # before scheduling background memory extraction on this trace.
                    if v["trace"] in finalized:
                        background_calls += 1
                    else:
                        model[v["trace"]].append((v["start_ns"], v["end_ns"]))
                elif v["kind"] == "tool":
                    tools[v["trace"]].append(v)
    if args.java_log:
        for line in Path(args.java_log).read_text(encoding=args.log_encoding, errors="replace").splitlines():
            match = re.search(r"BENCH_UPSTREAM trace=(\S+) status=(\d+) duration_ms=([\d.]+)", line)
            if match and match[1] in traces and match[2] == "200":
                upstream[match[1]].append(float(match[3]))
    by_level = {}
    for level in sorted({r["concurrency"] for r in rows}):
        selected = [r for r in rows if r["concurrency"] == level]
        ok = [r for r in selected if r["success"]]
        with_model = [r for r in ok if model[r["trace"]]]
        by_level[level] = {"requests": len(selected), "successes": len(ok), "success_rate": len(ok) / len(selected),
                           "successful_e2e_ms": stats([r["duration_ms"] for r in ok]),
                           "model_observed_turns": len(with_model),
                           "foreground_model_ms": stats([coverage_ms(model[r["trace"]]) for r in with_model]),
                           "llm_wall_share_pct": stats([coverage_ms(model[r["trace"]]) / r["duration_ms"] * 100
                                                         for r in with_model])}
    by_tool = defaultdict(list)
    for values in tools.values():
        for v in values:
            if v["outcome"] == "ok":
                by_tool[v["tool"]].append(v["duration_ms"])
    save(args.output, {"upstream_headers_ms": stats([v for values in upstream.values() for v in values]),
                       "post_turn_model_calls_excluded": background_calls,
                       "tool_success_latency_ms": {k: stats(v) for k, v in by_tool.items()},
                       "tool_failure_count": sum(v["outcome"] != "ok" for values in tools.values() for v in values),
                       "levels": by_level,
                       "note": "Missing timing records remain missing. Model interval includes SDK/network wait; share is not pure provider compute."})


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="mode", required=True)
    for name in ("agent", "mall"):
        p = sub.add_parser(name)
        p.add_argument("--java", default="http://127.0.0.1:8080")
        p.add_argument("--python", default="http://127.0.0.1:8000")
        p.add_argument("--timeout", type=float, default=90)
        p.add_argument("--rounds", type=int, default=2 if name == "agent" else 30)
        p.add_argument("--output", required=True)
        if name == "mall":
            p.add_argument("--phase", choices=["online", "offline"], required=True)
            p.add_argument("--paths", nargs="+", default=["/api/categories", "/api/products?page=1&size=10"])
        else:
            session_source = p.add_mutually_exclusive_group(required=True)
            session_source.add_argument("--sessions")
            session_source.add_argument("--test-account-token-env", metavar="ENV_NAME",
                                        help="Use existing conversations belonging to the specified test account")
            p.add_argument("--levels", nargs="+", type=int, default=[1, 2, 5])
            case = p.add_mutually_exclusive_group(required=True)
            case.add_argument("--message")
            case.add_argument("--catalog-search", action="store_true", help="Fetch catalog JSON in Python and construct a valid Unicode search query")
            p.add_argument("--expected-tool", required=True)
    p = sub.add_parser("summarize")
    p.add_argument("--results", required=True)
    p.add_argument("--java-log", help="Optional Java BENCH_UPSTREAM console log; omitted means no upstream samples")
    p.add_argument("--python-log", required=True)
    p.add_argument("--log-encoding", default="utf-8-sig")
    p.add_argument("--output", required=True)
    args = parser.parse_args()
    if args.mode == "summarize":
        summarize(args)
    else:
        if args.rounds < 1:
            parser.error("rounds must be positive")
        asyncio.run(run(args))


if __name__ == "__main__":
    main()
