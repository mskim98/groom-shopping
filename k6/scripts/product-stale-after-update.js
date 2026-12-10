import http from 'k6/http';
import {sleep} from 'k6';
import {Counter, Trend} from 'k6/metrics';
import {SharedArray} from 'k6/data';

/**
 * 갱신 뒤 다른 서버의 옛 값 - 서버 1 에서 상품 이름을 바꾸고 서버 2 를 20ms 간격으로 읽어 옛 이름이 온 횟수와 마지막으로 온 시각(갱신 응답 뒤 ms)을 센다
 * 갱신 전에도 같은 간격으로 읽어 서버 2 의 L1 이 자기 주기대로 도는 상태에서 아무 시점에 바꾼다
 * 환경 변수: PRODUCT_IDS_FILE(필수) · UPDATES(30) · WRITE_BASE · READ_BASE · TTL_MS(갱신 전 읽기 시간의 기준, 1000) · POLL_MS(갱신 뒤 읽는 시간, 기본 TTL 의 두 배·최소 1.5초) · SUMMARY_FILE
 * MODE=stock 이면 이름 대신 재고를 1 늘리고(PATCH …/stock/increase - 엔티티 저장 경로) 서버 2 가 갱신 응답의 재고와 다른 값을 준 횟수를 센다. 플래시 상품(409)은 건너뛴다
 * LOAD_RATE > 0 이면 갱신과 함께 초당 LOAD_RATE 건의 조회(BASE_URL, 같은 목록에서 Zipf s=1.0)를 LOAD_S 초 동안 보낸다. 갱신 대상은 목록 앞에서부터라 가장 많이 읽히는 상품이다
 */
const WRITE = __ENV.WRITE_BASE || 'http://backend1:8080/api/v1';
const READ = __ENV.READ_BASE || 'http://backend2:8080/api/v1';
const UPDATES = parseInt(__ENV.UPDATES || '30', 10);
const TTL_MS = parseInt(__ENV.TTL_MS || '1000', 10);
const SUMMARY_FILE = __ENV.SUMMARY_FILE || 'stale-summary.json';
const STOCK = __ENV.MODE === 'stock';
const POLL_MS = parseInt(__ENV.POLL_MS || String(Math.max(1500, TTL_MS * 2)), 10);
const LOAD_RATE = parseInt(__ENV.LOAD_RATE || '0', 10);
const LOAD_S = parseInt(__ENV.LOAD_S || '400', 10);
const ids = new SharedArray('ids', () => open(__ENV.PRODUCT_IDS_FILE).split('\n').map((s) => s.trim()).filter((s) => s));
const pollsAfter = new Counter('polls_after_1s');
const staleAfter = new Counter('stale_after_1s');
const updated = new Counter('updates_done');
const loadBad = new Counter('load_bad');

const polls = new Counter('polls_1s');
const stale = new Counter('stale_1s');
const staleAll = new Counter('stale_total');
const age = new Trend('stale_last_ms', true);

const scenarios = {updates: {executor: 'per-vu-iterations', vus: 1, iterations: UPDATES, maxDuration: '20m', startTime: LOAD_RATE ? '15s' : '0s'}};
if (LOAD_RATE) {
    scenarios.load = {executor: 'constant-arrival-rate', exec: 'load', rate: LOAD_RATE, timeUnit: '1s', duration: LOAD_S + 's', preAllocatedVUs: 1000, maxVUs: 1000};
}
export const options = {scenarios, summaryTrendStats: ['avg', 'p(50)', 'p(95)', 'max']};

// 1/x 의 연속 분포에서 뽑아 반올림한 순위를 구간 적분 대비 1/r 의 비로 받아들인다 - product-detail-final.js 와 같다
function zipfRank(n) {
    for (;;) {
        const x = 0.5 * Math.pow((n + 0.5) / 0.5, Math.random());
        const r = Math.min(n, Math.max(1, Math.floor(x + 0.5)));
        if (Math.random() * Math.log((r + 0.5) / (r - 0.5)) <= 1 / r) return r;
    }
}

export function load() {
    const res = http.get((__ENV.BASE_URL || 'http://localhost/api/v1') + '/product/' + ids[zipfRank(ids.length) - 1], {tags: {name: 'load'}});
    if (res.status !== 200) loadBad.add(1);
}

export function setup() {
    const res = http.post(WRITE + '/auth/login', JSON.stringify({email: 'admin@test.com', password: 'loadtest123!'}),
        {headers: {'Content-Type': 'application/json'}});
    if (res.status !== 200) throw new Error('관리자 로그인 실패 ' + res.status);
    return {token: res.json('accessToken'), stamp: Date.now()};
}

function read(id) {
    const r = http.get(READ + '/product/' + id, {tags: {name: 'stale_read'}});
    if (r.status !== 200) throw new Error('read ' + r.status);
    return r.json(STOCK ? 'stock' : 'name');
}

export default function (data) {
    const id = ids[__ITER % ids.length];
    const until = Date.now() + TTL_MS + Math.random() * TTL_MS;
    while (Date.now() < until) {
        read(id);
        sleep(0.02);
    }
    const name = 'stale-' + data.stamp + '-' + __ITER;
    const auth = {headers: {'Content-Type': 'application/json', Authorization: 'Bearer ' + data.token}, tags: {name: 'update'}};
    const res = STOCK ? http.patch(WRITE + '/product/' + id + '/stock/increase?amount=1', null, auth)
        : http.patch(WRITE + '/product/' + id, JSON.stringify({name}), auth);
    if (STOCK && res.status === 409) return;
    if (res.status !== 200) throw new Error('update ' + res.status + ' ' + res.body);
    const expected = STOCK ? res.json('stock') : name;
    const done = Date.now();
    let last = 0;
    updated.add(1);
    while (Date.now() - done < POLL_MS) {
        const sent = Date.now() - done;
        const old = read(id) !== expected;
        if (sent < 1000) {
            polls.add(1);
            stale.add(old ? 1 : 0);
        } else {
            pollsAfter.add(1);
            staleAfter.add(old ? 1 : 0);
        }
        if (old) {
            staleAll.add(1);
            last = sent;
        }
        sleep(0.02);
    }
    age.add(last);
}

export function handleSummary(data) {
    const m = data.metrics;
    const v = (n) => (m[n] ? m[n].values.count : 0);
    return {[SUMMARY_FILE]: JSON.stringify({
        updates: UPDATES, updates_done: v('updates_done'), ttl_ms: TTL_MS, poll_ms: POLL_MS, load_rate: LOAD_RATE,
        polls_1s: v('polls_1s'), stale_1s: v('stale_1s'), polls_after_1s: v('polls_after_1s'), stale_after_1s: v('stale_after_1s'), stale_total: v('stale_total'),
        requests_total: v('http_reqs'), load_bad: v('load_bad'), dropped: v('dropped_iterations'),
        last_stale_ms: m.stale_last_ms.values,
    }, null, 2)};
}
