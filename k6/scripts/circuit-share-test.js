import http from 'k6/http';
import {sleep} from 'k6';
import {Counter} from 'k6/metrics';

/**
 * 서버 간 OPEN 공유 - 서버 1 에만 결제 확정을 보내 회로를 연 뒤, 서버 2 에만 확정을 보낸다
 * PG(가짜)는 500 을 돌려주는 상태. 서버 2 의 요청이 PG 에 닿았는지는 실행기가 WireMock 요청 기록으로 센다(paymentKey 접두어 s1_ · s2_)
 * 환경 변수: PRODUCT_ID(필수) · FIRST(20) 서버 1 에 보낼 수 · SECOND(20) 서버 2 에 보낼 수 · SUMMARY_FILE
 */
const A = 'http://backend1:8080/api/v1';
const B = 'http://backend2:8080/api/v1';
const FIRST = parseInt(__ENV.FIRST || '20', 10);
const SECOND = parseInt(__ENV.SECOND || '20', 10);
const SUMMARY_FILE = __ENV.SUMMARY_FILE || 'share-summary.json';
const status = new Counter('share_status');

export const options = {vus: 1, iterations: 1, setupTimeout: '300s'};
const json = (token) => ({headers: Object.assign({'Content-Type': 'application/json'}, token ? {Authorization: 'Bearer ' + token} : {})});

export function setup() {
    const orders = [];
    for (let i = 0; i < FIRST + SECOND; i++) {
        const login = http.post(A + '/auth/login', JSON.stringify({email: 'seed_' + (i + 1) + '@test.com', password: 'loadtest123!'}), json());
        const token = login.json('accessToken');
        const cart = http.get(A + '/cart', json(token));
        const items = cart.status === 200 ? (cart.json('items') || []) : [];
        if (items.length) {
            http.del(A + '/cart/remove', JSON.stringify({items: items.map((it) => ({productId: it.productId, quantity: it.quantity}))}), json(token));
        }
        http.post(A + '/cart/add', JSON.stringify({productId: __ENV.PRODUCT_ID, quantity: 1}), json(token));
        const order = http.post(A + '/order', JSON.stringify({couponId: null}), json(token));
        if (order.status !== 201) throw new Error('order ' + order.status + ' ' + order.body);
        orders.push({token, orderId: order.json('orderId'), amount: order.json('totalAmount')});
    }
    return {orders};
}

export default function (data) {
    data.orders.forEach((o, i) => {
        const server = i < FIRST ? 1 : 2;
        // 서버 1 이 연 뒤 공유 키가 쓰일 틈을 둔다
        if (i === FIRST) sleep(2);
        const res = http.post((server === 1 ? A : B) + '/payment/confirm',
            JSON.stringify({paymentKey: 's' + server + '_' + Date.now() + '_' + i, orderId: o.orderId, amount: o.amount}), json(o.token));
        console.log('server=' + server + ' status=' + res.status + ' ms=' + Math.round(res.timings.duration));
        status.add(1);
    });
}
