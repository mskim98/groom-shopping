#!/usr/bin/env bash
# r132 측정 구동기 - 실행 하나 = 새 시드 복제 → (앱 기동) → 부하 → 수집 → 요약. cpu-lock.sh 안에서 부른다(r132-measure.sh 가 조용한 호스트 확인 뒤 이 파일을 부른다)
# 사용: bash k6/loadtest/r132-run.sh <종류> <출력 폴더>      환경 변수로 방법 값을 덮어쓴다(시험 실행용, 기본값이 측정값)
#   crash       결제 후처리 중 프로세스 종료 - SERVERS=2, 일반 경로 상품 하나(flash_sale false), 결제만 RPS(30)/s 로 RAMP_S(10) 램프 + HOLD_S(240) 유지,
#               유지 시작 KILL_FIRST_S(20) 초부터 KILL_EVERY_S(20) 초마다 KILLS(10)번 백엔드 컨테이너에 SIGKILL(1번 · 2번을 번갈아) 보내고 바로 다시 띄운다
#               부하가 끝나면 PENDING outbox 행이 없고 payment-events 컨슈머 랙이 0 이 될 때까지(SETTLE_LIMIT_S 300) 기다린 뒤 DB · 토픽 · 로그에서 수를 읽는다
#   hotrow      핫 로우 - r129-run.sh 의 hotrow 실행 그대로(SERVERS=1) · FLASH(true|false) RPS WRITERS(32) RAMP_S(10) HOLD_S(30)
#   hotrow-db   데이터베이스 층 핫 로우 - 앱 없이 db 컨테이너 안 pgbench 로 한 상품 행 · CLIENTS("8 32 64 128") SECONDS_PER_CELL(20) REPEATS(2) HOLD_ROW_LOCK_S(0: 시험용, 행을 잠가 둔 채 첫 셀을 돈다)
#   index-plan  상품 목록 · 개수 · 이름 검색 EXPLAIN (ANALYZE, BUFFERS) - 앱 없이 시드 DB 만(r132-plans.py)
#   circuit     k6/scripts/circuit-breaker-test.js 를 저하된 Toss 모의(k6/wiremock/degraded)로 - SERVERS=1 · CB_DURATION(스크립트 기본 3m) CB_VUS(50) CB_USERS(50)
# 출력 폴더: raw/ (원시 파일) · summary.json(crash · hotrow · circuit) 또는 result.json(hotrow-db · index-plan) - r132-summary.py 가 만든다
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
KIND="${1:?usage: r132-run.sh <crash|hotrow|hotrow-db|index-plan|circuit> <out-dir>}"; OUT="${2:?usage: r132-run.sh <kind> <out-dir>}"
export BASE_COMMIT="${BASE_COMMIT:-d1e0903}" PYTHONDONTWRITEBYTECODE=1
cd "$ROOT"
case "$KIND" in
  crash) export SERVERS=2 ;;
  hotrow | circuit | hotrow-db | index-plan) export SERVERS=1 ;;
  *) sed -n '2,12p' "$0"; exit 2 ;;
esac
# 앞 실행이 2대로 떠 있었으면 집합 밖 백엔드(env.sh 의 stop_backends 는 SERVERS 대수만 멈춘다)가 시드 DB 에 붙은 채 남아 seed 의 DB 교체가 거절된다 - 세 백엔드와 nginx 를 모두 멈춘다
docker stop nginx r119-measure-backend1-1 r119-measure-backend2-1 r119-measure-backend3-1 > /dev/null 2>&1 || true
# 핫 로우는 r129 구동기의 hotrow 실행 그대로 - 쓰기 수만 기본 32 로 바꾼다
if [ "$KIND" = hotrow ]; then
  export WRITERS="${WRITERS:-32}"
  exec bash "$ROOT/k6/loadtest/r129-run.sh" hotrow "$OUT"
fi
. "$ROOT/k6/loadtest/env.sh" || exit 1
mkdir -p "$OUT/raw"; D="$OUT/raw"
RUN="bash $ROOT/k6/loadtest/run.sh"
WM="http://localhost:18089"
HOT_PRODUCT="f1a50000-0000-4000-8000-000000000001"

log() { echo "== $(date -u +%T) $*"; }
die() { echo "FAIL: $*" >&2; exit 1; }
epoch() { perl -MTime::HiRes=time -e 'printf "%.3f\n", time'; }
stack_up() { $RUN keys > /dev/null && $RUN infra > "$D/infra.log" 2>&1 || die "infra"; }
reseed() { stop_backends; $RUN seed > "$D/seed.log" 2>&1 || die "seed (tail: $(tail -3 "$D/seed.log" | tr '\n' ' '))"; [ -n "${1:-}" ] && "$1"; return 0; }
boot() { $RUN app > "$D/app.log" 2>&1 || die "app (tail: $(tail -3 "$D/app.log" | tr '\n' ' '))"; bash k6/loadtest/check-env.sh > "$D/check.log" 2>&1 || die "check-env ($(grep FAIL "$D/check.log" | head -2 | tr '\n' ' '))"; }
describe_group() { docker exec kafka kafka-consumer-groups --bootstrap-server localhost:9093 --describe --group payment-event-group 2> /dev/null; }
# 랙 합 - 읽기가 실패했거나 아무것도 찍지 않으면 숫자가 아니라 x 다(derive_r132.parse_lag). 예전에는 이 경우 0 을 찍어 큐가 빈 것으로 읽혔다
lag_total() { describe_group | python3 -B -c "import sys; sys.path.insert(0, '$ROOT/k6/loadtest'); import derive_r132 as d; v = d.parse_lag(sys.stdin.read()); print('x' if v is None else v)" 2> /dev/null || echo x; }
psql_seed_stdin() { docker exec -i db psql -U "$SEED_PG_USER" -d "$SEED_DB" -X -q -v ON_ERROR_STOP=1 "$@"; }
# application-dev.yml 의 payment.pending-reconcile 블록에서 키 하나의 값(이 이미지가 담은 파일)
yml_key() { awk -v k="$1" '/^  pending-reconcile:/ {on = 1; next} on && /^  [a-z]/ {on = 0} on && $1 == k ":" {print $2; exit}' "$ROOT/backend/src/main/resources/application-dev.yml"; }
hot_prep() { # 상품 하나를 일반 경로(flash_sale 가 false)로 · 재고 1,000,000 으로 맞추고 Redis 에 적재한다
  psql_seed -c "UPDATE product SET stock = 1000000, flash_sale = false, stock_mode = 'REDIS' WHERE id = '$HOT_PRODUCT'"
  bash db/seed/load-redis.sh "$SEED_DB" > "$D/load-redis.log" 2>&1
}
write_meta() { # 키=값(JSON 값) 쌍들
  python3 - "$D/meta.json" "$KIND" "$@" <<'PY'
import json, os, subprocess, sys
out, run = sys.argv[1:3]
head = subprocess.run(["git", "rev-parse", "--short", "HEAD"], capture_output=True, text=True).stdout.strip()
m = {"run": run, "base_commit": os.environ.get("BASE_COMMIT", "d1e0903"), "tooling_commit": head}
for kv in sys.argv[3:]:
    k, v = kv.split("=", 1)
    m[k] = json.loads(v)
json.dump(m, open(out, "w"), indent=1)
PY
}
summarize() { python3 -B "$ROOT/k6/loadtest/r132-summary.py" "$KIND" "$D" "$1" || die "summary"; }
order_ids_file() { python3 -c "import json,sys; print('\n'.join(o['orderId'] for o in json.load(open(sys.argv[1]))['orders']))" "$1"; }

# ── 크래시 ──────────────────────────────────────────────────────────────
# 유지 구간 시작(k6 준비 단계 끝 + 램프)부터 일정 간격으로 백엔드 컨테이너를 번갈아 SIGKILL 하고 바로 다시 띄운다 - 한 줄 = 번호 · 컨테이너 · 예정 시각 · 종료 명령 시작 · 끝 · 시작 명령 끝(epoch 초)
killer_loop() { # k6 로그 · 램프 초 · 횟수 · 첫 간격 · 간격
  local k6log="$1" ramp="$2" n="$3" first="$4" every="$5" i name t0 due now w=0
  until grep -q 'setup:' "$k6log" 2> /dev/null; do sleep 0.3; w=$((w + 1)); [ "$w" -lt 1000 ] || { echo "k6 setup line not seen ($k6log)" >&2; return 1; }; done
  sleep "$ramp"
  t0="$(epoch)"; echo "$t0" > "$D/hold-start.epoch"; : > "$D/kills.tsv"
  for ((i = 1; i <= n; i++)); do
    due="$(awk -v t="$t0" -v f="$first" -v e="$every" -v i="$i" 'BEGIN {printf "%.3f", t + f + (i - 1) * e}')"
    now="$(epoch)"
    sleep "$(awk -v d="$due" -v n="$now" 'BEGIN {x = d - n; print (x > 0 ? x : 0)}')"
    if [ $((i % 2)) = 1 ]; then name="${PROJECT}-backend1-1"; else name="${PROJECT}-backend2-1"; fi
    local k0 k1 k2
    k0="$(epoch)"; docker kill --signal=KILL "$name" > /dev/null 2>&1; k1="$(epoch)"
    docker start "$name" > /dev/null 2>&1; k2="$(epoch)"
    printf '%s\t%s\t%s\t%s\t%s\t%s\n' "$i" "$name" "$due" "$k0" "$k1" "$k2" >> "$D/kills.tsv"
  done
}

crash_run() {
  [ "$SERVERS" = 2 ] || die "crash needs SERVERS=2"
  local rps="${RPS:-30}" ramp="${RAMP_S:-10}" hold="${HOLD_S:-240}" kills="${KILLS:-10}" first="${KILL_FIRST_S:-20}" every="${KILL_EVERY_S:-20}" limit="${SETTLE_LIMIT_S:-300}"
  # 컨슈머 스레드 · 파티션은 저장소 기본값(2 · 2) 그대로다 - 이력서 문장이 말하는 구성
  export PAYMENT_CONSUMER_CONCURRENCY=2 PAYMENT_EVENTS_PARTITIONS=2
  log "crash rps=$rps ramp=$ramp hold=$hold kills=$kills first=$first every=$every"
  prep() { hot_prep; }
  # 부팅한 이미지가 어느 제품 코드에서 만들어졌는지 - backend/src 에 커밋하지 않은 변경이 있으면 트리 번호가 거짓이 되므로 멈춘다
  [ -z "$(git status --porcelain -- backend/src)" ] || die "backend/src has uncommitted changes"
  git rev-parse HEAD:backend/src > "$D/product-tree.txt"
  reseed prep; boot
  docker image inspect groom-backend --format '{{.Created}}' > "$D/image-created.txt" 2>&1 || true
  # PG 모의가 승인에 300 ms 걸려 답하는 설정(PG_MOCK=pg300) - 건강한 모의의 설정을 되돌린 뒤 이 폴더의 파일을 얹고, 얹은 설정을 그대로 읽어 남긴다. 일지는 부하 직전에 비운다
  if [ -n "${PG_MOCK:-}" ]; then
    curl -fsS -X POST "$WM/__admin/mappings/reset" > /dev/null || die "wiremock reset"
    curl -fsS -X POST "$WM/__admin/mappings/import" -H 'Content-Type: application/json' -d @"k6/wiremock/$PG_MOCK/mappings/confirm.json" > "$D/mock-import.log" || die "wiremock import"
  fi
  curl -fsS "$WM/__admin/mappings" > "$D/mock-mappings.json" || die "wiremock mappings"
  curl -fsS -X DELETE "$WM/__admin/requests" > /dev/null || die "wiremock journal reset"
  psql_seed -At -F $'\t' -c "SELECT flash_sale, stock, stock_mode FROM product WHERE id = '$HOT_PRODUCT'" > "$D/product-before.tsv"
  local t0; t0="$(date -u +%FT%TZ)"; echo "$t0" > "$D/start.txt"
  killer_loop "$D/step-$rps/k6.log" "$ramp" "$kills" "$first" "$every" & local kp=$!
  trap 'kill $kp 2> /dev/null' EXIT
  # 동시에 열려 있는 요청 수 = 초당 30 건 x 확정 대기 상한(최대 10 초대)이라 VU 를 넉넉히 둔다 - 모자라면 dropped_iterations 로 드러난다
  MAX_VUS="${MAX_VUS:-400}" K6_SCRIPT=k6/scripts/payment-only-steps.js K6_PREPARE_SCRIPT=k6/scripts/payment-only-prepare.js FLASH_COUNT=1 RAMP_S="$ramp" HOLD_S="$hold" \
    $RUN step "$rps" "$D" > "$D/run.log" 2>&1 || { kill "$kp" 2> /dev/null; die "step (tail: $(tail -3 "$D/run.log" | tr '\n' ' '))"; }
  wait "$kp" || die "killer loop failed"
  trap - EXIT
  local load_end; load_end="$(epoch)"; echo "$load_end" > "$D/load-end.epoch"
  # 큐가 비기를 기다린다 - PENDING outbox 행 0 이고 payment-events 컨슈머 랙 0, 한도 안에 못 비면 settled 가 false 다
  # SETTLE_MARKS=1(수정한 코드의 실행)이면 승인 요청 표시를 단 채 PENDING 으로 남은 결제 중 표시가 (나이 + 대사 주기 둘)보다 오래된 것이 없을 때까지도 기다린다 - 대사기가 두 번 이상 볼 시간이다
  order_ids_file "$D/step-$rps/payonly-orders.json" > "$D/run-orders.txt"
  psql_seed -c "DROP TABLE IF EXISTS r132_run_orders" -c "CREATE TABLE r132_run_orders (id uuid PRIMARY KEY)" > /dev/null
  psql_seed_stdin -c "COPY r132_run_orders FROM STDIN" < "$D/run-orders.txt" || die "copy run orders"
  local age_ms interval_ms marks_ms
  age_ms="$(yml_key age-ms)"; interval_ms="$(yml_key delay-ms)"
  marks_ms=$(( ${age_ms:-0} + 2 * ${interval_ms:-0} ))
  echo "age_ms=${age_ms:-} interval_ms=${interval_ms:-} marks_settle_ms=$marks_ms" > "$D/reconciler-config.txt"
  local w=0 settled=false p l m=0
  while :; do
    p="$(psql_seed -Atc "SELECT count(*) FROM payment_outbox WHERE status = 'PENDING'" 2> /dev/null || echo x)"; l="$(lag_total)"
    if [ "${SETTLE_MARKS:-0}" = 1 ]; then
      m="$(psql_seed -Atc "SELECT count(*) FROM payment p JOIN r132_run_orders r ON r.id = p.order_id WHERE p.status = 'PENDING' AND p.requested_at IS NOT NULL AND p.requested_at < (now() AT TIME ZONE 'Asia/Seoul') - make_interval(secs => $marks_ms / 1000.0)" 2> /dev/null || echo x)"
    fi
    if [ "$p" = 0 ] && [ "$l" = 0 ] && [ "$m" = 0 ]; then settled=true; break; fi
    [ "$w" -lt "$limit" ] || break
    sleep 3; w=$((w + 3))
  done
  echo "$settled" > "$D/settled.txt"; echo "$w" > "$D/settle-wait-s.txt"; echo "pending=$p lag=$l old_marks=$m" > "$D/settle-last.txt"
  sleep 10
  # 뒤늦게 도는 후처리가 끝날 시간을 준 뒤 읽는다 - 아래는 모두 이 실행의 주문에 한정한다
  psql_seed -At -c "SELECT DISTINCT o.aggregate_id FROM payment_outbox o JOIN payment p ON p.id = o.aggregate_id JOIN r132_run_orders r ON r.id = p.order_id WHERE o.event_type = 'PaymentApproved'" > "$D/outbox-payment-ids.txt"
  psql_seed -At -c "SELECT p.id FROM payment p JOIN r132_run_orders r ON r.id = p.order_id WHERE p.status = 'DONE'" > "$D/done-payment-ids.txt"
  psql_seed -At -c "SELECT p.id FROM payment p JOIN r132_run_orders r ON r.id = p.order_id WHERE p.status = 'READY'" > "$D/ready-payment-ids.txt"
  psql_seed -At -c "SELECT p.order_id FROM payment p JOIN r132_run_orders r ON r.id = p.order_id WHERE p.status = 'DONE'" > "$D/done-order-ids.txt"
  psql_seed -At -F $'\t' -c "SELECT p.id, p.status, p.requested_at IS NOT NULL, coalesce(p.payment_key, ''), p.order_id FROM payment p JOIN r132_run_orders r ON r.id = p.order_id WHERE p.status <> 'DONE' AND (p.payment_key IS NOT NULL OR p.requested_at IS NOT NULL)" > "$D/non-done-with-mark.tsv"
  curl -fsS "$WM/__admin/requests?limit=100000" > "$D/wiremock-requests.json" || die "wiremock journal"
  psql_seed -At -F $'\t' -c "SELECT coalesce(p.status, 'NONE'), count(*) FROM r132_run_orders r LEFT JOIN payment p ON p.order_id = r.id GROUP BY 1 ORDER BY 1" > "$D/run-orders-by-payment-status.tsv"
  psql_seed -At -F $'\t' -c "SELECT o.status, count(*) FROM orders o JOIN r132_run_orders r ON r.id = o.id GROUP BY 1 ORDER BY 1" > "$D/run-orders-by-order-status.tsv"
  psql_seed -Atc "SELECT count(*) FROM orders o JOIN r132_run_orders r ON r.id = o.id WHERE o.status = 'CONFIRMED'" > "$D/orders-confirmed.txt"
  psql_seed -Atc "SELECT count(*) FROM payment_compensation c JOIN payment p ON p.id = c.payment_id JOIN r132_run_orders r ON r.id = p.order_id" > "$D/compensations.txt"
  psql_seed -Atc "SELECT count(*) FROM payment_outbox o JOIN payment p ON p.id = o.aggregate_id JOIN r132_run_orders r ON r.id = p.order_id WHERE o.event_type = 'PaymentApproved'" > "$D/outbox-rows.txt"
  psql_seed -At -F $'\t' -c "SELECT o.status, count(*) FROM payment_outbox o JOIN payment p ON p.id = o.aggregate_id JOIN r132_run_orders r ON r.id = p.order_id GROUP BY 1 ORDER BY 1" > "$D/outbox-status.tsv"
  psql_seed -At -c "SELECT coalesce(sum(oi.quantity), 0) FROM order_item oi JOIN payment p ON p.order_id = oi.order_id WHERE oi.product_id = '$HOT_PRODUCT' AND p.id IN (SELECT DISTINCT o.aggregate_id FROM payment_outbox o JOIN payment p2 ON p2.id = o.aggregate_id JOIN r132_run_orders r ON r.id = p2.order_id WHERE o.event_type = 'PaymentApproved')" > "$D/expected-stock-drop.txt"
  psql_seed -At -F $'\t' -c "SELECT stock FROM product WHERE id = '$HOT_PRODUCT'" > "$D/stock-after.txt"
  psql_seed -Atc "SELECT count(*) FROM stock_ledger WHERE product_id = '$HOT_PRODUCT'" > "$D/ledger-rows.txt"
  # 토픽 · 데드레터 · 로그
  docker exec kafka kafka-get-offsets --bootstrap-server localhost:9093 --topic payment-events --time -1 > "$D/topic-end-offsets.txt" 2>&1 || true
  docker exec kafka kafka-get-offsets --bootstrap-server localhost:9093 --topic payment-events-dlq --time -1 > "$D/dlq-end-offsets.txt" 2>&1 || true
  docker exec kafka kafka-console-consumer --bootstrap-server localhost:9093 --topic payment-events --from-beginning --timeout-ms 20000 --property print.headers=true --property print.key=true \
    > "$D/topic-records.txt" 2> "$D/topic-records.err" || true
  describe_group > "$D/cg-describe.txt"
  docker exec kafka kafka-topics --bootstrap-server localhost:9093 --describe --topic payment-events > "$D/topic-describe.txt" 2>&1 || true
  local b
  for b in $BACKENDS; do docker logs --timestamps --since "$t0" "${PROJECT}-$b-1" > "$D/$b-full.log" 2>&1 || true; done
  docker inspect -f '{{.Name}} status={{.State.Status}} restarts={{.RestartCount}} started={{.State.StartedAt}} exit={{.State.ExitCode}}' $(for b in $BACKENDS; do echo "${PROJECT}-$b-1"; done) > "$D/containers-end.txt" 2>&1 || true
  docker exec "${PROJECT}-backend1-1" env 2> /dev/null | grep -E '^(TOKEN_REDIS_HOST|SPRING_DATA_REDIS_HOST|PAYMENT_CONSUMER_CONCURRENCY|PAYMENT_EVENTS_PARTITIONS)=' > "$D/backend-env.txt" || true
  psql_seed -c "DROP TABLE IF EXISTS r132_run_orders" > /dev/null
  write_meta "rps=$rps" "ramp_s=$ramp" "hold_s=$hold" "kills=$kills" "kill_first_s=$first" "kill_every_s=$every" "settle_limit_s=$limit" "flash_sale=false" "settle_marks=${SETTLE_MARKS:-0}" "pg_mock=\"${PG_MOCK:-healthy}\""
  summarize "$OUT/summary.json"
}

# ── 데이터베이스 층 핫 로우 ─────────────────────────────────────────────
# 한 문장 = 한 트랜잭션(pgbench 자동 커밋). 문장은 앱의 것 - cond: StockLedger 가 아니라 JPA 가 보내는 조건부 UPDATE(r131 요약의 stock_update_statement.query),
# ledger: StockLedgerRepository.insertLedger, fold(원장 쪽 초당 한 번): lockProductSkipLocked · claimUnapplied · lowerStock · markApplied
hotrowdb_run() {
  local seconds="${SECONDS_PER_CELL:-20}" clients="${CLIENTS:-8 32 64 128}" repeats="${REPEATS:-2}" hold_lock="${HOLD_ROW_LOCK_S:-0}" rep c arm
  log "hotrow-db clients=[$clients] seconds=$seconds repeats=$repeats"
  reseed
  docker exec db mkdir -p /tmp/r132 && for f in cond ledger fold; do docker cp "$ROOT/k6/loadtest/r132-$f.sql" "db:/tmp/r132/$f.sql" > /dev/null || die "docker cp $f"; done
  docker exec db pgbench --version > "$D/pgbench-version.txt" 2>&1
  docker exec db psql -U "$SEED_PG_USER" -d "$SEED_DB" -Atc "SHOW server_version" > "$D/server-version.txt"
  mkdir -p "$D/cells"
  for ((rep = 1; rep <= repeats; rep++)); do
    for c in $clients; do
      for arm in cond ledger; do
        local cd="$D/cells/$arm-$c-$rep" j=$(( c < 8 ? c : 8 ))
        mkdir -p "$cd"
        psql_seed -c "UPDATE product SET stock = 1000000 WHERE id = '$HOT_PRODUCT'" -c "DELETE FROM stock_ledger WHERE product_id = '$HOT_PRODUCT'" > /dev/null || die "reset cell"
        psql_seed -c "VACUUM stock_ledger" > /dev/null; psql_seed -c "VACUUM product" > /dev/null
        local hp=""
        if [ "$hold_lock" -gt 0 ] && [ "$rep" = 1 ] && [ "$arm" = cond ]; then
          psql_seed -c "BEGIN; SELECT 1 FROM product WHERE id = '$HOT_PRODUCT' FOR UPDATE; SELECT pg_sleep($hold_lock); COMMIT;" > /dev/null 2>&1 & hp=$!
          sleep 0.5
        fi
        # 잠금 대기 표본 - 한 psql 연결이 0.2 초마다 같은 문장을 되풀이한다(매번 docker exec 를 새로 치면 CPU 가 찬 때 간격이 늘어난다)
        printf "SELECT count(*) FILTER (WHERE wait_event_type = 'Lock')::int FROM pg_stat_activity WHERE datname = current_database() AND pid <> pg_backend_pid();\n\\\\watch 0.2\n" \
          | docker exec -i -e PGAPPNAME=r132-lock-sampler db psql -U "$SEED_PG_USER" -d "$SEED_DB" -X -q -At > "$cd/lock-samples.txt" 2> /dev/null & local sp=$!
        sleep 1
        local t_start; t_start="$(epoch)"
        docker exec db pgbench -U "$SEED_PG_USER" -d "$SEED_DB" -n -M prepared -c "$c" -j "$j" -T "$seconds" -f "/tmp/r132/$arm.sql" > "$cd/pgbench.txt" 2>&1 & local pb=$!
        local fp=""
        if [ "$arm" = ledger ]; then
          # 원장 쪽 접어 넣기 - 클라이언트 하나가 1 초에 한 번(스크립트 끝의 \sleep 1s). 접어 넣을 id 목록을 문장에 풀어 써야 해서 simple 모드다
          docker exec db pgbench -U "$SEED_PG_USER" -d "$SEED_DB" -n -M simple -c 1 -j 1 -T "$seconds" -f /tmp/r132/fold.sql > "$cd/fold-pgbench.txt" 2>&1 & fp=$!
        fi
        wait "$pb" || echo "pgbench exit $?" >> "$cd/pgbench.txt"
        [ -n "$fp" ] && { wait "$fp" || echo "fold pgbench exit $?" >> "$cd/fold-pgbench.txt"; }
        echo "$(epoch) $t_start" > "$cd/window.epoch"
        psql_seed -Atc "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE application_name = 'r132-lock-sampler'" > /dev/null 2>&1 || true
        wait "$sp" 2> /dev/null || true
        [ -n "$hp" ] && { wait "$hp" 2> /dev/null || true; }
        psql_seed -At -F $'\t' -c "SELECT stock FROM product WHERE id = '$HOT_PRODUCT'" > "$cd/stock-after.txt"
        psql_seed -At -F $'\t' -c "SELECT count(*), count(*) FILTER (WHERE applied) FROM stock_ledger WHERE product_id = '$HOT_PRODUCT'" > "$cd/ledger-rows.tsv"
        log "cell $arm clients=$c repeat=$rep: $(grep -E '^tps' "$cd/pgbench.txt" | tr '\n' ' ')"
      done
    done
  done
  write_meta "seconds=$seconds" "repeats=$repeats" "clients=\"$clients\""
  summarize "$OUT/result.json"
}

# ── 인덱스 계획 ─────────────────────────────────────────────────────────
indexplan_run() {
  reseed
  python3 -B "$ROOT/k6/loadtest/r132-plans.py" "$D" || die "plans"
  write_meta "runs_per_query=5"
  summarize "$OUT/result.json"
}

# ── 저하된 Toss 에서 결제 회로 ──────────────────────────────────────────
circuit_run() {
  local dur="${CB_DURATION:-3m}" vus="${CB_VUS:-50}" users="${CB_USERS:-50}"
  log "circuit duration=$dur vus=$vus users=$users"
  prep() { hot_prep; }
  reseed prep; boot
  curl -fsS -X POST "$WM/__admin/mappings/reset" > /dev/null
  curl -fsS -X DELETE "$WM/__admin/requests" > /dev/null
  # 저하된 모드 = k6/wiremock/degraded/mappings/confirm.json(승인 · 취소 모두 5000 ms 지연 뒤 500) - 이 실행이 올린 파일 그대로 모의에 얹는다
  curl -fsS -X POST "$WM/__admin/mappings/import" -H 'Content-Type: application/json' -d @k6/wiremock/degraded/mappings/confirm.json > "$D/mock-import.log" || die "wiremock import"
  curl -fsS "$WM/__admin/mappings" > "$D/mock-mappings.json"
  # 얹은 뒤 실제로 어떻게 답하는지 한 번 불러 본다(답 코드 · 걸린 시간)
  curl -s -o /dev/null -w '%{http_code} %{time_total}\n' -X POST "$WM/v1/payments/confirm" -H 'Content-Type: application/json' -d '{"paymentKey":"probe","orderId":"probe","amount":1}' > "$D/mock-probe.txt"
  curl -fsS -X DELETE "$WM/__admin/requests" > /dev/null
  write_condition "$D"
  local t0; t0="$(date -u +%FT%TZ)"; echo "$t0" > "$D/start.txt"
  psql_seed -c "SELECT pg_stat_statements_reset()" > /dev/null
  k6 run -q --no-usage-report -e BASE_URL=http://localhost/api/v1 -e HOT_PRODUCT_ID="$HOT_PRODUCT" -e USERS="$users" -e VUS="$vus" -e DURATION="$dur" \
    --summary-export "$D/k6-summary-export.json" k6/scripts/circuit-breaker-test.js > "$D/k6.log" 2>&1 || echo "k6 exit $?" >> "$D/k6.log"
  sleep 5
  curl -fsS "$WM/__admin/requests?limit=100000" > "$D/wiremock-requests.json"
  curl -fsS -X POST "$WM/__admin/mappings/reset" > /dev/null
  docker logs --timestamps --since "$t0" "${PROJECT}-backend1-1" 2>&1 | grep 'CB_STATE_CHANGE' > "$D/backend-cb.log" || true
  docker logs --since "$t0" "${PROJECT}-backend1-1" > "$D/backend1-full.log" 2>&1 || true
  write_meta "duration=\"$dur\"" "vus=$vus" "users=$users"
  summarize "$OUT/summary.json"
}

stack_up
case "$KIND" in
  crash) crash_run ;;
  hotrow-db) hotrowdb_run ;;
  index-plan) indexplan_run ;;
  circuit) circuit_run ;;
esac
echo "== $(date -u +%T) $KIND done: $OUT"
