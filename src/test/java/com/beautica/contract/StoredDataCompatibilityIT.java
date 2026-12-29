package com.beautica.contract;

import com.beautica.AbstractIntegrationTest;
import com.beautica.auth.social.SocialProvider;
import com.beautica.auth.social.crypto.SocialTokenCipher;
import com.beautica.booking.crypto.GuestCancelTokenCipher;
import com.beautica.booking.domain.CancelTokenHasher;
import com.beautica.booking.domain.GuestCancelToken;
import com.beautica.catalog.admin.AdminActor;
import com.beautica.catalog.admin.CatalogAdminAuditService;
import com.beautica.catalog.admin.CatalogAuditTargetType;
import com.beautica.catalog.admin.entity.CatalogAdminAudit;
import com.beautica.clientnote.crypto.ClientNoteCipher;
import com.beautica.notification.service.NotificationOutboxDrainWorker;
import com.beautica.notification.service.NotificationService;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;
import static org.mockito.Mockito.verify;

/**
 * Phase 704 — data written before a deploy is still read after it (Boot 3.4.5 baseline).
 *
 * <p><b>How the recorded values were produced.</b> Once, on Boot 3.4.5 / Jackson 2, by the production beans of a
 * test context holding the keys pinned below: the sealed values by each cipher's {@code seal}, {@link #CANCEL_HASH}
 * by {@code CancelTokenHasher}, {@link #BCRYPT} by the {@code PasswordEncoder} bean, {@link #OUTBOX_PAYLOAD} by
 * {@code NotificationOutboxService#enqueueStaffInviteSms}, the two audit texts by
 * {@code CatalogAdminAuditService#record} read back as {@code jsonb::text}. All keys are test-only constant bytes.
 * Never regenerate them to make an upgrade green.
 *
 * <p>The context is mid-rotation so that both keys of each rotating cipher are read: {@link #CANCEL_SEALED_PREVIOUS_KEY}
 * sits under {@code guest-cancel-token.key-previous}; {@link #SOCIAL_SEALED_B64} (key version 1) sits under
 * {@code token-key-previous} and {@link #SOCIAL_SEALED_V2_B64} under the current version 2. The client-note and
 * outbox ciphers have one key and one format ({@code v1:}).
 */
@TestPropertySource(properties = {
        "app.outbox.payload-key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
        "app.guest-cancel-token.key=AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=",
        "app.client-note.key=AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI=",
        "app.guest-cancel-token.key-previous=BAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQ=",
        "app.auth.social.token-key=BQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQU=",
        "app.auth.social.token-key-previous=AwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwM=",
        "app.auth.social.token-key-version=2"})
@DisplayName("Phase 704 — values stored before a deploy are still read")
class StoredDataCompatibilityIT extends AbstractIntegrationTest {

    private static final UUID ROW_ID = UUID.fromString("7f0c1a2e-0000-4000-8000-0000000007b0");
    private static final String PHONE = "+380500000704";

    private static final String CANCEL_PLAIN = "Rec0rdedT0ken704";
    private static final String CANCEL_SEALED =
            "v2:0e8aa1db:MX1pRpPG1QKnp/awZSJPUlX7U3R0XV4HQa0AzDlrbQYmC5y7YA2OikM6gkw=";
    private static final String CANCEL_HASH =
            "1dada2abc5dfb6151acf6777409609a9a33f1993e71269ab95aa95431c579959";
    private static final String CANCEL_PLAIN_PREVIOUS_KEY = "PrevKeyT0ken0704";
    private static final String CANCEL_SEALED_PREVIOUS_KEY =
            "v2:e3024567:q7BbODG3wz0zMSMe7R65jIyTuCeVZdmDCBXKwF40e99jM+BCZLVrOy/alS0=";
    private static final String CANCEL_PLAIN_UUID = "7f0c1a2e-0000-4000-8000-00000000c704";
    private static final String CANCEL_SEALED_UUID =
            "v2:0e8aa1db:d9UczFYo2L3MhgUuJbrxJexQmjZxL0uKJw5CKFYVXbLlYp3IiWmuyQSuAbgMAhmeSsDD6VPs/rdM0+eiWtPTFA==";

    private static final String SOCIAL_SEALED_V2_B64 =
            "Au7u+uRnGqfRYoudzE2vge/IsTtkOFrvvuYB1hn971Gw4ThAuNq9tsdJuSSDDjLMct22U1GrGcg6DQ==";
    private static final String SOCIAL_SEALED_B64 =
            "AWbd9AFw1XZ2NOqjyKCbixyVms5Y0QDMAVmaPJxzgGdeqUErtQHtug1UTgSeRrZLZrC1OhMuOA==";
    private static final String NOTE_SEALED =
            "v1:r5KBYom3t+KoBoaa8t4jCATlZDCGzD32uMtmVnIrFMy5GbcdYnRqVY0/jElD5PAw+PERhwIQWv7UTJn+A4M2XtOv5vrKKPSEVV0=";

    private static final String BCRYPT =
            "$2a$10$kkuwKd9WcaOxhLKy4NL3JeCLc45pJPe0aPFqXHrbXHcRnOObp.Sl2";

    private static final String OUTBOX_PAYLOAD = "{\"phoneSealed\":"
            + "\"v1:a4vKVhZ4BuoInnV/0CQQaYdktKxw793dLhrE1NiPYaI4IBtJwi0Cnps=\",\"salonName\":\"Салон «Запис»\","
            + "\"inviteUrlSealed\":"
            + "\"v1:2oldGaD+4lHmfAYlWCzTVGSwCUZwHCaVaGJAhHEo8MxCLOSbfAPhZpub18opm1B4Eu694iSg6knGf4Tw2xDu6T++\"}";

    private static final String AUDIT_BEFORE =
            "{\"active\": true, \"nameEn\": null, \"nameUk\": \"Манікюр «люкс» \\\"класика\\\" \\\\ / <b>\"}";
    private static final String AUDIT_AFTER = "{\"status\": \"APPROVED\", \"reasonPresent\": false}";
    private static final String NAME_UK = "Манікюр «люкс» \"класика\" \\ / <b>";

    @Autowired private GuestCancelTokenCipher cancelCipher;
    @Autowired private SocialTokenCipher socialCipher;
    @Autowired private ClientNoteCipher noteCipher;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private NotificationOutboxDrainWorker drainWorker;
    @Autowired private CatalogAdminAuditService auditService;
    @Autowired private EntityManager entityManager;
    @Autowired private PlatformTransactionManager transactionManager;

    @MockitoBean private NotificationService notificationService;

    @Test
    @DisplayName("a recorded INVITE outbox row is drained: JSON read, both sealed fields opened, row SENT")
    void should_dispatchInvite_when_outboxPayloadRecorded() {
        jdbcTemplate.update("INSERT INTO notification_outbox (id, event_type, aggregate_id, payload) "
                + "VALUES (?, 'INVITE', ?, ?)", ROW_ID, ROW_ID, OUTBOX_PAYLOAD);

        drainWorker.drain();

        verify(notificationService).sendStaffInviteSms(PHONE, "https://beautica.app/join/recorded-704",
                "Салон «Запис»");
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM notification_outbox WHERE id = ?",
                String.class, ROW_ID)).isEqualTo("SENT");
    }

    @Test
    @DisplayName("a recorded guest cancel token opens for its row and still hashes to the recorded hash")
    void should_openCancelToken_when_sealedValueRecorded() {
        GuestCancelToken token = cancelCipher.open(CANCEL_SEALED, GuestCancelTokenCipher.Row.booking(ROW_ID));

        assertThat(token.value()).isEqualTo(CANCEL_PLAIN);
        assertThat(CancelTokenHasher.hash(token)).isEqualTo(CANCEL_HASH);
    }

    @Test
    @DisplayName("a recorded cancel token sealed under the previous key still opens")
    void should_openCancelToken_when_sealedUnderPreviousKey() {
        GuestCancelToken token =
                cancelCipher.open(CANCEL_SEALED_PREVIOUS_KEY, GuestCancelTokenCipher.Row.booking(ROW_ID));

        assertThat(token.value()).isEqualTo(CANCEL_PLAIN_PREVIOUS_KEY);
    }

    @Test
    @DisplayName("a recorded legacy UUID cancel token still opens")
    void should_openCancelToken_when_plaintextIsLegacyUuid() {
        GuestCancelToken token = cancelCipher.open(CANCEL_SEALED_UUID, GuestCancelTokenCipher.Row.booking(ROW_ID));

        assertThat(token.value()).isEqualTo(CANCEL_PLAIN_UUID);
    }

    @Test
    @DisplayName("a recorded provider refresh token of the current key version opens")
    void should_openSocialToken_when_sealedUnderCurrentVersion() {
        String opened = socialCipher.open(Base64.getDecoder().decode(SOCIAL_SEALED_V2_B64),
                SocialTokenCipher.aad(SocialProvider.APPLE, "recorded-subject-704"));

        assertThat(opened).isEqualTo("recorded-apple-refresh-v2-704");
    }

    @Test
    @DisplayName("a recorded provider refresh token of the previous key version opens")
    void should_openSocialToken_when_sealedUnderPreviousVersion() {
        String opened = socialCipher.open(Base64.getDecoder().decode(SOCIAL_SEALED_B64),
                SocialTokenCipher.aad(SocialProvider.APPLE, "recorded-subject-704"));

        assertThat(opened).isEqualTo("recorded-apple-refresh-704");
    }

    @Test
    @DisplayName("a recorded client note opens for its note id")
    void should_openClientNote_when_sealedValueRecorded() {
        assertThat(noteCipher.open(ROW_ID, NOTE_SEALED)).isEqualTo("Алергія на латекс. Recorded 704");
    }

    @Test
    @DisplayName("a recorded bcrypt hash still matches its password only")
    void should_matchPassword_when_bcryptHashRecorded() {
        assertThat(passwordEncoder.matches("recorded-password-704", BCRYPT)).isTrue();
        assertThat(passwordEncoder.matches("recorded-password-705", BCRYPT)).isFalse();
    }

    @Test
    @DisplayName("a recorded jsonb audit row is read into the same values, null and Ukrainian text included")
    void should_readAuditRow_when_jsonbRecorded() {
        jdbcTemplate.update("INSERT INTO catalog_admin_audit (id, actor, action, target_type, target_id, before, "
                + "after, created_at) VALUES (?, ?, 'RENAME', 'CATEGORY', 'nails', ?::jsonb, ?::jsonb, now())",
                ROW_ID, "recorded-704@beautica.test", AUDIT_BEFORE, AUDIT_AFTER);

        CatalogAdminAudit row = entityManager.find(CatalogAdminAudit.class, ROW_ID);

        assertThat(row.getBefore()).containsOnly(
                entry("active", true), entry("nameEn", null), entry("nameUk", NAME_UK));
        assertThat(row.getAfter()).containsOnly(entry("status", "APPROVED"), entry("reasonPresent", false));
    }

    @Test
    @DisplayName("an audit row written now has the recorded jsonb text")
    void should_writeSameJsonText_when_auditRecorded() {
        Map<String, Object> before = new LinkedHashMap<>();
        before.put("nameUk", NAME_UK);
        before.put("nameEn", null);
        before.put("active", true);
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("status", "APPROVED");
        after.put("reasonPresent", false);

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> auditService.record(
                new AdminActor("recorded-704@beautica.test"), "RENAME", CatalogAuditTargetType.CATEGORY, "nails",
                before, after));

        Map<String, Object> stored = jdbcTemplate.queryForMap(
                "SELECT before::text AS before_text, after::text AS after_text FROM catalog_admin_audit");
        assertThat(stored).containsEntry("before_text", AUDIT_BEFORE).containsEntry("after_text", AUDIT_AFTER);
    }
}
