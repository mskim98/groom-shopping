import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import groom.backend.domain.product.model.enums.ProductCategory;
import groom.backend.infrastructure.cache.ProductBody;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.openjdk.jol.info.GraphLayout;
import org.openjdk.jol.vm.VM;

/**
 * L1 본문 캐시 엔트리 1건의 크기(JOL). 앱과 같은 설정(expireAfterWrite · maximumSize 100,000)의 Caffeine 에 실제 상품 행을 담아 잰다
 * 입력(TSV): id, name, description, price, category, image_url, flash_sale
 */
public class JolEntry {
    public static void main(String[] args) throws Exception {
        List<String> rows = Files.readAllLines(Path.of(args[0]));
        int n = rows.size();
        UUID[] keys = new UUID[n];
        ProductBody[] values = new ProductBody[n];
        for (int i = 0; i < n; i++) {
            String[] c = rows.get(i).split("\t", -1);
            keys[i] = UUID.fromString(c[0]);
            // DB 문자열을 매번 새 객체로 - L2 JSON 에서 되살린 값처럼 서로 공유하지 않는다
            values[i] = new ProductBody(UUID.fromString(c[0]), new String(c[1].toCharArray()), new String(c[2].toCharArray()),
                    Integer.valueOf(c[3]), ProductCategory.valueOf(c[4]), c[5].isEmpty() ? null : new String(c[5].toCharArray()), c[6].equals("t"));
        }
        // executor 는 객체 그래프가 공용 스레드 풀까지 번지지 않게 바꾼 것 - 노드 구조는 만료 · 상한 설정이 정한다
        Cache<UUID, ProductBody> cache = Caffeine.newBuilder().expireAfterWrite(Duration.ofMinutes(10)).maximumSize(100_000)
                .executor(Runnable::run).build();
        cache.cleanUp();
        long empty = GraphLayout.parseInstance(cache).totalSize();
        for (int i = 0; i < n; i++) {
            cache.put(keys[i], values[i]);
        }
        cache.cleanUp();
        long full = GraphLayout.parseInstance(cache).totalSize();
        // 배열을 가변 인자로 넘기면 원소들이 뿌리가 된다 - 배열 자체는 합계에 들어가지 않는다
        long keyBytes = GraphLayout.parseInstance((Object[]) keys).totalSize();
        // 열거형 상수(category)는 모든 값이 함께 쓰므로 뺀다
        long shared = GraphLayout.parseInstance(Arrays.stream(values).map(ProductBody::category).distinct().toArray()).totalSize();
        long valueBytes = GraphLayout.parseInstance((Object[]) values).totalSize() - shared;
        long perEntry = (full - empty) / n;
        System.out.printf("entries=%d key=%d value=%d total=%d structure=%d empty_cache=%d full_cache=%d%n",
                n, keyBytes / n, valueBytes / n, perEntry, perEntry - keyBytes / n - valueBytes / n, empty, full);
        System.out.println(VM.current().details().split("\n")[0]);
    }
}
