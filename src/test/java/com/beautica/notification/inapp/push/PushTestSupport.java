package com.beautica.notification.inapp.push;

import com.beautica.config.FirebaseConfig;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * Shared setup for ITs that run with {@code FIREBASE_ENABLED=true}: {@code implements} it to replace the Firebase sender
 * with a Mockito mock (the context then builds the push beans but never reaches Firebase; {@code @Autowired} the
 * {@link FirebaseConfig.FirebaseSender} to verify sends), and call {@link #registerAndroidDevice} to give a user the
 * active device token that makes a feed write enqueue an {@code INAPP_PUSH} outbox row.
 *
 * <p>An interface, not an {@code @Import}ed configuration: Spring reads {@code @MockitoBean} only from the test class
 * hierarchy (superclasses, enclosing classes, interfaces).
 */
@MockitoBean(types = FirebaseConfig.FirebaseSender.class)
public interface PushTestSupport {

    /** Inserts an active ANDROID device token {@code token} for {@code userId}. */
    static void registerAndroidDevice(JdbcTemplate jdbcTemplate, UUID userId, String token) {
        jdbcTemplate.update("INSERT INTO device_tokens (user_id, token, platform) VALUES (?, ?, 'ANDROID')",
                userId, token);
    }
}
