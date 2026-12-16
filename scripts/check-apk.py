"""Check a built APK or app bundle against the reviewed resource manifest."""
import hashlib
import json
import re
import runpy
from pathlib import Path
import sys
import zipfile


def verify_current_ranges(catalog, index):
    records = json.loads(catalog)
    lines = index.decode("utf-8").splitlines()
    if len(lines) != len(records):
        raise ValueError("Current index row count differs from catalog")
    for record, line in zip(records, lines):
        station_id, offset, size, subordinate, signal = line.split("\t")
        start, length = int(offset), int(size)
        if start < 0 or length <= 0 or start + length > len(catalog):
            raise ValueError(f"Invalid current byte range: {station_id}")
        expected_signal = abs(record["meanFlow"]) + sum(c["amplitude"] for c in record["constituents"])
        if int(subordinate) != int("reference" in record) or float(signal) != expected_signal:
            raise ValueError(f"Current index rank differs from catalog: {station_id}")
        selected = json.loads(catalog[start:start + length])
        if record["id"] != station_id or selected != record:
            raise ValueError(f"Current index points to the wrong record: {station_id}")


# A bundle is compressed throughout. Google Play decides what to store uncompressed in the APKs it
# builds from the globs AGP writes into BundleConfig.pb for each noCompress entry.
BUNDLE_UNCOMPRESSED = {
    "station and current TCDBs": b"**[tT][cC][dD][bB]",
    "currents.json": b"**[cC][uU][rR][rR][eE][nN][tT][sS].[jJ][sS][oO][nN]",
}


MAPPING = "BUNDLE-METADATA/com.android.tools.build.obfuscation/proguard.map"
# WorkManager stores a worker's class name with the work it queues, so these names are on the phones of everyone who
# has run a build that queued them. Moving or renaming a worker needs the old class kept under its old name, with its
# line here, until no installed build can still hold work under it. A WorkerFactory that maps the old name is the
# other way, and then the line goes with the class: nothing here checks the factory. The check below matches the
# classes the app queues by their short names, so a second worker with a listed short name needs its own line added.
WORKERS = {
    "io.openwaters.slackwater.android.alerts.ReminderSyncWorker",
    "io.openwaters.slackwater.android.premium.PremiumAcknowledgeWorker",
    "io.openwaters.slackwater.android.widgets.WidgetRefreshWorker",
}
ENQUEUED = re.compile(r"\b(?:OneTime|Periodic)WorkRequestBuilder\s*<\s*([\w.]+)\s*>|\b\w*WorkRequest\.(?:Builder|from)\(\s*([\w.]+)::class")
CLASS_LINE = re.compile(r"^(\S+) -> (\S+):$")


def enqueued_workers(sources):
    """The simple names of the worker classes the Kotlin under `sources` builds work requests for."""
    names = set()
    for path in sorted(Path(sources).rglob("*.kt")):
        for kotlin, java in ENQUEUED.findall(path.read_text()):
            names.add((kotlin or java).rsplit(".", 1)[-1])
    return names


def verify_worker_inventory(enqueued, workers):
    """Every worker the app queues must be listed, or its name is never checked."""
    listed = {worker.rsplit(".", 1)[-1] for worker in workers}
    if not enqueued:
        raise ValueError("Found no work requests in the app's sources")
    for name in sorted(enqueued - listed):
        raise ValueError(f"The app queues work for {name}, which WORKERS in scripts/check-apk.py does not list")


def verify_worker_names(mapping, workers):
    """Each listed worker must be in the R8 mapping under its own name. Only WorkManager's own rules keep those names,
    and nothing else fails when they stop."""
    kept = {}
    for line in mapping.splitlines():
        # Class lines start at the margin: "original.Name -> obfuscated.Name:". Members are indented.
        header = CLASS_LINE.match(line)
        if not header or header.group(1) not in workers:
            continue
        original, renamed = header.groups()
        if original in kept:
            raise ValueError(f"The R8 mapping lists the worker {original} twice")
        kept[original] = renamed
    for worker in sorted(workers):
        if worker not in kept:
            raise ValueError(f"The worker {worker} is not in the build. Phones may hold work queued under that name")
        if kept[worker] != worker:
            raise ValueError(f"R8 renamed the worker {worker} to {kept[worker]}")


def verify(package):
    root = Path(__file__).resolve().parent.parent
    bundle = str(package).endswith(".aab")
    assets = ("base/" if bundle else "") + "assets/"
    lock = json.loads((root / "upstream.lock.json").read_text())
    expected = {assets + "slackwater/" + entry["name"]: entry["sha256"] for entry in lock["resources"]["assets"]}
    index = runpy.run_path(str(root / "scripts/index-currents.py"))["index_currents"]
    catalog = (root / "app/src/main/assets/slackwater/currents.json").read_bytes()
    expected[assets + "slackwater/current-index.tsv"] = hashlib.sha256(index(catalog)).hexdigest()
    with zipfile.ZipFile(package) as archive:
        # AGP generates these two ART profiles; neither is a product-data input.
        profiles = {assets + "dexopt/baseline.prof", assets + "dexopt/baseline.profm"}
        actual = [item.filename for item in archive.infolist() if item.filename.startswith(assets) and item.filename not in profiles]
        if sorted(actual) != sorted(expected):
            raise ValueError("Asset manifest differs from the reviewed allowlist")
        for name, digest in expected.items():
            if hashlib.sha256(archive.read(name)).hexdigest() != digest:
                raise ValueError(f"Asset hash mismatch: {name}")
        if bundle:
            config = archive.read("BundleConfig.pb")
            for name, glob in BUNDLE_UNCOMPRESSED.items():
                # A protobuf string is stored behind its length, so this matches the whole glob and not a longer one.
                if bytes([len(glob)]) + glob not in config:
                    raise ValueError(f"The bundle does not keep {name} uncompressed")
        else:
            for name in ("stations.tcdb", "currents.tcdb"):
                if archive.getinfo(assets + "slackwater/" + name).compress_type != zipfile.ZIP_STORED:
                    raise ValueError(f"{name} must be uncompressed")
            if archive.getinfo(assets + "slackwater/currents.json").compress_type != zipfile.ZIP_STORED:
                raise ValueError("currents.json must be uncompressed for indexed reads")
        verify_current_ranges(archive.read(assets + "slackwater/currents.json"),
                              archive.read(assets + "slackwater/current-index.tsv"))
        for name in archive.namelist():
            if name.endswith(".dex") and b"Lio/openwaters/slackwater/android/core/FixtureSmoke;" in archive.read(name):
                raise ValueError("Test fixture code entered the app")
        # Only a bundle carries the mapping; an APK's sits beside it in the build directory.
        if bundle:
            if MAPPING not in archive.namelist():
                raise ValueError("The bundle has no R8 mapping, so the release build was not minified")
            verify_worker_inventory(enqueued_workers(root / "app/src/main"), WORKERS)
            verify_worker_names(archive.read(MAPPING).decode("utf-8"), WORKERS)
    checks = "uncompressed TCDB, fixture exclusion, and worker names" if bundle else "uncompressed TCDB, and fixture exclusion"
    print(f"Verified {len(expected)} {'bundle' if bundle else 'APK'} assets, {checks}.")


if __name__ == "__main__":
    verify(sys.argv[1])
