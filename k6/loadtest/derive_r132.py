"""r132 측정 요약 키를 원시 파일 내용에서 계산하는 순수 함수 모음 - 스택 없이 돈다(docker · psql · 파일 읽기를 하지 않는다)
r132-summary.py 가 부르고 시험은 test_derive_r132.py 다. 판정 기준은 라운드 기록의 R132-2(크래시) · R132-3(핫 로우)이다"""
import json
import re

# R132-2: 판정에 필요한 확정 결제 수의 하한
MIN_COMMITTED = 3000
# R132-3: 목표 처리율의 이 비율 미만이면 under_target
UNDER_TARGET_RATIO = 0.9
# R132-3: 애플리케이션 판정의 잠금 대기 기준 · 데이터베이스 판정의 tps 비
COND_PEAK_MIN = 3
DB_TPS_RATIO = 1.5


def crash_effects(raw):
    """크래시 실행의 효과 수 - committed 는 부하 생성기의 응답이 아니라 이 실행의 주문에 달린 PaymentApproved outbox 행이 있는 결제의 수다
    missing = committed - done(committed 중 DONE), duplicated_stock = 재고 감소분 - 확정 결제 품목 수량의 합"""
    committed_ids = set(raw["outbox_payment_ids"])
    done = len(committed_ids & set(raw["done_payment_ids"]))
    left_ready = len(committed_ids & set(raw["ready_payment_ids"]))
    stock_drop = raw["stock_before"] - raw["stock_after"]
    return {"committed": len(committed_ids), "done": done, "orders_confirmed": raw["orders_confirmed"], "left_ready": left_ready,
            "stock_drop": stock_drop, "expected_stock_drop": raw["expected_stock_drop"], "compensations": raw["compensations"], "dlq_messages": raw["dlq_messages"],
            "missing": len(committed_ids) - done, "duplicated_stock": stock_drop - raw["expected_stock_drop"]}


def crash_verdict(effects, settled):
    """R132-2 의 판정 - 큐가 비었고(settled) 확정 결제가 3,000건 이상이며 빠진 것 · READY 에 남은 것 · 중복 재고 · 보상 · 데드레터가 0 이고 CONFIRMED 주문 수가 확정 결제 수와 같다"""
    checks = {"settled": settled is True, "committed_at_least_3000": effects["committed"] >= MIN_COMMITTED, "missing_0": effects["missing"] == 0,
              "left_ready_0": effects["left_ready"] == 0, "orders_confirmed_equals_committed": effects["orders_confirmed"] == effects["committed"],
              "duplicated_stock_0": effects["duplicated_stock"] == 0, "compensations_0": effects["compensations"] == 0, "dlq_messages_0": effects["dlq_messages"] == 0}
    return {"rule": "R132-2", "supported": all(checks.values()), "checks": checks}


def consumer_skips(log_texts):
    """백엔드 로그들에서 PAYMENT_APPROVED_SKIP 줄의 수 - 이미 READY 가 아닌 결제의 이벤트를 컨슈머가 건너뛴 횟수"""
    return sum(t.count("PAYMENT_APPROVED_SKIP") for t in log_texts)


_OUTBOX_ID = re.compile(r"(?:^|[,\t ])outbox-id:([^,\t\s]+)")


def parse_outbox_ids(console_text):
    """kafka-console-consumer(print.headers=true) 출력의 줄마다 outbox-id 헤더 값 - 헤더가 없는 줄은 건너뛴다"""
    out = []
    for line in console_text.splitlines():
        m = _OUTBOX_ID.search(line)
        if m:
            out.append(m.group(1))
    return out


def republished_rows(outbox_ids):
    """토픽에서 두 번 이상 보인 outbox id 의 수"""
    seen, dup = set(), set()
    for i in outbox_ids:
        (dup if i in seen else seen).add(i)
    return len(dup)


def _peaks(runs, arm, pair):
    return next(r for r in runs if r["arm"] == arm and r["pair"] == pair)


def hotrow_verdict(app, db_cells):
    """R132-3 - app = {"200": [실행 4개], "300": [...]} (실행: arm flash|cond, pair 1|2, lock_wait_peak, confirmed_per_s, target_rps), db_cells = 데이터베이스 셀 목록(arm cond|ledger, clients, repeat, tps, lock_wait_peak)
    애플리케이션: 두 쌍 모두 조건부 쪽 잠금 대기 최댓값 3 이상 · 원장 쪽 0 이고 그 쌍의 두 실행이 목표 처리율의 90 % 이상이어야 근거가 된다(미달 실행은 under_target 표시, 버리지 않는다)
    데이터베이스: 64 클라이언트 두 반복 모두 조건부 최댓값 3 이상 · 원장 0 · 원장 tps 가 조건부의 1.5배 이상"""
    out_app = {}
    for rate, runs in app.items():
        order = [("flash", 1), ("cond", 1), ("flash", 2), ("cond", 2)]
        under = [_peaks(runs, a, p)["confirmed_per_s"] < UNDER_TARGET_RATIO * _peaks(runs, a, p)["target_rps"] for a, p in order]
        cond = [_peaks(runs, "cond", p)["lock_wait_peak"] for p in (1, 2)]
        ledger = [_peaks(runs, "flash", p)["lock_wait_peak"] for p in (1, 2)]
        pairs_under = [p for p, (u1, u2) in ((1, (under[0], under[1])), (2, (under[2], under[3]))) if u1 or u2]
        out_app[rate] = {"cond_lock_wait_peak": cond, "ledger_lock_wait_peak": ledger, "under_target": under, "pairs_under_target": pairs_under,
                         "supported": all(c >= COND_PEAK_MIN for c in cond) and all(l == 0 for l in ledger) and not pairs_under}
    cells = {(c["arm"], c["clients"], c["repeat"]): c for c in db_cells}
    ct = [cells[("cond", 64, k)] for k in (1, 2)]
    lt = [cells[("ledger", 64, k)] for k in (1, 2)]
    out_db = {"clients": 64, "cond_lock_wait_peak_64": [c["lock_wait_peak"] for c in ct], "ledger_lock_wait_peak_64": [c["lock_wait_peak"] for c in lt],
              "cond_tps_64": [c["tps"] for c in ct], "ledger_tps_64": [c["tps"] for c in lt],
              "tps_ratio_64": [round(l["tps"] / c["tps"], 3) for c, l in zip(ct, lt)]}
    out_db["supported"] = (all(p >= COND_PEAK_MIN for p in out_db["cond_lock_wait_peak_64"]) and all(p == 0 for p in out_db["ledger_lock_wait_peak_64"])
                           and all(l["tps"] >= DB_TPS_RATIO * c["tps"] for c, l in zip(ct, lt)))
    return {"rule": "R132-3", "app": out_app, "db": out_db}


def parse_pgbench(text):
    """pgbench 출력 -> tps(연결 시간 제외) · latency_ms(평균) · 처리한 트랜잭션 수 · 실패 수. tps 줄이 없으면 오류(0 으로 속이지 않는다)"""
    tps = re.findall(r"^tps = ([\d.]+) \((?:without initial connection time|excluding connections establishing)\)", text, re.M)
    if not tps:
        raise ValueError("pgbench output has no tps line: %s" % text[-200:])
    lat = re.search(r"^latency average = ([\d.]+) ms", text, re.M)
    n = re.search(r"^number of transactions actually processed: (\d+)", text, re.M)
    f = re.search(r"^number of failed transactions: (\d+)", text, re.M)
    return {"tps": float(tps[0]), "latency_ms": float(lat.group(1)) if lat else None, "transactions": int(n.group(1)) if n else None, "failed": int(f.group(1)) if f else None}


_NODE_ROWS = re.compile(r"\(actual time=[\d.]+\.\.[\d.]+ rows=(\d+) loops=(\d+)\)")
_SORT_NODE = re.compile(r"^\s*(?:->\s+)?(?:Incremental )?Sort\s+\(cost=", re.M)


def parse_explain(text):
    """EXPLAIN (ANALYZE, BUFFERS) 본문 -> has_sort(Sort · Incremental Sort 노드가 있다) · execution_ms · shared_hit · shared_read(맨 위 노드의 Buffers 줄, Planning 아래 줄은 제외) ·
    rows(맨 위 노드의 실제 행 수) · rows_max(노드별 실제 행 수 x loops 의 최댓값). Execution Time 줄이 없으면 오류"""
    ex = re.search(r"^Execution Time: ([\d.]+) ms", text, re.M)
    if not ex:
        raise ValueError("no Execution Time line in plan: %s" % text[-200:])
    plan = text.split("\nPlanning:")[0].split("\nPlanning Time:")[0]
    buf = re.search(r"^\s*Buffers: shared (.*)$", plan, re.M)
    hit = re.search(r"hit=(\d+)", buf.group(1)) if buf else None
    read = re.search(r"read=(\d+)", buf.group(1)) if buf else None
    nodes = [(int(r), int(l)) for r, l in _NODE_ROWS.findall(plan)]
    return {"has_sort": bool(_SORT_NODE.search(plan)), "execution_ms": float(ex.group(1)), "shared_hit": int(hit.group(1)) if hit else 0, "shared_read": int(read.group(1)) if read else 0,
            "rows": nodes[0][0] if nodes else 0, "rows_max": max((r * l for r, l in nodes), default=0)}


def median_run(runs):
    """실행 기록 중 execution_ms 가 중앙인 것 하나(짝수 개면 아래쪽 중앙) - 값을 섞지 않고 한 번의 실행을 그대로 쓴다"""
    s = sorted(runs, key=lambda r: r["execution_ms"])
    return s[(len(s) - 1) // 2]


def lock_wait_stats(text):
    """0.2 초 표본 파일(한 줄 = 그 시점 Lock 대기 세션 수) -> 최댓값 · 평균 · 표본 수. 정수가 아닌 줄(오류 · 빈 줄)은 표본이 아니다"""
    v = [int(l) for l in text.splitlines() if l.strip().isdigit()]
    return {"peak": max(v) if v else None, "mean": round(sum(v) / len(v), 3) if v else None, "samples": len(v)}


# ── 후속(R132-9): 승인됐는데 기록되지 않은 결제 ──────────────────────────
ORPHAN_IDS_MAX = 20
RECONCILE_RECORD_TAG = "[PAYMENT_PENDING_RECORDED]"


def _confirm_orders(journal):
    """PG 모의 요청 일지에서 승인 요청(POST …/v1/payments/confirm)마다 (주문 번호, 응답 코드) - 본문이 JSON 이 아니거나 주문 번호가 없는 요청은 건너뛴다"""
    out = []
    for e in journal.get("requests", []):
        if not e["request"]["url"].endswith("/v1/payments/confirm"):
            continue
        try:
            order = json.loads(e["request"]["body"]).get("orderId")
        except (ValueError, TypeError, AttributeError):
            continue
        if order:
            out.append((order, e.get("response", {}).get("status")))
    return out


def pg_block(journal, done_order_ids):
    """모의가 200 으로 답한 승인 요청의 서로 다른 주문 수(approved) · 그중 결제가 DONE 인 수 · DONE 이 아닌 수(orphans, 정리 뒤 읽는다) · 고아 주문 번호 최대 20개
    journal = 일지가 몇 건을 쥐었는지(entries) · 모의가 센 총수(total) · 같은지(complete)를 함께 적는다 - 일지 상한에 잘린 실행이 숫자를 줄이는 것을 드러낸다"""
    confirms = _confirm_orders(journal)
    approved = {o for o, status in confirms if status == 200}
    done = approved & set(done_order_ids)
    orphans = sorted(approved - set(done_order_ids))
    entries = len(journal.get("requests", []))
    total = journal.get("meta", {}).get("total", entries)
    return {"approved": len(approved), "approved_done": len(done), "orphans": len(orphans), "orphan_ids": orphans[:ORPHAN_IDS_MAX],
            "journal": {"entries": entries, "total": total, "confirm_requests": len(confirms), "complete": entries == total}}


_RECORDED = re.compile(r"\[PAYMENT_PENDING_RECORDED\][^\n]*?PaymentId: ([0-9a-f-]{36})")


def reconciled(log_texts):
    """대사기가 PENDING 결제를 READY 로 기록하며 남긴 로그 줄의 서로 다른 결제 수"""
    return len({m for t in log_texts for m in _RECORDED.findall(t)})


def parse_lag(describe_text, topic="payment-events"):
    """kafka-consumer-groups --describe 출력에서 토픽의 랙 합. 읽기가 실패했거나(출력 없음 · 오류) 토픽 줄이 없거나 랙이 숫자가 아니면 None - 0 으로 속이지 않는다"""
    lags = []
    for line in describe_text.splitlines():
        f = line.split()
        if len(f) >= 6 and f[1] == topic and f[2].isdigit():
            if not f[5].isdigit():
                return None
            lags.append(int(f[5]))
    return sum(lags) if lags else None


def queue_settled(pending_outbox, lag):
    """큐가 비었다 - PENDING outbox 행이 0 이고 컨슈머 랙이 0. 어느 쪽이든 읽지 못했으면(None) 비었다고 하지 않는다"""
    return pending_outbox == 0 and lag == 0


def mock_confirm_mode(mappings):
    """모의 설정(GET /__admin/mappings)에서 승인 호출에 맞는 첫 매핑의 지연(ms)과 응답 코드 - 없으면 둘 다 None"""
    hit = next((m for m in mappings.get("mappings", []) if m["request"].get("method") == "POST" and m["request"].get("urlPath") == "/v1/payments/confirm"), None)
    if not hit:
        return {"delay_ms": None, "status": None}
    return {"delay_ms": hit["response"].get("fixedDelayMilliseconds", 0), "status": hit["response"]["status"]}
