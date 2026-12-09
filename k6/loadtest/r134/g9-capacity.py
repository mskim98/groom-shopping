#!/usr/bin/env python3
"""G9 SLO 안의 최대 처리량(Ruling R134-60) - 사용: R134_SERVERS=N g9-capacity.py [조건 ...]   조건: before l1-only l1-l2 (기본 셋 다)
초당 2000 · 3000 · 4000 · 5000 · 6000, 조건마다 단계당 1회(g9.py: 초기화 · 20초 예열 · 60초). 처음 실패한 단계에서 그 조건을 멈춘다
통과 = p95 <= 200 ms 이고 (드롭 + 2xx 아닌 응답(503 포함)) <= 시도한 요청 수(보낸 요청 + 드롭)의 1 %
부하 생성기 한계 표시: k6 CPU 평균 >= cpuset 5-6(2코어 = 200%)의 90% · VU 상한 1000 도달(드롭 발생)"""
import json
import subprocess
import sys

from stack import *

AFTER = os.environ.get('R134_AFTER_IMAGE', 'groom-backend:after-fix')
CONDS = {'before': ('groom-backend:before-c649fde', ''), 'l1-only': (AFTER, 'PRODUCT_CACHE_L2_ENABLED=false'), 'l1-l2': (AFTER, '')}
STEPS = (2000, 3000, 4000, 5000, 6000)

for cond in sys.argv[1:] or list(CONDS):
    image, env = CONDS[cond]
    for rate in STEPS:
        r = subprocess.run([sys.executable, '-u', os.path.join(HERE, 'g9.py'), cond, image, '-', '1'], capture_output=True, text=True,
                           env=dict(os.environ, G9_SET=f'slo{N}', G9_RATE=str(rate), G9_ENV=env))
        rows = [l for l in r.stdout.splitlines() if l.startswith('{"label"')]
        if r.returncode not in (0, 5) or not rows:
            raise RuntimeError(f'{cond} {rate} exit {r.returncode}\n{r.stderr[-3000:]}')
        row = json.loads(rows[-1])
        attempted = row['requests_total'] + row['dropped']
        failed = (row['dropped'] + row['bad']) / attempted
        ok = row['p95_ms'] <= 200 and failed <= 0.01
        k6_cpu = row['cpu']['k6']['avg']
        print(json.dumps({'cond': cond, 'rate': rate, 'pass': ok, 'failed_share': round(failed, 4), 'k6_cpu_limited': k6_cpu >= 180, 'vu_cap_hit': row['dropped'] > 0, 'memory_limit': r.returncode == 5,
                          **{k: row[k] for k in ('rps', 'dropped', 'bad', 'p95_ms', 'p99_ms', 'db_calls', 'requests_total')}, 'scrape_missed': row.get('scrape_missed'),
                          'cpu': {k: v['avg'] for k, v in row['cpu'].items()}, 'vm': row['vm']}), flush=True)
        if not ok or r.returncode == 5:
            break
print('ALLDONE', flush=True)
