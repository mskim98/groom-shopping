# r134 대시보드 패널 목록 - 패널 한 개가 캡처 한 장. 번호: 묶음 x 10 + 순번 (G9 = 90번대)
# k6 지표는 끝난 계열이 5분 동안 마지막 값으로 남으므로 max_over_time(…[4s]) 로 읽어 실행 구간만 그린다
S1 = 'instance="backend1:8080",job="measure-backend"'


def during(conds, expr):
    """측정 실행(cond)이 요청을 보내는 시각만 남긴다 - 예열 · 앞 실행의 잔여 계열을 그리지 않는다"""
    return f'({expr}) and on() count(max_over_time(k6_http_reqs_total{{cond=~"{conds}"}}[4s]))'


def hit(level):
    h = f'sum(rate(product_detail_cache_{level}_hit_total[10s]))'
    m = f'sum(rate(product_detail_cache_{level}_miss_total[10s]))'
    return during('l1-l2', f'100 * {h} / ({h} + {m})')


# G9 비교 조건 (k6 cond 태그, 범례)
G9_CONDS = (('before', '캐시 없음'), ('l1-only', 'L1 만'), ('l1-l2', 'L1+L2'))

# (구간 표시 태그, 그 표시를 그릴 패널)
ANNOTATIONS = [('G1', [11]), ('G1F', [12, 13]), ('G2', [21, 22]), ('G3', [31]), ('G4', [41]), ('G5-circuit', [51, 53]), ('G5-bulkhead', [52]),
               ('G6', [61, 62]), ('G7', [71, 72]), ('G9', [91, 93, 94, 95, 96, 97, 98, 99])]


_OFFSET = 'kafka_topic_partition_current_offset{topic="coupon-issue-requests"}'
PUBLISHED = f'sum({_OFFSET}) - sum({_OFFSET} @ start())'
COUPON_LAG = 'max(kafka_consumergroup_lag_sum{consumergroup="coupon-issue-group"})'

PANELS = {
    11: {'title': '결제 이벤트 컨슈머 랙 · Outbox PENDING 행 수 (건, 초당 30건 확정 중 서버 강제 종료 10회)', 'unit': 'short', 'calcs': ['max'],
         'q': [('sum(kafka_consumergroup_lag{consumergroup="payment-event-group",topic="payment-events"})', '컨슈머 랙'),
               ('max(r134_outbox_pending)', 'Outbox PENDING 행')]},
    12: {'title': 'DLQ 적재 수 · 처리 실패(재시도 포함) 횟수 (누계, 건) — 장애 주입', 'unit': 'short', 'calcs': ['max'], 'points': 'never', 'span': 20000,
         'q': [('sum(kafka_topic_partition_current_offset{topic="payment-events-dlq"}) - scalar(sum(kafka_topic_partition_current_offset{topic="payment-events-dlq"} @ start()))', 'DLQ 적재 누계'),
               ('sum(spring_kafka_listener_seconds_count{name=~"payment-event-listener.*",result="failure"})', '처리 실패 누계')]},
    13: {'title': 'DB 읽기 실패 30초 — 컨슈머 랙(건)과 db-ledger 회로 OPEN 서버 수', 'unit': 'short', 'calcs': ['max'],
         'q': [('sum(kafka_consumergroup_lag{consumergroup="payment-event-group",topic="payment-events"})', '컨슈머 랙'),
               ('sum(resilience4j_circuitbreaker_state{name="db-ledger",state="open"})', '회로 OPEN 서버 수')]},
    14: {'title': '서버 강제 종료 10회 부하 뒤 DB 대조 (건, 2회 평균, 미완료 = PG 승인됐는데 DONE 아님) — Outbox 도입 전(재구성) · 후', 'unit': 'short', 'type': 'bargauge',
         'q': [(f'r134_g1_count{{order="{o}"}}', '{{series}}') for o in ('1b', '1a', '2b', '2a', '3b', '3a')]},
    21: {'title': '보상 행 상태별 건수와 30초(배치 1회차)당 PG 취소 성공 수 (건) — 후처리 실패 200건', 'unit': 'short', 'calcs': ['max', 'lastNotNull'],
         'q': [('sum(r134_compensation_rows{label="PENDING"}) or vector(0)', '대기 (PENDING)'),
               ('sum(r134_compensation_rows{label="PROCESSING"}) or vector(0)', '처리 중 (PROCESSING)'),
               ('sum(r134_compensation_rows{label="SUCCEEDED"}) or vector(0)', '취소 완료 (SUCCEEDED)'),
               ('sum(r134_compensation_rows{label="FAILED"}) or vector(0)', '취소 실패 (FAILED)'),
               ('clamp_min((sum(r134_compensation_rows{label="SUCCEEDED"}) or vector(0)) - (sum(r134_compensation_rows{label="SUCCEEDED"} offset 30s) or vector(0)), 0)', '직전 30초에 늘어난 취소 완료')]},
    22: {'title': '취소 서킷(toss-cancel) OPEN 서버 수와 배치 회차 누계 (PG 취소 500 주입)', 'unit': 'short', 'calcs': ['max'],
         'q': [('sum(resilience4j_circuitbreaker_state{name="toss-cancel",state="open"})', '서킷 OPEN 서버 수'),
               ('r134_log_total{label="comp_batch_skip"} - r134_log_total{label="comp_batch_skip"} @ start()', 'OPEN 이라 생략한 회차(누계, 서버 2대 합)'),
               ('r134_log_total{label="comp_batch_run"} - r134_log_total{label="comp_batch_run"} @ start()', '실행한 회차(누계, 서버 2대 합)')]},
    31: {'title': '승인 요청 표시가 남은 결제 수와 대사 작업이 복구한 결제 누계 (건) — 부하 중 서버 강제 종료 10회', 'unit': 'short', 'calcs': ['max', 'lastNotNull'],
         'q': [('max(r134_pending_marker)', '표시가 남은 PENDING 결제'),
               ('r134_log_total{label="reconciled"} - r134_log_total{label="reconciled"} @ start()', '대사 작업이 기록한 결제(이 실행 누계)')]},
    41: {'title': 'PostgreSQL 잠금 대기 세션 수 (pg_stat_activity, 상품 1종 집중) — 조건부 UPDATE 대 원장 방식', 'unit': 'short', 'calcs': ['max', 'mean'],
         'q': [(during('g4-update-.*', 'max(r134_lock_wait_sessions)'), '조건부 UPDATE'),
               (during('g4-ledger-.*', 'max(r134_lock_wait_sessions)'), '원장 방식')]},
    61: {'title': '선착순 쿠폰 5,000 요청(수량 100) — Kafka 발행 누계 · DB 확정 행 · 컨슈머 랙 (건)', 'unit': 'short', 'calcs': ['max', 'lastNotNull'],
         'q': [(PUBLISHED, '발행(토픽 적재) 누계'), ('max(r134_coupon_issued_rows)', '확정(DB 발급 행, 쿠폰별)'), (COUPON_LAG, '컨슈머 랙')]},
    62: {'title': '컨슈머를 세운 채 5만 건 적재 뒤 재개 — 랙 · DB 확정 행 (건)', 'unit': 'short', 'calcs': ['max', 'lastNotNull'],
         'q': [(COUPON_LAG, '컨슈머 랙'), ('max(r134_coupon_issued_rows)', '확정(DB 발급 행)')]},
    71: {'title': '주 Redis 10초 정지 중 쿠폰 발급(초당 100건) — 발행 누계 · 확정 행 · 랙 (건) · 서킷 OPEN 서버 수', 'unit': 'short', 'calcs': ['max', 'lastNotNull'],
         'q': [(PUBLISHED, '발행(토픽 적재) 누계'), ('max(r134_coupon_issued_rows)', '확정(DB 발급 행, 쿠폰별)'), (COUPON_LAG, '컨슈머 랙'),
               ('sum(resilience4j_circuitbreaker_state{name="redis-coupon",state="open"})', '쿠폰 Redis 서킷 OPEN 서버 수')]},
    72: {'title': '주 Redis 10초 정지 중 401 응답(건/초)과 쿠폰 Redis 서킷 OPEN 서버 수 — 토큰 저장소 분리(왼쪽) · 공용(오른쪽)', 'unit': 'short', 'calcs': ['max'],
         'q': [('sum(rate(http_server_requests_seconds_count{job="measure-backend",status="401"}[6s])) or vector(0)', '401 응답/초'),
               ('sum(resilience4j_circuitbreaker_state{name="redis-coupon",state="open"})', '쿠폰 Redis 서킷 OPEN 서버 수')]},
    51: {'title': 'PG 장애(500 · 5초) 중 PG 호출 수(건/초)와 서킷 OPEN 서버 수 — 격리 켬 · 끔', 'unit': 'short', 'calcs': ['max', 'mean'],
         'q': [(during('circuit-on', 'sum(rate(resilience4j_circuitbreaker_calls_seconds_count{name="toss"}[20s]))'), '켬 · PG 호출/초'),
               (during('circuit-off', 'sum(rate(resilience4j_circuitbreaker_calls_seconds_count{name="toss"}[20s]))'), '끔 · PG 호출/초'),
               (during('circuit-on', 'sum(resilience4j_circuitbreaker_state{name="toss",state="open"})'), '켬 · OPEN 서버 수'),
               (during('circuit-off', 'sum(resilience4j_circuitbreaker_state{name="toss",state="open"})'), '끔 · OPEN 서버 수')]},
    52: {'title': 'PG 5초 지연 · 동시 200건 — bulkhead 사용 자리와 Tomcat 처리 중 스레드(서버 2대 합) 켬 · 끔', 'unit': 'short', 'calcs': ['max'],
         'q': [(during('bulkhead-on', 'sum(resilience4j_bulkhead_max_allowed_concurrent_calls{name="toss"} - resilience4j_bulkhead_available_concurrent_calls{name="toss"})'), '켬 · bulkhead 사용 자리'),
               (during('bulkhead-on', 'sum(tomcat_threads_busy_threads{job="measure-backend"})'), '켬 · 처리 중 스레드'),
               (during('bulkhead-off', 'sum(resilience4j_bulkhead_max_allowed_concurrent_calls{name="toss"} - resilience4j_bulkhead_available_concurrent_calls{name="toss"})'), '끔 · bulkhead 사용 자리'),
               (during('bulkhead-off', 'sum(tomcat_threads_busy_threads{job="measure-backend"})'), '끔 · 처리 중 스레드')]},
    53: {'title': 'PG 장애(500 · 5초) 중 결제 확정 p95 응답 시간 — 격리 켬 · 끔', 'unit': 's', 'calcs': ['max', 'mean'], 'span': 15000,
         'q': [('max(max_over_time(k6_confirm_latency_p95{cond="circuit-on"}[12s]))', '격리 켬'),
               ('max(max_over_time(k6_confirm_latency_p95{cond="circuit-off"}[12s]))', '격리 끔')]},
    91: {'title': 'L1 적재 전 · 후 힙 사용량과 GC 뒤 바닥값 (서버 1, 상품 50,040종)', 'unit': 'bytes', 'calcs': ['lastNotNull', 'max'],
         'q': [(f'sum(jvm_memory_used_bytes{{area="heap",{S1}}})', '힙 사용량'),
               (f'max(jvm_gc_live_data_size_bytes{{{S1}}})', 'GC 뒤 바닥값(old 영역)')]},
    92: {'title': '힙 덤프 retained 크기 상위 객체와 L1 캐시 (서버 1, 상품 50,040종 적재)', 'unit': 'bytes', 'type': 'bargauge',
         'q': [('sort_desc(r134_heap_retained_bytes)', '{{object}}')]},
    93: {'title': 'L1 · L2 적중률 (%, 서버 4대 합, 본문 L1 30초 · L2 5분, 초당 4,000건, 상품 100만 · Zipf)', 'unit': 'percent', 'calcs': ['mean', 'min'],
         'q': [(hit('l1'), 'L1 적중률'), (hit('l2'), 'L2 적중률(L1 부적중 중)')]},
    94: {'title': '상품 상세 조회 p95 응답 시간 (캐시 없음 · L1 만 · L1+L2, 서버 4대, 초당 4,000건)', 'unit': 's', 'calcs': ['max', 'mean'],
         'q': [(f'max(max_over_time(k6_http_req_duration_p95{{cond="{c}"}}[4s]))', n) for c, n in G9_CONDS]},
    95: {'title': 'Redis 처리 명령 수 (건/초, 서버 4대, 초당 4,000건, 상품 100만 · Zipf)', 'unit': 'ops', 'calcs': ['max', 'mean'],
         'q': [(during(c, 'sum(rate(redis_commands_processed_total[10s]))'), n) for c, n in G9_CONDS]},
    96: {'title': '앱 · DB CPU (%, 100 = 코어 1개, 초당 4,000건)', 'unit': 'percent', 'calcs': ['mean', 'max'],
         'q': [(during('|'.join(c for c, _ in G9_CONDS), f'sum(r134_container_cpu_percent{{label=~"{m}"}})'), n)
               for m, n in (('backend.', '앱 (서버 4대 합)'), ('db', 'DB'))]},
    97: {'title': 'DB 연결 획득 수 (건/초, 서버 4대 합, 초당 4,000건)', 'unit': 'ops', 'calcs': ['mean', 'max'],
         'q': [(during(c, 'sum(rate(hikaricp_connections_acquire_seconds_count{job="measure-backend"}[10s]))'), n) for c, n in G9_CONDS]},
    99: {'title': '몰림 — Redis 처리 명령 수 (건/초, 서버 4대, 초당 4,000건: 2분 Zipf → 2분 몰림(절반이 처음 보는 상품 5개) → 1분 Zipf)', 'unit': 'ops', 'calcs': ['max', 'mean'],
         'q': [(during('redis-only|today|new-5000|new-5000-sf', 'sum(rate(redis_commands_processed_total[10s]))'), 'Redis 명령/초')]},
    98: {'title': '상품 상세 서버 처리 시간 평균 (서버 4대, 초당 4,000건)', 'unit': 's', 'calcs': ['mean', 'max'],
         'q': [(during(c, 'sum(rate(http_server_requests_seconds_sum{uri="/v1/product/{id}"}[10s])) / sum(rate(http_server_requests_seconds_count{uri="/v1/product/{id}"}[10s]))'), n)
               for c, n in G9_CONDS]},
}
