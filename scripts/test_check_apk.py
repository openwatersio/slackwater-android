"""Tests for check-apk.py's worker checks: the workers the app queues are listed, and R8 kept each listed name."""

import importlib.util
import tempfile
import textwrap
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("check_apk", HERE / "check-apk.py")
checker = importlib.util.module_from_spec(spec)
spec.loader.exec_module(checker)

WORKERS = {"io.example.alerts.SyncWorker", "io.example.widgets.RefreshWorker"}
MAPPING = textwrap.dedent("""\
    # compiler: R8
    io.example.MainActivity -> io.example.MainActivity:
        void onCreate(android.os.Bundle) -> onCreate
    io.example.alerts.SyncWorker -> io.example.alerts.SyncWorker:
    # {"id":"sourceFile","fileName":"SyncWorker.kt"}
        1:1:void <init>(android.content.Context,androidx.work.WorkerParameters):22:22 -> <init>
    io.example.core.Model -> lv:
    io.example.widgets.RefreshWorker -> io.example.widgets.RefreshWorker:
    """)


class WorkerNames(unittest.TestCase):
    def test_kept_workers_pass(self):
        checker.verify_worker_names(MAPPING, WORKERS)

    def test_a_renamed_worker_fails(self):
        mapping = MAPPING.replace("-> io.example.alerts.SyncWorker:", "-> a.b:")
        with self.assertRaisesRegex(ValueError, r"renamed the worker io\.example\.alerts\.SyncWorker to a\.b"):
            checker.verify_worker_names(mapping, WORKERS)

    def test_a_missing_worker_fails(self):
        mapping = "\n".join(line for line in MAPPING.splitlines() if "RefreshWorker" not in line)
        with self.assertRaisesRegex(ValueError, r"io\.example\.widgets\.RefreshWorker is not in the build"):
            checker.verify_worker_names(mapping, WORKERS)

    def test_a_member_named_like_a_worker_is_not_a_class(self):
        # A field whose type is the worker sits on an indented line and must not count as the class.
        mapping = "io.example.Holder -> a:\n    io.example.alerts.SyncWorker -> io.example.alerts.SyncWorker:\n"
        with self.assertRaisesRegex(ValueError, "is not in the build"):
            checker.verify_worker_names(mapping, {"io.example.alerts.SyncWorker"})

    def test_a_truncated_class_line_is_not_a_class(self):
        # A mapping cut off after the name, before the colon that ends a class line.
        mapping = "io.example.alerts.SyncWorker -> io.example.alerts.SyncWorker"
        with self.assertRaisesRegex(ValueError, "is not in the build"):
            checker.verify_worker_names(mapping, {"io.example.alerts.SyncWorker"})

    def test_a_worker_listed_twice_fails(self):
        mapping = "io.example.alerts.SyncWorker -> b:\n" + MAPPING
        with self.assertRaisesRegex(ValueError, "lists the worker io.example.alerts.SyncWorker twice"):
            checker.verify_worker_names(mapping, WORKERS)


class WorkerInventory(unittest.TestCase):
    def enqueued(self, *sources):
        with tempfile.TemporaryDirectory() as directory:
            for number, source in enumerate(sources):
                Path(directory, f"File{number}.kt").write_text(textwrap.dedent(source))
            return checker.enqueued_workers(directory)

    def test_finds_each_way_of_building_a_request(self):
        found = self.enqueued(
            """\
            val once = OneTimeWorkRequestBuilder<SyncWorker>().build()
            val often = PeriodicWorkRequestBuilder<io.example.widgets.RefreshWorker>(15, TimeUnit.MINUTES).build()
            """,
            """\
            val java = OneTimeWorkRequest.Builder(ExportWorker::class.java).build()
            val short = OneTimeWorkRequest.from(PurgeWorker::class.java)
            // A data class above a worker, and a comment saying "class for", name no request.
            data class Options(val delay: Long)
            class Plain(val worker: Worker)
            """,
        )
        self.assertEqual(found, {"SyncWorker", "RefreshWorker", "ExportWorker", "PurgeWorker"})

    def test_listed_workers_pass(self):
        checker.verify_worker_inventory({"SyncWorker", "RefreshWorker"}, WORKERS)

    def test_an_unlisted_worker_fails(self):
        with self.assertRaisesRegex(ValueError, "queues work for ExportWorker"):
            checker.verify_worker_inventory({"SyncWorker", "ExportWorker"}, WORKERS)

    def test_no_requests_fails(self):
        with self.assertRaisesRegex(ValueError, "no work requests"):
            checker.verify_worker_inventory(set(), WORKERS)

    def test_a_listed_worker_the_app_no_longer_queues_passes(self):
        # Phones can still hold its work, so its name stays listed and checked.
        checker.verify_worker_inventory({"SyncWorker"}, WORKERS)

    def test_the_app_queues_only_listed_workers(self):
        checker.verify_worker_inventory(checker.enqueued_workers(HERE.parent / "app/src/main"), checker.WORKERS)


if __name__ == "__main__":
    unittest.main()
