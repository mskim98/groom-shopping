#!/usr/bin/env python3
"""G9 용량 단계(Ruling R134-49 · 51) - 사용: R134_SERVERS=N g9-capacity.py [조건 ...]   조건: before l1-l2 (기본 둘 다)
초당 4000, 통과하면 5000 까지만(Ruling R134-56), 조건마다 단계당 1회(g9.py: 초기화 · 20초 예열 · 60초). 처음 실패한 단계에서 그 조건을 멈춘다
통과 = 실제 속도 >= 목표의 99% · 드롭 0 · 오류 0. 부하 생성기 한계 표시: k6 CPU 평균 >= cpuset 5-6(2코어 = 200%)의 90% · VU 상한 1000 도달(드롭 발생)"""
import json
import subprocess
import sys

from stack import *

CONDS = {'before': 'groom-backend:before-c649fde', 'l1-l2': 'groom-backend:after-fix'}

for cond in sys.argv[1:] or list(CONDS):
    for rate in (4000, 5000):
        r = subprocess.run([sys.executable, '-u', os.path.join(HERE, 'g9.py'), cond, CONDS[cond], '-', '1'], capture_output=True, text=True,
                           env=dict(os.environ, G9_SET=f'cap{N}', G9_RATE=str(rate), G9_ENV=''))
        rows = [l for l in r.stdout.splitlines() if l.startswith('{"label"')]
        if r.returncode not in (0, 5) or not rows:
            raise RuntimeError(f'{cond} {rate} exit {r.returncode}\n{r.stderr[-3000:]}')
        row = json.loads(rows[-1])
        k6_cpu = row['cpu']['k6']['avg']
        ok = row['rps'] >= rate * 0.99 and row['dropped'] == 0 and row['bad'] == 0
        print(json.dumps({'cond': cond, 'rate': rate, 'pass': ok, 'k6_cpu_limited': k6_cpu >= 180, 'vu_cap_hit': row['dropped'] > 0, 'memory_limit': r.returncode == 5,
                          **{k: row[k] for k in ('rps', 'dropped', 'bad', 'p95_ms', 'p99_ms')}, 'cpu': {k: v['avg'] for k, v in row['cpu'].items()}, 'vm': row['vm']}), flush=True)
        if not ok or r.returncode == 5:
            break
print('ALLDONE', flush=True)
