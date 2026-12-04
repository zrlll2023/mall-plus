import asyncio
import json
import math
import os
import time
from collections import Counter
from datetime import datetime, timedelta
from pathlib import Path
from typing import Any, Dict, List, Optional

import aiohttp
import pymysql
import redis.asyncio as aioredis
from aiohttp import web

BASE_DIR = Path(__file__).resolve().parent
STATIC_DIR = BASE_DIR / "static"

CONFIG = {
    "port": int(os.getenv("LOADTEST_PORT", "8090")),
    "target_base_url": os.getenv("TARGET_BASE_URL", "http://app:8080").rstrip("/"),
    "mysql_host": os.getenv("MYSQL_HOST", "127.0.0.1"),
    "mysql_port": int(os.getenv("MYSQL_PORT", "3306")),
    "mysql_user": os.getenv("MYSQL_USER", "root"),
    "mysql_password": os.getenv("MYSQL_PASSWORD", "root"),
    "mysql_database": os.getenv("MYSQL_DATABASE", "rl_mall"),
    "redis_host": os.getenv("REDIS_HOST", "127.0.0.1"),
    "redis_port": int(os.getenv("REDIS_PORT", "6379")),
    "redis_password": os.getenv("REDIS_PASSWORD", ""),
    "redis_database": int(os.getenv("REDIS_DATABASE", "0")),
}


class LoadTestState:
    def __init__(self) -> None:
        self.running: bool = False
        self.stop_event: asyncio.Event = asyncio.Event()
        self.task: Optional[asyncio.Task] = None
        self.tokens: List[str] = []
        self.prepared_voucher_id: int = 100
        self.prepared_stock: int = 200
        self.prepared_user_count: int = 0
        self.prepared_at: Optional[str] = None
        self.current_run: Optional[Dict[str, Any]] = None
        self.history: List[Dict[str, Any]] = []


state = LoadTestState()


def get_mysql_conn() -> pymysql.Connection:
    return pymysql.connect(
        host=CONFIG["mysql_host"],
        port=CONFIG["mysql_port"],
        user=CONFIG["mysql_user"],
        password=CONFIG["mysql_password"],
        database=CONFIG["mysql_database"],
        charset="utf8mb4",
        connect_timeout=5,
        read_timeout=10,
        write_timeout=10,
        autocommit=True,
        cursorclass=pymysql.cursors.DictCursor,
    )


def create_redis_client() -> aioredis.Redis:
    password = CONFIG["redis_password"] or None
    return aioredis.Redis(
        host=CONFIG["redis_host"],
        port=CONFIG["redis_port"],
        password=password,
        db=CONFIG["redis_database"],
        decode_responses=True,
        socket_connect_timeout=5,
        socket_timeout=10,
    )


def percentile(sorted_vals: List[float], p: float) -> float:
    if not sorted_vals:
        return 0.0
    k = (len(sorted_vals) - 1) * (p / 100.0)
    f = math.floor(k)
    c = math.ceil(k)
    if f == c:
        return round(sorted_vals[int(k)], 2)
    d0 = sorted_vals[f] * (c - k)
    d1 = sorted_vals[c] * (k - f)
    return round(d0 + d1, 2)


def _sync_prepare_mysql(voucher_id: int, stock: int) -> None:
    now = datetime.now()
    begin_time = (now - timedelta(hours=1)).strftime("%Y-%m-%d %H:%M:%S")
    end_time = (now + timedelta(hours=24)).strftime("%Y-%m-%d %H:%M:%S")

    conn = get_mysql_conn()
    try:
        with conn.cursor() as cur:
            cur.execute(
                """
                INSERT INTO tb_voucher
                    (id, shop_id, title, sub_title, rules, pay_value, actual_value, type, status)
                VALUES
                    (%s, 1, %s, '压测专用秒杀券', '全场通用\\n仅用于高并发压测验证', 100, 10000, 1, 1)
                ON DUPLICATE KEY UPDATE
                    title = VALUES(title),
                    type = 1,
                    status = 1
                """,
                (voucher_id, f"压测秒杀券 #{voucher_id}"),
            )
            cur.execute(
                """
                INSERT INTO tb_seckill_voucher
                    (voucher_id, stock, begin_time, end_time)
                VALUES
                    (%s, %s, %s, %s)
                ON DUPLICATE KEY UPDATE
                    stock = VALUES(stock),
                    begin_time = VALUES(begin_time),
                    end_time = VALUES(end_time)
                """,
                (voucher_id, stock, begin_time, end_time),
            )
            cur.execute("DELETE FROM tb_voucher_order WHERE voucher_id = %s", (voucher_id,))
    finally:
        conn.close()


async def _prepare_tokens_redis(user_count: int) -> List[str]:
    r = create_redis_client()
    tokens: List[str] = []
    batch_size = 500
    try:
        for start in range(1, user_count + 1, batch_size):
            end = min(start + batch_size, user_count + 1)
            async with r.pipeline(transaction=False) as pipe:
                for idx in range(start, end):
                    token = f"lt_token_{idx}"
                    tokens.append(token)
                    key = f"login:token:{token}"
                    pipe.hset(
                        key,
                        mapping={
                            "id": str(1000000 + idx),
                            "nickName": f"loadtest_{idx}",
                            "icon": "",
                        },
                    )
                    pipe.expire(key, 7200)
                await pipe.execute()
    finally:
        await r.aclose()
    return tokens


async def prepare_environment(voucher_id: int, stock: int, user_count: int) -> Dict[str, Any]:
    await asyncio.to_thread(_sync_prepare_mysql, voucher_id, stock)

    r = create_redis_client()
    try:
        async with r.pipeline(transaction=False) as pipe:
            pipe.set(f"seckill:stock:{voucher_id}", str(stock))
            pipe.delete(f"seckill:order:{voucher_id}")
            pipe.delete(f"cache:voucher:id:{voucher_id}")
            await pipe.execute()
    finally:
        await r.aclose()

    tokens = await _prepare_tokens_redis(user_count)

    state.tokens = tokens
    state.prepared_voucher_id = voucher_id
    state.prepared_stock = stock
    state.prepared_user_count = len(tokens)
    state.prepared_at = datetime.now().strftime("%H:%M:%S")

    return {
        "voucherId": voucher_id,
        "stock": stock,
        "userCount": len(tokens),
        "preparedAt": state.prepared_at,
    }


def _sync_audit_mysql(voucher_id: int) -> Dict[str, Any]:
    conn = get_mysql_conn()
    try:
        with conn.cursor() as cur:
            cur.execute(
                "SELECT stock FROM tb_seckill_voucher WHERE voucher_id = %s",
                (voucher_id,),
            )
            row = cur.fetchone()
            mysql_stock = int(row["stock"]) if row else None

            cur.execute(
                """
                SELECT
                    COUNT(*) AS total_orders,
                    COUNT(DISTINCT user_id) AS unique_users
                FROM tb_voucher_order
                WHERE voucher_id = %s
                """,
                (voucher_id,),
            )
            order_row = cur.fetchone() or {}
            total_orders = int(order_row.get("total_orders", 0) or 0)
            unique_users = int(order_row.get("unique_users", 0) or 0)

            cur.execute(
                """
                SELECT COUNT(*) AS dup_users
                FROM (
                    SELECT user_id
                    FROM tb_voucher_order
                    WHERE voucher_id = %s
                    GROUP BY user_id
                    HAVING COUNT(*) > 1
                ) t
                """,
                (voucher_id,),
            )
            dup_row = cur.fetchone() or {}
            dup_users = int(dup_row.get("dup_users", 0) or 0)

            return {
                "mysqlStock": mysql_stock,
                "mysqlOrders": total_orders,
                "mysqlUniqueUsers": unique_users,
                "duplicateUsers": dup_users,
            }
    finally:
        conn.close()


async def run_consistency_audit(voucher_id: int, initial_stock: int) -> Dict[str, Any]:
    mysql_data = await asyncio.to_thread(_sync_audit_mysql, voucher_id)

    r = create_redis_client()
    try:
        redis_stock_raw = await r.get(f"seckill:stock:{voucher_id}")
        redis_order_count = await r.scard(f"seckill:order:{voucher_id}")
    finally:
        await r.aclose()

    redis_stock = int(redis_stock_raw) if redis_stock_raw is not None else None
    mysql_stock = mysql_data["mysqlStock"]
    mysql_orders = mysql_data["mysqlOrders"]
    unique_users = mysql_data["mysqlUniqueUsers"]
    dup_users = mysql_data["duplicateUsers"]

    no_negative_stock = (
        (redis_stock is not None and redis_stock >= 0)
        and (mysql_stock is not None and mysql_stock >= 0)
    )
    no_oversell = (
        mysql_stock is not None
        and (initial_stock - mysql_stock == mysql_orders)
        and (mysql_orders <= initial_stock)
    )
    one_per_user = (mysql_orders == unique_users) and (dup_users == 0)
    redis_mysql_synced = (
        redis_stock is not None
        and mysql_stock is not None
        and redis_stock == mysql_stock
        and redis_order_count == mysql_orders
    )

    if no_negative_stock and no_oversell and one_per_user and redis_mysql_synced:
        verdict = "PASS"
        verdict_msg = "全部核对通过：无超卖、无负库存、严格一人一单、Redis 与 MySQL 最终一致"
    elif no_negative_stock and one_per_user and not redis_mysql_synced:
        verdict = "SYNCING"
        verdict_msg = "Redis 已完成预扣，MySQL 异步消费可能仍在落库中，可稍候点击「重新核对」"
    else:
        verdict = "FAIL"
        verdict_msg = "检测到数据不一致或异常，请核查上方明细指标"

    return {
        "voucherId": voucher_id,
        "initialStock": initial_stock,
        "redisStock": redis_stock,
        "redisOrderSetSize": int(redis_order_count),
        "mysqlStock": mysql_stock,
        "mysqlOrders": mysql_orders,
        "mysqlUniqueUsers": unique_users,
        "duplicateUsers": dup_users,
        "checks": {
            "noNegativeStock": no_negative_stock,
            "noOversell": no_oversell,
            "onePerUser": one_per_user,
            "redisMysqlSynced": redis_mysql_synced,
        },
        "verdict": verdict,
        "verdictMsg": verdict_msg,
        "checkedAt": datetime.now().strftime("%H:%M:%S"),
    }


async def check_health(target_base_url: str) -> Dict[str, Any]:
    result: Dict[str, Any] = {
        "targetBaseUrl": target_base_url,
        "mysql": {"ok": False, "latencyMs": None, "detail": ""},
        "redis": {"ok": False, "latencyMs": None, "detail": ""},
        "app": {"ok": False, "latencyMs": None, "detail": ""},
    }

    # Check MySQL
    t0 = time.perf_counter()
    try:
        def _ping_mysql() -> str:
            c = get_mysql_conn()
            try:
                with c.cursor() as cur:
                    cur.execute("SELECT VERSION() AS v")
                    row = cur.fetchone()
                    return row["v"] if row else "OK"
            finally:
                c.close()

        ver = await asyncio.to_thread(_ping_mysql)
        result["mysql"] = {
            "ok": True,
            "latencyMs": round((time.perf_counter() - t0) * 1000, 1),
            "detail": f"MySQL {ver}",
        }
    except Exception as exc:
        result["mysql"]["detail"] = str(exc)

    # Check Redis
    t0 = time.perf_counter()
    try:
        r = create_redis_client()
        try:
            pong = await r.ping()
            result["redis"] = {
                "ok": bool(pong),
                "latencyMs": round((time.perf_counter() - t0) * 1000, 1),
                "detail": "PONG",
            }
        finally:
            await r.aclose()
    except Exception as exc:
        result["redis"]["detail"] = str(exc)

    # Check Spring Boot App
    t0 = time.perf_counter()
    try:
        timeout = aiohttp.ClientTimeout(total=3)
        async with aiohttp.ClientSession(timeout=timeout) as session:
            async with session.get(f"{target_base_url}/v3/api-docs") as resp:
                ok = resp.status < 500
                result["app"] = {
                    "ok": ok,
                    "latencyMs": round((time.perf_counter() - t0) * 1000, 1),
                    "detail": f"HTTP {resp.status}",
                }
    except Exception as exc:
        result["app"]["detail"] = str(exc)

    return result


async def execute_load_test(params: Dict[str, Any]) -> None:
    scenario = params["scenario"]
    target_base_url = params["targetBaseUrl"].rstrip("/")
    voucher_id = int(params["voucherId"])
    shop_id = int(params.get("shopId", 1))
    concurrency = max(1, min(int(params["concurrency"]), 2000))
    total_requests = max(1, min(int(params["totalRequests"]), 50000))
    dup_user_pool = max(1, min(int(params.get("dupUserPool", 20)), 500))
    label = str(params.get("label", "")).strip() or datetime.now().strftime("Run %H:%M:%S")
    initial_stock = int(params.get("initialStock", state.prepared_stock))

    # Ensure sufficient tokens exist
    needed_tokens = total_requests if scenario == "seckill_unique" else max(dup_user_pool, 50)
    if len(state.tokens) < needed_tokens:
        state.tokens = await _prepare_tokens_redis(needed_tokens)
        state.prepared_user_count = len(state.tokens)

    run_record: Dict[str, Any] = {
        "id": int(time.time() * 1000),
        "label": label,
        "scenario": scenario,
        "targetBaseUrl": target_base_url,
        "voucherId": voucher_id,
        "shopId": shop_id,
        "initialStock": initial_stock,
        "concurrency": concurrency,
        "totalRequests": total_requests,
        "startedAt": datetime.now().strftime("%Y-%m-%d %H:%M:%S"),
        "finishedAt": None,
        "status": "running",
        "completed": 0,
        "bizSuccess": 0,
        "bizSoldOut": 0,
        "bizDuplicate": 0,
        "bizOtherFail": 0,
        "httpError": 0,
        "qps": 0.0,
        "elapsedSec": 0.0,
        "avgMs": 0.0,
        "minMs": 0.0,
        "maxMs": 0.0,
        "p50Ms": 0.0,
        "p95Ms": 0.0,
        "p99Ms": 0.0,
        "timeline": [],
        "errorSamples": [],
        "audit": None,
    }
    state.current_run = run_record
    state.running = True
    state.stop_event.clear()

    latencies: List[float] = []
    error_counter: Counter = Counter()
    start_ts = time.perf_counter()
    last_snap_ts = start_ts
    last_snap_completed = 0

    if scenario == "shop_read":
        method = "GET"
        url = f"{target_base_url}/shop/{shop_id}"
    else:
        method = "POST"
        url = f"{target_base_url}/voucher-order/seckill/{voucher_id}"

    connector = aiohttp.TCPConnector(limit=concurrency + 64, ttl_dns_cache=300, force_close=False)
    timeout = aiohttp.ClientTimeout(total=15)
    sem = asyncio.Semaphore(concurrency)

    def refresh_metrics(now_ts: float, force_snapshot: bool = False) -> None:
        nonlocal last_snap_ts, last_snap_completed
        elapsed = max(now_ts - start_ts, 0.001)
        run_record["elapsedSec"] = round(elapsed, 2)
        run_record["qps"] = round(run_record["completed"] / elapsed, 1)

        dt = now_ts - last_snap_ts
        if force_snapshot or dt >= 0.35:
            delta_req = run_record["completed"] - last_snap_completed
            inst_qps = round(delta_req / max(dt, 0.001), 1)
            recent = latencies[-200:] if latencies else []
            recent_avg = round(sum(recent) / len(recent), 2) if recent else 0.0
            run_record["timeline"].append(
                {
                    "t": round(elapsed, 2),
                    "qps": inst_qps,
                    "avgMs": recent_avg,
                    "completed": run_record["completed"],
                }
            )
            if len(run_record["timeline"]) > 120:
                run_record["timeline"] = run_record["timeline"][-120:]
            last_snap_ts = now_ts
            last_snap_completed = run_record["completed"]

    async def one_request(session: aiohttp.ClientSession, req_idx: int) -> None:
        if state.stop_event.is_set():
            return
        if scenario == "seckill_unique":
            token = state.tokens[req_idx % len(state.tokens)]
        elif scenario == "seckill_duplicate":
            token = state.tokens[req_idx % dup_user_pool]
        else:
            token = state.tokens[req_idx % min(len(state.tokens), 100)]

        headers = {"authorization": token}
        async with sem:
            if state.stop_event.is_set():
                return
            req_start = time.perf_counter()
            try:
                async with session.request(method, url, headers=headers) as resp:
                    text = await resp.text()
                    cost_ms = (time.perf_counter() - req_start) * 1000.0
                    latencies.append(cost_ms)
                    run_record["completed"] += 1

                    if resp.status != 200:
                        run_record["httpError"] += 1
                        error_counter[f"HTTP {resp.status}: {text[:80]}"] += 1
                    else:
                        try:
                            body = json.loads(text)
                            if body.get("success") is True:
                                run_record["bizSuccess"] += 1
                            else:
                                msg = str(body.get("errorMsg") or "业务失败")
                                if "库存" in msg:
                                    run_record["bizSoldOut"] += 1
                                elif "重复" in msg or "一次" in msg:
                                    run_record["bizDuplicate"] += 1
                                else:
                                    run_record["bizOtherFail"] += 1
                                    error_counter[f"BIZ: {msg[:80]}"] += 1
                        except Exception:
                            run_record["httpError"] += 1
                            error_counter[f"Invalid JSON: {text[:80]}"] += 1
            except Exception as exc:
                cost_ms = (time.perf_counter() - req_start) * 1000.0
                latencies.append(cost_ms)
                run_record["completed"] += 1
                run_record["httpError"] += 1
                error_counter[f"{type(exc).__name__}: {str(exc)[:80]}"] += 1

            refresh_metrics(time.perf_counter(), force_snapshot=False)

    try:
        async with aiohttp.ClientSession(connector=connector, timeout=timeout) as session:
            # Dispatch in chunks to avoid creating 50k coroutines at once if totalRequests is large
            chunk_size = max(concurrency * 4, 500)
            for offset in range(0, total_requests, chunk_size):
                if state.stop_event.is_set():
                    break
                end = min(offset + chunk_size, total_requests)
                tasks = [asyncio.create_task(one_request(session, i)) for i in range(offset, end)]
                await asyncio.gather(*tasks)

        end_ts = time.perf_counter()
        refresh_metrics(end_ts, force_snapshot=True)

        if latencies:
            sorted_lat = sorted(latencies)
            run_record["avgMs"] = round(sum(sorted_lat) / len(sorted_lat), 2)
            run_record["minMs"] = round(sorted_lat[0], 2)
            run_record["maxMs"] = round(sorted_lat[-1], 2)
            run_record["p50Ms"] = percentile(sorted_lat, 50)
            run_record["p95Ms"] = percentile(sorted_lat, 95)
            run_record["p99Ms"] = percentile(sorted_lat, 99)

        run_record["errorSamples"] = [
            {"message": msg, "count": cnt} for msg, cnt in error_counter.most_common(6)
        ]
        run_record["status"] = "stopped" if state.stop_event.is_set() else "completed"
        run_record["finishedAt"] = datetime.now().strftime("%Y-%m-%d %H:%M:%S")

        if scenario != "shop_read":
            # Give async order queue / Kafka consumer a brief moment to flush to MySQL
            await asyncio.sleep(1.2)
            try:
                run_record["audit"] = await run_consistency_audit(voucher_id, initial_stock)
            except Exception as exc:
                run_record["audit"] = {"verdict": "FAIL", "verdictMsg": f"核对异常: {exc}"}

        summary_copy = {k: v for k, v in run_record.items() if k != "timeline"}
        state.history.insert(0, summary_copy)
        state.history = state.history[:30]
    except Exception as exc:
        run_record["status"] = "error"
        run_record["errorSamples"] = [{"message": str(exc), "count": 1}]
    finally:
        state.running = False


# ---------------- HTTP Handlers ----------------


async def handle_index(_request: web.Request) -> web.FileResponse:
    return web.FileResponse(STATIC_DIR / "index.html")


async def handle_health(request: web.Request) -> web.Response:
    target = request.query.get("target") or CONFIG["target_base_url"]
    data = await check_health(target.rstrip("/"))
    data["prepared"] = {
        "voucherId": state.prepared_voucher_id,
        "stock": state.prepared_stock,
        "userCount": state.prepared_user_count,
        "preparedAt": state.prepared_at,
    }
    return web.json_response(data)


async def handle_prepare(request: web.Request) -> web.Response:
    if state.running:
        return web.json_response({"ok": False, "error": "压测正在进行中，请先停止后再重置数据"}, status=409)
    try:
        body = await request.json()
        voucher_id = int(body.get("voucherId", 100))
        stock = max(1, min(int(body.get("stock", 200)), 100000))
        user_count = max(1, min(int(body.get("userCount", 1000)), 20000))
        res = await prepare_environment(voucher_id, stock, user_count)
        return web.json_response({"ok": True, "data": res})
    except Exception as exc:
        return web.json_response({"ok": False, "error": str(exc)}, status=500)


async def handle_run(request: web.Request) -> web.Response:
    if state.running:
        return web.json_response({"ok": False, "error": "已有压测任务正在运行"}, status=409)
    try:
        body = await request.json()
        params = {
            "scenario": body.get("scenario", "seckill_unique"),
            "targetBaseUrl": body.get("targetBaseUrl") or CONFIG["target_base_url"],
            "voucherId": int(body.get("voucherId", state.prepared_voucher_id)),
            "shopId": int(body.get("shopId", 1)),
            "initialStock": int(body.get("initialStock", state.prepared_stock)),
            "concurrency": int(body.get("concurrency", 100)),
            "totalRequests": int(body.get("totalRequests", 1000)),
            "dupUserPool": int(body.get("dupUserPool", 20)),
            "label": body.get("label", ""),
        }
        state.task = asyncio.create_task(execute_load_test(params))
        return web.json_response({"ok": True})
    except Exception as exc:
        return web.json_response({"ok": False, "error": str(exc)}, status=400)


async def handle_stop(_request: web.Request) -> web.Response:
    if state.running:
        state.stop_event.set()
    return web.json_response({"ok": True})


async def handle_status(_request: web.Request) -> web.Response:
    return web.json_response(
        {
            "running": state.running,
            "prepared": {
                "voucherId": state.prepared_voucher_id,
                "stock": state.prepared_stock,
                "userCount": state.prepared_user_count,
                "preparedAt": state.prepared_at,
            },
            "currentRun": state.current_run,
            "history": state.history,
        }
    )


async def handle_audit(request: web.Request) -> web.Response:
    try:
        voucher_id = int(request.query.get("voucherId", state.prepared_voucher_id))
        initial_stock = int(request.query.get("initialStock", state.prepared_stock))
        audit = await run_consistency_audit(voucher_id, initial_stock)
        if state.current_run and state.current_run.get("voucherId") == voucher_id:
            state.current_run["audit"] = audit
            if state.history and state.history[0].get("id") == state.current_run.get("id"):
                state.history[0]["audit"] = audit
        return web.json_response({"ok": True, "audit": audit})
    except Exception as exc:
        return web.json_response({"ok": False, "error": str(exc)}, status=500)


async def handle_clear_history(_request: web.Request) -> web.Response:
    state.history.clear()
    return web.json_response({"ok": True})


def create_app() -> web.Application:
    app = web.Application()
    app.router.add_get("/", handle_index)
    app.router.add_get("/api/health", handle_health)
    app.router.add_post("/api/prepare", handle_prepare)
    app.router.add_post("/api/run", handle_run)
    app.router.add_post("/api/stop", handle_stop)
    app.router.add_get("/api/status", handle_status)
    app.router.add_get("/api/audit", handle_audit)
    app.router.add_delete("/api/history", handle_clear_history)
    return app


if __name__ == "__main__":
    print(f"[RLmall LoadTest] Dashboard starting on 0.0.0.0:{CONFIG['port']} -> target {CONFIG['target_base_url']}")
    web.run_app(create_app(), host="0.0.0.0", port=CONFIG["port"])
