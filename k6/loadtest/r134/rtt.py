#!/usr/bin/env python3
"""앱 쪽에서 본 DB · Redis 왕복 시간 측정(R134-60) - 사용: rtt.py   측정 네트워크에 일회용 컨테이너를 붙여 pgbench(SELECT 1 한 줄, 연결 1개)와 redis-benchmark(PING, 연결 1개)를 돌린다
출력: JSON 한 줄 {db_ms, redis_ms, netem_db, netem_redis}. 지연을 건 뒤 · 건 상태 그대로 측정 전에 한 번씩 돌려 기록한다"""
import json
import re

from stack import *

NET = 'r119-measure_app-network'
open(os.path.join(OUT, 'select1.sql'), 'w').write('SELECT 1;\n')
pg = sh(f"docker run --rm --network {NET} -v {OUT}/select1.sql:/select1.sql:ro -e PGPASSWORD=\"$(docker exec db printenv POSTGRES_PASSWORD)\" postgres:17-alpine pgbench -h db -U dev -d {DB} -n -f /select1.sql -c 1 -j 1 -T 10 2>&1")
db_ms = float(re.search(r'latency average = ([\d.]+) ms', pg).group(1))
rb = sh(f"docker run --rm --network {NET} redis:7 redis-benchmark -h redis -t ping -n 20000 -c 1 -q 2>&1")
rps = float(re.search(r'PING_INLINE: ([\d.]+) requests per second', rb).group(1))
state = netem_state() if os.path.exists('/dev/null') and sh(f'docker image ls -q {NETEM_IMAGE}').strip() else {}
print(json.dumps({'db_ms': round(db_ms, 3), 'redis_ms': round(1000 / rps, 3), 'netem_ms_env': NETEM_MS, 'netem_db': state.get('db'), 'netem_redis': state.get('redis')}))
