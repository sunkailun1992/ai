package com.kellen.file;

import com.kellen.config.AiProperties;

import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;
import org.springframework.util.MimeType;
import org.springframework.util.StringUtils;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

/**
 * 多模态媒体输入校验器。
 *
 * <p>AI 对话接口只接收远程附件引用，不接收 multipart 文件流。所有安全校验集中在本类完成：
 * 媒体数量上限、URL 协议白名单、远程 Content-Type 校验和 MIME 白名单。
 * 校验逻辑从 AiDialogueService 拆出后，对话编排与安全边界各自单一职责。</p>
 *
 * <p>一次请求校验全部附件合计有时限（{@code ai.dialogue.media-validation-timeout}，缺省 45 秒；服务间熔断设计稿“流式对话”）：
 * 每次 {@link #validateUrlMedia} 定一个截止时间，之后每次连接、每次读的超时取原来的值（连接 5 秒；探测类型与读文本 5 秒，读二进制 15 秒）
 * 与剩余时间中较小的；正文分块读，到点按读超时失败（与原来读超时一样报“读不到附件”）。取附件用 JDK 的 {@link HttpClient}：
 * 等响应头有请求时限，正文每一块都由本类按上面的较小值等，等不到就取消，JDK 随之关掉连接，所以正在等的那一块也不会越过截止时间。
 * 原来用的 HttpURLConnection 连上之后再改读超时不生效，从别的线程断开也要等读超时到点才返回，做不到这一点。</p>
 */
@Component // 注册为 Spring 组件，供对话服务构造器注入。
public class MediaInputValidator implements AutoCloseable {

    private static final int MAX_TEXT_ATTACHMENT_CHARS = 12000; // 文本类附件拼入本轮消息的最大字符数，避免撑爆上下文。
    private static final int MAX_REDIRECTS = 5; // 远程媒体 URL 最多跟随跳转次数，防止跳转环。
    private static final int CONNECT_TIMEOUT_MILLIS = 5000; // 每次连接的超时上限。
    private static final int INSPECT_READ_TIMEOUT_MILLIS = 5000; // 探测类型（HEAD）与读文本附件的读超时上限。
    private static final int BINARY_READ_TIMEOUT_MILLIS = 15000; // 读二进制附件的读超时上限。
    private static final int INITIAL_BUFFER_BYTES = 8192; // 读正文的缓冲区初始大小；每块多大由 JDK 定，等每一块之前都与截止时间比一次。
    private static final String VALIDATION_TIMEOUT_KEY = "ai.dialogue.media-validation-timeout"; // 合计时限的配置键，配错时点名。

    private final int maxMediaCount; // 单次请求允许的最大媒体数量，控制模型成本和请求体复杂度。
    private final long maxMediaBytes; // 单个二进制媒体读取上限，避免私有 URL 读取撑爆内存。
    private final Set<String> allowedSchemes; // URL 协议白名单，拒绝 file、classpath 等本地协议。
    private final Set<String> allowedMimeTypes; // 媒体 MIME 白名单，支持 image/* 这类通配前缀。
    private final long validationTimeoutNanos; // 一次请求校验全部附件的合计时限。
    private final HttpClient httpClient; // 取附件的客户端：只用 HTTP/1.1，不自动跟随跳转，建连最多 5 秒；Spring 关闭上下文时随本组件关闭。
    private volatile LongSupplier nanoTime = System::nanoTime; // 量截止时间的单调时钟（纳秒），测试可换（useClock）。

    /**
     * 从类型安全配置读取多模态安全限制。
     *
     * @param properties ai.* 配置绑定对象，使用其中 dialogue 段的媒体限制。
     * @throws IllegalStateException 附件校验合计时限不是正数
     */
    public MediaInputValidator(AiProperties properties) {
        Duration validationTimeout = properties.dialogue().mediaValidationTimeout();
        if (validationTimeout == null || validationTimeout.isNegative() || validationTimeout.isZero()) {
            throw new IllegalStateException(VALIDATION_TIMEOUT_KEY + " 必须是正数");
        }
        this.validationTimeoutNanos = validationTimeout.toNanos();
        this.maxMediaCount = Math.max(properties.dialogue().maxMediaCount(), 1); // 上限至少为 1，避免配置错误导致多模态完全不可用。
        this.maxMediaBytes = Math.max(properties.dialogue().maxMediaBytes(), 1024 * 1024); // 至少允许 1MB，避免错误配置导致图片全被拒绝。
        this.allowedSchemes = properties.dialogue().allowedMediaSchemes().stream() // 读取协议白名单配置。
                .filter(StringUtils::hasText) // 忽略空配置项。
                .map(scheme -> scheme.toLowerCase(Locale.ROOT)) // 协议名统一小写，避免大小写绕过。
                .collect(Collectors.toUnmodifiableSet()); // 生成不可变 Set，运行期不可被修改。
        this.allowedMimeTypes = properties.dialogue().allowedMediaMimeTypes().stream() // 读取 MIME 白名单配置。
                .filter(StringUtils::hasText) // 忽略空配置项。
                .map(value -> value.toLowerCase(Locale.ROOT)) // MIME 统一小写，避免大小写绕过。
                .collect(Collectors.toUnmodifiableSet()); // 生成不可变 Set，运行期不可被修改。
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1) // 与原来一样只用 HTTP/1.1，明文连接上不试 h2c 升级。
                .followRedirects(HttpClient.Redirect.NEVER) // 跳转由本类逐跳处理，每一跳都过协议白名单。
                .connectTimeout(Duration.ofMillis(CONNECT_TIMEOUT_MILLIS)) // 每次建连最多 5 秒，另受截止时间约束。
                .build();
    }

    /**
     * 关闭取附件的客户端，还在取的附件立即放弃。Spring 关闭上下文时调用（本类实现 {@link AutoCloseable}）。
     */
    @Override
    public void close() {
        httpClient.shutdownNow();
    }

    /**
     * 测试用：换掉量截止时间的单调时钟。之后开始的校验按它算截止时间与剩余时间；JDK 等响应头、本类等一块正文仍按真实时间等算出的时长。
     *
     * @param clock 纳秒时钟，读数只增不减。
     */
    void useClock(LongSupplier clock) {
        this.nanoTime = Objects.requireNonNull(clock, "clock");
    }

    /**
     * 校验远程媒体 URL 列表并转换为可直接交给 Spring AI 的资源对象。
     *
     * <p>媒体 URL 列表是可选的；一旦提交，数量、协议和 MIME 都必须满足白名单。全部附件合用一个截止时间（见类注释）。</p>
     *
     * @param media 调用方提交的媒体输入列表。
     * @return 校验通过的媒体资源列表，顺序与入参一致。
     * @throws IllegalArgumentException 任一附件不合规、读不到或合计超时
     */
    public List<ValidatedMedia> validateUrlMedia(List<MediaInput> media) {
        if (media == null || media.isEmpty()) { // 纯文本对话允许不携带媒体。
            return List.of();
        }
        validateMediaCount(media.size()); // 数量超限直接拒绝，不做截断，避免静默丢弃调用方数据。
        Deadline deadline = new Deadline(validationTimeoutNanos, nanoTime); // 一次请求一个截止时间，全部附件合用。
        return media.stream().map(input -> validateUrlItem(input, deadline)).toList(); // 逐项校验 URL 协议和 MIME 类型。
    }

    /**
     * 生成媒体列表的可读摘要，用于审计落库。
     *
     * @param media 已通过安全校验的媒体输入列表。
     * @return 每行一条媒体摘要；无媒体时返回 null，避免审计表写入空串噪音。
     */
    public String summarize(List<ValidatedMedia> media) {
        if (media == null || media.isEmpty()) { // 无媒体输入。
            return null;
        }
        return media.stream() // 遍历已校验媒体输入。
                .map(input -> input.mimeType() + "|" + input.sourceSummary()) // 每项记录 MIME 和安全摘要，便于排查问题。
                .collect(Collectors.joining("\n")); // 多项使用换行分隔。
    }

    /**
     * 校验单个媒体输入并构造资源对象。
     *
     * @param input    单个媒体输入。
     * @param deadline 本次请求的截止时间。
     * @return 校验通过的媒体资源。
     */
    private ValidatedMedia validateUrlItem(MediaInput input, Deadline deadline) {
        URI uri = URI.create(requiredText(input.url(), "media.url")); // 解析媒体 URL，并要求不能为空。
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT); // 提取并归一化 URL 协议。
        if (!allowedSchemes.contains(scheme)) { // 协议白名单校验，拒绝 file、classpath、ftp、jar 等非预期协议。
            throw new IllegalArgumentException("unsupported media url scheme: " + scheme);
        }
        try {
            MimeType mimeType = validateMimeType(input.mimeType(), "media.mimeType"); // 解析并检查 MIME 白名单。
            validateRemoteContentType(uri, mimeType, deadline); // 远程 URL 必须返回和声明一致的 Content-Type，避免把 HTML 分享页当图片交给模型。
            String textContent = remoteTextContent(uri, mimeType, deadline); // JSON / 文本类 URL 直接读入本轮文本上下文。
            Resource resource = textContent == null ? remoteBinaryResource(uri, mimeType, deadline) : null; // 非文本媒体由后端读成字节，避免模型无法访问私有或本地 URL。
            long sizeBytes = resource instanceof SizedByteArrayResource sizedResource ? sizedResource.sizeBytes() : 0; // 审计记录保留读取字节数。
            return new ValidatedMedia(mimeType, resource, "url:" + uri, sizeBytes, textContent); // URL 媒体只保存来源摘要，不落原文。
        } catch (IOException exception) {
            throw new IllegalArgumentException("failed to read media url content");
        }
    }

    /**
     * 校验媒体数量上限。
     *
     * @param count 本轮媒体数量。
     */
    private void validateMediaCount(int count) {
        if (count > maxMediaCount) { // 数量超限直接拒绝，不做截断，避免静默丢弃调用方数据。
            throw new IllegalArgumentException("media count exceeds limit: " + maxMediaCount);
        }
    }

    /**
     * 解析 MIME 并检查白名单，支持 image/* 这类通配规则。
     *
     * @param value     调用方提交的 MIME 字符串。
     * @param fieldName 字段名，用于错误提示。
     * @return 解析后的 MIME 类型。
     */
    private MimeType validateMimeType(String value, String fieldName) {
        MimeType mimeType = MimeType.valueOf(requiredText(value, fieldName)); // MIME 不能为空且必须符合标准格式。
        String normalized = mimeType.toString().toLowerCase(Locale.ROOT); // 统一小写用于白名单匹配。
        boolean allowed = allowedMimeTypes.contains("*/*") || allowedMimeTypes.contains(normalized)
                || allowedMimeTypes.stream()
                .filter(rule -> rule.endsWith("/*"))
                .anyMatch(rule -> normalized.startsWith(rule.substring(0, rule.length() - 1)));
        if (!allowed) { // 不在白名单内的媒体类型不交给模型。
            throw new IllegalArgumentException("unsupported media mime type: " + mimeType);
        }
        return mimeType;
    }

    /**
     * 校验远程 URL 实际 Content-Type 和调用方声明一致。
     *
     * @param uri              远程 URL。
     * @param declaredMimeType 调用方声明 MIME。
     * @param deadline         本次请求的截止时间。
     */
    private void validateRemoteContentType(URI uri, MimeType declaredMimeType, Deadline deadline) {
        try {
            HttpResponse<BodyChunks> response = sendFollowingRedirects(uri, "HEAD", INSPECT_READ_TIMEOUT_MILLIS, deadline);
            response.body().cancel(); // HEAD 没有正文，只看状态与类型。
            int status = response.statusCode();
            String contentType = response.headers().firstValue("Content-Type").orElse(null);
            if (status >= 400) {
                throw new IllegalArgumentException("media url is not reachable: " + status);
            }
            if (!StringUtils.hasText(contentType)) {
                return;
            }
            MimeType actualMimeType = MimeType.valueOf(contentType);
            if (!isCompatibleMime(declaredMimeType, actualMimeType)) {
                throw new IllegalArgumentException("media url content type mismatch: declared "
                        + declaredMimeType + " but remote returned " + actualMimeType);
            }
        } catch (IllegalArgumentException exception) {
            throw exception;
        } catch (IOException exception) {
            throw new IllegalArgumentException("failed to inspect media url content type");
        }
    }

    /**
     * 判断声明 MIME 与远程实际 MIME 是否兼容。
     *
     * @param declared 调用方声明 MIME。
     * @param actual   远程实际 MIME。
     * @return 兼容返回 true。
     */
    private boolean isCompatibleMime(MimeType declared, MimeType actual) {
        if (!declared.getType().equalsIgnoreCase(actual.getType())) {
            return false;
        }
        return "*".equals(declared.getSubtype()) || declared.getSubtype().equalsIgnoreCase(actual.getSubtype());
    }

    /**
     * 文本类 URL 附件读取为 UTF-8 字符串，由对话服务拼入本轮消息。
     *
     * @param uri      远程 URL。
     * @param mimeType 已解析 MIME。
     * @param deadline 本次请求的截止时间。
     * @return 文本内容；非文本附件返回 null。
     */
    private String remoteTextContent(URI uri, MimeType mimeType, Deadline deadline) throws IOException {
        if (!isTextLike(mimeType)) {
            return null;
        }
        HttpResponse<BodyChunks> response = sendFollowingRedirects(uri, "GET", INSPECT_READ_TIMEOUT_MILLIS, deadline);
        try {
            int status = response.statusCode();
            if (status >= 400) {
                throw new IllegalArgumentException("media url is not reachable: " + status);
            }
            byte[] bytes = response.body().readAtMost((MAX_TEXT_ATTACHMENT_CHARS * 4) + 1, INSPECT_READ_TIMEOUT_MILLIS, deadline);
            String content = new String(bytes, StandardCharsets.UTF_8).trim();
            if (content.length() <= MAX_TEXT_ATTACHMENT_CHARS) {
                return content;
            }
            return content.substring(0, MAX_TEXT_ATTACHMENT_CHARS) + "\n...[附件内容已截断]";
        } finally {
            response.body().cancel(); // 没读完（出错、截断）就放弃并关掉连接；读完时不起作用。
        }
    }

    /**
     * 读取远程二进制附件为内存资源。
     *
     * <p>Spring AI 交给模型时使用字节内容，而不是让模型服务自行访问 URL。
     * 这样本地调试地址、后端 token URL、对象存储 302 短签名 URL 都可以用于多模态输入。</p>
     *
     * @param uri      已校验远程 URL。
     * @param mimeType 已校验 MIME 类型。
     * @param deadline 本次请求的截止时间。
     * @return 可交给模型的字节资源。
     */
    private Resource remoteBinaryResource(URI uri, MimeType mimeType, Deadline deadline) throws IOException {
        HttpResponse<BodyChunks> response = sendFollowingRedirects(uri, "GET", BINARY_READ_TIMEOUT_MILLIS, deadline);
        try {
            int status = response.statusCode();
            if (status >= 400) {
                throw new IllegalArgumentException("media url is not reachable: " + status);
            }
            long contentLength = response.headers().firstValueAsLong("Content-Length").orElse(-1);
            if (contentLength > maxMediaBytes) {
                throw new IllegalArgumentException("media file exceeds byte limit: " + maxMediaBytes);
            }
            byte[] bytes = response.body().readAtMost((int) Math.min(Integer.MAX_VALUE, maxMediaBytes + 1), BINARY_READ_TIMEOUT_MILLIS, deadline);
            if (bytes.length > maxMediaBytes) {
                throw new IllegalArgumentException("media file exceeds byte limit: " + maxMediaBytes);
            }
            if (bytes.length == 0) {
                throw new IllegalArgumentException("media url returned empty content");
            }
            return new SizedByteArrayResource(bytes, safeFilename(uri, mimeType));
        } finally {
            response.body().cancel(); // 没读完（出错、超过上限）就放弃并关掉连接；读完时不起作用。
        }
    }

    /**
     * 发请求并显式跟随 HTTP 跳转。
     *
     * <p>JDK 的自动跳转在跨协议、带签名 URL 或部分 HEAD 场景下不稳定；这里显式处理
     * 301/302/303/307/308，确保后端 token URL 跳转到 OSS 短时签名 URL 后仍能读到真实文件，每一跳都过协议白名单。</p>
     *
     * @param uri         起始 URL。
     * @param method      HTTP 方法。
     * @param readTimeout 读超时上限，单位毫秒；等响应头最多“建连 5 秒加它”，每一跳都再与剩余时间取较小的。
     * @param deadline    本次请求的截止时间。
     * @return 最终非跳转响应；正文还没读，调用方读完或不读都要 {@link BodyChunks#cancel()}。
     */
    private HttpResponse<BodyChunks> sendFollowingRedirects(URI uri, String method, int readTimeout, Deadline deadline)
            throws IOException {
        URI current = uri;
        for (int redirectCount = 0; redirectCount <= MAX_REDIRECTS; redirectCount++) {
            HttpRequest request = HttpRequest.newBuilder(current)
                    .method(method, HttpRequest.BodyPublishers.noBody())
                    .timeout(Duration.ofMillis(deadline.cap(CONNECT_TIMEOUT_MILLIS + readTimeout)))
                    .build();
            HttpResponse<BodyChunks> response = send(request);
            if (!isRedirect(response.statusCode())) {
                return response;
            }
            response.body().cancel(); // 跳转响应的正文不读。
            String location = response.headers().firstValue("Location").orElse(null);
            if (!StringUtils.hasText(location)) {
                throw new IllegalArgumentException("media url redirect missing location");
            }
            current = current.resolve(location.trim());
            String scheme = current.getScheme() == null ? "" : current.getScheme().toLowerCase(Locale.ROOT);
            if (!allowedSchemes.contains(scheme)) {
                throw new IllegalArgumentException("unsupported media redirect scheme: " + scheme);
            }
        }
        throw new IllegalArgumentException("media url redirect exceeds limit: " + MAX_REDIRECTS);
    }

    /**
     * 发一次请求，收到响应头就返回；超过请求时限由 JDK 取消请求并抛 {@link java.net.http.HttpTimeoutException}（读超时的一种）。
     *
     * @param request 请求。
     * @return 响应，正文还没读。
     * @throws IOException 连不上、等响应头超时，或等待时线程被中断。
     */
    private HttpResponse<BodyChunks> send(HttpRequest request) throws IOException {
        try {
            return httpClient.send(request, responseInfo -> new BodyChunks());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt(); // JDK 已取消请求；保留中断标记交给上层。
            throw new InterruptedIOException("media request interrupted");
        }
    }

    /**
     * 判断 HTTP 状态码是否为跳转。
     *
     * @param status HTTP 状态码。
     * @return true 表示需要读取 Location 并继续访问。
     */
    private boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    /**
     * 判断 MIME 是否适合直接作为文本上下文拼入模型输入。
     *
     * @param mimeType 已解析 MIME。
     * @return 文本类返回 true。
     */
    private boolean isTextLike(MimeType mimeType) {
        String normalized = mimeType.toString().toLowerCase(Locale.ROOT);
        return "text".equals(mimeType.getType()) || "application/json".equals(normalized);
    }

    /**
     * 为模型资源生成可读文件名，帮助部分 Provider 判断文件类型。
     *
     * @param uri      媒体 URL。
     * @param mimeType 媒体 MIME 类型。
     * @return 文件名。
     */
    private String safeFilename(URI uri, MimeType mimeType) {
        String path = uri.getPath();
        String filename = StringUtils.getFilename(path);
        if (StringUtils.hasText(filename) && filename.contains(".")) {
            return filename;
        }
        String subtype = mimeType.getSubtype().replace("+", "-").replaceAll("[^a-zA-Z0-9-]", "");
        return "attachment." + subtype;
    }

    /**
     * 字符串必填校验。
     *
     * @param value     待校验内容。
     * @param fieldName 字段名，用于拼装错误提示。
     * @return 去除首尾空白后的内容。
     */
    private String requiredText(String value, String fieldName) {
        if (!StringUtils.hasText(value)) { // 检查 null、空串和纯空白。
            throw new IllegalArgumentException(fieldName + " must not be blank");
        }
        return value.trim(); // 返回去除首尾空白后的内容。
    }

    /**
     * 一次请求校验附件的截止时间，用单调时钟计（缺省 {@link System#nanoTime()}），不受系统时间调整影响。到点时按读超时
     * （{@link SocketTimeoutException}）失败，由调用处与原来的读超时一样转成“读不到附件”。
     */
    private static final class Deadline {

        private final LongSupplier clock; // 单调时钟（纳秒）。
        private final long deadlineNanos; // 截止时刻（clock 的读数）。

        Deadline(long budgetNanos, LongSupplier clock) {
            this.clock = clock;
            this.deadlineNanos = clock.getAsLong() + budgetNanos;
        }

        /**
         * 超时取原来的值与剩余时间中较小的；剩余不足 1 毫秒按已到点处理。
         *
         * @param millis 原来的超时，单位毫秒。
         * @return 本次等响应头或等一块正文用的超时，至少 1 毫秒。
         * @throws SocketTimeoutException 已到截止时间。
         */
        int cap(int millis) throws SocketTimeoutException {
            long remaining = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - clock.getAsLong());
            if (remaining < 1) {
                throw expired();
            }
            return (int) Math.min(millis, remaining);
        }

        private static SocketTimeoutException expired() {
            return new SocketTimeoutException("media validation deadline exceeded");
        }
    }

    /**
     * 一个响应的正文，按块交给读的线程。一次只向 JDK 要一块，读的线程取走后再要下一块；每一块最多等“读超时与剩余时间中较小的”，
     * 等不到就按读超时失败。读的一方读完、出错或放弃时调 {@link #cancel()}，没读完的连接由 JDK 关掉，不会留着继续收数据。
     */
    private static final class BodyChunks implements HttpResponse.BodySubscriber<BodyChunks> {

        private static final Object COMPLETE = new Object(); // 正文已经收完。

        private final BlockingQueue<Object> signals = new LinkedBlockingQueue<>(); // 收到的块（List<ByteBuffer>）、出错（Throwable）或收完，按到达顺序。
        private final AtomicBoolean cancelled = new AtomicBoolean(); // 读的一方已经放弃或读完。
        private volatile Flow.Subscription subscription; // JDK 交来的订阅，用来要下一块和取消。

        @Override
        public CompletionStage<BodyChunks> getBody() {
            return CompletableFuture.completedFuture(this); // 收到响应头就交出，正文由读的线程按块取。
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            if (cancelled.get()) {
                subscription.cancel(); // 还没开始收就已经放弃（例如跳转响应）。
            } else {
                subscription.request(1);
            }
        }

        @Override
        public void onNext(List<ByteBuffer> item) {
            signals.add(item);
        }

        @Override
        public void onError(Throwable throwable) {
            signals.add(throwable);
        }

        @Override
        public void onComplete() {
            signals.add(COMPLETE);
        }

        /**
         * 读正文，最多读 {@code limit} 字节，够了就不再往下读。
         *
         * @param limit       最多读多少字节。
         * @param readTimeout 等一块的超时上限，单位毫秒；每次再与剩余时间取较小的。
         * @param deadline    本次请求的截止时间。
         * @return 读到的字节，不超过 {@code limit}。
         * @throws IOException 连接出错、等一块超时、已到截止时间，或等待时线程被中断。
         */
        byte[] readAtMost(int limit, int readTimeout, Deadline deadline) throws IOException {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(Math.min(limit, INITIAL_BUFFER_BYTES));
            while (bytes.size() < limit) {
                Object signal = next(readTimeout, deadline);
                if (signal == COMPLETE) {
                    break;
                }
                if (signal instanceof Throwable failure) {
                    throw failure instanceof IOException io ? io : new IOException("media read failed", failure);
                }
                for (Object part : (List<?>) signal) {
                    ByteBuffer buffer = (ByteBuffer) part;
                    byte[] copy = new byte[Math.min(buffer.remaining(), limit - bytes.size())];
                    buffer.get(copy);
                    bytes.write(copy, 0, copy.length);
                }
                if (bytes.size() < limit) {
                    subscription.request(1);
                }
            }
            return bytes.toByteArray();
        }

        /**
         * 放弃正文：取消订阅，没收完的连接由 JDK 关掉。读完后再调不起作用，可以重复调。
         */
        void cancel() {
            if (cancelled.compareAndSet(false, true)) {
                Flow.Subscription current = subscription;
                if (current != null) {
                    current.cancel();
                }
            }
        }

        private Object next(int readTimeout, Deadline deadline) throws IOException {
            try {
                Object signal = signals.poll(deadline.cap(readTimeout), TimeUnit.MILLISECONDS);
                if (signal == null) {
                    throw new SocketTimeoutException("media read timed out");
                }
                return signal;
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt(); // 保留中断标记交给上层；连接由调用处 cancel 关掉。
                throw new InterruptedIOException("media read interrupted");
            }
        }
    }

    /**
     * 校验通过的单个媒体资源。
     *
     * @param mimeType      媒体 MIME 类型。
     * @param resource      媒体资源，交给 Spring AI 组装多模态消息；文本类 URL 为空。
     * @param sourceSummary 审计摘要中的安全来源描述。
     * @param sizeBytes     保留字段；远程 URL 媒体为 0。
     * @param textContent   文本类 URL 内容，非文本媒体为空。
     */
    public record ValidatedMedia(MimeType mimeType, Resource resource, String sourceSummary, long sizeBytes, String textContent) {
    }

    /**
     * 带文件名和大小的字节资源。
     */
    private static class SizedByteArrayResource extends ByteArrayResource {

        private final String filename; // 传给模型 SDK 的资源文件名。
        private final long sizeBytes; // 资源字节大小。

        SizedByteArrayResource(byte[] byteArray, String filename) {
            super(byteArray);
            this.filename = filename;
            this.sizeBytes = byteArray.length;
        }

        @Override
        public String getFilename() {
            return filename;
        }

        long sizeBytes() {
            return sizeBytes;
        }
    }
}
