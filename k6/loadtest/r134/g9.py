#!/usr/bin/env python3
"""G9 상품 상세 2단 캐시: 조건별 3회 - 사용: g9.py <label> <image> <l1-ttl-ms|-> [runs]
조건마다 백엔드를 새로 만들고 Redis 를 비운 뒤 20초 예열 실행(버림) 1회, 이어서 초당 2,000건 60초 실행을 runs 회"""
import json
import sys
import time

from stack import *

label, image, ttl = sys.argv[1], sys.argv[2], sys.argv[3]
runs = int(sys.argv[4]) if len(sys.argv) > 4 else 3
env = [] if ttl == '-' else [f'PRODUCT_CACHE_L1_TTL_MS={ttl}']
# 쿠폰 발급 방식은 이 측정과 무관 - c649fde 에는 kafka 방식이 없어 모든 조건을 stream 으로 맞춘다
img = backends(image, env, tag=label, COUPON_ISSUE_STRATEGY='stream')
redis('flushall')
args = ['PRODUCT_IDS_FILE=/k6/loadtest/r134/ids-200.txt', 'RATE=2000', 'MAX_VUS=1000']
run_k6(label + '-warmup', 'k6/scripts/product-detail-final.js', f'{OUT}/g9/{label}-warmup', args + ['HOLD_S=20', 'RAMP_S=5'])
NAMES = ['l1_hit', 'l1_miss', 'l2_hit', 'l2_miss']


def snap():
    m = scrape('product_detail_cache_')
    s = {n: total(m, f'product_detail_cache_{n}_total') for n in NAMES}
    s['redis_cmds'] = int([l for l in redis('info stats').splitlines() if l.startswith('total_commands_processed')][0].split(':')[1])
    stats = dict(l.split(':', 1) for l in redis('info commandstats').split() if l.startswith('cmdstat_'))
    s['redis_get'] = int(stats.get('cmdstat_get', 'calls=0,').split('calls=')[1].split(',')[0])
    s['db_calls'] = int(psql("SELECT coalesce(sum(calls),0) FROM pg_stat_statements WHERE dbid=(SELECT oid FROM pg_database WHERE datname=current_database()) AND query ILIKE '%product%'"))
    return s


for i in range(1, runs + 1):
    time.sleep(8)
    before = {}
    run = run_k6(label, 'k6/scripts/product-detail-final.js', f'{OUT}/g9/{label}-{i}', args + ['HOLD_S=60', 'RAMP_S=5'],
                 before_attempt=lambda: before.update(snap()))
    after = snap()
    d = {k: after[k] - before[k] for k in before}
    c = run['custom']
    row = {'label': label, 'run': i, 'ttl_ms': ttl, 'image': img, 'start_ms': run['start_ms'], 'end_ms': run['end_ms'],
           'start_utc': run['start_utc'], 'end_utc': run['end_utc'],
           'rps': round(c['achieved_rps'], 1), 'p95_ms': round(c['p95_ms'], 2), 'p99_ms': round(c['p99_ms'], 2), 'bad': c['bad'],
           'dropped': c['dropped_iterations'], 'requests_total': run['k6']['metrics']['http_reqs']['count'], **d}
    save('g9', row)
    annotate('G9', run['start_ms'], run['end_ms'], f'{label} {i}회')
    print(json.dumps(row), flush=True)
