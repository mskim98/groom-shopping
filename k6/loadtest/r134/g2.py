#!/usr/bin/env python3
"""G2 PG 보상 - 사용: g2.py <post|cancelfail> [runs]
post       : 주문 확정 UPDATE 를 트리거로 실패시켜 후처리 실패 → 보상 행 → 배치 취소. 결제 200건 · 초당 10건
cancelfail : 위에 더해 처음 90초 동안 PG 취소가 500 → toss-cancel 회로 → 배치 회차 생략 → 복구 뒤 재시도(같은 멱등 키)"""
import collections
import json
import shutil
import sys
import time
from datetime import datetime

import wm
from stack import *

scenario = sys.argv[1]
runs = int(sys.argv[2]) if len(sys.argv) > 2 else 2
N_RPS, HOLD = 10, int(os.environ.get('G2_HOLD', '20'))
OUTAGE_S = int(os.environ.get('G2_OUTAGE', '90'))
TRIGGER = """CREATE OR REPLACE FUNCTION inj_order_confirm_fail() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN IF NEW.status = 'CONFIRMED' THEN RAISE EXCEPTION 'INJECTED_DB_FAILURE orders confirm'; END IF; RETURN NEW; END $$;
DROP TRIGGER IF EXISTS inj_order ON orders;
CREATE TRIGGER inj_order BEFORE UPDATE ON orders FOR EACH ROW EXECUTE FUNCTION inj_order_confirm_fail();"""


def pct(values, p):
    v = sorted(values)
    return v[max(0, min(len(v) - 1, -(-p * len(v) // 100) - 1))] if v else None


def prep(d):
    shutil.rmtree(d, ignore_errors=True)
    os.makedirs(d)
    sh(f'docker run --rm --cpuset-cpus 5-6 --user root --network r119-measure_app-network -v "{ROOT}/k6:/k6:ro" -v "{d}:/out" -w /out '
       f'grafana/k6 run --quiet --no-usage-report -e BASE_URL=http://nginx/api/v1 -e ORDERS_COUNT={N_RPS * HOLD} -e ORDERS_FILE=/out/orders.json '
       f'/k6/scripts/payment-only-prepare.js')


def table(sql):
    return {l.split('|')[0]: int(l.split('|')[1]) for l in psql(sql).splitlines()}


try:
    for i in range(1, runs + 1):
        # 회차마다 백엔드를 새로 만들어 회로 상태 · 지표를 처음부터, 앞 회차의 보상 행은 지워 계열이 0 에서 시작하게
        psql('DROP TRIGGER IF EXISTS inj_order ON orders')
        redis('del cb:toss:open_until cb:toss-cancel:open_until')
        reset_db()
        backends(os.environ.get('G2_IMAGE', 'groom-backend:after'), [], tag='g2')
        psql('DELETE FROM payment_compensation')
        d = f"{OUT}/{os.environ.get('G2_BUNDLE', 'g2')}/{scenario}-{i}"
        state = {}

        def before_attempt():
            psql('DROP TRIGGER IF EXISTS inj_order ON orders')
            psql('DELETE FROM payment_compensation')
            wm.reset()
            # 초기화 직후의 DB 에는 시드의 미발행 Outbox 50건이 있다 - 기동 뒤 발행 · 소비가 끝나기 전에 트리거를 걸면 시드 결제까지 보상된다
            t_idle = time.time()
            while int(psql("SELECT count(*) FROM payment_outbox WHERE status='PENDING'")) and time.time() - t_idle < 180:
                time.sleep(3)
            time.sleep(15)
            psql('DELETE FROM payment_compensation')
            prep(d)
            wm.reset()
            if scenario == 'cancelfail':
                state['stub'] = wm.stub('cancel', 500, 300)
            psql(TRIGGER)
            state['t0'] = now_ms()
            time.sleep(8)

        run = run_k6(f'g2-{scenario}', 'k6/scripts/confirm-fixed.js', f'{d}/load',
                     [f"ORDERS_FILE=/k6/loadtest/r134/out/{os.environ.get('G2_BUNDLE', 'g2')}/{scenario}-{i}/orders.json", f'TARGET_RPS={N_RPS}', f'HOLD_S={HOLD}', 'MAX_VUS=200'],
                     before_attempt=before_attempt, accept_noise=True)  # 건수만(R134-5) - 소음 회차의 지연값은 기록에 쓰지 않는다
        ids = ','.join(f"'{o['orderId']}'" for o in json.load(open(f'{d}/orders.json'))['orders'])
        pay = f'(SELECT id FROM payment WHERE order_id IN ({ids}))'
        restored = None
        if scenario == 'cancelfail':
            time.sleep(max(0, OUTAGE_S - (now_ms() - run['start_ms']) / 1000))
            wm.call('/mappings/' + state['stub'], method='DELETE')
            restored = now_ms()
        t_wait = time.time()
        series = []
        while True:
            st = table(f'SELECT status, count(*) FROM payment_compensation WHERE payment_id IN {pay} GROUP BY 1')
            series.append([round((now_ms() - run['start_ms']) / 1000), st])
            if st and not any(st.get(k) for k in ('PENDING', 'PROCESSING', 'FAILED')):
                break
            if time.time() - t_wait > 900:
                break
            time.sleep(10)
        time.sleep(35)  # 배치 한 회차를 더 두고 취소 호출이 더 없는지 본다
        end = now_ms()
        reqs = wm.requests()
        confirm_at, keys, ok_cancel, first_ok, statuses = {}, collections.defaultdict(set), collections.Counter(), {}, collections.Counter()
        other_cancels = 0
        for r in sorted(reqs, key=lambda r: r['ms']):
            if r['url'] == '/v1/payments/confirm':
                confirm_at[json.loads(r['body'])['paymentKey']] = r['ms']
            elif r['url'].endswith('/cancel'):
                pk = r['url'].split('/')[3]
                if pk not in confirm_at:  # 이번 회차의 결제가 아닌 취소(시드 자료) - 따로 센다
                    other_cancels += 1
                    continue
                statuses[str(r['status'])] += 1
                keys[pk].add(next((v for k, v in r['headers'].items() if k.lower() == 'idempotency-key'), None))
                if r['status'] == 200:
                    ok_cancel[pk] += 1
                    first_ok.setdefault(pk, r['ms'])
        lat = [(first_ok[k] - confirm_at[k]) / 1000 for k in first_ok if k in confirm_at]
        logs = ''.join(sh(f'docker logs {c} 2>&1 | grep -E "PAYMENT_COMPENSATION_(BATCH|SUCCESS)" || true') for c in B)
        row = {'scenario': scenario, 'run': i, 'host_noise': run.get('host_noise'), 'start_ms': run['start_ms'], 'end_ms': end, 'restored_ms': restored,
               'start_utc': run['start_utc'], 'end_utc': time.strftime('%H:%M:%SZ', time.gmtime(end / 1000)),
               'confirms': N_RPS * HOLD, 'pg_approved': len(confirm_at),
               'compensation': table(f'SELECT status, count(*) FROM payment_compensation WHERE payment_id IN {pay} GROUP BY 1'),
               'retry_counts': table(f'SELECT retry_count::text, count(*) FROM payment_compensation WHERE payment_id IN {pay} GROUP BY 1'),
               'payment_status': table(f'SELECT status, count(*) FROM payment WHERE order_id IN ({ids}) GROUP BY 1'),
               'cancel_calls': sum(statuses.values()), 'cancel_by_status': dict(statuses), 'other_cancel_calls': other_cancels,
               'compensation_rows_all': table('SELECT status, count(*) FROM payment_compensation GROUP BY 1'),
               'payments_cancel_ok': len(ok_cancel), 'payments_cancelled_twice': sum(1 for v in ok_cancel.values() if v > 1),
               'max_calls_one_payment': max((sum(1 for r in reqs if r['url'] == f'/v1/payments/{k}/cancel') for k in list(keys)[:2000]), default=0),
               'payments_with_2plus_keys': sum(1 for v in keys.values() if len(v) > 1), 'payments_without_key': sum(1 for v in keys.values() if None in v),
               'approve_to_cancel_p50_s': pct(lat, 50), 'approve_to_cancel_p95_s': pct(lat, 95), 'approve_to_cancel_max_s': pct(lat, 100),
               'batch_runs': logs.count('PAYMENT_COMPENSATION_BATCH] Retrying'), 'batch_skips': logs.count('PAYMENT_COMPENSATION_BATCH_SKIP'),
               'batch_forced_open': logs.count('PAYMENT_COMPENSATION_BATCH_CARRIED'), 'series': series}
        save(os.environ.get('G2_BUNDLE', 'g2'), row)
        annotate('G2', run['start_ms'], run['end_ms'], f'후처리 실패 확정 {N_RPS * HOLD}건 ({scenario} {i}회)')
        if restored:
            annotate('G2', run['start_ms'], restored, f'PG 취소 500 ({i}회)')
        print(json.dumps({k: v for k, v in row.items() if k != 'series'}), flush=True)
finally:
    psql('DROP TRIGGER IF EXISTS inj_order ON orders')
    wm.reset()
