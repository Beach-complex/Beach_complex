"""Stop one Compose dependency at a time, make real writes, and verify recovery."""

import secrets
import subprocess
from contextlib import contextmanager
from datetime import datetime, timedelta, timezone

from check import API, MGMT, request, sign_in, wait_for


def metric(name, result=None):
    suffix = "?tag=result:" + result if result else ""
    response = request("/actuator/metrics/beach.lab." + name + suffix, base=MGMT)
    return response["measurements"][0]["value"]


@contextmanager
def offline(service):
    if service not in ("kafka", "rabbitmq", "redis"):
        raise ValueError("Only local lab brokers and Redis can be interrupted")
    port = subprocess.check_output(["./lab", "compose", "port", "app", "8080"], text=True)
    running = subprocess.check_output(
        ["./lab", "compose", "ps", "--status", "running", "--services"], text=True
    )
    if API != "http://" + port.strip() or service not in running.splitlines():
        raise RuntimeError("Check the running lab services and configured local ports first")
    try:
        subprocess.run(["./lab", "compose", "stop", service], check=True)
        yield
    finally:
        subprocess.run(["./lab", "compose", "start", service], check=True)


def main():
    if request("/actuator/health", base=MGMT)["status"] != "UP":
        raise RuntimeError("Start all dependencies before running the drill")
    token = sign_in()
    try:
        run_drill(token)
    finally:
        # A failed recovery assertion must not strand a booking of this temporary user.
        for booking in request("/api/beaches/reservations", token=token):
            path = f"/api/beaches/{booking['beachId']}/reservations/{booking['reservationId']}"
            request(path, method="DELETE", token=token, expected=204)


def run_drill(token):
    beach = next(b for b in request("/api/beaches") if b["code"] == "GWANGALLI")
    prefix = "/api/beaches/" + beach["id"]
    day = datetime.now(timezone.utc).date() + timedelta(days=1 + secrets.randbelow(365))
    count_url = f"{prefix}/reservation-count?date={day}"
    initial = request(count_url)
    reservations = prefix + "/reservations"

    def create():
        body = {"reservedAtUtc": f"{day}T03:00:00Z"}
        return request(reservations, method="POST", body=body, expected=201, token=token)[
            "reservationId"
        ]

    def cancel(booking):
        request(f"{reservations}/{booking}", method="DELETE", token=token, expected=204)

    def projected(change, delta, source="REDIS"):
        snapshot = request(count_url)
        return (
            snapshot["source"] == source
            and snapshot["revision"] == initial["revision"] + change
            and snapshot["confirmed"] == initial["confirmed"] + delta
        )

    retries = metric("publish", "retry")
    with offline("kafka"):
        booking = create()
        wait_for("Kafka retry", lambda: metric("publish", "retry") > retries)
        if metric("outbox.pending") < 1:
            raise RuntimeError("Unconfirmed Kafka record was removed")
    wait_for("outbox recovery", lambda: projected(1, 1), timeout=90)
    print("OK  Kafka outage: booking persisted, leased record published on recovery")

    retries = metric("bridge", "retry")
    with offline("rabbitmq"):
        cancel(booking)
        wait_for("RabbitMQ retry", lambda: metric("bridge", "retry") > retries)
    wait_for("delivery of pending cancellation", lambda: projected(2, 0), timeout=90)
    print("OK  RabbitMQ outage: cancellation replayed from Kafka")

    requeues = metric("projection", "requeued")
    rejected = metric("projection", "rejected")
    with offline("redis"):
        booking = create()
        wait_for("PostgreSQL fallback", lambda: projected(3, 1, "POSTGRES"))
        wait_for("RabbitMQ requeue", lambda: metric("projection", "requeued") > requeues)
    wait_for("Redis catch-up", lambda: projected(3, 1), timeout=90)
    if metric("projection", "rejected") != rejected:
        raise RuntimeError("Valid work went to dead letters")
    cancel(booking)
    wait_for("final cancellation", lambda: projected(4, 0))
    print("OK  Redis outage: PostgreSQL fallback, RabbitMQ redelivery, Redis caught up")

    ignored = metric("projection", "ignored")
    subprocess.run(["./lab", "replay"], check=True)
    wait_for("duplicate snapshot", lambda: metric("projection", "ignored") > ignored)
    if not projected(4, 0):
        raise RuntimeError("Replay changed the count")
    print("OK  replay ignored duplicate revisions")


if __name__ == "__main__":
    main()
