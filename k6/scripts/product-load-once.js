import http from 'k6/http';
import exec from 'k6/execution';

/** 상품 id 파일의 상품을 한 번씩 읽어 L1 에 싣는다 - 환경 변수: PRODUCT_IDS_FILE(필수) · VUS(20) · TARGET_URL */
const ids = open(__ENV.PRODUCT_IDS_FILE).split('\n').map((s) => s.trim()).filter((s) => s);
// 실행기가 BASE_URL 을 nginx 로 정해 두므로 따로 받는다 - 한 서버의 L1 에만 실어야 한다
const BASE_URL = __ENV.TARGET_URL || 'http://backend1:8080/api/v1';

export const options = {
    scenarios: {once: {executor: 'shared-iterations', vus: parseInt(__ENV.VUS || '20', 10), iterations: ids.length, maxDuration: '10m'}},
};

export default function () {
    const res = http.get(BASE_URL + '/product/' + ids[exec.scenario.iterationInTest], {tags: {name: 'load_once'}});
    if (res.status !== 200) throw new Error('status ' + res.status);
}
