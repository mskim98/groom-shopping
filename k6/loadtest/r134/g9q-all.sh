#!/usr/bin/env bash
# G9 4,000/s 재측정(Ruling R134-33 · 34 · 35) - 바깥 부하 없는 상태에서 옛 코드(캐시 없음 · L1 만 · L1+L2) 먼저, 이어서 수량 L1 30초(L1 만 · L1+L2). 조건당 2회
# 사용: bash g9q-all.sh [조건 번호부터]. 바깥 부하가 보이면 그 자리에서 멈춘다
set -e
cd "$(dirname "$0")"
L2OFF=PRODUCT_CACHE_L2_ENABLED=false
run() { echo "== $1 $(date -u +%H:%M:%SZ)"; G9_RATE=4000 G9_SET="$3" G9_ENV="$4" python3 -u g9.py "$1" "$2" - 2; }
run before groom-backend:before-c649fde clean ""
run l1-only groom-backend:after-30s clean "$L2OFF"
run l1-l2 groom-backend:after-30s clean ""
run l1-only-q30 groom-backend:after-q30 q30 "$L2OFF"
run l1-l2-q30 groom-backend:after-q30 q30 ""
echo ALLDONE
