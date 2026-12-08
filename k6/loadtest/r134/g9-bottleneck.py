#!/usr/bin/env python3
"""요청이 어디서 기다리는지(Ruling R134-36) - 사용: g9-bottleneck.py   out/g9b.jsonl 의 clean · q30 회차(4,000/s)마다
부하 구간(시작 +15초 ~ 끝 -3초, CPU 평균과 같은 구간)의 서버별 연결 풀 · 요청 처리 시간(Prometheus, 2초 간격)과 DB 세션 대기(out/g9b/pgwait.tsv, 1초 간격)를 모아
out/g9b-wait.jsonl 에 쓴다. 대기 표본이 구간을 90% 이상 덮지 못하면 db 는 None"""
import collections
import json
import urllib.parse
import urllib.request

from stack import *

PROM = 'http://localhost:9090/api/v1/query_range?'
URI = 'uri="/v1/product/{id}"'


def series(query, start, end):
    url = PROM + urllib.parse.urlencode({'query': query, 'start': start, 'end': end, 'step': 2})
    out = {}
    for r in json.load(urllib.request.urlopen(url, timeout=20))['data']['result']:
        out[r['metric']['instance'].split(':')[0]] = [float(v) for _, v in r['values']]
    return out


def gauge(name, start, end, selector=''):
    return {i: {'avg': round(sum(v) / len(v), 1), 'max': max(v), 'n': len(v)} for i, v in series(f'{name}{{job="measure-backend"{selector}}}', start, end).items()}


def mean_ms(name, start, end, selector=''):
    """구간의 평균 시간 = 합계 증가 / 횟수 증가. 횟수 증가도 함께"""
    job = f'job="measure-backend"{selector}'
    total_s = series(f'sum by (instance) ({name}_sum{{{job}}})', start, end)
    count = series(f'sum by (instance) ({name}_count{{{job}}})', start, end)
    out = {}
    for i, c in count.items():
        n = c[-1] - c[0]
        if n > 0:
            out[i] = {'mean_ms': round((total_s[i][-1] - total_s[i][0]) / n * 1000, 3), 'count': int(n)}
    return out


def db_waits(start_ms, end_ms):
    samples, rows = 0, collections.Counter()
    for line in open(f'{OUT}/g9b/pgwait.tsv'):
        p = line.rstrip('\n').split('\t')
        if len(p) != 5 or not start_ms <= int(p[0]) <= end_ms:
            continue
        if p[1] == '_sample':
            samples += 1
        else:
            rows[(p[1], p[2], p[3])] += int(p[4])
    if samples < (end_ms - start_ms) / 1000 * 0.9:
        return None
    by_type = collections.Counter()
    for (state, kind, _), n in rows.items():
        by_type[f'{state}/{kind}'] += n
    return {'samples': samples, 'avg_sessions': {k: round(v / samples, 1) for k, v in by_type.most_common()},
            'top_events': {f'{s}/{k}/{e}': round(v / samples, 1) for (s, k, e), v in rows.most_common(6)}}


out = open(f'{OUT}/g9b-wait.jsonl', 'w')
for line in open(f'{OUT}/g9b.jsonl'):
    r = json.loads(line)
    if r.get('set') not in ('clean', 'q30', 'rev') or r.get('rate') != 4000:
        continue
    a_ms, b_ms = r['start_ms'] + 15_000, r['end_ms'] - 3_000
    a, b = a_ms / 1000, b_ms / 1000
    row = {'set': r['set'], 'label': r['label'], 'run': r['run'], 'start_utc': r['start_utc'], 'p95_ms': r['p95_ms'],
           'pool_max': gauge('hikaricp_connections_max', a, b), 'pool_active': gauge('hikaricp_connections_active', a, b),
           'pool_pending': gauge('hikaricp_connections_pending', a, b),
           'acquire': mean_ms('hikaricp_connections_acquire_seconds', a, b), 'held': mean_ms('hikaricp_connections_usage_seconds', a, b),
           'acquire_max_s': gauge('hikaricp_connections_acquire_seconds_max', a, b),
           'http': mean_ms('http_server_requests_seconds', a, b, ',' + URI), 'gc': mean_ms('jvm_gc_pause_seconds', a, b),
           'redis_cmd': mean_ms('lettuce_command_completion_seconds', a, b), 'tomcat_busy': gauge('tomcat_threads_busy_threads', a, b),
           'db': db_waits(a_ms, b_ms)}
    out.write(json.dumps(row) + '\n')
    print(json.dumps(row))
