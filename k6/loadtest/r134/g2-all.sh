#!/bin/bash
# G2(상품 100만 건 DB, 조건당 2회): 짧은 확인 실행 → 후처리 실패 2회 → 취소 실패 2회
cd "$(dirname "$0")"
fail() { echo "FAILED $*"; echo ALLDONE; exit 1; }
rm -f out/g2.jsonl
G2_HOLD=3 python3 -u g2.py post 1 || fail g2-tiny
mv out/g2.jsonl out/g2-tiny.jsonl
python3 -c "import json,sys; r=json.loads(open('out/g2-tiny.jsonl').readline()); print('tiny', r['pg_approved'], r['compensation'], r['cancel_by_status'], r['payments_with_2plus_keys'], r['batch_runs']); sys.exit(0 if r['pg_approved']==30 and r['compensation'].get('SUCCEEDED')==30 and r['batch_runs']>0 else 1)" || fail g2-check
python3 -u g2.py post 2 || echo "FAILED post"
python3 -u g2.py cancelfail 2 || echo "FAILED cancelfail"
echo ALLDONE
