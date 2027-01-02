package com.beautica.notification.telegram.account;

import com.beautica.booking.BookingTestFixtures;
import com.beautica.booking.domain.CancelTokenHasher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/** Phase 772 — accounts, attached LINK bookings and link rows for the account-link ITs. */
public final class TelegramAccountTestSupport {

    public static final String ROLES_PROPERTY = "app.telegram.account.roles=CLIENT";

    private static final AtomicInteger PHONE = new AtomicInteger(1_000);
    private static final AtomicInteger HOUR = new AtomicInteger(30);

    private final JdbcTemplate jdbc;
    private final PasswordEncoder passwordEncoder;
    private final BookingTestFixtures fixtures;
    private UUID masterId;
    private UUID masterServiceId;

    public TelegramAccountTestSupport(JdbcTemplate jdbc, PasswordEncoder passwordEncoder) {
        this.jdbc = jdbc;
        this.passwordEncoder = passwordEncoder;
        this.fixtures = new BookingTestFixtures(null, jdbc, null, passwordEncoder);
    }

    /** A CLIENT with a verified phone. */
    public record Client(UUID id, String phone) {
        /** The contact as Telegram sends it (no {@code +}). */
        public String contact() {
            return phone.substring(1);
        }
    }

    /** An attached LINK booking or visit with its raw cancel token. */
    public record Attached(UUID bookingId, List<UUID> bookingIds, UUID cancelToken, UUID appointmentId) {
    }

    public Client client() {
        String phone = "+38063" + String.format("%07d", PHONE.getAndIncrement());
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, email, password_hash, role, first_name, phone_number, phone_verified_at, "
                        + "is_active, email_verified) VALUES (?, ?, ?, 'CLIENT', 'Ірина', ?, NOW(), true, false)",
                id, "tg772-" + id + "@beautica.test", passwordEncoder.encode("test-password"), phone);
        return new Client(id, phone);
    }

    private void ensureMaster() {
        if (masterId == null) {
            masterId = fixtures.createIndependentMaster("tg772-m-" + UUID.randomUUID() + "@beautica.test");
            masterServiceId = fixtures.createIndependentMasterService(masterId);
        }
    }

    /** A standalone attached booking {@code hoursFromNow} away (negative = started). */
    public Attached booking(Client client, String status, int hoursFromNow) {
        ensureMaster();
        UUID cancelToken = UUID.randomUUID();
        UUID bookingId = insertBooking(client, null, status, hoursFromNow, CancelTokenHasher.hash(cancelToken));
        return new Attached(bookingId, List.of(bookingId), cancelToken, null);
    }

    public Attached booking(Client client) {
        return booking(client, "CONFIRMED", HOUR.getAndAdd(2));
    }

    /** A visit of {@code statuses.size()} services, header token only, one hour apart from {@code firstHour}. */
    public Attached visit(Client client, int firstHour, List<String> statuses) {
        ensureMaster();
        UUID cancelToken = UUID.randomUUID();
        UUID appointmentId = UUID.randomUUID();
        jdbc.update("INSERT INTO appointments (id, client_id, status, booking_source, guest_name, guest_surname, "
                        + "cancel_token_hash, client_link_reason, client_linked_at, created_at, updated_at) "
                        + "VALUES (?, ?, 'CONFIRMED', 'LINK', 'Ірина', 'Тестова', ?, 'BOOKING', NOW(), NOW(), NOW())",
                appointmentId, client.id(), CancelTokenHasher.hash(cancelToken));
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < statuses.size(); i++) {
            ids.add(insertBooking(client, appointmentId, statuses.get(i), firstHour + 2 * i, null));
        }
        return new Attached(ids.get(0), ids, cancelToken, appointmentId);
    }

    private UUID insertBooking(Client client, UUID appointmentId, String status, int hoursFromNow, String tokenHash) {
        UUID bookingId = UUID.randomUUID();
        jdbc.update("INSERT INTO bookings (id, client_id, appointment_id, master_id, master_service_id, status, "
                        + "starts_at, ends_at, price_at_booking, duration_minutes_at_booking, "
                        + "buffer_minutes_at_booking, booking_source, guest_name, guest_surname, cancel_token_hash, "
                        + "client_link_reason, client_linked_at, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, NOW() + make_interval(hours => ?), "
                        + "NOW() + make_interval(hours => ?) + interval '1 hour', 500.00, 60, 0, 'LINK', "
                        + "'Ірина', 'Тестова', ?, 'BOOKING', NOW(), NOW(), NOW())",
                bookingId, client.id(), appointmentId, masterId, masterServiceId, status, hoursFromNow, hoursFromNow,
                tokenHash);
        return bookingId;
    }

    public int links(UUID userId) {
        return count("SELECT count(*) FROM telegram_account_links WHERE user_id = ?", userId);
    }

    public int tokens(UUID userId) {
        return count("SELECT count(*) FROM telegram_account_link_tokens WHERE user_id = ?", userId);
    }

    public Long chatOf(UUID userId) {
        return jdbc.queryForList("SELECT chat_id FROM telegram_account_links WHERE user_id = ?", Long.class, userId)
                .stream().findFirst().orElse(null);
    }

    public int count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Integer.class, args);
    }

    /** The raw start token out of a deep link. */
    public static String rawToken(String url) {
        return url.substring(url.indexOf("?start=") + "?start=".length());
    }
}
