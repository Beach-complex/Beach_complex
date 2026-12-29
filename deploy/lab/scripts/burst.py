"""Competing writers and consumers for a single busy beach/day."""

import secrets
import time
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone

from check import request, sign_in, wait_for

BATCH = 24


def main():
    token = sign_in()
    beach = next(b for b in request("/api/beaches") if b["code"] == "SONGJEONG")
    prefix = "/api/beaches/" + beach["id"]
    day = datetime.now(timezone.utc).date() + timedelta(days=1 + secrets.randbelow(365))
    count_url = f"{prefix}/reservation-count?date={day}"
    baseline = request(count_url)

    def create(second):
        request(
            prefix + "/reservations",
            method="POST",
            token=token,
            expected=201,
            body={"reservedAtUtc": f"{day}T04:00:{second:02d}Z"},
        )

    def cancel(booking):
        request(
            prefix + "/reservations/" + booking["reservationId"],
            method="DELETE",
            token=token,
            expected=204,
        )

    def check_view(revisions, change):
        def matches():
            view = request(count_url)
            return (
                view["source"] == "REDIS"
                and view["revision"] == baseline["revision"] + revisions
                and view["confirmed"] == baseline["confirmed"] + change
            )

        wait_for(f"Redis revision +{revisions}", matches)

    started = time.monotonic()
    try:
        with ThreadPoolExecutor(max_workers=8) as pool:
            list(pool.map(create, range(BATCH)))
        check_view(BATCH, BATCH)
        print(f"OK  {BATCH} creations projected in {time.monotonic() - started:.2f}s")
    finally:
        # The test only owns the reservations of its newly registered user.
        bookings = request("/api/beaches/reservations", token=token)
        with ThreadPoolExecutor(max_workers=8) as pool:
            list(pool.map(cancel, bookings))
    check_view(2 * BATCH, 0)
    print(
        f"OK  {BATCH} cancellations, revision +{2 * BATCH}, count restored "
        f"in {time.monotonic() - started:.2f}s total"
    )


if __name__ == "__main__":
    main()
