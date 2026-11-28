-- 조건부 UPDATE 쪽(일반 경로) - JPA 가 SpringDataProductRepository.decreaseStockIfEnough 로 보내는 문장(r131 요약의 stock_update_statement.query)에 값을 채운 것이다
-- 한 문장 = 한 트랜잭션. 상품 id 는 측정 상품(r129-run.sh 의 HOT_PRODUCT)
update product pje1_0 set stock=(pje1_0.stock-1),version=(coalesce(pje1_0.version,0)+1) where pje1_0.id='f1a50000-0000-4000-8000-000000000001' and pje1_0.stock>=1;
