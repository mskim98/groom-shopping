#!/usr/bin/env bash
# 부하 중 옛 값(서버 N대(R134_SERVERS, 기본 4), 수정 코드) - 먼저 실패해야 하는 대조(무효화 알림이 없는 after 이미지, L1 30초), 이어서 재고와 이름. 건수만 쓰는 실행이라 호스트 소음 회차도 받아 표시한다
set -e
cd "$(dirname "$0")"
export R134_SERVERS="${R134_SERVERS:-4}"
echo "== control $(date -u +%H:%M:%SZ)"; STALE_MODE=stock STALE_ENV=PRODUCT_CACHE_L1_TTL_MS=30000 python3 -u g9-stale-load.py groom-backend:after 3 200 40
NEW="PRODUCT_CACHE_L1_MAX_SIZE=${R134_L1_N:?새 크기} PRODUCT_CACHE_L1_TTL_MS=30000 PRODUCT_CACHE_L1_SINGLE_FLIGHT=true"
echo "== stock $(date -u +%H:%M:%SZ)"; STALE_ENV="$NEW" STALE_MODE=stock python3 -u g9-stale-load.py "${R134_AFTER_IMAGE:-groom-backend:after-fix}" 100 4000 400
echo "== name $(date -u +%H:%M:%SZ)"; STALE_ENV="$NEW" STALE_MODE=name python3 -u g9-stale-load.py "${R134_AFTER_IMAGE:-groom-backend:after-fix}" 100 4000 400
echo ALLDONE
