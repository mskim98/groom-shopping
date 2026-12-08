#!/bin/bash
# Ruling R134-10 의 OFF 설정: 먼저 짧은 확인 1회(거절 0건), 통과하면 circuit-off · share-off 각 3회
cd "$(dirname "$0")"
G5_SUFFIX=-check python3 -u g5.py circuit off 1 || echo "FAILED tiny"
mv out/g5.jsonl out/g5-before-off.jsonl.tmp
tail -1 out/g5-before-off.jsonl.tmp > out/g5-offcheck.jsonl
sed '$d' out/g5-before-off.jsonl.tmp > out/g5.jsonl
rm out/g5-before-off.jsonl.tmp
python3 -c "import json,sys; r=json.loads(open('out/g5-offcheck.jsonl').read()); print(r); sys.exit(0 if r.get('not_permitted', 0)==0 and r['label']=='circuit-off-check' else 1)" || { echo "FAILED offcheck"; echo ALLDONE; exit 1; }
python3 -u g5.py circuit off 3 || echo "FAILED circuit off"
python3 -u g5.py share off 3 || echo "FAILED share off"
echo ALLDONE
