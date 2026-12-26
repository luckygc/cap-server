package github.luckygc.cap.internal.instrumentation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import github.luckygc.cap.InstrumentationOptions;
import github.luckygc.cap.internal.json.ProtocolJsonCodec;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Instrumentation 生成测试")
class InstrumentationGeneratorTest {

    private static final Instant NOW = Instant.ofEpochMilli(1_700_000_000_000L);

    @Test
    @DisplayName("fixture 由真实上游生成且保存原始脚本")
    void fixtureComesFromUpstreamGenerator() throws IOException {
        Map<String, Object> fixture = readFixture();

        assertThat(fixture.get("id")).isEqualTo("0724415e7b98b5d2ef0c294663809dba");
        assertThat(fixture.get("expires")).isEqualTo(1_700_000_300_000L);
        assertThat(fixture.get("expectedVals"))
                .isEqualTo(List.of(494_910L, 243_196L, 714_463L, 691_575L));
        assertThat(inflate((String) fixture.get("instrumentation")))
                .isEqualTo(fixture.get("script"));
        assertThat(fixture.get("script").toString())
                .contains("parent.postMessage", "document.createElement", "EventTarget")
                .contains("node:internal", "leakHashes", "leak2");
        assertThat(fixture.get("source").toString())
                .contains("version=capjs-core 0.1.1", "commit=f9ffadb");
    }

    @Test
    @DisplayName("Java 生成结果逐字段匹配真实上游 fixture")
    void javaGenerationMatchesUpstreamFixture() throws IOException {
        Map<String, Object> fixture = readFixture();
        InstrumentationGenerator generator =
                new InstrumentationGenerator(
                        new UpstreamFixtureSecureRandom(), Clock.fixed(NOW, ZoneOffset.UTC));

        InstrumentationGenerator.GeneratedInstrumentation actual =
                generator.generate(InstrumentationOptions.builder().level(0).build());

        assertThat(actual.id()).isEqualTo(fixture.get("id"));
        assertThat(actual.expires()).isEqualTo(fixture.get("expires"));
        assertThat(actual.vars()).isEqualTo(fixture.get("vars"));
        assertThat(actual.expectedVals().stream().map(Long::valueOf).collect(Collectors.toList()))
                .isEqualTo(fixture.get("expectedVals"));
        assertThat(actual.blockAutomatedBrowsers())
                .isEqualTo(fixture.get("blockAutomatedBrowsers"));
        assertThat(inflate(actual.instrumentation())).isEqualTo(fixture.get("script"));
    }

    @Test
    @DisplayName("确定随机源生成四变量、20 次运算和 raw Deflate 标准 Base64")
    void generatesDynamicChallengeWithInjectableRandomness() throws IOException {
        InstrumentationGenerator generator = generator(17);

        InstrumentationGenerator.GeneratedInstrumentation generated =
                generator.generate(InstrumentationOptions.builder().level(0).build());
        String script = inflate(generated.instrumentation());

        assertThat(generated.id()).matches("[0-9a-f]{32}");
        assertThat(generated.expires()).isEqualTo(NOW.toEpochMilli() + 300_000);
        assertThat(generated.vars())
                .hasSize(4)
                .allMatch(value -> value.matches("[a-z][a-z0-9]{11}"));
        assertThat(generated.expectedVals())
                .hasSize(4)
                .allMatch(value -> value >= 100_000 && value < 1_000_000);
        assertThat(generated.vars()).allSatisfy(value -> assertThat(script).contains(value));
        assertThat(script)
                .contains(generated.id(), "parent.postMessage", "type: 'cap:instr'")
                .contains("document.createElement('div')", "innerText", "parseInt")
                .contains("HTMLElement", "Window", "Document", "Navigator", "EventTarget")
                .contains("node:internal", "moduleEvaluation", "leakHashes", "leak2");
        assertThat(Base64.getDecoder().decode(generated.instrumentation())).isNotEmpty();

        InstrumentationGenerator.GeneratedInstrumentation repeated =
                generator(17).generate(InstrumentationOptions.builder().level(0).build());
        assertThat(repeated).isEqualTo(generated);
    }

    @Test
    @DisplayName("启用自动化拦截时加入上游检查和 blocked wire")
    void addsAutomatedBrowserChecksOnlyWhenEnabled() throws IOException {
        String disabled =
                inflate(
                        generator(91)
                                .generate(InstrumentationOptions.builder().level(0).build())
                                .instrumentation());
        String enabled =
                inflate(
                        generator(91)
                                .generate(
                                        InstrumentationOptions.builder()
                                                .level(0)
                                                .blockAutomatedBrowsers(true)
                                                .build())
                                .instrumentation());

        assertThat(disabled).doesNotContain("blocked:true");
        assertThat(enabled)
                .contains("blocked: true", "getOwnPropertyDescriptors(navigator)")
                .contains("Object.getOwnPropertyNames(window)")
                .doesNotContain("navigator.plugins.length === 0")
                .doesNotContain("navigator.languages.length === 0");
        assertThat(enabled.length()).isGreaterThan(disabled.length());
    }

    @Test
    @DisplayName("内置 level 0 到 3 转换保留协议关键语法")
    void builtInTransformerPreservesGeneratedScript() throws IOException {
        String raw = generatedScript(41, 0);
        String compact = generatedScript(41, 1);
        String stringTable = generatedScript(41, 2);
        String compactStringTable = generatedScript(41, 3);

        assertThat(raw).contains("\n").doesNotStartWith("var _T");
        assertThat(compact).isEqualTo(raw.replaceAll("\\n\\s*", ""));
        assertThat(stringTable).startsWith("var _T").contains("\n");
        assertThat(compactStringTable).isEqualTo(stringTable.replaceAll("\\n\\s*", ""));
        assertThat(List.of(raw, compact, stringTable, compactStringTable)).doesNotHaveDuplicates();
        for (String script : List.of(raw, compact, stringTable, compactStringTable)) {
            assertThat(script)
                    .contains("postMessage", "cap:instr", "Date.now()", "/\\(native:/")
                    .contains("new Function", "CustomEvent");
        }
        if (nodeChecksEnabled()) {
            assertNodeSyntax(stringTable);
            assertNodeSyntax(compactStringTable);
        }
    }

    @Test
    @DisplayName("字符串表保留对象键、括号键、direct eval 与嵌套转义引号语义")
    void stringTablePreservesRepresentativeJavaScriptSemantics() throws IOException {
        String sample =
                "(()=>{\n"
                        + "const nested={key:'value','bracket-key':'bracket'};"
                        + "const source='({\\\"x\\\":\\\"a\\\\\\\"b\\\"})';"
                        + "const parsed=eval(source);"
                        + "return [nested.key,nested['bracket-key'],parsed.x];})()";
        for (int level : List.of(2, 3)) {
            String transformed =
                    InstrumentationOptions.builder()
                            .level(level)
                            .build()
                            .transformer()
                            .transform(sample, level);
            Matcher table = Pattern.compile("^var (_T[a-z0-9]+)=\\[").matcher(transformed);
            assertThat(table.find()).isTrue();
            String tableName = table.group(1);
            assertThat(transformed)
                    .contains("[" + tableName + "[1]]:" + tableName + "[2]")
                    .contains("nested[" + tableName + "[1]]")
                    .contains("const source=" + tableName + "[3]", "eval(source)")
                    .contains("'({\\\"x\\\":\\\"a\\\\\\\"b\\\"})'");
            if (nodeChecksEnabled()) {
                assertNodeSyntax(transformed);
                assertThat(executeJavaScript(transformed)).isEqualTo(executeJavaScript(sample));
            }
        }
    }

    @Test
    @DisplayName("自定义 transformer 异常、null 和超大输出安全失败")
    void rejectsUnsafeTransformerResults() {
        assertThatIllegalStateException()
                .isThrownBy(
                        () ->
                                generator(1)
                                        .generate(
                                                InstrumentationOptions.builder()
                                                        .transformer(
                                                                (script, level) -> {
                                                                    throw new RuntimeException();
                                                                })
                                                        .build()));
        assertThatIllegalStateException()
                .isThrownBy(
                        () ->
                                generator(1)
                                        .generate(
                                                InstrumentationOptions.builder()
                                                        .transformer((script, level) -> null)
                                                        .build()));
        assertThatIllegalStateException()
                .isThrownBy(
                        () ->
                                generator(1)
                                        .generate(
                                                InstrumentationOptions.builder()
                                                        .transformer(
                                                                (script, level) ->
                                                                        "x".repeat(262_145))
                                                        .build()));
    }

    @Test
    @DisplayName("TTL 仅接受正值且不超过一天")
    void boundsTtl() {
        InstrumentationGenerator generator = generator(3);

        assertThatIllegalArgumentException()
                .isThrownBy(
                        () -> generator.generate(InstrumentationOptions.defaults(), Duration.ZERO));
        assertThatIllegalArgumentException()
                .isThrownBy(
                        () ->
                                generator.generate(
                                        InstrumentationOptions.defaults(),
                                        Duration.ofDays(1).plusMillis(1)));
        assertThatIllegalArgumentException()
                .isThrownBy(
                        () ->
                                generator.generate(
                                        InstrumentationOptions.defaults(), Duration.ofNanos(1)));
    }

    @Test
    @DisplayName("生产路径批量读取安全随机字节，不以短种子替代脚本随机源")
    void scriptUsesBatchesOfSecureRandomBytes() {
        List<Integer> reads = new ArrayList<>();
        SecureRandom source =
                new SecureRandom() {
                    @Override
                    public void nextBytes(byte[] bytes) {
                        reads.add(bytes.length);
                        super.nextBytes(bytes);
                    }
                };
        InstrumentationGenerator generator =
                new InstrumentationGenerator(() -> source, Clock.fixed(NOW, ZoneOffset.UTC));

        generator.generate(InstrumentationOptions.defaults());

        assertThat(reads.get(0)).isEqualTo(16);
        assertThat(reads.subList(1, reads.size()))
                .isNotEmpty()
                .allMatch(size -> size >= Long.BYTES * 4);
    }

    @Test
    @DisplayName("默认生成器在多线程并发下生成唯一 challenge ID 与合法脚本")
    void generatesUniqueIdsAndValidScriptsConcurrently() throws Exception {
        InstrumentationGenerator generator = new InstrumentationGenerator();
        InstrumentationOptions options =
                InstrumentationOptions.builder().level(3).blockAutomatedBrowsers(true).build();
        int threads = 8;
        int perThread = 25;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<List<InstrumentationGenerator.GeneratedInstrumentation>>> futures =
                    new ArrayList<>(threads);
            for (int thread = 0; thread < threads; thread++) {
                futures.add(
                        pool.submit(
                                () -> {
                                    ready.countDown();
                                    start.await();
                                    List<InstrumentationGenerator.GeneratedInstrumentation>
                                            results = new ArrayList<>(perThread);
                                    for (int index = 0; index < perThread; index++) {
                                        results.add(generator.generate(options));
                                    }
                                    return results;
                                }));
            }
            ready.await();
            start.countDown();

            Set<String> ids = new HashSet<>(threads * perThread);
            for (Future<List<InstrumentationGenerator.GeneratedInstrumentation>> future : futures) {
                for (InstrumentationGenerator.GeneratedInstrumentation generated : future.get()) {
                    assertThat(generated.id()).matches("[0-9a-f]{32}");
                    assertThat(ids.add(generated.id())).isTrue();
                    assertThat(generated.vars())
                            .hasSize(4)
                            .allMatch(value -> value.matches("[a-z][a-z0-9]{11}"));
                    assertThat(generated.expectedVals())
                            .hasSize(4)
                            .allMatch(value -> value >= 100_000 && value < 1_000_000);
                    String script = inflate(generated.instrumentation());
                    assertThat(script)
                            .contains(generated.id(), "postMessage", "cap:instr", "Date.now()")
                            .contains("new Function", "CustomEvent");
                }
            }
            assertThat(ids).hasSize(threads * perThread);
        } finally {
            pool.shutdownNow();
        }
    }

    private static InstrumentationGenerator generator(long seed) {
        return new InstrumentationGenerator(
                new DeterministicSecureRandom(seed), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static String generatedScript(long seed, int level) throws IOException {
        return inflate(
                generator(seed)
                        .generate(InstrumentationOptions.builder().level(level).build())
                        .instrumentation());
    }

    private static void assertNodeSyntax(String script) throws IOException {
        Process process = new ProcessBuilder("node", "--check").start();
        process.getOutputStream().write(script.getBytes(StandardCharsets.UTF_8));
        process.getOutputStream().close();
        String error = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        try {
            assertThat(process.waitFor()).as(error).isZero();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
    }

    private static boolean nodeChecksEnabled() {
        return Boolean.getBoolean("cap.nodeChecks");
    }

    private static String executeJavaScript(String script) throws IOException {
        String encoded =
                Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_8));
        Process process =
                new ProcessBuilder(
                                "node",
                                "-e",
                                "const s=Buffer.from(process.argv[1],'base64').toString();"
                                        + "process.stdout.write(JSON.stringify((0,eval)(s)))",
                                encoded)
                        .start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        String error = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        try {
            assertThat(process.waitFor()).as(error).isZero();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
        return output;
    }

    private static String inflate(String encoded) throws IOException {
        byte[] compressed = Base64.getDecoder().decode(encoded);
        try (InflaterInputStream input =
                        new InflaterInputStream(
                                new java.io.ByteArrayInputStream(compressed), new Inflater(true));
                ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            input.transferTo(output);
            return output.toString(StandardCharsets.UTF_8);
        }
    }

    private static Map<String, Object> readFixture() throws IOException {
        try (InputStream input =
                InstrumentationGeneratorTest.class.getResourceAsStream(
                        "/fixtures/capjs-core-0.1.1/instrumentation.json")) {
            assertThat(input).isNotNull();
            return new ProtocolJsonCodec().readObject(input.readAllBytes());
        }
    }

    private static final class DeterministicSecureRandom extends SecureRandom {

        private long state;

        private DeterministicSecureRandom(long seed) {
            state = seed;
        }

        @Override
        public void nextBytes(byte[] bytes) {
            for (int index = 0; index < bytes.length; index++) {
                bytes[index] = (byte) nextInt(256);
            }
        }

        @Override
        public int nextInt(int bound) {
            state = state * 6_364_136_223_846_793_005L + 1_442_695_040_888_963_407L;
            return (int) Long.remainderUnsigned(state, bound);
        }

        @Override
        public double nextDouble() {
            return Integer.toUnsignedLong(nextInt(Integer.MAX_VALUE)) / (double) Integer.MAX_VALUE;
        }
    }

    private static final class UpstreamFixtureSecureRandom extends SecureRandom {

        private int byteIndex;
        private int integerIndex;
        private long mathState = 0x12345678L;

        @Override
        public void nextBytes(byte[] bytes) {
            for (int index = 0; index < bytes.length; index++) {
                bytes[index] = (byte) ((byteIndex++ * 29 + 7) & 0xff);
            }
        }

        @Override
        public int nextInt(int origin, int bound) {
            int range = bound - origin;
            return origin + Math.floorMod(integerIndex++ * 7_919 + 104_729, range);
        }

        @Override
        public int nextInt(int bound) {
            return nextInt(0, bound);
        }

        @Override
        public double nextDouble() {
            mathState = (mathState * 1_664_525 + 1_013_904_223) & 0xffff_ffffL;
            return mathState / 4_294_967_296.0;
        }
    }
}
