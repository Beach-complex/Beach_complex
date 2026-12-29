"""Repeatable latency checks without a running lab or a clock dependency."""

import argparse
import io
import json
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from unittest.mock import patch

import report
import stress


def trial(latencies, delay=10):
    return {
        "shape": "hot",
        "workers": 4,
        "users": 1,
        "count": len(latencies),
        "buckets": 1,
        "kind_pods": 0,
        "fault": None,
        "create": {
            "requests": len(latencies),
            "request_samples_ms": latencies,
            "visible_ms": delay,
            "drain_ms": delay + 5,
        },
        "cancel": {
            "requests": len(latencies),
            "request_samples_ms": [2] * len(latencies),
            "visible_ms": delay + 100,
            "drain_ms": delay + 105,
        },
    }


class LatencyTest(unittest.TestCase):
    def test_small_samples_have_an_explicit_maximum_and_no_spurious_tails(self):
        stats = stress.distribution([10000, 2, 1])
        self.assertEqual(
            stats, {"n": 3, "p50_ms": 2, "p95_ms": None, "p99_ms": None, "max_ms": 10000}
        )
        self.assertIn("p99 —", stress.describe(stats))
        with self.assertRaises(ValueError):
            stress.distribution([])

    def test_nearest_rank_thresholds_and_non_integral_ranks(self):
        for n, expected in (
            (1, (1, None, None)),
            (19, (10, None, None)),
            (20, (10, 19, None)),
            (99, (50, 95, None)),
            (100, (50, 95, 99)),
            (201, (101, 191, 199)),
        ):
            with self.subTest(n=n):
                stats = stress.distribution(range(n, 0, -1))
                self.assertEqual((stats["p50_ms"], stats["p95_ms"], stats["p99_ms"]), expected)
                self.assertEqual(stats["max_ms"], n)

    def test_single_wave_keeps_its_percentiles_without_recording_tokens_or_samples(self):
        # One worker takes exactly 1, 2, ... 100 ms per request, with time for setup/teardown.
        ticks = [0]
        for i in range(1, 101):
            ticks.extend((ticks[-1], ticks[-1] + i / 1000))
        ticks.append(ticks[-1])
        jobs = [("POST", "/private-path", None, "private-token")] * 100
        with (
            patch.object(stress, "HTTPConnection") as http,
            patch.object(stress, "now", side_effect=ticks),
        ):
            http.return_value.getresponse.return_value.status = 201
            report, _ = stress.wave(jobs, 1)
        self.assertEqual(report["statuses"], {"201": 100})
        for name, value in (("p50_ms", 50), ("p95_ms", 95), ("p99_ms", 99), ("max_ms", 100)):
            self.assertEqual(report[name], value)
        self.assertNotIn("request_samples_ms", report)
        self.assertNotIn("private", json.dumps(report))

    def test_uses_requests_instead_of_averaging_wave_percentiles(self):
        # Wave p95s are 1000 and 10. The combined p95 is the 190th request.
        results = stress.summarize([trial([10] * 90 + [1000] * 10), trial([10] * 100, 500)])
        http = results["create"]["request_ms"]
        self.assertEqual((http["n"], http["p95_ms"], http["p99_ms"]), (200, 10, 1000))
        self.assertEqual(results["cancel"]["request_ms"]["p99_ms"], 2)
        self.assertEqual(results["create"]["visible_ms"]["n"], 2)
        self.assertIsNone(results["create"]["drain_ms"]["p99_ms"])
        self.assertEqual(results["cancel"]["drain_ms"]["max_ms"], 605)

    def test_201_completed_pairs_yield_separate_batch_tails(self):
        results = stress.summarize(trial([1] * 10, delay) for delay in range(1, 202))
        self.assertEqual(results["create"]["request_ms"]["n"], 2010)
        self.assertEqual(
            results["create"]["visible_ms"],
            {"n": 201, "p50_ms": 101, "p95_ms": 191, "p99_ms": 199, "max_ms": 201},
        )
        self.assertEqual(results["cancel"]["drain_ms"]["p99_ms"], 304)

    def test_does_not_pool_different_workloads_or_incomplete_requests(self):
        other = trial([8, 9])
        other["workers"] = 8
        with self.assertRaisesRegex(ValueError, "workloads"):
            stress.summarize([trial([1, 2]), other])
        other["cancel"]["request_samples_ms"].pop()
        with self.assertRaisesRegex(ValueError, "sample count"):
            stress.summarize([other])


class CombinedReportsTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.base = Path(temp.name)

    def write(self, name, delays, shape="hot"):
        path = self.base / f"{name}.json"
        log = path.with_suffix(".jsonl")
        rows = [dict(trial([3] * 4, delay), shape=shape) for delay in delays]
        options = {
            "repeat": len(rows),
            "shape": shape,
            "count": 4,
            "users": 1,
            "workers": 4,
            "fault": None,
        }
        header = {
            "percentile_method": "nearest_rank",
            "options": options,
            "warmup": 1,
            "trials_file": log.name,
            "summary": stress.summarize(rows),
        }
        path.write_text(json.dumps(header), encoding="utf-8")
        log.write_text("".join(json.dumps(row) + "\n" for row in rows), encoding="utf-8")
        return path

    def test_two_small_series_can_support_a_combined_p99(self):
        first = self.write("first", range(1, 51))
        second = self.write("second", range(51, 101))
        self.assertIsNone(report.combine([first])["summary"]["create"]["visible_ms"]["p99_ms"])
        result = report.combine([second, first])
        self.assertEqual(result["summary"]["create"]["visible_ms"]["p99_ms"], 99)
        self.assertEqual(result["summary"]["cancel"]["request_ms"]["n"], 400)
        self.assertEqual(result["warmup"], 2)
        self.assertEqual(result["options"]["repeat"], 100)

    def test_rejects_double_counting_mixed_workloads_and_missing_rows(self):
        first = self.write("first", range(1, 51))
        second = self.write("second", range(51, 101), "spread")
        with self.assertRaisesRegex(ValueError, "repeated"):
            report.combine([first, first])
        with self.assertRaisesRegex(ValueError, "workloads"):
            report.combine([first, second])
        first.with_suffix(".jsonl").write_text("", encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "does not match"):
            report.combine([first])


class RepeatedRunTest(unittest.TestCase):
    def setUp(self):
        self.args = argparse.Namespace(
            repeat=2, users=1, shape="hot", count=4, workers=4, fault=None
        )
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.path = Path(temp.name) / "trials.jsonl"

    def test_omits_warmup_and_rotates_identity_only_between_complete_pairs(self):
        dates = set()

        def run(args, tokens, day, *, capture=False):
            self.assertNotIn(day, dates)
            dates.add(day)
            if not capture:
                return trial([9999] * 4)
            return trial([1.234] * 4 if tokens == ["first-token"] else [2] * 4)

        with (
            patch.object(stress, "accounts", side_effect=[["first-token"], ["second-token"]]),
            patch.object(stress, "now", side_effect=[0, 3, 2700, 2700]),
            patch.object(stress, "run", side_effect=run),
            patch.object(stress, "report_path", return_value=self.path),
            redirect_stdout(io.StringIO()),
        ):
            report = stress.repeat(self.args)
        contents = self.path.read_text(encoding="utf-8")
        self.assertEqual(len(dates), 3)
        self.assertEqual(len(contents.splitlines()), 2)
        self.assertNotIn("-token", contents + json.dumps(report))
        self.assertEqual(report["trials_file"], self.path.name)
        self.assertEqual(report["warmup"], 1)
        http = report["summary"]["create"]["request_ms"]
        self.assertEqual((http["n"], http["p50_ms"], http["max_ms"]), (8, 1.23, 2))

    def test_interruption_keeps_completed_pairs_without_claiming_success(self):
        with (
            patch.object(stress, "accounts", return_value=["token"]),
            patch.object(stress, "run", side_effect=[{}, trial([1] * 4), KeyboardInterrupt]),
            patch.object(stress, "report_path", return_value=self.path),
            patch.object(stress, "summarize") as summarize,
            redirect_stdout(io.StringIO()),
            self.assertRaises(KeyboardInterrupt),
        ):
            stress.repeat(self.args)
        self.assertEqual(json.loads(self.path.read_text(encoding="utf-8"))["count"], 4)
        summarize.assert_not_called()

    def test_disk_quota_error_keeps_the_previous_line_parseable(self):
        class QuotaStream(io.BytesIO):
            def write(self, row):
                return super().write(row[:3])

        stream = QuotaStream(b'{"count":4}\n')
        stream.seek(0, io.SEEK_END)
        with self.assertRaisesRegex(OSError, "quota"):
            stress.write_trial(stream, trial([1] * 4))
        self.assertEqual(json.loads(stream.getvalue()), {"count": 4})

    def test_failed_summary_never_looks_like_a_complete_report(self):
        with (
            patch.object(stress, "report_path", return_value=self.path),
            patch.object(Path, "replace", side_effect=OSError("out of space")),
            self.assertRaises(OSError),
        ):
            stress.save_report("stress", {"ok": True})
        self.assertEqual(list(self.path.parent.iterdir()), [])

    def test_invalid_series_cannot_start_or_interrupt_a_service(self):
        for args in (
            ["--repeat", "0"],
            ["--repeat", "1001"],
            ["--fault", "kafka", "--repeat", "2"],
        ):
            with (
                self.subTest(args=args),
                patch.object(stress.sys, "argv", ["stress", *args]),
                patch.object(stress, "accounts") as accounts,
                redirect_stderr(io.StringIO()),
                self.assertRaises(SystemExit) as error,
            ):
                stress.main()
            self.assertEqual(error.exception.code, 2)
            accounts.assert_not_called()


if __name__ == "__main__":
    unittest.main()
