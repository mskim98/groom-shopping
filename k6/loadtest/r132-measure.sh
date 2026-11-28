#!/usr/bin/env bash
# 측정 실행 한 번 - cpu-lock.sh 안에서 부른다: bash /Users/mskim/Desktop/PJ/Opener/.cascade/r130/cpu-lock.sh t1 bash k6/loadtest/r132-measure.sh <종류> <출력 폴더> [KEY=VAL …]
# 1) 조용한 호스트 확인(quiet-gate.sh, 유휴 80 % 이상 · 최대 900 초) - 종료 코드 3 이면 시끄러운 시작(noisy_start)으로 적고 그대로 돈다
# 2) 구동기(r132-run.sh) - run.sh 의 시작 전 호스트 검사(host_guard)가 거절하면 60 초 뒤 같은 실행을 다시 한다(최대 3번, 거절한 시도의 원시 폴더는 raw-try<N> 으로 남긴다)
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
KIND="${1:?kind}"; OUT="${2:?out dir}"; shift 2
for kv in "$@"; do export "$kv"; done
mkdir -p "$OUT"
bash /Users/mskim/Desktop/PJ/Opener/.cascade/r130/quiet-gate.sh "$OUT/quiet.txt" 80 900
q=$?
echo "$q" > "$OUT/quiet.exit"
[ "$q" = 3 ] && echo "noisy_start" >> "$OUT/quiet.exit"
for try in 1 2 3; do
  bash "$HERE/r132-run.sh" "$KIND" "$OUT"
  rc=$?
  [ "$rc" = 0 ] && break
  if grep -rqs 'host busy' "$OUT/raw/run.log" "$OUT"/raw/step-*/host-start-check.log 2> /dev/null && [ "$try" -lt 3 ]; then
    echo "== host busy at start (try $try), waiting 60 s" | tee -a "$OUT/host-guard-retries.txt"
    mv "$OUT/raw" "$OUT/raw-try$try"
    sleep 60
    continue
  fi
  break
done
echo "$rc" > "$OUT/driver.exit"
exit "$rc"
