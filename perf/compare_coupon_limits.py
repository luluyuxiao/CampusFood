#!/usr/bin/env python3
"""Run the coupon A–F matrix on isolated local servers. Never copy tokens into results."""

import argparse
from contextlib import closing
import csv
import datetime as dt
import http.client
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import threading
import time
import uuid

from fixtures import Api, admin, create_coupon
from summarize import summarize


PLAN = Path(__file__).with_name("campusfood.jmx")
# Relative port, shared quota per second (0 = off), sold-out marker.
ARMS = {
    "A": (0, 0, False), "B": (1, 200, False), "C": (2, 0, True),
    "D": (3, 200, True), "E": (4, 100, True), "F": (5, 300, True),
}
SCENARIOS = [
    # Scenario, clients, total stock, ramp in seconds (0 = barrier).
    ("normal", 48, 24, 1),
    ("hot", 100, 50, 0), ("hot", 200, 50, 0), ("hot", 500, 50, 0),
    ("soldout", 400, 1, 8), ("threshold", 500, 550, 0),
]
BARRIER = """<SyncTimer guiclass="TestBeanGUI" testclass="SyncTimer" testname="All threads ready">
          <intProp name="groupSize">0</intProp>
          <longProp name="timeoutInMs">30000</longProp>
        </SyncTimer>
        <hashTree/>
        """
VERIFY_SQL = """
SELECT a.stock, a.total_stock, COUNT(u.id), COUNT(DISTINCT u.user_id),
       COUNT(u.id) - COUNT(DISTINCT u.user_id)
FROM coupon_activity a LEFT JOIN user_coupon u ON u.activity_id = a.id
WHERE a.id = {activity} AND a.merchant_id = {merchant}
GROUP BY a.id, a.stock, a.total_stock;
SELECT user_id FROM user_coupon WHERE activity_id = {activity} ORDER BY user_id;
"""
COUNTERS_SQL = """
SHOW GLOBAL STATUS WHERE Variable_name IN (
  'Com_select', 'Com_update', 'Com_insert', 'Com_insert_select', 'Com_delete',
  'Com_commit', 'Com_rollback', 'Innodb_row_lock_waits', 'Innodb_row_lock_time'
);
SELECT CASE SUBSTRING_INDEX(EVENT_NAME, '/', -1)
  WHEN 'select' THEN 'appSelect' WHEN 'insert' THEN 'appInsert'
  WHEN 'insert_select' THEN 'appInsertSelect' WHEN 'update' THEN 'appUpdate'
  WHEN 'commit' THEN 'appCommit' WHEN 'rollback' THEN 'appRollback'
  END, COUNT_STAR
FROM performance_schema.events_statements_summary_by_user_by_event_name
WHERE USER = 'campusfood' AND EVENT_NAME IN ('statement/sql/select', 'statement/sql/insert',
  'statement/sql/insert_select', 'statement/sql/update', 'statement/sql/commit', 'statement/sql/rollback');
SELECT COALESCE(SUM(IF(LOWER(DIGEST_TEXT) LIKE 'update %coupon_activity%set%stock%', COUNT_STAR, 0)), 0),
       COALESCE(SUM(IF(LOWER(DIGEST_TEXT) LIKE 'select %coupon_activity%', COUNT_STAR, 0)), 0),
       COALESCE(SUM(IF(LOWER(DIGEST_TEXT) LIKE 'insert %user_coupon%', COUNT_STAR, 0)), 0),
       COALESCE(SUM(IF(LOWER(DIGEST_TEXT) LIKE 'select @@session%transaction_%', COUNT_STAR, 0)), 0),
       COALESCE(SUM(IF(LOWER(DIGEST_TEXT) LIKE 'select %auth_version%from %user%where %id%', COUNT_STAR, 0)), 0)
FROM performance_schema.events_statements_summary_by_digest WHERE SCHEMA_NAME = DATABASE();
SELECT COUNT_STAR, COUNT_READ_WRITE, COUNT_READ_ONLY
FROM performance_schema.events_transactions_summary_by_user_by_event_name
WHERE USER = 'campusfood' AND EVENT_NAME = 'transaction';
"""


def save(path, obj):
    path.write_text(json.dumps(obj, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")


def read_csv(path):
    with path.open(encoding="utf-8", newline="") as file:
        return list(csv.DictReader(file))


def cases(base_port, smoke_port):
    def case(group, arm, scenario, clients, stock, ramp):
        offset, limit, marker = ARMS[arm]
        return {
            "name": f"r{group}-{scenario}-{clients}-{arm}", "scenario": scenario,
            "round": group, "arm": arm, "port": smoke_port or base_port + offset,
            "threads": clients, "loops": 1, "ramp": ramp, "requests": clients,
            "accounts": clients, "initialStock": 0 if scenario == "soldout" else stock,
            "totalStock": stock, "activityLimit": limit, "soldoutEnabled": marker,
        }

    if smoke_port:
        yield case(0, "A", "hot", 500, 50, 0)
        return
    for arm in ARMS:
        yield case(0, arm, *SCENARIOS[0])
    for group, order in enumerate(("ABCD", "BDAC", "DCBA"), 1):
        for settings in SCENARIOS:
            # In the sufficient-stock test, all arms use the same marker configuration.
            arms = order.translate(str.maketrans("ABCD", "CEDF")) if settings[0] == "threshold" else order
            for arm in arms:
                yield case(group, arm, *settings)


class Database:
    def __init__(self, project):
        if not re.fullmatch(r"campusfood-coupon-[a-z0-9_-]+", project):
            raise ValueError("Use a dedicated campusfood-coupon-* Compose project")
        self.project = project

    def mysql(self, query):
        cmd = ["docker", "exec", "-i", self.project + "-mysql-1", "sh", "-c",
               'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot -BN "$MYSQL_DATABASE"']
        return subprocess.check_output(cmd, input=query, text=True, timeout=20).splitlines()

    def redis(self, *args):
        cmd = ["docker", "exec", self.project + "-redis-1", "sh", "-c",
               'REDISCLI_AUTH="$REDIS_PASSWORD" exec redis-cli --raw "$@"', "_", *args]
        return subprocess.check_output(cmd, text=True, timeout=20).strip()

    def verify(self, run):
        rows = self.mysql(VERIFY_SQL.format(activity=int(run["activityId"]), merchant=int(run["merchantId"])))
        if not rows:
            raise ValueError("Activity not found in the selected isolated database")
        data = dict(zip(("stock", "totalStock", "issued", "distinctUsers", "duplicates"),
                        map(int, rows[0].split())))
        data["userIds"] = list(map(int, rows[1:]))
        data["markerTtlMs"] = int(self.redis("PTTL", f"cf:coupon:soldout:{run['activityId']}"))
        return data

    def counters(self, port):
        rows = self.mysql(COUNTERS_SQL)
        counts = {key: int(value) for key, value in (line.split() for line in rows[:-2])}
        counts.update(zip(("couponUpdates", "couponSelects", "couponIssues", "driverSessionSelects", "authSelects"),
                          map(int, rows[-2].split())))
        counts.update(zip(("transactions", "transactionsReadWrite", "transactionsReadOnly"),
                          map(int, rows[-1].split())))
        stats = dict(line.split(":", 1) for line in self.redis("INFO", "stats").splitlines() if ":" in line)
        with closing(http.client.HTTPConnection("127.0.0.1", port, timeout=5)) as connection:
            hikari = {key: metric(connection, key) for key in ("usage", "acquire", "timeout")}
        return {"timeMs": time.time_ns() // 1_000_000, "mysql": counts, "hikari": hikari,
                "redis": {"total_commands_processed": int(stats["total_commands_processed"])}}


def metric(connection, name):
    connection.request("GET", "/actuator/metrics/hikaricp.connections." + name)
    response = connection.getresponse()
    if response.status != 200:
        raise RuntimeError(f"Hikari metric {name} returned HTTP {response.status}")
    return {v["statistic"]: v["value"] for v in json.load(response)["measurements"]}


def sample_pool(port, pool, stop):
    with closing(http.client.HTTPConnection("127.0.0.1", port, timeout=3)) as connection:
        while not stop.is_set():
            try:
                active = int(metric(connection, "active")["VALUE"])
                pending = int(metric(connection, "pending")["VALUE"])
                pool["samples"].append({"timeMs": time.time_ns() // 1_000_000,
                                        "active": active, "pending": pending})
            except (OSError, RuntimeError, http.client.HTTPException):
                connection.close()
                pool["failedProbes"] += 1
            stop.wait(.05)


def load_test(run, folder, plan, buyers, db):
    port = run["port"]
    with closing(http.client.HTTPConnection("127.0.0.1", port, timeout=5)) as connection:
        maximum = int(metric(connection, "max")["VALUE"])
    pool = {"maximum": maximum, "samples": [], "failedProbes": 0}
    stop = threading.Event()
    thread = threading.Thread(target=sample_pool, args=(port, pool, stop))
    with tempfile.NamedTemporaryFile(mode="w", newline="", encoding="utf-8", suffix=".csv") as file:
        writer = csv.DictWriter(file, fieldnames=("token", "requestKey", "userId"))
        writer.writeheader()
        writer.writerows(buyers)
        file.flush()
        command = [
            "jmeter", "-n", "-t", str(plan), "-Jscenario=coupon", "-Jhost=127.0.0.1",
            f"-Jport={port}", "-JhttpImplementation=Java", f"-JactivityId={run['activityId']}",
            f"-Jthreads={run['threads']}", "-Jloops=1", f"-Jramp={run['ramp']}", f"-Jcsv={file.name}",
            "-Jsample_variables=businessCode,businessStatus,userId", "-l", str(folder / "samples.jtl"),
            "-j", str(folder / "jmeter.log"),
        ]
        save(folder / "before.json", db.counters(port))
        thread.start()
        try:
            with (folder / "jmeter-stdout.log").open("w") as log:
                subprocess.run(command, stdout=log, stderr=subprocess.STDOUT, check=True, timeout=100,
                               env={**os.environ, "HEAP": "-Xms1g -Xmx1g -XX:MaxMetaspaceSize=256m"})
        finally:
            stop.set()
            thread.join()
            save(folder / "after.json", db.counters(port))
            for key in ("active", "pending"):
                pool["peak" + key.capitalize()] = max((p[key] for p in pool["samples"]), default=None)
            save(folder / "pool.json", pool)


def execute(run, folder, plan, accounts, db, token, merchant):
    api = Api(f"http://127.0.0.1:{run['port']}")
    reference = dt.datetime.fromtimestamp(int(db.redis("TIME").splitlines()[0]), tz=dt.timezone.utc)
    activity = create_coupon(api, token, uuid.uuid4().hex[:12], run["totalStock"], reference_time=reference)
    run.update(activityId=activity, merchantId=merchant)
    save(folder / "run.json", run)
    if run["scenario"] == "soldout":
        api.request("POST", f"/coupons/activities/{activity}/claim", token=accounts[-1]["token"])
        # Do not charge the preparatory claim against the timed request window.
        time.sleep(1.1)
    initial = db.verify(run)
    save(folder / "db-before.json", initial)
    if initial["stock"] != run["initialStock"] or initial["totalStock"] != run["totalStock"]:
        raise ValueError("Unexpected stock before the test")
    if run["scenario"] == "soldout" and (initial["markerTtlMs"] > 0) != run["soldoutEnabled"]:
        raise ValueError("Check the sold-out configuration before measuring the pre-sold activity")
    buyers = accounts[:run["requests"]]
    load_test(run, folder, plan, buyers, db)
    final = db.verify(run)
    save(folder / "db-after.json", final)
    rows = read_csv(folder / "samples.jtl")
    stats = summarize(rows)
    save(folder / "latency.json", stats)
    print(f"{run['name']}: {stats['samples']} requests, {stats['businessOutcomes']}, "
          f"stock={final['stock']}, duplicates={final['duplicates']}", flush=True)
    if len(rows) != run["requests"] or {r["userId"] for r in rows} != {b["userId"] for b in buyers}:
        raise ValueError("Missing JMeter requests or incorrect buyers")
    issued = {int(row["userId"]) for row in rows if row["responseCode"] == "200" and row["success"] == "true"}
    if (final["stock"] < 0 or final["duplicates"] or final["stock"] + final["issued"] != run["totalStock"]
            or final["userIds"] != sorted(issued.union(initial["userIds"]))):
        raise ValueError("Stock, unique owners or SQL vs. HTTP mismatch")
    # Preserve measured errors instead of silently retrying a whole round that contained a 5xx.
    if (not run["round"] and stats["errors"]) or "401" in stats["httpStatuses"]:
        raise ValueError(f"Unexpected HTTP or business result in {folder}")
    (folder / "complete").touch()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--accounts", type=Path, required=True)
    parser.add_argument("--project", required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--base-port", type=int, default=19211, help="A–F must use six consecutive local ports")
    parser.add_argument("--smoke-port", type=int, help="Single baseline barrier check with the last 500 accounts")
    parser.add_argument("--resume", action="store_true", help="Skip complete runs and archive incomplete attempts")
    args = parser.parse_args()
    matrix = list(cases(args.base_port, args.smoke_port))
    accounts = read_csv(args.accounts)
    size = sum(run["requests"] + int(run["scenario"] == "soldout") for run in matrix)
    if len(accounts) < size or len({a["userId"] for a in accounts}) != len(accounts):
        parser.error(f"Need {size} or more distinct registered students")
    if args.smoke_port:
        accounts = accounts[-size:]
    db = Database(args.project)
    if db.redis("PING") != "PONG" or db.mysql("SELECT DATABASE()") != ["campusfood"]:
        parser.error("Isolated databases are unavailable")
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=True)
    plan = PLAN.read_text(encoding="utf-8")
    barrier = output / "coupon-barrier.jmx"
    anchor = "<JSR223PostProcessor "
    if plan.count(anchor) != 1:
        raise ValueError("Expected exactly one postprocessor in the JMeter template")
    barrier.write_text(plan.replace(anchor, BARRIER + anchor), encoding="utf-8")
    (output / "counters.sql").write_text(COUNTERS_SQL, encoding="utf-8")
    (output / "verify.sql").write_text(VERIFY_SQL.format(activity="@activity", merchant="@merchant"), encoding="utf-8")
    token, merchant = admin(Api(f"http://127.0.0.1:{matrix[0]['port']}"))
    offset = 0
    for run in matrix:
        count = run["requests"] + int(run["scenario"] == "soldout")
        selected = accounts[offset:offset + count]
        offset += count
        folder = output / ("runs" if run["round"] else "warmup") / run["name"]
        if args.resume and folder.exists():
            if (folder / "complete").exists():
                continue
            attempts = output / "attempts"
            attempts.mkdir(exist_ok=True)
            folder.rename(attempts / f"{run['name']}-{time.time_ns()}")
        folder.mkdir(parents=True)
        execute(run, folder, barrier if not run["ramp"] else PLAN, selected, db, token, merchant)


if __name__ == "__main__":
    main()
