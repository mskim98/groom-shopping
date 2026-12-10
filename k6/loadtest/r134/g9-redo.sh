#!/usr/bin/env bash
# 소음으로 버려진 조건(before · after-1000)을 다시 - 이어서 TTL 별 옛 값 시험
cd "$(dirname "$0")"
LOG=out/g9-redo.log
: > "$LOG"
python3 g9.py before groom-backend:before-c649fde - >> "$LOG" 2>&1 || echo "FAILED before" >> "$LOG"
python3 g9.py after-1000 groom-backend:after 1000 >> "$LOG" 2>&1 || echo "FAILED after-1000" >> "$LOG"
for ttl in 500 1000 2000 5000; do
  python3 g9-stale.py "$ttl" >> "$LOG" 2>&1 || echo "FAILED stale-$ttl" >> "$LOG"
done
echo ALLDONE >> "$LOG"
