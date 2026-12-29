"""End-to-end verification against the real local HTTP endpoints, with no auth bypass."""

import json
import os
import re
import secrets
import sys
import time
from datetime import datetime, timedelta, timezone
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import Request, urlopen


def local_url(name, default):
    return f"http://127.0.0.1:{int(os.environ.get('LAB_' + name + '_PORT', default))}"


API = local_url("API", 18080)
MAIL = local_url("MAIL", 18025)
MGMT = local_url("MANAGEMENT", 18081)
PROM = local_url("PROM", 19090)
GRAFANA = local_url("GRAFANA", 13000)


def request(path, *, base=API, method="GET", body=None, token=None, expected=200, form=False):
    headers = {}
    if token:
        headers["Authorization"] = "Bearer " + token
    data = None
    if body is not None:
        headers["Content-Type"] = (
            "application/x-www-form-urlencoded" if form else "application/json"
        )
        data = (urlencode(body) if form else json.dumps(body)).encode()
    req = Request(base + path, data=data, headers=headers, method=method)
    try:
        response = urlopen(req, timeout=8)
    except HTTPError as exc:
        response = exc
    with response:
        if response.status != expected:
            raise RuntimeError(f"{method} {path}: expected HTTP {expected}, got {response.status}")
        payload = response.read()
        return json.loads(payload) if payload else None


def wait_for(description, probe, timeout=45):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        result = probe()
        if result:
            return result
        time.sleep(0.4)
    raise RuntimeError(f"Timed out waiting for {description}")


def verification_code(email):
    messages = request("/api/v1/messages", base=MAIL)["messages"]
    for msg in messages:
        if any(recipient["Address"] == email for recipient in msg["To"]):
            text = request("/api/v1/message/" + msg["ID"], base=MAIL)["Text"]
            match = re.search(r"[?]token=([0-9a-f-]{36})", text)
            if not match:
                raise RuntimeError("Verification link not found in the lab email")
            return match.group(1)
    return None


def sign_in():
    credentials = {
        "email": f"lab-{secrets.token_hex(8)}@example.test",
        "password": "Ac1!" + secrets.token_hex(12),
    }
    request("/api/auth/signup", method="POST", body={**credentials, "name": "Lab"}, expected=201)
    code = wait_for(
        "verification email in Mailpit", lambda: verification_code(credentials["email"])
    )
    request("/api/auth/verify-email/confirm", method="POST", body={"token": code}, form=True)
    return request("/api/auth/login", method="POST", body=credentials)["accessToken"]


def verify_monitoring():
    def query(expr):
        route = "/api/v1/query?" + urlencode({"query": expr})
        return request(route, base=PROM)["data"]["result"]

    for job in ("beach-lab", "rabbitmq"):
        wait_for(f"Prometheus scrape of {job}", lambda job=job: query('up{job="' + job + '"} == 1'))
    for metric in (
        'publish_total{result="confirmed"}',
        'bridge_total{result="confirmed"}',
        'projection_total{result="applied"}',
    ):
        wait_for(metric, lambda metric=metric: query("sum(beach_lab_" + metric + ") >= 2"))

    def rules_ready():
        groups = request("/api/v1/rules", base=PROM)["data"]["groups"]
        ready = [rule for group in groups for rule in group["rules"] if rule["health"] == "ok"]
        percentiles = {
            rule.get("labels", {}).get("percentile")
            for rule in ready
            if rule["name"] == "beach:reservation_http_seconds:quantile1m"
        }
        return percentiles == {"p50", "p95", "p99"} and {
            "BeachOutboxStalled",
            "BeachBridgeRetrying",
            "BeachProjectionRetrying",
            "BeachDeadLetters",
            "beach:reservation_http_seconds_bucket:increase1m",
        } <= {rule["name"] for rule in ready}

    wait_for("healthy Prometheus alerts and latency rules", rules_ready)
    buckets = 'beach:reservation_http_seconds_bucket:increase1m{le!="+Inf"}'
    wait_for(
        "reservation and cancellation histogram buckets",
        lambda: len(query(f"count by (method) ({buckets}) >= 2")) == 2,
    )
    source = Path(__file__).resolve().parents[1] / "monitoring" / "reservations.json"
    expected = json.loads(source.read_text(encoding="utf-8"))["panels"]

    def queries(panels):
        return {target["expr"] for panel in panels for target in panel["targets"]}

    def current_dashboard():
        dashboard = request("/api/dashboards/uid/beach-reservations", base=GRAFANA)
        if queries(expected) == queries(dashboard["dashboard"]["panels"]):
            return dashboard
        return None

    dashboard = wait_for(
        "current Grafana dashboard (try ./lab compose restart grafana)", current_dashboard
    )
    # Go through Grafana too: a provisioned dashboard can still point at a broken data source.
    proxy = "/api/datasources/proxy/uid/beach-lab-prometheus/api/v1/query?"
    for panel in dashboard["dashboard"]["panels"]:
        for target in panel["targets"]:
            route = proxy + urlencode({"query": target["expr"]})
            if target["expr"].startswith("beach:reservation_http_seconds:quantile1m{"):
                # Sparse windows legitimately have no quantiles. Check query execution here
                # and require the underlying count series in the same panel below.
                request(route, base=GRAFANA)
                continue
            wait_for(
                target["legendFormat"],
                lambda route=route: request(route, base=GRAFANA)["data"]["result"],
            )
    print(
        "OK  Prometheus scraped both services, 4 alerts and 4 latency rules healthy, "
        f"{len(expected)} Grafana panels checked"
    )


def main():
    if request("/actuator/health", base=MGMT)["status"] != "UP":
        raise RuntimeError("Actuator reports a dependency outage")
    token = sign_in()
    print("OK  signup → Mailpit → verification → login")
    beaches = request("/api/beaches")
    beach = next(item for item in beaches if item["code"] == "HAEUNDAE")
    prefix = "/api/beaches/" + beach["id"]
    # After 15:00 UTC the Korean visit date must be the following calendar day.
    utc_day = datetime.now(timezone.utc).date() + timedelta(days=1 + secrets.randbelow(365))
    visit_date = (utc_day + timedelta(days=1)).isoformat()
    count_url = f"{prefix}/reservation-count?date={visit_date}"
    initial = request(count_url)
    payload = {"reservedAtUtc": f"{utc_day}T16:05:00Z"}
    request(prefix + "/reservations", method="POST", body=payload, expected=401)
    booking = request(
        prefix + "/reservations", method="POST", body=payload, token=token, expected=201
    )

    def projected(step, delta):
        current = request(count_url)
        return (
            current["source"] == "REDIS"
            and current["visitDate"] == visit_date
            and current["revision"] == initial["revision"] + step
            and current["confirmed"] == initial["confirmed"] + delta
        )

    try:
        request(prefix + "/reservations", method="POST", body=payload, token=token, expected=409)
        wait_for("creation in Redis", lambda: projected(1, 1))
        print("OK  unauthenticated 401, duplicate 409, confirmed +1 via Kafka → RabbitMQ → Redis")
    finally:
        request(
            prefix + "/reservations/" + booking["reservationId"],
            method="DELETE",
            token=token,
            expected=204,
        )
    wait_for("cancellation in Redis", lambda: projected(2, 0))
    print(f"OK  cancellation restored the initial count (KST {visit_date})\n    {API}{count_url}")
    verify_monitoring()


if __name__ == "__main__":
    try:
        main()
    except (RuntimeError, URLError, TimeoutError) as error:
        sys.exit(f"FAILED  {error}")
