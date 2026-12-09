# 조건 전환과 지표 표본 - 묶음별 실행기(g*.py)가 쓴다
import json
import os
import re
import subprocess
import sys
import time
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, '..', '..', '..'))
OUT = os.path.join(HERE, 'out')
ENV = dict(os.environ, SERVERS='2', EXTRA_COMPOSE=os.path.join(HERE, 'compose.yml'))
ENV.setdefault('COUPON_ISSUE_STRATEGY', 'kafka')
N = int(os.environ.get('R134_SERVERS', '2'))  # 백엔드 대수 - 3대 이상이면 servers.py 의 덧씌우기를 얹는다(Ruling R134-38)
NAMES = [f'backend{i}' for i in range(1, N + 1)]
B = [f'r119-measure-{n}-1' for n in NAMES]


def sh(cmd, check=True, **env):
    r = subprocess.run(['bash', '-c', cmd], cwd=ROOT, env=dict(ENV, **env), capture_output=True, text=True)
    if check and r.returncode:
        raise RuntimeError(f'{cmd}\n{r.stdout[-2000:]}\n{r.stderr[-2000:]}')
    return r.stdout


# 모든 묶음이 같은 DB(상품 100만 건, k6/loadtest/reset-1m.sh)를 쓴다(Ruling R134-11). R134_DB 로 바꿀 수 있다
DB = os.environ.get('R134_DB', 'shop_seed_1m')
os.environ.setdefault('R134_DB_URL', f'jdbc:postgresql://db:5432/{DB}')


def psql(sql, db=DB):
    return sh(f"docker exec -i db psql -U dev -d {db} -X -At -F '|' -v ON_ERROR_STOP=1 <<'SQL'\n{sql}\nSQL").strip()


def reset_db():
    """회차마다 초기화(Ruling R134-12): 백엔드를 멈추고 작업 DB 를 템플릿에서 다시 만든다. 이어서 backends() 로 띄운다"""
    print(sh('bash k6/loadtest/reset-1m.sh').strip().replace('\n', ' · '), file=sys.stderr, flush=True)


def redis(args, name='redis'):
    return sh(f'docker exec {name} redis-cli {args}').strip()


def healthy(b):
    return '"UP"' in sh(f'docker exec nginx curl -fsS -m 3 http://{b}:8080/api/actuator/health', check=False)


def wait_healthy(names=tuple(NAMES), limit=300 if N <= 2 else 900):
    end = time.time() + limit
    for n in names:
        while not healthy(n):
            if time.time() > end:
                raise RuntimeError('health timeout ' + n)
            time.sleep(2)


def backends(image='groom-backend', env_lines=(), tag='cond', **env):
    """백엔드 N대를 이 이미지 · 설정으로 다시 만든다 - 대수를 바꿔도 남지 않게 모두 멈추고, nginx 도 이 대수의 설정으로 다시 만든다"""
    os.makedirs(OUT, exist_ok=True)
    path = os.path.join(OUT, f'env-{tag}.env')
    open(path, 'w').write(''.join(line + '\n' for line in env_lines))
    stop_all_backends()
    extra = ''
    if N > 2:
        import servers  # servers.py 가 이 모듈을 import 하므로 여기서
        extra = f' -f {servers.generate(N, path, image, **env)}'
    dc = f'. k6/loadtest/env.sh && $DC{extra} up -d --no-deps --force-recreate '
    sh(dc + ' '.join(NAMES), BACKEND_IMAGE=image, R134_ENV_FILE=path, **env)
    time.sleep(3)
    sh(dc + 'nginx', BACKEND_IMAGE=image, R134_ENV_FILE=path, **env)
    wait_healthy()
    stack_facts()
    want = sh(f"docker image inspect -f '{{{{.Id}}}}' {image}").strip()
    for c in B:
        got = sh(f"docker inspect -f '{{{{.Image}}}}' {c}").strip()
        assert got == want, f'{c} runs {got}, not {image}'
    return want[:19]


def running_backends():
    return sorted(n for n in sh("docker ps --format '{{.Names}}'").split() if re.fullmatch(r'r119-measure-backend\d+-1', n))


def stop_all_backends():
    names = running_backends()
    if names:
        sh('docker stop ' + ' '.join(names))


NETEM_MS = float(os.environ.get('R134_NETEM_MS', '0'))
NETEM_IMAGE = 'r134-netem'


def _ms(v):
    """tc 가 쓰고 찍는 표기: 1000us 단위로 떨어지면 ms, 아니면 us (0.7 -> 700us)"""
    us = round(float(v) * 1000)
    return f'{us // 1000}ms' if us % 1000 == 0 else f'{us}us'


def netem(ms=None):
    """db · redis 컨테이너가 내보내는 쪽에 지연을 더한다(R134-60) - 요청은 그대로, 응답이 ms 만큼 늦어 앱 쪽 왕복이 ms 늘어난다. 컨테이너가 다시 뜨면 사라지므로 그때마다 다시 건다"""
    ms = NETEM_MS if ms is None else ms
    if sh(f"docker image ls -q {NETEM_IMAGE}").strip() == '':
        sh(f"printf 'FROM alpine\\nRUN apk add --no-cache iproute2-tc\\n' | docker build -q -t {NETEM_IMAGE} -")
    for c in ('db', 'redis'):
        cmd = f'tc qdisc replace dev eth0 root netem delay {_ms(ms)}' if ms > 0 else 'tc qdisc del dev eth0 root 2>/dev/null; true'
        sh(f'docker run --rm --net=container:{c} --cap-add NET_ADMIN {NETEM_IMAGE} sh -c "{cmd}"')


def netem_state():
    return {c: sh(f'docker run --rm --net=container:{c} --cap-add NET_ADMIN {NETEM_IMAGE} tc qdisc show dev eth0').strip() for c in ('db', 'redis')}


def stack_facts():
    """실제로 떠 있는 구성 - 대수 · 서버별 JVM 옵션과 풀 크기 · nginx upstream 수 · Docker 메모리. 기대와 다르면 중단"""
    assert running_backends() == sorted(B), f'떠 있는 백엔드 {running_backends()} != {B}'
    per = set()
    for c in B:
        env = dict(line.split('=', 1) for line in json.loads(sh(f"docker inspect -f '{{{{json .Config.Env}}}}' {c}")))
        per.add((env.get('JAVA_TOOL_OPTIONS'), env.get('SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE')))
    assert len(per) == 1, f'서버마다 설정이 다름: {per}'
    java, pool = per.pop()
    upstream = int(sh("docker exec nginx grep -cE 'server backend[0-9]+:8080' /etc/nginx/nginx.conf"))
    assert upstream == N, f'nginx upstream {upstream} != {N}'
    assert N <= 2 or (java == os.environ.get('R134_XMX', '-Xmx1g') and pool == str(100 // N)), (java, pool)
    assert N > 2 or java == '-Xmx1536m', java
    if NETEM_MS > 0:
        netem()
        state = netem_state()
        assert all(f'delay {_ms(NETEM_MS)}' in v for v in state.values()), state
    jre = {c: sh(f"docker exec {c} java -version 2>&1 | grep -E 'openjdk version|java version'", check=False).strip() for c in B}
    return {'jre': jre, 'netem_ms': NETEM_MS, 'servers': N, 'java_tool_options': java, 'hikari_max_env': pool, 'nginx_upstreams': upstream,
            'mem_total': int(sh("docker info --format '{{.MemTotal}}'"))}


def scrape(pattern):
    """모든 백엔드의 /actuator/prometheus 에서 pattern 으로 시작하는 줄의 합(라벨별 합산 없이 이름+라벨 -> 값)"""
    out = {}
    for b in NAMES:
        text = sh(f'docker exec nginx curl -fsS -m 10 http://{b}:8080/api/actuator/prometheus', check=False)
        for line in text.splitlines():
            if line.startswith(pattern):
                k, v = line.rsplit(' ', 1)
                out[(b, k)] = float(v)
    return out


def total(snapshot, name):
    return sum(v for (b, k), v in snapshot.items() if k.split('{')[0] == name)


def run_k6(label, script, outdir, extra, tries=int(os.environ.get('R134_TRIES', '40')), before_attempt=None, accept_noise=False):
    """호스트 소음(3) · OOM(4) 이면 버리고 다시 돌린다. accept_noise: 건수만 쓰는 묶음(G1·G2·G3, Ruling R134-5)은 소음 회차를 받아 표에 표시"""
    for attempt in range(tries):
        # 버린 실행의 요청이 지표 차이에 섞이지 않게, 지표 표본은 시도마다 새로 뜬다
        if before_attempt:
            before_attempt()
        attempt_ms = now_ms()
        r = subprocess.run([sys.executable, os.path.join(HERE, 'r134.py'), 'k6', label, script, outdir] + extra, capture_output=True, text=True)
        if r.returncode == 0:
            break
        # 시작 전 거절은 run.json 이 새로 쓰이지 않으므로 받지 않는다
        if accept_noise and r.returncode == 3 and os.path.isfile(os.path.join(outdir, 'run.json')):
            last = json.load(open(os.path.join(outdir, 'run.json')))
            if last['start_ms'] >= attempt_ms and last['k6_exit'] == 0 and not last['oom']:
                break
        print(f'discarded run {label} attempt {attempt}: exit {r.returncode} {r.stdout[-600:]} {r.stderr[-600:]}', file=sys.stderr, flush=True)
        os.makedirs(OUT, exist_ok=True)
        open(os.path.join(OUT, 'discarded.log'), 'a').write(f'{label} {outdir} exit={r.returncode} {r.stdout.strip()[-500:]}\n')
        time.sleep(20)
    else:
        raise RuntimeError(f'{label}: {tries} runs discarded')
    run = json.load(open(os.path.join(outdir, 'run.json')))
    for f, key in (('custom-summary.json', 'custom'), ('summary.json', 'k6')):
        p = os.path.join(outdir, f)
        if os.path.isfile(p):
            run[key] = json.load(open(p))
    return run


def save(bundle, row):
    os.makedirs(OUT, exist_ok=True)
    open(os.path.join(OUT, bundle + '.jsonl'), 'a').write(json.dumps(row, ensure_ascii=False) + '\n')


def annotate(tag, start, end, text):
    subprocess.run([sys.executable, os.path.join(HERE, 'r134.py'), 'annotate', tag, str(start), str(end), text], check=True, capture_output=True)


def now_ms():
    return int(time.time() * 1000)
