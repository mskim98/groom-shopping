#!/usr/bin/env python3
"""r132 인덱스 계획 수집 - 시드 DB 에서 상품 목록 · 개수 · 이름 검색을 EXPLAIN (ANALYZE, BUFFERS) 로 5번씩 돌려 원시 파일(plan-*.txt)과 plan-info.json 을 남긴다
인덱스를 뺀 쪽은 `BEGIN; DROP INDEX …; EXPLAIN …; ROLLBACK;` 을 한 세션에서 돌려 DB 를 그대로 둔다(전후 pg_indexes 를 비교해 증명한다)
usage: r132-plans.py <raw dir>      환경: SEED_PG_USER · SEED_DB(env.sh 가 정한다) · KEYWORD(검색어를 직접 정할 때) · PAGE_SIZE(20, 앱의 @PageableDefault)
"""
import json
import os
import re
import subprocess
import sys

USER = os.environ["SEED_PG_USER"]
DB = os.environ.get("SEED_DB", "shop_seed_m1")
RUNS = 5
PAGE = int(os.environ.get("PAGE_SIZE", "20"))
CAP = 10000  # product.list.count-cap (application-dev.yml:166)
LIST_INDEX, SEARCH_INDEX = "idx_product_category_id_desc", "idx_product_name_trgm"


def psql(script):
    r = subprocess.run(["docker", "exec", "-i", "db", "psql", "-U", USER, "-d", DB, "-X", "-q", "-At", "-v", "ON_ERROR_STOP=1"], input=script, capture_output=True, text=True)
    if r.returncode != 0:
        raise SystemExit("psql failed: %s" % r.stderr[-500:])
    return r.stdout


def explain_runs(query, drop=None):
    """같은 세션에서 EXPLAIN 을 RUNS 번 - 각 결과 앞에 ##RUN 줄. drop 이 있으면 그 인덱스를 트랜잭션 안에서 지우고 끝에 ROLLBACK"""
    head = "BEGIN;\nDROP INDEX %s;\n" % drop if drop else "BEGIN;\n"
    body = "".join("\\echo ##RUN\nEXPLAIN (ANALYZE, BUFFERS) %s;\n" % query for _ in range(RUNS))
    return psql(head + body + "ROLLBACK;\n")


def index_defs():
    return psql("SELECT indexname || ' :: ' || indexdef FROM pg_indexes WHERE tablename = 'product' ORDER BY 1;").strip().splitlines()


def main(raw):
    products = int(psql("SELECT count(*) FROM product;").strip())
    before = index_defs()
    # 검색어 - 앱의 키워드는 소문자로 바뀌어 lower(name) 과 비교한다. 이름의 가운데쯤 제품(id 순서로 중간)에서 영문자 · 숫자로만 된 3글자를 가져온다
    kw = os.environ.get("KEYWORD")
    source = "env KEYWORD"
    if not kw:
        name = psql("SELECT lower(name) FROM product ORDER BY id OFFSET (SELECT count(*) / 2 FROM product) LIMIT 1;").strip()
        m = re.search(r"[0-9a-z가-힣]{3}", name[len(name) // 2:]) or re.search(r"[0-9a-z가-힣]{3}", name)
        kw, source = m.group(0), "3 characters from the lower-cased name of the product at the median id order: %r" % name
    assert len(kw) == 3 and not re.search(r"[%_\\']", kw), kw
    # 문장은 앱의 것 - 작은 실행에서 앱을 불러(GET /v1/product?sort=category,asc&sort=id,desc · /v1/product/search?name=…) pg_stat_statements 에 남은 Hibernate 문장에 값을 채웠다
    cols = ("pje1_0.id,pje1_0.category,pje1_0.created_at,pje1_0.description,pje1_0.flash_sale,pje1_0.image_url,pje1_0.is_active,pje1_0.name,pje1_0.price,pje1_0.status,pje1_0.stock,"
            "pje1_0.stock_mode,pje1_0.stock_mode_changed_at,pje1_0.threshold_value,pje1_0.updated_at,pje1_0.version")
    sql = {
        "list": "select %s from product pje1_0 order by pje1_0.category,pje1_0.id desc offset 0 rows fetch first %d rows only" % (cols, PAGE),
        "count": {"capped": "select count(derived1_0.id) from (select pje1_0.id from product pje1_0 fetch first %d rows only) derived1_0(id)" % CAP,
                  "uncapped": "select count(derived1_0.id) from (select pje1_0.id from product pje1_0) derived1_0(id)"},
        "search": "select %s from product pje1_0 where lower(pje1_0.name) like '%%%s%%' escape '\\' order by pje1_0.id desc offset 0 rows fetch first %d rows only" % (cols, kw, PAGE),
    }
    arms = {"list-with_index": (sql["list"], None), "list-without_index": (sql["list"], LIST_INDEX), "search-with_index": (sql["search"], None), "search-without_index": (sql["search"], SEARCH_INDEX),
            "count-capped": (sql["count"]["capped"], None), "count-uncapped": (sql["count"]["uncapped"], None)}
    for name, (q, drop) in arms.items():
        with open(os.path.join(raw, "plan-%s.txt" % name), "w", encoding="utf-8") as f:
            f.write(explain_runs(q, drop))
    count_values = {a: int(psql(sql["count"][a] + ";").strip()) for a in ("capped", "uncapped")}
    matches = int(psql("select count(*) from product pje1_0 where lower(pje1_0.name) like '%%%s%%' escape '\\';" % kw).strip())
    after = index_defs()
    info = {"products": products, "keyword": kw, "keyword_source": source, "page_size": PAGE, "count_cap": CAP, "dropped_indexes": {"list": LIST_INDEX, "search": SEARCH_INDEX}, "sql": sql,
            "indexes_before": before, "indexes_after": after, "count_values": count_values, "matches": matches}
    with open(os.path.join(raw, "plan-info.json"), "w", encoding="utf-8") as f:
        json.dump(info, f, indent=1, ensure_ascii=False)
    print("plans written: %d products, keyword %r matches %d, indexes unchanged %s" % (products, kw, matches, before == after))


if __name__ == "__main__":
    main(sys.argv[1])
