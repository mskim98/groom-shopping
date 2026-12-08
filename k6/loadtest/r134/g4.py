#!/usr/bin/env python3
"""G4 인기 상품 1종 집중 - 사용: g4.py <update|ledger> <rps> [runs]
update = 상품의 flash_sale=false(컨슈머가 조건부 UPDATE 로 차감), ledger = flash_sale=true(Redis 선점 + 원장 INSERT, 1초 배치 합산)
컨슈머 32개(서버 2대 x 16 · 파티션 32), 확정 초당 <rps>건 x 30초. 잠금 대기 · 원장 미적용 수량은 DB 안에서 0.1초 간격 표본"""
import json
import shutil
import subprocess
import sys
import time

import wm
from stack import *

method, rps = sys.argv[1], int(sys.argv[2])
runs = int(sys.argv[3]) if len(sys.argv) > 3 else 2
HOLD = int(os.environ.get('G4_HOLD', '30'))
RAMP = 10  # 백엔드를 새로 띄운 직후라 올림 구간을 예열로 쓴다(지연 집계는 유지 구간만)
P = 'f1a50000-0000-4000-8000-000000000001'
SAMPLE = f"""SELECT extract(epoch from clock_timestamp()),
 (SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND wait_event_type='Lock'),
 (SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND wait_event_type='Lock' AND query ILIKE 'update product%'),
 (SELECT coalesce(sum(CASE kind WHEN 'SALE' THEN qty ELSE -qty END),0) FROM stock_ledger WHERE NOT applied AND product_id='{P}')
\\watch 0.1"""


def prep(d, n):
    shutil.rmtree(d, ignore_errors=True)
    os.makedirs(d)
    sh(f'docker run --rm --cpuset-cpus 5-6 --user root --network r119-measure_app-network -v "{ROOT}/k6:/k6:ro" -v "{d}:/out" -w /out '
       f'grafana/k6 run --quiet --no-usage-report -e BASE_URL=http://nginx/api/v1 -e ORDERS_COUNT={n} -e ORDERS_FILE=/out/orders.json -e FLASH_COUNT=1 '
       f'/k6/scripts/payment-only-prepare.js')


def updates():
    return int(psql("SELECT n_tup_upd FROM pg_stat_user_tables WHERE relname='product'"))


def lag():
    out = sh('docker exec kafka kafka-consumer-groups --bootstrap-server localhost:9093 --describe --group payment-event-group 2>/dev/null', check=False)
    return sum(int(f[5]) for f in (l.split() for l in out.splitlines()) if len(f) > 5 and f[1] == 'payment-events' and f[5].isdigit())


def fresh():
    """회차마다 DB 초기화 → payment-events 를 32 파티션으로 → 백엔드 새로 기동"""
    reset_db()
    sh('docker exec kafka kafka-topics --bootstrap-server localhost:9093 --alter --topic payment-events --partitions 32')
    backends('groom-backend:after', [], tag='g4', PAYMENT_CONSUMER_CONCURRENCY='16', PAYMENT_EVENTS_PARTITIONS='32')


wm.reset()
wm.stub('confirm', 200, 300)
try:
    for i in range(1, runs + 1):
        d = f'{OUT}/g4/{method}-{rps}-{i}'
        flash = 'true' if method == 'ledger' else 'false'
        state = {}

        def before_attempt():
            fresh()
            prep(d, rps * (HOLD + RAMP) + 100)
            psql(f"UPDATE product SET stock=1000000, flash_sale={flash}, stock_mode='REDIS' WHERE id='{P}'")
            # 키가 없으면 앱이 DB 모드로 넘어가 확정 요청 안에서 바로 차감한다(원장 경로가 아님) - 지우지 말고 재고를 넣는다
            redis(f'set product:stock:{P} 1000000')
            time.sleep(3)
            state['updates'] = updates()
            state['stock0'] = int(psql(f"SELECT stock FROM product WHERE id='{P}'"))
            if state.get('sampler'):
                psql("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE application_name='g4sample'", db='postgres')
                state['sampler'].kill()
            sh('docker exec db rm -f /tmp/g4-sample.txt')
            state['sampler'] = subprocess.Popen(['docker', 'exec', '-i', 'db', 'sh', '-c',
                                                 f'PGAPPNAME=g4sample timeout 400 psql -U dev -d {DB} -X -At -F " " -o /tmp/g4-sample.txt'],
                                                stdin=subprocess.PIPE, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, text=True)
            state['sampler'].stdin.write(SAMPLE + '\n')
            state['sampler'].stdin.close()

        run = run_k6(f'g4-{method}-{rps}', 'k6/scripts/payment-only-steps.js', f'{d}/load',
                     [f'ORDERS_FILE=/k6/loadtest/r134/out/g4/{method}-{rps}-{i}/orders.json', f'TARGET_RPS={rps}', f'HOLD_S={HOLD}', f'RAMP_S={RAMP}',
                      f'MAX_VUS={rps * 2}'], before_attempt=before_attempt)
        t0 = time.time()
        while lag() > 0 and time.time() - t0 < 300:
            time.sleep(2)
        time.sleep(4)
        # 표본 세션을 DB 에서 끊는다 - psql 이 끝나면서 파일을 마저 쓴다
        psql("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE application_name='g4sample'", db='postgres')
        time.sleep(1)
        state['sampler'].kill()
        samples = [l.split() for l in sh('docker exec db cat /tmp/g4-sample.txt', check=False).splitlines()]
        samples = [s for s in samples if len(s) == 4]
        waits = [int(s[1]) for s in samples]
        prod_waits = [int(s[2]) for s in samples]
        gap = [int(s[3]) for s in samples]
        ids = ','.join(f"'{o['orderId']}'" for o in json.load(open(f'{d}/orders.json'))['orders'])
        done = int(psql(f"SELECT count(*) FROM payment WHERE status='DONE' AND order_id IN ({ids})"))
        row = {'method': method, 'rps': rps, 'run': i, 'start_ms': run['start_ms'], 'end_ms': run['end_ms'], 'start_utc': run['start_utc'],
               'end_utc': run['end_utc'], 'confirm': run['custom']['endpoints']['confirm'], 'done': done,
               'stock_decrease': state['stock0'] - int(psql(f"SELECT stock FROM product WHERE id='{P}'")),
               'product_row_updates': updates() - state['updates'], 'samples': len(samples),
               'sample_span_s': round(float(samples[-1][0]) - float(samples[0][0]), 1) if samples else None,
               'lock_wait_max': max(waits, default=None), 'lock_wait_mean': round(sum(waits) / len(waits), 2) if waits else None,
               'product_lock_wait_max': max(prod_waits, default=None), 'unapplied_qty_max': max(gap, default=None),
               'drain_s': round(time.time() - t0), 'dropped': run['custom']['dropped_iterations'], 'max_vus': rps * 2,
               'accepted_202': run['custom']['accepted_202']}
        ledger = psql(f"SELECT count(*), coalesce(percentile_cont(0.5) WITHIN GROUP (ORDER BY extract(epoch FROM l.applied_at - l.created_at)), 0), "
                      f"coalesce(max(extract(epoch FROM l.applied_at - l.created_at)), 0), count(DISTINCT l.applied_at) "
                      f"FROM stock_ledger l JOIN payment p ON p.id = l.payment_id WHERE l.product_id='{P}' AND p.order_id IN ({ids})").split('|')
        row.update(ledger_rows=int(ledger[0]), apply_delay_p50_ms=round(float(ledger[1]) * 1000), apply_delay_max_ms=round(float(ledger[2]) * 1000),
                   apply_batches=int(ledger[3]), stock_mode=psql(f"SELECT stock_mode FROM product WHERE id='{P}'"))
        if method == 'ledger':  # 원장 경로를 탔는지 - DB 모드로 넘어간 실행은 버린다
            assert row['stock_mode'] == 'REDIS' and row['apply_batches'] < row['ledger_rows'] / 3, row
        else:
            assert row['ledger_rows'] == 0, row
        save('g4', row)
        annotate('G4', run['start_ms'], run['end_ms'], f'{"조건부 UPDATE" if method == "update" else "원장"} 초당 {rps}건 ({i}회)')
        print(json.dumps(row), flush=True)
finally:
    psql(f"UPDATE product SET flash_sale=true WHERE id='{P}'")
    wm.reset()
