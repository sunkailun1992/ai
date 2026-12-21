package com.kellen.file;

import com.kellen.config.AiProperties;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * 附件校验的合计时限（{@code ai.dialogue.media-validation-timeout}，服务间熔断设计稿“流式对话”）：每次
 * {@link MediaInputValidator#validateUrlMedia} 定一个截止时间，全部附件合用；等响应头、等一块正文的超时取原来的值与剩余时间中较小的。
 *
 * <p>截止时间按注入的单调时钟算（{@link MediaInputValidator#useClock}）。时钟只由本机替身在回应之前拨动，用例结果由拨了多少决定，
 * 不靠真实时间。两个“卡住”的用例要由 JDK 或本类在真实时间里按算出的时长放弃：替身把剩余时间拨到 {@value #STUCK_REMAINING_MILLIS} 毫秒，
 * 用例最多等 {@value #STUCK_WAIT_SECONDS} 秒（有总时限的等待，不量耗时）；超时若没取剩余时间，要等原来的 15 到 20 秒，等不到结果用例就失败。</p>
 *
 * <p>替身每个用例一个、随机端口，响应都带 {@code Connection: close}，不依赖连接复用；卡住的请求在用例结束时放开。</p>
 */
class MediaInputValidatorDeadlineTest {

    private static final int BYTES = 20; // 替身附件的字节数。

    private static final long STUCK_REMAINING_MILLIS = 100; // 卡住的用例里留给截止时间的余量。

    private static final long STUCK_WAIT_SECONDS = 5; // 卡住的用例最多等多久：远长于余量，远短于原来的读超时。

    private static final String UNREADABLE = "failed to read media url content"; // 取附件出错（含到点）时的固定提示。

    private final AtomicLong clock = new AtomicLong(); // 假的单调时钟读数（纳秒），只由替身拨动。

    private final AtomicInteger gets = new AtomicInteger(); // 替身收到的 GET 个数。

    private final CountDownLatch released = new CountDownLatch(1); // 用例结束时放开卡住的请求。

    private final ExecutorService serverThreads = Executors.newCachedThreadPool();

    private HttpServer server;

    private MediaInputValidator validator;

    @AfterEach
    void stop() {
        released.countDown();
        if (validator != null) {
            validator.close();
        }
        if (server != null) {
            server.stop(0);
        }
        serverThreads.shutdownNow();
    }

    /**
     * 两个附件合用一个截止时间：时限 10 秒，替身每回一个 GET 就把时钟拨快 6 秒。只有一个附件时用 6 秒，通过；两个附件用到 12 秒，
     * 第二个读正文时已过截止时间，整次校验按“读不到附件”失败。附件若各自计时，或根本不计时，两个也会通过。
     */
    @Test
    void allAttachmentsShareOneDeadline() throws IOException {
        startServer(0, exchange -> {
            clock.addAndGet(TimeUnit.SECONDS.toNanos(6));
            image(exchange);
        });
        useValidator(Duration.ofSeconds(10));

        assertThat(validator.validateUrlMedia(List.of(attachment("/a.png")))).hasSize(1);
        assertThatThrownBy(() -> validator.validateUrlMedia(List.of(attachment("/a.png"), attachment("/b.png"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(UNREADABLE);
    }

    /**
     * 截止时间按一次请求算，不跨请求：时限 10 秒，替身每回一个 GET 拨快 6 秒；同一个校验器连着校验三次，每次一个附件，三次都通过
     * （合计 18 秒，截止时间若跨请求，第二次就会失败）。
     */
    @Test
    void eachRequestHasItsOwnDeadline() throws IOException {
        startServer(0, exchange -> {
            clock.addAndGet(TimeUnit.SECONDS.toNanos(6));
            image(exchange);
        });
        useValidator(Duration.ofSeconds(10));

        for (String path : List.of("/a.png", "/b.png", "/c.png")) {
            assertThat(validator.validateUrlMedia(List.of(attachment(path))))
                    .singleElement().satisfies(item -> assertThat(item.sizeBytes()).isEqualTo(BYTES));
        }
        assertThat(gets).hasValue(3);
    }

    /**
     * 不回响应头的附件：HEAD 回来时替身已把剩余时间拨到 100 毫秒，GET 等响应头的时限取它，不取原来的 20 秒（建连 5 秒加读二进制 15 秒），
     * 很快按“读不到附件”失败。
     */
    @Test
    void aStuckAttachmentStopsAtTheDeadline() throws IOException {
        startServer(leaving(Duration.ofSeconds(45), STUCK_REMAINING_MILLIS), exchange -> awaitRelease());
        useValidator(Duration.ofSeconds(45));

        assertTimeoutPreemptively(Duration.ofSeconds(STUCK_WAIT_SECONDS), () ->
                assertThatThrownBy(() -> validator.validateUrlMedia(List.of(attachment("/a.png"))))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessage(UNREADABLE));
    }

    /**
     * 正文读到一半卡住：响应头回来后，替身把剩余时间拨到 100 毫秒，吐一个字节就不再吐。正在等的那一块也只等剩下的时间就失败，
     * 不等原来 15 秒的读超时（一条连接的读超时若在连上时定死，就要等满 15 秒）。
     */
    @Test
    void aReadInProgressStopsAtTheDeadline() throws IOException {
        startServer(0, exchange -> {
            exchange.sendResponseHeaders(200, BYTES);
            clock.addAndGet(leaving(Duration.ofSeconds(45), STUCK_REMAINING_MILLIS));
            OutputStream body = exchange.getResponseBody();
            body.write('x');
            body.flush();
            awaitRelease();
        });
        useValidator(Duration.ofSeconds(45));

        assertTimeoutPreemptively(Duration.ofSeconds(STUCK_WAIT_SECONDS), () ->
                assertThatThrownBy(() -> validator.validateUrlMedia(List.of(attachment("/a.png"))))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessage(UNREADABLE));
    }

    /**
     * 时限必须是正数：配成 0 时启动就失败，并点出配置键。
     */
    @Test
    void theDeadlineMustBePositive() {
        assertThatThrownBy(() -> new MediaInputValidator(properties(Duration.ZERO)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ai.dialogue.media-validation-timeout");
    }

    /** 用假时钟的校验器，附件数上限 2。 */
    private void useValidator(Duration validationTimeout) {
        validator = new MediaInputValidator(properties(validationTimeout));
        validator.useClock(clock::get);
    }

    /** 从时钟的起点算，拨到截止时间之前还剩 {@code remainingMillis} 毫秒要拨多少纳秒。 */
    private static long leaving(Duration validationTimeout, long remainingMillis) {
        return validationTimeout.toNanos() - TimeUnit.MILLISECONDS.toNanos(remainingMillis);
    }

    private MediaInput attachment(String path) {
        return new MediaInput("http://127.0.0.1:" + server.getAddress().getPort() + path, "image/png");
    }

    /**
     * 起替身：HEAD 先把时钟拨快 {@code headAdvanceNanos} 再回 {@code image/png}；GET 计数后交给 {@code get}。响应都带
     * {@code Connection: close}，处理完关掉这次交换。
     */
    private void startServer(long headAdvanceNanos, GetHandler get) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(serverThreads);
        server.createContext("/", exchange -> {
            try {
                exchange.getResponseHeaders().add("Content-Type", "image/png");
                exchange.getResponseHeaders().add("Connection", "close");
                if ("HEAD".equalsIgnoreCase(exchange.getRequestMethod())) {
                    clock.addAndGet(headAdvanceNanos);
                    exchange.sendResponseHeaders(200, -1);
                    return;
                }
                gets.incrementAndGet();
                get.respond(exchange);
            } finally {
                exchange.close();
            }
        });
        server.start();
    }

    /** 回整个附件：{@value #BYTES} 个字节。 */
    private static void image(HttpExchange exchange) throws IOException {
        exchange.sendResponseHeaders(200, BYTES);
        exchange.getResponseBody().write(new byte[BYTES]);
    }

    /** 替身里卡住，直到用例结束。 */
    private void awaitRelease() {
        try {
            released.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 只关心附件限制与合计时限的配置，其余取缺省。
     *
     * @param validationTimeout 一次请求的附件校验合计时限
     * @return 配置
     */
    private static AiProperties properties(Duration validationTimeout) {
        return new AiProperties(
                new AiProperties.DialogueProperties("patient-analysis", "测试提示词", 2, 20971520, List.of("http", "https"),
                        List.of("image/*", "text/plain", "application/json"), validationTimeout,
                        new AiProperties.MemoryProperties(20, 7)));
    }

    /** 替身怎么回 GET。 */
    @FunctionalInterface
    private interface GetHandler {

        void respond(HttpExchange exchange) throws IOException;
    }
}
