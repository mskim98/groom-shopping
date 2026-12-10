#!/usr/bin/env python3
"""부하 중 갱신 뒤 다른 서버의 옛 값(Ruling R134-21) - 사용: g9-stale-load.py [image] [updates] [load-rate] [load-s]
초당 load-rate 건의 Zipf 조회를 nginx 로 보내면서, 가장 많이 읽히는 상품을 앞에서부터 서버 1 에서 바꾸고 서버 2 를 3초 동안 20ms 간격으로 읽는다"""
import json
import sys

from stack import *

a = sys.argv[1:]
image = a[0] if a else 'groom-backend:after-30s'
updates, rate, load_s = (a[1:] + ['100', '4000', '400'][len(a[1:]):])[:3]
MODE = os.environ.get('STALE_MODE', 'name')  # name = 상품 이름(본문), stock = 재고(수량)
reset_db()
# 대조 실행용 - STALE_ENV 에 "이름=값" 을(공백으로 여러 개) 주면 백엔드 설정에 넣는다
img = backends(image, os.environ.get('STALE_ENV', '').split(), tag='stale-load', COUPON_ISSUE_STRATEGY='stream')
redis('flushall')
psql("UPDATE users SET password=(SELECT password FROM users WHERE email='seed_1@test.com') WHERE email='admin@test.com'")
run = run_k6('stale-load', 'k6/scripts/product-stale-after-update.js', f'{OUT}/g9b/stale-load-{MODE}-{updates}-{rate}',
             ['PRODUCT_IDS_FILE=/k6/loadtest/r134/out/ids-1m.txt', 'TTL_MS=300', 'POLL_MS=3000', f'UPDATES={updates}', f'LOAD_RATE={rate}', f'LOAD_S={load_s}', f'MODE={MODE}'], accept_noise=True)  # 건수만 쓴다(Ruling R134-40)
m = scrape('product_detail_cache_evict_publish_failed')
row = {'mode': MODE, 'host_noise': run.get('host_noise'), 'image': img, 'start_utc': run['start_utc'], 'end_utc': run['end_utc'], **{k: v for k, v in run['custom'].items() if k != 'last_stale_ms'},
       'last_stale_max_ms': run['custom']['last_stale_ms']['max'], 'publish_failed': total(m, 'product_detail_cache_evict_publish_failed_total'),
       'publish_failed_series': len(m)}
save('g9b-stale-load' if MODE == 'name' else 'g9b-stale-load-stock', row)
print(json.dumps(row), flush=True)
