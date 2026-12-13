#!/usr/bin/env python3
"""Rebuild the coupon benchmark tables from JMeter CSV, SQL and counter snapshots."""

import argparse
import csv
import json
import os
import statistics
from collections import defaultdict
from pathlib import Path

from compare_coupon_limits import cases
from summarize import percentile, summarize


SCENARIOS = {
    "normal": "正常",
    "hot": "抢券",
    "soldout": "已售罄",
    "threshold": "充足库存",
}
OUTCOMES = {
    ("409", "COUPON_SOLD_OUT"): "soldOut",
    ("429", "COUPON_RATE_LIMITED"): "userLimited",
    ("429", "COUPON_ACTIVITY_RATE_LIMITED"): "activityLimited",
}
LATENCY_GROUPS = ("issued", "soldOut", "userLimited", "activityLimited", "http5xx", "other")


def load(path):
    return json.loads(path.read_text(encoding="utf-8"))


def outcome(row):
    status = row["responseCode"]
    code = row["businessCode"]
    if status == "200" and code == "OK" and row["businessStatus"] == "AVAILABLE" and row["success"] == "true":
        return "issued"
    if status.isdigit() and 500 <= int(status) < 600:
        return "http5xx"
    return OUTCOMES.get((status, code), "other")


def http_stats(path):
    with path.open(encoding="utf-8", newline="") as file:
        rows = list(csv.DictReader(file))
    if not rows or any(r["label"] != "Coupon claim" for r in rows):
        raise ValueError(f"{path}: missing samples or unexpected scenario")
    summary = summarize(rows)
    starts = [int(row["timeStamp"]) for row in rows]
    groups = defaultdict(list)
    for row in rows:
        groups[outcome(row)].append(int(row["elapsed"]))
    result = {
        "startMs": min(starts),
        "startSpreadMs": max(starts) - min(starts),
        "samples": len(rows),
        "threadsSent": len({row["threadName"] for row in rows}),
        "durationMs": summary["elapsedMs"],
        "qps": summary["qps"],
        "meanMs": summary["meanMs"],
        "p50Ms": percentile(sorted(int(row["elapsed"]) for row in rows), .50),
        "p95Ms": summary["p95Ms"],
        "p99Ms": summary["p99Ms"],
        "http5xxPct": round(100 * len(groups["http5xx"]) / len(rows), 4),
    }
    for group in LATENCY_GROUPS:
        times = sorted(groups[group])
        result[group] = len(times)
        result[group + "MeanMs"] = round(statistics.mean(times), 2) if times else None
        for quantile in (50, 95, 99):
            result[f"{group}P{quantile}Ms"] = percentile(times, quantile / 100) if times else None
    users = {int(row["userId"]) for row in rows}
    owners = {int(row["userId"]) for row in rows if outcome(row) == "issued"}
    return result, users, owners


def pool_stats(pool, http, before, after):
    samples = [p for p in pool["samples"] if http["startMs"] <= p["timeMs"] <= http["startMs"] + http["durationMs"]]
    result = {
        "poolMax": pool["maximum"],
        "peakActive": pool["peakActive"],
        "peakPending": pool["peakPending"],
        "poolSamples": len(pool["samples"]),
        "failedProbes": pool["failedProbes"],
        "inWindowSamples": len(samples),
        "inWindowActive": max((s["active"] for s in samples), default=None),
        "inWindowPending": max((s["pending"] for s in samples), default=None),
        "poolTimeouts": int(after["timeout"]["COUNT"] - before["timeout"]["COUNT"]),
    }
    for key in ("acquire", "usage"):
        count = int(after[key]["COUNT"] - before[key]["COUNT"])
        seconds = after[key]["TOTAL_TIME"] - before[key]["TOTAL_TIME"]
        result[key + "Count"] = count
        result[key + "TotalMs"] = round(1000 * seconds, 3)
        result[key + "MeanMs"] = round(1000 * seconds / count, 3) if count else None
    result["meanActiveEstimate"] = round(result["usageTotalMs"] / http["durationMs"], 2)
    return result


def read_run(folder):
    run = load(folder / "run.json")
    http, users, owners = http_stats(folder / "samples.jtl")
    if http["samples"] != run["requests"] or http["threadsSent"] != run["threads"] or len(users) != run["accounts"]:
        raise ValueError(f"{folder}: JTL sample, thread or buyer count differs from the plan")
    if not (folder / "jmeter.log").stat().st_size:
        raise ValueError(f"{folder}: empty JMeter log")

    initial = load(folder / "db-before.json")
    final = load(folder / "db-after.json")
    for state in (initial, final):
        if state["stock"] < 0 or state["issued"] + state["stock"] != state["totalStock"]:
            raise ValueError(f"{folder}: inventory mismatch")
        if state["duplicates"] or state["issued"] != state["distinctUsers"]:
            raise ValueError(f"{folder}: duplicate coupon owners")
    issued = final["issued"] - initial["issued"]
    if (initial["stock"] != run["initialStock"] or initial["totalStock"] != run["totalStock"]
            or initial["totalStock"] != final["totalStock"]):
        raise ValueError(f"{folder}: inconsistent initial or total stock")
    if users.intersection(initial["userIds"]):
        raise ValueError(f"{folder}: a preparatory buyer took part in the measured load")
    if issued != http["issued"] or set(final["userIds"]) != owners.union(initial["userIds"]):
        raise ValueError(f"{folder}: SQL issuance differs from HTTP successes")

    before = load(folder / "before.json")
    after = load(folder / "after.json")
    counters = {k: v - before["mysql"][k] for k, v in after["mysql"].items()}
    counters["redisCommands"] = after["redis"]["total_commands_processed"] - before["redis"]["total_commands_processed"]
    if any(v < 0 for v in counters.values()):
        raise ValueError(f"{folder}: counter reset during run")
    return {
        **run,
        **http,
        "newCoupons": issued,
        "issuedPerSecond": round(1000 * issued / http["durationMs"], 2),
        "finalStock": final["stock"],
        "duplicates": final["duplicates"],
        "initialIssued": initial["issued"],
        "initialMarkerTtlMs": initial["markerTtlMs"],
        "finalMarkerTtlMs": final["markerTtlMs"],
        **counters,
        "insertStatements": counters["appInsert"] + counters["appInsertSelect"],
        "explicitTransactions": counters["appCommit"] + counters["appRollback"],
        **pool_stats(load(folder / "pool.json"), http, before["hikari"], after["hikari"]),
    }, users.union(initial["userIds"])


def variant(row):
    return (row["scenario"], row["threads"], row["arm"])


def read_matrix(root):
    rows = []
    accounts = set()
    activities = set()
    plan = list(cases(0, None))
    expected = {r["name"] for r in plan if r["round"]}
    observed = {p.parent.name for p in (root / "runs").glob("*/complete")}
    if observed != expected:
        raise ValueError(f"Incomplete or unexpected formal runs: {observed ^ expected}")
    for case in plan:
        folder = root / ("runs" if case["round"] else "warmup") / case["name"]
        row, users = read_run(folder)
        if any(row[k] != v for k, v in case.items() if k != "port"):
            raise ValueError(f"{folder}: unexpected experimental configuration")
        if users & accounts or row["activityId"] in activities:
            raise ValueError(f"{folder}: reused buyer or activity")
        accounts.update(users)
        activities.add(row["activityId"])
        if row["round"]:
            rows.append(row)
    return sorted(rows, key=lambda row: row["startMs"])


def display(value):
    if value is None:
        return "—"
    return f"{value:.2f}" if isinstance(value, float) else str(value)


def table(headers, rows):
    def line(cells):
        return "| " + " | ".join(map(display, cells)) + " |"
    return "\n".join([line(headers), line(["---"] * len(headers)), *(line(row) for row in rows)])


def medians(rows):
    groups = defaultdict(list)
    for row in rows:
        groups[variant(row)].append(row)
    def order(key):
        scenario, threads, arm = key
        rank = groups[key][0]["activityLimit"] if scenario == "threshold" else arm
        return list(SCENARIOS).index(scenario), threads, rank

    result = []
    for key in sorted(groups, key=order):
        first = groups[key][0]
        med = {}
        for field in first:
            values = [r[field] for r in groups[key] if isinstance(r[field], (float, int))]
            med[field] = statistics.median(values) if values else None
        med["label"] = f"{SCENARIOS[key[0]]} {key[1]} {key[2]}"
        result.append(med)
    return result


def report(rows, csv_link):
    summaries = medians(rows)
    digest_keys = ("couponSelects", "driverSessionSelects", "authSelects")
    digest_gap = max(abs(r["appSelect"] - sum(r[key] for key in digest_keys)) for r in rows)
    updates_agree = sum(r["appUpdate"] == r["Com_update"] == r["couponUpdates"] for r in rows)

    def total(field):
        return sum(r[field] for r in rows)

    def comparison(title, columns):
        labels, fields = zip(*columns)
        data = ([r["label"], *(r[key] for key in fields)] for r in summaries)
        return f"## {title}\n\n" + table(["场景 线程 组", *labels], data)

    return "\n\n".join([
        "# 优惠券领取实测明细",
        f"共 {len(rows)} 场正式测试，{total('samples'):,} 个独立账号各请求一次。"
        f"SQL 核验新增 {total('newCoupons'):,} 张券，售罄 {total('soldOut'):,} 次，"
        f"用户级限流 {total('userLimited'):,} 次，活动级限流 {total('activityLimited'):,} 次。"
        f"HTTP 5xx 共 {total('http5xx')} 次，其他异常 {total('other')} 次。"
        f"每场实发数均等于返回可用券的请求数，剩余库存非负，已发量加库存等于总量，重复发券 {total('duplicates')} 张。",
        f"[逐场完整指标 CSV]({csv_link}) 包含每轮原值和分组均值、P50、P95、P99。"
        "环境、执行方法和选型依据见[性能报告](11-performance-report.md)。",
        "A 仅用户限流，B 加活动限流，C 仅在用户限流上加售罄标记，D 两项都开。"
        "E、F 与 D 只差活动阈值。活动列为每秒上限，0 表示关闭。所有账号和活动在正式场次之间均无复用。",
        "正常场景有 24 张券，爬坡设为 1 秒。已售罄场景先领完唯一一张，再用其他用户持续请求，爬坡设为 8 秒。"
        "抢券场景有 50 张券，充足库存场景有 550 张，均通过 JMeter 同步定时器集中发起。"
        "预热、注册及预售罄操作均不计入正式样本。",
        "以下对照表先逐轮计算再取各列中位数。延迟单位为毫秒，分位数按升序取第 ⌈样本数 × 分位⌉ 项。"
        "缺少对应样本时记为 —，不计入该项中位数。QPS 和每秒发券量的分母均为该轮首个请求发出到最后一个响应结束的时间。"
        "短时突发的 QPS 不能外推为持续容量。429 增多会改变整体延迟分布，评价领券体验应单看成功请求和发券数。",
        comparison("流量与实际发券", [
            ("活动", "activityLimit"), ("请求", "samples"), ("QPS", "qps"), ("发券", "newCoupons"),
            ("发券/s", "issuedPerSecond"), ("409", "soldOut"), ("用户429", "userLimited"),
            ("活动429", "activityLimited"), ("5xx %", "http5xxPct"), ("余量", "finalStock"),
        ]),
        comparison("全部请求延迟与各业务结果 P95", [
            ("均值", "meanMs"), ("P50", "p50Ms"), ("P95", "p95Ms"), ("P99", "p99Ms"),
            ("领券成功", "issuedP95Ms"), ("售罄", "soldOutP95Ms"),
            ("用户限流", "userLimitedP95Ms"), ("活动限流", "activityLimitedP95Ms"),
        ]),
        comparison("数据库与 Redis 增量", [
            ("总 SELECT", "appSelect"), ("领券 SELECT", "couponSelects"),
            ("INSERT", "insertStatements"), ("UPDATE", "appUpdate"),
            ("扣库存尝试", "couponUpdates"), ("显式结束", "explicitTransactions"),
            ("事务", "transactions"), ("行锁等待", "Innodb_row_lock_waits"),
            ("等待总 ms", "Innodb_row_lock_time"), ("Redis 命令", "redisCommands"),
        ]),
        "总 SELECT、INSERT（含 INSERT SELECT）、UPDATE 取应用账号的 Performance Schema 前后差值，排除监控账号。"
        "总 SELECT 含鉴权和 JDBC 驱动查询会话隔离级别、只读状态等开销。每次请求在限流前都要查学生账号，429 也会产生查询。",
        "领券 SELECT 和扣库存尝试按应用库 coupon_activity 相关 SQL 指纹计数，后者含未命中库存条件的 UPDATE。"
        f"逐场核对，{updates_agree}/{len(rows)} 场的应用 UPDATE、实例 UPDATE 与扣库存尝试三者一致。"
        f"领券、驱动与鉴权三类 SELECT 指纹之和与账号汇总的最大绝对偏差为 {digest_gap} 条，"
        "统计数据库负载以账号汇总为准。",
        "显式结束为 COMMIT 和 ROLLBACK 命令之和，事务列为 Performance Schema 应用账号事务数，含自动提交。"
        "行锁等待取 MySQL 实例增量，Redis 命令取 total_commands_processed 增量。全局计数可能包含采样和后台任务。",
        comparison("HikariCP 连接池", [
            ("上限", "poolMax"), ("平均占用估计", "meanActiveEstimate"), ("窗口内采样", "inWindowSamples"),
            ("活跃观测峰值", "inWindowActive"), ("排队观测峰值", "inWindowPending"),
            ("获取均值 ms", "acquireMeanMs"), ("占用均值 ms", "usageMeanMs"), ("超时", "poolTimeouts"),
        ]),
        "平均占用连接数按 Hikari 累计占用时间增量除以 JTL 窗口时长估算。获取和占用均值按相应事件次数计算。"
        "活跃和排队峰值取 JTL 窗口内的 Actuator 采样点。HikariCP 6.3.3 的 PoolStats 每秒至多刷新一次，"
        "短时峰值可能遗漏，观测值为 0 仍可能发生排队。CSV 同时保留整段采集期间的峰值。",
        "## 逐场原始值（执行顺序）",
        "发起跨度为首尾请求发起时间差，场长为首发到最后一条响应结束，单位为毫秒。"
        "请求要经过服务端排队与鉴权才到 Redis，即使客户端同时发起，服务端也可能在多个滑动窗口内放行。"
        "单场发券数可能高于一秒限额，不能用场次总量验证任意一秒内的放行数。",
        table(["轮", "场景 线程 组", "请求", "发起跨度", "场长", "发券", "409", "活动429", "成功 P95", "409 P95", "活动429 P95", "余量"],
              ([r["round"], f"{SCENARIOS[r['scenario']]} {r['threads']} {r['arm']}", r["samples"], r["startSpreadMs"], r["durationMs"],
                r["newCoupons"], r["soldOut"], r["activityLimited"], r["issuedP95Ms"], r["soldOutP95Ms"],
                r["activityLimitedP95Ms"], r["finalStock"]] for r in rows)),
    ]) + "\n"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path, help="Benchmark directory containing runs/")
    parser.add_argument("--csv", type=Path)
    parser.add_argument("--report", type=Path)
    args = parser.parse_args()
    csv_file = args.csv or args.output / "summary.csv"
    target = args.report or args.output / "summary.md"
    rows = read_matrix(args.output)
    markdown = report(rows, os.path.relpath(csv_file, target.parent))
    with csv_file.open("w", encoding="utf-8", newline="") as output:
        writer = csv.DictWriter(output, fieldnames=list(rows[0]), lineterminator="\n")
        writer.writeheader()
        writer.writerows(rows)
    target.write_text(markdown, encoding="utf-8")
    print(f"{len(rows)} checked runs → {target}, {csv_file}")


if __name__ == "__main__":
    main()
