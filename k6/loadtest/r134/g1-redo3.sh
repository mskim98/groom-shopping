#!/bin/bash
# after 3회차 재실행 - 처음 3회차는 버린 시도의 미완 결제 66건이 건수에 섞였다
set -u
cd "$(dirname "$0")"
G1_FIRST_RUN=3 python3 -u g1.py after 3 || echo "FAILED after3"
echo ALLDONE
