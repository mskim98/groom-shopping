#!/usr/bin/env python3
"""r132 실행 하나의 원시 폴더에서 요약 JSON 을 만든다 - 숫자 계산은 derive_r132.py(시험이 있다), 여기는 파일을 읽어 이어 붙이는 일만 한다

usage: r132-summary.py <crash|hotrow-db|index-plan|circuit> <raw dir> <out json>
"""
import json
import os
import re
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import derive_r129 as d  # noqa: E402
import derive_r131 as d31  # noqa: E402
import derive_r132 as d32  # noqa: E402


def rd(dirpath, name, default=""):
    try:
        with open(os.path.join(dirpath, name), encoding="utf-8", errors="replace") as f:
            return f.read()
    except OSError:
        return default


def jrd(dirpath, name, default=None):
    t = rd(dirpath, name)
    return json.loads(t) if t.strip() else default


def intf(dirpath, name):
    t = rd(dirpath, name).strip()
    return int(t) if t.lstrip("-").isdigit() else None


def lines(dirpath, name):
    return [l.strip() for l in rd(dirpath, name).splitlines() if l.strip()]


def step_dir(raw):
    return next(os.path.join(raw, n) for n in sorted(os.listdir(raw)) if n.startswith("step-"))


def common(meta, cond, host_top, prom):
    return {"servers": cond.get("servers"), "commit": meta["base_commit"], "tooling_commit": meta["tooling_commit"], "host_idle_pct": d.host_idle(host_top), "hikari": d.hikari_peaks(prom)}


# ── 크래시 ──────────────────────────────────────────────────────────────
KILL_WINDOW_S = 30
LOG_MARKERS = ("PAYMENT_EVENT_CONSUMED", "PAYMENT_APPROVED_SKIP", "STOCK_REDUCE", "OUTBOX_MARK_FAILED", "ERROR")
_DOCKER_TS = re.compile(r"^(\d{4}-\d\d-\d\dT[\d:.]+Z) (.*)$")


def parse_kills(raw):
    hold_start = float(rd(raw, "hold-start.epoch").strip() or 0)
    out = []
    for line in lines(raw, "kills.tsv"):
        i, name, due, k0, k1, k2 = line.split("\t")
        out.append({"i": int(i), "container": name, "planned_s_into_hold": round(float(due) - hold_start, 1), "killed_s_into_hold": round(float(k0) - hold_start, 2), "killed_epoch": float(k0),
                    "kill_command_ms": round((float(k1) - float(k0)) * 1000), "start_command_done_ms_after_kill": round((float(k2) - float(k0)) * 1000)})
    return out


def log_events(log_text):
    """docker logs --timestamps 출력 -> [(epoch, 줄)]"""
    ev = []
    for l in log_text.splitlines():
        m = _DOCKER_TS.match(l)
        if m:
            try:
                ev.append((d._utc(m.group(1)), m.group(2)))
            except ValueError:
                pass
    return ev


def kill_context(kill, events, nginx):
    """한 번의 종료가 끊은 것 - 죽은 컨테이너 로그에서 종료 직전 2 초 안의 표식별 줄 수와 마지막 줄 · 종료 뒤 처음 'Started' 줄까지 걸린 시간,
    nginx 로그에서 종료 시각부터 30 초 동안 응답이 끝난 확정 요청의 상태별 수(로그 시각은 초 단위)"""
    k = kill["killed_epoch"]
    before = [(t, l) for t, l in events if k - 2 <= t <= k]
    after_boot = next((t for t, l in events if t > k and re.search(r"\bStarted \w+ in [\d.]+ seconds", l)), None)
    counts = {}
    for l in nginx.splitlines():
        f = l.split()
        if len(f) >= 4 and "/payment/confirm" in f[2] and k - 1 <= d._utc(f[0]) < k + KILL_WINDOW_S:
            counts[f[3]] = counts.get(f[3], 0) + 1
    return {"i": kill["i"], "container": kill["container"], "last_log_line_s_before_kill": round(k - max((t for t, l in events if t <= k), default=k), 2),
            "log_lines_2s_before": {m: sum(1 for t, l in before if m in l) for m in LOG_MARKERS}, "last_line": (before[-1][1][:160] if before else None),
            "started_line_s_after_kill": round(after_boot - k, 1) if after_boot else None, "confirm_answers_next_30s": counts}


def answer_ms_by_status(nginx_text, uri_part="/payment/confirm"):
    """nginx 로그(<시각> <메서드> <uri> <상태> <request_time 초> …)의 확정 요청을 상태별로 {n, p50, p95, p99}(ms) - 200 답의 시간이 확정 앞의 표시 커밋 비용을 보인다"""
    by = {}
    for line in nginx_text.splitlines():
        f = line.split()
        if len(f) >= 5 and uri_part in f[2]:
            try:
                by.setdefault(f[3], []).append(round(float(f[4]) * 1000))
            except ValueError:
                pass
    return {st: {"n": len(v), "p50": d.pct(v, 50), "p95": d.pct(v, 95), "p99": d.pct(v, 99)} for st, v in sorted(by.items())}


def crash(raw, meta):
    sd = step_dir(raw)
    k6 = jrd(sd, "k6-summary.json")
    cond = jrd(sd, "condition.json", {})
    ep = k6["endpoints"]["confirm"]
    before = rd(raw, "product-before.tsv").strip().split("\t")
    stock_before = int(before[1])
    stock_after = int(rd(raw, "stock-after.txt").strip())
    effects = d32.crash_effects({
        "outbox_payment_ids": lines(raw, "outbox-payment-ids.txt"), "done_payment_ids": lines(raw, "done-payment-ids.txt"), "ready_payment_ids": lines(raw, "ready-payment-ids.txt"),
        "orders_confirmed": intf(raw, "orders-confirmed.txt"), "stock_before": stock_before, "stock_after": stock_after, "expected_stock_drop": intf(raw, "expected-stock-drop.txt"),
        "compensations": intf(raw, "compensations.txt"), "dlq_messages": sum(int(l.split(":")[2]) for l in lines(raw, "dlq-end-offsets.txt") if re.match(r"^[\w.-]+:\d+:\d+$", l)),
    })
    settled = rd(raw, "settled.txt").strip() == "true"
    kills = parse_kills(raw)
    nginx = rd(sd, "nginx.log")
    logs = {c: rd(raw, c + "-full.log") for c in ("backend1", "backend2")}
    events = {c: log_events(t) for c, t in logs.items()}
    ids = d32.parse_outbox_ids(rd(raw, "topic-records.txt"))
    topic_end = sum(int(l.split(":")[2]) for l in lines(raw, "topic-end-offsets.txt") if re.match(r"^[\w.-]+:\d+:\d+$", l))
    states = {l.split()[0].lstrip("/"): dict(kv.split("=", 1) for kv in l.split()[1:]) for l in lines(raw, "containers-end.txt") if "status=" in l}
    s = common(meta, cond, rd(sd, "host-top.txt"), rd(sd, "prom.tsv"))
    s.update({
        "run": meta["run"], "flash_sale": meta["flash_sale"], "product_flash_sale_in_db": before[0] == "t", "target_rps": meta["rps"], "ramp_s": meta["ramp_s"], "hold_s": meta["hold_s"],
        "writers": d31.writers(rd(raw, "backend-env.txt"), rd(raw, "topic-describe.txt")),
        "kills": {"count": len(kills), "signal": "SIGKILL (docker kill --signal=KILL), the killed container started again at once with docker start", "schedule": kills,
                  "containers_at_end": states, "both_running_at_end": len(states) == 2 and all(v.get("status") == "running" for v in states.values())},
        "kill_contexts": [kill_context(k, events["backend1" if k["container"].endswith("backend1-1") else "backend2"], nginx) for k in kills],
        "settled": settled, "settle_wait_s": intf(raw, "settle-wait-s.txt"), "settle_last": rd(raw, "settle-last.txt").strip(),
        "effects": effects, "verdict": d32.crash_verdict(effects, settled),
        "redelivery": {"consumer_skips": d32.consumer_skips(list(logs.values())), "republished_rows": d32.republished_rows(ids), "topic_records": len(ids), "topic_end_offset_sum": topic_end,
                       "distinct_outbox_ids": len(set(ids)),
                       "how": "consumer_skips = PAYMENT_APPROVED_SKIP lines of `docker logs --timestamps --since <start>` of both backend containers (a killed container keeps its log across docker start); "
                              "republished_rows = outbox-id headers seen more than once among the records of `kafka-console-consumer --from-beginning print.headers=true` on payment-events (topic_records vs topic_end_offset_sum shows the dump was complete)"},
        "log_counts": {c: {m: t.count(m) for m in ("PAYMENT_EVENT_CONSUMED", "PAYMENT_APPROVED_SKIP", "OUTBOX_MARK_FAILED")} for c, t in logs.items()},
        "outbox_rows": intf(raw, "outbox-rows.txt"), "outbox_status": rd(raw, "outbox-status.tsv").strip(),
        "run_orders_by_payment_status": rd(raw, "run-orders-by-payment-status.tsv").strip(), "run_orders_by_order_status": rd(raw, "run-orders-by-order-status.tsv").strip(),
        "ledger_rows_of_hot_product": intf(raw, "ledger-rows.txt"),
        "confirm_ms": {"p50": ep["p50"], "p95": ep["p95"], "p99": ep["p99"]}, "status": ep["status"], "accepted_202": k6.get("accepted_202", 0), "achieved_rps": k6["achieved_rps"],
        "requests_hold": k6["errors"]["requests_hold"], "error_rate": k6["errors"]["rate"], "dropped_iterations": k6["dropped_iterations"], "iterations_skipped": k6["iterations_skipped"],
        "max_vus": k6.get("max_vus"), "consumer_group": d31.group_members(rd(raw, "cg-describe.txt"), "payment-events"),
    })
    # 후속(R132-9): PG 모의가 승인한 주문 중 DONE 이 아닌 것(고아), 대사기가 기록한 결제, 부팅한 이미지의 제품 코드 트리, 모의가 올린 설정의 지연
    mode = d32.mock_confirm_mode(jrd(raw, "mock-mappings.json", {}))
    s["pg_delay_ms"] = mode["delay_ms"]
    s["pg_mock"] = {"mode": meta.get("pg_mock"), "confirm_status": mode["status"], "source": "GET /__admin/mappings of the mock before the load (first mapping for POST /v1/payments/confirm)"}
    s["pg"] = d32.pg_block(jrd(raw, "wiremock-requests.json", {"requests": []}), set(lines(raw, "done-order-ids.txt")))
    s["pg"]["non_done_with_mark"] = [dict(zip(("payment_id", "status", "has_request_mark", "payment_key", "order_id"), l.split("\t"))) for l in lines(raw, "non-done-with-mark.tsv")][:20]
    s["reconciled"] = d32.reconciled(list(logs.values()))
    s["reconciler"] = {"settle_marks": bool(meta.get("settle_marks")), "config": rd(raw, "reconciler-config.txt").strip() or None}
    s["product_tree"] = rd(raw, "product-tree.txt").strip()
    s["image_created"] = rd(raw, "image-created.txt").strip()
    s["answer_ms_by_status"] = answer_ms_by_status(nginx)
    return s


# ── 데이터베이스 층 핫 로우 ─────────────────────────────────────────────
def sql_statements(text):
    """pgbench 스크립트에서 주석 줄과 백슬래시 명령 줄을 뺀 SQL 문장 목록(세미콜론으로 끝난다)"""
    body = "\n".join(l for l in text.splitlines() if l.strip() and not l.lstrip().startswith("--") and not l.lstrip().startswith("\\"))
    return [" ".join(x.split()) for x in re.split(r";\s*", body) if x.strip()]


def hotrowdb(raw, meta):
    cells = []
    for name in sorted(os.listdir(os.path.join(raw, "cells"))):
        arm, clients, rep = name.split("-")
        cd = os.path.join(raw, "cells", name)
        pb = d32.parse_pgbench(rd(cd, "pgbench.txt"))
        lock = d32.lock_wait_stats(rd(cd, "lock-samples.txt"))
        ledger = rd(cd, "ledger-rows.tsv").strip().split("\t")
        cell = {"arm": arm, "clients": int(clients), "repeat": int(rep), "seconds": meta["seconds"] if "seconds" in meta else None, "tps": pb["tps"], "latency_ms": pb["latency_ms"],
                "transactions": pb["transactions"], "failed": pb["failed"], "lock_wait_peak": lock["peak"], "lock_wait_mean": lock["mean"], "lock_wait_samples": lock["samples"],
                "stock_after": int(rd(cd, "stock-after.txt").strip()), "ledger_rows": int(ledger[0]), "ledger_rows_applied": int(ledger[1])}
        if arm == "ledger":
            fold = rd(cd, "fold-pgbench.txt")
            cell["fold"] = {"transactions": d32.parse_pgbench(fold)["transactions"] if "tps =" in fold else None}
        cells.append(cell)
    cells.sort(key=lambda c: (c["repeat"], c["clients"], 0 if c["arm"] == "cond" else 1))
    return {"run": meta["run"], "commit": meta["base_commit"], "tooling_commit": meta["tooling_commit"], "cells": cells,
            "statements": {"cond": sql_statements(rd(raw, "cond.sql"))[0], "ledger": sql_statements(rd(raw, "ledger.sql"))[0], "fold": sql_statements(rd(raw, "fold.sql"))},
            "statement_sources": {"cond": "Hibernate text of SpringDataProductRepository.decreaseStockIfEnough (backend/src/main/java/groom/backend/interfaces/product/persistence/SpringDataProductRepository.java:22-25) as pg_stat_statements of r131 stored it, values filled in",
                                  "ledger": "StockLedgerRepository.insertLedger (backend/src/main/java/groom/backend/application/product/StockLedgerRepository.java:125-130)",
                                  "fold": "StockLedgerRepository.lockProductSkipLocked :184-186 · claimUnapplied :189-193 · lowerStock :195-199 · markApplied :201-205, one transaction per cycle as StockLedgerService.applyProduct :68-74"},
            "pgbench": {"version": rd(raw, "pgbench-version.txt").strip(), "server_version": rd(raw, "server-version.txt").strip(), "mode": "prepared (cond, ledger) · simple (fold client)", "threads": "min(clients, 8)",
                        "script_files": {n: rd(raw, n + ".sql") for n in ("cond", "ledger", "fold")}},
            "sampler": "one psql connection, SELECT count(*) FILTER (WHERE wait_event_type = 'Lock') FROM pg_stat_activity of the database every 0.2 s (\\watch 0.2), peak and mean per cell",
            "repeats": meta["repeats"], "clients": meta["clients"],
            "shape": "one statement per transaction; ledger arm: one extra pgbench client runs the fold once per second; stock reset to 1,000,000 and the ledger rows of the product removed before each cell"}


# ── 인덱스 계획 ─────────────────────────────────────────────────────────
def plan_arm(raw, name):
    text = rd(raw, "plan-%s.txt" % name)
    blocks = [b for b in text.split("##RUN\n") if b.strip()]
    runs = [d32.parse_explain(b) for b in blocks]
    med = d32.median_run(runs)
    i = runs.index(med)
    return {**med, "runs": len(runs), "execution_ms_all": [r["execution_ms"] for r in runs], "plan": blocks[i].strip()}


def indexplan(raw, meta):
    info = jrd(raw, "plan-info.json")
    r = {"run": meta["run"], "commit": meta["base_commit"], "tooling_commit": meta["tooling_commit"], "products": info["products"], "keyword": info["keyword"], "keyword_source": info["keyword_source"],
         "page_size": info["page_size"], "dropped_indexes": info["dropped_indexes"], "sql": info["sql"], "indexes_before": info["indexes_before"], "indexes_after": info["indexes_after"],
         "indexes_unchanged": info["indexes_before"] == info["indexes_after"], "matches": info["matches"]}
    for q in ("list", "search"):
        r[q] = {a: plan_arm(raw, "%s-%s" % (q, a)) for a in ("with_index", "without_index")}
    r["count"] = {}
    for a in ("capped", "uncapped"):
        p = plan_arm(raw, "count-" + a)
        r["count"][a] = {**p, "rows": p["rows_max"], "count_value": info["count_values"][a]}
    r["count_rows_note"] = "count.<arm>.rows = rows_max, the largest actual row count of any plan node (rows the plan scanned or counted); count_value = what the count query returned"
    return r


# ── 저하된 Toss 에서 결제 회로 ──────────────────────────────────────────
def toss_mode(mappings, probe_text):
    """모의에 얹은 설정(GET /__admin/mappings)에서 승인 호출에 맞는 첫 매핑(가장 나중에 얹은 것이 앞에 온다)의 지연 · 응답 코드 + 얹은 뒤 불러 본 답"""
    hit = next((m for m in mappings.get("mappings", []) if m["request"].get("method") == "POST" and m["request"].get("urlPath") == "/v1/payments/confirm"), None)
    probe = probe_text.split()
    return {"delay_ms": hit["response"].get("fixedDelayMilliseconds", 0) if hit else None, "status": hit["response"]["status"] if hit else None,
            "source": "GET /__admin/mappings of the mock after importing k6/wiremock/degraded/mappings/confirm.json (first mapping for POST /v1/payments/confirm)",
            "probe_status": int(probe[0]) if probe else None, "probe_seconds": float(probe[1]) if len(probe) > 1 else None}


def circuit(raw, meta):
    k6 = jrd(raw, "k6-summary-export.json")["metrics"]
    cond = jrd(raw, "condition.json", {})
    mock = toss_mode(jrd(raw, "mock-mappings.json", {}), rd(raw, "mock-probe.txt"))
    fast, slow = int(k6.get("cb_fast_fail", {}).get("count", 0)), int(k6.get("cb_slow_fail", {}).get("count", 0))
    p95 = lambda name: k6.get(name, {}).get("p(95)")
    wm = jrd(raw, "wiremock-requests.json", {"requests": []})
    journal = [e for e in wm.get("requests", []) if e["request"]["url"].endswith("/v1/payments/confirm")]
    s = {"run": meta["run"], "servers": cond.get("servers"), "commit": meta["base_commit"], "tooling_commit": meta["tooling_commit"], "toss_mode": mock,
         "circuit": {"calls": fast + slow, "not_reached": fast, "reached": slow, "p95_ms_not_reached": p95("fastfail_latency"), "p95_ms_reached": p95("slowfail_latency"), "p95_ms_all": p95("confirm_latency"),
                     "classification": "script's own: an answer within FASTFAIL_MS (1500 ms) counts as not reached (circuit open, fast fail), a slower one as reached the PG (Toss)",
                     "confirm_latency_count": int(k6.get("confirm_latency", {}).get("count", 0)) if "count" in k6.get("confirm_latency", {}) else None},
         "wiremock_confirm_requests": len(journal), "calls_not_in_mock_journal": fast + slow - len(journal), "transitions": [l.split(" ", 1)[1][:160] if " " in l else l for l in lines(raw, "backend-cb.log")][:40],
         "k6_script": "k6/scripts/circuit-breaker-test.js (its own VUS, DURATION and pacing)", "duration": meta["duration"], "vus": meta["vus"], "users": meta["users"],
         "mock_import": rd(raw, "mock-import.log").strip()[:200]}
    return s


REQUIRED = {
    "crash": ["meta.json", "kills.tsv", "hold-start.epoch", "outbox-payment-ids.txt", "done-payment-ids.txt", "ready-payment-ids.txt", "orders-confirmed.txt", "expected-stock-drop.txt", "compensations.txt",
              "stock-after.txt", "product-before.tsv", "product-tree.txt", "mock-mappings.json", "wiremock-requests.json", "done-order-ids.txt", "dlq-end-offsets.txt", "topic-end-offsets.txt", "topic-records.txt", "settled.txt", "backend1-full.log", "backend2-full.log", "containers-end.txt",
              "topic-describe.txt", "backend-env.txt", "step/k6-summary.json", "step/condition.json", "step/host-top.txt", "step/prom.tsv", "step/nginx.log"],
    "hotrow-db": ["meta.json", "cond.sql", "ledger.sql", "fold.sql"],
    "index-plan": ["meta.json", "plan-info.json"],
    "circuit": ["meta.json", "k6-summary-export.json", "mock-mappings.json", "mock-probe.txt", "condition.json"],
}


def required_missing(kind, raw):
    steps = sorted(n for n in os.listdir(raw) if n.startswith("step-")) if os.path.isdir(raw) else []
    step = steps[0] if steps else "step-*"
    paths = [os.path.join(raw, step, n[5:]) if n.startswith("step/") else os.path.join(raw, n) for n in REQUIRED[kind]]
    return [p for p in paths if not os.path.isfile(p)]


def main(argv):
    if len(argv) != 4 or argv[1] not in REQUIRED:
        print(__doc__)
        return 2
    kind, raw, out = argv[1:]
    # hotrow-db 의 스크립트 파일은 구동기가 raw 로 복사하지 않는다 - 저장소의 것을 읽어 raw 에 남긴다(요약이 실행한 스크립트를 증거로 가지게)
    if kind == "hotrow-db":
        for n in ("cond", "ledger", "fold"):
            if not os.path.isfile(os.path.join(raw, n + ".sql")):
                with open(os.path.join(HERE, "r132-%s.sql" % n), encoding="utf-8") as f, open(os.path.join(raw, n + ".sql"), "w", encoding="utf-8") as g:
                    g.write(f.read())
    missing = required_missing(kind, raw)
    if missing:
        for p in missing:
            print("missing required raw file: %s" % p, file=sys.stderr)
        return 2
    meta = jrd(raw, "meta.json")
    summary = {"crash": crash, "hotrow-db": hotrowdb, "index-plan": indexplan, "circuit": circuit}[kind](raw, meta)
    json.dump(summary, open(out, "w"), indent=2, ensure_ascii=False)
    print("wrote %s" % out)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
