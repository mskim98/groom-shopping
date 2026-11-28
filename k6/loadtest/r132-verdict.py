#!/usr/bin/env python3
"""R132-3 판정 파일 - measure/ 의 핫 로우 여덟 실행(hotrow-w32-<flash|cond>-<200|300>-<1|2>/summary.json)과 hotrow-db/result.json 에서 derive_r132.hotrow_verdict 로 hotrow-verdict.json 을 쓴다
usage: r132-verdict.py <measure dir>"""
import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import derive_r132 as d32  # noqa: E402


def main(m):
    app, beside = {}, {}
    for rate in ("200", "300"):
        runs, p95 = [], {}
        for pair in (1, 2):
            for arm in ("flash", "cond"):
                name = "hotrow-w32-%s-%s-%d" % (arm, rate, pair)
                s = json.load(open(os.path.join(m, name, "summary.json")))
                runs.append({"arm": arm, "pair": pair, "lock_wait_peak": s["lock_wait_samples"]["peak"], "confirmed_per_s": s["confirmed_per_s"], "target_rps": s["target_rps"]})
                p95[name] = s["confirm_ms"]["p95"]
        app[rate] = runs
        beside[rate] = p95
    cells = json.load(open(os.path.join(m, "hotrow-db", "result.json")))["cells"]
    v = d32.hotrow_verdict(app, cells)
    for rate in ("200", "300"):
        v["app"][rate]["confirm_p95_ms_beside"] = beside[rate]
    v["wording"] = {"app": "application level: 32 writers, one product, payment-only; a lock-wait peak is the largest number of sessions with wait_event_type Lock in one 1 s pg_stat_activity sample",
                    "db": "database layer: pgbench, one statement per transaction, never an application result"}
    json.dump(v, open(os.path.join(m, "hotrow-verdict.json"), "w"), indent=2, ensure_ascii=False)
    print(json.dumps({"app": {k: {"supported": x["supported"], "cond": x["cond_lock_wait_peak"], "ledger": x["ledger_lock_wait_peak"], "under_target": x["under_target"]} for k, x in v["app"].items()}, "db": v["db"]}, indent=1))


if __name__ == "__main__":
    main(sys.argv[1])
