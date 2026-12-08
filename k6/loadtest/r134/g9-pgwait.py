#!/usr/bin/env python3
"""DB 세션의 대기 표본(Ruling R134-36) - 사용: g9-pgwait.py   끌 때까지 1초마다 pg_stat_activity 를 떠서 out/g9b/pgwait.tsv 에 덧붙인다
열: 시각(epoch ms) · 상태(active | idle in transaction) · 대기 종류(없으면 CPU) · 대기 이벤트 · 세션 수. 표본마다 '_sample' 줄 1개(활성 0 인 시각도 센다)
postgres DB 에 붙으므로 작업 DB 를 지우고 다시 만드는 회차 초기화를 막지 않는다. 회차 구간은 g9-bottleneck.py 가 결과 행의 시각으로 자른다"""
import subprocess

from stack import *

SQL = """WITH s AS (SELECT state, coalesce(wait_event_type, 'CPU') t, coalesce(wait_event, '-') e, count(*) n FROM pg_stat_activity
  WHERE datname = '%s' AND backend_type = 'client backend' AND state IN ('active', 'idle in transaction') GROUP BY 1, 2, 3)
SELECT (extract(epoch FROM statement_timestamp()) * 1000)::bigint, * FROM (SELECT * FROM s UNION ALL SELECT '_sample', '-', '-', 0) x \\watch 1
""" % DB
os.makedirs(f'{OUT}/g9b', exist_ok=True)
p = subprocess.Popen(['docker', 'exec', '-i', 'db', 'psql', '-U', 'dev', '-d', 'postgres', '-X', '-At', '-F', '\t'], stdin=subprocess.PIPE,
                     stdout=open(f'{OUT}/g9b/pgwait.tsv', 'a'), text=True)
p.stdin.write(SQL)
p.stdin.close()
raise SystemExit(p.wait())
