#!/usr/bin/env python3
"""L1 힙 점유 - 사용: heap.py <상품 수> [runs]
회차마다 서버 1 을 새로 띄워(L1 만료 1시간) GC 뒤 힙 → 상품 N 종을 한 번씩 읽어 L1 적재 → GC 뒤 힙 → 힙 덤프 → MAT 로 캐시 객체의 retained 크기"""
import csv
import io
import json
import os
import re
import shutil
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(HERE))
from stack import *

N = int(sys.argv[1])
runs = int(sys.argv[2]) if len(sys.argv) > 2 else 3
MAT = os.environ['MAT_HOME']
WORK = f'{OUT}/g9/heap'
os.makedirs(WORK, exist_ok=True)
ids = psql(f'SELECT id FROM product WHERE is_active ORDER BY md5(id::text) LIMIT {N}')
os.makedirs(f'{OUT}', exist_ok=True)
open(f'{OUT}/ids-heap.txt', 'w').write(ids + '\n')
C = 'r119-measure-backend1-1'


def jcmd(*args):
    return sh(f'docker exec -u app {C} /opt/jdk/bin/jcmd 1 ' + ' '.join(args))


def used_after_gc():
    jcmd('GC.run')
    time.sleep(3)
    jcmd('GC.run')
    time.sleep(3)
    text = jcmd('GC.heap_info')
    # G1(이 JVM 의 수집기): "garbage-first heap   total ...K, used 123456K" - 힙 전체
    return int(re.search(r'garbage-first heap.*?used (\d+)K', text).group(1)) * 1024


def instances(cls):
    """살아 있는 객체 수 - class_histogram 은 전체 GC 뒤에 센다"""
    m = re.search(r'^\s*\d+:\s+(\d+)\s+\d+\s+' + re.escape(cls) + r'(?:\s|$)', jcmd('GC.class_histogram'), re.M)
    return int(m.group(1)) if m else 0


def l1_miss():
    return int(sum(v for (b, k), v in scrape('product_detail_cache_l1_miss_total').items() if b == 'backend1'))


def mat(name, command):
    """MAT 질의 1개를 돌려 CSV 행 목록을 돌려준다. 네이티브 실행 파일(GTK 필요) 대신 equinox 런처를 java 로 직접 띄운다"""
    launcher = [f for f in os.listdir(f'{MAT}/plugins') if f.startswith('org.eclipse.equinox.launcher_')][0]
    shutil.rmtree(f'{WORK}/{name[:-6]}_Query', ignore_errors=True)
    r = subprocess.run(['docker', 'run', '--rm', '--name', 'r134-mat', '--cpuset-cpus', '5-6', '--user', 'root',
                        '-v', f'{MAT}:/mat', '-v', f'{WORK}:/dump', 'eclipse-temurin:21-jdk',
                        'java', '-Xmx1g', '-jar', f'/mat/plugins/{launcher}', '-consolelog', '-nosplash', '-application', 'org.eclipse.mat.api.parse',
                        f'/dump/{name}', f'-command={command}', '-format=csv', '-unzip', 'org.eclipse.mat.api:query'],
                       capture_output=True, text=True, timeout=900)
    open(f'{WORK}/mat-{name[:-6]}.log', 'a').write(r.stdout + r.stderr)
    found = [os.path.join(root, f) for root, _, files in os.walk(f'{WORK}/{name[:-6]}_Query') for f in files if f.endswith('.csv')]
    if not found:
        raise RuntimeError(f'MAT produced no csv, see {WORK}/mat-{name[:-6]}.log')
    text = open(found[0]).read()
    print(f'MAT {command[:40]} ->', text[:900], flush=True)
    return list(csv.DictReader(io.StringIO(text)))


def number(text):
    return int(re.sub(r'[^0-9]', '', text))


for i in range(1, runs + 1):
    backends('groom-backend:r134-jdk', ['PRODUCT_CACHE_L1_TTL_MS=3600000'], tag='heap', COUPON_ISSUE_STRATEGY='stream')
    redis('flushall')
    start = now_ms()
    time.sleep(40)  # 기동 직후의 변동이 지나가게 두고 그래프에 "적재 전" 구간을 남긴다
    before = used_after_gc()
    mid = now_ms()
    miss0 = {}
    run_k6(f'heap-{N}', 'k6/scripts/product-load-once.js', f'{WORK}/load-{N}-{i}', [f'PRODUCT_IDS_FILE=/k6/loadtest/r134/out/ids-heap.txt'],
           before_attempt=lambda: miss0.update(v=l1_miss()))
    loaded = l1_miss() - miss0['v']
    time.sleep(20)
    after = used_after_gc()
    entries = instances('groom.backend.infrastructure.cache.ProductBody')
    print(f'l1_miss_delta={loaded} ProductBody_instances={entries}', flush=True)
    if entries != N:
        raise RuntimeError(f'backend1 holds {entries} bodies, expected {N}')
    time.sleep(30)
    end = now_ms()
    dump = f'/tmp/l1-{N}-{i}.hprof'
    jcmd('GC.heap_dump', dump)
    # 힙 덤프에는 키 · 접속 정보가 들어 있다 - out/(커밋 안 함)에만 두고 분석 뒤 지운다
    name = f'l1-{N}-{i}.hprof'
    sh(f'docker cp {C}:{dump} {WORK}/{name} && docker exec -u app {C} rm {dump}')
    q = ('SELECT x.@retainedHeapSize AS total, x.bodies.@retainedHeapSize AS bodies, x.quantities.@retainedHeapSize AS quantities '
         'FROM groom.backend.infrastructure.cache.ProductDetailCache x')
    c = mat(name, f'oql "{q}"')[0]
    top = mat(name, 'dominator_tree')[:12]
    row = {'entries': N, 'run': i, 'l1_miss_delta': loaded, 'body_instances': entries, 'start_ms': start, 'loaded_ms': mid, 'end_ms': end,
           'heap_after_gc_before': before, 'heap_after_gc_after': after,
           'l1_total': number(c['total']), 'l1_bodies': number(c['bodies']), 'l1_quantities': number(c['quantities']), 'dominators': top}
    os.remove(f'{WORK}/{name}')
    save('g9-heap', row)
    annotate('G9', start, mid, f'L1 비움 ({i}회)')
    annotate('G9', mid, end, f'L1 {N:,}종 적재 뒤 ({i}회)')
    print(json.dumps({k: v for k, v in row.items() if k != 'dominators'}), flush=True)
