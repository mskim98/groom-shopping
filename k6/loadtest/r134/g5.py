#!/usr/bin/env python3
"""G5 결제 장애 격리 - 사용: g5.py <circuit|bulkhead|share> <on|off|vt> [runs]
off = 서킷 · bulkhead · 서버 간 OPEN 공유를 설정으로 끈 구성(HTTP 풀도 늘려 숨은 상한을 없앤다). on · off 는 플랫폼 스레드(Tomcat 최대 200)
vt = 켠 구성 + 가상 스레드(앱 기본값) 참고 행"""
import json
import re
import sys
import time

import wm
from stack import *

scenario, mode = sys.argv[1], sys.argv[2]
runs = int(sys.argv[3]) if len(sys.argv) > 3 else 2
# COUNT_BASED 창에서는 minimumNumberOfCalls 가 창 크기로 잘리므로 창도 함께 키운다(Ruling R134-10)
OFF = ['RESILIENCE4J_CIRCUITBREAKER_INSTANCES_TOSS_MINIMUMNUMBEROFCALLS=100000',
       'RESILIENCE4J_CIRCUITBREAKER_INSTANCES_TOSS_SLIDINGWINDOWSIZE=100000',
       'RESILIENCE4J_BULKHEAD_INSTANCES_TOSS_MAXCONCURRENTCALLS=100000',
       'CIRCUIT_SHARED_NAMES=', 'HTTP_CLIENT_TOSS_MAX_TOTAL=1000', 'HTTP_CLIENT_TOSS_MAX_PER_ROUTE=1000']
# share 의 off 는 공유만 끈다(서킷은 켠 채) - 켬 · 끔의 차이가 공유 하나가 되도록
env = (['CIRCUIT_SHARED_NAMES='] if scenario == 'share' else OFF) if mode == 'off' else []
PRODUCT = psql("SELECT id FROM product WHERE is_active AND NOT flash_sale AND status='AVAILABLE' AND name LIKE 'Seed Product %' ORDER BY md5(id::text) DESC LIMIT 1")
psql(f"UPDATE product SET stock=1000000 WHERE id='{PRODUCT}'")
# bulkhead400 = 자리 대기 10초를 넘기는 부하(서버당 200건 동시 / 자리 60)에서 거절 수를 보기 위한 추가 조건
STUB = {'circuit': (500, 5000), 'bulkhead': (200, 5000), 'bulkhead400': (200, 5000), 'share': (500, 300)}[scenario]
LOAD = {'circuit': ['VUS=50', 'USERS=50', 'DURATION=60s'], 'bulkhead': ['VUS=200', 'USERS=200', 'DURATION=30s'],
        'bulkhead400': ['VUS=400', 'USERS=400', 'DURATION=30s']}


def snap():
    m = scrape('http_server_requests_seconds_count')
    s = {}
    for (b, k), v in m.items():
        if 'uri="/v1/payment/confirm"' in k:
            code = re.search(r'status="(\d+)"', k).group(1)
            s['http_' + code] = s.get('http_' + code, 0) + v
    c = scrape('resilience4j_circuitbreaker_')
    for (b, k), v in c.items():
        if 'name="toss"' not in k:
            continue
        if k.startswith('resilience4j_circuitbreaker_not_permitted_calls_total'):
            s['not_permitted'] = s.get('not_permitted', 0) + v
        if k.startswith('resilience4j_circuitbreaker_calls_seconds_count'):
            kind = re.search(r'kind="(\w+)"', k).group(1)
            s['cb_' + kind] = s.get('cb_' + kind, 0) + v
    return s


def peak(expr, start, end):
    import subprocess
    r = subprocess.run([sys.executable, 'r134.py', 'q', expr, str(start), str(end)], capture_output=True, text=True, cwd=HERE, check=True)
    res = json.loads(r.stdout)
    return max((x['max'] for x in res), default=None)


def low(expr, start, end):
    import subprocess
    r = subprocess.run([sys.executable, 'r134.py', 'q', expr, str(start), str(end)], capture_output=True, text=True, cwd=HERE, check=True)
    res = json.loads(r.stdout)
    return min((x['min'] for x in res), default=None)


for i in range(1, runs + 1):
    # 회차마다 백엔드를 새로 만들어 회로 상태 · 지표 · 스레드를 처음부터
    redis('del cb:toss:open_until')
    reset_db()
    psql(f"UPDATE product SET stock=1000000 WHERE id='{PRODUCT}'")
    img = backends(os.environ.get('R134_AFTER_IMAGE', 'groom-backend:after-fix'), env, tag=f'g5-{mode}', SPRING_THREADS_VIRTUAL_ENABLED='true' if mode == 'vt' else 'false')
    wm.reset()
    wm.stub('confirm', *STUB)
    before = {}
    label = f'{scenario}-{mode}' + os.environ.get('G5_SUFFIX', '')  # 확인 실행은 캡처의 계열에 섞이지 않게 다른 이름
    if scenario == 'share':
        def prepare():
            redis('del cb:toss:open_until')
            wm.call('/requests', method='DELETE')
        run = run_k6(label, 'k6/scripts/circuit-share-test.js', f'{OUT}/g5/{label}-{i}', [f'PRODUCT_ID={PRODUCT}'], before_attempt=prepare)
        calls = [r for r in wm.requests() if r['url'] == '/v1/payments/confirm']
        log = open(f'{OUT}/g5/{label}-{i}/k6.log').read()
        got = re.findall(r'server=(\d) status=(\d+) ms=(\d+)', log)
        second = [(int(s), int(ms)) for srv, s, ms in got if srv == '2']
        row = {'label': label, 'run': i, 'start_utc': run['start_utc'], 'end_utc': run['end_utc'],
               'pg_calls_from_s1': sum(1 for r in calls if '"s1_' in r['body']), 'pg_calls_from_s2': sum(1 for r in calls if '"s2_' in r['body']),
               's1_requests': sum(1 for srv, _, _ in got if srv == '1'), 's2_requests': len(second),
               's2_status': {str(k): sum(1 for s, _ in second if s == k) for k in {s for s, _ in second}},
               's2_median_ms': sorted(ms for _, ms in second)[len(second) // 2] if second else None}
    else:
        def prepare():
            wm.call('/requests', method='DELETE')
            before.clear()
            before.update(snap())
        run = run_k6(label, 'k6/scripts/circuit-breaker-test.js', f'{OUT}/g5/{label}-{i}', [f'HOT_PRODUCT_ID={PRODUCT}'] + LOAD[scenario],
                     before_attempt=prepare)
        after = snap()
        d = {k: after[k] - before.get(k, 0) for k in after}
        t = run['k6']['metrics']
        lat = t['confirm_latency']
        s, e = run['start_ms'], run['end_ms']
        row = {'label': label, 'run': i, 'start_ms': s, 'end_ms': e, 'start_utc': run['start_utc'], 'end_utc': run['end_utc'],
               'confirms': int(sum(v for k, v in d.items() if k.startswith('http_'))), **{k: int(v) for k, v in d.items()},
               'confirm_p50_ms': round(lat.get('med', 0), 1), 'confirm_p95_ms': round(lat.get('p(95)', 0), 1), 'confirm_max_ms': round(lat.get('max', 0), 1),
               'pg_calls': len([r for r in wm.requests() if r['url'] == '/v1/payments/confirm']),
               'tomcat_busy_max': peak('max by (instance) (tomcat_threads_busy_threads{job="measure-backend"})', s, e),
               'hikari_pending_max': peak('hikaricp_connections_pending{job="measure-backend"}', s, e),
               'bulkhead_in_use_max': peak('resilience4j_bulkhead_max_allowed_concurrent_calls{name="toss"} - resilience4j_bulkhead_available_concurrent_calls{name="toss"}', s, e)}
        if mode == 'off':  # 끔 설정이 먹지 않은 실행은 실패 처리(R134-10)
            assert row.get('not_permitted', 0) == 0 and row['pg_calls'] >= row['confirms'], row
        annotate('G5', s, e, f'{scenario} 격리 {dict(on="켬", off="끔", vt="켬 · 가상 스레드")[mode]} {i}회 (PG 5초 지연)')
    save('g5', row)
    print(json.dumps(row), flush=True)
    time.sleep(5)
wm.reset()
