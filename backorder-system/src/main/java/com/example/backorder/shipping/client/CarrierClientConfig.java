package com.example.backorder.shipping.client;

import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.io.HttpClientConnectionManager;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.web.client.RestClient;

import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

/**
 * HTTP client and thread-pool configuration for carrier rate clients.
 *
 * One dedicated RestClient bean per carrier — each gets its own connection pool,
 * base URL, and timeout settings. This isolation prevents one carrier's connection
 * exhaustion from affecting others.
 *
 * Thread pool sizing for carrier fan-out:
 *   Peak: 10 req/s × 3 carriers = 30 concurrent HTTP calls
 *   At 300ms average latency: ~9-12 threads busy at steady state
 *   Core pool 20 handles 2× the steady-state peak without queuing;
 *   Max pool 50 absorbs bursts of 5× peak.
 */
@Configuration
public class CarrierClientConfig {

    // ── FedEx ─────────────────────────────────────────────────────────────────

    @Bean("fedexRestClient")
    public RestClient fedexRestClient(
            @Value("${shipping.fedex.base-url}") String baseUrl,
            @Value("${shipping.fedex.connect-timeout-ms:3000}") int connectTimeoutMs,
            @Value("${shipping.fedex.read-timeout-ms:5000}") int readTimeoutMs) {

        return RestClient.builder()
                .requestFactory(buildRequestFactory(connectTimeoutMs, readTimeoutMs))
                .baseUrl(baseUrl)
                .build();
    }

    // ── UPS ───────────────────────────────────────────────────────────────────

    @Bean("upsRestClient")
    public RestClient upsRestClient(
            @Value("${shipping.ups.base-url}") String baseUrl,
            @Value("${shipping.ups.connect-timeout-ms:3000}") int connectTimeoutMs,
            @Value("${shipping.ups.read-timeout-ms:5000}") int readTimeoutMs) {

        return RestClient.builder()
                .requestFactory(buildRequestFactory(connectTimeoutMs, readTimeoutMs))
                .baseUrl(baseUrl)
                .build();
    }

    // ── USPS ──────────────────────────────────────────────────────────────────

    @Bean("uspsRestClient")
    public RestClient uspsRestClient(
            @Value("${shipping.usps.base-url}") String baseUrl,
            @Value("${shipping.usps.connect-timeout-ms:3000}") int connectTimeoutMs,
            @Value("${shipping.usps.read-timeout-ms:5000}") int readTimeoutMs) {

        return RestClient.builder()
                .requestFactory(buildRequestFactory(connectTimeoutMs, readTimeoutMs))
                .baseUrl(baseUrl)
                .build();
    }

    // ── Carrier fan-out executor ───────────────────────────────────────────────

    /**
     * Dedicated thread pool for parallel carrier HTTP calls.
     * Kept separate from Spring's default executor so carrier latency spikes
     * cannot block application threads (e.g. Tomcat request handlers).
     */
    @Bean("carrierRateExecutor")
    public Executor carrierRateExecutor(
            @Value("${shipping.executor.core-pool-size:20}") int corePoolSize,
            @Value("${shipping.executor.max-pool-size:50}") int maxPoolSize,
            @Value("${shipping.executor.queue-capacity:500}") int queueCapacity,
            @Value("${shipping.executor.thread-name-prefix:carrier-rate-}") String threadNamePrefix) {

        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(corePoolSize);
        executor.setMaxPoolSize(maxPoolSize);
        executor.setQueueCapacity(queueCapacity);
        executor.setThreadNamePrefix(threadNamePrefix);
        executor.setKeepAliveSeconds(60);
        executor.initialize();
        return executor;
    }

    // ── Shared factory builder ─────────────────────────────────────────────────

    /**
     * Builds an Apache HttpClient 5 request factory with:
     *  - Connection pool: 30 max connections to one carrier host
     *  - 10-minute connection TTL (avoids stale long-lived connections)
     *  - 5-second validation after 5s of inactivity
     */
    private HttpComponentsClientHttpRequestFactory buildRequestFactory(
            int connectTimeoutMs, int readTimeoutMs) {

        HttpClientConnectionManager connectionManager =
                PoolingHttpClientConnectionManagerBuilder.create()
                        .setMaxConnTotal(30)
                        .setMaxConnPerRoute(30)
                        .setConnectionTimeToLive(TimeValue.of(10, TimeUnit.MINUTES))
                        .setValidateAfterInactivity(TimeValue.ofSeconds(5))
                        .build();

        RequestConfig requestConfig = RequestConfig.custom()
                .setConnectTimeout(Timeout.ofMilliseconds(connectTimeoutMs))
                .setResponseTimeout(Timeout.ofMilliseconds(readTimeoutMs))
                .build();

        CloseableHttpClient httpClient = HttpClients.custom()
                .setConnectionManager(connectionManager)
                .setDefaultRequestConfig(requestConfig)
                .evictExpiredConnections()
                .evictIdleConnections(TimeValue.ofSeconds(30))
                .build();

        return new HttpComponentsClientHttpRequestFactory(httpClient);
    }
}
