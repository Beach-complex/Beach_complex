"""Calibrate client concurrency on the local Compose lab and validate at twice the load."""

import argparse
import secrets
import signal
import subprocess
import sys
from datetime import datetime, timedelta, timezone
from statistics import median

from stress import PHASES, accounts, interrupted, run, save_report

LEVELS = (4, 8, 16, 32, 64)


def score(trials, p95_ms, drain_ms):
    waves = [trial[phase] for trial in trials for phase in PHASES]
    # Keep the original per-wave guardrails. Never average percentiles across runs.
    worst = {
        metric: max(w[metric] for w in waves)
        for metric in ("p50_ms", "p95_ms", "p99_ms", "drain_ms")
    }
    # Throughput includes settling time, excluding setup, account lookup and the SQL audits.
    rates = []
    for trial in trials:
        pair = (trial["create"], trial["cancel"])
        rates.append(
            sum(w["requests"] for w in pair)
            * 1000
            / sum(w["http_ms"] + w["drain_ms"] for w in pair)
        )
    return {
        "workers": trials[0]["workers"],
        **worst,
        "settled_rps": round(median(rates), 1),
        "passed": worst["p95_ms"] <= p95_ms and worst["drain_ms"] <= drain_ms,
    }


def choose(rows):
    eligible = [row for row in rows if row["passed"]]
    if not eligible:
        return None
    threshold = max(row["settled_rps"] for row in eligible) * 0.95
    # Avoid doubling the number of clients for a marginal improvement.
    return min(row["workers"] for row in eligible if row["settled_rps"] >= threshold)


def train(args):
    tokens = accounts(args.users)
    today = datetime.now(timezone.utc).date()
    days = iter(secrets.SystemRandom().sample(range(366, 4016), 2 * len(LEVELS) + 2))

    def trial(workers, count):
        options = argparse.Namespace(
            shape=args.shape, users=args.users, workers=workers, count=count, fault=None
        )
        return run(options, tokens, today + timedelta(days=next(days)))

    print("예열 · 측정에서 제외합니다")
    trial(8, 120)
    results = []
    # Reverse the second sweep so the highest concurrency does not always get the warmest JVM.
    for workers in (*LEVELS, *reversed(LEVELS)):
        results.append(trial(workers, args.count))
    rows = [
        score([r for r in results if r["workers"] == workers], args.p95_ms, args.drain_ms)
        for workers in LEVELS
    ]
    print("\nHTTP p50·p95·p99와 처리 완료 대기는 예약·취소 각 회차에서 관측한 최댓값입니다.")
    print("동시 요청   반영까지 초당 처리량   p50(ms)   p95(ms)   p99(ms)   추가 대기(ms)   판정")
    for row in rows:
        status = "통과" if row["passed"] else "초과"
        print(
            f"{row['workers']:8d} {row['settled_rps']:20.1f} {row['p50_ms']:9.2f}"
            f" {row['p95_ms']:9.2f} {row['p99_ms']:9.2f} {row['drain_ms']:14.2f}   {status}"
        )

    candidate = choose(rows)
    result = {"options": vars(args), "trials": results, "scores": rows, "candidate": candidate}
    if candidate is not None:
        print(f"\n새 방문일에 예약 {args.count * 2}건과 취소 {args.count * 2}건으로 검증합니다")
        validation = trial(candidate, args.count * 2)
        result["validation"] = validation
        result["validation_score"] = score([validation], args.p95_ms, args.drain_ms)
    result["verified"] = bool(candidate and result["validation_score"]["passed"])
    print("측정 기록", save_report("train", result))
    if not result["verified"]:
        sys.exit("지연 목표를 통과한 검증 결과가 없어 동시 요청 수를 추천하지 않습니다.")
    print(f"검증 통과 · 동시 요청 {candidate}개로 다시 실행하려면 아래 명령을 사용하세요.")
    print(
        f"./lab stress --workers {candidate} --count {args.count * 2}"
        f" --shape {args.shape} --users {args.users}"
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--count", type=int, default=600, help="reservations per trial (128–2500)")
    parser.add_argument("--shape", choices=("hot", "spread"), default="hot")
    parser.add_argument("--users", type=int, default=1)
    parser.add_argument("--p95-ms", type=int, default=100, help="per-wave HTTP p95 limit")
    parser.add_argument("--drain-ms", type=int, default=500, help="post-HTTP settling limit")
    args = parser.parse_args()
    if not 128 <= args.count <= 2500 or not 1 <= args.users <= 8:
        parser.error("Require 128 <= count <= 2500 and 1 <= users <= 8")
    if min(args.p95_ms, args.drain_ms) <= 0:
        parser.error("Latency limits must be positive")
    signal.signal(signal.SIGTERM, interrupted)
    train(args)


if __name__ == "__main__":
    try:
        main()
    except (RuntimeError, OSError, subprocess.SubprocessError) as error:
        sys.exit(f"FAILED  {error}")
