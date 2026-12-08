#!/usr/bin/env bash
# G1 도입 후 3회 → 재구성한 도입 전 3회 - 사용: bash g1-all.sh
cd "$(dirname "$0")"
LOG=out/g1-run.log
: > "$LOG"
python3 -u g1.py after 3 >> "$LOG" 2>&1 || echo "FAILED after" >> "$LOG"
python3 -u g1.py before 3 >> "$LOG" 2>&1 || echo "FAILED before" >> "$LOG"
echo ALLDONE >> "$LOG"
