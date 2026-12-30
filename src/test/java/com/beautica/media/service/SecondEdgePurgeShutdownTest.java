package com.beautica.media.service;

import com.beautica.config.AsyncConfig;
import com.beautica.config.CloudflareCdnProperties;
import com.github.tomakehurst.wiremock.WireMockServer;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.task.TaskExecutor;

import java.time.Clock;
import java.time.Duration;
import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;

@DisplayName("SecondEdgePurgeJob — context close sends what is pending before the pool is gone")
class SecondEdgePurgeShutdownTest {

    private static final String PATH = "/client/v4/zones/zone/purge_cache";

    @Test
    @DisplayName("closing the application sends the waiting addresses before it returns")
    @Timeout(30)
    void should_sendPendingBeforeCloseReturns_when_contextCloses() {
        WireMockServer cloudflare = new WireMockServer(options().dynamicPort());
        cloudflare.start();
        try {
            cloudflare.stubFor(post(urlEqualTo(PATH)).willReturn(aResponse().withStatus(200)
                    .withHeader("Content-Type", "application/json").withFixedDelay(1000)
                    .withBody("{\"success\":true,\"errors\":[]}")));
            AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
            context.registerBean(Clock.class, () -> Clock.systemUTC());
            context.registerBean(MeterRegistry.class, () -> new SimpleMeterRegistry());
            context.registerBean(CloudflareCdnProperties.class, () -> new CloudflareCdnProperties("zone", "token",
                    cloudflare.baseUrl() + "/client/v4", true, Duration.ofSeconds(2), Duration.ofSeconds(5)));
            context.register(CloudflareCachePurger.class);
            context.register(SecondEdgePurgeJob.class);
            context.registerBean("blobPurgeExecutor", TaskExecutor.class,
                    () -> new AsyncConfig().blobPurgeExecutor(), definition -> definition.setLazyInit(true));
            context.refresh();
            context.getBean(CloudflareCachePurger.class)
                    .purgeUrls(List.of("https://media.beautica.app/a.jpg"));
            cloudflare.verify(1, postRequestedFor(urlEqualTo(PATH)));

            context.close();

            cloudflare.verify(2, postRequestedFor(urlEqualTo(PATH)));
        } finally {
            cloudflare.stop();
        }
    }
}
