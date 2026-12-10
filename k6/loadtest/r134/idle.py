#!/usr/bin/env python3
"""부하 없는 유휴 점검 - 사용: R134_SERVERS=N idle.py <image>   서버 N대를 띄운 뒤 Docker VM 의 남은 메모리 · 스왑(띄우기 전 · 직후 · 60초 뒤)과 컨테이너별 메모리를 JSON 한 줄로 낸다"""
import json
import sys
import time

from stack import *


def vm():
    kv = {p[0]: int(p[1]) for p in (line.replace(':', ' ').split() for line in sh('docker exec db cat /proc/meminfo /proc/vmstat').splitlines())}
    return {'available_mb': kv['MemAvailable'] // 1024, 'swap_used_mb': (kv['SwapTotal'] - kv['SwapFree']) // 1024, 'pswpin': kv['pswpin'], 'pswpout': kv['pswpout']}


image = sys.argv[1]
reset_db()  # 백엔드를 모두 멈춘다
before = vm()
backends(image, [], tag='idle', COUPON_ISSUE_STRATEGY='stream')
started = vm()
time.sleep(60)
idle = vm()
mem = dict(line.split('|') for line in sh("docker stats --no-stream --format '{{.Name}}|{{.MemUsage}}'").splitlines())
print(json.dumps({'image': image, 'utc': time.strftime('%H:%M:%SZ', time.gmtime()), 'before_start': before, 'after_start': started, 'after_60s_idle': idle,
                  'swapout_pages_start': started['pswpout'] - before['pswpout'], 'swapout_pages_idle': idle['pswpout'] - started['pswpout'],
                  'container_mem': {k: v.split(' / ')[0] for k, v in sorted(mem.items())}, 'host_swap': sh('sysctl -n vm.swapusage').strip(), **stack_facts()}))
