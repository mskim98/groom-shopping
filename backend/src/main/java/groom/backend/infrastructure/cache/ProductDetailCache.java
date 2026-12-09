package groom.backend.infrastructure.cache;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.Tags;
import groom.backend.application.product.ProductStockRedisRepository;
import groom.backend.domain.product.model.Product;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.function.Function;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 상품 상세 2단 캐시. 본문과 수량을 따로 둔다
 *
 * <p>본문: L1(Caffeine 30초) → 포인터 {@code product:{id}:ver} 가 가리키는 값 {@code product:{id}:v{n}}(5분 ± 10%) → DB 가 {@code v{포인터}} 를 채운다.
 * 본문이 바뀌면 커밋 뒤에 새 값 키를 쓰고 → 포인터를 옮기고 → 옛 값 키에 짧은 만료를 건다. 포인터를 먼저 읽고 DB 를 읽으므로 늦게 도착한 옛 본문은 옛 버전 키에만 쓰인다
 * <p>수량: 본문 버전과 무관한 L1(30초, 플래시 REDIS 모드는 1초 - {@code product.cache.quantity-l1-ttl-ms} 가 더 짧으면 그 값) → L2 {@code product:{id}:qty}(값 {@code 재고:재고모드} 한 쌍, {@code product.cache.quantity-l2-ttl-ms} 기본 10초) → DB.
 * 한 쌍을 두는 이유 - 플래시 상품이 REDIS 모드이면 L2 의 재고 대신 살아 있는 {@code product:stock:{id}} 를 읽어 보이고, 그 밖에는 {@code product.stock} 을 보인다.
 * {@code product.stock} · {@code product.stock_mode} 를 바꾸는 쓰기는 커밋 뒤에 {@link StockQuantityInvalidator} 가 L2 항목을 지우고 모든 인스턴스의 L1 을 비우게 알린다.
 * 주문 · 결제의 재고 판정은 이 캐시를 읽지 않는다(DB 조건부 UPDATE · 원장 · Redis 선점이 정한다)
 * <p>수량이 커밋된 변경보다 뒤처지는 시간: 보통은 알림이 도착하는 ms 단위. 알림을 놓치면 L1 만료(30초)까지다. 최악은 커밋 전에 옛 값을 읽은 요청이 제거 뒤에 L2 를 채우는 경우로
 * 그 값이 L2 에 10초 남고 그 사이에 L1 을 채운 서버가 30초 더 보여 약 40초다. L2 만료를 늘리면 이 최악 값이 같은 만큼 늘고 DB 읽기는 그만큼 준다.
 * 플래시 REDIS 모드의 살아 있는 재고는 알림 없이 바뀌므로 L1 1초가 한계다
 * <p>L1 에 본문이 없는 읽기는 Redis 를 한 번만 왕복한다 - Lua 하나가 부재 표시 · 포인터 · 본문 값 · 수량 · 살아 있는 재고를 함께 읽는다.
 * 첫 접근 규칙: L2 에 본문이 없는 상품은 {@code product:{id}:seen}(5분, 같은 Lua 가 씀) 표시만 남기고 L2 를 채우지 않는다. 5분 안에 어느 서버든 다시 L1 · L2 에서 못 찾으면 그때 채운다 -
 * 긴 꼬리의 한 번 읽히고 마는 상품에 포인터 · 값 · 수량 키를 쓰지 않는다
 * <p>부재: {@code nf:product:{id}} 5초. Redis 읽기 · 쓰기가 예외를 던지면 초당 1줄만 로그를 남기고 DB 가 답한다
 * <p>shortcut: 갱신 두 건의 커밋 뒤 단계가 뒤바뀌면 포인터가 옛 버전을 가리킬 수 있다, 그 값 키 만료(5분) 뒤 DB 가 다시 채워 스스로 풀리므로 순서 보장은 두지 않는다
 */
@Slf4j
@Component
public class ProductDetailCache {

    private static final Duration VALUE_TTL = Duration.ofMinutes(5);
    private static final long LIVE_QUANTITY_L1_MS = 1_000;
    private static final Duration NEGATIVE_TTL = Duration.ofSeconds(5);
    // 포인터는 값보다 오래 산다 - 만료돼도 다음 읽기가 새 번호를 받아 DB 에서 채운다
    private static final Duration POINTER_TTL = Duration.ofHours(1);
    private static final Duration SEQ_TTL = Duration.ofHours(24);
    /** 상품 쓰기를 커밋한 서버가 상품 id 를 알리면 모든 서버가 자기 L1 에서 지운다. 메시지는 "<body|quantity|all>:<상품 id>" */
    public static final String EVICT_CHANNEL = "product-cache-evict";

    // 같은 서버에서 한 상품의 L1 미스 읽기가 진행 중일 때 뒤따라온 요청이 기다리는 자리. 시작할 때의 무효화 횟수를 적어 두어, 그 뒤에 무효화가 지나갔으면 합치지 않는다
    private record Flight(CompletableFuture<Optional<ProductDetail>> result, long bodyVersion, long quantityVersion) {
    }

    /** 본문과 수량 한 쌍 - 컨트롤러가 status 를 수량에서 파생한다 */
    public record ProductDetail(ProductBody body, int stock) {
    }

    // shortcut: 값 키 이름을 Lua 안에서 포인터로 만든다 - 단일 Redis 에서만 동작하고, 클러스터로 가면 키에 해시 태그를 넣어야 한다
    // KEYS: 부재 · 포인터 · 번호 · 수량 · 살아 있는 재고 · 접근 표시, ARGV: 값 키 앞부분 · 표시 만료(ms) · 포인터 만료(초) · 번호 만료(초)
    // 반환: {부재('1'), 포인터, 본문, 수량, 살아 있는 재고, L2 를 채울지('1')} - 없는 항목은 nil
    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> READ_SCRIPT = new DefaultRedisScript<>("""
            if redis.call('EXISTS', KEYS[1]) == 1 then
                return {'1'}
            end
            local pointer = redis.call('GET', KEYS[2])
            local body = false
            if pointer then
                body = redis.call('GET', ARGV[1] .. pointer)
            end
            local fill = '1'
            if not body then
                if redis.call('SET', KEYS[6], '1', 'NX', 'PX', ARGV[2]) then
                    fill = '0'
                elseif not pointer then
                    pointer = tostring(redis.call('INCR', KEYS[3]))
                    redis.call('EXPIRE', KEYS[3], ARGV[4])
                    redis.call('SET', KEYS[2], pointer, 'EX', ARGV[3])
                end
            end
            return {false, pointer, body, redis.call('GET', KEYS[4]), redis.call('GET', KEYS[5]), fill}
            """, List.class);

    // 한 번의 왕복으로 읽은 것. Redis 를 못 읽었으면 전부 비고 fill 이 false 다
    private record L2Read(boolean absent, String pointer, String body, String quantity, String liveStock, boolean fill,
                          long quantityEvictionsBefore) {
    }

    // 수량 L1 의 한 항목 - live 는 플래시 REDIS 모드(살아 있는 재고 카운터)라 알림 없이 바뀌는 값
    private record Quantity(int stock, boolean live) {
    }

    private final StringRedisTemplate redis;
    private final JdbcTemplate jdbc;
    private final long graceMs;
    private final Duration quantityL2Ttl;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Cache<UUID, ProductBody> bodies;
    // 0 이면 L1 을 쓰지 않는다(Redis 만) - 담지 않으므로 읽기마다 L2 로 간다
    private final boolean l1Enabled;
    // 켜면 같은 상품의 동시 L1 미스를 서버 안에서 한 번의 읽기로 합친다 - 갑자기 몰리는 처음 보는 상품이 Redis · DB 로 한꺼번에 가는 것을 막는다
    private final boolean singleFlight;
    private final ConcurrentHashMap<UUID, Flight> inflight = new ConcurrentHashMap<>();
    private final Counter coalesced = Metrics.counter("product.detail.cache.coalesced");
    // 본문 무효화 횟수 - 읽는 도중 무효화가 지나갔는지 가린다
    private final AtomicLong bodyEvictions = new AtomicLong();
    // 측정 · 운영용 스위치 - Redis 를 거치지 말아야 할 때만 끈다. 끄면 읽기는 L1 → DB 이고 쓰기 쪽의 L2 갱신 · L1 무효화는 그대로다
    @Value("${product.cache.l2-enabled:true}")
    private boolean l2Enabled = true;
    private final Cache<UUID, Quantity> quantities;
    // 수량 무효화 횟수(상품 id 를 1024칸에 나눔) - 주문이 몰려도 다른 상품의 알림 때문에 L1 에 못 담는 일이 드물게 한다
    private final AtomicLongArray quantityEvictions = new AtomicLongArray(1024);
    // 장애 중 읽기마다 로그가 쌓이지 않게 초당 1줄만 남긴다
    private final AtomicLong lastLogMs = new AtomicLong();
    // 본문 캐시 적중 지표 - 전역 레지스트리에 두어 생성자를 바꾸지 않는다(Spring Boot 가 Prometheus 레지스트리를 여기에 붙인다)
    private final Counter l1Hit = Metrics.counter("product.detail.cache.l1.hit");
    private final Counter l1Miss = Metrics.counter("product.detail.cache.l1.miss");
    private final Counter l2Hit = Metrics.counter("product.detail.cache.l2.hit");
    private final Counter l2Miss = Metrics.counter("product.detail.cache.l2.miss");
    private final Counter publishFailed = Metrics.counter("product.detail.cache.evict.publish.failed");

    ProductDetailCache(StringRedisTemplate redis, JdbcTemplate jdbc, long l1TtlMs, long graceMs) {
        this(redis, jdbc, l1TtlMs, graceMs, 10_000L);
    }

    // 시험용 - 본문과 수량의 L1 만료를 같은 값으로 둔다
    ProductDetailCache(StringRedisTemplate redis, JdbcTemplate jdbc, long l1TtlMs, long graceMs, long quantityL2TtlMs) {
        this(redis, jdbc, l1TtlMs, graceMs, quantityL2TtlMs, l1TtlMs);
    }

    ProductDetailCache(StringRedisTemplate redis, JdbcTemplate jdbc, long l1TtlMs, long graceMs, long quantityL2TtlMs, long quantityL1TtlMs) {
        this(redis, jdbc, l1TtlMs, graceMs, quantityL2TtlMs, quantityL1TtlMs, 100_000L, false);
    }

    @Autowired
    public ProductDetailCache(StringRedisTemplate redis, JdbcTemplate jdbc,
                              @Value("${product.cache.l1-ttl-ms:30000}") long l1TtlMs,
                              @Value("${product.cache.old-version-grace-ms:5000}") long graceMs,
                              @Value("${product.cache.quantity-l2-ttl-ms:10000}") long quantityL2TtlMs,
                              @Value("${product.cache.quantity-l1-ttl-ms:30000}") long quantityL1TtlMs,
                              @Value("${product.cache.l1-max-size:100000}") long l1MaxSize,
                              @Value("${product.cache.l1-single-flight:false}") boolean singleFlight) {
        this.redis = redis;
        this.jdbc = jdbc;
        this.graceMs = graceMs;
        this.quantityL2Ttl = Duration.ofMillis(quantityL2TtlMs);
        this.l1Enabled = l1MaxSize > 0;
        this.singleFlight = singleFlight;
        // 상한(기본 10만 건) - 넘치면 Caffeine 의 W-TinyLFU 가 덜 읽히는 상품부터 내보내므로 인기 상품이 L1 에 남는다
        this.bodies = Caffeine.newBuilder().expireAfterWrite(Duration.ofMillis(l1TtlMs)).maximumSize(l1MaxSize).build();
        Duration quantityTtl = Duration.ofMillis(quantityL1TtlMs);
        Duration liveTtl = Duration.ofMillis(Math.min(quantityL1TtlMs, LIVE_QUANTITY_L1_MS));
        this.quantities = Caffeine.newBuilder()
                .expireAfter(Expiry.writing((UUID id, Quantity quantity) -> quantity.live() ? liveTtl : quantityTtl))
                .maximumSize(l1MaxSize).build();
        Metrics.gauge("product.detail.cache.l1.entries", Tags.of("cache", "body"), bodies, Cache::estimatedSize);
        Metrics.gauge("product.detail.cache.l1.entries", Tags.of("cache", "quantity"), quantities, Cache::estimatedSize);
    }

    static String pointerKey(UUID id) {
        return "product:" + id + ":ver";
    }

    static String valueKey(UUID id, String version) {
        return "product:" + id + ":v" + version;
    }

    static String sequenceKey(UUID id) {
        return "product:" + id + ":vseq";
    }

    static String seenKey(UUID id) {
        return "product:" + id + ":seen";
    }

    static String quantityKey(UUID id) {
        return "product:" + id + ":qty";
    }

    static String negativeKey(UUID id) {
        return "nf:product:" + id;
    }

    /** 본문과 수량을 읽는다. 상품이 없으면 빈 값이다. loader 는 L1 · L2 가 모두 비었을 때만 부른다 */
    public Optional<ProductDetail> read(UUID id, Function<UUID, Optional<Product>> loader) {
        ProductBody cached = bodies.getIfPresent(id);
        if (cached != null) {
            l1Hit.increment();
            return detail(id, cached, null);
        }
        l1Miss.increment();
        return singleFlight ? readMissCoalesced(id, loader) : readMiss(id, loader);
    }

    private Optional<ProductDetail> readMiss(UUID id, Function<UUID, Optional<Product>> loader) {
        long evictionsBefore = bodyEvictions.get();
        L2Read l2 = l2Enabled ? readL2(id) : null;
        Optional<ProductBody> body = readBody(id, l2, evictionsBefore, loader);
        return body.isEmpty() ? Optional.empty() : detail(id, body.get(), l2);
    }

    // 먼저 온 요청(leader)이 읽는 동안 같은 상품의 요청은 그 결과를 기다린다. leader 가 시작한 뒤 무효화가 지나갔으면 기다리지 않고 직접 읽는다
    // shortcut: leader 가 시작한 뒤 읽기가 끝나기 전에 도착한 요청이 같은 무효화 횟수라면 같은 결과를 받는다 - 쓰기와 겹친 읽기와 같은 수준의 낡음이다
    private Optional<ProductDetail> readMissCoalesced(UUID id, Function<UUID, Optional<Product>> loader) {
        long bodyVersion = bodyEvictions.get();
        long quantityVersion = quantityEvictions.get(stripe(id));
        Flight mine = new Flight(new CompletableFuture<>(), bodyVersion, quantityVersion);
        Flight leader = inflight.putIfAbsent(id, mine);
        if (leader != null) {
            if (leader.bodyVersion() != bodyVersion || leader.quantityVersion() != quantityVersion) {
                return readMiss(id, loader);
            }
            coalesced.increment();
            try {
                return leader.result().join();
            } catch (CompletionException e) {
                throw e.getCause() instanceof RuntimeException cause ? cause : e;
            }
        }
        try {
            Optional<ProductDetail> result = readMiss(id, loader);
            mine.result().complete(result);
            return result;
        } catch (RuntimeException e) {
            mine.result().completeExceptionally(e);
            throw e;
        } finally {
            inflight.remove(id, mine);
        }
    }

    // l2 는 이번 요청이 본문을 읽으며 함께 가져온 것 - 본문이 L1 에 있었거나 L2 를 끄면 null 이다
    private Optional<ProductDetail> detail(UUID id, ProductBody body, L2Read l2) {
        OptionalInt stock = quantity(id, body, l2);
        if (stock.isEmpty()) {
            // 다른 인스턴스가 지운 상품 - 이 인스턴스의 L1 본문이 남아 있어도 없는 상품이다
            bodies.invalidate(id);
            rememberAbsent(id);
            return Optional.empty();
        }
        return Optional.of(new ProductDetail(body, stock.getAsInt()));
    }

    private L2Read readL2(UUID id) {
        // 수량 무효화 횟수는 읽기 전에 적는다 - 이 왕복이 가져온 수량이 L1 에 담기기 전에 알림이 지나갈 수 있다
        long quantityEvictionsBefore = quantityEvictions.get(stripe(id));
        try {
            List<?> reply = redis.execute(READ_SCRIPT,
                    List.of(negativeKey(id), pointerKey(id), sequenceKey(id), quantityKey(id),
                            ProductStockRedisRepository.STOCK_KEY_PREFIX + id, seenKey(id)),
                    valueKey(id, ""), String.valueOf(VALUE_TTL.toMillis()), String.valueOf(POINTER_TTL.toSeconds()),
                    String.valueOf(SEQ_TTL.toSeconds()));
            if ("1".equals(reply.get(0))) {
                return new L2Read(true, null, null, null, null, false, quantityEvictionsBefore);
            }
            return new L2Read(false, (String) reply.get(1), (String) reply.get(2), (String) reply.get(3), (String) reply.get(4),
                    "1".equals(reply.get(5)), quantityEvictionsBefore);
        } catch (RuntimeException e) {
            logOnce("[PRODUCT_CACHE_READ_FAILED] id={} cause={}", id, e.toString());
            return new L2Read(false, null, null, null, null, false, quantityEvictionsBefore);
        }
    }

    // L1 에 없을 때 - L2 에서 읽은 것이 있으면 그것을, 아니면 DB 를 읽는다. l2 는 L2 를 끄면 null 이다
    private Optional<ProductBody> readBody(UUID id, L2Read l2, long evictionsBefore, Function<UUID, Optional<Product>> loader) {
        if (l2 != null) {
            if (l2.absent()) {
                return Optional.empty();
            }
            if (l2.body() != null) {
                try {
                    ProductBody body = mapper.readValue(l2.body(), ProductBody.class);
                    cacheBody(id, body, evictionsBefore);
                    l2Hit.increment();
                    return Optional.of(body);
                } catch (JsonProcessingException e) {
                    logOnce("[PRODUCT_CACHE_READ_FAILED] id={} cause={}", id, e.toString());
                }
            }
            l2Miss.increment();
        }
        Optional<Product> loaded = loader.apply(id);
        if (loaded.isEmpty()) {
            rememberAbsent(id);
            return Optional.empty();
        }
        ProductBody body = ProductBody.from(loaded.get());
        cacheBody(id, body, evictionsBefore);
        String fillPointer = l2 != null && l2.fill() ? l2.pointer() : null;
        if (fillPointer != null) {
            writeQuietly(() -> redis.opsForValue().set(valueKey(id, fillPointer), json(body), jitter(VALUE_TTL)), id);
        }
        return Optional.of(body);
    }

    private void rememberAbsent(UUID id) {
        if (l2Enabled) {
            writeQuietly(() -> redis.opsForValue().set(negativeKey(id), "1", NEGATIVE_TTL), id);
        }
    }

    // 읽는 사이에 무효화가 지나갔으면 옛 본문일 수 있으므로 담았다가 바로 뺀다 - 안 빼면 L1 만료(30초)까지 남는다
    private void cacheBody(UUID id, ProductBody body, long evictionsBefore) {
        if (!l1Enabled) {
            return;
        }
        bodies.put(id, body);
        if (bodyEvictions.get() != evictionsBefore) {
            bodies.invalidate(id);
        }
    }

    // 만료 ± 10% - 같은 시각에 채워진 키가 한꺼번에 만료돼 DB 로 몰리지 않게 한다
    private static Duration jitter(Duration base) {
        double factor = 0.9 + ThreadLocalRandom.current().nextDouble() * 0.2;
        return Duration.ofMillis((long) (base.toMillis() * factor));
    }

    private String json(ProductBody body) {
        try {
            return mapper.writeValueAsString(body);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    // l2 는 이번 요청이 본문을 읽으며 함께 가져온 것 - 본문이 L1 에 있었거나 L2 를 끄면 null 이다
    private OptionalInt quantity(UUID id, ProductBody body, L2Read l2) {
        Quantity cached = quantities.getIfPresent(id);
        if (cached != null) {
            return OptionalInt.of(cached.stock());
        }
        int stripe = stripe(id);
        long evictionsBefore = l2 == null ? quantityEvictions.get(stripe) : l2.quantityEvictionsBefore();
        Optional<Quantity> loaded = loadQuantity(id, body, l2);
        loaded.filter(value -> l1Enabled).ifPresent(value -> {
            quantities.put(id, value);
            // 읽는 사이에 무효화가 지나갔으면 옛 수량일 수 있다 - cacheBody 와 같다
            if (quantityEvictions.get(stripe) != evictionsBefore) {
                quantities.invalidate(id);
            }
        });
        return loaded.map(value -> OptionalInt.of(value.stock())).orElseGet(OptionalInt::empty);
    }

    private static int stripe(UUID id) {
        return Math.floorMod(id.hashCode(), 1024);
    }

    private void dropQuantity(UUID id) {
        quantityEvictions.incrementAndGet(stripe(id));
        quantities.invalidate(id);
    }

    // 행이 없으면 빈 값이다(예외로 올리지 않는다)
    private Optional<Quantity> loadQuantity(UUID id, ProductBody body, L2Read l2) {
        String[] pair = readPair(id, l2);
        if (pair == null) {
            return Optional.empty();
        }
        // 살아 있는 키를 못 읽었어도 live 다 - 그 키는 곧 생기거나 알림 없이 바뀐다
        boolean live = body.flashSale() && "REDIS".equals(pair[1]);
        if (live) {
            try {
                String counter = l2 != null ? l2.liveStock()
                        : redis.opsForValue().get(ProductStockRedisRepository.STOCK_KEY_PREFIX + id);
                if (counter != null) {
                    return Optional.of(new Quantity(Integer.parseInt(counter), true));
                }
            } catch (RuntimeException e) {
                logOnce("[PRODUCT_CACHE_READ_FAILED] id={} cause={}", id, e.toString());
            }
        }
        return Optional.of(new Quantity(Integer.parseInt(pair[0]), live));
    }

    // {재고, 재고모드} 한 쌍. L2 → DB 순이고 DB 에서 읽으면 L2 를 채운다. 행이 없으면 null
    private String[] readPair(UUID id, L2Read l2) {
        try {
            String cached = l2 != null ? l2.quantity() : l2Enabled ? redis.opsForValue().get(quantityKey(id)) : null;
            if (cached != null) {
                String[] pair = cached.split(":", 2);
                Integer.parseInt(pair[0]);
                if (pair.length == 2) {
                    return pair;
                }
            }
        } catch (RuntimeException e) {
            logOnce("[PRODUCT_CACHE_READ_FAILED] id={} cause={}", id, e.toString());
        }
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT stock, stock_mode FROM product WHERE id = ?", id);
        if (rows.isEmpty()) {
            return null;
        }
        String[] pair = {String.valueOf(((Number) rows.get(0).get("stock")).intValue()), String.valueOf(rows.get(0).get("stock_mode"))};
        // 본문을 방금 읽은 요청은 첫 접근 규칙을 따른다. 본문이 L1 에 있던 요청은 이미 접근한 상품이다
        if (l2Enabled && (l2 == null || l2.fill())) {
            writeQuietly(() -> redis.opsForValue().set(quantityKey(id), pair[0] + ":" + pair[1], quantityL2Ttl), id);
        }
        return pair;
    }

    /** product.stock · stock_mode 쓰기가 커밋된 뒤에 부른다 - L2 항목과 모든 서버의 수량 L1 을 지운다 */
    public void evictQuantity(UUID id) {
        dropQuantity(id);
        try {
            redis.delete(quantityKey(id));
        } catch (RuntimeException e) {
            logOnce("[PRODUCT_CACHE_WRITE_FAILED] id={} cause={}", id, e.toString());
        }
        publishEviction("quantity", id);
    }

    // L2 를 고친 뒤에 알린다 - 먼저 알리면 받은 서버가 옛 L2 값으로 L1 을 다시 채운다
    // 실패해도 쓰기는 성공이다. Pub/Sub 은 놓친 메시지를 다시 주지 않으므로 그 서버의 옛 값은 L1 만료(30초)까지다
    private void publishEviction(String kind, UUID id) {
        try {
            redis.convertAndSend(EVICT_CHANNEL, kind + ":" + id);
        } catch (RuntimeException e) {
            publishFailed.increment();
            logOnce("[PRODUCT_CACHE_EVICT_PUBLISH_FAILED] id={} cause={}", id, e.toString());
        }
    }

    /** 구독한 메시지 - 보낸 서버 자신도 받는다 */
    public void onEvictMessage(String message) {
        String[] parts = message.split(":", 2);
        UUID id = UUID.fromString(parts[1]);
        if (!"quantity".equals(parts[0])) {
            bodyEvictions.incrementAndGet();
            bodies.invalidate(id);
        }
        // 본문 알림도 수량을 비운다 - 플래시 여부가 바뀌었으면 옛 본문으로 정한 만료 시간이 틀리다
        dropQuantity(id);
    }

    /** 커밋 뒤에 부른다 - 새 값 키 → 포인터 이동 → 옛 값 키 짧은 만료 순서다. 이 인스턴스의 L1 도 비운다 */
    public void switchVersion(UUID id, Product product) {
        bodies.invalidate(id);
        try {
            Long next = redis.opsForValue().increment(sequenceKey(id));
            redis.expire(sequenceKey(id), SEQ_TTL);
            redis.opsForValue().set(valueKey(id, String.valueOf(next)), json(ProductBody.from(product)), jitter(VALUE_TTL));
            String old = redis.opsForValue().getAndSet(pointerKey(id), String.valueOf(next));
            redis.expire(pointerKey(id), POINTER_TTL);
            if (old != null) {
                redis.expire(valueKey(id, old), Duration.ofMillis(graceMs));
            }
            redis.delete(negativeKey(id));
        } catch (RuntimeException e) {
            logOnce("[PRODUCT_CACHE_WRITE_FAILED] id={} cause={}", id, e.toString());
        }
        publishEviction("body", id);
    }

    /** 삭제가 커밋된 뒤 - 포인터를 지우고 부재 키를 쓴다. 옛 값 키는 짧은 만료로 정리한다 */
    public void evictDeleted(UUID id) {
        bodies.invalidate(id);
        dropQuantity(id);
        try {
            String old = redis.opsForValue().get(pointerKey(id));
            redis.opsForValue().set(negativeKey(id), "1", NEGATIVE_TTL);
            redis.delete(pointerKey(id));
            redis.delete(quantityKey(id));
            if (old != null) {
                redis.expire(valueKey(id, old), Duration.ofMillis(graceMs));
            }
        } catch (RuntimeException e) {
            logOnce("[PRODUCT_CACHE_WRITE_FAILED] id={} cause={}", id, e.toString());
        }
        publishEviction("all", id);
    }

    // 시험 - 본문 L1 의 항목 수(대기 중인 정리를 끝낸 값)
    long l1BodyEntries() {
        bodies.cleanUp();
        return bodies.estimatedSize();
    }

    // 시험이 수량 L1 만 비운 상태(본문 L1 은 남음)를 만든다 - 운영에서는 두 항목의 쓰기 시각이 달라 만료 시점이 어긋날 수 있다
    void invalidateQuantity(UUID id) {
        quantities.invalidate(id);
    }

    /** 상품을 만든 뒤 - 그 id 로 먼저 읽혀 남은 부재 키를 지운다 */
    public void clearNegative(UUID id) {
        try {
            redis.delete(negativeKey(id));
        } catch (RuntimeException e) {
            logOnce("[PRODUCT_CACHE_WRITE_FAILED] id={} cause={}", id, e.toString());
        }
    }

    private void writeQuietly(Runnable write, UUID id) {
        try {
            write.run();
        } catch (RuntimeException e) {
            logOnce("[PRODUCT_CACHE_WRITE_FAILED] id={} cause={}", id, e.toString());
        }
    }

    private void logOnce(String format, Object a, Object b) {
        long now = System.currentTimeMillis();
        long last = lastLogMs.get();
        if (now - last >= 1000 && lastLogMs.compareAndSet(last, now)) {
            log.warn(format, a, b);
        }
    }
}
