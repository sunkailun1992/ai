package com.kellen.exception;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kellen.utils.exception.CommittedResponseAutoConfiguration;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.task.TaskExecutionAutoConfiguration;
import org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.tomcat.autoconfigure.servlet.TomcatServletWebServerAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.error.ErrorMvcAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.resource.ResourceHttpRequestHandler;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 响应已经开始输出以后才出错：不能当成处理完了；对方自己断开的，不记告警。收尾由 utils 做，这里验证它与本服务自己的
 * {@link ApiExceptionHandler} 配合，经真实 Tomcat 与真的断开的连接。
 */
@SpringBootTest(classes = CommittedResponseHttpTest.Config.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"test.committed-response.fixture=true", "spring.config.name=isolated-committed-response",
                "spring.cloud.nacos.config.enabled=false", "spring.cloud.nacos.discovery.enabled=false",
                "spring.cloud.nacos.config.import-check.enabled=false"})
class CommittedResponseHttpTest {
    private static final String METRICS = "application/openmetrics-text";
    private static final String LATE_FAILURE = "synthetic late failure";
    private static final int LARGE = 32 * 1024 * 1024; // 比两头的缓冲区加起来大得多，对方不收就写不完
    /** 每个请求在服务端怎么结束的：空是处理完了，有值是没人收拾、交给容器的异常。 */
    private static final BlockingQueue<Optional<Exception>> OUTCOMES = new LinkedBlockingQueue<>();
    private static volatile CompletableFuture<Void> clientLeft;

    private final ListAppender<ILoggingEvent> log = new ListAppender<>();
    @LocalServerPort int port;

    @BeforeEach void watchTheLog() {
        OUTCOMES.clear();
        clientLeft = new CompletableFuture<>();
        log.start();
        rootLogger().addAppender(log);
    }

    @AfterEach void stopWatching() {
        rootLogger().detachAppender(log);
    }

    private static Logger rootLogger() {
        return (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    }

    /** 等服务端处理完，返回交给容器的异常。用时限内的等待，不靠睡眠。 */
    private static Optional<Exception> outcome() throws InterruptedException {
        var outcome = OUTCOMES.poll(20, TimeUnit.SECONDS);
        assertThat(outcome).as("20 秒内服务端没有处理完").isNotNull();
        return outcome;
    }

    private List<String> logged(Level level) {
        synchronized (log) { // 与 doAppend 用同一把锁
            return log.list.stream().filter(event -> event.getLevel() == level)
                    .map(event -> event.getLoggerName() + "：" + event.getFormattedMessage()).toList();
        }
    }

    private Socket request(String path) throws IOException {
        var socket = new Socket();
        socket.setReceiveBufferSize(4096); // 收得少，服务端那一大段写不完
        socket.setSoTimeout(20_000);
        socket.connect(new InetSocketAddress("127.0.0.1", port), 5_000);
        socket.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
        return socket;
    }

    /** 抓指标、回 JSON、静态文件、对话那样的流式输出，对方都可能中途断开。 */
    @ParameterizedTest @ValueSource(strings = {"/fixture/large/metrics", "/fixture/large/json", "/fixture/large/again",
            "/fixture/large/file", "/fixture/stream"})
    void aClientThatLeftLeavesNoWarning(String path) throws Exception {
        try (var socket = request(path)) {
            assertThat(new String(socket.getInputStream().readNBytes(12), StandardCharsets.US_ASCII)).isEqualTo("HTTP/1.1 200");
            socket.setSoLinger(true, 0); // 关闭时直接发 RST，服务端正在等的那次写会失败
        }
        clientLeft.complete(null);
        assertThat(outcome()).isEmpty();
        assertThat(logged(Level.WARN)).isEmpty();
        assertThat(logged(Level.ERROR)).isEmpty();
    }

    @ParameterizedTest @ValueSource(strings = {"/fixture/started/metrics", "/fixture/started/json", "/fixture/started/validation",
            "/fixture/started/upstream", "/fixture/started/serialization"})
    void aFailureAfterTheResponseStartedIsNotPassedOffAsComplete(String path) throws Exception {
        String received;
        try (var socket = request(path)) {
            received = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
        // 前一段已经发出去，没有结尾那个长度为 0 的分块，调用方知道没收全。Tomcat 断开之前会接上它的错误页，里面不带异常原文
        assertThat(received).startsWith("HTTP/1.1 200").containsPattern("\r\n\r\n[0-9a-f]+\r\n\\{")
                .doesNotEndWith("\r\n0\r\n\r\n").doesNotContain(LATE_FAILURE, "AI_REQUEST_FAILED");
        assertThat(outcome()).hasValueSatisfying(failure ->
                assertThat(failure).rootCause().hasMessageStartingWith(LATE_FAILURE));
        assertThat(logged(Level.ERROR)).as("同一个错误只记一条").singleElement().asString().contains("响应写到一半失败");
        assertThat(logged(Level.WARN)).noneMatch(line -> line.contains("ExceptionHandler") || line.contains(LATE_FAILURE));
    }

    /** 响应还没开始输出时照旧：上游的连接断了，报错与对方断开一样，这时调用方还在等，要回 500。 */
    @Test void aBrokenUpstreamConnectionIsStillAnswered() throws Exception {
        var response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + port + "/fixture/upstream")).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(500);
        assertThat(new ObjectMapper().readTree(response.body()).path("error").asText()).isEqualTo("AI_REQUEST_FAILED");
        assertThat(outcome()).isEmpty();
    }

    @RestController
    @ConditionalOnProperty(name = "test.committed-response.fixture", havingValue = "true")
    static class FailingController {
        /** 与抓指标的接口一样，把整段字节交给消息转换器写。 */
        @GetMapping("/fixture/large/metrics") ResponseEntity<byte[]> largeMetrics() {
            return ResponseEntity.ok().header("Content-Type", METRICS).body(new byte[LARGE]);
        }
        @GetMapping("/fixture/large/json") Map<String, String> largeJson() {
            return Map.of("text", "x".repeat(LARGE));
        }
        /** 第一次写失败没人理会，接着写：这时 Spring 只说响应不能再用了，里面没有 Tomcat 的异常。流式的看哪个线程先写，也会碰上。 */
        @GetMapping("/fixture/large/again") void again(HttpServletResponse response) throws IOException {
            try {
                response.getOutputStream().write(new byte[LARGE]);
            } catch (IOException ignored) {
                response.getOutputStream().write('x');
            }
        }
        /** 先发一段，接口线程就返回了；对方断开以后才在别的线程上接着发，没有尽头，写失败了才停。 */
        @GetMapping(path = "/fixture/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE) Flux<String> stream() {
            return Flux.just("first").concatWith(Mono.fromFuture(clientLeft)
                    .thenMany(Flux.generate(sink -> sink.next("x".repeat(1024 * 1024)))));
        }
        @GetMapping("/fixture/started/metrics") void metrics(HttpServletResponse response) throws IOException {
            start(response, METRICS);
            throw new IllegalStateException(LATE_FAILURE);
        }
        @GetMapping("/fixture/started/json") void json(HttpServletResponse response) throws IOException {
            start(response, MediaType.APPLICATION_JSON_VALUE);
            throw new IllegalStateException(LATE_FAILURE);
        }
        @GetMapping("/fixture/started/validation") void validation(HttpServletResponse response) throws IOException {
            start(response, MediaType.APPLICATION_JSON_VALUE);
            throw new IllegalArgumentException(LATE_FAILURE);
        }
        @GetMapping("/fixture/started/upstream") void startedUpstream(HttpServletResponse response) throws IOException {
            start(response, MediaType.APPLICATION_JSON_VALUE);
            throw new IOException(LATE_FAILURE + ": Connection reset by peer");
        }
        /** 前一项比缓冲区大，已经发出去；后一项取值时才失败。 */
        @GetMapping("/fixture/started/serialization") HalfWritten serialization() {
            return new HalfWritten();
        }
        @GetMapping("/fixture/upstream") String upstream() throws IOException {
            throw new IOException("Connection reset by peer");
        }

        private static void start(HttpServletResponse response, String type) throws IOException {
            response.setContentType(type);
            response.getOutputStream().write('{');
            response.flushBuffer();
        }
    }

    public static class HalfWritten {
        public String getFirst() {
            return "x".repeat(64 * 1024);
        }

        public String getSecond() {
            throw new IllegalStateException(LATE_FAILURE);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "test.committed-response.fixture", havingValue = "true")
    @ComponentScan(basePackageClasses = ApiExceptionHandler.class) // 与生产一样靠扫描装上
    @ImportAutoConfiguration({TomcatServletWebServerAutoConfiguration.class, DispatcherServletAutoConfiguration.class,
            WebMvcAutoConfiguration.class, ErrorMvcAutoConfiguration.class, HttpMessageConvertersAutoConfiguration.class,
            TaskExecutionAutoConfiguration.class, CommittedResponseAutoConfiguration.class})
    static class Config {
        /** 静态文件不经控制器方法，写失败时抛的是 Tomcat 自己的异常。 */
        @Bean("/fixture/large/file") ResourceHttpRequestHandler file() {
            var handler = new ResourceHttpRequestHandler() {
                @Override protected Resource getResource(HttpServletRequest request) {
                    return new ByteArrayResource(new byte[LARGE]);
                }
            };
            handler.setUseLastModified(false);
            return handler;
        }

        /** 看请求怎么结束，这时 Spring 该记的日志都已经记完；流式的等容器说处理完了。 */
        @Bean OncePerRequestFilter outcomes() {
            return new OncePerRequestFilter() {
                @Override
                protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                        throws ServletException, IOException {
                    Exception failure = null;
                    try {
                        chain.doFilter(request, response);
                    } catch (ServletException | IOException | RuntimeException exception) {
                        failure = exception;
                        throw exception;
                    } finally {
                        var outcome = Optional.ofNullable(failure);
                        if (isAsyncStarted(request)) {
                            request.getAsyncContext().addListener(new AsyncListener() {
                                @Override public void onComplete(AsyncEvent event) { OUTCOMES.add(outcome); }
                                @Override public void onTimeout(AsyncEvent event) { }
                                @Override public void onError(AsyncEvent event) { }
                                @Override public void onStartAsync(AsyncEvent event) { }
                            });
                        } else {
                            OUTCOMES.add(outcome);
                        }
                    }
                }
            };
        }
    }
}
