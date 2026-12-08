#!/usr/bin/env python3
"""G6 선착순 쿠폰 · G7 Redis 장애 - 사용:
 g67.py load [runs]        5,000 요청(초당 500 x 10초) · 수량 100
 g67.py cap [runs]         컨슈머를 세운 채 5만 건을 토픽에 쌓고 풀어 컨슈머 1개의 확정 속도 → 같은 레코드를 처음부터 다시 읽혀 중복 0 확인
 g67.py outage <split|shared> [runs]   3,000 요청(초당 100 x 30초) · 수량 1,000, 부하 5초 뒤 주 Redis 10초 정지. shared = 토큰도 주 Redis
 g67.py recover [runs]     500 요청 → Redis 를 비우고 재기동 → 1,500 요청 → 발급 = 수량 · 중복 0"""
import json
import subprocess
import sys
import threading
import time
import uuid

from stack import *

cmd = sys.argv[1]
BUNDLE = os.environ.get('G7_BUNDLE', 'g7')  # 수정 후 측정은 다른 이름으로 - 앞의 행을 덮거나 섞지 않게
TOPIC, GROUP, KB = 'coupon-issue-requests', 'coupon-issue-group', 'docker exec kafka {} --bootstrap-server localhost:9093'


def offsets(topic=TOPIC):
    out = sh(KB.format('kafka-get-offsets') + f' --topic {topic} 2>/dev/null', check=False)
    return sum(int(l.rsplit(':', 1)[1]) for l in out.split() if l.startswith(topic + ':'))


def lag():
    out = sh(KB.format('kafka-consumer-groups') + f' --describe --group {GROUP} 2>/dev/null', check=False)
    return sum(int(f[5]) for f in (l.split() for l in out.splitlines()) if len(f) > 5 and f[1] == TOPIC and f[5].isdigit())


def one(sql):
    return int(psql(sql).splitlines()[0])


def new_coupon(qty, name='r134 measure coupon'):
    kst = "now() AT TIME ZONE 'Asia/Seoul'"
    return one(f"INSERT INTO coupon (id, name, description, quantity, amount, minimum_cost, is_active, type, expire_date, created_at, updated_at) "
               f"SELECT max(id) + 1, '{name}', 'r134', {qty}, 5000, 30000, true, 'DISCOUNT', ({kst})::date + 30, {kst}, {kst} FROM coupon RETURNING id")


def counts(cid):
    return {'rows': one(f'SELECT count(*) FROM coupon_issue WHERE coupon_id={cid}'),
            'distinct_users': one(f'SELECT count(DISTINCT user_id) FROM coupon_issue WHERE coupon_id={cid}'),
            'redis_issued_users': int(redis(f"scard coupon:{{{cid}}}:issued_users").strip() or 0),
            'redis_stock': redis(f"get coupon:{{{cid}}}:stock").strip()}


def wait(cond, limit, step=1):
    t0 = time.time()
    while not cond():
        if time.time() - t0 > limit:
            return None
        time.sleep(step)
    return round(time.time() - t0, 1)


def warmup(cid):
    """갓 띄운 JVM 이 첫 요청 묶음을 처리하는 시간이 값에 섞이지 않게 - 다른 쿠폰에 초당 200건 x 15초(집계에 쓰지 않는다)"""
    d = f'{OUT}/g67/warmup'
    os.makedirs(d, exist_ok=True)
    sh(f'docker run --rm --name r134-prep --cpuset-cpus 5-6 --user root --network r119-measure_app-network -v "{ROOT}/k6:/k6:ro" -v "{d}:/out" -w /out '
       f'grafana/k6 run --quiet --no-usage-report -e BASE_URL=http://nginx/api/v1 -e COUPON_ID={cid} -e RATE=200 -e DURATION_S=15 -e MAX_VUS=300 '
       f'-e SUMMARY_FILE=/out/summary.json /k6/scripts/coupon-issue-final.js')
    wait(lambda: lag() == 0, 120)


def boot(qty, token_host='redis-token', warm=True):
    reset_db()
    warm_cid = new_coupon(500, 'r134 warmup coupon') if warm else None
    cid = new_coupon(qty)
    img = backends(os.environ.get('G7_IMAGE', 'groom-backend:after'), [], tag='g67', TOKEN_REDIS_HOST=token_host, COUPON_ISSUE_STRATEGY='kafka')
    assert wait(lambda: redis(f"get coupon:{{{cid}}}:stock").strip() == str(qty), 60), 'redis stock not warmed'
    strategy = sh(f'docker exec {B[0]} printenv COUPON_ISSUE_STRATEGY').strip()
    assert strategy == 'kafka', strategy
    if warm:
        warmup(warm_cid)
    return cid, img


def issue(label, d, cid, rate, dur, before_attempt=None):
    return run_k6(label, 'k6/scripts/coupon-issue-final.js', d,
                  [f'COUPON_ID={cid}', f'RATE={rate}', f'DURATION_S={dur}', 'MAX_VUS=300', 'WARM_S=10', 'POLL_MAX_S=30'], tries=1 if before_attempt else 40,
                  before_attempt=before_attempt)


def accept_stats(run):
    m = run['k6']['metrics']['coupon_accept_ms']
    c = run['custom']
    return {'requests': c['requests'], 'accept_p50_ms': round(m['p(50)'], 1), 'accept_p95_ms': round(m['p(95)'], 1),
            'completion_p95_ms': c['completion_p95_ms'], 'results': {k: v for k, v in c['results'].items() if v}, 'dropped': c['dropped_iterations']}


def load(runs):
    for i in range(1, runs + 1):
        for attempt in range(20):
            cid, img = boot(100)
            o0, d0 = offsets(), offsets('coupon-issue-dlq')
            try:
                run = run_k6('g6-load', 'k6/scripts/coupon-issue-final.js', f'{OUT}/g67/load-{i}',
                             [f'COUPON_ID={cid}', 'RATE=500', 'DURATION_S=10', 'MAX_VUS=300', 'WARM_S=10'], tries=1)
                break
            except RuntimeError as e:  # 소음 - 새 쿠폰으로 다시
                print(e, file=sys.stderr, flush=True)
                time.sleep(20)
        wait(lambda: lag() == 0, 120)
        time.sleep(5)
        row = {'cmd': 'load', 'run': i, 'coupon': cid, 'image': img, 'start_ms': run['start_ms'], 'end_ms': run['end_ms'],
               'start_utc': run['start_utc'], 'end_utc': run['end_utc'], **accept_stats(run), 'published': offsets() - o0,
               'dlq': offsets('coupon-issue-dlq') - d0, **counts(cid)}
        save('g6', row)
        annotate('G6', run['start_ms'], run['end_ms'], f'쿠폰 5,000 요청 · 수량 100 ({i}회, 앞부분은 로그인 준비)')
        print(json.dumps(row), flush=True)


def cap(runs, n=50000):
    for i in range(1, runs + 1):
        cid, img = boot(n, warm=False)
        sh(f'docker stop {B[0]} {B[1]}')
        users = [int(u) for u in psql(f"SELECT id FROM users WHERE email LIKE 'seed_%' ORDER BY id LIMIT {n}").split()]
        records = ''.join(f'{cid}|' + json.dumps({'requestId': str(uuid.uuid4()), 'couponId': cid, 'userId': u}) + '\n' for u in users)
        since = time.strftime('%Y-%m-%dT%H:%M:%S.000', time.gmtime())
        o0, d0 = offsets(), offsets('coupon-issue-dlq')
        subprocess.run(['docker', 'exec', '-i', 'kafka', 'kafka-console-producer', '--bootstrap-server', 'localhost:9093', '--topic', TOPIC,
                        '--property', 'parse.key=true', '--property', 'key.separator=|'], input=records, text=True, check=True, capture_output=True)
        produced = offsets() - o0
        backlog = lag()
        start = now_ms()
        sh(f'docker start {B[0]} {B[1]}')
        assert wait(lambda: one(f'SELECT count(*) FROM coupon_issue WHERE coupon_id={cid}') >= n, 600), 'not drained'
        end = now_ms()
        span = float(psql(f'SELECT extract(epoch FROM max(created_at) - min(created_at)) FROM coupon_issue WHERE coupon_id={cid}'))
        first = {'produced': produced, 'lag_before_start': backlog, 'insert_span_s': round(span, 2), 'per_s': round(n / span), **counts(cid),
                 'dlq': offsets('coupon-issue-dlq') - d0}
        annotate('G6', start, end, f'컨슈머 정지 중 {n:,}건 적재 → 재개 ({i}회)')
        # 같은 레코드 다시 읽히기
        wait(lambda: lag() == 0, 120)
        wait_healthy()
        sh(f'docker stop {B[0]} {B[1]}')
        reset = sh(KB.format('kafka-consumer-groups') + f' --group {GROUP} --topic {TOPIC} --reset-offsets --to-datetime {since} --execute')
        again = lag()
        t2 = now_ms()
        sh(f'docker start {B[0]} {B[1]}')
        wait_healthy()
        drained = wait(lambda: lag() == 0, 600, 2)
        time.sleep(5)
        annotate('G6', t2, now_ms(), f'같은 레코드 다시 읽기 ({i}회)')
        row = {'cmd': 'cap', 'run': i, 'coupon': cid, 'image': img, 'start_ms': start, 'end_ms': now_ms(),
               'start_utc': time.strftime('%H:%M:%SZ', time.gmtime(start / 1000)), 'end_utc': time.strftime('%H:%M:%SZ', time.gmtime()), 'first': first,
               'replay': {'records_to_reread': again, 'drained_s': drained, **counts(cid), 'dlq_total_delta': offsets('coupon-issue-dlq') - d0}}
        save('g6', row)
        print(json.dumps(row), flush=True)


def nginx_rows(since_ms, until_ms):
    a, b = (time.strftime('%Y-%m-%dT%H:%M:%S', time.gmtime(t / 1000)) for t in (since_ms, until_ms))
    out = sh(f"docker exec nginx sh -c \"tail -n 200000 /var/log/nginx/loadtest.access.log | grep -F '/api/v1/coupon/'\"", check=False)
    return [l.split() for l in out.splitlines() if a <= l[:19] <= b]


def pct(v, p):
    v = sorted(v)
    return v[max(0, min(len(v) - 1, -(-p * len(v) // 100) - 1))] if v else None


def outage(mode, runs):
    for i in range(1, runs + 1):
        d = f'{OUT}/{BUNDLE}-runs/outage-{mode}-{i}'
        for attempt in range(20):
            sh('docker start redis', check=False)
            cid, img = boot(1000, 'redis-token' if mode == 'split' else 'redis')
            marks = {}

            def inject():
                if wait(lambda: os.path.exists(f'{d}/k6.log') and 'setup:' in open(f'{d}/k6.log').read() and os.path.getmtime(f'{d}/k6.log') > t_start, 600, 0.5) is None:
                    return
                time.sleep(15)  # 준비 10초(WARM_S) + 부하 5초 뒤 정지
                marks['o_stop'], marks['rows_stop'] = offsets(), one(f'SELECT count(*) FROM coupon_issue WHERE coupon_id={cid}')
                marks['stop'] = now_ms()
                sh('docker stop -t 0 redis')
                time.sleep(10)
                marks['o_start'], marks['rows_start'] = offsets(), one(f'SELECT count(*) FROM coupon_issue WHERE coupon_id={cid}')
                marks['lag_start'] = lag()
                sh('docker start redis')
                marks['start'] = now_ms()

            if os.path.exists(f'{d}/k6.log'):
                os.remove(f'{d}/k6.log')
            t_start, o0, d0 = time.time(), offsets(), offsets('coupon-issue-dlq')
            since = int(t_start)
            th = threading.Thread(target=inject)
            th.start()
            try:
                run = run_k6(f'g7-{mode}', 'k6/scripts/coupon-issue-final.js', d,
                             [f'COUPON_ID={cid}', 'RATE=100', 'DURATION_S=30', 'MAX_VUS=500', 'WARM_S=10'], tries=1)
                th.join()
                break
            except RuntimeError as e:
                print(e, file=sys.stderr, flush=True)
                th.join()
                sh('docker start redis', check=False)
                time.sleep(20)
        wait(lambda: lag() == 0, 120)
        time.sleep(10)
        rows = nginx_rows(run['start_ms'], run['end_ms'])
        posts = [r for r in rows if r[1] == 'POST']
        a, b = (time.strftime('%Y-%m-%dT%H:%M:%S', time.gmtime(marks[k] / 1000)) for k in ('stop', 'start'))
        inside = [r for r in posts if a <= r[0][:19] <= b]
        status = lambda rs: {s: sum(1 for r in rs if r[3] == s) for s in sorted({r[3] for r in rs})}
        logs = ''.join(sh(f'docker logs --since {since} {c} 2>&1 | grep -E "COUPON_REDIS_UNAVAILABLE_DB_FALLBACK|redis-coupon|COUPON_REDIS_CIRCUIT" || true') for c in B)
        row = {'cmd': 'outage', 'mode': mode, 'run': i, 'coupon': cid, 'image': img, 'start_ms': run['start_ms'], 'end_ms': run['end_ms'],
               'stop_ms': marks['stop'], 'restart_ms': marks['start'], 'start_utc': run['start_utc'], 'end_utc': run['end_utc'], **accept_stats(run),
               'published_total': offsets() - o0, 'published_during_stop': marks['o_start'] - marks['o_stop'], 'lag_at_restart': marks['lag_start'],
               'rows_added_during_stop': marks['rows_start'] - marks['rows_stop'], 'post_status_all': status(posts), 'post_status_during_stop': status(inside),
               'http_401_all': sum(1 for r in rows if r[3] == '401'),
               'during_stop_p95_ms': round(1000 * pct([float(r[4]) for r in inside], 95)) if inside else None,
               'during_stop_p50_ms': round(1000 * pct([float(r[4]) for r in inside], 50)) if inside else None,
               'fallback_log_lines': logs.count('COUPON_REDIS_UNAVAILABLE_DB_FALLBACK'), 'dlq': offsets('coupon-issue-dlq') - d0, **counts(cid)}
        save(BUNDLE, row)
        annotate('G7', run['start_ms'], run['end_ms'], f'쿠폰 부하 · 토큰 저장소 {"분리" if mode == "split" else "공용"} ({i}회)')
        annotate('G7', marks['stop'], marks['start'], f'주 Redis 정지 ({i}회, {mode})')
        print(json.dumps(row), flush=True)


def recover(runs):
    for i in range(1, runs + 1):
        cid, img = boot(1000)
        first = issue('g7-recover-a', f'{OUT}/{BUNDLE}-runs/recover-a-{i}', cid, 100, 5)
        wait(lambda: lag() == 0, 120)
        time.sleep(3)
        before = counts(cid)
        # 앱 재시작 회차는 앱을 먼저 세운다 - 떠 있는 앱의 5초 검사가 재시작 전에 키를 되살리면 부팅 복구를 잰 것이 아니다
        app_restart = os.environ.get('G7_APP_RESTART') == '1'
        if app_restart:
            sh(f'docker stop {B[0]} {B[1]}')
        redis('flushall')
        t = now_ms()
        sh('docker restart -t 0 redis')
        wait(lambda: sh('docker exec redis redis-cli ping', check=False).strip() == 'PONG', 60)
        app_start = None
        if app_restart:
            assert redis(f'get coupon:{{{cid}}}:stock') == '', 'key present before app start'
            app_start = time.time()
            sh(f'docker start {B[0]} {B[1]}')
        # 재고 키 복구는 부팅 때와 /actuator/health 호출 때만 돈다 - G7_HEALTH_POLL=1 이면 로드밸런서처럼 5초마다 두 서버의 health 를 부른다
        poll = os.environ.get('G7_HEALTH_POLL') == '1'

        def key_present():
            if poll:
                healthy('backend1')
                healthy('backend2')
            return redis(f'get coupon:{{{cid}}}:stock') != ''

        key_back = wait(key_present, 150, 5 if poll else 1)
        since_app_start = round(time.time() - app_start, 1) if app_start and key_back is not None else None
        if app_restart:
            wait_healthy()  # 키가 돌아온 시각을 잰 뒤에 - health 호출도 복구를 부른다
        after_restart = counts(cid)
        second = issue('g7-recover-b', f'{OUT}/{BUNDLE}-runs/recover-b-{i}', cid, 100, 15)
        wait(lambda: lag() == 0, 120)
        time.sleep(10)
        row = {'cmd': 'recover', 'health_poll': poll, 'app_restart': app_restart, 'key_back_since_app_start_s': since_app_start, 'run': i, 'coupon': cid, 'start_ms': first['start_ms'], 'end_ms': second['end_ms'], 'flush_ms': t,
               'start_utc': first['start_utc'], 'end_utc': second['end_utc'], 'before_flush': before, 'stock_key_back_s': key_back,
               'after_restart': after_restart, 'second': accept_stats(second), **counts(cid)}
        save(BUNDLE, row)
        annotate('G7', t, t + 3000, f'Redis 비우고 재기동 ({i}회)')
        print(json.dumps(row), flush=True)


runs = int(sys.argv[-1]) if sys.argv[-1].isdigit() else 2
try:
    {'load': load, 'cap': cap, 'recover': recover}[cmd](runs) if cmd != 'outage' else outage(sys.argv[2], runs)
finally:
    sh('docker start redis', check=False)
