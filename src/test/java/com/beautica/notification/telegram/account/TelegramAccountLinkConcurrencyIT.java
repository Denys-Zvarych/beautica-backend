package com.beautica.notification.telegram.account;

import com.beautica.notification.telegram.link.ClaimResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.RepeatedTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Phase 772 (D22) — racing paths finish without a deadlock or an error. Every call must return, none may throw. */
@DisplayName("Telegram account link — concurrency (phase 772)")
@org.springframework.test.context.TestPropertySource(properties = "app.telegram.account.question=true")
class TelegramAccountLinkConcurrencyIT extends AbstractTelegramAccountIT {

    private static final long CHAT = 7_723_000_001L;
    private static final long OTHER_CHAT = 7_723_000_002L;

    @Autowired private TransactionTemplate transactions;
    @Autowired private com.beautica.user.ClientAccountDeletionService accountDeletion;

    private static void race(Callable<?>... tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.length);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (Callable<?> task : tasks) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return task.call();
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get(20, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /** The phone-change / deletion shape: user row FOR UPDATE, then the account's rows. */
    private Callable<Object> phoneChange(TelegramAccountTestSupport.Client client) {
        return () -> transactions.execute(status -> {
            jdbcTemplate.queryForObject("SELECT id FROM users WHERE id = ? FOR UPDATE", java.util.UUID.class,
                    client.id());
            jdbcTemplate.update("UPDATE users SET phone_number = ? WHERE id = ?",
                    "+38099" + client.phone().substring(6), client.id());
            accountLinks.removeForUser(client.id());
            return null;
        });
    }

    private Callable<Object> shareTask(TelegramAccountTestSupport.Client client, long chat) {
        return () -> accountLinks.proveContact(chat, client.contact(), chat, chat);
    }

    @RepeatedTest(5)
    @DisplayName("share against a phone change: whoever wins, no link to the old number works")
    void should_leaveNoWorkingLink_when_shareRacesPhoneChange() throws Exception {
        var client = data.client();
        assertThat(accountLinks.claim(issueRaw(data.booking(client)), CHAT).result()).isEqualTo(ClaimResult.CLAIMED);

        race(shareTask(client, CHAT), phoneChange(client));

        assertThat(sendRules.works(client.id())).isFalse();
    }

    @RepeatedTest(5)
    @DisplayName("share against /stop and two identical shares never fail")
    void should_notDeadlock_when_shareRacesStopAndAnotherShare() throws Exception {
        var client = data.client();
        accountLinks.claim(issueRaw(data.booking(client)), CHAT);

        race(shareTask(client, CHAT), shareTask(client, CHAT), () -> accountLinks.stopChat(CHAT));

        assertThat(data.links(client.id())).isLessThanOrEqualTo(1);
    }

    @RepeatedTest(5)
    @DisplayName("switch-off in the app against a share, /stop and a phone change")
    void should_notDeadlock_when_switchOffRacesShareStopAndPhoneChange() throws Exception {
        var client = data.client();
        connect(client, data.booking(client), CHAT);
        accountLinks.claim(issueRaw(data.booking(client)), OTHER_CHAT);

        race(() -> accountLinks.switchOff(client.id()), shareTask(client, OTHER_CHAT),
                () -> accountLinks.stopChat(CHAT), phoneChange(client));
        accountLinks.switchOff(client.id());

        assertThat(data.links(client.id())).isZero();
        assertThat(data.tokens(client.id())).isZero();
    }

    @RepeatedTest(5)
    @DisplayName("a switch-off that waits behind a share removes the new link too (state read under the lock)")
    void should_removeTheNewLink_when_switchOffWaitsForTheShare() throws Exception {
        var client = data.client();
        accountLinks.claim(issueRaw(data.booking(client)), CHAT);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<java.util.Optional<Long>> off = transactions.execute(status -> {
                assertThat(share(client, CHAT).result()).isEqualTo(AccountProof.Result.LINKED);
                Future<java.util.Optional<Long>> future = pool.submit(() -> accountLinks.switchOff(client.id()));
                org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(2))
                        .pollInterval(java.time.Duration.ofMillis(20))
                        .until(() -> jdbcTemplate.queryForObject(
                                "SELECT count(*) FROM pg_locks WHERE NOT granted", Integer.class) > 0);
                return future;
            });

            assertThat(off.get(10, TimeUnit.SECONDS)).contains(CHAT);
        } finally {
            pool.shutdownNow();
        }
        assertThat(data.links(client.id())).isZero();
        assertThat(data.tokens(client.id())).isZero();
    }

    @RepeatedTest(5)
    @DisplayName("two accounts swapping chats")
    void should_notDeadlock_when_accountsSwapChats() throws Exception {
        var first = data.client();
        var second = data.client();
        var firstBooking = data.booking(first);
        var secondBooking = data.booking(second);
        connect(first, firstBooking, CHAT);
        connect(second, secondBooking, OTHER_CHAT);
        accountLinks.claim(issueRaw(firstBooking), OTHER_CHAT);
        accountLinks.claim(issueRaw(secondBooking), CHAT);

        race(shareTask(first, OTHER_CHAT), shareTask(second, CHAT));

        assertThat(data.links(first.id()) + data.links(second.id())).isBetween(1, 2);
    }

    @RepeatedTest(5)
    @DisplayName("/stop in a chat of two users against a phone change of one of them")
    void should_notDeadlock_when_stopRacesPhoneChangeInSharedChat() throws Exception {
        var linked = data.client();
        var waiting = data.client();
        connect(linked, data.booking(linked), CHAT);
        accountLinks.claim(issueRaw(data.booking(waiting)), CHAT);

        race(() -> accountLinks.stopChat(CHAT), phoneChange(waiting), phoneChange(linked));

        assertThat(data.links(linked.id())).isZero();
    }

    @RepeatedTest(5)
    @DisplayName("share against the real account deletion: the account and its rows are gone, nothing fails")
    void should_leaveNothing_when_shareRacesAccountDeletion() throws Exception {
        var client = data.client();
        assertThat(accountLinks.claim(issueRaw(data.booking(client)), CHAT).result()).isEqualTo(ClaimResult.CLAIMED);

        race(shareTask(client, CHAT), () -> {
            accountDeletion.deleteOwnAccount(client.id(), null);
            return null;
        });

        assertThat(data.count("SELECT count(*) FROM users WHERE id = ?", client.id())).isZero();
        assertThat(data.links(client.id())).isZero();
        assertThat(data.tokens(client.id())).isZero();
    }

    @RepeatedTest(5)
    @DisplayName("two chats share for one account at once: one working link")
    void should_keepOneLink_when_twoChatsProveOneAccount() throws Exception {
        var client = data.client();
        var booking = data.booking(client);
        accountLinks.claim(issueRaw(booking), CHAT);
        accountLinks.claim(issueRaw(booking), OTHER_CHAT);

        race(shareTask(client, CHAT), shareTask(client, OTHER_CHAT));

        assertThat(data.links(client.id())).isEqualTo(1);
        assertThat(data.chatOf(client.id())).isIn(CHAT, OTHER_CHAT);
        assertThat(sendRules.works(client.id())).isTrue();
    }

    @org.junit.jupiter.api.Test
    @DisplayName("D22: a share waiting for the user row holds no token row yet")
    void should_notHoldTheToken_when_shareWaitsForTheUserRow() throws Exception {
        var client = data.client();
        accountLinks.claim(issueRaw(data.booking(client)), CHAT);

        assertTokenFreeWhileUserLocked(client, shareTask(client, CHAT));

        assertThat(data.links(client.id())).isEqualTo(1);
    }

    @org.junit.jupiter.api.Test
    @DisplayName("D22: a Start waiting for the user row holds no token row yet")
    void should_notHoldTheToken_when_claimWaitsForTheUserRow() throws Exception {
        var client = data.client();
        String raw = issueRaw(data.booking(client));

        assertTokenFreeWhileUserLocked(client, () -> accountLinks.claim(raw, CHAT));

        assertThat(data.count("SELECT count(*) FROM telegram_account_link_tokens WHERE claimed_chat_id = ?", CHAT))
                .isEqualTo(1);
    }

    /** Holds the user row, lets {@code task} run into it, then takes the token row without waiting. */
    private void assertTokenFreeWhileUserLocked(TelegramAccountTestSupport.Client client, Callable<?> task)
            throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> blocked = transactions.execute(status -> {
                jdbcTemplate.queryForObject("SELECT id FROM users WHERE id = ? FOR UPDATE", java.util.UUID.class,
                        client.id());
                Future<?> future = pool.submit(task);
                // pg_locks is a live view, unlike pg_stat_activity inside a transaction.
                org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(2))
                        .pollInterval(java.time.Duration.ofMillis(20))
                        .until(() -> jdbcTemplate.queryForObject(
                                "SELECT count(*) FROM pg_locks WHERE NOT granted", Integer.class) > 0);
                assertThat(jdbcTemplate.queryForList("SELECT user_id FROM telegram_account_link_tokens "
                        + "WHERE user_id = ? FOR UPDATE NOWAIT", client.id())).hasSize(1);
                return future;
            });
            blocked.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    // ── phase 772 D25: the tap ─────────────────────────────────────────────

    private static final String CONFIRM = "Так, надсилати";

    @Autowired private TelegramGuestToAccountOffer offer;
    @Autowired private com.beautica.notification.telegram.webhook.TelegramUpdateHandler updates;
    @Autowired private com.beautica.common.security.PhoneHasher phoneHasher;
    @Autowired private tools.jackson.databind.ObjectMapper json;

    /** A guest link of the client's phone in {@code chat} and a link booking still under that phone. */
    private void guestWithLink(TelegramAccountTestSupport.Client client, long chat) {
        UUID booking = new com.beautica.notification.telegram.link.TelegramLinkTestSupport(jdbcTemplate,
                passwordEncoder).guestBooking(client.phone());
        jdbcTemplate.update("UPDATE bookings SET created_at = NOW() - interval '1 day' WHERE id = ?", booking);
        jdbcTemplate.update("INSERT INTO telegram_links (id, phone_hash, chat_id, status, linked_at, "
                + "status_changed_at, sms_proved_at) VALUES (?, ?, ?, 'ACTIVE', NOW() - interval '1 hour', NOW(), "
                + "NOW() - interval '1 day')",
                UUID.randomUUID(), phoneHasher.hash(client.phone()).hash(), chat);
    }

    private void verified(TelegramAccountTestSupport.Client client) {
        transactions.executeWithoutResult(status -> offer.askAfterCommit(client.id(), com.beautica.auth.Role.CLIENT));
    }

    private TelegramAccountTestSupport.Client asked(long chat) {
        var client = data.client();
        guestWithLink(client, chat);
        verified(client);
        assertThat(openQuestions()).isEqualTo(1);
        return client;
    }

    private int openQuestions() {
        return data.count("SELECT count(*) FROM telegram_account_link_tokens WHERE question_phone_hash IS NOT NULL");
    }

    /** The tap through the handler, so every busy or conflict outcome is a reply, never an exception. */
    private Callable<Object> tap(long chat) {
        return () -> updates.handle(tapUpdate(chat));
    }

    private static com.beautica.notification.telegram.webhook.TelegramUpdate tapUpdate(long chat) {
        return new com.beautica.notification.telegram.webhook.TelegramUpdate(1L,
                new com.beautica.notification.telegram.webhook.TelegramUpdate.Message(
                        new com.beautica.notification.telegram.webhook.TelegramUpdate.Chat(chat, "private"),
                        new com.beautica.notification.telegram.webhook.TelegramUpdate.User(chat), CONFIRM, null),
                null);
    }

    @RepeatedTest(5)
    @DisplayName("two taps at once: one link")
    void should_linkOnce_when_tappedTwiceAtOnce() throws Exception {
        var client = asked(CHAT);

        race(tap(CHAT), tap(CHAT));

        assertThat(data.links(client.id())).isEqualTo(1);
        assertThat(openQuestions()).isZero();
    }

    @RepeatedTest(5)
    @DisplayName("a tap against /stop and the app switch: nothing is left when they come last")
    void should_leaveNoLink_when_tapRacesStopOrSwitchOff() throws Exception {
        var client = asked(CHAT);

        race(tap(CHAT), () -> accountLinks.switchOff(client.id()), () -> accountLinks.stopChat(CHAT));
        accountLinks.stopChat(CHAT);

        assertThat(data.links(client.id())).isZero();
        assertThat(openQuestions()).isZero();
    }

    @RepeatedTest(5)
    @DisplayName("a tap against a phone change: no working link to the old number")
    void should_leaveNoWorkingLink_when_tapRacesPhoneChange() throws Exception {
        var client = asked(CHAT);

        race(tap(CHAT), phoneChange(client));

        assertThat(sendRules.works(client.id())).isFalse();
        assertThat(openQuestions()).isZero();
    }

    @RepeatedTest(5)
    @DisplayName("a tap against the account deletion: nothing is left")
    void should_leaveNothing_when_tapRacesAccountDeletion() throws Exception {
        var client = asked(CHAT);

        race(tap(CHAT), () -> {
            accountDeletion.deleteOwnAccount(client.id(), null);
            return null;
        });

        assertThat(data.links(client.id())).isZero();
        assertThat(data.tokens(client.id())).isZero();
    }

    @RepeatedTest(5)
    @DisplayName("a tap against a settings or website share in another chat: one link, the question gone")
    void should_keepOneLink_when_tapRacesShare() throws Exception {
        var client = asked(CHAT);
        String raw = TelegramAccountTestSupport.rawToken(
                accountLinks.issueForSettings(client.id()).orElseThrow().url());
        assertThat(accountLinks.claim(raw, OTHER_CHAT).result()).isEqualTo(ClaimResult.CLAIMED);

        race(tap(CHAT), shareTask(client, OTHER_CHAT));

        assertThat(data.links(client.id())).isEqualTo(1);
        assertThat(data.chatOf(client.id())).as("the share is the last word").isEqualTo(OTHER_CHAT);
        assertThat(openQuestions()).isZero();
    }

    @RepeatedTest(5)
    @DisplayName("two accounts asking one chat at once: one question, one link")
    void should_keepOneQuestion_when_twoAccountsAskOneChat() throws Exception {
        var first = data.client();
        var second = data.client();
        guestWithLink(first, CHAT);
        guestWithLink(second, CHAT);

        race(() -> {
            verified(first);
            return null;
        }, () -> {
            verified(second);
            return null;
        });
        assertThat(openQuestions()).isEqualTo(1);
        race(tap(CHAT), tap(CHAT));

        assertThat(data.links(first.id()) + data.links(second.id())).isEqualTo(1);
    }

    @org.junit.jupiter.api.Test
    @DisplayName("the user row held: «try again» with both buttons, the question stays")
    void should_answerTryAgain_when_userRowHeld() throws Exception {
        var client = asked(CHAT);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            var reply = transactions.execute(status -> {
                jdbcTemplate.queryForObject("SELECT id FROM users WHERE id = ? FOR UPDATE", UUID.class, client.id());
                try {
                    return pool.submit(() -> updates.handle(tapUpdate(CHAT))).get(10, TimeUnit.SECONDS).orElseThrow();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });

            assertThat(reply.text()).isEqualTo("Не вдалося обробити запит. Спробуйте ще раз за хвилину.");
            assertThat(json.writeValueAsString(reply.replyMarkup()))
                    .contains(CONFIRM).contains("Відписатися від Telegram");
        } finally {
            pool.shutdownNow();
        }
        assertThat(openQuestions()).isEqualTo(1);
    }

    @org.junit.jupiter.api.Test
    @DisplayName("a tap that waits behind a switch-off sees the question gone (read again under the lock)")
    void should_linkNothing_when_tapWaitsForTheSwitchOff() throws Exception {
        var client = asked(CHAT);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            var reply = transactions.execute(status -> {
                jdbcTemplate.queryForObject("SELECT id FROM users WHERE id = ? FOR UPDATE", UUID.class, client.id());
                var future = pool.submit(() -> updates.handle(tapUpdate(CHAT)));
                org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(2))
                        .pollInterval(java.time.Duration.ofMillis(20))
                        .until(() -> jdbcTemplate.queryForObject(
                                "SELECT count(*) FROM pg_locks WHERE NOT granted", Integer.class) > 0);
                accountLinks.switchOff(client.id());
                return future;
            });

            assertThat(reply.get(10, TimeUnit.SECONDS).orElseThrow().text()).startsWith("Це бот");
        } finally {
            pool.shutdownNow();
        }
        assertThat(data.links(client.id())).isZero();
    }

    @RepeatedTest(5)
    @DisplayName("ruling 27: B's share in a chat with A's question against A's switch-off: no deadlock, no question")
    void should_dropTheQuestion_when_otherShareRacesSwitchOff() throws Exception {
        var asked = asked(CHAT);
        var other = data.client();
        assertThat(accountLinks.claim(issueRaw(data.booking(other)), CHAT).result()).isEqualTo(ClaimResult.CLAIMED);

        race(shareTask(other, CHAT), () -> accountLinks.switchOff(asked.id()));

        assertThat(openQuestions()).isZero();
        assertThat(data.links(other.id())).isEqualTo(1);
        assertThat(data.links(asked.id())).isZero();
    }

    @RepeatedTest(5)
    @DisplayName("ruling 27: B's share against A's tap in one chat: no deadlock, B keeps the chat, no question")
    void should_keepOtherLink_when_shareRacesTap() throws Exception {
        var asked = asked(CHAT);
        var other = data.client();
        assertThat(accountLinks.claim(issueRaw(data.booking(other)), CHAT).result()).isEqualTo(ClaimResult.CLAIMED);

        race(shareTask(other, CHAT), tap(CHAT));

        assertThat(openQuestions()).isZero();
        assertThat(data.links(other.id())).isEqualTo(1);
        assertThat(data.links(asked.id())).isZero();
    }

    @org.junit.jupiter.api.Test
    @DisplayName("ruling 27: the share locks the asked account before any token row")
    void should_lockAskedAccountFirst_when_anotherAccountShares() throws Exception {
        var asked = asked(CHAT);
        var other = data.client();
        accountLinks.claim(issueRaw(data.booking(other)), CHAT);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> blocked = transactions.execute(status -> {
                jdbcTemplate.queryForObject("SELECT id FROM users WHERE id = ? FOR UPDATE", UUID.class, asked.id());
                Future<?> future = pool.submit(shareTask(other, CHAT));
                org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(2))
                        .pollInterval(java.time.Duration.ofMillis(20))
                        .until(() -> jdbcTemplate.queryForObject(
                                "SELECT count(*) FROM pg_locks WHERE NOT granted", Integer.class) > 0);
                assertThat(jdbcTemplate.queryForList("SELECT user_id FROM telegram_account_link_tokens "
                        + "WHERE claimed_chat_id = ? FOR UPDATE NOWAIT", CHAT)).hasSize(2);
                return future;
            });
            blocked.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(data.links(other.id())).isEqualTo(1);
    }
}
