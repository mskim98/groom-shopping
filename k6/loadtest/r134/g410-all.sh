#!/bin/bash
# G4(상품 100만 건 DB): 짧은 확인 실행(경로는 g4.py 의 assert 가 본다) → 본 실행 2회씩
cd "$(dirname "$0")"
fail() { echo "FAILED $*"; echo ALLDONE; exit 1; }
rm -f out/g4.jsonl
G4_HOLD=10 python3 -u g4.py ledger 300 1 || fail g4-tiny
mv out/g4.jsonl out/g4-tiny.jsonl
for r in 200 300; do
  python3 -u g4.py update $r 2 || echo "FAILED g4 update $r"
  python3 -u g4.py ledger $r 2 || echo "FAILED g4 ledger $r"
done
echo ALLDONE
