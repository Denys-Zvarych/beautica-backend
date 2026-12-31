package com.beautica.user;

import com.beautica.auth.Role;
import com.beautica.notification.telegram.account.TelegramAccountDirectory;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;
import java.util.UUID;

/** Phase 772 — {@link TelegramAccountDirectory} over scalar {@code users} reads (never a cached entity). */
@Component
@RequiredArgsConstructor
class TelegramAccountDirectoryAdapter implements TelegramAccountDirectory {

    private final UserRepository userRepository;

    @Override
    @Transactional(readOnly = true)
    public Optional<Account> find(UUID userId) {
        return userRepository.findTelegramAccountRow(userId).map(TelegramAccountDirectoryAdapter::toAccount);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Account> lock(UUID userId) {
        return userRepository.lockTelegramAccountRow(userId).map(TelegramAccountDirectoryAdapter::toAccount);
    }

    private static Account toAccount(UserRepository.TelegramAccountRow row) {
        return new Account(row.getId(), Role.valueOf(row.getRole()), row.getActive(), row.getVerifiedPhone(),
                row.getReviewAccount());
    }
}
