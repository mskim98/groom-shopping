#!/usr/bin/env bash
# 캐시 없음의 p95 차이가 DB 버퍼 · 페이지 캐시 상태 때문인지(Ruling R134-37) - warm = 앞 측정과 같은 준비, cold = 템플릿 복사 뒤 DB 재시작 + 페이지 캐시 버리기
# 시간에 따른 변화가 한쪽에 몰리지 않게 번갈아 2회씩. 호스트가 조용해질 때까지 기다렸다 시작하고(Ruling R134-40), 버려진 회차는 준비부터 다시 한다
set -e
cd "$(dirname "$0")"
quiet() {
  until ! ps -Ao command= | grep -qE '^grep -lIF|[r]etire-clean' && python3 -c "import sys, r134; b = r134.host_busy('out/quiet-top.txt'); print('소음', b) if b else None; sys.exit(1 if b else 0)"; do sleep 30; done
}
run() {
  for attempt in 1 2 3 4 5 6; do
    quiet
    echo "== $1 $2 $(date -u +%H:%M:%SZ)"
    if R134_TRIES=1 G9_RATE=4000 G9_SET="$1" G9_FIRST="$2" G9_COLD="$3" python3 -u g9.py before groom-backend:before-c649fde - 1; then return 0; fi
    echo "버려진 회차 - 다시: $1 $2"
  done
  exit 1
}
run warm 1 ""
run cold 1 1
run warm 2 ""
run cold 2 1
echo ALLDONE
