#!/usr/bin/env python3
"""서버 멈춤 재현과 상태 채집(Ruling R134-57, 진단 실행 - 세지 않는다) - 사용: R134_SERVERS=N hang-diag.py [시도 수] [l1-l2|l1-only]
G9 의 예열과 같은 부하를 60초 보내며 서버마다 health 를 본다. 한 서버가 연속 5번 답하지 않으면 그 서버의 스레드(가상 스레드 포함) · 스레드별 CPU · 힙 · 연결 · 로그를
out/hang/<시각>/ 에 담고 끝난다. 덤프는 JDK 컨테이너가 PID 이름공간을 공유해 jcmd 로 뜬다(앱 이미지는 JRE)"""
import json
import subprocess
import sys
import threading
import time

from stack import *

tries = int(sys.argv[1]) if len(sys.argv) > 1 else 4
cond = sys.argv[2] if len(sys.argv) > 2 else 'l1-l2'
env = {'l1-only': ['PRODUCT_CACHE_L2_ENABLED=false']}.get(cond, [])
extra = {'platform': {'SPRING_THREADS_VIRTUAL_ENABLED': 'false'}}.get(cond, {})
args = ['PRODUCT_IDS_FILE=/k6/loadtest/r134/out/ids-1m.txt', 'DIST=zipf', 'RATE=4000', 'MAX_VUS=1000', 'HOLD_S=60', 'RAMP_S=5']
UID = sh(f"docker exec {B[0]} sh -c 'echo $(id -u):$(id -g)'", check=False).strip()


def run(cmd, timeout=90):
    try:
        r = subprocess.run(['bash', '-c', cmd], capture_output=True, text=True, timeout=timeout)
        return r.stdout + r.stderr
    except subprocess.TimeoutExpired:
        return f'<{timeout}초 안에 끝나지 않음>'


def jcmd(c, command, uid):
    return run(f'docker run --rm --pid=container:{c} --cap-add SYS_PTRACE --user {uid} eclipse-temurin:25-jdk jcmd 1 {command}')


def thread_cpu(c):
    out = run("docker exec " + c + """ sh -c 'for t in /proc/1/task/*; do echo "$(basename $t)|$(cat $t/comm)|$(awk "{print \\$(NF-38)+\\$(NF-37)}" $t/stat)|$(awk "{print \\$3}" $t/stat)"; done'""")
    return {p[0]: (p[1], int(p[2] or 0), p[3]) for p in (line.split('|') for line in out.splitlines()) if len(p) == 4 and p[2].isdigit()}


def helpers():
    """백엔드마다 JDK 컨테이너 하나를 PID 이름공간을 공유해 미리 띄운다 - 멈춘 뒤에 docker run 으로 띄우면 덤프가 부하가 끝난 뒤에 뜬다"""
    for c in B:
        h = 'r134-diag-' + c.split('-')[2]
        run(f'docker rm -f {h}')
        uid = run(f"docker exec {c} sh -c 'echo $(id -u):$(id -g)'").strip()
        run(f'docker run -d --name {h} --pid=container:{c} --cap-add SYS_PTRACE --user {uid} eclipse-temurin:25-jdk sleep 3600')


def remove_helpers():
    for c in B:
        run('docker rm -f r134-diag-' + c.split('-')[2])


def capture(c, where):
    os.makedirs(where, exist_ok=True)
    h = 'r134-diag-' + c.split('-')[2]
    stamp = lambda: time.strftime('%H:%M:%SZ', time.gmtime())
    log = open(os.path.join(where, 'capture-times.txt'), 'w')
    save_ = lambda name, text: open(os.path.join(where, name), 'w').write(text)
    def step(name, fn):
        log.write(f'{stamp()} start {name}\n'); log.flush()
        r = fn()
        log.write(f'{stamp()} done {name}\n'); log.flush()
        return r
    ip = run("docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' " + c).strip()
    # 1) 서버가 멈춘 동안 바깥쪽(DB · Redis) 상태 먼저 - 각각 1초 안에 끝난다
    save_('pg-during.txt', step('pg during', lambda: c + ' ' + ip + '\n' + psql(f"SELECT coalesce(host(client_addr), '-') AS addr, state, wait_event_type, wait_event, count(*), max(now() - state_change) AS oldest FROM pg_stat_activity WHERE datname = current_database() GROUP BY 1, 2, 3, 4 ORDER BY 1, 2, 5 DESC")))
    save_('pg-during-active.txt', psql(f"SELECT host(client_addr), state, wait_event_type, wait_event, now() - query_start AS running, left(regexp_replace(query, E'\\\\s+', ' ', 'g'), 200) FROM pg_stat_activity WHERE datname = current_database() AND state <> 'idle' ORDER BY query_start LIMIT 40"))
    save_('redis-during.txt', step('redis during', lambda: run("docker exec redis redis-cli slowlog get 10; docker exec redis redis-cli info clients; docker exec redis redis-cli --latency -c 1 2>&1 | head -2", 20) + run("docker exec redis redis-cli client list | grep 'addr=" + ip + ":' | wc -l")))
    # 2) 스레드 덤프 두 번(3초 간격) - 덤프 파일은 대상 JVM 컨테이너의 /tmp 에 생긴다
    for n in (1, 2):
        save_(f'threads-platform-{n}.txt', step(f'Thread.print {n}', lambda: run(f'docker exec {h} jcmd 1 Thread.print -l', 60)))
        save_(f'dump-to-file-{n}.log', step(f'dump_to_file {n}', lambda: run(f'docker exec {h} jcmd 1 Thread.dump_to_file -format=plain -overwrite /tmp/vt{n}.txt', 60)))
        run(f'docker cp {c}:/tmp/vt{n}.txt {where}/threads-all-{n}.txt')
        if n == 1:
            time.sleep(3)
    save_('jstat-gcutil.txt', step('jstat', lambda: run(f'docker exec {h} jstat -gcutil -t 1 1000 6', 40)))
    save_('health-1.txt', step('health', lambda: run(f'docker exec nginx curl -sS -m 5 -w " %{{http_code}} %{{time_total}}" http://{c.split("-")[2]}:8080/api/actuator/health', 20)))
    save_('heap.txt', 'BEFORE forced GC\n' + run(f'docker exec {h} jcmd 1 GC.heap_info', 60) + 'AFTER forced GC (GC.run)\n' + step('GC.run', lambda: run(f'docker exec {h} jcmd 1 GC.run', 60)) + run(f'docker exec {h} jcmd 1 GC.heap_info', 60) + run(f'docker exec {h} jcmd 1 VM.flags', 60))
    save_('stats.txt', run("docker stats --no-stream --format '{{.Name}} {{.CPUPerc}} {{.MemUsage}} pids={{.PIDs}}' " + ' '.join(B)))
    save_('tcp.txt', run(f"docker exec {c} sh -c 'cat /proc/1/net/tcp /proc/1/net/tcp6'"))
    save_('app.log', run(f'docker logs {c} 2>&1 | tail -4000'))
    # -Djdk.tracePinnedThreads=full 로 띄운 경우: 고정(pinned)된 가상 스레드의 기록 수와 앞쪽 표본
    save_('pinned.txt', 'onPinned count: ' + run(f'docker logs {c} 2>&1 | grep -c onPinned').strip() + '\n' + run(f'docker logs {c} 2>&1 | grep -m3 -B2 -A30 onPinned', 60))
    # 8080 리슨 소켓의 받아들이기 대기열: /proc/net/tcp 의 st=0A 줄, rx_queue 가 현재 대기 수
    tcp = run(f"docker exec {c} sh -c 'cat /proc/1/net/tcp /proc/1/net/tcp6'")
    save_('listen8080.txt', '\n'.join(l for l in tcp.splitlines() if ':1F90 ' in l and l.split()[3:4] == ['0A']))
    log.close()


for attempt in range(1, tries + 1):
    reset_db()
    backends(os.environ.get('R134_AFTER_IMAGE', 'groom-backend:after-fix'), env, tag='hang', COUPON_ISSUE_STRATEGY='stream', **extra)
    print('threads.virtual =', run(f'docker exec {B[0]} printenv SPRING_THREADS_VIRTUAL_ENABLED').strip(), flush=True)
    redis('flushall')
    helpers()
    outdir = f'{OUT}/hang/run-{cond}-{int(time.time())}'
    os.makedirs(outdir, exist_ok=True)
    k6 = subprocess.Popen([sys.executable, os.path.join(HERE, 'r134.py'), 'k6', 'hang', 'k6/scripts/product-detail-final.js', outdir] + args,
                          stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    fails = {n: 0 for n in NAMES}
    hung = None
    while k6.poll() is None and not hung:
        for n in NAMES:
            ok = '"UP"' in run(f'docker exec nginx curl -fsS -m 3 http://{n}:8080/api/actuator/health', 10)
            fails[n] = 0 if ok else fails[n] + 1
            if fails[n] >= 3:
                hung = n
                break
        time.sleep(1)
    print(json.dumps({'attempt': attempt, 'utc': time.strftime('%H:%M:%SZ', time.gmtime()), 'hung': hung, 'consecutive_failures': fails, 'out': outdir}), flush=True)
    if hung:
        capture(B[NAMES.index(hung)], outdir)
        k6.wait(timeout=300)
        print('CAPTURED', outdir, flush=True)
        break
    k6.wait()
remove_helpers()
print('ALLDONE', flush=True)
