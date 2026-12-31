package com.beautica.notification.telegram.account;

import com.beautica.auth.Role;
import com.beautica.common.security.PhoneHasher;
import com.beautica.config.TelegramAccountProperties;
import com.beautica.config.TelegramProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** Phase 772 — the switches and account conditions shared by issue, share and the bot question. */
@Component
@RequiredArgsConstructor
class TelegramAccountEligibility {

    private final TelegramProperties properties;
    private final TelegramAccountProperties accountProperties;
    private final PhoneHasher phoneHasher;

    boolean channelOn() {
        return properties.enabled() && !properties.botUsername().isEmpty();
    }

    /** D23 — channel on, the account's role on, not a review account. */
    boolean isAvailableTo(TelegramAccountDirectory.Account account) {
        return channelOn() && account != null && !account.reviewAccount() && accountProperties.allows(account.role());
    }

    /** Active, verified phone, role switched on, not a review account. The channel is not asked here. */
    boolean isEligible(TelegramAccountDirectory.Account account) {
        return account != null && account.active() && account.verifiedPhone() != null && !account.reviewAccount()
                && accountProperties.allows(account.role());
    }

    boolean isClientEligible(TelegramAccountDirectory.Account account) {
        return isEligible(account) && account.role() == Role.CLIENT;
    }

    /** D25 — question setting, channel and role CLIENT all on. */
    boolean questionSwitchedOn() {
        return accountProperties.question() && channelOn() && accountProperties.allows(Role.CLIENT);
    }

    byte[] phoneHash(String phoneE164) {
        return phoneHasher.hash(phoneE164).hash();
    }
}
