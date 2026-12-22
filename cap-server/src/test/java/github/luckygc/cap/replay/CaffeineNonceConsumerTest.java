package github.luckygc.cap.replay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.benmanes.caffeine.cache.Ticker;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Caffeine 防重放测试")
class CaffeineNonceConsumerTest {

    @Test
    @DisplayName("32 个并发消费同一签名时恰好一个成功")
    void claimsSameSignatureAtomically() throws Exception {
        CaffeineNonceConsumer consumer = new CaffeineNonceConsumer();
        CountDownLatch ready = new CountDownLatch(32);
        CountDownLatch start = new CountDownLatch(1);

        ExecutorService executor = Executors.newFixedThreadPool(32);
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int index = 0; index < 32; index++) {
                results.add(
                        executor.submit(
                                () -> {
                                    ready.countDown();
                                    start.await();
                                    return consumer.consume(
                                            "same-signature", Duration.ofMinutes(1));
                                }));
            }

            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            long accepted = 0;
            for (Future<Boolean> result : results) {
                if (result.get(10, TimeUnit.SECONDS)) {
                    accepted++;
                }
            }
            assertThat(accepted).isOne();
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    @DisplayName("每项 TTL 到期后允许再次消费")
    void allowsConsumptionAfterEntryExpires() throws Exception {
        FakeTicker ticker = new FakeTicker();
        CaffeineNonceConsumer consumer = new CaffeineNonceConsumer(100, ticker);

        assertThat(consumer.consume("signature", Duration.ofSeconds(2))).isTrue();
        assertThat(consumer.consume("signature", Duration.ofSeconds(2))).isFalse();

        ticker.advance(Duration.ofSeconds(2));

        assertThat(consumer.consume("signature", Duration.ofSeconds(2))).isTrue();
    }

    @Test
    @DisplayName("容量上限在清理后生效")
    void boundsCacheSize() throws Exception {
        CaffeineNonceConsumer consumer = new CaffeineNonceConsumer(2, new FakeTicker());

        assertThat(consumer.consume("one", Duration.ofHours(1))).isTrue();
        assertThat(consumer.consume("two", Duration.ofHours(1))).isTrue();
        assertThatThrownBy(() -> consumer.consume("three", Duration.ofHours(1)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(consumer.consume("one", Duration.ofHours(1))).isFalse();
        assertThat(consumer.estimatedSize()).isEqualTo(2);
    }

    @Test
    @DisplayName("容量压力不得淘汰 TTL 内已消费签名")
    void neverEvictsLiveConsumedSignatures() throws Exception {
        CaffeineNonceConsumer consumer = new CaffeineNonceConsumer(2, new FakeTicker());

        assertThat(consumer.consume("protected", Duration.ofHours(1))).isTrue();
        assertThat(consumer.consume("second", Duration.ofHours(1))).isTrue();
        int rejected = 0;
        for (int index = 0; index < 1_000; index++) {
            String signature = "overflow-" + index;
            try {
                consumer.consume(signature, Duration.ofHours(1));
            } catch (IllegalStateException exception) {
                rejected++;
            }
        }

        assertThat(consumer.consume("protected", Duration.ofHours(1))).isFalse();
        assertThat(rejected).isEqualTo(1_000);
    }

    @Test
    @DisplayName("TTL 到期清理后容量可再次准入")
    void admitsAfterExpiredCapacityIsCleaned() throws Exception {
        FakeTicker ticker = new FakeTicker();
        CaffeineNonceConsumer consumer = new CaffeineNonceConsumer(1, ticker);

        assertThat(consumer.consume("old", Duration.ofSeconds(1))).isTrue();
        ticker.advance(Duration.ofSeconds(1));

        assertThat(consumer.consume("new", Duration.ofHours(1))).isTrue();
        assertThat(consumer.consume("new", Duration.ofHours(1))).isFalse();
    }

    @Test
    @DisplayName("并发不同签名不得超过硬容量")
    void concurrentAdmissionsRespectHardCapacity() throws Exception {
        int capacity = 8;
        CaffeineNonceConsumer consumer = new CaffeineNonceConsumer(capacity, new FakeTicker());
        ExecutorService executor = Executors.newFixedThreadPool(32);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int index = 0; index < 64; index++) {
                String signature = "signature-" + index;
                results.add(
                        executor.submit(
                                () -> {
                                    start.await();
                                    try {
                                        return consumer.consume(signature, Duration.ofHours(1));
                                    } catch (IllegalStateException exception) {
                                        return false;
                                    }
                                }));
            }
            start.countDown();
            long admitted = 0;
            for (Future<Boolean> result : results) {
                if (result.get(10, TimeUnit.SECONDS)) {
                    admitted++;
                }
            }
            assertThat(admitted).isEqualTo(capacity);
            assertThat(consumer.estimatedSize()).isEqualTo(capacity);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    @DisplayName("TTL 截断为 1 纳秒到 24 小时且超大 Duration 不溢出")
    void clampsTtlWithoutDurationOverflow() throws Exception {
        FakeTicker ticker = new FakeTicker();
        CaffeineNonceConsumer consumer = new CaffeineNonceConsumer(100, ticker);

        assertThat(consumer.consume("zero", Duration.ZERO)).isTrue();
        ticker.advance(Duration.ofNanos(1));
        assertThat(consumer.consume("zero", Duration.ZERO)).isTrue();

        assertThat(consumer.consume("huge", Duration.ofSeconds(Long.MAX_VALUE))).isTrue();
        ticker.advance(Duration.ofHours(24).minusNanos(1));
        assertThat(consumer.consume("huge", Duration.ofSeconds(Long.MAX_VALUE))).isFalse();
        ticker.advance(Duration.ofNanos(1));
        assertThat(consumer.consume("huge", Duration.ofSeconds(Long.MAX_VALUE))).isTrue();
    }

    @Test
    @DisplayName("容量只允许 1 到 10000000")
    void validatesMaximumSizeRange() {
        assertThatIllegalArgumentException().isThrownBy(() -> new CaffeineNonceConsumer(0));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new CaffeineNonceConsumer(10_000_001));
    }

    @Test
    @DisplayName("混合 TTL 按各自到期时间乱序淘汰")
    void expiresMixedTtlEntriesInDeadlineOrder() {
        FakeTicker ticker = new FakeTicker();
        CaffeineNonceConsumer consumer = new CaffeineNonceConsumer(10, ticker);

        assertThat(consumer.consume("long", Duration.ofSeconds(30))).isTrue();
        assertThat(consumer.consume("short", Duration.ofSeconds(5))).isTrue();
        assertThat(consumer.consume("medium", Duration.ofSeconds(15))).isTrue();
        assertThat(consumer.estimatedSize()).isEqualTo(3);

        ticker.advance(Duration.ofSeconds(5));
        assertThat(consumer.consume("long", Duration.ofSeconds(30))).isFalse();
        assertThat(consumer.consume("medium", Duration.ofSeconds(15))).isFalse();
        assertThat(consumer.consume("short", Duration.ofSeconds(5))).isTrue();
        assertThat(consumer.estimatedSize()).isEqualTo(3);

        ticker.advance(Duration.ofSeconds(10));
        assertThat(consumer.consume("long", Duration.ofSeconds(30))).isFalse();
        assertThat(consumer.consume("medium", Duration.ofSeconds(15))).isTrue();

        ticker.advance(Duration.ofSeconds(15));
        assertThat(consumer.consume("long", Duration.ofSeconds(30))).isTrue();
    }

    @Test
    @DisplayName("部分条目到期后仅恢复对应容量")
    void recoversCapacityAfterPartialExpiry() {
        FakeTicker ticker = new FakeTicker();
        CaffeineNonceConsumer consumer = new CaffeineNonceConsumer(3, ticker);

        assertThat(consumer.consume("keep", Duration.ofSeconds(60))).isTrue();
        assertThat(consumer.consume("expire-a", Duration.ofSeconds(10))).isTrue();
        assertThat(consumer.consume("expire-b", Duration.ofSeconds(20))).isTrue();
        assertThatThrownBy(() -> consumer.consume("overflow", Duration.ofSeconds(60)))
                .isInstanceOf(IllegalStateException.class);

        ticker.advance(Duration.ofSeconds(10));
        assertThat(consumer.consume("new-1", Duration.ofSeconds(60))).isTrue();
        assertThat(consumer.estimatedSize()).isEqualTo(3);
        assertThatThrownBy(() -> consumer.consume("new-2", Duration.ofSeconds(60)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(consumer.consume("keep", Duration.ofSeconds(60))).isFalse();
        assertThat(consumer.consume("expire-b", Duration.ofSeconds(60))).isFalse();

        ticker.advance(Duration.ofSeconds(10));
        assertThat(consumer.consume("new-2", Duration.ofSeconds(60))).isTrue();
        assertThat(consumer.estimatedSize()).isEqualTo(3);
    }

    @Test
    @DisplayName("已过期签名重新插入后沿用新 TTL 且不污染容量")
    void reinsertingExpiredSignatureUsesNewTtlAndExactSize() {
        FakeTicker ticker = new FakeTicker();
        CaffeineNonceConsumer consumer = new CaffeineNonceConsumer(2, ticker);

        assertThat(consumer.consume("sig", Duration.ofSeconds(5))).isTrue();
        assertThat(consumer.consume("other", Duration.ofSeconds(60))).isTrue();

        ticker.advance(Duration.ofSeconds(5));
        assertThat(consumer.consume("sig", Duration.ofSeconds(30))).isTrue();
        assertThat(consumer.estimatedSize()).isEqualTo(2);

        ticker.advance(Duration.ofSeconds(10));
        assertThat(consumer.consume("sig", Duration.ofSeconds(30))).isFalse();
        assertThat(consumer.estimatedSize()).isEqualTo(2);

        ticker.advance(Duration.ofSeconds(20));
        assertThat(consumer.consume("sig", Duration.ofSeconds(10))).isTrue();
        assertThat(consumer.estimatedSize()).isEqualTo(2);
    }

    @Test
    @DisplayName("cleanUp 主动清理已过期条目并更新 estimatedSize")
    void cleanUpEvictsExpiredEntriesAndUpdatesEstimatedSize() {
        FakeTicker ticker = new FakeTicker();
        CaffeineNonceConsumer consumer = new CaffeineNonceConsumer(10, ticker);

        assertThat(consumer.consume("short-1", Duration.ofSeconds(5))).isTrue();
        assertThat(consumer.consume("short-2", Duration.ofSeconds(5))).isTrue();
        assertThat(consumer.consume("long-1", Duration.ofSeconds(30))).isTrue();
        assertThat(consumer.estimatedSize()).isEqualTo(3);

        ticker.advance(Duration.ofSeconds(5));
        consumer.cleanUp();
        assertThat(consumer.estimatedSize()).isEqualTo(1);

        ticker.advance(Duration.ofSeconds(25));
        consumer.cleanUp();
        assertThat(consumer.estimatedSize()).isZero();
    }

    @Test
    @DisplayName("Ticker 跨越 Long.MAX_VALUE 回绕时过期顺序仍正确")
    void handlesTickerWrapAroundNearLongMaxValue() {
        long startNanos = Long.MAX_VALUE - Duration.ofSeconds(10).toNanos();
        FakeTicker ticker = new FakeTicker(startNanos);
        CaffeineNonceConsumer consumer = new CaffeineNonceConsumer(10, ticker);

        assertThat(consumer.consume("before-wrap", Duration.ofSeconds(5))).isTrue();
        assertThat(consumer.consume("after-wrap", Duration.ofSeconds(20))).isTrue();
        assertThat(consumer.consume("later-after-wrap", Duration.ofSeconds(40))).isTrue();

        ticker.advance(Duration.ofSeconds(5));
        consumer.cleanUp();
        assertThat(consumer.estimatedSize()).isEqualTo(2);
        assertThat(consumer.consume("before-wrap", Duration.ofSeconds(5))).isTrue();
        assertThat(consumer.consume("after-wrap", Duration.ofSeconds(20))).isFalse();

        ticker.advance(Duration.ofSeconds(15));
        assertThat(ticker.read()).isNegative();
        assertThat(consumer.consume("after-wrap", Duration.ofSeconds(10))).isTrue();
        assertThat(consumer.consume("later-after-wrap", Duration.ofSeconds(10))).isFalse();

        ticker.advance(Duration.ofSeconds(20));
        assertThat(consumer.consume("later-after-wrap", Duration.ofSeconds(10))).isTrue();
    }

    @Test
    @DisplayName("存在 50000 活跃签名时 consume 仍保持次线性延迟")
    void consumeScalesSublinearlyWithFiftyThousandLiveNonces() {
        int seedCount = 50_000;
        int probeCount = 2_000;
        FakeTicker ticker = new FakeTicker();
        CaffeineNonceConsumer consumer =
                new CaffeineNonceConsumer(seedCount + probeCount + 100, ticker);
        Duration ttl = Duration.ofMinutes(10);

        for (int index = 0; index < seedCount; index++) {
            assertThat(consumer.consume("seed-" + index, ttl)).isTrue();
        }
        assertThat(consumer.estimatedSize()).isEqualTo(seedCount);

        long startNanos = System.nanoTime();
        for (int index = 0; index < probeCount; index++) {
            assertThat(consumer.consume("probe-" + index, ttl)).isTrue();
        }
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        assertThat(consumer.estimatedSize()).isEqualTo(seedCount + probeCount);
        assertThat(elapsedMillis)
                .as("2000 consume() calls with 50000 live nonces should be far faster than O(N)")
                .isLessThan(500L);
    }

    private static final class FakeTicker implements Ticker {

        private final AtomicLong nanos;

        FakeTicker() {
            this(0L);
        }

        FakeTicker(long initialNanos) {
            this.nanos = new AtomicLong(initialNanos);
        }

        @Override
        public long read() {
            return nanos.get();
        }

        void advance(Duration duration) {
            nanos.addAndGet(duration.toNanos());
        }
    }
}
