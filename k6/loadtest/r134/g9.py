#!/usr/bin/env python3
"""G9 상품 상세 2단 캐시 - 사용: g9.py <label> <image> <l1-ttl-ms|-> [runs]
회차마다 DB · Redis 를 초기화하고 백엔드를 새로 만든 뒤 20초 예열 실행(버림) 1회, 이어서 초당 G9_RATE(2000)건 60초 실행
기본(B): 상품 100만 id 전체에서 Zipf(s=1.0). 순위 → id 는 id 순 목록을 시드 134 로 한 번 섞은 것(out/ids-1m.txt, 없으면 만든다)
G9_DIST=a200 이면 예전 조건(A): ids-200.txt 의 200종 균등"""
import json
import random
import re
import subprocess
import sys
import threading
import time

from stack import *

label, image, ttl = sys.argv[1], sys.argv[2], sys.argv[3]
runs = int(sys.argv[4]) if len(sys.argv) > 4 else 2
env = [] if ttl == '-' else [f'PRODUCT_CACHE_L1_TTL_MS={ttl}']
env += os.environ.get('G9_ENV', '').split()  # 예: L1 만 = PRODUCT_CACHE_L2_ENABLED=false
# 쿠폰 발급 방식은 이 측정과 무관 - c649fde 에는 kafka 방식이 없어 모든 조건을 stream 으로 맞춘다
RATE = os.environ.get('G9_RATE', '2000')
BUNDLE = 'g9' if os.environ.get('G9_DIST') == 'a200' else 'g9b'
if BUNDLE == 'g9':
    args = ['PRODUCT_IDS_FILE=/k6/loadtest/r134/ids-200.txt']
else:
    path = f'{OUT}/ids-1m.txt'
    if not os.path.isfile(path):
        reset_db()
        ids = psql('SELECT id FROM product ORDER BY id').split()
        assert len(ids) == 1_000_000, len(ids)
        random.Random(134).shuffle(ids)
        open(path, 'w').write('\n'.join(ids))
    args = ['PRODUCT_IDS_FILE=/k6/loadtest/r134/out/ids-1m.txt', 'DIST=zipf']
args += [f'RATE={RATE}', 'MAX_VUS=1000']
SET = os.environ.get('G9_SET', '')
suffix = ('' if RATE == '2000' else f'-{RATE}') + (f'-{SET}' if SET else '')
NAMES = ['l1_hit', 'l1_miss', 'l2_hit', 'l2_miss']


def snap():
    m = scrape('product_detail_cache_')
    s = {n: total(m, f'product_detail_cache_{n}_total') for n in NAMES}
    s['redis_cmds'] = int([l for l in redis('info stats').splitlines() if l.startswith('total_commands_processed')][0].split(':')[1])
    stats = dict(l.split(':', 1) for l in redis('info commandstats').split() if l.startswith('cmdstat_'))
    s['redis_get'] = int(stats.get('cmdstat_get', 'calls=0,').split('calls=')[1].split(',')[0])
    s['db_calls'] = int(psql("SELECT coalesce(sum(calls),0) FROM pg_stat_statements WHERE dbid=(SELECT oid FROM pg_database WHERE datname=current_database()) AND query ILIKE '%product%'"))
    # 그중 수량 조회(재고 · 재고 모드)만 - 나머지가 본문 조회
    s['db_qty_calls'] = int(psql("SELECT coalesce(sum(calls),0) FROM pg_stat_statements WHERE dbid=(SELECT oid FROM pg_database WHERE datname=current_database()) AND query ILIKE 'SELECT stock, stock_mode FROM product%'"))
    return s


def used_memory():
    return int([l for l in redis('info memory').splitlines() if l.startswith('used_memory:')][0].split(':')[1])


def cache_memory():
    """Ruling R134-20: used_memory · product:* 키 수 · 종류별 표본(최대 500개)의 MEMORY USAGE 평균. 수량 키는 만료 10초라 실행 직후 남은 것만 센다"""
    kinds = {k: [] for k in ('body', 'ver', 'qty', 'vseq', 'other')}
    used = used_memory()
    for key in redis("--scan --pattern 'product:*' --count 1000").split():
        m = re.fullmatch(r'product:[0-9a-f-]{36}:(v\d+|ver|qty|vseq)', key)
        kind = 'other' if not m else 'body' if m.group(1)[1:].isdigit() else m.group(1)
        kinds[kind].append(key)
    out = {'redis_used_memory': used, 'redis_keys': {k: len(v) for k, v in kinds.items()}, 'redis_key_bytes': {}}
    for kind in ('qty', 'body', 'ver', 'vseq'):
        if not kinds[kind]:
            continue
        sample = random.sample(kinds[kind], min(500, len(kinds[kind])))
        sizes = [int(x) for x in sh("docker exec -i redis redis-cli <<'EOF'\n" + '\n'.join(f'MEMORY USAGE {k}' for k in sample) + '\nEOF').split()]
        if sizes:
            out['redis_key_bytes'][kind] = {'avg': round(sum(sizes) / len(sizes), 1), 'n': len(sizes)}
    return out


def l1_entries(start_ms, end_ms):
    """서버별 L1 항목 수(게이지) - 부하 구간의 마지막 값과 최댓값. 게이지가 없는 이미지(도입 전)는 빈 값"""
    url = (f'http://localhost:9090/api/v1/query_range?query=product_detail_cache_l1_entries&start={start_ms / 1000}&end={end_ms / 1000}&step=2')
    result = json.load(urllib.request.urlopen(url, timeout=10))['data']['result']
    return {f"{r['metric']['instance'].split(':')[0]}.{r['metric']['cache']}": {'end': int(float(r['values'][-1][1])), 'max': int(max(float(v) for _, v in r['values']))}
            for r in result}


class CpuSampler(threading.Thread):
    """실행 동안 컨테이너 CPU(%, 100 = 코어 1개)를 docker stats 로 뜬다. mean(start_ms, end_ms) 은 램프 10초를 뺀 구간의 평균과 최댓값"""

    def __init__(self):
        super().__init__(daemon=True)
        self.samples, self.done = [], False
        self.start()

    def run(self):
        while not self.done:
            r = subprocess.run(['docker', 'stats', '--no-stream', '--format', '{{.Name}} {{.CPUPerc}}'], capture_output=True, text=True)
            at = now_ms()
            for line in r.stdout.splitlines():
                name, pct = line.split()
                self.samples.append((at, name, float(pct.rstrip('%'))))
            time.sleep(2)

    def mean(self, start_ms, end_ms):
        self.done = True
        out = {}
        for short, name in (('db', 'db'), ('redis', 'redis'), ('k6', 'r134-k6'), ('backend1', B[0]), ('backend2', B[1])):
            v = [p for at, n, p in self.samples if n == name and start_ms + 15_000 <= at <= end_ms - 3_000]
            if v:
                out[short] = {'avg': round(sum(v) / len(v), 1), 'max': max(v), 'n': len(v)}
        return out


for i in range(1, runs + 1):
    # 회차마다 같은 출발점(R134-12) - 앞 회차가 채운 Redis L2 · JVM 이 다음 회차에 남지 않게
    reset_db()
    img = backends(image, env, tag=label, COUPON_ISSUE_STRATEGY='stream')
    redis('flushall')
    empty = used_memory()
    run_k6(label + '-warmup', 'k6/scripts/product-detail-final.js', f'{OUT}/{BUNDLE}/{label}{suffix}-{i}-warmup', args + ['HOLD_S=20', 'RAMP_S=5'])
    time.sleep(8)
    before = {}
    cpu = CpuSampler()
    run = run_k6(label, 'k6/scripts/product-detail-final.js', f'{OUT}/{BUNDLE}/{label}{suffix}-{i}', args + ['HOLD_S=60', 'RAMP_S=5'],
                 before_attempt=lambda: before.update(snap()))
    after = snap()
    mem = cache_memory()
    d = {k: after[k] - before[k] for k in before}
    c = run['custom']
    row = {'label': label, 'rate': int(RATE), 'run': i, 'ttl_ms': ttl, 'image': img, 'start_ms': run['start_ms'], 'end_ms': run['end_ms'],
           'start_utc': run['start_utc'], 'end_utc': run['end_utc'],
           'rps': round(c['achieved_rps'], 1), 'p95_ms': round(c['p95_ms'], 2), 'p99_ms': round(c['p99_ms'], 2), 'bad': c['bad'],
           'dropped': c['dropped_iterations'], 'requests_total': run['k6']['metrics']['http_reqs']['count'], **d,
           'set': SET, 'env': env, 'redis_used_memory_empty': empty, **mem, 'l1_entries': l1_entries(run['start_ms'], run['end_ms']), 'cpu': cpu.mean(run['start_ms'], run['end_ms'])}
    save(BUNDLE, row)
    annotate('G9', run['start_ms'], run['end_ms'], f'{label} {i}회')
    print(json.dumps(row), flush=True)
