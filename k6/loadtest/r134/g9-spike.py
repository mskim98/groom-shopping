#!/usr/bin/env python3
"""G9 몰림(spike) - 사용: g9-spike.py <label> <image> <l1-ttl-ms|-> [runs]. R134-75: 2분 Zipf → 2분 몰림(절반이 처음 보는 5개 상품) → 1분 Zipf, 10초 구간별 지표
(아래 설명은 g9.py 에서 가져온 것)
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
WARM_S = os.environ.get('G9_WARM_S', '300')  # 예열 초(R134-63: 정상 상태 집합은 300)
suffix = ('' if RATE == '2000' else f'-{RATE}') + (f'-{SET}' if SET else '')
COUNTERS = ['l1_hit', 'l1_miss', 'l2_hit', 'l2_miss', 'coalesced']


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



PRE_S, SPIKE_S, POST_S = int(os.environ.get('SPIKE_PRE_S', '120')), int(os.environ.get('SPIKE_S', '120')), int(os.environ.get('SPIKE_POST_S', '60'))
RAMP = 5
SPIKE_ARGS = ['PRODUCT_IDS_FILE=/k6/loadtest/r134/out/ids-1m.txt', f'RATE={RATE}', 'MAX_VUS=1000', f'SPIKE_PRE_S={PRE_S}', f'SPIKE_S={SPIKE_S}', f'SPIKE_POST_S={POST_S}', f'RAMP_S={RAMP}']
SPIKE_SET = os.environ.get('G9_SET', 'spike')
PERIOD_S = 5  # 지표 표본 간격 - 10초 구간은 누적 값을 선형 보간해 몰림 시작에 맞춘다


def sample():
    s = snap()
    s['t'] = time.time()
    s['heap_live'] = {b: v for (b, k), v in scrape('jvm_gc_live_data_size_bytes').items()}
    return s


class Sampler(threading.Thread):
    """실행 동안 PERIOD_S 마다 snap() 을 떠서 모은다. reset() 은 버려진 시도의 표본을 지우고 다시 시작"""

    def __init__(self):
        super().__init__(daemon=True)
        self.samples, self.done = [], False
        self.start()

    def reset(self):
        self.samples = []

    def run(self):
        while not self.done:
            t = time.time()
            try:
                self.samples.append(sample())
            except Exception as e:  # 한 번 못 떠도 실행은 계속 - 표본이 비면 구간이 비어 보인다
                print('표본 실패', e, file=sys.stderr, flush=True)
            time.sleep(max(0.0, PERIOD_S - (time.time() - t)))


def cum(samples, key, t):
    """누적 값(key)의 시각 t 에서의 값 - 앞뒤 표본 사이를 선형 보간. 범위 밖이면 가장자리 값"""
    if t <= samples[0]['t']:
        return samples[0][key]
    for a, b in zip(samples, samples[1:]):
        if a['t'] <= t <= b['t']:
            w = (t - a['t']) / (b['t'] - a['t']) if b['t'] > a['t'] else 0
            return a[key] + (b[key] - a[key]) * w
    return samples[-1][key]


def window(samples, t0, t1):
    d = {k: cum(samples, k, t1) - cum(samples, k, t0) for k in COUNTERS + ['redis_cmds', 'redis_script_calls', 'redis_get', 'redis_set', 'db_calls', 'db_qty_calls', 'blks_hit', 'blks_read']}
    req = d['l1_hit'] + d['l1_miss']
    sec = t1 - t0
    heap = [max(s['heap_live'].values()) / 1048576 for s in samples if t0 <= s['t'] <= t1 and s['heap_live']]
    return {'sec': round(sec, 1), 'requests': round(req), 'rps': round(req / sec, 1), 'l1_hit_pct': round(100 * d['l1_hit'] / req, 2) if req else None,
            'l2_hit_pct_of_l1_miss': round(100 * d['l2_hit'] / d['l1_miss'], 2) if d['l1_miss'] else None,
            'coalesced': round(d['coalesced']), 'redis_cmds_per_req': round(d['redis_cmds'] / req, 3) if req else None, 'redis_cmds_per_s': round(d['redis_cmds'] / sec, 1),
            'redis_script_per_req': round(d['redis_script_calls'] / req, 3) if req else None, 'db_per_req': round(d['db_calls'] / req, 4) if req else None,
            'db_calls': round(d['db_calls']), 'db_per_s': round(d['db_calls'] / sec, 1), 'heap_live_max_mb': round(max(heap), 1) if heap else None}


def analyse(samples, t0_phase):
    """t0_phase = 앞 구간 시작(램프 뒤, 초). 구간 · 10초 구간 · 흡수 시간 · 몰림 첫 10초의 초과분"""
    ends = {'pre': (t0_phase, t0_phase + PRE_S), 'spike': (t0_phase + PRE_S, t0_phase + PRE_S + SPIKE_S), 'post': (t0_phase + PRE_S + SPIKE_S, t0_phase + PRE_S + SPIKE_S + POST_S)}
    total = PRE_S + SPIKE_S + POST_S
    buckets = [window(samples, t0_phase + i, t0_phase + i + 10) for i in range(0, total, 10)]
    for i, b in enumerate(buckets):
        b['at_s'] = i * 10
    phases = {p: window(samples, a, z) for p, (a, z) in ends.items()}
    base = window(samples, ends['pre'][1] - 60, ends['pre'][1])
    spike_start = PRE_S
    absorb = None
    for b in buckets:
        if b['at_s'] >= spike_start and b['redis_cmds_per_s'] <= 1.10 * base['redis_cmds_per_s']:
            absorb = b['at_s'] - spike_start
            break
    first = next(b for b in buckets if b['at_s'] == spike_start)
    return {'phases': phases, 'buckets': buckets, 'baseline_last60_of_pre': base, 'time_to_absorb_s': absorb,
            'first10s_of_spike': {'db_calls': first['db_calls'], 'db_excess_vs_baseline': round(first['db_calls'] - base['db_per_s'] * 10),
                                  'redis_cmds': round(first['redis_cmds_per_s'] * 10), 'redis_excess_vs_baseline': round((first['redis_cmds_per_s'] - base['redis_cmds_per_s']) * 10)}}


first = int(os.environ.get('G9_FIRST', '1'))
for i in range(first, first + runs):
    if outside_load()[0]:
        sys.exit(f'바깥 부하가 있어 시작하지 않음: {outside_load()[0]}')
    reset_db()
    img = backends(image, env, tag=label, COUPON_ISSUE_STRATEGY='stream')
    redis('flushall')
    empty = used_memory()
    # 예열(R134-75 고정 설정의 5분): 몰림 상품을 뺀 Zipf 만 보내는 같은 스크립트(SPIKE_S=0)라 몰림 상품은 예열 중에도 한 번도 읽히지 않는다
    run_k6(label + '-warmup', 'k6/scripts/product-detail-spike.js', f'{OUT}/g9b/{label}-{SPIKE_SET}-{i}-warmup',
           ['PRODUCT_IDS_FILE=/k6/loadtest/r134/out/ids-1m.txt', f'RATE={RATE}', 'MAX_VUS=1000', f'SPIKE_PRE_S={WARM_S}', 'SPIKE_S=0', 'SPIKE_POST_S=0', f'RAMP_S={RAMP}'])
    time.sleep(8)
    sampler = Sampler()
    cpu = CpuSampler()
    run = run_k6(label, 'k6/scripts/product-detail-spike.js', f'{OUT}/g9b/{label}-{SPIKE_SET}-{i}', SPIKE_ARGS, before_attempt=sampler.reset,
                 accept_noise=bool(os.environ.get('G9_ACCEPT_NOISE')))
    sampler.done = True
    time.sleep(1)
    c = run['custom']
    t0_phase = c['scenario_start_ms'] / 1000 + RAMP
    an = analyse(sampler.samples, t0_phase)
    row = {'label': label, 'set': SPIKE_SET, 'run': i, 'rate': int(RATE), 'image': img, 'env': env, 'start_ms': run['start_ms'], 'end_ms': run['end_ms'],
           'start_utc': run['start_utc'], 'end_utc': run['end_utc'], 'k6': {'phases': c['phases'], 'hot': c['hot'], 'dropped': c['dropped_iterations'], 'max_vus': c['max_vus'],
                                                                           'requests_total': run['k6']['metrics']['http_reqs']['count']},
           **an, 'l1_entries': l1_entries(run['start_ms'], run['end_ms']), 'cpu': cpu.mean(run['start_ms'], run['end_ms']),
           'outside_load': sorted(cpu.outside), 'host_busy': cpu.host_busy, 'host_noise': run.get('host_noise'), 'vm': cpu.memory(),
           'containers': sorted(sh("docker ps --format '{{.Names}}'").split()), 'scenario_start_ms': c['scenario_start_ms'], **stack_facts()}
    q = urllib.parse.urlencode({'query': f'count_over_time((up{{job="measure-backend"}} == 0)[{max(1, (run["end_ms"] - run["start_ms"]) // 1000)}s:2s])', 'time': run['end_ms'] / 1000})
    missed = json.load(urllib.request.urlopen('http://localhost:9090/api/v1/query?' + q, timeout=20))['data']['result']
    row['scrape_missed'] = {m['metric']['instance'].split(':')[0]: int(m['value'][1]) for m in missed if m['metric']['instance'].split(':')[0] in NAMES}
    save('g9b', row)
    annotate('G9', run['start_ms'], run['end_ms'], f'{label} spike {i}회')
    print(json.dumps({k: row[k] for k in ('label', 'run', 'start_utc', 'time_to_absorb_s', 'first10s_of_spike', 'scrape_missed')}), flush=True)
    died = sh("docker inspect -f '{{.Name}} {{.State.Running}} {{.State.OOMKilled}} {{.RestartCount}}' " + ' '.join(B)).splitlines()
    died = [line for line in died if line.split()[1:] != ['true', 'false', '0']]
    if died:
        print(f"서버가 죽음 - 중단: {died}", file=sys.stderr)
        sys.exit(5)
    if row['outside_load']:
        sys.exit(f'바깥 부하가 실행 중에 나타남 - 이 회차는 세지 않음: {label} {i}')
