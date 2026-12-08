#!/bin/bash
# OFF 설정에 의존하지 않는 G5 실행(켬 · 가상 스레드 · bulkhead 끔). circuit-off · share-off 는 조율자 답 뒤
cd "$(dirname "$0")"
for c in "circuit on" "circuit vt" "bulkhead on" "bulkhead off" "bulkhead vt" "share on" "share vt"; do
  python3 -u g5.py $c 3 || echo "FAILED $c"
done
echo ALLDONE
