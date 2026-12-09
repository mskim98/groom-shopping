#!/usr/bin/env bash
# G9 정상 상태(Ruling R134-63) - 예열 5분(G9_WARM_S=300) 뒤 같은 70초 구간. 캐시 없음(c649fde) · L1 만 · L1+L2 각 2회, cold 변형 없음(5분 예열이 DB 버퍼도 데운다). 둘째 회차는 역순
# set = n<N>(cold 만 n<N>cold). 시간에 따른 변화가 한 조건에 몰리지 않게 두 번째 회차는 역순. 호스트가 조용해질 때까지 기다렸다 시작하고, 버려진 회차는 준비부터 다시
# 시작 전에 백그라운드로 띄운다: python3 r134.py exporter · python3 g9-pgwait.py (캡처와 대기 이벤트 표본)
set -e
cd "$(dirname "$0")"
export R134_SERVERS="${R134_SERVERS:-4}"
S="${G9_SETNAME:-d${R134_SERVERS}w}"
export G9_WARM_S="${G9_WARM_S:-300}"
AFTER="${R134_AFTER_IMAGE:-groom-backend:after-fix}"
L2OFF=PRODUCT_CACHE_L2_ENABLED=false
# 측정에 쓰지 않는 컨테이너가 떠 있으면 부하를 시작하지 않는다(소유자 지시 2026-12-09)
others() { docker ps --format '{{.Names}}' | grep -vE '^(db|redis|redis-token|kafka|nginx|wiremock|grafana|prometheus|renderer|r134-.*|r119-measure-backend[0-9]+-1)$'; }
quiet() {
  while others; do echo "측정 밖 컨테이너가 떠 있어 기다림"; sleep 60; done
  # Zoom 이 10% 를 넘게 쓰면(통화 중으로 봄) 부하를 시작하지 않는다
  until ! ps -Ao command= | grep -qE '^grep -lIF|[r]etire-clean' && ! ps -Ao pcpu=,command= | awk '$1 > 10 && /[z]oom\.us/ {found=1} END {exit !found}' && python3 -c "import sys, r134; b = r134.host_busy('out/quiet-top.txt'); print('소음', b) if b else None; sys.exit(1 if b else 0)"; do sleep 30; done
}
run() { # set label image 회차 cold env
  for attempt in 1 2 3 4 5 6; do
    quiet
    echo "== ${R134_SERVERS}대 $1 $2 $4 $(date -u +%H:%M:%SZ)"
    code=0
    R134_TRIES=1 G9_RATE=4000 G9_SET="$1" G9_FIRST="$4" G9_COLD="$5" G9_ENV="$6" python3 -u g9.py "$2" "$3" - 1 || code=$?
    [ $code = 0 ] && return 0
    [ $code != 5 ] || { echo "스왑 증가로 중단: $1 $2 $4"; exit 5; }
    echo "버려진 회차(exit $code) - 다시: $1 $2 $4"
  done
  exit 1
}
none() { run "$1" before "${R134_BEFORE_IMAGE:-groom-backend:before-c649fde}" "$2" "$3" ""; }
l1() { run "$S" l1-only "$AFTER" "$1" "" "$L2OFF"; }
l12() { run "$S" l1-l2 "$AFTER" "$1" "" ""; }
none "$S" 1 ""; l1 1; l12 1
l12 2; l1 2; none "$S" 2 ""
echo ALLDONE
