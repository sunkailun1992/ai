package com.ai.support;

import com.kellen.http.internal.FleetInternalHttp;
import com.kellen.http.internal.FleetInternalHttpProperties;
import com.kellen.resilience.FleetResilience;
import com.kellen.traffic.CanaryPolicy;
import com.kellen.traffic.CanaryTestPolicies;
import org.springframework.cloud.client.DefaultServiceInstance;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.client.loadbalancer.DefaultResponse;
import org.springframework.cloud.client.loadbalancer.EmptyResponse;
import org.springframework.cloud.client.loadbalancer.LoadBalancerProperties;
import org.springframework.cloud.client.loadbalancer.Response;
import org.springframework.cloud.client.loadbalancer.reactive.ReactiveLoadBalancer;
import org.springframework.cloud.loadbalancer.blocking.client.BlockingLoadBalancerClient;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * 测试用的服务发现与 LoadBalancer：按服务名登记一个实例，给出真实的 {@link FleetInternalHttp}（明文，HTTP 模式 off 的形态；TLS 由 utils 的
 * 测试覆盖）。灰度实例按 {@code <服务>-canary-<标签>} 登记，没登记的服务名选不到实例。
 */
public final class AgentInstances implements ReactiveLoadBalancer.Factory<ServiceInstance> {

    private final Map<String, Supplier<String>> instances = new ConcurrentHashMap<>();

    private AgentInstances() {
    }

    /**
     * @param serviceId 服务名
     * @param baseUrl   实例根地址
     * @return 只登记了这一个实例的替身
     */
    public static AgentInstances of(String serviceId, String baseUrl) {
        return new AgentInstances().with(serviceId, baseUrl);
    }

    /**
     * @param serviceId 服务名
     * @param baseUrl   每次选实例时取的地址（只取协议、主机与端口）
     * @return 只登记了这一个实例的替身
     */
    public static AgentInstances of(String serviceId, Supplier<String> baseUrl) {
        return new AgentInstances().with(serviceId, baseUrl);
    }

    /**
     * @param serviceId 服务名
     * @param baseUrl   实例根地址
     * @return 本替身
     */
    public AgentInstances with(String serviceId, String baseUrl) {
        return with(serviceId, () -> baseUrl);
    }

    /**
     * @param serviceId 服务名
     * @param baseUrl   每次选实例时取的根地址（可以是带路径的完整地址，只取协议、主机与端口）
     * @return 本替身
     */
    public AgentInstances with(String serviceId, Supplier<String> baseUrl) {
        instances.put(serviceId, baseUrl);
        return this;
    }

    /**
     * 没有服务有灰度实例，不熔断，各段超时取 utils 的缺省值（连接 2 秒、等响应头 8 秒、正文间隔 45 秒）。
     *
     * @return 用本替身选实例的内部 HTTP 客户端
     */
    public FleetInternalHttp internalHttp() {
        return internalHttp(CanaryTestPolicies.stable("ai"));
    }

    /**
     * 同 {@link #internalHttp()}，另给灰度规则。
     *
     * @param canary 灰度规则
     * @return 用本替身选实例的内部 HTTP 客户端
     */
    public FleetInternalHttp internalHttp(CanaryPolicy canary) {
        return internalHttp(canary, FleetResilience.disabled(), timeouts(Duration.ofSeconds(8), Duration.ofSeconds(45)));
    }

    /**
     * 没有服务有灰度实例，另给熔断与各段超时。
     *
     * @param resilience 熔断与并发上限
     * @param properties 各段超时与连接池
     * @return 用本替身选实例的内部 HTTP 客户端
     */
    public FleetInternalHttp internalHttp(FleetResilience resilience, FleetInternalHttpProperties properties) {
        return internalHttp(CanaryTestPolicies.stable("ai"), resilience, properties);
    }

    private FleetInternalHttp internalHttp(CanaryPolicy canary, FleetResilience resilience, FleetInternalHttpProperties properties) {
        return new FleetInternalHttp(canary, this, new BlockingLoadBalancerClient(this), null, null, resilience, properties);
    }

    /**
     * 只改流式客户端的两段超时，其余取 utils 的缺省值（连接 2 秒、{@code RestClient} 读 5 秒、每个实例 50 条连接、排队 1 秒）。
     *
     * @param responseHeaderTimeout 等响应头
     * @param bodyGapTimeout        正文两段数据之间
     * @return 超时与连接池配置
     */
    public static FleetInternalHttpProperties timeouts(Duration responseHeaderTimeout, Duration bodyGapTimeout) {
        return new FleetInternalHttpProperties(Duration.ofSeconds(2), Duration.ofSeconds(5), responseHeaderTimeout, bodyGapTimeout,
                50, Duration.ofSeconds(1));
    }

    @Override
    public ReactiveLoadBalancer<ServiceInstance> getInstance(String serviceId) {
        // 与 Nacos 的响应式服务发现一致：实例在 boundedElastic 线程上取（NacosReactiveDiscoveryClient#getInstances 的 subscribeOn），
        // 负载均衡过滤器之后的过滤器都在那条线程上执行，线程变量（当前用户、servlet 请求）在那里取不到。
        return request -> Mono.<Response<ServiceInstance>>fromSupplier(() -> {
            Supplier<String> address = instances.get(serviceId);
            URI uri = address == null ? null : URI.create(address.get());
            return uri == null ? new EmptyResponse() : new DefaultResponse(new DefaultServiceInstance(
                    serviceId + "-1", serviceId, uri.getHost(), uri.getPort(), "https".equals(uri.getScheme())));
        }).subscribeOn(Schedulers.boundedElastic());
    }

    @Override
    public LoadBalancerProperties getProperties(String serviceId) {
        return new LoadBalancerProperties();
    }

    @Override
    public <X> Map<String, X> getInstances(String name, Class<X> type) {
        return Map.of();
    }

    @Override
    public <X> X getInstance(String name, Class<?> clazz, Class<?>... generics) {
        return null;
    }
}
