#!/usr/bin/env bash
# G1(상품 100만 건 DB, 조건당 2회): 도입 후 → 재구성한 도입 전 → DLQ · 되감기 장애 주입 - 사용: bash g1-all.sh
cd "$(dirname "$0")"
python3 -u g1.py after 2 || echo "FAILED after"
python3 -u g1.py before 2 || echo "FAILED before"
python3 -u g1-faults.py 2 || echo "FAILED faults"
echo ALLDONE
