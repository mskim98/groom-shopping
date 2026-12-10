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
WARM_S = os.environ.get('G9_WARM_S', '20')  # 예열 초(R134-63: 정상 상태 집합은 300)
suffix = ('' if RATE == '2000' else f'-{RATE}') + (f'-{SET}' if SET else '')
COUNTERS = ['l1_hit', 'l1_miss', 'l2_hit', 'l2_miss']


def snap():
    m = scrape('product_detail_cache_')
    s = {n: total(m, f'product_detail_cache_{n}_total') for n in COUNTERS}
    s['redis_cmds'] = int([l for l in redis('info stats').splitlines() if l.startswith('total_commands_processed')][0].split(':')[1])
    stats = dict(l.split(':', 1) for l in redis('info commandstats').split() if l.startswith('cmdstat_'))
    calls = lambda name: int(stats.get(f'cmdstat_{name}', 'calls=0,').split('calls=')[1].split(',')[0])
    s['redis_get'] = calls('get')
    # 스크립트 안의 명령도 total_commands_processed 에 잡힌다 - 왕복 수는 스크립트 호출 수와 따로 본다
    s['redis_script_calls'] = calls('eval') + calls('evalsha')
    s['redis_set'] = calls('set')
    s['db_calls'] = int(psql("SELECT coalesce(sum(calls),0) FROM pg_stat_statements WHERE dbid=(SELECT oid FROM pg_database WHERE datname=current_database()) AND query ILIKE '%product%'"))
    # 그중 수량 조회(재고 · 재고 모드)만 - 나머지가 본문 조회
    s['db_qty_calls'] = int(psql("SELECT coalesce(sum(calls),0) FROM pg_stat_statements WHERE dbid=(SELECT oid FROM pg_database WHERE datname=current_database()) AND query ILIKE 'SELECT stock, stock_mode FROM product%'"))
    # DB 버퍼(Ruling R134-37) - 이 DB 의 shared_buffers 적중 블록 · 밖에서 읽은 블록 · 임시 파일 수
    s['blks_hit'], s['blks_read'], s['temp_files'] = map(int, psql("SELECT blks_hit, blks_read, temp_files FROM pg_stat_database WHERE datname=current_database()").split('|'))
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


def outside_load():
    """바깥 부하(Ruling R134-32 뒤 조율자 지시) - 다른 세션의 grep -lIF · retire-clean 이 보이면 그 명령, 없으면 빈 목록. 이어서 CPU 30% 이상인 Docker 밖 프로세스"""
    named, busy = [], []
    for line in subprocess.run(['ps', '-Ao', 'pcpu=,command='], capture_output=True, text=True).stdout.splitlines():
        pct, cmd = line.strip().split(None, 1)
        if cmd.startswith('grep -lIF') or 'retire-clean' in cmd:
            named.append(cmd[:60])
        elif float(pct) >= 30 and 'Virtualization' not in cmd and 'com.docker.backend' not in cmd:
            busy.append((cmd.split(' -')[0].rsplit('/', 1)[-1][:40], float(pct)))
    return named, busy


def vm_memory():
    """Docker VM 의 남은 메모리 · 스왑 사용량 · 지금까지의 스왑 입출력 쪽수(컨테이너 안의 /proc 은 VM 값, Ruling R134-43)"""
    kv = {p[0]: int(p[1]) for p in (line.replace(':', ' ').split() for line in sh('docker exec db cat /proc/meminfo /proc/vmstat').splitlines())}
    return {'available_mb': kv['MemAvailable'] // 1024, 'swap_used_mb': (kv['SwapTotal'] - kv['SwapFree']) // 1024, 'pswpin': kv['pswpin'], 'pswpout': kv['pswpout']}


class CpuSampler(threading.Thread):
    """실행 동안 컨테이너 CPU(%, 100 = 코어 1개)를 docker stats 로 뜬다. mean(start_ms, end_ms) 은 램프 10초를 뺀 구간의 평균과 최댓값"""

    def __init__(self):
        super().__init__(daemon=True)
        self.samples, self.done, self.outside, self.host_busy = [], False, set(), {}
        self.vm = [vm_memory()]
        self.start()

    def run(self):
        while not self.done:
            r = subprocess.run(['docker', 'stats', '--no-stream', '--format', '{{.Name}} {{.CPUPerc}}'], capture_output=True, text=True)
            at = now_ms()
            self.vm.append(vm_memory())
            named, busy = outside_load()
            self.outside.update(named)
            for name, pct in busy:
                self.host_busy[name] = max(pct, self.host_busy.get(name, 0))
            for line in r.stdout.splitlines():
                name, pct = line.split()
                self.samples.append((at, name, float(pct.rstrip('%'))))
            time.sleep(2)

    def memory(self):
        a, z = self.vm[0], vm_memory()
        return {'available_min_mb': min(v['available_mb'] for v in self.vm + [z]), 'swap_used_start_mb': a['swap_used_mb'],
                'swap_used_max_mb': max(v['swap_used_mb'] for v in self.vm + [z]), 'swapin_pages': z['pswpin'] - a['pswpin'], 'swapout_pages': z['pswpout'] - a['pswpout']}

    def mean(self, start_ms, end_ms):
        self.done = True
        out = {}
        for short, name in [('db', 'db'), ('redis', 'redis'), ('k6', 'r134-k6')] + list(zip(NAMES, B)):
            v = [p for at, n, p in self.samples if n == name and start_ms + 15_000 <= at <= end_ms - 3_000]
            if v:
                out[short] = {'avg': round(sum(v) / len(v), 1), 'max': max(v), 'n': len(v)}
        return out


def heap_probe():
    """R134-75: 첫 서버에서 GC.run 뒤 살아 있는 힙(GC.heap_info 의 used)과 클래스별 객체(jmap -histo:live) - L1 크기별 힙 비용은 크기 사이의 차로 읽는다"""
    uid = sh(f"docker exec {B[0]} sh -c 'echo $(id -u):$(id -g)'").strip()
    out = sh(f"docker run --rm --pid=container:{B[0]} --cap-add SYS_PTRACE --user {uid} eclipse-temurin:25-jdk sh -c 'jcmd 1 GC.run > /dev/null; jcmd 1 GC.heap_info; jmap -histo:live 1'", check=False)
    used = re.search(r'garbage-first heap\s+total \d+K, used (\d+)K', out)
    classes = {}
    for line in out.splitlines():
        parts = line.split()
        if len(parts) >= 4 and parts[0].endswith(':') and parts[0][:-1].isdigit() and any(w in parts[3] for w in ('caffeine', 'ProductBody', 'ProductDetailCache', 'java.util.UUID', 'java.lang.String', '[B')):
            classes[parts[3]] = {'instances': int(parts[1]), 'bytes': int(parts[2])}
    total = re.search(r'^Total\s+(\d+)\s+(\d+)', out, re.M)
    return {'server': B[0], 'heap_used_after_gc_kb': int(used.group(1)) if used else None, 'histo_total_bytes': int(total.group(2)) if total else None, 'classes': classes}


first = int(os.environ.get('G9_FIRST', '1'))  # 회차 번호의 시작 - 조건을 번갈아 돌릴 때
for i in range(first, first + runs):
    # 회차마다 같은 출발점(R134-12) - 앞 회차가 채운 Redis L2 · JVM 이 다음 회차에 남지 않게
    if outside_load()[0]:
        sys.exit(f'바깥 부하가 있어 시작하지 않음: {outside_load()[0]}')
    reset_db()
    if os.environ.get('G9_COLD'):
        # 템플릿 복사가 데운 것까지 비운다 - DB 재시작(shared_buffers) 뒤 Docker VM 의 페이지 캐시 버리기. 순서를 바꾸면 복사가 다시 데운다
        sh("docker restart db && until docker exec db pg_isready -U dev -q; do sleep 1; done")
        sh("docker run --rm --privileged --pid=host alpine sh -c 'sync; echo 3 > /proc/sys/vm/drop_caches'")
        if NETEM_MS > 0:
            netem()  # db 컨테이너가 다시 떠 지연이 사라졌다
    img = backends(image, env, tag=label, COUPON_ISSUE_STRATEGY='stream')
    redis('flushall')
    empty = used_memory()
    run_k6(label + '-warmup', 'k6/scripts/product-detail-final.js', f'{OUT}/{BUNDLE}/{label}{suffix}-{i}-warmup', args + [f'HOLD_S={WARM_S}', 'RAMP_S=5'])
    time.sleep(8)
    before = {}
    cpu = CpuSampler()
    run = run_k6(label, 'k6/scripts/product-detail-final.js', f'{OUT}/{BUNDLE}/{label}{suffix}-{i}', args + ['HOLD_S=60', 'RAMP_S=5'],
                 before_attempt=lambda: before.update(snap()),
                 accept_noise=bool(os.environ.get('G9_ACCEPT_NOISE')))  # Ruling R134-41: 조용한 구간이 없을 때만, 표에 소음 표시
    after = snap()
    heap = heap_probe() if os.environ.get('G9_HEAP_PROBE') else None
    mem = cache_memory()
    d = {k: after[k] - before[k] for k in before}
    c = run['custom']
    row = {'label': label, 'rate': int(RATE), 'run': i, 'ttl_ms': ttl, 'image': img, 'start_ms': run['start_ms'], 'end_ms': run['end_ms'],
           'start_utc': run['start_utc'], 'end_utc': run['end_utc'],
           'rps': round(c['achieved_rps'], 1), 'p95_ms': round(c['p95_ms'], 2), 'p99_ms': round(c['p99_ms'], 2), 'bad': c['bad'],
           'dropped': c['dropped_iterations'], 'requests_total': run['k6']['metrics']['http_reqs']['count'], **d,
           'set': SET, 'warm_s': int(WARM_S), 'env': env, 'redis_used_memory_empty': empty, **mem, 'l1_entries': l1_entries(run['start_ms'], run['end_ms']), 'l1_heap': heap, 'cpu': cpu.mean(run['start_ms'], run['end_ms']),
           'outside_load': sorted(cpu.outside), 'host_busy': cpu.host_busy, 'host_noise': run.get('host_noise'), 'vm': cpu.memory(), 'containers': sorted(sh("docker ps --format '{{.Names}}'").split()), **stack_facts()}
    # 컨테이너가 "실행 중" 이어도 멈춘 서버가 있을 수 있다 - 구간 안에서 지표 수집(2초 간격)이 실패한 횟수를 서버마다 남긴다
    q = urllib.parse.urlencode({'query': f'count_over_time((up{{job="measure-backend"}} == 0)[{max(1, (run["end_ms"] - run["start_ms"]) // 1000)}s:2s])', 'time': run['end_ms'] / 1000})
    missed = json.load(urllib.request.urlopen('http://localhost:9090/api/v1/query?' + q, timeout=20))['data']['result']
    row['scrape_missed'] = {m['metric']['instance'].split(':')[0]: int(m['value'][1]) for m in missed if m['metric']['instance'].split(':')[0] in NAMES}
    save(BUNDLE, row)
    annotate('G9', run['start_ms'], run['end_ms'], f'{label} {i}회')
    print(json.dumps(row), flush=True)
    # 메모리 · 스왑은 값으로만 남기고 중단 규칙이 아니다(Ruling R134-53). 돌릴 수 없는 경우(서버가 죽거나 OOM · 재시작)만 종료 코드 5 - 실행 순서 스크립트가 다시 하지 않는다
    died = sh("docker inspect -f '{{.Name}} {{.State.Running}} {{.State.OOMKilled}} {{.RestartCount}}' " + ' '.join(B)).splitlines()
    died = [line for line in died if line.split()[1:] != ['true', 'false', '0']]
    if died:
        print(f"서버가 죽음 - 중단: {died}", file=sys.stderr)
        sys.exit(5)
    if row['outside_load']:
        sys.exit(f'바깥 부하가 실행 중에 나타남 - 이 회차는 세지 않음: {label} {i}')
