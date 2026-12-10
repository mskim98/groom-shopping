#!/usr/bin/env bash
# Ruling R134-41 의 대체 - 15:40Z 까지 조용한 구간이 없으면 남은 warm · cold 를 소음 회차로 받아 표시한다(p95 는 신뢰하지 않고 버퍼 적중률만 비교)
# 사용: bash g9q-buffer-noisy.sh <set 회차> ...   예: bash g9q-buffer-noisy.sh "cold 1" "warm 2" "cold 2"
set -e
cd "$(dirname "$0")"
for item in "$@"; do
  set_name=${item% *}; first=${item#* }
  cold=""; [ "$set_name" = cold ] && cold=1
  echo "== $item (noisy) $(date -u +%H:%M:%SZ)"
  R134_TRIES=1 G9_ACCEPT_NOISE=1 G9_RATE=4000 G9_SET="$set_name" G9_FIRST="$first" G9_COLD="$cold" python3 -u g9.py before groom-backend:before-c649fde - 1
done
echo ALLDONE
