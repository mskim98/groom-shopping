#!/usr/bin/env python3
"""G10 검색 인덱스와 쓰기 지연 - 사용: g10.py [runs]  : 인덱스 없음 · 있음을 번갈아 회차마다 한 번씩
인덱스 3개(V23 trigram · V25 2글자 조각 · 목록 정렬)를 DROP/CREATE 로 전환한다. 상품 50,040건"""
import json
import sys
import time

from stack import *

runs = int(sys.argv[1]) if len(sys.argv) > 1 else 2
RATE, HOLD = os.environ.get('G10_RATE', '50'), os.environ.get('G10_HOLD', '60')
DROP = 'DROP INDEX IF EXISTS idx_product_name_trgm, idx_product_name_grams2, idx_product_category_id_desc'
CREATE = ['CREATE INDEX IF NOT EXISTS idx_product_name_trgm ON product USING gin (lower(name) gin_trgm_ops)',
          'CREATE INDEX IF NOT EXISTS idx_product_name_grams2 ON product USING gin (product_name_grams2(lower(name)))',
          'CREATE INDEX IF NOT EXISTS idx_product_category_id_desc ON product (category, id DESC)']
INDEXES = "SELECT string_agg(indexname, ',' ORDER BY indexname) FROM pg_indexes WHERE tablename='product'"


def clean():
    psql("DELETE FROM product WHERE name LIKE 'g10-%'")
    psql('VACUUM (ANALYZE) product')


def switch(cond):
    psql(DROP)
    if cond == 'with':
        for sql in CREATE:
            psql(sql)
    psql('VACUUM (ANALYZE) product')


try:
    for i in range(1, runs + 1):
        for cond in ('without', 'with'):
            reset_db()
            psql("UPDATE users SET password=(SELECT password FROM users WHERE email='seed_1@test.com') WHERE email='admin@test.com'")
            backends(os.environ.get('R134_AFTER_IMAGE', 'groom-backend:after-fix'), [], tag='g10')
            switch(cond)
            run_k6('g10-warmup', 'k6/scripts/product-write-latency.js', f'{OUT}/g10/warmup', [f'RATE={RATE}', 'HOLD_S=20'])
            clean()
            rows = int(psql('SELECT count(*) FROM product'))
            indexes = psql(INDEXES)
            time.sleep(8)
            run = run_k6(f'g10-{cond}', 'k6/scripts/product-write-latency.js', f'{OUT}/g10/{cond}-{i}', [f'RATE={RATE}', f'HOLD_S={HOLD}'])
            c = run['custom']
            row = {'cond': cond, 'run': i, 'products': rows, 'indexes': indexes, 'start_utc': run['start_utc'], 'end_utc': run['end_utc'],
                   'start_ms': run['start_ms'], 'end_ms': run['end_ms'], 'create': c['create'], 'update': c['update'], 'bad': c['bad'], 'dropped': c['dropped']}
            save('g10', row)
            annotate('G10', run['start_ms'], run['end_ms'], f'인덱스 {"있음" if cond == "with" else "없음"} {i}회')
            print(json.dumps(row), flush=True)
finally:
    switch('with')
