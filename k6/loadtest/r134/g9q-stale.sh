#!/usr/bin/env bash
# 부하 중 옛 값(Ruling R134-34) - 실패해야 하는 대조(무효화 알림이 없는 144a142 이미지, L1 30초)와 새 코드의 이름. 재고(새 코드)는 14:28Z 회차를 받음(Ruling R134-40)
# 건수만 쓰는 실행이라 호스트 소음 회차도 받아 표시한다
set -e
cd "$(dirname "$0")"
echo "== control $(date -u +%H:%M:%SZ)"; STALE_MODE=stock STALE_ENV=PRODUCT_CACHE_L1_TTL_MS=30000 python3 -u g9-stale-load.py groom-backend:after 3 200 40
echo "== name $(date -u +%H:%M:%SZ)"; STALE_MODE=name python3 -u g9-stale-load.py groom-backend:after-q30 100 4000 400
echo ALLDONE
