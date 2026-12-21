package com.ai.file;

import com.kellen.config.AiProperties;

import com.kellen.file.MediaInput;
import com.kellen.file.MediaInputValidator;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * MediaInputValidator 单元测试。
 *
 * <p>覆盖安全规范要求的多模态入参场景：数量超限、非法协议、非法 MIME、
 * 远程 Content-Type 校验，以及合法 URL 的正常转换。</p>
 *
 * <p>一次请求的附件校验合计有时限（{@code ai.dialogue.media-validation-timeout}，服务间熔断设计稿“流式对话”）：用例把时限调成几百毫秒到 2 秒，
 * 附件由本机服务一个字节一个字节地慢慢吐（每 20 毫秒一个字节），或吐一个字节后卡住，时间只作上限断言。</p>
 *
 * <p>每个用例先 HEAD 再 GET 同一个本机服务，桩的响应都带 {@code Connection: close}，不依赖连接复用；校验器带自己的 HttpClient，用完关闭。</p>
 */
class MediaInputValidatorTests {

    private final MediaInputValidator validator = new MediaInputValidator(testProperties(2)); // 上限设小，便于触发数量限制。

    @AfterEach
    void closeValidator() {
        validator.close();
    }

    /**
     * 验证空媒体列表按纯文本对话处理。
     */
    @Test
    void acceptsEmptyMediaAsTextOnlyChat() {
        assertEquals(0, validator.validateUrlMedia(List.of()).size()); // 空列表表示本轮没有媒体。
    }

    /**
     * 验证媒体数量超过配置上限被拒绝。
     */
    @Test
    void rejectsMediaOverLimit() {
        List<MediaInput> media = List.of( // 构造 3 条媒体，超过上限 2。
                new MediaInput("https://example.com/1.png", "image/png"),
                new MediaInput("https://example.com/2.png", "image/png"),
                new MediaInput("https://example.com/3.png", "image/png"));
        assertThrows(IllegalArgumentException.class, () -> validator.validateUrlMedia(media)); // 超限必须抛出入参错误。
    }

    /**
     * 验证白名单外协议（file 等本地协议）被拒绝，防止 SSRF 和本地文件读取。
     */
    @Test
    void rejectsDisallowedScheme() {
        List<MediaInput> media = List.of(new MediaInput("file:///etc/passwd", "image/png")); // file 协议不在白名单。
        assertThrows(IllegalArgumentException.class, () -> validator.validateUrlMedia(media)); // 必须抛出入参错误。
    }

    /**
     * 验证 URL 媒体 MIME 不在白名单时被拒绝。
     */
    @Test
    void rejectsUnsupportedUrlMimeType() {
        List<MediaInput> media = List.of(new MediaInput("https://example.com/a.exe", "application/x-msdownload")); // 可执行文件 MIME 不在白名单。
        assertThrows(IllegalArgumentException.class, () -> validator.validateUrlMedia(media)); // 必须抛出入参错误。
    }

    /**
     * 验证合法远程媒体通过校验并正确转换 MIME 类型。
     */
    @Test
    void acceptsValidRemoteMedia() throws IOException {
        HttpServer server = contentTypeServer("image/png", "fake-png-bytes"); // 本地服务避免单测依赖公网。
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/a.png"; // 合法输入。
            List<MediaInputValidator.ValidatedMedia> validated = validator.validateUrlMedia(List.of(new MediaInput(url, "image/png"))); // 校验 URL 媒体。

            assertEquals(1, validated.size()); // 一条媒体通过校验。
            assertEquals("image/png", validated.get(0).mimeType().toString()); // MIME 类型解析正确。
            assertNotNull(validated.get(0).resource()); // 图片由后端读取为字节资源，模型不再自行访问 URL。
            assertEquals("a.png", validated.get(0).resource().getFilename()); // 保留文件名，帮助模型 SDK 判断资源类型。
            assertEquals(14, validated.get(0).sizeBytes()); // 审计摘要可记录真实读取大小。
        } finally {
            server.stop(0); // 释放本地端口。
        }
    }

    /**
     * 验证后端 token URL 这类 302 跳转地址会被跟随并读取真实图片内容。
     */
    @Test
    void acceptsRedirectedRemoteMedia() throws IOException {
        HttpServer server = redirectingContentServer("image/png", "redirect-png-bytes"); // 模拟 /view?token=... 跳转到真实文件。
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/redirect"; // 先返回 302 的媒体地址。
            List<MediaInputValidator.ValidatedMedia> validated = validator.validateUrlMedia(List.of(new MediaInput(url, "image/png"))); // 校验跳转媒体。

            assertEquals(1, validated.size()); // 一条媒体通过校验。
            assertNotNull(validated.get(0).resource()); // 跳转后读取为字节资源。
            assertEquals("attachment.png", validated.get(0).resource().getFilename()); // 起始 URL 无扩展名时用 MIME 生成文件名。
            assertEquals(18, validated.get(0).sizeBytes()); // 读取到最终文件内容，而不是 302 空响应。
        } finally {
            server.stop(0); // 释放本地端口。
        }
    }

    /**
     * 验证远程 URL 返回 HTML 但调用方声明为图片时被拒绝。
     */
    @Test
    void rejectsRemoteContentTypeMismatch() throws IOException {
        HttpServer server = contentTypeServer("text/html; charset=utf-8", "share page"); // 模拟 CleanShot 分享页这类 HTML 页面。
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/share"; // 实际不是图片直链。
            assertThrows(IllegalArgumentException.class, () -> validator.validateUrlMedia(List.of(new MediaInput(url, "image/png")))); // MIME 不一致必须拒绝。
        } finally {
            server.stop(0); // 释放本地端口。
        }
    }

    /**
     * 验证 JSON 远程附件会作为文本上下文处理，便于结构化材料参与分析。
     */
    @Test
    void acceptsJsonUrlAsTextAttachment() throws IOException {
        HttpServer server = contentTypeServer("application/json", "{\"form\":\"demo\"}"); // 模拟文件服务上的 JSON 材料。
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/form.json"; // 合法 JSON URL。
            List<MediaInputValidator.ValidatedMedia> validated = validator.validateUrlMedia(List.of(new MediaInput(url, "application/json"))); // 校验远程 JSON。

            assertEquals("application/json", validated.get(0).mimeType().toString()); // MIME 类型解析正确。
            assertEquals("{\"form\":\"demo\"}", validated.get(0).textContent()); // JSON 内容进入文本上下文。
            assertNull(validated.get(0).resource()); // 文本附件不再按 media 传给模型。
        } finally {
            server.stop(0); // 释放本地端口。
        }
    }

    /**
     * 两个附件合用一个截止时间：时限 500 毫秒，两个附件各要 400 毫秒才吐完，第二个吐到一半就到点，整次校验在 1 秒内失败。
     */
    @Test
    void allAttachmentsShareOneDeadline() throws IOException {
        try (MediaInputValidator deadline = new MediaInputValidator(testProperties(2, Duration.ofMillis(500)));
             DripServer server = DripServer.start(Duration.ZERO)) {
            List<MediaInput> media = List.of(new MediaInput(server.url("/a.png"), "image/png"),
                    new MediaInput(server.url("/b.png"), "image/png"));

            long started = System.nanoTime();
            assertThatThrownBy(() -> deadline.validateUrlMedia(media)).isInstanceOf(IllegalArgumentException.class);
            assertThat(millisSince(started)).isLessThan(1000);
        }
    }

    /**
     * 截止时间按一次请求算，不跨请求：同一个校验器连着校验三次，每次一个要 400 毫秒的附件，时限 1 秒，三次都通过
     * （三次合计超过 1 秒，截止时间若跨请求，第三次就会失败）。
     */
    @Test
    void eachRequestHasItsOwnDeadline() throws IOException {
        try (MediaInputValidator deadline = new MediaInputValidator(testProperties(2, Duration.ofSeconds(1)));
             DripServer server = DripServer.start(Duration.ZERO)) {
            for (String path : List.of("/a.png", "/b.png", "/c.png")) {
                List<MediaInputValidator.ValidatedMedia> validated =
                        deadline.validateUrlMedia(List.of(new MediaInput(server.url(path), "image/png")));
                assertThat(validated).singleElement().satisfies(item -> assertThat(item.sizeBytes()).isEqualTo(DripServer.BYTES));
            }
        }
    }

    /**
     * 不回响应头的附件：每次连接与读的超时取原来的值与剩余时间中较小的，时限 300 毫秒就在 1 秒内失败，不等原来 15 秒的读超时。
     */
    @Test
    void aStuckAttachmentStopsAtTheDeadline() throws IOException {
        try (MediaInputValidator deadline = new MediaInputValidator(testProperties(2, Duration.ofMillis(300)));
             DripServer server = DripServer.start(Duration.ofSeconds(30))) {
            long started = System.nanoTime();
            assertThatThrownBy(() -> deadline.validateUrlMedia(List.of(new MediaInput(server.url("/a.png"), "image/png"))))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(millisSince(started)).isLessThan(1000);
        }
    }

    /**
     * 正文吐到一半卡住：时限 2 秒，响应头立刻回来，1.2 秒时吐一个字节后不再吐。正在等的那一块也只等到截止时间（约 2 秒）就失败；
     * 一条连接的读超时若在连上时就定死（HttpURLConnection 连上后改读超时不生效），要等到 1.2 秒再加连上时剩下的约 2 秒，约 3.2 秒。
     */
    @Test
    void aReadInProgressStopsAtTheDeadline() throws IOException {
        try (MediaInputValidator deadline = new MediaInputValidator(testProperties(2, Duration.ofSeconds(2)));
             DripServer server = DripServer.stallingAfterOneByte(Duration.ofMillis(1200))) {
            long started = System.nanoTime();
            assertThatThrownBy(() -> deadline.validateUrlMedia(List.of(new MediaInput(server.url("/a.png"), "image/png"))))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(millisSince(started)).isLessThan(2600);
        }
    }

    /**
     * 时限必须是正数：配成 0 时启动就失败，并点出配置键。
     */
    @Test
    void theDeadlineMustBePositive() {
        assertThatThrownBy(() -> new MediaInputValidator(testProperties(2, Duration.ZERO)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ai.dialogue.media-validation-timeout");
    }

    /**
     * 构造只关心多模态限制的测试配置。
     *
     * @param maxMediaCount 媒体数量上限。
     * @return 其余字段取默认值的配置对象。
     */
    private static AiProperties testProperties(int maxMediaCount) {
        return testProperties(maxMediaCount, Duration.ofSeconds(45));
    }

    /**
     * 构造只关心多模态限制与附件校验合计时限的测试配置。
     *
     * @param maxMediaCount          媒体数量上限。
     * @param mediaValidationTimeout 一次请求的附件校验合计时限。
     * @return 其余字段取默认值的配置对象。
     */
    private static AiProperties testProperties(int maxMediaCount, Duration mediaValidationTimeout) {
        return new AiProperties(
                new AiProperties.DialogueProperties("patient-analysis", "测试提示词", maxMediaCount, 20971520, List.of("http", "https"),
                        List.of("image/*", "text/plain", "application/json"), mediaValidationTimeout,
                        new AiProperties.MemoryProperties(20, 7)));
    }

    private static long millisSince(long started) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    }

    /**
     * 启动返回指定 Content-Type 和正文的本地 HTTP 服务。
     *
     * @param contentType 响应 Content-Type。
     * @param body        响应正文。
     * @return 已启动的 HTTP 服务。
     */
    private static HttpServer contentTypeServer(String contentType, String body) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", contentType);
            exchange.getResponseHeaders().add("Connection", "close");
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            if ("HEAD".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(200, -1);
                exchange.close();
                return;
            }
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        return server;
    }

    /**
     * 启动先 302 跳转再返回指定 Content-Type 和正文的本地 HTTP 服务。
     *
     * @param contentType 最终文件响应 Content-Type。
     * @param body        最终文件响应正文。
     * @return 已启动的 HTTP 服务。
     */
    private static HttpServer redirectingContentServer(String contentType, String body) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/redirect", exchange -> {
            exchange.getResponseHeaders().add("Location", "/a.png");
            exchange.getResponseHeaders().add("Connection", "close");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/a.png", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", contentType);
            exchange.getResponseHeaders().add("Connection", "close");
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            if ("HEAD".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(200, -1);
                exchange.close();
                return;
            }
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        return server;
    }

    /**
     * 慢慢吐正文的本机服务：HEAD 立刻回 {@code image/png}；GET 先等 {@code headerDelay}（期间不回响应头），再每隔 {@code byteGap}
     * 吐一个字节，共声明 {@value #BYTES} 个。{@link #start} 每 20 毫秒一个、约 400 毫秒吐完；{@link #stallingAfterOneByte} 吐一个就卡住，
     * 直到关闭。每个响应都带 {@code Connection: close}，不复用连接。关闭时放开卡住的请求、停掉服务。
     */
    private static final class DripServer implements AutoCloseable {

        static final int BYTES = 20;

        private static final Duration DRIP_GAP = Duration.ofMillis(20);

        private final HttpServer server;

        private final ExecutorService threads = Executors.newCachedThreadPool();

        private final CountDownLatch closed = new CountDownLatch(1);

        private DripServer(Duration headerDelay, Duration byteGap, int bytesBeforeStall) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(threads);
            server.createContext("/", exchange -> {
                exchange.getResponseHeaders().add("Content-Type", "image/png");
                exchange.getResponseHeaders().add("Connection", "close");
                if ("HEAD".equalsIgnoreCase(exchange.getRequestMethod())) {
                    exchange.sendResponseHeaders(200, -1);
                    exchange.close();
                    return;
                }
                try {
                    if (closed.await(headerDelay.toMillis(), TimeUnit.MILLISECONDS)) {
                        return;
                    }
                    exchange.sendResponseHeaders(200, BYTES);
                    OutputStream body = exchange.getResponseBody();
                    for (int i = 0; i < bytesBeforeStall && !closed.await(byteGap.toMillis(), TimeUnit.MILLISECONDS); i++) {
                        body.write('x');
                        body.flush();
                    }
                    if (bytesBeforeStall < BYTES) {
                        closed.await(30, TimeUnit.SECONDS);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    exchange.close();
                }
            });
            server.start();
        }

        static DripServer start(Duration headerDelay) throws IOException {
            return new DripServer(headerDelay, DRIP_GAP, BYTES);
        }

        static DripServer stallingAfterOneByte(Duration firstByteDelay) throws IOException {
            return new DripServer(Duration.ZERO, firstByteDelay, 1);
        }

        String url(String path) {
            return "http://127.0.0.1:" + server.getAddress().getPort() + path;
        }

        @Override
        public void close() {
            closed.countDown();
            server.stop(0);
            threads.shutdownNow();
        }
    }
}
