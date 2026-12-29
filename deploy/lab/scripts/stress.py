"""Measure HTTP responses and asynchronous projection separately on the local lab."""

import argparse
import json
import secrets
import signal
import subprocess
import sys
import time
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from contextlib import nullcontext
from datetime import datetime, timedelta, timezone
from http.client import HTTPConnection, HTTPException
from pathlib import Path
from urllib.parse import urlsplit

from check import MGMT, request, sign_in, wait_for
from drill import offline
from observe import APIS, PODS, database, group_lag, metrics, visible

now = time.monotonic
FAULT_SIGNAL = {"kafka": "publish_retry", "rabbitmq": "bridge_retry", "redis": "requeued"}
PHASES = ("create", "cancel")
# At least one observation must remain beyond a reported tail rank.
MIN_SAMPLES = {50: 1, 95: 20, 99: 100}


def distribution(values):
    """Nearest rank, with the maximum shown separately even for small samples."""
    ordered = sorted(values)
    n = len(ordered)
    if not n:
        raise ValueError("No latency samples")
    result = {"n": n}
    for p, minimum in MIN_SAMPLES.items():
        # ceil(n * p / 100) - 1, without floating point rank error.
        result[f"p{p}_ms"] = round(ordered[(n * p - 1) // 100], 2) if n >= minimum else None
    result["max_ms"] = round(ordered[-1], 2)
    return result


def describe(stats):
    def value(key):
        return "—" if stats[key] is None else f"{stats[key]:.2f}"

    return "  ".join(f"{p} {value(p + '_ms')}" for p in ("p50", "p95", "p99", "max")) + " ms"


def wave(jobs, workers, *, capture=False):
    """Closed loop, one keep-alive connection per worker. Never retry a timed-out write."""

    def client(index):
        port = urlsplit(APIS[index % len(APIS)]).port
        connection = HTTPConnection("127.0.0.1", port, timeout=10)
        headers = {"Content-Type": "application/json"}
        results = []
        try:
            for method, path, body, token in jobs[index::workers]:
                headers["Authorization"] = "Bearer " + token
                started = now()
                try:
                    connection.request(method, path, body=body, headers=headers)
                    response = connection.getresponse()
                    response.read()
                    status = str(response.status)
                except (OSError, HTTPException) as error:
                    status = type(error).__name__
                    connection.close()
                results.append((status, (now() - started) * 1000))
            return results
        finally:
            connection.close()

    started = now()
    with ThreadPoolExecutor(max_workers=workers) as pool:
        results = [item for group in pool.map(client, range(workers)) for item in group]
    ended = now()
    latencies = [latency for _, latency in results]
    stats = distribution(latencies)
    report = {
        "requests": stats.pop("n"),
        "statuses": dict(Counter(code for code, _ in results)),
        "http_ms": round((ended - started) * 1000, 2),
        "rps": round(len(results) / (ended - started), 1),
        **stats,
    }
    if capture:
        report["request_samples_ms"] = latencies
    return report, ended


def create_jobs(day, assignments, tokens):
    start = datetime.combine(day, datetime.min.time())
    return [
        (
            "POST",
            f"/api/beaches/{beach}/reservations",
            json.dumps({"reservedAtUtc": (start + timedelta(seconds=i)).isoformat() + "Z"}),
            tokens[i % len(tokens)],
        )
        for i, beach in enumerate(assignments)
    ]


def cancel_jobs(tokens):
    return [
        ("DELETE", f"/api/beaches/{b['beachId']}/reservations/{b['reservationId']}", None, token)
        for token in tokens
        for b in request("/api/beaches/reservations", token=token)
    ]


def targets(initial, counts, step):
    return {
        beach: (revision + step * counts[beach], total + (2 - step) * counts[beach])
        for beach, (revision, total) in initial.items()
    }


def finished(delta, count):
    return (
        delta["pending"] == 0
        and delta["published"] >= count
        and delta["bridged"] >= count
        and delta["applied"] + delta["ignored"] >= count
    )


def verify_outage(fault, before, day, expected, count):
    signal_name = FAULT_SIGNAL[fault]

    wait_for(signal_name, lambda: metrics()[signal_name] > before[signal_name], timeout=45)
    if database(day, expected) != expected:
        raise RuntimeError("Incorrect database state during outage")
    evidence = {}
    if fault == "rabbitmq":
        wait_for("Kafka group lag to include every reservation", lambda: group_lag() == count)
        evidence["uncommitted"] = count
        print(f"  Kafka group · {count} uncommitted records")
    if fault == "redis":
        for phase in ("first", "repeat"):
            start = now()
            if not visible(day, expected, "POSTGRES"):
                raise RuntimeError("Missing PostgreSQL fallback while Redis is offline")
            duration = round((now() - start) * 1000, 2)
            evidence[f"fallback_{phase}_ms"] = duration
            print(f"  {phase} PostgreSQL fallback × {len(expected)} in {duration} ms")

    # Sample all counters together after the probes, before the service is restarted.
    sample = metrics()
    sample.subtract(before)
    delta = {**sample, **evidence}
    if fault == "kafka" and (delta["pending"] != count or delta["published"]):
        raise RuntimeError("Unexpected acknowledgement during Kafka outage")
    if fault == "rabbitmq" and (delta["published"] < count or delta["bridged"]):
        raise RuntimeError("Unexpected broker progress during RabbitMQ outage")
    if fault == "redis" and len(expected) > 1 and not delta["bypassed"]:
        raise RuntimeError("Redis circuit did not bypass repeated failed reads")
    print(f"  {fault} stopped · {signal_name} +{delta[signal_name]} · DB ✓")
    return delta


def measure(jobs, workers, day, expected, fault=None, *, capture=False):
    before = metrics()
    if before["pending"]:
        raise RuntimeError("Outbox is busy. Finish other lab exercises first")
    with offline(fault) if fault else nullcontext():
        report, ended = wave(jobs, workers, capture=capture)
        code = "201" if jobs[0][0] == "POST" else "204"
        if report["statuses"] != {code: len(jobs)}:
            raise RuntimeError(f"Unexpected response counts: {report['statuses']}")
        sample = metrics()
        at_end = sample.copy()
        at_end.subtract(before)
        report["after_http"] = dict(at_end)
        print(
            f"  {jobs[0][0]} × {len(jobs)}   {report['rps']} req/s   {describe(report)}"
            f"   pending {at_end['pending']}   Kafka {at_end['published']}   RabbitMQ {at_end['bridged']}"
        )
        if fault:
            report["during_fault"] = verify_outage(fault, before, day, expected, len(jobs))
            restoring = now()
    if fault:
        sample = metrics()
    while True:
        delta = sample.copy()
        delta.subtract(before)
        if delta["rejected"] or min(delta.values()) < 0:
            raise RuntimeError("Counter reset or dead letter during the run")
        if "visible_ms" not in report and visible(day, expected):
            report["visible_ms"] = round((now() - ended) * 1000, 2)
        if "visible_ms" in report and finished(delta, len(jobs)):
            break
        if now() - ended > 150:
            raise RuntimeError(f"Projection timed out: {dict(delta)}")
        time.sleep(0.05)
        sample = metrics()
    report["drain_ms"] = round((now() - ended) * 1000, 2)
    if fault:
        report["recovery_ms"] = round((now() - restoring) * 1000, 2)
        print(f"  Recovery from start command: {report['recovery_ms']} ms")
        wait_for("Kafka consumer group to commit all records", lambda: group_lag() == 0)
        report["final_group_lag"] = 0
    report["pipeline"] = dict(delta)
    if database(day, expected) != expected or not visible(day, expected):
        raise RuntimeError("Reservations, daily counts and Redis do not agree")
    print(
        f"  Redis +{report['visible_ms']} ms   drained +{report['drain_ms']} ms"
        f"   applied {delta['applied']}   ignored {delta['ignored']}   DB ✓"
    )
    return report


def accounts(users):
    if request("/actuator/health", base=MGMT)["status"] != "UP":
        raise RuntimeError("Run ./lab verify before the experiment")
    if metrics()["pending"]:
        raise RuntimeError("Wait for the previous exercise to drain")
    return [sign_in() for _ in range(users)]


def run(args, tokens, day=None, *, capture=False):
    beaches = sorted(b["id"] for b in request("/api/beaches"))
    if args.shape == "hot":
        beaches = beaches[:1]
    assignments = [beaches[i % len(beaches)] for i in range(args.count)]
    counts = Counter(assignments)
    if day is None:
        day = datetime.now(timezone.utc).date() + timedelta(days=366 + secrets.randbelow(3650))
    initial = database(day, counts)
    print(
        f"{args.shape} · {len(counts)} buckets · accounts {args.users} · {args.workers} workers · {len(APIS)} app(s)"
    )
    report = {
        "shape": args.shape,
        "workers": args.workers,
        "count": args.count,
        "buckets": len(counts),
        "kind_pods": PODS,
        "users": args.users,
        "fault": args.fault,
    }
    try:
        report["create"] = measure(
            create_jobs(day, assignments, tokens),
            args.workers,
            day,
            targets(initial, counts, 1),
            args.fault,
            capture=capture,
        )
        cancellations = cancel_jobs(tokens)
        if len(cancellations) != args.count:
            raise RuntimeError("Booking list does not match the successful responses")
        report["cancel"] = measure(
            cancellations, args.workers, day, targets(initial, counts, 2), capture=capture
        )
    finally:
        # Authentication is unique to this run. Never truncate or clean other users' data.
        leftovers = cancel_jobs(tokens)
        if leftovers:
            wave(leftovers, min(args.workers, 8))
            if cancel_jobs(tokens):
                raise RuntimeError("Could not clean up the synthetic user's reservations")
    return report


def report_path(name):
    directory = Path(".lab/reports")
    directory.mkdir(parents=True, exist_ok=True)
    return directory / datetime.now(timezone.utc).strftime(f"%Y%m%dT%H%M%S%fZ-{name}")


def save_report(name, report):
    path = report_path(name).with_suffix(".json")
    pending = path.with_suffix(".pending")
    try:
        pending.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
        pending.replace(path)
    finally:
        pending.unlink(missing_ok=True)
    return path


def write_trial(stream, trial):
    """Roll back a short write so previously completed JSON lines stay readable."""
    row = (json.dumps(trial, separators=(",", ":")) + "\n").encode("utf-8")
    offset = stream.tell()
    try:
        if stream.write(row) != len(row):
            raise OSError("Incomplete trial write. Check available disk space and quota")
    except (OSError, KeyboardInterrupt):
        stream.truncate(offset)
        raise


def summarize(trials):
    """Pool individual HTTP requests. Each complete wave contributes just one lag reading."""
    samples = {phase: {"request_ms": [], "visible_ms": [], "drain_ms": []} for phase in PHASES}
    configuration = None
    for trial in trials:
        settings = tuple(
            trial[k]
            for k in ("shape", "workers", "users", "count", "buckets", "kind_pods", "fault")
        )
        if configuration is not None and settings != configuration:
            raise ValueError("Cannot combine different workloads")
        configuration = settings
        for phase, series in samples.items():
            wave_report = trial[phase]
            latencies = wave_report["request_samples_ms"]
            if len(latencies) != trial["count"] or wave_report["requests"] != trial["count"]:
                raise ValueError("HTTP sample count differs from response count")
            series["request_ms"].extend(latencies)
            for metric in ("visible_ms", "drain_ms"):
                series[metric].append(wave_report[metric])
    return {
        phase: {name: distribution(values) for name, values in series.items()}
        for phase, series in samples.items()
    }


def print_summary(summary):
    print("\n예열 제외 · HTTP는 요청별, Redis 반영과 처리 완료는 회차별 · — 표본 부족")
    for phase, metrics_by_name in summary.items():
        for name, stats in metrics_by_name.items():
            print(f"{phase:6}  {name:12}  n={stats['n']:<7}  {describe(stats)}")


def repeat(args):
    today = datetime.now(timezone.utc).date()
    offsets = secrets.SystemRandom().sample(range(366, 4016), args.repeat + 1)
    issued = now()
    tokens = accounts(args.users)
    print("예열 1회 · 통계에서 제외합니다")
    run(args, tokens, today + timedelta(days=offsets[0]))

    # Keep completed pairs on interruption. Only a complete series gets a summary.
    path = report_path("stress-trials").with_suffix(".jsonl")
    print(f"회차별 기록 · {path}")
    with path.open("xb", buffering=0) as stream:
        for index, offset in enumerate(offsets[1:], 1):
            # Lab access tokens expire after one hour. Rotate only between complete pairs.
            if now() - issued >= 45 * 60:
                issued = now()
                tokens = accounts(args.users)
            print(f"측정 {index}/{args.repeat}")
            trial = run(args, tokens, today + timedelta(days=offset), capture=True)
            for phase in PHASES:
                wave_report = trial[phase]
                wave_report["request_samples_ms"] = [
                    round(ms, 2) for ms in wave_report["request_samples_ms"]
                ]
            write_trial(stream, trial)

    with path.open(encoding="utf-8") as stream:
        summary = summarize(json.loads(line) for line in stream)
    if summary["create"]["visible_ms"]["n"] != args.repeat:
        raise ValueError("Incomplete trial log")
    print_summary(summary)
    return {
        "options": vars(args),
        "warmup": 1,
        "trials_file": path.name,
        "percentile_method": "nearest_rank",
        "summary": summary,
    }


def interrupted(signum, frame):
    raise KeyboardInterrupt


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--count", type=int, default=600)
    parser.add_argument(
        "--repeat",
        type=int,
        default=1,
        help="measured pairs (1–1000). Above 1, add one excluded warm-up pair. "
        "Use at least 20 for batch p95 and 100 for batch p99",
    )
    parser.add_argument("--workers", type=int, default=24)
    parser.add_argument("--shape", choices=("hot", "spread"), default="hot")
    parser.add_argument("--users", type=int, default=1, help="1–8 real Mailpit-verified accounts")
    parser.add_argument(
        "--fault",
        choices=tuple(FAULT_SIGNAL),
        help="Stop a lab service during creation (Compose only)",
    )
    args = parser.parse_args()
    if not 1 <= args.repeat <= 1000:
        parser.error("Require 1 <= repeat <= 1000")
    if args.fault and args.repeat > 1:
        parser.error("Run fault injection separately from repeated measurements")
    if args.fault and PODS:
        parser.error("Fault injection is available only in the isolated Compose project")
    if not 1 <= args.users <= min(args.count, 8):
        parser.error("Require 1 <= users <= min(8, count)")
    if not 1 <= args.workers <= min(64, args.count) or args.count > 5000:
        parser.error("Require 1 <= workers <= 64, workers <= count <= 5000")
    signal.signal(signal.SIGTERM, interrupted)
    if args.count < MIN_SAMPLES[99]:
        print("— 표본 부족 · p95는 20건, p99는 100건부터 표시합니다")
    if args.repeat == 1:
        report = run(args, accounts(args.users))
    else:
        print(f"총 예약·취소 요청 {2 * args.count * (args.repeat + 1):,}건 · 예열 1회 포함")
        report = repeat(args)
    path = save_report("stress", report)
    pairs = args.repeat + report.get("warmup", 0)
    print(f"OK  +{2 * args.count * pairs} revisions in total, counts restored · {path}")


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        sys.exit("Interrupted · completed pairs are kept in the trials file, if started")
    except (RuntimeError, OSError, ValueError, subprocess.SubprocessError) as error:
        sys.exit(f"FAILED  {error}")
