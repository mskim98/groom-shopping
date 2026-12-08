# r134 대시보드 패널 목록 - 패널 한 개가 캡처 한 장. 번호: 묶음 x 10 + 순번 (G9 = 90번대)
# k6 지표는 끝난 계열이 5분 동안 마지막 값으로 남으므로 max_over_time(…[4s]) 로 읽어 실행 구간만 그린다
S1 = 'instance="backend1:8080",job="measure-backend"'


def during(conds, expr):
    """측정 실행(cond)이 요청을 보내는 시각만 남긴다 - 예열 · 앞 실행의 잔여 계열을 그리지 않는다"""
    return f'({expr}) and on() count(max_over_time(k6_http_reqs_total{{cond=~"{conds}"}}[4s]))'


def hit(level):
    h = f'sum(rate(product_detail_cache_{level}_hit_total[10s]))'
    m = f'sum(rate(product_detail_cache_{level}_miss_total[10s]))'
    return during('after-1000', f'100 * {h} / ({h} + {m})')


PANELS = {
    91: {'title': 'L1 적재 전 · 후 힙 사용량과 GC 뒤 바닥값 (서버 1, 상품 50,040종)', 'unit': 'bytes', 'calcs': ['lastNotNull', 'max'],
         'q': [(f'sum(jvm_memory_used_bytes{{area="heap",{S1}}})', '힙 사용량'),
               (f'max(jvm_gc_live_data_size_bytes{{{S1}}})', 'GC 뒤 바닥값(old 영역)')]},
    92: {'title': '힙 덤프 retained 크기 상위 객체와 L1 캐시 (서버 1, 상품 50,040종 적재)', 'unit': 'bytes', 'type': 'bargauge',
         'q': [('sort_desc(r134_heap_retained_bytes)', '{{object}}')]},
    93: {'title': 'L1 · L2 적중률 (%, 서버 2대 합, L1 만료 1초, 상세 조회 초당 2,000건)', 'unit': 'percent', 'calcs': ['mean', 'min'],
         'q': [(hit('l1'), 'L1 적중률'), (hit('l2'), 'L2 적중률(L1 부적중 중)')]},
    94: {'title': '상품 상세 조회 p95 응답 시간 (캐시 도입 전 · 후, 초당 2,000건)', 'unit': 's', 'calcs': ['max', 'mean'],
         'q': [('max(max_over_time(k6_http_req_duration_p95{cond="before"}[4s]))', '캐시 도입 전'),
               ('max(max_over_time(k6_http_req_duration_p95{cond="after-1000"}[4s]))', '도입 후 (L1 1초)')]},
    95: {'title': 'Redis 처리 명령 수 (건/초, 캐시 도입 전 → 후)', 'unit': 'ops', 'calcs': ['max', 'mean'],
         'q': [(during('before', 'sum(rate(redis_commands_processed_total[10s]))'), '캐시 도입 전'),
               (during('after-1000', 'sum(rate(redis_commands_processed_total[10s]))'), '도입 후 (L1 1초)')]},
}
