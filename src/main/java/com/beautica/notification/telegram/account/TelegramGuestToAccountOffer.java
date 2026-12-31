package com.beautica.notification.telegram.account;

import com.beautica.auth.Role;
import com.beautica.auth.TokenGenerator;
import com.beautica.booking.repository.BookingRepository;
import com.beautica.notification.telegram.TelegramMessenger;
import com.beautica.notification.telegram.TelegramRecipientGoneException;
import com.beautica.notification.telegram.link.TelegramLinkRepository;
import com.beautica.notification.telegram.link.TelegramLinkService;
import com.beautica.notification.telegram.link.TelegramLinkStatus;
import com.beautica.notification.telegram.link.TelegramLinkTokenRepository;
import com.beautica.user.AfterCommitHandOff;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskExecutor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Phase 772 (D25) — the bot question to a guest who now has an account: «send everything about your account here?». It
 * is asked after the phone verification committed, on {@code telegramDetailsExecutor}; only the tap links the account
 * ({@link TelegramAccountLinkService#confirmQuestion}). Best effort: a failure never touches the registration, and
 * there is no retry. Logs carry the result only, never a phone, a chat id or a user id.
 */
@Slf4j
@Component
public class TelegramGuestToAccountOffer {

    /** The tap is a normal text message with exactly this text. */
    public static final String CONFIRM_BUTTON = "Так, надсилати";
    /** The label the bot treats like {@code /stop}. */
    public static final String UNSUBSCRIBE_BUTTON = "Відписатися від Telegram";
    public static final List<String> BUTTONS = List.of(CONFIRM_BUTTON, UNSUBSCRIBE_BUTTON);
    static final String QUESTION = "У вас тепер є акаунт Beautica з цим номером. Надсилати сюди всі сповіщення про "
            + "записи вашого акаунта: і за посиланням, і зроблені в застосунку чи салоном? Це безкоштовно, у "
            + "застосунку вони теж залишаться. Вимкнути можна будь-коли: /stop. Політика: beautica.app/privacy";
    /** Operators resell unused numbers after many months. */
    static final Duration SIM_PROOF_MAX_AGE = Duration.ofDays(90);
    static final Duration QUESTION_TTL = Duration.ofDays(7);

    private final TelegramAccountLinkRepository linkRepository;
    private final TelegramAccountLinkTokenRepository tokenRepository;
    private final TelegramLinkTokenRepository chatLockRepository;
    private final TelegramLinkRepository guestLinkRepository;
    private final TelegramLinkService guestLinkService;
    private final BookingRepository bookingRepository;
    private final TelegramAccountDirectory directory;
    private final TelegramAccountLinkWriter writer;
    private final TelegramAccountEligibility eligibility;
    private final TelegramMessenger messenger;
    private final TaskExecutor executor;
    private final TransactionTemplate ownTransaction;
    private final TokenGenerator tokenGenerator;
    private final Clock clock;

    TelegramGuestToAccountOffer(TelegramAccountLinkRepository linkRepository,
                                TelegramAccountLinkTokenRepository tokenRepository,
                                TelegramLinkTokenRepository chatLockRepository,
                                TelegramLinkRepository guestLinkRepository,
                                TelegramLinkService guestLinkService,
                                BookingRepository bookingRepository,
                                TelegramAccountDirectory directory,
                                TelegramAccountLinkWriter writer,
                                TelegramAccountEligibility eligibility,
                                TelegramMessenger messenger,
                                @Qualifier("telegramDetailsExecutor") TaskExecutor executor,
                                PlatformTransactionManager transactionManager,
                                TokenGenerator tokenGenerator,
                                Clock clock) {
        this.linkRepository = linkRepository;
        this.tokenRepository = tokenRepository;
        this.chatLockRepository = chatLockRepository;
        this.guestLinkRepository = guestLinkRepository;
        this.guestLinkService = guestLinkService;
        this.bookingRepository = bookingRepository;
        this.directory = directory;
        this.writer = writer;
        this.eligibility = eligibility;
        this.messenger = messenger;
        this.executor = executor;
        this.ownTransaction = new TransactionTemplate(transactionManager);
        this.ownTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.tokenGenerator = tokenGenerator;
        this.clock = clock;
    }

    /** One stored question, ready to be sent. */
    private record Question(byte[] tokenHash, long chatId, UUID guestLinkId) {
    }

    /**
     * Call inside the transaction that verified the phone. No task for a provider or while a switch is off. Never
     * throws.
     */
    public void askAfterCommit(UUID userId, Role role) {
        if (role != Role.CLIENT || !eligibility.questionSwitchedOn()) {
            return;
        }
        AfterCommitHandOff.submit(executor, () -> ask(userId), log, "telegram_account_question");
    }

    /** SIM proof at most {@link #SIM_PROOF_MAX_AGE} old; asked when asking and again at the tap. */
    static boolean isProofFresh(Instant provedAt, Instant now) {
        return !provedAt.plus(SIM_PROOF_MAX_AGE).isBefore(now);
    }

    private void ask(UUID userId) {
        try {
            Question question = ownTransaction.execute(status -> store(userId));
            if (question != null) {
                send(question);
            }
        } catch (RuntimeException e) {
            // A unique conflict or a busy row: no question. Class name only.
            log.warn("event=telegram_account_question result=FAILED cause={}", e.getClass().getSimpleName());
        }
    }

    /** Read the guest link, take the locks, then read everything again. {@code null} = not asked. */
    private Question store(UUID userId) {
        TelegramAccountDirectory.Account seen = directory.find(userId).orElse(null);
        if (!eligibility.isClientEligible(seen)) {
            return null;
        }
        TelegramLinkRepository.ChatLink found =
                guestLinkRepository.findChatLinkByPhone(eligibility.phoneHash(seen.verifiedPhone())).orElse(null);
        if (found == null) {
            return null;
        }
        long chatId = found.getChatId();
        chatLockRepository.acquireChatClaimLock(chatId);
        UUID askedBefore = tokenRepository.findQuestionUserId(chatId).orElse(null);
        TelegramAccountDirectory.Account account =
                writer.lockInIdOrder(java.util.Arrays.asList(userId, askedBefore)).get(userId);
        if (!eligibility.isClientEligible(account)) {
            return null;
        }
        return storeLocked(account, chatId);
    }

    private Question storeLocked(TelegramAccountDirectory.Account account, long chatId) {
        byte[] phoneHash = eligibility.phoneHash(account.verifiedPhone());
        TelegramLinkRepository.ChatLink link = guestLinkRepository.findChatLinkByPhone(phoneHash)
                .filter(l -> l.getChatId() == chatId && TelegramLinkStatus.ACTIVE.name().equals(l.getStatus()))
                .orElse(null);
        if (link == null || !isNewestOfChat(link, chatId) || linkRepository.existsById(account.userId())
                || linkRepository.findUserIdByChatId(chatId).isPresent()) {
            return null;
        }
        Instant now = clock.instant();
        Instant provedAt = bookingRepository
                .findSmsProofAt(account.verifiedPhone(), account.userId(), link.getLinkedAt()).orElse(null);
        if (provedAt == null || !isProofFresh(provedAt, now)) {
            return null;
        }
        // The raw value is thrown away: nobody can "Start" a question.
        byte[] tokenHash = TelegramAccountLinkToken.hash(tokenGenerator,
                TelegramAccountLinkService.TOKEN_PREFIX + tokenGenerator.generateToken());
        tokenRepository.deleteQuestions(chatId, account.userId());
        tokenRepository.save(TelegramAccountLinkToken.question(tokenHash, account.userId(), chatId, phoneHash,
                provedAt, now, now.plus(QUESTION_TTL)));
        return new Question(tokenHash, chatId, link.getId());
    }

    private boolean isNewestOfChat(TelegramLinkRepository.ChatLink link, long chatId) {
        return guestLinkRepository.findNewestChatLink(chatId)
                .filter(newest -> newest.getId().equals(link.getId())).isPresent();
    }

    /** Only while the question still exists; a send that fails deletes it. */
    private void send(Question question) {
        if (!inOwnTransaction(() -> tokenRepository.existsById(question.tokenHash()))) {
            return;
        }
        try {
            messenger.sendWaiting(question.chatId(), QUESTION, BUTTONS);
            log.info("event=telegram_account_question result=SENT");
        } catch (TelegramRecipientGoneException gone) {
            delete(question);
            guestLinkService.markBlocked(question.guestLinkId(), question.chatId());
            log.info("event=telegram_account_question result=GONE");
        } catch (RuntimeException e) {
            delete(question);
            log.warn("event=telegram_account_question result=NOT_SENT cause={}", e.getClass().getSimpleName());
        }
    }

    private void delete(Question question) {
        inOwnTransaction(() -> tokenRepository.deleteByTokenHash(question.tokenHash()));
    }

    private <T> T inOwnTransaction(Supplier<T> work) {
        return ownTransaction.execute(status -> work.get());
    }
}
