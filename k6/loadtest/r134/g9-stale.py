#!/usr/bin/env python3
"""갱신 뒤 다른 서버의 옛 값 - 사용: g9-stale.py <l1-ttl-ms> [runs] : 갱신 30번 x runs(2)회. 상품 100만 건 DB, 대상 상품은 ids-200.txt"""
import json
import sys
import time

from stack import *

ttl = sys.argv[1]
for i in range(1, (int(sys.argv[2]) if len(sys.argv) > 2 else 2) + 1):
    reset_db()
    backends('groom-backend:after', [f'PRODUCT_CACHE_L1_TTL_MS={ttl}'], tag=f'stale-{ttl}', COUPON_ISSUE_STRATEGY='stream')
    psql("UPDATE users SET password=(SELECT password FROM users WHERE email='seed_1@test.com') WHERE email='admin@test.com'")
    run = run_k6(f'stale-{ttl}', 'k6/scripts/product-stale-after-update.js', f'{OUT}/g9b/stale-{ttl}-{i}',
                 ['PRODUCT_IDS_FILE=/k6/loadtest/r134/ids-200.txt', f'TTL_MS={ttl}', 'UPDATES=30'])
    c = run['custom']
    row = {'ttl_ms': ttl, 'run': i, 'start_utc': run['start_utc'], 'end_utc': run['end_utc'], 'polls_1s': c['polls_1s'], 'stale_1s': c['stale_1s'],
           'stale_total': c['stale_total'], 'last_stale_p50': c['last_stale_ms']['p(50)'], 'last_stale_max': c['last_stale_ms']['max']}
    save('g9b-stale', row)
    print(json.dumps(row), flush=True)
    time.sleep(3)
