# 조건 전환과 지표 표본 - 묶음별 실행기(g*.py)가 쓴다
import json
import os
import subprocess
import sys
import time
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, '..', '..', '..'))
OUT = os.path.join(HERE, 'out')
ENV = dict(os.environ, SERVERS='2', EXTRA_COMPOSE=os.path.join(HERE, 'compose.yml'))
ENV.setdefault('COUPON_ISSUE_STRATEGY', 'kafka')
B = ['r119-measure-backend1-1', 'r119-measure-backend2-1']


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


def wait_healthy(names=('backend1', 'backend2'), limit=300):
    end = time.time() + limit
    for n in names:
        while not healthy(n):
            if time.time() > end:
                raise RuntimeError('health timeout ' + n)
            time.sleep(2)


def backends(image='groom-backend', env_lines=(), tag='cond', **env):
    """백엔드 2대를 이 이미지 · 설정으로 다시 만든다 - nginx 는 새 IP 를 받도록 다시 띄운다"""
    os.makedirs(OUT, exist_ok=True)
    path = os.path.join(OUT, f'env-{tag}.env')
    open(path, 'w').write(''.join(line + '\n' for line in env_lines))
    sh('. k6/loadtest/env.sh && $DC up -d --no-deps --force-recreate backend1 backend2', BACKEND_IMAGE=image, R134_ENV_FILE=path, **env)
    time.sleep(3)
    sh('docker restart nginx')
    wait_healthy()
    want = sh(f"docker image inspect -f '{{{{.Id}}}}' {image}").strip()
    for c in B:
        got = sh(f"docker inspect -f '{{{{.Image}}}}' {c}").strip()
        assert got == want, f'{c} runs {got}, not {image}'
    return want[:19]


def scrape(pattern):
    """두 백엔드의 /actuator/prometheus 에서 pattern 으로 시작하는 줄의 합(라벨별 합산 없이 이름+라벨 -> 값)"""
    out = {}
    for b in ('backend1', 'backend2'):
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
