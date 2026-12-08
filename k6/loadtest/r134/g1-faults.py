#!/usr/bin/env python3
"""G1 DLQ · 되감기 경로 장애 주입 - 사용: g1-faults.py [repeats(2)]  (도입 후 코드, 회차마다 DB 초기화)
parse  : JSON 이 아닌 레코드 1건 → 재시도 없이 DLQ
retry  : 초당 10건 확정 중에 paymentId 없는 레코드 1건(조회 단계에서 예외) → 1·2·4·8·16초 재시도 5회 뒤 DLQ
rewind : 컨슈머를 공유 키로 잠시 세워 100건을 쌓고, payment 테이블 이름을 바꾼 채(DB 읽기 실패) 풀어 db-ledger 회로 → 되감기 · 정지, 30초 뒤 복구"""
import json
import shutil
import subprocess
import sys
import threading
import time

import wm
from stack import *

repeats = int(sys.argv[1]) if len(sys.argv) > 1 else 2
NET = '--cpuset-cpus 5-6 --user root --network r119-measure_app-network'


def offsets(topic):
    out = sh(f'docker exec kafka kafka-get-offsets --bootstrap-server localhost:9093 --topic {topic} 2>/dev/null', check=False)
    return sum(int(line.rsplit(':', 1)[1]) for line in out.split() if line.startswith(topic + ':'))


def lag():
    out = sh('docker exec kafka kafka-consumer-groups --bootstrap-server localhost:9093 --describe --group payment-event-group 2>/dev/null', check=False)
    return sum(int(f[5]) for f in (l.split() for l in out.splitlines()) if len(f) > 5 and f[1] == 'payment-events' and f[5].isdigit())


def failures():
    m = scrape('spring_kafka_listener_seconds_count')
    return int(sum(v for (b, k), v in m.items() if 'payment-event-listener' in k and 'result="failure"' in k))


def produce(value):
    subprocess.run(['docker', 'exec', '-i', 'kafka', 'kafka-console-producer', '--bootstrap-server', 'localhost:9093', '--topic', 'payment-events',
                    '--property', 'parse.key=true', '--property', 'key.separator=|'], input=f'r134-inject|{value}\n', text=True, check=True,
                   capture_output=True)


def k6(script, d, args):
    env = ''.join(f' -e {a}' for a in args)
    sh(f'docker run --rm {NET} -v "{ROOT}/k6:/k6:ro" -v "{d}:/out" -w /out grafana/k6 run --quiet --no-usage-report '
       f'-e BASE_URL=http://nginx/api/v1 -e SUMMARY_FILE=/out/custom-summary.json{env} /k6/scripts/{script}')


def prepare(d, n):
    shutil.rmtree(d, ignore_errors=True)
    os.makedirs(d)
    k6('payment-only-prepare.js', d, [f'ORDERS_COUNT={n}', 'ORDERS_FILE=/out/orders.json'])


def confirm(d, rps, hold):
    rel = os.path.relpath(f'{d}/orders.json', f'{ROOT}/k6')
    k6('payment-only-steps.js', d, [f'ORDERS_FILE=/k6/{rel}', f'TARGET_RPS={rps}', f'HOLD_S={hold}', 'RAMP_S=2', 'MAX_VUS=200'])


def count(d, status):
    ids = ','.join(f"'{o['orderId']}'" for o in json.load(open(f'{d}/orders.json'))['orders'])
    return int(psql(f"SELECT count(*) FROM payment WHERE status='{status}' AND order_id IN ({ids})"))


def wait(cond, limit, step=1):
    t0 = time.time()
    while not cond():
        if time.time() - t0 > limit:
            return None
        time.sleep(step)
    return round(time.time() - t0, 1)


for i in range(1, repeats + 1):
    reset_db()
    backends(os.environ.get('R134_AFTER_IMAGE', 'groom-backend:after-fix'), [], tag='g1f')
    time.sleep(20)  # 시드의 미발행 Outbox 가 소비된 뒤에 시작한다
    wm.reset()
    wm.stub('confirm', 200, 300)
    start = now_ms()
    time.sleep(8)
    # parse
    d0, f0, t = offsets('payment-events-dlq'), failures(), now_ms()
    produce('this-is-not-json')
    secs = wait(lambda: offsets('payment-events-dlq') > d0, 60)
    time.sleep(5)
    parse = {'dlq': offsets('payment-events-dlq') - d0, 'failed_deliveries': failures() - f0, 'seconds_to_dlq': secs}
    annotate('G1F', t, now_ms(), f'JSON 아닌 레코드 1건 ({i}회)')
    # retry
    d = f'{OUT}/g1f/retry-{i}'
    prepare(d, 10 * 62 + 50)
    d0, f0 = offsets('payment-events-dlq'), failures()
    load = threading.Thread(target=confirm, args=(d, 10, 60))
    load.start()
    time.sleep(12)
    event = json.loads(psql('SELECT payload FROM payment_outbox ORDER BY created_at DESC LIMIT 1'))
    event['paymentId'] = None
    t = now_ms()
    produce(json.dumps(event, ensure_ascii=False))
    secs = wait(lambda: offsets('payment-events-dlq') > d0, 120)
    annotate('G1F', t, now_ms(), f'조회 불가 레코드 → 재시도 5회 → DLQ ({i}회)')
    load.join()
    wait(lambda: lag() == 0, 120)
    time.sleep(5)
    done = count(d, 'DONE')
    ready = count(d, 'READY')
    retry = {'dlq': offsets('payment-events-dlq') - d0, 'failed_deliveries': failures() - f0, 'seconds_to_dlq': secs,
             'load_done': done, 'load_ready': ready}
    # rewind
    d = f'{OUT}/g1f/rewind-{i}'
    prepare(d, 100 + 30)
    redis(f'set cb:db-ledger:open_until {now_ms() + 600000} PX 600000')
    time.sleep(3)
    d0, f0 = offsets('payment-events-dlq'), failures()
    since = int(time.time())
    confirm(d, 10, 10)
    time.sleep(3)
    held = lag()
    ready_held = count(d, 'READY')
    psql('ALTER TABLE payment RENAME TO payment_r134_hidden')
    t = now_ms()
    try:
        redis('del cb:db-ledger:open_until')
        time.sleep(30)
        lag_in_fault = lag()
        dlq_in_fault = offsets('payment-events-dlq') - d0
    finally:
        psql('ALTER TABLE payment_r134_hidden RENAME TO payment')
    restored = now_ms()
    annotate('G1F', t, restored, f'payment 테이블 읽기 실패 30초 ({i}회)')
    drain = wait(lambda: lag() == 0 and count(d, 'READY') == 0, 400, 2)
    time.sleep(5)
    logs = ''.join(sh(f'docker logs --since {since} {c} 2>&1 | grep -E "DB_LEDGER_CONSUMER_|CircuitBreaker .db-ledger|Seeking|Backoff .* exhausted" || true') for c in B)
    rewind = {'confirmed': 100 + 0, 'lag_held': held, 'ready_held': ready_held, 'lag_in_fault': lag_in_fault, 'dlq_in_fault': dlq_in_fault,
              'dlq': offsets('payment-events-dlq') - d0, 'failed_deliveries': failures() - f0, 'paused_logs': logs.count('DB_LEDGER_CONSUMER_PAUSED'),
              'resumed_logs': logs.count('DB_LEDGER_CONSUMER_RESUMED'), 'drain_s': drain, 'done': count(d, 'DONE'), 'ready': count(d, 'READY'),
              'failed': count(d, 'FAILED'), 'pending': count(d, 'PENDING')}
    row = {'run': i, 'start_ms': start, 'end_ms': now_ms(), 'parse': parse, 'retry': retry, 'rewind': rewind}
    save('g1-faults', row)
    print(json.dumps(row), flush=True)
    time.sleep(15)
redis('del cb:db-ledger:open_until')
wm.reset()
