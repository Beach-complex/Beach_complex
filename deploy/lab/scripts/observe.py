"""Cross-check the local reservation pipeline against its database and live counters."""

import math
import os
import subprocess
from collections import Counter
from urllib.request import urlopen

from check import API, MGMT, request

# In kind each forwarded port pair points directly to one pod, even after scaling.
PODS = int(os.environ.get("LAB_KIND_PODS", "0"))
APIS = [f"http://127.0.0.1:{28080 + i * 2}" for i in range(PODS)] or [API]
MANAGEMENT = [f"http://127.0.0.1:{28081 + i * 2}" for i in range(PODS)] or [MGMT]
METRICS = {
    "outbox_pending": "pending",
    "read_errors_total": "read_errors",
    "read_bypassed_total": "bypassed",
    'publish_total{result="confirmed"}': "published",
    'publish_total{result="retry"}': "publish_retry",
    'bridge_total{result="confirmed"}': "bridged",
    'bridge_total{result="retry"}': "bridge_retry",
    'projection_total{result="applied"}': "applied",
    'projection_total{result="ignored"}': "ignored",
    'projection_total{result="requeued"}': "requeued",
    'projection_total{result="rejected"}': "rejected",
}


def scrape(base):
    with urlopen(base + "/actuator/prometheus", timeout=5) as response:
        return dict(
            line.removeprefix("beach_lab_").rsplit(maxsplit=1)
            for line in response.read().decode().splitlines()
            if line.startswith("beach_lab_")
        )


def group_lag():
    values = [float(v) for k, v in scrape(MGMT).items() if k.startswith("kafka_group_lag{")]
    if len(values) != 3 or not all(map(math.isfinite, values)):
        return None
    return int(sum(values))


def metrics():
    result = Counter()
    for base in MANAGEMENT:
        points = scrape(base)
        # The pre-circuit-breaker build can still serve as a comparison for normal traffic.
        points.setdefault("read_bypassed_total", "0")
        sample = {name: int(float(points[key])) for key, name in METRICS.items()}
        # Each pod sees the same PostgreSQL table. Only counters should be summed.
        pending = max(result["pending"], sample.pop("pending"))
        result.update(sample)
        result["pending"] = pending
    return result


def database(day, beaches):
    """Use a single SQL snapshot to compare raw bookings and trigger-maintained counts."""
    command = (
        [
            "kubectl",
            "--kubeconfig",
            ".lab/kubeconfig",
            "--context",
            "kind-beach-infra-lab",
            "-n",
            "beach-lab",
            "exec",
            "postgres-0",
            "--",
        ]
        if PODS
        else ["./lab", "compose", "exec", "-T", "postgres"]
    )
    sql = f"""
        WITH actual AS (
            SELECT beach_id, count(*) AS total FROM reservations
            WHERE status = 'CONFIRMED'
              AND (reserved_at AT TIME ZONE 'Asia/Seoul')::date = DATE '{day.isoformat()}'
            GROUP BY beach_id
        )
        SELECT b.id, coalesce(c.revision, 0), coalesce(c.confirmed, 0), coalesce(a.total, 0)
        FROM beaches b LEFT JOIN actual a ON a.beach_id = b.id
        LEFT JOIN lab.daily_counts c ON b.id = c.beach_id AND c.visit_date = DATE '{day.isoformat()}'
    """
    rows = subprocess.check_output(
        command
        + ["psql", "-XAt", "-v", "ON_ERROR_STOP=1", "-U", "beach", "-d", "beach_lab", "-c", sql],
        text=True,
        timeout=15,
    )
    result = {}
    for line in rows.splitlines():
        beach, revision, confirmed, actual = line.split("|")
        if beach in beaches:
            if confirmed != actual:
                raise RuntimeError("lab.daily_counts differs from confirmed reservations")
            result[beach] = (int(revision), int(confirmed))
    if result.keys() != set(beaches):
        raise RuntimeError("Some beaches are missing from the lab database")
    return result


def visible(day, expected, source="REDIS"):
    for beach, target in expected.items():
        view = request(f"/api/beaches/{beach}/reservation-count?date={day}")
        if view["source"] != source or (view["revision"], view["confirmed"]) != target:
            return False
    return True
