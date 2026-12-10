#!/usr/bin/env bash
# 늘린 Docker 메모리에서의 재측정(Ruling R134-42 · 38 · 39 · 44) - 사용: bash g9q-mem.sh 2 | 8
# 2대: 캐시 없음 warm · cold, L1 만 · L1+L2(수량 30초) 각 2회 · set = m12(cold 만 m12cold). 8대(Ruling R134-44): 세 조건 각 2회 · set = n8
# 시간에 따른 변화가 한 조건에 몰리지 않게 두 번째 회차는 역순. 호스트가 조용해질 때까지 기다렸다 시작(R134-40), 버려진 회차는 준비부터 다시
set -e
cd "$(dirname "$0")"
export R134_SERVERS="${1:?usage: g9q-mem.sh 2|8}"
L2OFF=PRODUCT_CACHE_L2_ENABLED=false
quiet() {
  # Zoom 이 10% 를 넘게 쓰면(통화 중으로 봄) 부하를 시작하지 않는다 - 순간적으로 30% 아래로 내려간 틈에 통화를 방해하지 않게
  until ! ps -Ao command= | grep -qE '^grep -lIF|[r]etire-clean' && ! ps -Ao pcpu=,command= | awk '$1 > 10 && /[z]oom\.us/ {found=1} END {exit !found}' && python3 -c "import sys, r134; b = r134.host_busy('out/quiet-top.txt'); print('소음', b) if b else None; sys.exit(1 if b else 0)"; do sleep 30; done
}
run() { # set label image 회차 cold env
  for attempt in 1 2 3 4 5 6; do
    quiet
    echo "== ${R134_SERVERS}대 $1 $2 $4 $(date -u +%H:%M:%SZ)"
    R134_TRIES=1 G9_RATE=4000 G9_SET="$1" G9_FIRST="$4" G9_COLD="$5" G9_ENV="$6" python3 -u g9.py "$2" "$3" - 1 && return 0
    [ $? != 5 ] || { echo "스왑 증가로 중단: $1 $2 $4"; exit 5; }
    echo "버려진 회차 - 다시: $1 $2 $4"
  done
  exit 1
}
none() { run "$1" before groom-backend:before-c649fde "$2" "$3" ""; }
l1() { run "$1" l1-only-q30 groom-backend:after-q30 "$2" "" "$L2OFF"; }
l12() { run "$1" l1-l2-q30 groom-backend:after-q30 "$2" "" ""; }
if [ "$R134_SERVERS" = 2 ]; then
  none m12 1 ""; none m12cold 1 1; l1 m12 1; l12 m12 1
  l12 m12 2; l1 m12 2; none m12cold 2 1; none m12 2 ""
else
  S="n$R134_SERVERS"
  none "$S" 1 ""; l1 "$S" 1; l12 "$S" 1
  l12 "$S" 2; l1 "$S" 2; none "$S" 2 ""
fi
echo ALLDONE
