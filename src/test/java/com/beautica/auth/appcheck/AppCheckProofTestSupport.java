package com.beautica.auth.appcheck;

import com.beautica.common.observability.RefusalAlarm;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.atomic.AtomicReference;

import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

/**
 * Phase 793 — the one place tests set or clear "App Check has worked once": the {@code watch_state} row AND the memory
 * of {@link AppCheckProofs}. The product code has no test switch.
 */
public final class AppCheckProofTestSupport {

    private AppCheckProofTestSupport() {
    }

    /** Table and memory say proven. {@code ok_count} stays 0, so a later real token is still visible as one. */
    public static void prove(JdbcTemplate jdbc, AppCheckProofs proofs) {
        jdbc.update("INSERT INTO watch_state (name, last_ok_at) VALUES (?, now()) ON CONFLICT (name) DO NOTHING",
                RefusalAlarm.PROOF_PREFIX + AppCheckTestTokens.APP_ID);
        proofs.prove(AppCheckTestTokens.APP_ID);
    }

    /** Table and memory say nothing proven. */
    public static void clear(JdbcTemplate jdbc, AppCheckProofs proofs) {
        jdbc.update("DELETE FROM watch_state WHERE name LIKE ?", RefusalAlarm.PROOF_PREFIX + "%");
        forget(proofs);
    }

    /** Memory only: for a caller that already emptied the table. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static void forget(AppCheckProofs proofs) {
        AtomicReference<Enum> memory = (AtomicReference<Enum>) ReflectionTestUtils.getField(proofs, "proof");
        memory.set(Enum.valueOf(memory.get().getDeclaringClass(), "NOT_PROVEN"));
        ((AtomicReference<?>) ReflectionTestUtils.getField(proofs, "unconfirmed")).set(null);
    }

    /** A stand-in for unit tests of the guard. */
    public static AppCheckProofs standIn(boolean proven) {
        AppCheckProofs proofs = mock(AppCheckProofs.class);
        lenient().when(proofs.isProven()).thenReturn(proven);
        return proofs;
    }
}
