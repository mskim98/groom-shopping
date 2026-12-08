#!/usr/bin/env python3
"""G9 통제 변인 정하기(Ruling R134-26) - 사용: g9-capacity.py [조건 ...]   조건: before l1-only l1-l2 (기본 셋 모두)
초당 1000 단위로 5000 까지 올리며(Ruling R134-28) 조건마다 단계당 1회(g9.py: 초기화 · 20초 예열 · 60초). 처음 실패한 단계에서 멈춘다
통과 = 실제 속도 >= 목표의 99% · 드롭 0 · 오류 0 · k6 CPU 평균 < cpuset 5-6(2코어, docker stats 200%)의 90%(= 180%)
통제 변인 = 모든 조건이 통과한 가장 큰 단계. 마지막 줄에 출력하고 out/g9-rate.txt 에 쓴다"""
import json
import subprocess
import sys

from stack import *

CONDS = {'before': ('groom-backend:before-c649fde', ''), 'l1-only': ('groom-backend:after-30s', 'PRODUCT_CACHE_L2_ENABLED=false'),
         'l1-l2': ('groom-backend:after-30s', '')}


def passed(row):
    return row['rps'] >= row['rate'] * 0.99 and row['dropped'] == 0 and row['bad'] == 0 and row['cpu']['k6']['avg'] < 180


best = {}
for cond in sys.argv[1:] or list(CONDS):
    image, extra = CONDS[cond]
    best[cond] = 0
    for rate in range(1000, 5001, 1000):  # 5,000/s 까지만(Ruling R134-28)
        r = subprocess.run([sys.executable, '-u', os.path.join(HERE, 'g9.py'), cond, image, '-', '1'], capture_output=True, text=True,
                           env=dict(os.environ, G9_SET='cap', G9_RATE=str(rate), G9_ENV=extra))
        if r.returncode:
            raise RuntimeError(f'{cond} {rate}\n{r.stderr[-3000:]}')
        row = json.loads([l for l in r.stdout.splitlines() if l.startswith('{"label"')][-1])
        ok = passed(row)
        print(json.dumps({'cond': cond, 'rate': rate, 'pass': ok, **{k: row[k] for k in ('rps', 'dropped', 'bad', 'p95_ms', 'p99_ms')},
                          'cpu': {k: v['avg'] for k, v in row['cpu'].items()}}), flush=True)
        if not ok:
            break
        best[cond] = rate
print(json.dumps({'best': best, 'controlled_rate': min(best.values())}), flush=True)
open(os.path.join(OUT, 'g9-rate.txt'), 'w').write(str(min(best.values())))
