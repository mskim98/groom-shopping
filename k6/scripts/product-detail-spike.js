import http from 'k6/http';
import exec from 'k6/execution';
import {Trend, Counter} from 'k6/metrics';
import {SharedArray} from 'k6/data';

/**
 * 상품 상세 조회 - 갑자기 몇 개 상품에 몰리는 부하(R134-75). 같은 도착률(RATE)로 세 구간을 이어 보낸다
 *   앞(SPIKE_PRE_S 2분): Zipf(s=1.0) 만   ·   몰림(SPIKE_S 2분): 요청의 절반은 처음 보는 상품 HOT_COUNT 개(순위 HOT_START 부터)에 고르게, 절반은 Zipf   ·   뒤(SPIKE_POST_S 1분): Zipf 만
 * 몰림 상품은 순위 목록 가운데(기본 500,000~500,004 번째)의 고정 5개이고, Zipf 뽑기에서는 항상 뺀다 - 몰림 전에는 한 번도 요청되지 않는다
 * 환경 변수: PRODUCT_IDS_FILE(필수) · RATE · RAMP_S · MAX_VUS · BASE_URL · SUMMARY_FILE · SPIKE_PRE_S · SPIKE_S · SPIKE_POST_S · HOT_START · HOT_COUNT
 * 구간 판정은 시나리오 시작 시각(exec.scenario.startTime)에서 잰다. 응답 시간은 램프 뒤에 시작한 요청만 구간별로 모은다
 */
const BASE_URL = __ENV.BASE_URL || 'http://localhost/api/v1';
const RATE = parseInt(__ENV.RATE || '4000', 10);
const RAMP_S = parseInt(__ENV.RAMP_S || '5', 10);
const MAX_VUS = parseInt(__ENV.MAX_VUS || '1000', 10);
const PRE_S = parseInt(__ENV.SPIKE_PRE_S || '120', 10);
const SPIKE_S = parseInt(__ENV.SPIKE_S || '120', 10);
const POST_S = parseInt(__ENV.SPIKE_POST_S || '60', 10);
const HOT_START = parseInt(__ENV.HOT_START || '500000', 10);
const HOT_COUNT = parseInt(__ENV.HOT_COUNT || '5', 10);
const SUMMARY_FILE = __ENV.SUMMARY_FILE || 'spike-summary.json';
const PHASES = ['pre', 'spike', 'post'];

const ids = new SharedArray('ids', () => open(__ENV.PRODUCT_IDS_FILE).split('\n').map((s) => s.trim()).filter((s) => s.length > 0));
const lat = {};
const ok = {};
const bad = {};
for (const p of PHASES) {
    lat[p] = new Trend('detail_ms_' + p, true);
    ok[p] = new Counter('detail_ok_' + p);
    bad[p] = new Counter('detail_bad_' + p);
}
const hotLat = new Trend('detail_ms_hot', true);
const t0 = new Trend('scenario_start_ms');

function zipfRank(n) {
    for (;;) {
        const x = 0.5 * Math.pow((n + 0.5) / 0.5, Math.random());
        const r = Math.min(n, Math.max(1, Math.floor(x + 0.5)));
        if (Math.random() * Math.log((r + 0.5) / (r - 0.5)) <= 1 / r) return r;
    }
}

function zipfColdSafe(n) {
    for (;;) {
        const r = zipfRank(n);
        if (r < HOT_START || r >= HOT_START + HOT_COUNT) return r;
    }
}

export const options = {
    summaryTrendStats: ['avg', 'p(95)', 'p(99)', 'max', 'count'],
    scenarios: {
        detail: {
            executor: 'ramping-arrival-rate', startRate: 1, timeUnit: '1s', preAllocatedVUs: MAX_VUS, maxVUs: MAX_VUS,
            stages: [{target: RATE, duration: RAMP_S + 's'}, {target: RATE, duration: (PRE_S + SPIKE_S + POST_S) + 's'}],
        },
    },
};

export default function () {
    if (exec.vu.iterationInScenario === 0) t0.add(exec.scenario.startTime);
    const started = Date.now();
    const elapsed = (started - exec.scenario.startTime) / 1000 - RAMP_S;
    const phase = elapsed < 0 ? null : elapsed < PRE_S ? 'pre' : elapsed < PRE_S + SPIKE_S ? 'spike' : 'post';
    const hot = phase === 'spike' && Math.random() < 0.5;
    const rank = hot ? HOT_START + Math.floor(Math.random() * HOT_COUNT) : zipfColdSafe(ids.length);
    const res = http.get(BASE_URL + '/product/' + ids[rank - 1], {tags: {name: 'product_detail'}});
    if (phase === null) return;
    lat[phase].add(res.timings.duration);
    if (hot) hotLat.add(res.timings.duration);
    if (res.status === 200) ok[phase].add(1); else bad[phase].add(1);
}

export function handleSummary(data) {
    const m = data.metrics;
    const out = {rate: RATE, products: ids.length, pre_s: PRE_S, spike_s: SPIKE_S, post_s: POST_S, hot_start: HOT_START, hot_count: HOT_COUNT,
        dropped_iterations: m.dropped_iterations ? m.dropped_iterations.values.count : 0, max_vus: m.vus_max ? m.vus_max.values.max : null, phases: {}};
    const secs = {pre: PRE_S, spike: SPIKE_S, post: POST_S};
    for (const p of PHASES) {
        const t = m['detail_ms_' + p];
        out.phases[p] = {requests: t ? t.values.count : 0, ok: m['detail_ok_' + p] ? m['detail_ok_' + p].values.count : 0,
            bad: m['detail_bad_' + p] ? m['detail_bad_' + p].values.count : 0, rps: t ? t.values.count / secs[p] : 0,
            p95_ms: t ? t.values['p(95)'] : null, p99_ms: t ? t.values['p(99)'] : null};
    }
    out.scenario_start_ms = m.scenario_start_ms ? m.scenario_start_ms.values.avg : null;
    const h = m.detail_ms_hot;
    out.hot = {requests: h ? h.values.count : 0, p95_ms: h ? h.values['p(95)'] : null, p99_ms: h ? h.values['p(99)'] : null, avg_ms: h ? h.values.avg : null};
    return {[SUMMARY_FILE]: JSON.stringify(out, null, 2)};
}
