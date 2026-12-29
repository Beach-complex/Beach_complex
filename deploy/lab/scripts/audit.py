"""Read-only consistency checks for an idle local Compose lab."""

import argparse
import json
import subprocess
import sys
from tempfile import TemporaryFile

from check import wait_for
from observe import group_lag, metrics

PREFIX = "beach:reservations:v1:"
TOPIC = "beach.reservations.daily.v1"
QUEUE = "beach.reservations.project.v1"
LIMIT = 500_000


def execute(*args, commands=None):
    return subprocess.check_output(
        ["./lab", "compose", "exec", "-T", *args], input=commands, text=True, timeout=30
    ).splitlines()


def current_state():
    rows = execute(
        "postgres",
        "psql",
        "-XAt",
        "-v",
        "ON_ERROR_STOP=1",
        "-U",
        "beach",
        "-d",
        "beach_lab",
        "-c",
        """
        WITH actual AS (
            SELECT beach_id, (reserved_at AT TIME ZONE 'Asia/Seoul')::date AS visit_date,
                   count(*) AS total
            FROM reservations WHERE status = 'CONFIRMED' GROUP BY 1, 2
        )
        SELECT beach_id, visit_date, coalesce(revision, 0), coalesce(confirmed, 0), coalesce(total, 0)
        FROM lab.daily_counts FULL JOIN actual USING (beach_id, visit_date)
        """,
    )
    state = {}
    for row in rows:
        beach, day, revision, confirmed, actual = row.split("|")
        if confirmed != actual or int(revision) < 1:
            raise RuntimeError("Daily counts differ from actual reservations")
        state[f"{PREFIX}{beach}:{day}"] = (int(revision), int(confirmed))
    return state


def check_redis(state):
    keys = set(execute("redis", "redis-cli", "--scan", "--pattern", PREFIX + "*"))
    if keys != set(state):
        raise RuntimeError("Redis keys differ from daily counts. Check ./lab replay")
    if state:
        commands = "".join(f"HMGET {key} revision confirmed\n" for key in state)
        values = execute("redis", "redis-cli", "--raw", commands=commands)
        if values != [str(number) for pair in state.values() for number in pair]:
            raise RuntimeError("Redis revisions or counts do not match PostgreSQL")


def check_queues():
    rows = execute("rabbitmq", "rabbitmqctl", "-q", "list_queues", "name", "messages")
    queues = {row.split()[0]: int(row.split()[1]) for row in rows if row.startswith(QUEUE)}
    if queues.get(QUEUE) != 0 or queues.get(QUEUE + ".dlq") != 0:
        raise RuntimeError(f"Check RabbitMQ queues and dead letters: {queues}")


def offsets(position):
    rows = execute(
        "kafka",
        "/opt/kafka/bin/kafka-get-offsets.sh",
        "--bootstrap-server",
        "kafka:9092",
        "--topic",
        TOPIC,
        "--time",
        position,
    )
    values = {
        int(p): int(value) for topic, p, value in (r.split(":") for r in rows) if topic == TOPIC
    }
    if set(values) != {0, 1, 2}:
        raise RuntimeError("Missing Kafka partitions")
    return values


def decode_event(fields):
    event = dict(fields)
    if len(fields) != 4 or set(event) != {"beachId", "visitDate", "revision", "confirmed"}:
        raise RuntimeError("Invalid Kafka snapshot fields")
    return event


def check_records(lines, state):
    # Per-key indexing also handles out-of-order publications from concurrent relays.
    seen = {key: {} for key in state}
    duplicates = 0
    for line in lines:
        key, body = line.rstrip("\n").split("\t", 1)
        event = json.loads(body, object_pairs_hook=decode_event)
        revision, count = event["revision"], event["confirmed"]
        if key not in seen or key != f"{PREFIX}{event['beachId']}:{event['visitDate']}":
            raise RuntimeError("Unexpected Kafka key")
        if type(revision) is not int or type(count) is not int or revision < 1 or count < 0:
            raise RuntimeError("Invalid Kafka snapshot")
        bucket = seen[key]
        if revision in bucket:
            if bucket[revision] != count:
                raise RuntimeError("Conflicting payloads for the same revision")
            duplicates += 1
        bucket[revision] = count
    for key, (revision, count) in state.items():
        bucket = seen[key]
        if len(bucket) != revision or bucket.get(revision) != count:
            raise RuntimeError("Kafka history is incomplete or disagrees with the latest count")
        for step in range(2, revision + 1):
            if (
                step not in bucket
                or step - 1 not in bucket
                or abs(bucket[step] - bucket[step - 1]) != 1
            ):
                raise RuntimeError("Missing revision or unexpected reservation count change")
    return duplicates


def check_history(state):
    if any(offsets("earliest").values()):
        raise RuntimeError("Kafka retention has removed records. Run ./lab audit without --history")
    end = offsets("latest")
    size = sum(end.values())
    if size > LIMIT:
        raise RuntimeError(f"Full audit is limited to {LIMIT} records. Run ./lab audit")
    with TemporaryFile(mode="w+", encoding="utf-8") as records:
        if size:
            subprocess.run(
                [
                    "./lab",
                    "compose",
                    "exec",
                    "-T",
                    "kafka",
                    "/opt/kafka/bin/kafka-console-consumer.sh",
                    "--bootstrap-server",
                    "kafka:9092",
                    "--topic",
                    TOPIC,
                    "--from-beginning",
                    "--max-messages",
                    str(size),
                    "--timeout-ms",
                    "15000",
                    "--property",
                    "print.key=true",
                    "--consumer-property",
                    "enable.auto.commit=false",
                ],
                check=True,
                stdout=records,
                timeout=120,
            )
        records.seek(0)
        duplicates = check_records(records, state)
    unique = sum(pair[0] for pair in state.values())
    if unique + duplicates != size or offsets("latest") != end:
        raise RuntimeError("Kafka log changed or could not be read in full")
    print(
        f"OK  Kafka · {size} records, {unique} distinct revisions, {duplicates} identical replays"
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--history",
        action="store_true",
        help="Also verify every retained Kafka revision from offset 0",
    )
    args = parser.parse_args()
    wait_for(
        "an empty outbox and zero committed lag",
        lambda: not metrics()["pending"] and group_lag() == 0,
    )
    check_queues()
    state = current_state()
    check_redis(state)
    if args.history:
        check_history(state)
    if state != current_state() or metrics()["pending"]:
        raise RuntimeError("Bookings changed during the audit. Retry while the lab is idle")
    print(f"OK  {len(state)} buckets · reservations = daily counts = Redis · queues empty")


if __name__ == "__main__":
    try:
        main()
    except (
        RuntimeError,
        OSError,
        ValueError,
        KeyError,
        TypeError,
        subprocess.SubprocessError,
    ) as error:
        sys.exit(f"FAILED  {error}")
