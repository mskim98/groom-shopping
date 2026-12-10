#!/bin/bash
# G5(상품 100만 건 DB, 조건당 2회): 서킷 · bulkhead · 공유의 켬 · 끔 · 가상 스레드
cd "$(dirname "$0")"
for c in "circuit on" "circuit vt" "circuit off" "bulkhead on" "bulkhead off" "bulkhead vt" "bulkhead400 on" "bulkhead400 off" "share on" "share off" "share vt"; do
  python3 -u g5.py $c 2 || echo "FAILED $c"
done
echo ALLDONE
