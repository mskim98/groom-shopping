#!/usr/bin/env bash
# G9 배포 직후(R134-49) - L1 만 · L1+L2 각 2회, 두 번째 회차는 역순. 호스트 소음 · 실패 회차는 처음부터 다시(최대 4번)
set -e
cd "$(dirname "$0")"
export R134_SERVERS="${R134_SERVERS:?서버 대수}"
run() {
  for attempt in 1 2 3 4; do
    until ! ps -Ao command= | grep -qE '^grep -lIF|[r]etire-clean' && python3 -c "import sys, r134; sys.exit(1 if r134.host_busy('out/quiet-top.txt') else 0)"; do sleep 30; done
    echo "== postdeploy $1 $2 $(date -u +%H:%M:%SZ)"
    G9_WARM_S=300 G9_ENV="PRODUCT_CACHE_L1_MAX_SIZE=${R134_L1_N:?새 크기} PRODUCT_CACHE_L1_TTL_MS=30000 PRODUCT_CACHE_L1_SINGLE_FLIGHT=true" python3 -u g9-postdeploy.py "$1" "$2" && return 0
    echo "실패 회차 - 다시: $1 $2"
  done
  exit 1
}
# R134-75: 새 설정(L1 크기 N · 합치기)은 L1+L2 만 - 2회
# 회차 1 · 2 = 20초 예열(참고), 3 · 4 = 5분 예열(R134-76)
run l1-l2 3; run l1-l2 4
echo ALLDONE
