package com.beautica.clientnote;

import com.beautica.auth.Role;
import com.beautica.support.ScheduleTestFixtures.Actor;
import com.fasterxml.jackson.databind.JsonNode;
import com.beautica.config.RateLimitConfig;
import io.github.bucket4j.TimeMeter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;

import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 622 (D12) — client-note PUT / DELETE run on their own per-user bucket: 60 per 15 minutes (greedy refill, one per
 * 15 s). The shared test profile lifts every cap to 100000, so this class pins the PRODUCTION capacity and runs the
 * bucket on a frozen {@link TimeMeter} (test-only bean) so refill can never turn an expected 429 into a 200 on a slow runner.
 */
@Import({AbstractClientNoteIT.FakePrivateStorage.class, ClientNoteRateLimitIT.FrozenClockConfig.class})
@TestPropertySource(properties = {
        "app.rate-limit.client-note-write-capacity=60",
        "app.rate-limit.client-note-write-refill-minutes=15",
        "app.rate-limit.provider-client-read-capacity=" + ClientNoteRateLimitIT.READ_BURST
})
@DisplayName("Client notes rate limit — per-user write bucket 60 / 15 min (phase 622, D12)")
class ClientNoteRateLimitIT extends AbstractClientNoteIT {

    private static final int BURST = 60;
    static final int READ_BURST = 3;
    private static final int MAX_RETRY_AFTER_SECONDS = 30;

    static final class FrozenTimeMeter implements TimeMeter {
        private final AtomicLong nanos = new AtomicLong(1_000_000_000L);

        @Override public long currentTimeNanos() { return nanos.get(); }
        @Override public boolean isWallClockBased() { return false; }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FrozenClockConfig {
        @Bean
        TimeMeter clientNoteFrozenTimeMeter() {
            return new FrozenTimeMeter();
        }
    }

    /** Writes the note {@code BURST} times (each a 200 upsert), tracking the optimistic version. Returns the last version. */
    private long spendBurst(Actor actor, UUID bookingId) {
        Long version = null;
        for (int i = 0; i < BURST; i++) {
            ResponseEntity<String> write = putText(actor, bookingId, "запис " + i, version);
            assertThat(write.getStatusCode()).as("write %d body=%s", i + 1, write.getBody()).isEqualTo(HttpStatus.OK);
            version = data(write).path("version").asLong();
        }
        return version;
    }

    @Test
    @DisplayName("the shipped defaults are 60 writes per 15 minutes: Java constants and application.yml (the test profile lifts them, this class pins them by property)")
    void should_shipSixtyPerFifteenMinutes_when_noOverride() {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        Properties shipped = yaml.getObject();

        assertThat(RateLimitConfig.CLIENT_NOTE_WRITE_DEFAULT_CAPACITY).isEqualTo(BURST);
        assertThat(RateLimitConfig.CLIENT_NOTE_WRITE_DEFAULT_REFILL_MINUTES).isEqualTo(15);
        assertThat(shipped.getProperty("app.rate-limit.client-note-write-capacity")).isEqualTo("60");
        assertThat(shipped.getProperty("app.rate-limit.client-note-write-refill-minutes")).isEqualTo("15");
    }

    @Test
    @DisplayName("60 writes pass, the 61st PUT is 429 with a numeric Retry-After in [1, 30] and writes nothing")
    void should_return429WithRetryAfter_when_sixtyFirstPutInTheWindow() {
        Master master = newMaster();
        UUID bookingId = completedBooking(master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));
        long version = spendBurst(master.actor(), bookingId);

        ResponseEntity<String> throttled = putText(master.actor(), bookingId, "шістдесят перший", version);

        assertThat(throttled.getStatusCode()).as("body=%s", throttled.getBody()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        String retryAfter = throttled.getHeaders().getFirst("Retry-After");
        assertThat(retryAfter).as("Retry-After").matches("\\d+");
        assertThat(Integer.parseInt(retryAfter)).isBetween(1, MAX_RETRY_AFTER_SECONDS);
        JsonNode block = data(noteCall(master.actor(), bookingId, HttpMethod.GET)).path("note");
        assertThat(block.path("text").asText()).as("the throttled write changed nothing").isEqualTo("запис 59");
    }

    @Test
    @DisplayName("DELETE spends the same bucket: 59 PUTs + 1 DELETE, then the next DELETE / PUT is 429")
    void should_countDeleteAgainstTheSameBucket_when_putsAndDeletesMix() {
        Master master = newMaster();
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        UUID booking = completedBooking(master, clientId, daysAgo(2));
        UUID other = completedBooking(master, clientId, daysAgo(3));
        Long version = null;
        for (int i = 0; i < BURST - 1; i++) {
            version = data(putText(master.actor(), booking, "n" + i, version)).path("version").asLong();
        }
        ResponseEntity<String> lastToken = noteCall(master.actor(), booking, HttpMethod.DELETE);

        ResponseEntity<String> throttledDelete = noteCall(master.actor(), booking, HttpMethod.DELETE);
        ResponseEntity<String> throttledPut = putText(master.actor(), other, "x");

        assertThat(lastToken.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(throttledDelete.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(throttledPut.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(noteRowsOf(other)).isZero();
    }

    @Test
    @DisplayName("text PUT, photo POST, photo DELETE and note DELETE share ONE bucket: 60 mixed writes pass, the next photo POST / photo DELETE / PUT / DELETE is 429")
    void should_shareOneBucket_when_allFourWriteRoutesMix() {
        Master master = newMaster();
        UUID booking = completedBooking(master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));
        long version = data(putText(master.actor(), booking, "старт")).path("version").asLong();
        JsonNode withPhoto = data(addPhoto(master.actor(), booking, version));
        String photoId = withPhoto.path("photos").get(0).path("id").asText();
        version = data(deletePhoto(master.actor(), booking, photoId, withPhoto.path("version").asLong()))
                .path("version").asLong();
        for (int i = 0; i < BURST - 4; i++) {
            version = data(putText(master.actor(), booking, "n" + i, version)).path("version").asLong();
        }
        ResponseEntity<String> lastToken = noteCall(master.actor(), booking, HttpMethod.DELETE);

        ResponseEntity<String> throttledPost = addPhoto(master.actor(), booking, version);
        ResponseEntity<String> throttledPhotoDelete = deletePhoto(master.actor(), booking, UUID.randomUUID(), version);
        ResponseEntity<String> throttledPut = putText(master.actor(), booking, "ще", version);
        ResponseEntity<String> throttledDelete = noteCall(master.actor(), booking, HttpMethod.DELETE);

        assertThat(lastToken.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        for (ResponseEntity<String> response : List.of(throttledPost, throttledPhotoDelete, throttledPut, throttledDelete)) {
            assertThat(response.getStatusCode()).as("body=%s", response.getBody()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
            assertThat(response.getHeaders().getFirst("Retry-After")).matches("\\d+");
        }
        assertThat(fake().liveKeys()).isEmpty();
    }

    @Test
    @DisplayName("the bucket is per user: another master is not throttled while the first is, and reads (GET) never are")
    void should_throttleOnlyTheSpentUser_and_neverReads() {
        Master spent = newMaster();
        Master fresh = newMaster();
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        UUID spentBooking = completedBooking(spent, clientId, daysAgo(2));
        UUID freshBooking = completedBooking(fresh, clientId, daysAgo(2));
        long version = spendBurst(spent.actor(), spentBooking);

        ResponseEntity<String> throttled = putText(spent.actor(), spentBooking, "ще", version);
        ResponseEntity<String> otherUser = putText(fresh.actor(), freshBooking, "вільний");
        ResponseEntity<String> read = noteCall(spent.actor(), spentBooking, HttpMethod.GET);
        ResponseEntity<String> list = listForUser(spent.actor(), clientId);

        assertThat(throttled.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(otherUser.getStatusCode()).as("body=%s", otherUser.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(read.getStatusCode()).as("reads are not on the write bucket").isEqualTo(HttpStatus.OK);
        assertThat(list.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("GET /bookings/{id}/client-note shares the per-user provider-client read bucket: the read after the burst is 429 with Retry-After, another master is not throttled")
    void should_throttleTheBlockRead_when_perUserReadBurstSpent() {
        Master spent = newMaster();
        Master fresh = newMaster();
        UUID spentBooking = completedBooking(spent, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));
        UUID freshBooking = completedBooking(fresh, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));
        for (int i = 0; i < READ_BURST; i++) {
            assertThat(noteCall(spent.actor(), spentBooking, HttpMethod.GET).getStatusCode()).as("read %d", i + 1)
                    .isEqualTo(HttpStatus.OK);
        }

        ResponseEntity<String> throttled = noteCall(spent.actor(), spentBooking, HttpMethod.GET);
        ResponseEntity<String> otherUser = noteCall(fresh.actor(), freshBooking, HttpMethod.GET);

        assertThat(throttled.getStatusCode()).as("body=%s", throttled.getBody()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(throttled.getHeaders().getFirst("Retry-After")).matches("\\d+");
        assertThat(otherUser.getStatusCode()).isEqualTo(HttpStatus.OK);
    }
}
