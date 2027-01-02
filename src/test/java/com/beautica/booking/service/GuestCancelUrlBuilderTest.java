package com.beautica.booking.service;

import com.beautica.booking.domain.GuestCancelToken;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("GuestCancelUrlBuilder — the guest page addresses of a rendered message (phase 772 D30)")
class GuestCancelUrlBuilderTest {

    private static final GuestCancelToken SHORT = GuestCancelToken.valueOf("Ab3dE5gH7jK9mN1p");
    private static final GuestCancelToken LEGACY =
            GuestCancelToken.of(UUID.fromString("0f8fad5b-d9cb-469f-a165-70867728950e"));

    private final GuestCancelUrlBuilder builder = new GuestCancelUrlBuilder("https://beautica.app");

    @ParameterizedTest
    @ValueSource(strings = {"", "\nДякуємо!", ".", ". Чекаємо", " "})
    @DisplayName("round trip with build(): a short and a legacy token, whatever follows the address")
    void should_findToken_when_textFollowsTheAddress(String after) {
        assertThat(GuestCancelUrlBuilder.tokensIn("Скасувати: " + builder.build(SHORT) + after))
                .containsExactly(SHORT);
        assertThat(GuestCancelUrlBuilder.tokensIn("Деталі: " + builder.build(LEGACY) + after))
                .containsExactly(LEGACY);
    }

    @Test
    @DisplayName("two addresses in one text: both, in order")
    void should_findBoth_when_twoAddresses() {
        assertThat(GuestCancelUrlBuilder.tokensIn(builder.build(SHORT) + "\n" + builder.build(LEGACY)))
                .containsExactly(SHORT, LEGACY);
    }

    @Test
    @DisplayName("an address whose token cannot be read: throws, with neither the text nor the token in the message")
    void should_throwWithoutEchoing_when_tokenUnreadable() {
        String token = "abcdefghijklmnopqrst";

        assertThatThrownBy(() -> GuestCancelUrlBuilder.tokensIn("Деталі: https://beautica.app/c/" + token))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Unreadable guest page address")
                .hasNoCause();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Beautica: сьогодні у Вас запис о 10:00", "https://beautica.app/book/studio-lilia",
            "https://beautica.app/r/Ab3dE5gH7jK9mN1p", "https://beautica.app/c/short"})
    @DisplayName("no guest page address (booking page, review invite, too short): empty")
    void should_findNothing_when_noGuestPage(String text) {
        assertThat(GuestCancelUrlBuilder.tokensIn(text)).isEmpty();
    }
}
