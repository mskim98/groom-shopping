# 가짜 PG(WireMock) 관리 API
import json
import urllib.request

WM = 'http://localhost:18089/__admin'


def call(path, body=None, method=None):
    req = urllib.request.Request(WM + path, data=json.dumps(body).encode() if body is not None else None, method=method)
    req.add_header('Content-Type', 'application/json')
    with urllib.request.urlopen(req, timeout=120) as r:
        text = r.read()
    return json.loads(text) if text else {}


def reset():
    """파일 매핑으로 되돌리고 요청 기록을 지운다"""
    call('/mappings/reset', method='POST')
    call('/requests', method='DELETE')


def stub(kind, status, delay_ms):
    """우선순위 1 스텁 - kind: confirm | cancel"""
    path = {'urlPath': '/v1/payments/confirm'} if kind == 'confirm' else {'urlPathPattern': '/v1/payments/.*/cancel'}
    if status == 200 and kind == 'confirm':
        body = ('{"paymentKey":"{{jsonPath request.body \'$.paymentKey\'}}","orderId":"{{jsonPath request.body \'$.orderId\'}}","status":"DONE",'
                '"totalAmount":{{jsonPath request.body \'$.amount\'}},"balanceAmount":{{jsonPath request.body \'$.amount\'}},'
                '"suppliedAmount":{{jsonPath request.body \'$.amount\'}},"vat":0,"currency":"KRW","method":"간편결제","type":"NORMAL",'
                '"approvedAt":"2026-06-06T00:00:00+09:00"}')
    elif status == 200:
        body = '{"status":"CANCELED","currency":"KRW","approvedAt":"2026-06-06T00:00:00+09:00"}'
    else:
        body = '{"code":"PROVIDER_ERROR","message":"injected outage"}'
    response = {'status': status, 'fixedDelayMilliseconds': delay_ms, 'headers': {'Content-Type': 'application/json'}, 'body': body}
    if '{{' in body:
        response['transformers'] = ['response-template']
    return call('/mappings', {'priority': 1, 'request': dict(method='POST', **path), 'response': response})['id']


def requests():
    """받은 요청 목록 [{url, body, headers, status, ms(epoch)}]"""
    out = []
    for r in call('/requests?limit=200000')['requests']:
        q = r['request']
        out.append({'url': q['url'], 'body': q.get('body', ''), 'headers': q.get('headers', {}), 'status': r['response']['status'],
                    'ms': q['loggedDate']})
    return out
