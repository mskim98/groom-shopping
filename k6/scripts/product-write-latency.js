import http from 'k6/http';
import {Trend, Counter} from 'k6/metrics';

/**
 * 상품 등록 · 수정 쓰기 지연 - 관리자 토큰으로 한 반복에 등록 1건(POST /product, multipart 의 product 부분) 뒤 그 상품의 이름 수정 1건(PATCH)
 * 일정한 도착률(RATE 반복/초 x HOLD_S 초). 만든 상품의 이름은 'g10-' 로 시작해 실행기가 회차 뒤 지운다
 * 환경 변수: RATE(50) · HOLD_S(60) · MAX_VUS(200) · BASE_URL · SUMMARY_FILE
 */
const BASE_URL = __ENV.BASE_URL || 'http://localhost/api/v1';
const RATE = parseInt(__ENV.RATE || '50', 10);
const HOLD_S = parseInt(__ENV.HOLD_S || '60', 10);
const MAX_VUS = parseInt(__ENV.MAX_VUS || '200', 10);
const SUMMARY_FILE = __ENV.SUMMARY_FILE || 'write-summary.json';
const WORDS = ['무선 이어폰', '기계식 키보드', '게이밍 마우스', '보조 배터리', '노트북 거치대', '블루투스 스피커', '모니터 암', '스마트 워치'];

const createMs = new Trend('create_ms', true);
const updateMs = new Trend('update_ms', true);
const bad = new Counter('bad');

export const options = {
    summaryTrendStats: ['avg', 'med', 'p(95)', 'p(99)', 'max', 'count'],
    scenarios: {write: {executor: 'constant-arrival-rate', rate: RATE, timeUnit: '1s', duration: HOLD_S + 's', preAllocatedVUs: MAX_VUS, maxVUs: MAX_VUS}},
};

export function setup() {
    const res = http.post(BASE_URL + '/auth/login', JSON.stringify({email: 'admin@test.com', password: 'loadtest123!'}),
        {headers: {'Content-Type': 'application/json'}});
    if (res.status !== 200) throw new Error('관리자 로그인 실패 ' + res.status);
    return {token: res.json('accessToken')};
}

function name() {
    return 'g10-' + WORDS[Math.floor(Math.random() * WORDS.length)] + ' ' + Math.random().toString(36).slice(2, 10);
}

export default function (data) {
    const auth = {Authorization: 'Bearer ' + data.token};
    const product = JSON.stringify({name: name(), description: 'g10 write latency', price: 1000, stock: 10, category: 'GENERAL'});
    const created = http.post(BASE_URL + '/product', {product: http.file(product, 'product.json', 'application/json')},
        {headers: auth, tags: {name: 'create'}});
    if (created.status !== 200 && created.status !== 201) {
        bad.add(1);
        return;
    }
    createMs.add(created.timings.duration);
    const updated = http.patch(BASE_URL + '/product/' + created.json('productId'), JSON.stringify({name: name()}),
        {headers: Object.assign({'Content-Type': 'application/json'}, auth), tags: {name: 'update'}});
    if (updated.status !== 200) {
        bad.add(1);
        return;
    }
    updateMs.add(updated.timings.duration);
}

export function handleSummary(data) {
    const v = (n) => (data.metrics[n] || {}).values || {};
    const out = {rate: RATE, hold_s: HOLD_S, create: v('create_ms'), update: v('update_ms'), bad: v('bad').count || 0,
        dropped: v('dropped_iterations').count || 0};
    return {[SUMMARY_FILE]: JSON.stringify(out, null, 2), stdout: 'write ' + JSON.stringify(out) + '\n'};
}
