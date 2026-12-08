#!/usr/bin/env bash
# 순서 효과 분리 - g9q-all.sh 와 반대 순서로 조건당 1회 더(set rev). 캐시 없음의 이 회차는 DB 대기 표본(R134-36)도 갖는다
set -e
cd "$(dirname "$0")"
L2OFF=PRODUCT_CACHE_L2_ENABLED=false
run() { echo "== $1 $(date -u +%H:%M:%SZ)"; G9_RATE=4000 G9_SET=rev G9_ENV="$3" python3 -u g9.py "$1" "$2" - 1; }
run l1-l2-q30 groom-backend:after-q30 ""
run l1-l2 groom-backend:after-30s ""
run l1-only-q30 groom-backend:after-q30 "$L2OFF"
run l1-only groom-backend:after-30s "$L2OFF"
run before groom-backend:before-c649fde ""
echo ALLDONE
