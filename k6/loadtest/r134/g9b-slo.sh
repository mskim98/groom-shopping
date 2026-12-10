#!/usr/bin/env bash
# G9 SLO 안의 최대 처리량(Ruling R134-65, 집합 d4c) - 캐시 없음(c649fde) · L1 만 · L1+L2, 조건마다 1회. DB 는 CPU 몫 2코어(R134_DB_CPUS=2)
set -e
cd "$(dirname "$0")"
export R134_SERVERS="${R134_SERVERS:-4}" G9_SET="${G9_SET:-d4c}" R134_DB_CPUS="${R134_DB_CPUS:-2}" G9_RATE=2000
AFTER="${R134_AFTER_IMAGE:-groom-backend:after-fix}"
others() { docker ps --format '{{.Names}}' | grep -vE '^(db|redis|redis-token|kafka|nginx|wiremock|grafana|prometheus|renderer|r134-.*|r119-measure-backend[0-9]+-1)$'; }
while others; do echo "측정 밖 컨테이너가 떠 있어 기다림"; sleep 60; done
for c in "before ${R134_BEFORE_IMAGE:-groom-backend:before-c649fde} ''" "l1-only $AFTER PRODUCT_CACHE_L2_ENABLED=false" "l1-l2 $AFTER ''"; do
  set -- $c
  env_arg="${3:-}"; [ "$env_arg" = "''" ] && env_arg=""
  echo "== SLO $1 $(date -u +%H:%M:%SZ)"
  G9_ENV="$env_arg" python3 -u g9-slo.py "$1" "$2" - 1 || { code=$?; [ $code = 5 ] && { echo "서버가 죽어 중단: $1"; exit 5; }; echo "실패(exit $code): $1"; exit $code; }
done
docker update --cpus 0 db > /dev/null  # 제한을 푼다
echo ALLDONE
