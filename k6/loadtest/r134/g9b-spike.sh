#!/usr/bin/env bash
# R134-75 측정 B - 몰림(spike): 2분 Zipf → 2분(절반이 처음 보는 5개 상품) → 1분 Zipf. 조건 4개 x 2회, 둘째 회차는 역순. R134_L1_N = 새 크기(측정 A 가 정한 N)
# set = n<N>(cold 만 n<N>cold). 시간에 따른 변화가 한 조건에 몰리지 않게 두 번째 회차는 역순. 호스트가 조용해질 때까지 기다렸다 시작하고, 버려진 회차는 준비부터 다시
# 시작 전에 백그라운드로 띄운다: python3 r134.py exporter · python3 g9-pgwait.py (캡처와 대기 이벤트 표본)
set -e
cd "$(dirname "$0")"
export R134_SERVERS="${R134_SERVERS:-4}"
S="${G9_SETNAME:-spike}"
AFTER="${R134_AFTER_IMAGE:-groom-backend:after-fix}"
L2OFF=PRODUCT_CACHE_L2_ENABLED=false
# 측정에 쓰지 않는 컨테이너가 떠 있으면 부하를 시작하지 않는다(소유자 지시 2026-12-09)
others() { docker ps --format '{{.Names}}' | grep -vE '^(db|redis|redis-token|kafka|nginx|wiremock|grafana|prometheus|renderer|r134-.*|r119-measure-backend[0-9]+-1)$'; }
quiet() {
  while others; do echo "측정 밖 컨테이너가 떠 있어 기다림"; sleep 60; done
  # Zoom 이 10% 를 넘게 쓰면(통화 중으로 봄) 부하를 시작하지 않는다
  until ! ps -Ao command= | grep -qE '^grep -lIF|[r]etire-clean' && ! ps -Ao pcpu=,command= | awk '$1 > 10 && /[z]oom\.us/ {found=1} END {exit !found}' && python3 -c "import sys, r134; b = r134.host_busy('out/quiet-top.txt'); print('소음', b) if b else None; sys.exit(1 if b else 0)"; do sleep 30; done
}
: "${R134_L1_N:?새 L1 크기 N 을 R134_L1_N 으로 준다}"
run() { # label 회차 env
  for attempt in 1 2 3 4 5 6; do
    quiet
    echo "== ${R134_SERVERS}대 spike $1 $2 $(date -u +%H:%M:%SZ)"
    code=0
    R134_TRIES=1 G9_RATE=4000 G9_SET="$S" G9_FIRST="$2" G9_ENV="$3" python3 -u g9-spike.py "$1" "$AFTER" - 1 || code=$?
    [ $code = 0 ] && return 0
    [ $code != 5 ] || { echo "서버가 죽어 중단: $1 $2"; exit 5; }
    echo "버려진 회차(exit $code) - 다시: $1 $2"
  done
  exit 1
}
redis_only() { run redis-only "$1" "PRODUCT_CACHE_L1_MAX_SIZE=0"; }
today() { run today "$1" ""; }
newn() { run "new-$R134_L1_N" "$1" "PRODUCT_CACHE_L1_MAX_SIZE=$R134_L1_N"; }
newn_sf() { run "new-$R134_L1_N-sf" "$1" "PRODUCT_CACHE_L1_MAX_SIZE=$R134_L1_N PRODUCT_CACHE_L1_SINGLE_FLIGHT=true"; }
redis_only 1; today 1; newn 1; newn_sf 1
newn_sf 2; newn 2; today 2; redis_only 2
echo ALLDONE
