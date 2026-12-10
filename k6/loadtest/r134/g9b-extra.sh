#!/usr/bin/env bash
# G9 B 추가분: 초당 4,000건(도입 전 · L1 1초, Ruling R134-7) → L1 상한 100,000 힙(R134-15) → G7 앱 재기동 복구
cd "$(dirname "$0")"
export G9_RATE=4000
python3 -u g9.py before groom-backend:before-c649fde - 2 || echo "FAILED before-4000"
python3 -u g9.py after-1000 groom-backend:after 1000 2 || echo "FAILED after-1000-4000"
unset G9_RATE
MAT_HOME="${MAT_HOME:?Eclipse MAT 1.17.0 폴더}" python3 -u heap/heap.py 100000 2 || echo "FAILED heap"
G7_APP_RESTART=1 python3 -u g67.py recover 2 || echo "FAILED recover app restart"
echo ALLDONE
