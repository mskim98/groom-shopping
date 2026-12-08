package groom.backend.infrastructure.config;

import groom.backend.infrastructure.cache.ProductDetailCache;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.PropertyAccessor;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.jsontype.BasicPolymorphicTypeValidator;
import com.fasterxml.jackson.databind.jsontype.PolymorphicTypeValidator;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import groom.backend.application.coupon.CouponIssueSignal;
import groom.backend.application.coupon.CouponIssueWaiters;
import groom.backend.application.payment.ConfirmCompletionSignal;
import groom.backend.application.payment.ConfirmWaiters;
import groom.backend.domain.auth.entity.RefreshToken;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import java.nio.charset.StandardCharsets;
import groom.backend.domain.raffle.entity.RaffleDrawingEvent;
import groom.backend.interfaces.coupon.dto.response.CouponIssueResponse;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheManager;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.resource.ClientResources;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.GenericJackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.Jackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.RedisSerializationContext;
import org.springframework.data.redis.serializer.StringRedisSerializer;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

// @Configuration : 빈을 정의하는 설정 클래스.
@Configuration
// @EnableCaching : @Cacheable, @CacheEvict 같은 스프링 캐시 어노테이션을 동작하게 켠다.
//                  (이게 없으면 CouponIssueService의 캐시 어노테이션이 무시된다)
@EnableCaching
public class RedisConfig {

    // @Value : application.yml 의 Redis 접속 정보를 주입.
    @Value("${spring.data.redis.host}")
    private String host;

    @Value("${spring.data.redis.port}")
    private int port;

    // 토큰 저장소(리프레시 토큰 · 블랙리스트)의 접속 정보. 안 주면 주 Redis 와 같은 주소라 설정하지 않은 배포는 지금과 같다
    // 따로 두는 이유 - 인증 필터가 요청마다 블랙리스트를 읽고 실패하면 401 로 닫는다. 같은 Redis 면 주 Redis 가 멈출 때
    // 쿠폰 코드에 닿기 전에 모든 요청이 401 이 되어 DB 대체 경로가 열리지 못한다
    @Value("${token.redis.host:${spring.data.redis.host}}")
    private String tokenHost;

    @Value("${token.redis.port:${spring.data.redis.port}}")
    private int tokenPort;

    // --- 쿠폰 도메인 캐시 이름 상수 ---
    public static final String COUPON_ITEM_CACHE_NAME = "coupon-item-cache";
    public static final String COUPON_LIST_CACHE_NAME = "user-coupons-list-cache";

    // 명령 타임아웃. 기본값을 1초로 두는 이유 - Redis 가 응답을 멈추면 접수 스레드가 그 시간만큼 붙들리고,
    // Lettuce 기본값(60초)이면 톰캣 스레드가 먼저 바닥난다
    @Value("${spring.data.redis.timeout:1s}")
    private Duration commandTimeout;

    // @Bean : Redis 연결 팩토리를 빈으로 등록(Lettuce는 비동기/논블로킹 Redis 클라이언트).
    // 호스트와 포트만 받는 생성자로 만들면 spring.data.redis.timeout 을 읽지 않고
    // Boot 가 만든 ClientResources(Micrometer 명령 지연 기록기 포함)도 버린다
    // @Primary : 연결 팩토리가 둘이라 한정자 없이 받는 쪽(쿠폰 재고 · 신호 · 캐시 · 스트림)은 주 Redis 로 간다
    @Bean
    @Primary
    public RedisConnectionFactory redisConnectionFactory(ClientResources clientResources) {
        return new LettuceConnectionFactory(new RedisStandaloneConfiguration(host, port), clientConfig(clientResources));
    }

    // 토큰 저장소 전용 연결. 명령 타임아웃 · 끊김 거절 옵션은 주 연결과 같다(다르면 장애 때 응답 시간이 갈린다)
    @Bean(name = "tokenRedisConnectionFactory")
    public RedisConnectionFactory tokenRedisConnectionFactory(ClientResources clientResources) {
        return new LettuceConnectionFactory(new RedisStandaloneConfiguration(tokenHost, tokenPort), clientConfig(clientResources));
    }

    private LettuceClientConfiguration clientConfig(ClientResources clientResources) {
        return LettuceClientConfiguration.builder()
                .commandTimeout(commandTimeout)
                .clientResources(clientResources)
                // 끊긴 동안 명령을 큐에 쌓으면 재연결 뒤 한꺼번에 실행되고 그동안 호출 스레드는 타임아웃까지 기다린다
                .clientOptions(ClientOptions.builder()
                        .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                        .build())
                .build();
    }

    // 결제 완료 신호 · 쿠폰 발급 완료 신호 · 상품 L1 무효화 채널을 인스턴스당 구독 하나(한 컨테이너 · 한 연결)로 듣는다 - 대기자를 깨우거나 L1 항목을 지우는 일만 하고 DB 는 건드리지 않는다
    // 구독이 끊기면 컨테이너가 재연결한다. 그동안 놓친 메시지는 대기자의 폴링 · 재확인 간격 뒤 키 읽기가 메운다
    @Bean
    public RedisMessageListenerContainer confirmCompletionListenerContainer(
            RedisConnectionFactory factory, ConfirmWaiters waiters, CouponIssueWaiters couponWaiters,
            ProductDetailCache productDetailCache) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(factory);
        container.addMessageListener(
                (message, pattern) -> waiters.onMessage(new String(message.getBody(), StandardCharsets.UTF_8)),
                new ChannelTopic(ConfirmCompletionSignal.CHANNEL));
        container.addMessageListener(
                (message, pattern) -> couponWaiters.onMessage(new String(message.getBody(), StandardCharsets.UTF_8)),
                new ChannelTopic(CouponIssueSignal.CHANNEL));
        container.addMessageListener(
                (message, pattern) -> productDetailCache.onEvictMessage(new String(message.getBody(), StandardCharsets.UTF_8)),
                new ChannelTopic(ProductDetailCache.EVICT_CHANNEL));
        return container;
    }

    // @Bean : 쿠폰 재고용 기본 RedisTemplate. 키/값을 모두 문자열로 직렬화한다.
    // (CouponStockRedisRepository 의 Lua 스크립트가 이 템플릿으로 재고를 다룬다)
    @Bean
    public RedisTemplate<String, String> redisTemplate(RedisConnectionFactory factory) {
        RedisTemplate<String, String> template = new RedisTemplate<>();
        template.setConnectionFactory(factory);
        // 직렬화기 지정: 지정하지 않으면 JDK 직렬화가 적용돼 redis-cli로 값을 읽기 어려워진다.
        template.setKeySerializer(new StringRedisSerializer());
        template.setValueSerializer(new StringRedisSerializer());
        return template;
    }

    // 블랙리스트 · 사용자별 토큰 집합용 문자열 템플릿. 타입을 StringRedisTemplate 로 두지 않는 이유 - Boot 의 기본
    // stringRedisTemplate 이 "StringRedisTemplate 빈이 없을 때" 만 만들어져 이 빈이 기본 템플릿을 밀어낸다
    @Bean(name = "tokenStringRedisTemplate")
    public RedisTemplate<String, String> tokenStringRedisTemplate(
            @Qualifier("tokenRedisConnectionFactory") RedisConnectionFactory factory) {
        RedisTemplate<String, String> template = new RedisTemplate<>();
        template.setConnectionFactory(factory);
        template.setKeySerializer(new StringRedisSerializer());
        template.setValueSerializer(new StringRedisSerializer());
        template.setHashKeySerializer(new StringRedisSerializer());
        template.setHashValueSerializer(new StringRedisSerializer());
        template.afterPropertiesSet();
        return template;
    }

    @Bean(name = "tokenRedisTemplate")
    public RedisTemplate<String, RefreshToken> tokenRedisTemplate(
            @Qualifier("tokenRedisConnectionFactory") RedisConnectionFactory factory) {

        //GenericJackson2JsonRedisSerializer serializer = createGenericSerializer();
        Jackson2JsonRedisSerializer<RefreshToken> jacksonSerializer =
                new Jackson2JsonRedisSerializer<>(RefreshToken.class);

        ObjectMapper om = new ObjectMapper();
        om.registerModule(new JavaTimeModule()); // JavaTimeModule 등록
        // TODO : Deprecated 기능 리팩토링
        jacksonSerializer.setObjectMapper(om);

        RedisTemplate<String, RefreshToken> template = new RedisTemplate<>();
        template.setConnectionFactory(factory);
        template.setKeySerializer(new StringRedisSerializer());
        template.setHashKeySerializer(new StringRedisSerializer());
        template.setValueSerializer(jacksonSerializer);
        template.setHashValueSerializer(jacksonSerializer);
        template.afterPropertiesSet();
        return template;
    }

    @Bean(name = "raffleDrawingRedisTemplate")
    public RedisTemplate<String, RaffleDrawingEvent> raffleDrawingRedisTemplate(RedisConnectionFactory factory) {

        //GenericJackson2JsonRedisSerializer serializer = createGenericSerializer();
        Jackson2JsonRedisSerializer<RaffleDrawingEvent> jacksonSerializer =
                new Jackson2JsonRedisSerializer<>(RaffleDrawingEvent.class);

        ObjectMapper om = new ObjectMapper();
        om.registerModule(new JavaTimeModule()); // JavaTimeModule 등록
        // TODO : Deprecated 기능 리팩토링
        jacksonSerializer.setObjectMapper(om);

        RedisTemplate<String, RaffleDrawingEvent> template = new RedisTemplate<>();
        template.setConnectionFactory(factory);
        template.setKeySerializer(new StringRedisSerializer());
        template.setHashKeySerializer(new StringRedisSerializer());
        template.setValueSerializer(jacksonSerializer);
        template.setHashValueSerializer(jacksonSerializer);
        template.afterPropertiesSet();
        return template;
    }

    private GenericJackson2JsonRedisSerializer createGenericSerializer() {
        return new GenericJackson2JsonRedisSerializer(createPolymorphicObjectMapper());
    }

    private ObjectMapper createPolymorphicObjectMapper() {
        ObjectMapper objectMapper = new ObjectMapper();
        // Java 8+ 날짜 타입 처리
        objectMapper.registerModule(new JavaTimeModule());
        objectMapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        objectMapper.setVisibility(PropertyAccessor.ALL, JsonAutoDetect.Visibility.ANY);
        // 폴리모픽 허용 대상만 명시적으로 등록(화이트리스트)
        PolymorphicTypeValidator ptv = BasicPolymorphicTypeValidator.builder()
                .allowIfBaseType(RaffleDrawingEvent.class)
                .allowIfBaseType(RefreshToken.class)
                .build();

        // 다형성 직렬화 활성화(필요한 경우에만)
        objectMapper.activateDefaultTyping(
                ptv,
                ObjectMapper.DefaultTyping.NON_FINAL,
                JsonTypeInfo.As.PROPERTY
        );

        return objectMapper;
    }

    // @Bean(name = ...) : 같은 타입의 빈이 여러 개라 이름으로 구분한다.
    // 주입받는 쪽은 변수명을 'couponCacheTemplate'으로 맞추거나 @Qualifier로 이 빈을 지정한다.
    // 쿠폰 발급 응답(DTO)을 JSON으로 캐싱하기 위한 전용 템플릿.
    @Bean(name = "couponCacheTemplate")
    public RedisTemplate<String, CouponIssueResponse> couponCacheTemplate(
            RedisConnectionFactory redisConnectionFactory,
            ObjectMapper objectMapper) { // 3. (선택적) ObjectMapper 주입

        RedisTemplate<String, CouponIssueResponse> redisTemplate = new RedisTemplate<>();
        redisTemplate.setConnectionFactory(redisConnectionFactory);

        // 2. DTO용 Jackson Serializer 생성
        Jackson2JsonRedisSerializer<CouponIssueResponse> jacksonSerializer =
                new Jackson2JsonRedisSerializer<>(CouponIssueResponse.class);

        // [수정] 주입받은 objectMapper 대신, JavaTimeModule만 등록된 새 ObjectMapper 사용
        // (기존 objectMapper() 빈의 설정에 따라 의도치 않은 'activateDefaultTyping'이 적용될 수 있음)
        ObjectMapper om = new ObjectMapper();
        om.registerModule(new JavaTimeModule()); // JavaTimeModule 등록
        // TODO : Deprecated 기능 리팩토링
        jacksonSerializer.setObjectMapper(om);

        redisTemplate.setKeySerializer(new StringRedisSerializer());
        redisTemplate.setValueSerializer(jacksonSerializer);
        redisTemplate.setHashKeySerializer(new StringRedisSerializer());
        redisTemplate.setHashValueSerializer(jacksonSerializer);

        redisTemplate.afterPropertiesSet(); // 설정 적용
        return redisTemplate;
    }

    // --- [3. 추가] CacheManager 빈 ---
    /**
     * @Cacheable, @CacheEvict 등 Spring Cache 추상화가 사용할 CacheManager
     */
    // @Bean(name = "couponCacheManager") : @Cacheable/@CacheEvict 가 실제로 값을 넣고 빼는 저장소 관리자.
    // 캐시 이름별로 TTL(만료시간)을 다르게 줘서, 오래된 캐시가 무한정 남지 않도록 한다.
    @Bean(name = "couponCacheManager")
    public CacheManager couponCacheManager(RedisConnectionFactory redisConnectionFactory) {

        // 4. CacheManager 전용 ObjectMapper 설정 (Type 정보 포함)
        PolymorphicTypeValidator ptv = BasicPolymorphicTypeValidator
                .builder()
                .allowIfBaseType(Object.class) // 모든 타입 허용
                .build();

        ObjectMapper cacheObjectMapper = new ObjectMapper();
        cacheObjectMapper.registerModule(new JavaTimeModule());
        // [중요] JSON에 @class 필드를 추가하여, List<> 같은 제네릭 타입도 역직렬화 가능하게 함
        cacheObjectMapper.activateDefaultTyping(ptv, ObjectMapper.DefaultTyping.NON_FINAL);

        // 5. CacheManager의 기본 설정
        RedisCacheConfiguration defaultCacheConfig = RedisCacheConfiguration.defaultCacheConfig()
                .serializeKeysWith(RedisSerializationContext.SerializationPair.fromSerializer(new StringRedisSerializer()))
                // [중요] List<> 처리를 위해 GenericJackson2JsonRedisSerializer 사용
                .serializeValuesWith(RedisSerializationContext.SerializationPair.fromSerializer(new GenericJackson2JsonRedisSerializer(cacheObjectMapper)))
                .entryTtl(Duration.ofMinutes(10)); // 기본 TTL 10분

        // 6. 캐시별로 다른 TTL 설정 (선택 사항)
        Map<String, RedisCacheConfiguration> perCacheConfig = new HashMap<>();
        perCacheConfig.put(COUPON_ITEM_CACHE_NAME, defaultCacheConfig.entryTtl(Duration.ofHours(1))); // 단건 캐시: 1시간
        perCacheConfig.put(COUPON_LIST_CACHE_NAME, defaultCacheConfig.entryTtl(Duration.ofMinutes(5))); // 목록 캐시: 5분

        return RedisCacheManager.RedisCacheManagerBuilder
                .fromConnectionFactory(redisConnectionFactory)
                .cacheDefaults(defaultCacheConfig) // 기본 설정
                .withInitialCacheConfigurations(perCacheConfig) // 캐시별 맞춤 설정
                .build();
    }
}
