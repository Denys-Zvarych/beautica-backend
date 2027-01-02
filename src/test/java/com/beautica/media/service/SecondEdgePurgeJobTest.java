package com.beautica.media.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import com.beautica.config.CloudflareCdnProperties;
import com.beautica.support.MutableTestClock;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.core.task.TaskExecutor;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("SecondEdgePurgeJob — second edge-cache clearing and the last one at shutdown")
class SecondEdgePurgeJobTest {

    private static final String TOKEN = "cf-second-purge-token";
    private static final String ZONE = "0123456789abcdef0123456789abcdef";
    private static final String PATH = "/client/v4/zones/" + ZONE + "/purge_cache";

    private final MutableTestClock clock = new MutableTestClock(Instant.parse("2026-12-31T10:00:00Z"));
    private final Queue<Runnable> handedOver = new ArrayDeque<>();
    private final AtomicBoolean poolRejects = new AtomicBoolean();
    private final TaskExecutor pool = task -> {
        if (poolRejects.get()) {
            throw new TaskRejectedException("full");
        }
        handedOver.add(task);
    };

    private WireMockServer cloudflare;
    private CloudflareCachePurger purger;
    private SecondPurgeQueue queue;
    private SecondEdgePurgeJob job;
    private ListAppender<ILoggingEvent> logs;

    @BeforeEach
    void setUp() {
        cloudflare = new WireMockServer(options().dynamicPort());
        cloudflare.start();
        answer(200);
        purger = new CloudflareCachePurger(new CloudflareCdnProperties(ZONE, TOKEN,
                cloudflare.baseUrl() + "/client/v4", true, Duration.ofSeconds(2), Duration.ofSeconds(5)),
                true, new SimpleMeterRegistry(), RestClient.builder(), Duration.ofMillis(10), clock);
        queue = purger.secondPurges();
        job = new SecondEdgePurgeJob(purger, pool, clock);
        logs = new ListAppender<>();
        logs.start();
        for (Class<?> type : List.of(SecondEdgePurgeJob.class, CloudflareCachePurger.class)) {
            ((Logger) LoggerFactory.getLogger(type)).addAppender(logs);
        }
    }

    @AfterEach
    void tearDown() {
        for (Class<?> type : List.of(SecondEdgePurgeJob.class, CloudflareCachePurger.class)) {
            ((Logger) LoggerFactory.getLogger(type)).detachAppender(logs);
        }
        cloudflare.stop();
    }

    private void answer(int status) {
        cloudflare.stubFor(post(urlEqualTo(PATH)).willReturn(aResponse().withStatus(status)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"success\":" + (status == 200) + ",\"errors\":[]}")));
    }

    private static List<String> urls(int count) {
        return IntStream.range(0, count).mapToObj(i -> "https://media.beautica.app/k-" + i + ".jpg").toList();
    }

    private void queueDue(int count) {
        queue.add(urls(count), true);
        clock.advance(SecondPurgeQueue.DELAY);
    }

    private void runHandedOver() {
        handedOver.remove().run();
    }

    private void lookAndRun() {
        job.run();
        runHandedOver();
    }

    private List<LoggedRequest> requests() {
        return cloudflare.findAll(postRequestedFor(urlEqualTo(PATH)));
    }

    private List<String> lines() {
        return logs.list.stream().map(ILoggingEvent::getFormattedMessage)
                .filter(line -> line.startsWith("event=")).toList();
    }

    /** Neither the message nor an attached throwable (or its causes) may carry an address. */
    private void assertNoAddressLogged() {
        assertThat(logs.list).isNotEmpty().allSatisfy(event -> {
            assertThat(event.getFormattedMessage()).doesNotContain("media.beautica.app");
            for (IThrowableProxy thrown = event.getThrowableProxy(); thrown != null; thrown = thrown.getCause()) {
                assertThat(String.valueOf(thrown.getMessage())).doesNotContain("media.beautica.app");
            }
        });
    }

    @Test
    @DisplayName("due addresses are sent by the pool task, not by the scheduler thread")
    void should_handOverToPool_when_due() {
        queueDue(1);

        job.run();

        assertThat(requests()).isEmpty();
        assertThat(handedOver).singleElement()
                .isInstanceOfSatisfying(com.beautica.config.AsyncConfig.BlobPurgeTask.class,
                        task -> assertThat(task.keyCount()).isZero());
        runHandedOver();
        assertThat(requests()).hasSize(1);
    }

    @Test
    @DisplayName("one look sends at most 1000 addresses in requests of 100")
    void should_sendThousandPerLook_when_1001Due() {
        queueDue(1001);

        lookAndRun();
        assertThat(requests()).hasSize(10);
        lookAndRun();

        assertThat(requests()).hasSize(11);
    }

    @Test
    @DisplayName("a look does nothing while the task before it is still running")
    void should_doNothing_when_lastTaskStillRuns() {
        queueDue(1001);
        job.run();

        job.run();

        assertThat(handedOver).hasSize(1);
        assertThat(queue.size()).isEqualTo(1);
    }

    @Test
    @DisplayName("a batch refused by the pool comes back without using a try")
    void should_putBackWithoutUsingATry_when_poolRejects() {
        queueDue(2);
        poolRejects.set(true);

        job.run();

        clock.advance(Duration.ofSeconds(89));
        assertThat(queue.takeDue(10)).isEmpty();
        clock.advance(Duration.ofSeconds(1));
        assertThat(queue.takeDue(10)).extracting(SecondPurgeQueue.Entry::url, SecondPurgeQueue.Entry::triesLeft)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(urls(2).get(0), SecondPurgeQueue.MAX_TRIES),
                        org.assertj.core.groups.Tuple.tuple(urls(2).get(1), SecondPurgeQueue.MAX_TRIES));
        assertThat(lines()).isEmpty();
    }

    @Test
    @DisplayName("a look refused by the pool does not leave the job stuck: the next due look hands over again")
    void should_handOverAgain_when_poolAcceptsAfterRejecting() {
        queueDue(1);
        poolRejects.set(true);
        job.run();
        poolRejects.set(false);
        clock.advance(SecondPurgeQueue.DELAY);

        job.run();

        assertThat(handedOver).hasSize(1);
        runHandedOver();
        assertThat(requests()).hasSize(1);
    }

    @Test
    @DisplayName("a task that throws counts as one try and the next look sends the same addresses")
    void should_sendAgain_when_lastTaskThrew() {
        CloudflareCachePurger broken = mock(CloudflareCachePurger.class);
        SecondPurgeQueue own = new SecondPurgeQueue(clock);
        when(broken.secondPurges()).thenReturn(own);
        when(broken.purgeAgain(anyList(), anyBoolean(), any())).thenThrow(new IllegalStateException(urls(1).get(0)))
                .thenReturn(List.of());
        SecondEdgePurgeJob failing = new SecondEdgePurgeJob(broken, pool, clock);
        own.add(urls(1), true);
        clock.advance(SecondPurgeQueue.DELAY);
        failing.run();
        runHandedOver();

        clock.advance(SecondPurgeQueue.DELAY);
        failing.run();

        assertThat(handedOver).hasSize(1);
        runHandedOver();
        assertThat(lines()).containsExactly(
                "event=cdn_second_purge urls=1 purged=0 again=1",
                "event=cdn_second_purge urls=1 purged=1 again=0");
        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage)
                .contains("Second edge-cache clearing failed [IllegalStateException]");
        assertNoAddressLogged();
    }

    @Test
    @DisplayName("an Error from the pool leaves the job usable: the batch is kept and sent 90 seconds later")
    void should_sendLater_when_poolThrowsError() {
        AtomicBoolean broken = new AtomicBoolean(true);
        SecondEdgePurgeJob failing = new SecondEdgePurgeJob(purger, task -> {
            if (broken.getAndSet(false)) {
                throw new OutOfMemoryError("no thread");
            }
            handedOver.add(task);
        }, clock);
        queueDue(2);
        assertThatThrownBy(failing::run).isInstanceOf(OutOfMemoryError.class);

        clock.advance(SecondPurgeQueue.DELAY);
        failing.run();

        assertThat(handedOver).hasSize(1);
        runHandedOver();
        assertThat(lines()).containsExactly("event=cdn_second_purge urls=2 purged=2 again=0");
    }

    @Test
    @DisplayName("an Error while handing over the last clearing still logs every waiting address as lost")
    void should_logLostShutdown_when_flushHandOverThrowsError() {
        SecondEdgePurgeJob failing = new SecondEdgePurgeJob(purger, task -> {
            throw new OutOfMemoryError("no thread");
        }, clock);
        queue.add(urls(2), true);

        assertThatThrownBy(failing::flushOnShutdown).isInstanceOf(OutOfMemoryError.class);

        assertThat(lines()).containsExactly(
                "event=cdn_second_purge_flush urls=2",
                "event=cdn_second_purge_lost urls=2 reason=shutdown");
        assertThat(logs.list).as("a loss at shutdown is normal at each deploy: no ERROR")
                .noneMatch(e -> e.getLevel() == ch.qos.logback.classic.Level.ERROR);
    }

    @Test
    @DisplayName("addresses that come back after the queue was closed are logged as lost")
    void should_logLostShutdown_when_addressesComeBackAfterClose() {
        answer(500);
        queueDue(2);
        job.run();
        queue.close();

        runHandedOver();

        assertThat(lines()).containsExactly(
                "event=cdn_second_purge urls=2 purged=0 again=0",
                "event=cdn_second_purge_lost urls=2 reason=shutdown");
    }

    @Test
    @DisplayName("a last task whose sending throws still logs every address as lost, and no address text")
    void should_logLostShutdown_when_flushThrows() {
        CloudflareCachePurger broken = mock(CloudflareCachePurger.class);
        SecondPurgeQueue own = new SecondPurgeQueue(clock);
        when(broken.secondPurges()).thenReturn(own);
        when(broken.purgeAgain(anyList(), anyBoolean(), any())).thenThrow(new IllegalStateException(urls(1).get(0)));
        own.add(urls(2), true);
        SecondEdgePurgeJob failing = new SecondEdgePurgeJob(broken, pool, clock);
        failing.flushOnShutdown();

        runHandedOver();

        assertThat(lines()).endsWith("event=cdn_second_purge_flushed urls=2 purged=0",
                "event=cdn_second_purge_lost urls=2 reason=shutdown");
        assertNoAddressLogged();
    }

    @Test
    @DisplayName("a pool that refuses a look after the queue was closed: the batch is logged as lost")
    void should_logLostShutdown_when_poolRejectsAfterClose() {
        SecondEdgePurgeJob closing = new SecondEdgePurgeJob(purger, task -> {
            queue.close();
            throw new TaskRejectedException("shutting down");
        }, clock);
        queueDue(2);

        closing.run();

        assertThat(lines()).containsExactly("event=cdn_second_purge_lost urls=2 reason=shutdown");
    }

    @Test
    @DisplayName("the log line counts every address as cleared when all are confirmed")
    void should_logAllConfirmed_when_allConfirmed() {
        queueDue(2);

        lookAndRun();

        assertThat(lines()).containsExactly("event=cdn_second_purge urls=2 purged=2 again=0");
    }

    @Test
    @DisplayName("the log line counts nothing as cleared when Cloudflare fails")
    void should_logPurgedZero_when_nothingConfirmed() {
        answer(500);
        queueDue(2);

        lookAndRun();

        assertThat(lines()).containsExactly("event=cdn_second_purge urls=2 purged=0 again=2");
    }

    @Test
    @DisplayName("the log line counts cleared and returning addresses when one request fails")
    void should_logPartial_when_secondChunkFails() {
        cloudflare.stubFor(post(urlEqualTo(PATH))
                .withRequestBody(com.github.tomakehurst.wiremock.client.WireMock.containing("k-100.jpg"))
                .willReturn(aResponse().withStatus(500)));
        queueDue(150);

        lookAndRun();

        assertThat(lines()).containsExactly("event=cdn_second_purge urls=150 purged=100 again=50");
    }

    @Test
    @DisplayName("an address whose tries are used up is logged as lost, without its text")
    void should_logLostTries_when_triesAreUsedUp() {
        answer(500);
        queueDue(1);

        for (int i = 0; i < SecondPurgeQueue.MAX_TRIES; i++) {
            lookAndRun();
            clock.advance(SecondPurgeQueue.DELAY);
        }

        assertThat(lines()).endsWith("event=cdn_second_purge urls=1 purged=0 again=0")
                .noneMatch(line -> line.startsWith("event=cdn_second_purge_lost"));
        assertThat(logs.list).filteredOn(e -> e.getLevel() == ch.qos.logback.classic.Level.ERROR)
                .extracting(ILoggingEvent::getFormattedMessage)
                .filteredOn(line -> line.contains("second_purge_lost"))
                .containsExactly("External call failed service=cloudflare op=purge http=- "
                        + "reason=second_purge_lost to=- detail=urls=1");
        assertThat(queue.size()).isZero();
        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage)
                .allSatisfy(line -> assertThat(line).doesNotContain("k-0").doesNotContain("media.beautica.app")
                        .doesNotContain(TOKEN));
    }

    @Test
    @DisplayName("a look with nothing due hands nothing over and logs nothing")
    void should_logNothing_when_nothingDue() {
        queue.add(urls(1), true);

        job.run();

        assertThat(handedOver).isEmpty();
        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage)
                .noneMatch(line -> line.startsWith("event="));
    }

    @Test
    @DisplayName("the last clearing starts no request more than 10 seconds after the stop")
    void should_stopAfterTenSeconds_when_flushIsSlow() {
        cloudflare.addMockServiceRequestListener((request, response) -> clock.advance(Duration.ofSeconds(4)));
        queue.add(urls(1500), true);

        job.flushOnShutdown();
        runHandedOver();

        assertThat(requests()).hasSize(3);
        assertThat(lines()).containsExactly(
                "event=cdn_second_purge_flush urls=1500",
                "event=cdn_second_purge_flushed urls=1500 purged=300",
                "event=cdn_second_purge_lost urls=1200 reason=shutdown");
    }

    @Test
    @DisplayName("the 10 s window counts from the stop, not from the start of the last task")
    void should_sendNothing_when_lastTaskStartsAfterWindow() {
        queue.add(urls(2), true);
        job.flushOnShutdown();
        clock.advance(SecondEdgePurgeJob.FLUSH_SEND_WINDOW);

        runHandedOver();

        assertThat(requests()).isEmpty();
        assertThat(lines()).endsWith("event=cdn_second_purge_lost urls=2 reason=shutdown");
    }

    @Test
    @DisplayName("after the stop a scheduled look takes nothing, so everything due stays for the last task")
    void should_handNothingOver_when_lookComesAfterShutdown() {
        queueDue(2);
        job.flushOnShutdown();

        job.run();

        assertThat(handedOver).as("only the last task").hasSize(1);
        assertThat(queue.size()).isEqualTo(2);
    }

    @Test
    @DisplayName("the last clearing sends each request once, without a retry")
    void should_sendEach100Once_when_flushGets500() {
        answer(500);
        queue.add(urls(200), true);

        job.flushOnShutdown();
        runHandedOver();

        assertThat(requests()).hasSize(2);
        assertThat(lines()).containsExactly(
                "event=cdn_second_purge_flush urls=200",
                "event=cdn_second_purge_flushed urls=200 purged=0",
                "event=cdn_second_purge_lost urls=200 reason=shutdown");
    }

    @Test
    @DisplayName("a running task stops between requests and the last clearing sends the rest")
    void should_stopBetweenRequests_when_shutdownStarts() {
        AtomicBoolean stopped = new AtomicBoolean();
        cloudflare.addMockServiceRequestListener((request, response) -> {
            if (stopped.compareAndSet(false, true)) {
                job.flushOnShutdown();
            }
        });
        queueDue(300);
        job.run();

        runHandedOver();

        assertThat(requests()).hasSize(1);
        assertThat(queue.size()).isEqualTo(200);
        runHandedOver();
        assertThat(requests()).hasSize(3);
        assertThat(lines()).contains("event=cdn_second_purge urls=300 purged=100 again=200",
                "event=cdn_second_purge_flushed urls=200 purged=200");
    }

    @Test
    @DisplayName("the last clearing is handed over even while a task is running")
    void should_handOverFlush_when_taskIsRunning() {
        queueDue(1);
        job.run();

        job.flushOnShutdown();
        queue.add(List.of("https://media.beautica.app/late.jpg"), true);

        assertThat(handedOver).hasSize(2);
        runHandedOver();
        runHandedOver();
        assertThat(requests()).extracting(LoggedRequest::getBodyAsString)
                .anySatisfy(body -> assertThat(body).contains("late.jpg"));
    }

    @Test
    @DisplayName("the last clearing is handed over even when the queue is empty at the stop")
    void should_handOverFlush_when_queueIsEmpty() {
        job.flushOnShutdown();
        queue.add(List.of("https://media.beautica.app/late.jpg"), true);

        runHandedOver();

        assertThat(requests()).extracting(LoggedRequest::getBodyAsString)
                .singleElement().satisfies(body -> assertThat(body).contains("late.jpg"));
        assertThat(lines()).containsExactly("event=cdn_second_purge_flushed urls=1 purged=1");
    }

    @Test
    @DisplayName("the number of waiting addresses is logged before the last clearing runs")
    void should_logHandOverBeforeTaskRuns_when_shutdown() {
        queue.add(urls(2), true);

        job.flushOnShutdown();

        assertThat(requests()).isEmpty();
        assertThat(lines()).containsExactly("event=cdn_second_purge_flush urls=2");
    }

    @Test
    @DisplayName("a last clearing refused by the pool is logged as lost")
    void should_logLostShutdown_when_poolRejectsFlush() {
        queue.add(urls(2), true);
        poolRejects.set(true);

        job.flushOnShutdown();

        assertThat(lines()).containsExactly(
                "event=cdn_second_purge_flush urls=2",
                "event=cdn_second_purge_lost urls=2 reason=shutdown");
        assertThat(queue.isClosed()).isTrue();
    }
}
