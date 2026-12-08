#!/usr/bin/env python3
"""r134 측정 도구 - k6 컨테이너 실행 · DB 지표 내보내기 · 주석 · 대시보드 생성 · 패널 PNG

usage:
  r134.py exporter                         DB 조회 값을 :9399/metrics 로 낸다(2초마다)
  r134.py k6 <label> <script> <outdir> [KEY=VALUE ...]
        k6 를 cpuset 5-6 컨테이너로 돌린다. 호스트 소음 · OOM 이 있으면 종료 코드 3/4, 결과는 <outdir>/ (summary.json · run.json · k6.log)
  r134.py annotate <tag> <from_ms> <to_ms> <text>
  r134.py dash                             panels.py 의 목록으로 대시보드 JSON 을 쓴다
  r134.py render <panelId> <from_ms> <to_ms> <png>
  r134.py q <promql> <from_ms> <to_ms> [step_s]   범위 조회 결과를 JSON 으로
"""
import base64
import json
import os
import statistics
import subprocess
import sys
import threading
import time
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, '..', '..', '..'))
sys.path.insert(0, os.path.join(ROOT, 'k6', 'loadtest'))
GRAFANA = 'http://localhost:3030'
PROM = 'http://localhost:9090'
BACKENDS = [f'r119-measure-backend{i}-1' for i in range(1, int(os.environ.get('R134_SERVERS', '2')) + 1)]
DB = os.environ.get('R134_DB', 'shop_seed_1m')

# 이름 -> SQL(값 한 칸, 또는 label|값 여러 줄)
SQL = {
    'outbox_pending': "SELECT count(*) FROM payment_outbox WHERE status='PENDING'",
    'outbox_rows': "SELECT status, count(*) FROM payment_outbox GROUP BY 1",
    'payment_rows': "SELECT status, count(*) FROM payment WHERE updated_at > now() AT TIME ZONE 'Asia/Seoul' - interval '1 hour' GROUP BY 1",
    'compensation_rows': "SELECT status, count(*) FROM payment_compensation GROUP BY 1",
    'lock_wait_sessions': "SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND wait_event_type='Lock'",
    'active_sessions': "SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND state<>'idle' AND pid<>pg_backend_pid()",
    'stock_unapplied_qty': "SELECT coalesce(max(s),0) FROM (SELECT sum(qty) s FROM stock_ledger WHERE NOT applied GROUP BY product_id) x",
    # 승인 요청 표시를 단 채 PENDING 인 결제(대사 작업이 볼 대상)
    'pending_marker': "SELECT count(*) FROM payment WHERE status='PENDING' AND requested_at IS NOT NULL",
    'coupon_issued_rows': "SELECT c.id, count(i.id) FROM coupon c LEFT JOIN coupon_issue i ON i.coupon_id=c.id WHERE c.name='r134 measure coupon' GROUP BY 1",
}


def psql(sql, db=None):
    return subprocess.run(['docker', 'exec', 'db', 'psql', '-U', 'dev', '-d', db or DB, '-X', '-At', '-F', '|', '-c', sql],
                          capture_output=True, text=True, timeout=20)


def heap_lines():
    """힙 덤프 분석 결과(out/g9-heap.jsonl 의 상품 최다 첫 회차)를 retained 상위 객체 지표로 낸다 - MAT 값을 Grafana 패널로 그리기 위한 것"""
    path = os.path.join(HERE, 'out', 'g9-heap.jsonl')
    if not os.path.exists(path):
        return []
    rows = [json.loads(l) for l in open(path)]
    best = max(rows, key=lambda r: r['entries'])
    out = []
    for d in best['dominators'][:8]:
        name = d['Class Name'].split(' @')[0].replace('class ', '').split('.')[-1].replace('"', '')
        if name == 'ProductDetailCache':
            name = 'ProductDetailCache (L1 캐시)'
        out.append(f'r134_heap_retained_bytes{{object="{name}"}} {d["Retained Heap"]}')
    return out


def g1_lines():
    """G1 대조 결과(out/g1.jsonl)의 조건별 중앙값 - 도입 전 · 후를 한 패널에 그리기 위한 지표.
    leftover_pg_orders 가 없는 after 3회차는 앞 시도의 미완 결제가 섞인 옛 실행이라 뺀다"""
    path = os.path.join(HERE, 'out', 'g1.jsonl')
    if not os.path.exists(path):
        return []
    rows = [json.loads(l) for l in open(path)]
    out = []
    for cond, label in (('before', '도입 전(재구성)'), ('after', '도입 후')):
        got = [r for r in rows if r['cond'] == cond and not (cond == 'after' and r['run'] == 3 and 'leftover_pg_orders' not in r)]
        if len(got) < 2:
            continue
        for order, item, fn in (('1', '미완료 결제', lambda r: r['missing']),
                                ('2', '반영 안 된 재고 차감', lambda r: max(0, r['done'] - r['stock_decrease'])),
                                ('3', '중복 재고 차감', lambda r: max(0, r['stock_decrease'] - r['done']))):
            v = statistics.median(fn(r) for r in got)  # 2회면 두 값의 평균
            out.append(f'r134_g1_count{{order="{order}{cond[0]}",series="{item} · {label}"}} {v}')
    return out


# 지표가 없는 사건은 백엔드 로그 줄 수를 누적해 낸다(컨테이너를 다시 만들면 새 로그부터 이어 센다)
LOG_EVENTS = {'reconciled': '[PAYMENT_PENDING_RECORDED]', 'comp_success': '[PAYMENT_COMPENSATION_SUCCESS]',
              'comp_already': '[PAYMENT_COMPENSATION_ALREADY_CANCELED]', 'comp_batch_skip': '[PAYMENT_COMPENSATION_BATCH_SKIP]',
              'comp_batch_run': '[PAYMENT_COMPENSATION_BATCH] Retrying', 'consumer_skip': '[PAYMENT_APPROVED_SKIP]'}


def log_loop(counts):
    last = {c: time.time() for c in BACKENDS}
    while True:
        for c in BACKENDS:
            now = time.time()
            r = subprocess.run(['docker', 'logs', '--since', f'{last[c]:.6f}', '--until', f'{now:.6f}', c], capture_output=True, text=True,
                               errors='replace')
            if r.returncode == 0:
                text = r.stdout + r.stderr
                for name, pattern in LOG_EVENTS.items():
                    counts[name] += text.count(pattern)
                last[c] = now
        time.sleep(4)


def cpu_loop(state):
    """컨테이너 CPU(%, 100 = 코어 1개)를 docker stats 로 읽어 둔다 - 캐시 비교 캡처(G9)용"""
    names = {'db': 'db', 'redis': 'redis', 'r134-k6': 'k6', **{f'r119-measure-backend{i}-1': f'backend{i}' for i in range(1, 11)}}
    while True:
        r = subprocess.run(['docker', 'stats', '--no-stream', '--format', '{{.Name}} {{.CPUPerc}}'], capture_output=True, text=True)
        rows = [line.split() for line in r.stdout.splitlines()]
        state['cpu'] = [f'r134_container_cpu_percent{{label="{names[n]}"}} {p.rstrip("%")}' for n, p in rows if n in names]
        time.sleep(1)


def exporter():
    state = {'body': '', 'cpu': []}
    threading.Thread(target=cpu_loop, args=(state,), daemon=True).start()
    counts = {name: 0 for name in LOG_EVENTS}
    threading.Thread(target=log_loop, args=(counts,), daemon=True).start()

    def loop():
        # 한 번의 psql 로 모두 읽는다 - 첫 칸이 지표 이름
        union = ' UNION ALL '.join(
            f"SELECT '{n}', {'l::text' if 'GROUP BY' in s and n.endswith('rows') else chr(39) * 2}, v::text FROM "
            + (f"({s}) t(l, v)" if n.endswith('rows') else f"({s}) t(v)")
            for n, s in SQL.items())
        while True:
            t0 = time.time()
            try:
                r = psql(union)
                lines = []
                for row in r.stdout.splitlines():
                    name, label, value = row.split('|')
                    lines.append(f'r134_{name}{{label="{label}"}} {value}')
                lines += [f'r134_log_total{{label="{k}"}} {v}' for k, v in counts.items()]
                state['body'] = '\n'.join(lines + heap_lines() + g1_lines()) + '\n'
                if r.returncode:
                    print(r.stderr.strip(), file=sys.stderr)
                    state['body'] = ''
            except Exception as e:  # DB 가 내려간 장애 주입 구간
                print(e, file=sys.stderr)
                state['body'] = ''
            time.sleep(max(0.1, 2 - (time.time() - t0)))

    class H(BaseHTTPRequestHandler):
        def do_GET(self):
            self.send_response(200)
            self.send_header('Content-Type', 'text/plain; version=0.0.4')
            self.end_headers()
            self.wfile.write((state['body'] + ''.join(line + '\n' for line in state['cpu'])).encode())

        def log_message(self, *a):
            pass

    threading.Thread(target=loop, daemon=True).start()
    ThreadingHTTPServer(('0.0.0.0', 9399), H).serve_forever()


def host_busy(path):
    from hostnoise import noisy
    subprocess.run(f"top -l 2 -s 3 -o cpu -n 12 -stats pid,cpu,command | awk '/^PID/{{n++}} n==2' > '{path}'", shell=True)
    return noisy(path, 30.0, any_one=True, skip_first=False)


def k6(label, script, outdir, extra):
    from hostnoise import noisy
    os.makedirs(outdir, exist_ok=True)
    for attempt in range(6):
        busy = host_busy(os.path.join(outdir, 'host-before.txt'))
        if not busy:
            break
        print('host busy before start:', busy, file=sys.stderr)
        time.sleep(20)
    else:
        sys.exit(3)
    top = subprocess.Popen(['top', '-l', '100000', '-s', '5', '-o', 'cpu', '-n', '12', '-stats', 'pid,cpu,command'],
                           stdout=open(os.path.join(outdir, 'host-top.txt'), 'w'), stderr=subprocess.DEVNULL)
    envs = ['-e', 'BASE_URL=http://nginx/api/v1', '-e', 'SUMMARY_FILE=/out/custom-summary.json']
    for kv in extra:
        envs += ['-e', kv]
    cmd = ['docker', 'run', '--rm', '--name', 'r134-k6', '--cpuset-cpus', '5-6', '--user', 'root',
           '--network', 'r119-measure_app-network',
           '-v', f'{ROOT}/k6:/k6:ro', '-v', f'{os.path.abspath(outdir)}:/out',
           '-e', 'K6_PROMETHEUS_RW_SERVER_URL=http://prometheus:9090/api/v1/write',
           '-e', 'K6_PROMETHEUS_RW_TREND_STATS=p(50),p(95),p(99)',
           '-e', 'K6_PROMETHEUS_RW_PUSH_INTERVAL=2s',
           '-w', '/out', 'grafana/k6', 'run', '--quiet', '--no-usage-report', '-o', 'experimental-prometheus-rw',
           '--tag', f'cond={label}', '--summary-export', '/out/summary.json'] + envs + ['/k6/' + script.removeprefix('k6/')]
    start = int(time.time() * 1000)
    with open(os.path.join(outdir, 'k6.log'), 'w') as log:
        code = subprocess.run(cmd, stdout=log, stderr=subprocess.STDOUT).returncode
    end = int(time.time() * 1000)
    top.terminate()
    top.wait()
    noise = noisy(os.path.join(outdir, 'host-top.txt'))
    oom = [c for c in BACKENDS + ['db', 'kafka', 'redis', 'nginx']
           if subprocess.run(['docker', 'inspect', '-f', '{{.State.OOMKilled}}', c], capture_output=True, text=True).stdout.strip() == 'true']
    images = {c: subprocess.run(['docker', 'inspect', '-f', '{{.Image}}', c], capture_output=True, text=True).stdout.strip()[:19] for c in BACKENDS}
    run = {'label': label, 'script': script, 'env': extra, 'start_ms': start, 'end_ms': end, 'k6_exit': code,
           'host_noise': noise, 'oom': oom, 'images': images,
           'start_utc': time.strftime('%H:%M:%SZ', time.gmtime(start / 1000)), 'end_utc': time.strftime('%H:%M:%SZ', time.gmtime(end / 1000))}
    json.dump(run, open(os.path.join(outdir, 'run.json'), 'w'), indent=1)
    print(json.dumps(run))
    if noise:
        sys.exit(3)
    if oom:
        sys.exit(4)


def api(path, body=None, method=None):
    req = urllib.request.Request(GRAFANA + path, data=json.dumps(body).encode() if body is not None else None, method=method)
    req.add_header('Authorization', 'Basic ' + base64.b64encode(b'admin:admin').decode())
    req.add_header('Content-Type', 'application/json')
    with urllib.request.urlopen(req, timeout=120) as r:
        return r.read()


def annotate(tag, start, end, text):
    print(api('/api/annotations', {'dashboardUID': 'r134-measure', 'time': int(start), 'timeEnd': int(end), 'tags': ['r134', tag], 'text': text}).decode())


def render(panel, start, end, png):
    q = urllib.parse.urlencode({'orgId': 1, 'panelId': panel, 'from': start, 'to': end, 'width': 1200, 'height': 500, 'tz': 'UTC', 'timeout': 90})
    data = api('/render/d-solo/r134-measure/r134?' + q)
    open(png, 'wb').write(data)
    print(png, len(data))


def dash(only=None):
    """only = 구간 표시 태그 하나 - 한 장 렌더(d-solo)는 패널별 거르기를 따르지 않아, 캡처 때는 그 태그만 둔 대시보드를 쓴다"""
    from panels import ANNOTATIONS, PANELS
    panels = []
    for pid, p in PANELS.items():
        targets = [{'refId': chr(65 + i), 'expr': expr, 'legendFormat': legend, 'datasource': {'type': 'prometheus', 'uid': 'prometheus'}}
                   for i, (expr, legend) in enumerate(p['q'])]
        if p.get('type') == 'bargauge':
            panels.append({
                'id': pid, 'type': 'bargauge', 'title': p['title'], 'datasource': {'type': 'prometheus', 'uid': 'prometheus'},
                'gridPos': {'x': 0, 'y': pid * 10, 'w': 24, 'h': 10}, 'targets': [dict(t, instant=True, range=False) for t in targets],
                'fieldConfig': {'defaults': {'unit': p.get('unit', 'short'), 'min': 0, 'color': {'mode': 'fixed', 'fixedColor': 'blue'}},
                                'overrides': []},
                'options': {'orientation': 'horizontal', 'displayMode': 'basic', 'showUnfilled': False, 'namePlacement': 'left',
                            'reduceOptions': {'calcs': ['lastNotNull'], 'values': False}},
            })
            continue
        panels.append({
            'id': pid, 'type': 'timeseries', 'title': p['title'], 'datasource': {'type': 'prometheus', 'uid': 'prometheus'},
            'gridPos': {'x': 0, 'y': pid * 10, 'w': 24, 'h': 10}, 'targets': targets, 'interval': p.get('interval', '2s'),
            'fieldConfig': {'defaults': {'unit': p.get('unit', 'short'), 'min': 0, 'custom': {
                'lineWidth': 2, 'fillOpacity': 8, 'showPoints': p.get('points', 'never'), 'spanNulls': p.get('span', 4000),
                'drawStyle': 'line'}}, 'overrides': []},
            'options': {'legend': {'showLegend': p.get('legend', True), 'displayMode': 'table', 'placement': 'bottom', 'calcs': p.get('calcs', ['max'])},
                        'tooltip': {'mode': 'multi'}},
        })
    d = {'uid': 'r134-measure', 'title': 'r134 측정', 'schemaVersion': 39, 'version': 1, 'timezone': 'utc', 'panels': panels,
         # 구간 표시는 패널마다 자기 묶음의 것만 - 묶음 태그로 거르고 패널 번호에 묶는다
         'annotations': {'list': [{'builtIn': 1, 'datasource': {'type': 'grafana', 'uid': '-- Grafana --'}, 'enable': False, 'hide': True,
                                   'name': 'Annotations & Alerts', 'type': 'dashboard'}] + [{'datasource': {'type': 'grafana', 'uid': '-- Grafana --'}, 'enable': True, 'hide': True, 'iconColor': 'orange',
                                   'name': tag, 'target': {'type': 'tags', 'tags': [tag], 'matchAny': False, 'limit': 500},
                                   'filter': {'exclude': False, 'ids': ids}} for tag, ids in ANNOTATIONS if only in (None, tag)]}}
    out = os.path.join(ROOT, 'monitoring/grafana/provisioning/dashboards/r134-measure.json')
    json.dump(d, open(out, 'w'), ensure_ascii=False, indent=1)
    print(out, len(panels))


def query(expr, start, end, step='2'):
    q = urllib.parse.urlencode({'query': expr, 'start': int(start) / 1000, 'end': int(end) / 1000, 'step': step})
    with urllib.request.urlopen(PROM + '/api/v1/query_range?' + q, timeout=60) as r:
        res = json.load(r)['data']['result']
    out = []
    for s in res:
        vals = [float(v) for _, v in s['values'] if v != 'NaN']
        if vals:
            vs = sorted(vals)
            out.append({'metric': s['metric'], 'n': len(vals), 'min': vs[0], 'med': vs[len(vs) // 2], 'max': vs[-1],
                        'first': vals[0], 'last': vals[-1]})
    print(json.dumps(out))


if __name__ == '__main__':
    a = sys.argv[1:]
    if not a:
        print(__doc__)
        sys.exit(2)
    sys.path.insert(0, HERE)
    cmd, rest = a[0], a[1:]
    if cmd == 'exporter':
        exporter()
    elif cmd == 'k6':
        k6(rest[0], rest[1], rest[2], rest[3:])
    elif cmd == 'annotate':
        annotate(*rest)
    elif cmd == 'dash':
        dash(*rest)
    elif cmd == 'render':
        render(*rest)
    elif cmd == 'q':
        query(*rest)
    else:
        sys.exit(__doc__)
