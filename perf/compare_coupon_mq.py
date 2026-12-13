#!/usr/bin/env python3
"""Compare synchronous, Redis Stream, and RabbitMQ coupon delivery in an isolated stack."""

import argparse
import csv
import datetime as dt
import json
import os
import re
import subprocess
import time
import urllib.error
import urllib.request
from pathlib import Path

from fixtures import Api, admin, create_coupon, prepare
from summarize import percentile, summarize


ROOT = Path(__file__).resolve().parent.parent
COMMIT = re.compile(r"COUPON_BENCH_COMMIT activity=(\d+) user=(\d+) request=[\w-]+ "
                    r"admitted_ms=\d+ committed_ms=(\d+)")


def mysql(compose, statement):
    return subprocess.check_output(compose + [
        "exec", "-T", "mysql", "sh", "-c",
        'MYSQL_PWD="$MYSQL_PASSWORD" mysql -u "$MYSQL_USER" -NB "$MYSQL_DATABASE" -e "$1"',
        "sh", statement,
    ], cwd=ROOT, text=True, timeout=15).strip()


def redis(compose, *command):
    return subprocess.check_output(compose + [
        "exec", "-T", "redis", "sh", "-c",
        'REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli --raw "$@"', "sh", *command,
    ], cwd=ROOT, text=True, timeout=15).splitlines()


def redis_time(compose):
    seconds, microseconds = map(int, redis(compose, "TIME"))
    return dt.datetime.fromtimestamp(seconds, dt.timezone.utc).replace(microsecond=microseconds)


def check_activity(compose, activity, users):
    key = f"cf:{{coupon}}:activity:{activity}"
    ready, start, end, stock = redis(compose, "HMGET", key, "ready", "start", "end", "stock")
    now = int(redis_time(compose).timestamp() * 1000)
    if ready != "1" or not start or not end or stock != str(users) or not int(start) <= now < int(end):
        raise RuntimeError(f"Coupon activity {activity} not ready at Redis {now}: ready={ready}, start={start}, end={end}, stock={stock}")
    return {"activityId": activity, "redisTimeMs": now, "startMs": int(start), "endMs": int(end), "stock": int(stock)}


def issued(compose, activity):
    row = mysql(compose, f"""
        SELECT stock,
            (SELECT COUNT(*) FROM user_coupon WHERE activity_id = a.id),
            (SELECT COUNT(DISTINCT user_id) FROM user_coupon WHERE activity_id = a.id),
            (SELECT COUNT(*) FROM coupon_claim_request WHERE activity_id = a.id AND status = 'SUCCEEDED'),
            (SELECT COUNT(*) FROM coupon_claim_request WHERE activity_id = a.id AND redis_synced = TRUE)
        FROM coupon_activity a WHERE id = {int(activity)}
        """)
    return dict(zip(("stock", "coupons", "buyers", "succeeded", "redisSynced"), map(int, row.split("\t")), strict=True))


def delivery_count(port, outcome):
    url = f"http://127.0.0.1:{port}/actuator/metrics/campusfood.coupon.stream?tag=result:{outcome}"
    try:
        with urllib.request.urlopen(url, timeout=5) as response:
            return int(json.load(response)["measurements"][0]["value"])
    except urllib.error.HTTPError as error:
        if error.code == 404:
            return 0
        raise


def lock_waits(compose):
    return int(mysql(compose, "SHOW GLOBAL STATUS LIKE 'Innodb_row_lock_waits'").split("\t")[1])


def run_trial(args, compose, accounts, mode, name, activity, *, users, threads):
    folder = args.output / name
    folder.mkdir()
    port, log = {
        "direct": (args.direct_port, args.direct_log),
        "stream": (args.stream_port, args.stream_log),
        "mq": (args.mq_port, args.mq_log),
    }[mode]
    loops = (users + threads - 1) // threads
    before_waits = lock_waits(compose)
    before_confirms = delivery_count(args.mq_port, "confirmed")
    before_stream_commits = delivery_count(args.stream_port, "committed") if args.stream_log else 0
    activity_state = check_activity(compose, activity, users)
    (folder / "activity.json").write_text(json.dumps(activity_state, indent=2) + "\n")
    print(f"Starting {name} with {users} requests and {threads} threads.", flush=True)
    with (folder / "console.log").open("w") as console:
        subprocess.run([
            "jmeter", "-n", "-t", str(ROOT / "perf/campusfood.jmx"), "-Jscenario=coupon", "-JlegacyCoupon=true", "-Jhost=127.0.0.1",
            "-JhttpImplementation=Java", f"-Jport={port}", f"-JactivityId={activity}", f"-Jthreads={threads}",
            f"-Jloops={loops}", "-Jramp=0", f"-Jcsv={accounts}", "-Jsampleresult.timestamp.start=true",
            "-Jsample_variables=businessCode,businessStatus,userId", "-l", str(folder / "http.jtl"),
            "-j", str(folder / "jmeter.log"),
        ], cwd=ROOT, check=True, timeout=60, stdout=console, stderr=subprocess.STDOUT)
    with (folder / "http.jtl").open() as samples:
        rows = list(csv.DictReader(samples))
    http = summarize(rows)
    expected_status = "SUCCEEDED" if mode == "direct" else "PENDING"
    if http["samples"] != users or http["errors"] or http["businessStatuses"] != {expected_status: users}:
        raise RuntimeError(f"{name} unexpected HTTP results {http}")
    start_by_user = {int(row["userId"]): int(row["timeStamp"]) for row in rows}
    if len(start_by_user) != users:
        raise RuntimeError(f"{name} expected {users} distinct request users, got {len(start_by_user)}")
    expected_db = {"stock": 0, "coupons": users, "buyers": users, "succeeded": users, "redisSynced": users}
    deadline = time.monotonic() + args.settle_timeout
    while True:
        after_commit = {int(user): int(epoch) for act, user, epoch in COMMIT.findall(log.read_text()) if int(act) == activity}
        if after_commit.keys() == start_by_user.keys():
            db = issued(compose, activity)
            if db == expected_db:
                break
        if time.monotonic() >= deadline:
            db = issued(compose, activity)
            raise RuntimeError(f"{name} committed {len(after_commit)} timings and persisted {db}")
        time.sleep(0.25)
    wait_delta = lock_waits(compose) - before_waits
    confirm_delta = delivery_count(args.mq_port, "confirmed") - before_confirms
    if confirm_delta != (users if mode == "mq" else 0):
        raise RuntimeError(f"{name} unexpected RabbitMQ confirmation count {confirm_delta}")
    stream_commit_delta = 0
    if args.stream_log:
        stream_commit_delta = delivery_count(args.stream_port, "committed") - before_stream_commits
        if stream_commit_delta != (users if mode == "stream" else 0):
            raise RuntimeError(f"{name} unexpected Redis Stream commit and ACK count {stream_commit_delta}")
    latencies = sorted(after_commit[user] - start for user, start in start_by_user.items())
    if latencies[0] < 0:
        raise RuntimeError(f"{name} commit timestamp preceded the HTTP request")
    http_finished = max(int(row["timeStamp"]) + int(row["elapsed"]) for row in rows)
    report = {
        "run": name,
        "mode": mode,
        "activityId": activity,
        "threads": threads,
        "loopLimitPerThread": loops,
        "http": http,
        "commitP95Ms": percentile(latencies, .95),
        "commitP99Ms": percentile(latencies, .99),
        "timeToLastCommitMs": max(after_commit.values()) - min(start_by_user.values()),
        "committedAtLastHttpResponse": sum(stamp <= http_finished for stamp in after_commit.values()),
        "arrivalSpanMs": max(start_by_user.values()) - min(start_by_user.values()),
        "dbLockWaits": wait_delta,
        "rabbitConfirms": confirm_delta,
        "streamCommitsAndAcks": stream_commit_delta,
        "db": db,
    }
    (folder / "summary.json").write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n")
    print(json.dumps(report, ensure_ascii=False), flush=True)
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--project", required=True)
    parser.add_argument("--env-file", type=Path, required=True)
    parser.add_argument("--output", type=lambda value: Path(value).resolve(), required=True)
    parser.add_argument("--direct-log", type=Path, required=True)
    parser.add_argument("--mq-log", type=Path, required=True)
    parser.add_argument("--stream-log", type=Path, help="Include the standalone Redis Stream consumer")
    parser.add_argument("--direct-port", type=int, default=18091)
    parser.add_argument("--mq-port", type=int, default=18092)
    parser.add_argument("--stream-port", type=int, default=18093)
    parser.add_argument("--users", type=int, default=96, help="Distinct users and request count per trial")
    parser.add_argument("--threads", type=int, help="Concurrent clients per trial, defaults to the user count")
    parser.add_argument("--rounds", type=int, default=2, help="Measured rounds per delivery mode")
    parser.add_argument("--settle-timeout", type=int, default=30, help="Seconds to wait for MySQL and Redis settlement")
    args = parser.parse_args()
    if args.users < 2:
        parser.error("--users must be at least 2")
    threads = args.users if args.threads is None else args.threads
    if not 1 <= threads <= args.users:
        parser.error("--threads must be between 1 and --users")
    if args.rounds < 1 or args.settle_timeout < 1:
        parser.error("--rounds and --settle-timeout must be positive")
    os.umask(0o077)
    compose = ["docker", "compose", "--env-file", str(args.env_file.resolve()), "-p", args.project]
    api = Api(f"http://127.0.0.1:{args.mq_port}")
    setup = args.output / "setup"
    warmup_users = min(96, args.users)
    print(f"Preparing {args.users} isolated test accounts.", flush=True)
    prepare(argparse.Namespace(scenario="coupon", base=api.base, accounts=args.users, stock=warmup_users,
                               merchant_id=None, product_id=None, parallel=6, output=setup),
            coupon_reference_time=redis_time(compose))
    fixture = json.loads((setup / "fixture.json").read_text())
    accounts = setup / fixture["csv"]
    token, _ = admin(api)
    run_trial(args, compose, accounts, "mq", "warmup-mq", fixture["activityId"], users=warmup_users, threads=warmup_users)
    warmup_direct = create_coupon(api, token, "warmup-direct", warmup_users, reference_time=redis_time(compose))
    run_trial(args, compose, accounts, "direct", "warmup-direct", warmup_direct, users=warmup_users, threads=warmup_users)
    modes = ("direct", "mq")
    if args.stream_log:
        warmup_stream = create_coupon(api, token, "warmup-stream", warmup_users, reference_time=redis_time(compose))
        run_trial(args, compose, accounts, "stream", "warmup-stream", warmup_stream, users=warmup_users, threads=warmup_users)
        modes = ("direct", "stream", "mq")
    results = []
    for round_number in range(1, args.rounds + 1):
        trial_order = modes if round_number % 2 else reversed(modes)
        for mode in trial_order:
            name = f"{mode}-{round_number}"
            activity = create_coupon(api, token, name, args.users, reference_time=redis_time(compose))
            results.append(run_trial(args, compose, accounts, mode, name, activity, users=args.users, threads=threads))
    (args.output / "comparison.json").write_text(json.dumps(results, ensure_ascii=False, indent=2) + "\n")


if __name__ == "__main__":
    main()
