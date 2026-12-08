#!/usr/bin/env python3
"""G1 결제 부하 중 서버 강제 종료 10회 - 사용: g1.py <before|after> [runs]
before = 7f306dd(승인 뒤 한 트랜잭션에서 후속 처리), after = b66ebd4 + 지표(Outbox · Kafka · 멱등 컨슈머)
회차: 주문 7,300건 준비 → 초당 30건 x 240초 확정(PG 모의 300ms) 중 22초마다 서버를 번갈아 docker kill 후 3초 뒤 start(10회)
→ 정착 대기 → PG 승인 기록과 DB 를 대조. 누락 = PG 가 승인했는데 결제가 DONE 이 아닌 주문"""
import json
import shutil
import subprocess
import sys
import threading
import time

import wm
from stack import *

cond = sys.argv[1]
runs = int(sys.argv[2]) if len(sys.argv) > 2 else 2
before_cond = cond == 'before'
DB = 'shop_before7f' if before_cond else os.environ.get('R134_DB', 'shop_seed_1m')
# 도입 전 이미지는 7f306dd 에 상태 전이 PENDING -> DONE 한 줄을 더한 재구성본(Ruling R134-4) - 원본은 어떤 결제도 완료하지 못한다
IMAGE = 'groom-backend:before-7f306dd-p' if before_cond else os.environ.get('R134_AFTER_IMAGE', 'groom-backend:after-fix')
RPS, HOLD, KILLS, GAP, FIRST = int(os.environ.get('G1_RPS', '30')), int(os.environ.get('G1_HOLD', '240')), int(os.environ.get('G1_KILLS', '10')), 22, 25
ORDERS = RPS * (HOLD + 5) + 100
FIRST_RUN = int(os.environ.get('G1_FIRST_RUN', '1'))
FLASH = "id::text LIKE 'f1a50000-0000-4000-8000-%'"


def k6_plain(args, outdir):
    """측정 밖의 준비 실행 - 소음 검사 없이"""
    os.makedirs(outdir, exist_ok=True)
    env = ''.join(f' -e {a}' for a in args)
    sh(f'docker run --rm --name r134-prep --cpuset-cpus 5-6 --user root --network r119-measure_app-network -v "{ROOT}/k6:/k6:ro" '
       f'-v "{outdir}:/out" -w /out grafana/k6 run --quiet --no-usage-report -e BASE_URL=http://nginx/api/v1{env} /k6/scripts/payment-only-prepare.js')


def offsets(topic):
    out = sh(f'docker exec kafka kafka-get-offsets --bootstrap-server localhost:9093 --topic {topic} 2>/dev/null', check=False)
    return sum(int(line.rsplit(':', 1)[1]) for line in out.split() if line.startswith(topic + ':'))


def k6_running():
    return bool(sh("docker ps -q -f name='^r134-k6$'").strip())


def killer(stop, log):
    while not k6_running():
        if stop.wait(1):
            return
    t0 = time.time()
    for n in range(KILLS):
        if stop.wait(max(0, t0 + FIRST + n * GAP - time.time())):
            return
        c = B[n % 2]
        at = now_ms()
        sh(f'docker kill {c}')
        time.sleep(3)
        sh(f'docker start {c}')
        log.append({'kill': n + 1, 'server': c.split('-')[-2], 'ms': at})
        print(f'kill {n + 1} {c}', flush=True)


def stock():
    unapplied = '0' if before_cond else f'(SELECT coalesce(sum(CASE kind WHEN \'SALE\' THEN qty ELSE -qty END),0) FROM stock_ledger WHERE NOT applied)'
    return int(psql(f'SELECT (SELECT sum(stock) FROM product WHERE {FLASH}) - {unapplied}', DB))


def quiesce():
    """앞 시도 · 앞 회차의 미완 결제(승인 요청 표시) · Outbox 가 이번 회차의 건수에 섞이지 않게 비워질 때까지 - 4분간 안 줄면 그대로 둔다"""
    if before_cond:
        return
    t0, last, changed = time.time(), None, time.time()
    while time.time() - t0 < 900:
        left = int(psql("SELECT (SELECT count(*) FROM payment WHERE status='PENDING' AND requested_at IS NOT NULL)"
                        " + (SELECT count(*) FROM payment_outbox WHERE status='PENDING')", DB))
        if left != last:
            last, changed = left, time.time()
        if left == 0 or time.time() - changed > 240:
            break
        time.sleep(10)
    time.sleep(10)
    print(f'quiesce {round(time.time() - t0)}s left={left}', flush=True)


def in_list(ids):
    return ','.join(f"'{i}'" for i in ids)


def statuses(ids):
    out = psql(f'SELECT status, count(*) FROM payment WHERE order_id IN ({in_list(ids)}) GROUP BY 1', DB)
    return {l.split('|')[0]: int(l.split('|')[1]) for l in out.splitlines()}


env = dict(COUPON_ISSUE_STRATEGY='stream' if before_cond else 'kafka', R134_DB_URL=f'jdbc:postgresql://db:5432/{DB}')
# 도입 전 커밋은 S3 클라이언트를 만들 때 값이 비면 기동에 실패한다 - 이 흐름은 S3 를 부르지 않으므로 가짜 값
old_env = ['AWS_ACCESS_KEY=dummy-no-s3', 'AWS_SECRET_KEY=dummy-no-s3'] if before_cond else []
for i in range(FIRST_RUN, runs + 1):
    d = f'{OUT}/g1/{cond}-{i}'
    shutil.rmtree(d, ignore_errors=True)
    os.makedirs(d)
    state = {}

    def prepare():
        if 'thread' in state:
            state['stop'].set()
            state['thread'].join()
        # 시도마다 DB 를 템플릿에서 다시 만들고 백엔드를 새로 띄운다(Ruling R134-12 · R134-14)
        sh(f'bash k6/loadtest/reset-1m.sh {"reset-before7f" if before_cond else "reset"}')
        state['img'] = backends(IMAGE, old_env, tag=f'g1-{cond}', **env)
        wm.reset()
        quiesce()
        k6_plain([f'ORDERS_COUNT={ORDERS}', 'ORDERS_FILE=/out/orders.json'], d)
        wm.reset()
        wm.stub('confirm', 200, 300)
        state.update(stock0=stock(), kills=[], stop=threading.Event(), since=int(time.time()))
        if not before_cond:
            state.update(ev0=offsets('payment-events'), dlq0=offsets('payment-events-dlq'))
        state['thread'] = threading.Thread(target=killer, args=(state['stop'], state['kills']))
        state['thread'].start()

    run = run_k6(f'g1-{cond}', 'k6/scripts/payment-only-steps.js', f'{d}/load',
                 [f'ORDERS_FILE=/k6/loadtest/r134/out/g1/{cond}-{i}/orders.json', f'TARGET_RPS={RPS}', f'HOLD_S={HOLD}', 'RAMP_S=5', 'MAX_VUS=400'],
                 before_attempt=prepare, accept_noise=True)
    state['thread'].join()
    load_end = now_ms()
    wait_healthy()
    ids = [o['orderId'] for o in json.load(open(f'{d}/orders.json'))['orders']]
    approved = set()
    leftover = set()
    calls = 0
    mine = set(ids)
    for r in wm.requests():
        if r['url'] == '/v1/payments/confirm':
            order = json.loads(r['body'])['orderId']
            if order not in mine:  # 이번 회차 주문이 아닌 PG 호출(앞 시도의 대사 재요청)
                leftover.add(order)
                continue
            calls += 1
            if r['status'] == 200:
                approved.add(order)
    # 정착 대기 - 승인 표시 대사는 180초 뒤 30초 주기, 그래서 값이 안 바뀐 채 300초가 지나면 끝으로 본다
    t0, last, changed = time.time(), None, time.time()
    series = []
    while True:
        done = int(psql(f"SELECT count(*) FROM payment WHERE status='DONE' AND order_id IN ({in_list(approved)})", DB))
        left = len(approved) - done
        series.append([round(time.time() - t0), left])
        if left != last:
            last, changed = left, time.time()
        limit = 60 if before_cond else 300
        if left == 0 and time.time() - t0 > 30 or time.time() - changed > limit or time.time() - t0 > 900:
            break
        time.sleep(10)
    settled_s = round(time.time() - t0)
    time.sleep(10)
    st = statuses(ids)
    done_ids = psql(f"SELECT order_id FROM payment WHERE status='DONE' AND order_id IN ({in_list(ids)})", DB).split()
    k = run['custom']
    row = {'cond': cond, 'run': i, 'image': state['img'], 'host_noise': run.get('host_noise'), 'leftover_pg_orders': len(leftover), 'start_ms': run['start_ms'], 'load_end_ms': load_end, 'end_ms': now_ms(),
           'start_utc': run['start_utc'], 'end_utc': run['end_utc'], 'kills': len(state['kills']), 'kill_ms': [x['ms'] for x in state['kills']],
           'confirm_sent': k.get('endpoints', {}).get('confirm', {}), 'http_reqs': run['k6']['metrics']['http_reqs']['count'],
           'pg_calls': calls, 'pg_approved_orders': len(approved), 'done': len(done_ids), 'missing': len(approved - set(done_ids)),
           'done_not_approved': len(set(done_ids) - approved), 'payment_status': st, 'settle_s': settled_s, 'missing_series': series,
           'stock_decrease': state['stock0'] - stock(), 'cancel_calls': sum(1 for r in wm.requests() if r['url'].endswith('/cancel'))}
    row['stock_duplicate'] = row['stock_decrease'] - row['done']
    missing_status = approved - set(done_ids)
    row['missing_status'] = statuses(missing_status) if missing_status else {}
    if not before_cond:
        pay = f'(SELECT id FROM payment WHERE order_id IN ({in_list(ids)}))'
        row['outbox_rows'] = int(psql(f'SELECT count(*) FROM payment_outbox WHERE aggregate_id IN {pay}', DB))
        row['outbox_republish'] = int(psql(f'SELECT coalesce(sum(republish_count),0) FROM payment_outbox WHERE aggregate_id IN {pay}', DB))
        row['outbox_pending'] = int(psql(f"SELECT count(*) FROM payment_outbox WHERE status='PENDING'", DB))
        row['event_records'] = offsets('payment-events') - state['ev0']
        row['published_twice'] = row['event_records'] - row['outbox_rows']
        row['dlq'] = offsets('payment-events-dlq') - state['dlq0']
        comp = psql(f'SELECT status, count(*) FROM payment_compensation WHERE payment_id IN {pay} GROUP BY 1', DB)
        row['compensation'] = {l.split('|')[0]: int(l.split('|')[1]) for l in comp.splitlines()}
        row['consumer_skips'] = sum(int(sh(f"docker logs --since {state['since']} {c} 2>&1 | grep -c PAYMENT_APPROVED_SKIP", check=False).strip() or 0) for c in B)
    save('g1', row)
    annotate('G1', run['start_ms'], load_end, f'{"Outbox 도입 전" if before_cond else "Outbox 도입 후"} 부하 {i}회')
    for x in state['kills']:
        annotate('G1', x['ms'], x['ms'] + 3000, f"강제 종료 {x['kill']} ({x['server']})")
    print(json.dumps({k2: v for k2, v in row.items() if k2 not in ('missing_series', 'kill_ms')}), flush=True)
wm.reset()
