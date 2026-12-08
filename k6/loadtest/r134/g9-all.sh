#!/usr/bin/env bash
# G9 조건 다섯 개를 차례로 - 사용: bash g9-all.sh
cd "$(dirname "$0")"
LOG=out/g9-run.log
: > "$LOG"
run() { python3 g9.py "$1" "$2" "$3" >> "$LOG" 2>&1 || echo "FAILED $1" >> "$LOG"; }
run before groom-backend:before-c649fde -
run after-1000 groom-backend:after 1000
run after-500 groom-backend:after 500
run after-2000 groom-backend:after 2000
run after-5000 groom-backend:after 5000
echo ALLDONE >> "$LOG"
