"""Deterministic regression checks. No running lab or network required."""

import argparse
import io
import json
import unittest
from collections import Counter
from contextlib import redirect_stdout
from datetime import date
from unittest.mock import call, patch

import audit
import drill
import observe
import stress
import train


class AccountingTest(unittest.TestCase):
    def test_nearest_rank_and_date_boundary(self):
        self.assertEqual(stress.distribution([4, 2, 3, 1])["p50_ms"], 2)
        self.assertEqual(stress.distribution(range(1, 101))["p95_ms"], 95)
        day = date(2030, 6, 1)
        jobs = stress.create_jobs(day, ["one"] * 5000, ["a", "b"])
        times = {json.loads(job[2])["reservedAtUtc"] for job in jobs}
        self.assertEqual(len(times), 5000)
        self.assertLess(max(times), "2030-06-01T15:00:00Z")
        self.assertEqual([job[3] for job in jobs[:3]], ["a", "b", "a"])

    def test_cancelling_a_wave_restores_nonzero_baselines_and_advances_revisions(self):
        initial = {"a": (12, 2), "b": (0, 0)}
        counts = Counter(["a", "b", "a"])
        self.assertEqual(stress.targets(initial, counts, 1), {"a": (14, 4), "b": (1, 1)})
        self.assertEqual(stress.targets(initial, counts, 2), {"a": (16, 2), "b": (2, 0)})

    def test_visible_latest_snapshot_does_not_prove_all_stages_drained(self):
        delta = Counter(published=10, bridged=10, applied=6, ignored=3)
        self.assertFalse(stress.finished(delta, 10))
        delta["ignored"] += 1
        self.assertTrue(stress.finished(delta, 10))
        delta["pending"] += 1
        self.assertFalse(stress.finished(delta, 10))

    @patch.object(observe, "MANAGEMENT", ["one", "two"])
    def test_shared_outbox_is_not_double_counted_across_pods(self):
        points = {metric: "2.0" for metric in observe.METRICS}
        with patch.object(observe, "scrape", return_value=points):
            result = observe.metrics()
        self.assertEqual(result["pending"], 2)
        self.assertEqual(result["published"], 4)

    def test_unreachable_kafka_is_not_zero_lag(self):
        points = {f'kafka_group_lag{{partition="{i}"}}': str(i) for i in range(3)}
        with patch.object(observe, "scrape", return_value=points):
            self.assertEqual(observe.group_lag(), 3)
            points['kafka_group_lag{partition="0"}'] = "NaN"
            self.assertIsNone(observe.group_lag())


class HistoryTest(unittest.TestCase):
    key = audit.PREFIX + "one:2030-06-01"

    def record(self, revision, count):
        body = {
            "beachId": "one",
            "visitDate": "2030-06-01",
            "revision": revision,
            "confirmed": count,
        }
        return self.key + "\t" + json.dumps(body)

    def test_out_of_order_identical_replay_is_valid(self):
        records = [self.record(2, 0), self.record(1, 1), self.record(2, 0)]
        self.assertEqual(audit.check_records(records, {self.key: (2, 0)}), 1)

    def test_missing_event_wrong_count_and_conflicting_replay_all_fail(self):
        for sequence in (
            [(1, 1), (3, 1)],
            [(1, 1), (2, 2), (3, 3)],
            [(1, 1), (2, 2), (2, 0), (3, 1)],
            [(1, 1), (2, 4), (3, 1)],
            [(1, 1), (2, 0), (3, True)],
        ):
            with self.subTest(sequence=sequence), self.assertRaises(RuntimeError):
                records = [self.record(*pair) for pair in sequence]
                audit.check_records(records, {self.key: (3, 1)})

    def test_no_full_coverage_claim_after_kafka_retention(self):
        with (
            patch.object(audit, "offsets", return_value={0: 1, 1: 0, 2: 0}),
            self.assertRaisesRegex(RuntimeError, "retention"),
        ):
            audit.check_history({})


class CalibrationTest(unittest.TestCase):
    def test_uses_both_phases_including_drain(self):
        trial = {
            "workers": 4,
            "create": {
                "requests": 100,
                "http_ms": 500,
                "p50_ms": 10,
                "p95_ms": 15,
                "p99_ms": 1000,
                "drain_ms": 20,
            },
            "cancel": {
                "requests": 100,
                "http_ms": 400,
                "p50_ms": 5,
                "p95_ms": 25,
                "p99_ms": 42,
                "drain_ms": 80,
            },
        }
        score = train.score([trial], 25, 80)
        self.assertEqual(score["settled_rps"], 200)
        self.assertEqual(score["p50_ms"], 10)
        self.assertEqual(score["p95_ms"], 25)
        self.assertEqual(score["p99_ms"], 1000)
        self.assertTrue(score["passed"])
        self.assertFalse(train.score([trial], 25, 79)["passed"])
        self.assertFalse(train.score([trial], 24, 80)["passed"])

    def test_lower_concurrency_wins_within_five_percent_of_best_eligible_rate(self):
        rows = [
            {"workers": 4, "passed": True, "settled_rps": 94},
            {"workers": 8, "passed": True, "settled_rps": 95},
            {"workers": 16, "passed": True, "settled_rps": 100},
            {"workers": 32, "passed": False, "settled_rps": 200},
        ]
        self.assertEqual(train.choose(rows), 8)
        self.assertIsNone(train.choose(rows[-1:]))

    def test_no_recommendation_when_double_volume_fails(self):
        args = argparse.Namespace(shape="hot", users=1, count=600, p95_ms=100, drain_ms=500)

        visited = set()

        def fake_trial(options, tokens, day):
            self.assertNotIn(day, visited)
            visited.add(day)
            wave = {
                "requests": options.count,
                "http_ms": 1000,
                "p50_ms": 18,
                "p95_ms": 25,
                "p99_ms": 58,
                "drain_ms": 501 if options.count == 1200 else 50,
            }
            return {"workers": options.workers, "create": wave, "cancel": wave}

        with (
            patch.object(train, "run", side_effect=fake_trial),
            patch.object(train, "accounts", return_value=["private-token"]),
            patch.object(train, "save_report") as save,
            redirect_stdout(io.StringIO()),
            self.assertRaises(SystemExit),
        ):
            train.train(args)
        report = save.call_args.args[1]
        self.assertFalse(report["verified"])
        self.assertNotIn("private-token", json.dumps(report))


class IsolationTest(unittest.TestCase):
    def test_redis_outage_report_samples_after_both_fallback_probes(self):
        counts = {"one": (1, 1), "two": (2, 2)}
        samples = [Counter(requeued=3), Counter(requeued=3, read_errors=9, bypassed=6)]
        with (
            patch.object(stress, "metrics", side_effect=samples),
            patch.object(stress, "visible", return_value=True) as visible,
            patch.object(stress, "database", return_value=counts),
            redirect_stdout(io.StringIO()),
        ):
            before = Counter(requeued=2, read_errors=7, bypassed=4)
            evidence = stress.verify_outage("redis", before, date(2030, 6, 1), counts, 3)
        self.assertEqual(visible.call_count, 2)
        self.assertEqual(evidence["read_errors"], 2)
        self.assertEqual(evidence["bypassed"], 2)
        self.assertEqual(evidence["requeued"], 1)

    def test_outage_always_restores_its_own_service(self):
        with (
            patch.object(
                drill.subprocess,
                "check_output",
                side_effect=[drill.API.removeprefix("http://"), "app\nredis\n"],
            ),
            patch.object(drill.subprocess, "run") as run,
        ):
            with self.assertRaises(KeyboardInterrupt), drill.offline("redis"):
                raise KeyboardInterrupt
            self.assertEqual(
                run.call_args_list,
                [
                    call(["./lab", "compose", "stop", "redis"], check=True),
                    call(["./lab", "compose", "start", "redis"], check=True),
                ],
            )

    def test_wrong_port_or_out_of_scope_service_is_not_touched(self):
        with (
            patch.object(drill.subprocess, "check_output", side_effect=["127.0.0.1:0", "redis"]),
            patch.object(drill.subprocess, "run") as run,
        ):
            with self.assertRaises(ValueError), drill.offline("postgres"):
                self.fail("Never stop PostgreSQL")
            with self.assertRaises(RuntimeError), drill.offline("redis"):
                self.fail("Unknown target")
            run.assert_not_called()

    def test_failed_drill_cleans_its_own_booking(self):
        with (
            patch.object(drill, "sign_in", return_value="only-this-user"),
            patch.object(drill, "run_drill", side_effect=RuntimeError("failed probe")),
            patch.object(
                drill,
                "request",
                side_effect=[
                    {"status": "UP"},
                    [{"beachId": "one", "reservationId": "owned"}],
                    None,
                ],
            ) as request,
        ):
            with self.assertRaisesRegex(RuntimeError, "failed probe"):
                drill.main()
            request.assert_called_with(
                "/api/beaches/one/reservations/owned",
                method="DELETE",
                token="only-this-user",
                expected=204,
            )


if __name__ == "__main__":
    unittest.main()
