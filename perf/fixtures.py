#!/usr/bin/env python3
"""Provision and verify one isolated CampusFood API benchmark."""

import argparse
import csv
import datetime as dt
import json
import os
import urllib.error
import urllib.request
import uuid
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path


class Api:
    def __init__(self, base):
        self.base = base.rstrip("/")

    def request(self, method, path, body=None, token=None):
        headers = {"Accept": "application/json"}
        if token:
            headers["Authorization"] = f"Bearer {token}"
        payload = None
        if body is not None:
            headers["Content-Type"] = "application/json"
            payload = json.dumps(body).encode()
        request = urllib.request.Request(self.base + "/api" + path, payload, headers, method=method)
        try:
            with urllib.request.urlopen(request, timeout=15) as response:
                result = json.load(response)
        except urllib.error.HTTPError as error:
            try:
                result = json.load(error)
                detail = f"{result.get('code', '')} {result.get('message', '')}".strip()
            except (ValueError, AttributeError):
                detail = error.reason
            raise RuntimeError(f"{method} {path} returned HTTP {error.code}: {detail}") from None
        if result.get("code") != "OK":
            raise RuntimeError(f"{method} {path}: {result.get('code')} {result.get('message', '')}")
        return result["data"]


def admin(api):
    username = os.getenv("PERF_ADMIN_USERNAME")
    password = os.getenv("PERF_ADMIN_PASSWORD")
    if not username or not password:
        raise RuntimeError("Set PERF_ADMIN_USERNAME and PERF_ADMIN_PASSWORD for the benchmark merchant.")
    session = api.request("POST", "/auth/login", {"username": username, "password": password, "portal": "ADMIN"})
    return session["accessToken"], session["user"]["merchantId"]


def create_coupon(api, token, label, stock, *, reference_time=None):
    now = dt.datetime.now(dt.timezone.utc)
    reference_time = reference_time or now
    activity = api.request("POST", "/admin/coupons/activities", {
        "title": f"压测券 {label}",
        "totalStock": stock,
        "amount": 2,
        "threshold": 8,
        "startAt": (min(now, reference_time) - dt.timedelta(minutes=1)).isoformat(),
        "endAt": (max(now, reference_time) + dt.timedelta(hours=1)).isoformat(),
        "validUntil": (max(now, reference_time) + dt.timedelta(hours=2)).isoformat(),
    }, token)
    return activity["id"]


def create_product(api, token, label, stock):
    category = api.request("POST", "/admin/categories", {"name": f"压测 {label}", "sort": 999}, token)
    product = api.request("POST", "/admin/products", {
        "type": "DISH",
        "name": f"压测饭 {label}",
        "categoryId": category["id"],
        "description": "CampusFood 订单库存压测专用",
        "imageUrl": "",
        "price": 12,
        "stock": stock,
        "available": True,
        "items": [],
    }, token)
    return product["id"]


def register(api, batch, index):
    return api.request("POST", "/auth/register", {
        "username": f"perf_{batch}_{index}",
        "password": uuid.uuid4().hex,
        "displayName": f"压测用户 {index}",
    })


def prepare_accounts(args):
    """Prepare one single-use student per sample before the coupon matrix runs."""
    api = Api(args.base)
    args.output.mkdir(parents=True, exist_ok=True, mode=0o700)
    path = args.output / "accounts.csv"
    batch = uuid.uuid4().hex[:12]
    with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600),
                   "w", encoding="utf-8", newline="") as file:
        writer = csv.writer(file)
        writer.writerow(("token", "requestKey", "userId"))
        with ThreadPoolExecutor(max_workers=args.parallel) as executor:
            for start in range(0, args.accounts, 500):
                stop = min(start + 500, args.accounts)
                for session in executor.map(lambda i: register(api, batch, i), range(start, stop)):
                    writer.writerow((session["accessToken"], str(uuid.uuid4()), session["user"]["id"]))
                file.flush()
                print(f"Registered {stop}/{args.accounts} students", flush=True)


def prepare(args, *, coupon_reference_time=None):
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=True)
    fixture_path = output / "fixture.json"
    csv_path = output / "accounts.csv"
    if fixture_path.exists() or csv_path.exists():
        raise RuntimeError("Choose an empty output directory for each benchmark.")
    api = Api(args.base)
    batch = uuid.uuid4().hex[:12]
    merchant_id = args.merchant_id
    product_id = args.product_id
    activity_id = None
    stock = None

    if args.scenario == "products":
        if merchant_id is None:
            merchants = api.request("GET", "/catalog/merchants")
            merchant_id = merchants[0]["id"]
        if product_id is None:
            products = api.request("GET", f"/catalog/{merchant_id}/products?type=DISH")
            product_id = products[0]["id"]
        api.request("GET", f"/catalog/{merchant_id}/products/DISH/{product_id}")
    else:
        token, current_merchant = admin(api)
        if merchant_id is not None and merchant_id != current_merchant:
            raise RuntimeError("The selected merchant must match the benchmark employee account.")
        merchant_id = current_merchant
        stock = args.stock if args.stock is not None else max(1, args.accounts // 2)
        if args.scenario == "coupon":
            activity_id = create_coupon(api, token, batch, stock, reference_time=coupon_reference_time)
        else:
            product_id = create_product(api, token, batch, stock)

    def buyer(index):
        session = register(api, batch, index)
        token = session["accessToken"]
        if args.scenario == "order":
            api.request("PUT", "/cart/items", {
                "merchantId": merchant_id,
                "type": "DISH",
                "productId": product_id,
                "quantity": 1,
            }, token)
        return token, str(uuid.uuid4()), session["user"]["id"]

    if args.scenario == "products":
        rows = [("", "", index) for index in range(args.accounts)]
    else:
        with ThreadPoolExecutor(max_workers=args.parallel) as executor:
            rows = list(executor.map(buyer, range(args.accounts)))
    descriptor = os.open(csv_path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(descriptor, "w", encoding="utf-8", newline="") as file:
        writer = csv.writer(file)
        writer.writerow(("token", "requestKey", "userId"))
        writer.writerows(rows)
    fixture = {
        "scenario": args.scenario,
        "base": api.base,
        "merchantId": merchant_id,
        "productId": product_id,
        "activityId": activity_id,
        "initialStock": stock,
        "accounts": args.accounts,
        "csv": csv_path.name,
    }
    fixture_path.write_text(json.dumps(fixture, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(fixture, ensure_ascii=False))


def verify(args):
    fixture = json.loads(args.fixture.read_text(encoding="utf-8"))
    api = Api(fixture["base"])
    scenario = fixture["scenario"]
    merchant_id = fixture["merchantId"]
    product_id = fixture["productId"]
    if scenario == "products":
        product = api.request("GET", f"/catalog/{merchant_id}/products/DISH/{product_id}")
        print(json.dumps({"scenario": scenario, "productId": product["id"], "stock": product["stock"]}))
        return

    initial = fixture["initialStock"]
    expected = min(initial, fixture["accounts"])
    expected_stock = initial - expected
    csv_path = args.fixture.parent / fixture["csv"]
    with csv_path.open(encoding="utf-8", newline="") as file:
        accounts = list(csv.DictReader(file))

    if scenario == "coupon":
        activity_id = fixture["activityId"]

        def remaining_stock():
            activities = api.request("GET", f"/coupons/activities?merchantId={merchant_id}")
            return next(activity["stock"] for activity in activities if activity["id"] == activity_id)

        def buyer_count(account):
            rows = api.request("GET", f"/coupons/mine?merchantId={merchant_id}", token=account["token"])
            return sum(coupon["activityId"] == activity_id for coupon in rows)

        stock = remaining_stock()
    else:
        def buyer_count(account):
            rows = api.request("GET", "/orders", token=account["token"])
            return sum(order["merchantId"] == merchant_id and order["status"] == "PENDING_PAYMENT" for order in rows)

        stock = api.request("GET", f"/catalog/{merchant_id}/products/DISH/{product_id}")["stock"]

    if len(accounts) != fixture["accounts"]:
        raise RuntimeError("The CSV buyer count does not match this fixture.")
    with ThreadPoolExecutor(max_workers=args.parallel) as executor:
        counts = list(executor.map(buyer_count, accounts))
    persisted = sum(counts)
    duplicates = sum(count > 1 for count in counts)
    consistent = persisted == expected and stock == expected_stock and duplicates == 0
    print(json.dumps({"scenario": scenario, "buyers": len(accounts), "expected": expected,
                      "persisted": persisted, "remainingStock": stock, "expectedStock": expected_stock,
                      "duplicateBuyers": duplicates, "consistent": consistent}, ensure_ascii=False))
    if not consistent:
        raise SystemExit(1)


def positive(value):
    number = int(value)
    if number < 1:
        raise argparse.ArgumentTypeError("expected a positive integer")
    return number


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(required=True)
    pool = commands.add_parser("accounts", help="Prepare isolated students for the coupon experiment")
    pool.add_argument("--base", required=True)
    pool.add_argument("--accounts", type=positive, required=True)
    pool.add_argument("--parallel", type=positive, default=8)
    pool.add_argument("--output", type=Path, required=True)
    pool.set_defaults(action=prepare_accounts)
    start = commands.add_parser("prepare")
    start.add_argument("--scenario", required=True, choices=("products", "coupon", "order"))
    start.add_argument("--base", default="http://127.0.0.1:8080")
    start.add_argument("--accounts", type=positive, required=True, help="JMeter threads times loops")
    start.add_argument("--stock", type=positive)
    start.add_argument("--merchant-id", type=positive)
    start.add_argument("--product-id", type=positive)
    start.add_argument("--parallel", type=positive, default=6)
    start.add_argument("--output", type=Path, required=True)
    start.set_defaults(action=prepare)
    check = commands.add_parser("verify")
    check.add_argument("--fixture", type=Path, required=True)
    check.add_argument("--parallel", type=positive, default=8)
    check.set_defaults(action=verify)
    args = parser.parse_args()
    try:
        args.action(args)
    except (RuntimeError, urllib.error.URLError, IndexError, StopIteration) as error:
        parser.exit(1, f"{error or 'No matching benchmark merchant, activity or product.'}\n")


if __name__ == "__main__":
    main()
