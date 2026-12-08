import http from 'k6/http';
import {sleep} from 'k6';
import {Counter, Trend} from 'k6/metrics';

/**
 * 갱신 뒤 다른 서버의 옛 값 - 서버 1 에서 상품 이름을 바꾸고 서버 2 를 20ms 간격으로 읽어 옛 이름이 온 횟수와 마지막으로 온 시각(갱신 응답 뒤 ms)을 센다
 * 갱신 전에도 같은 간격으로 읽어 서버 2 의 L1 이 자기 주기대로 도는 상태에서 아무 시점에 바꾼다
 * 환경 변수: PRODUCT_IDS_FILE(필수) · UPDATES(30) · WRITE_BASE · READ_BASE · TTL_MS(갱신 전 읽기 시간의 기준, 1000) · SUMMARY_FILE
 */
const WRITE = __ENV.WRITE_BASE || 'http://backend1:8080/api/v1';
const READ = __ENV.READ_BASE || 'http://backend2:8080/api/v1';
const UPDATES = parseInt(__ENV.UPDATES || '30', 10);
const TTL_MS = parseInt(__ENV.TTL_MS || '1000', 10);
const SUMMARY_FILE = __ENV.SUMMARY_FILE || 'stale-summary.json';
const ids = open(__ENV.PRODUCT_IDS_FILE).split('\n').map((s) => s.trim()).filter((s) => s);

const polls = new Counter('polls_1s');
const stale = new Counter('stale_1s');
const staleAll = new Counter('stale_total');
const age = new Trend('stale_last_ms', true);

export const options = {vus: 1, iterations: UPDATES, summaryTrendStats: ['avg', 'p(50)', 'p(95)', 'max']};

export function setup() {
    const res = http.post(WRITE + '/auth/login', JSON.stringify({email: 'admin@test.com', password: 'loadtest123!'}),
        {headers: {'Content-Type': 'application/json'}});
    if (res.status !== 200) throw new Error('관리자 로그인 실패 ' + res.status);
    return {token: res.json('accessToken'), stamp: Date.now()};
}

function read(id) {
    const r = http.get(READ + '/product/' + id, {tags: {name: 'stale_read'}});
    if (r.status !== 200) throw new Error('read ' + r.status);
    return r.json('name');
}

export default function (data) {
    const id = ids[__ITER % ids.length];
    const until = Date.now() + TTL_MS + Math.random() * TTL_MS;
    while (Date.now() < until) {
        read(id);
        sleep(0.02);
    }
    const name = 'stale-' + data.stamp + '-' + __ITER;
    const res = http.patch(WRITE + '/product/' + id, JSON.stringify({name}),
        {headers: {'Content-Type': 'application/json', Authorization: 'Bearer ' + data.token}, tags: {name: 'update'}});
    if (res.status !== 200) throw new Error('update ' + res.status + ' ' + res.body);
    const done = Date.now();
    let last = 0;
    // TTL 의 두 배(최소 1.5초)까지 읽는다
    while (Date.now() - done < Math.max(1500, TTL_MS * 2)) {
        const sent = Date.now() - done;
        const old = read(id) !== name;
        if (sent < 1000) {
            polls.add(1);
            stale.add(old ? 1 : 0);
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
        updates: UPDATES, ttl_ms: TTL_MS, polls_1s: v('polls_1s'), stale_1s: v('stale_1s'), stale_total: v('stale_total'),
        last_stale_ms: m.stale_last_ms.values,
    }, null, 2)};
}
