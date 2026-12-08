#!/usr/bin/env bash
# 상품 100만 건 측정 DB - 템플릿(shop_seed_1m_template)은 한 번만 만들고 테스트는 쓰지 않는다. 테스트마다 작업 DB(shop_seed_1m)를 지우고 템플릿에서 다시 만든다
# 전제: 측정 스택의 db · redis · kafka 컨테이너가 떠 있고(k6/loadtest/run.sh infra), 시드 템플릿 shop_seed_template 이 있다(run.sh seed)
#
# 처음 한 번(템플릿 만들기, 약 1분 · 약 1GB):
#   bash k6/loadtest/reset-1m.sh build
#     shop_seed_template 을 복제하고, 상품만 backend/scripts/loadtest/seed_mock_1m.sql 의 상품 부분으로 총 1,000,000건까지 채운다(다른 표는 그대로)
# 테스트마다(초기화, 약 10초):
#   bash k6/loadtest/reset-1m.sh
#     백엔드를 멈추고 → 작업 DB 를 템플릿에서 다시 만들고 → Redis(주)를 비운 뒤 DB 값으로 다시 적재 → Kafka 토픽 재생성
#     백엔드는 다시 띄우지 않는다(호출한 쪽이 조건에 맞는 설정으로 띄운다)
#
# G1 의 도입 전 커밋(7f306dd)은 스키마가 달라 자기 DB 를 쓴다(Ruling R134-14). 상품 행은 같은 100만 건이고 그 스키마에 없는 열
# (product.version · flash_sale · stock_mode · stock_mode_changed_at)만 빠진다
#   처음 한 번:  bash k6/loadtest/reset-1m.sh build-before7f   (원본: 그 커밋의 Flyway 로 만든 shop_before7f - 상품 60 · 사용자 82. 만든 뒤에는 원본이 필요 없다)
#   테스트마다:  bash k6/loadtest/reset-1m.sh reset-before7f
# 지우는 것: build* = 해당 템플릿 DB 하나, reset* = 해당 작업 DB 하나 · 측정 Redis(컨테이너 redis)의 키 전부 · (reset) 대상 Kafka 토픽. 볼륨과 토큰 Redis 는 건드리지 않는다
set -euo pipefail
cd "$(dirname "$0")/../.."
SERVERS=2 . k6/loadtest/env.sh
TEMPLATE=shop_seed_1m_template
WORK=shop_seed_1m
# 측정 대수(2 · 10)와 상관없이 떠 있는 백엔드를 모두 멈춘다
stop_all_backends() {
  local names
  names=$(docker ps --format '{{.Names}}' | grep -E '^r119-measure-backend[0-9]+-1$' || true)
  [ -z "$names" ] || docker stop $names > /dev/null
}

case "${1:-reset}" in
  build)
    SEED_TEMPLATE_DB=shop_seed_template bash db/seed/reset.sh "$TEMPLATE"
    psql_db "$TEMPLATE" -c "CREATE EXTENSION IF NOT EXISTS pg_stat_statements"
    have=$(psql_db "$TEMPLATE" -Atc "SELECT count(*) FROM product")
    # 상품 부분을 원본 스크립트에서 그대로 잘라 건수만 바꿔 넣는다
    { echo "SELECT setseed(0.134);"
      awk '/-- ── 2\) product/{on=1} /3\/6/{on=0} on' backend/scripts/loadtest/seed_mock_1m.sql | sed "s/:n_products/$((1000000 - have))/"
    } | docker exec -i db psql -U "$SEED_PG_USER" -d "$TEMPLATE" -X -q -v ON_ERROR_STOP=1 > /dev/null
    psql_db "$TEMPLATE" -c "VACUUM (ANALYZE)"
    psql_db postgres -c "ALTER DATABASE $TEMPLATE IS_TEMPLATE true"
    ;;
  reset)
    stop_all_backends
    # 지표 수집기 같은 짧은 연결이 끊은 직후 다시 붙으면 DROP 이 실패한다 - 몇 번 다시 시도한다
    for attempt in 1 2 3 4 5; do
      SEED_TEMPLATE_DB="$TEMPLATE" bash db/seed/reset.sh "$WORK" && break
      [ "$attempt" -lt 5 ]
      sleep 2
    done
    docker exec redis redis-cli FLUSHALL > /dev/null
    bash db/seed/load-redis.sh "$WORK" > /dev/null
    bash db/seed/recreate-topics.sh > /dev/null
    ;;
  build-before7f)
    T=shop_before7f_1m_template
    psql_db postgres -Atc "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname IN ('shop_before7f','$TEMPLATE','$T')" > /dev/null
    psql_db postgres -c "CREATE DATABASE $T TEMPLATE shop_before7f"
    # 앞 실행의 자료를 비우고 플래시 상품 재고를 되돌린다
    psql_db "$T" -c "TRUNCATE cart, cart_item, orders, order_item, payment, payment_compensation, notifications RESTART IDENTITY CASCADE" \
                 -c "UPDATE product SET stock = 1000000 WHERE id::text LIKE 'f1a50000-%'"
    cols=$(psql_db "$T" -Atc "SELECT string_agg(column_name, ',' ORDER BY ordinal_position) FROM information_schema.columns WHERE table_name = 'product'")
    have=$(psql_db "$T" -Atc "SELECT string_agg(quote_literal(id::text), ',') FROM product")
    # db 컨테이너의 /dev/shm 이 64MB 라 100만 행 정렬의 병렬 작업이 실패한다 - 이 세션만 병렬을 끈다
    psql_db "$TEMPLATE" -c "SET max_parallel_workers_per_gather = 0" -c "COPY (SELECT $cols FROM product WHERE id::text NOT IN ($have) ORDER BY id LIMIT $((1000000 - $(psql_db "$T" -Atc "SELECT count(*) FROM product")))) TO STDOUT" |
      docker exec -i db psql -U "$SEED_PG_USER" -d "$T" -X -q -v ON_ERROR_STOP=1 -c "COPY product ($cols) FROM STDIN"
    psql_db "$T" -c "VACUUM (ANALYZE)"
    psql_db postgres -c "ALTER DATABASE $T IS_TEMPLATE true"
    psql_db "$T" -Atc "SELECT 'products', count(*), pg_size_pretty(pg_database_size(current_database())) FROM product"
    exit 0
    ;;
  reset-before7f)
    stop_all_backends
    for attempt in 1 2 3 4 5; do
      psql_db postgres -Atc "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = 'shop_before7f'" > /dev/null
      psql_db postgres -c "DROP DATABASE IF EXISTS shop_before7f" && psql_db postgres -c "CREATE DATABASE shop_before7f TEMPLATE shop_before7f_1m_template" && break
      [ "$attempt" -lt 5 ]
      sleep 2
    done
    docker exec redis redis-cli FLUSHALL > /dev/null
    echo "products: $(psql_db shop_before7f -Atc "SELECT count(*) FROM product")"
    exit 0
    ;;
  *) echo "usage: reset-1m.sh [build|reset|build-before7f|reset-before7f]" >&2; exit 2 ;;
esac
psql_db postgres -Atc "SELECT datname, pg_size_pretty(pg_database_size(datname)) FROM pg_database WHERE datname IN ('$TEMPLATE', '$WORK') ORDER BY 1"
echo "products: $(psql_db "$([ "${1:-reset}" = build ] && echo $TEMPLATE || echo $WORK)" -Atc "SELECT count(*) FROM product")"
