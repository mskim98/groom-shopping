#!/usr/bin/env bash
# G9 B(상품 100만 · Zipf, 조건당 2회 - Ruling R134-7 · R134-8) 다섯 조건 → TTL 별 옛 값(2회)
cd "$(dirname "$0")"
run() { python3 -u g9.py "$1" "$2" "$3" 2 || echo "FAILED $1"; }
run before groom-backend:before-c649fde -
run after-1000 groom-backend:after 1000
run after-500 groom-backend:after 500
run after-2000 groom-backend:after 2000
run after-5000 groom-backend:after 5000
for ttl in 500 1000 2000 5000; do
  python3 -u g9-stale.py "$ttl" 2 || echo "FAILED stale-$ttl"
done
echo ALLDONE
