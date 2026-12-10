#!/usr/bin/env python3
"""G9 배포 직후(Ruling R134-49 · 51) - 사용: R134_SERVERS=N g9-postdeploy.py <l1-only|l1-l2> <회차>
부하(초당 4000, Zipf) 중 k6 시작 40초 뒤 서버 N대를 한꺼번에 docker restart(순차 교체가 아님). 구간 셋:
  steady = 재시작 직전 20초 · down = 재시작 명령 → 전 서버 health UP · after = 그 뒤 60초
응답 시간 · 오류 = nginx 접근 로그(초 단위, 응답이 끝난 시각), DB 조회 = pg_stat_statements 의 product 조회 증가, 못 보낸 요청 = k6 dropped_iterations 누계(Prometheus)
호스트 소음이면 회차 전체가 실패로 끝난다 - 재시작 시점이 어긋나므로 안에서 다시 돌리지 않는다"""
import calendar
import json
import sys
import threading
import time
import urllib.parse
import urllib.request

from stack import *

label, index = sys.argv[1], int(sys.argv[2])
env = {'l1-only': ['PRODUCT_CACHE_L2_ENABLED=false'], 'l1-l2': []}[label] + os.environ.get('G9_ENV', '').split()  # R134-75: 새 설정(크기 · 합치기)은 G9_ENV 로
IMAGE = os.environ.get('R134_AFTER_IMAGE', 'groom-backend:after-fix')
COND = f'pd-{label}-{N}-{index}'
args = ['PRODUCT_IDS_FILE=/k6/loadtest/r134/out/ids-1m.txt', 'DIST=zipf', 'RATE=4000', 'MAX_VUS=1000']
marks, samples, failure, done = {}, [], [], threading.Event()


def db_calls():
    return now_ms(), int(psql("SELECT coalesce(sum(calls),0) FROM pg_stat_statements WHERE dbid=(SELECT oid FROM pg_database WHERE datname=current_database()) AND query ILIKE '%product%'"))


def vm():
    kv = {p[0]: int(p[1]) for p in (line.replace(':', ' ').split() for line in sh('docker exec db cat /proc/meminfo /proc/vmstat').splitlines())}
    return kv['MemAvailable'] // 1024, kv['pswpout']


def ips():
    return sorted(sh("docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' " + ' '.join(B)).split())


def watch_memory():
    while not done.is_set():
        samples.append(vm())
        done.wait(5)


def deploy():
    try:
        while not sh('docker ps -q -f name=^r134-k6$').strip():
            time.sleep(1)
        time.sleep(20)
        marks['steady'] = db_calls()
        time.sleep(20)
        marks['restart'] = db_calls()
        before = ips()
        threads = [threading.Thread(target=sh, args=(f'docker restart {c}',)) for c in B]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        # 다시 뜬 서버의 주소가 바뀌면 nginx 는 옛 주소로 보낸다 - 그때만 설정을 다시 읽는다
        marks['nginx_reloaded'] = ips() != before
        if marks['nginx_reloaded']:
            sh('docker exec nginx nginx -s reload')
        wait_healthy()
        marks['healthy'] = db_calls()
        time.sleep(60)
        marks['after'] = db_calls()
    except Exception as e:  # 부하를 도는 스레드가 알 수 있게 남긴다
        failure.append(repr(e))


def dropped(at_ms):
    q = urllib.parse.urlencode({'query': f'sum(k6_dropped_iterations_total{{cond="{COND}"}})', 'time': at_ms / 1000})
    r = json.load(urllib.request.urlopen('http://localhost:9090/api/v1/query?' + q, timeout=20))['data']['result']
    return int(float(r[0]['value'][1])) if r else 0


def p95(values):
    return round(sorted(values)[max(0, int(len(values) * 0.95 + 0.999) - 1)] * 1000, 1) if values else None


def window(log, a, b):
    """a · b = (시각 ms, 그때까지의 DB 조회 수). 로그는 초 단위라 a 의 다음 초부터 b 의 앞 초까지"""
    lo, hi = a[0] // 1000 + 1, b[0] // 1000
    rows = [r for r in log if lo <= r[0] < hi]
    ok = [r for r in rows if r[1] == '200']
    secs = max(1, hi - lo)
    return {'seconds': secs, 'requests': len(rows), 'ok': len(ok), 'errors': len(rows) - len(ok), 'ok_per_s': round(len(ok) / secs, 1),
            'p95_ms': p95([r[2] for r in rows]), 'p95_ok_ms': p95([r[2] for r in ok]),
            'db_calls': b[1] - a[1], 'db_per_ok': round((b[1] - a[1]) / len(ok), 3) if ok else None, 'dropped': dropped(b[0]) - dropped(a[0])}


reset_db()
img = backends(IMAGE, env, tag=label, COUPON_ISSUE_STRATEGY='stream')
redis('flushall')
run_k6(COND + '-warmup', 'k6/scripts/product-detail-final.js', f'{OUT}/g9b/{COND}-warmup', args + [f"HOLD_S={os.environ.get('G9_WARM_S', '20')}", 'RAMP_S=5'], tries=1)  # R134-76: 새 설정은 5분(G9_WARM_S=300)
time.sleep(8)
swap0 = vm()[1]
threading.Thread(target=watch_memory, daemon=True).start()
worker = threading.Thread(target=deploy, daemon=True)
run = run_k6(COND, 'k6/scripts/product-detail-final.js', f'{OUT}/g9b/{COND}', args + ['HOLD_S=420', 'RAMP_S=5'], tries=1, before_attempt=worker.start)
worker.join(timeout=1)
done.set()
assert not failure and 'after' in marks, failure or '부하가 끝날 때까지 재시작 뒤 60초 구간을 채우지 못함'
assert marks['after'][0] < run['end_ms'], 'after 구간이 부하 밖으로 나감'
log = []
for line in sh('docker exec nginx cat /var/log/nginx/loadtest.access.log').splitlines():
    p = line.split()
    if len(p) >= 5 and p[2].startswith('/api/v1/product/'):
        log.append((calendar.timegm(time.strptime(p[0][:19], '%Y-%m-%dT%H:%M:%S')), p[3], float(p[4])))
h = marks['healthy'][0] // 1000 + 1
per10 = []
for k in range(6):
    rows = [r for r in log if h + 10 * k <= r[0] < h + 10 * (k + 1)]
    per10.append({'from_s': 10 * k, 'requests': len(rows), 'errors': sum(r[1] != '200' for r in rows), 'p95_ms': p95([r[2] for r in rows])})
c = run['custom']
row = {'label': label, 'run': index, 'image': img, 'start_utc': run['start_utc'], 'end_utc': run['end_utc'], 'start_ms': run['start_ms'], 'end_ms': run['end_ms'],
       'restart_ms': marks['restart'][0], 'healthy_ms': marks['healthy'][0], 'down_s': round((marks['healthy'][0] - marks['restart'][0]) / 1000, 1),
       'nginx_reloaded': marks['nginx_reloaded'],
       'steady': window(log, marks['steady'], marks['restart']), 'down': window(log, marks['restart'], marks['healthy']), 'after': window(log, marks['healthy'], marks['after']),
       'after_per10s': per10, 'k6': {'dropped': c['dropped_iterations'], 'bad': c['bad']},
       'vm': {'available_min_mb': min(s[0] for s in samples), 'swapout_pages': vm()[1] - swap0}, 'host_noise': run.get('host_noise'), **stack_facts()}
save('g9b-postdeploy', row)
annotate('G9', marks['restart'][0], marks['healthy'][0], f'{label} {index}회 재시작')
print(json.dumps(row), flush=True)
