package com.beautica.notification.telegram;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("TelegramEntityGuard — names are not tappable, ordinary text and our links stay byte-identical")
class TelegramEntityGuardTest {

    /** {@code ~} marks where the word joiner must appear; {@code ^} stands for a zero-width joiner. */
    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
            "@evil_bot; @~evil_bot",
            "Салон #sale; Салон #~sale",
            "/stop; /~stop",
            "Акція $CASH; Акція $~CASH",
            "рядок @; рядок @~",
            "💅.to; 💅.~to",
            "💅.ws/x; 💅.~ws/x",
            "t^.me/evil; t^.~me/evil",
            "салон.ком; салон.~ком"
    })
    @DisplayName("handle, tag, command, cash and bare domains are defused")
    void should_insertWordJoiner_when_textCarriesAnEntity(String text, String expected) {
        assertThat(TelegramEntityGuard.defuse(decode(text))).isEqualTo(decode(expected));
    }

    @ParameterizedTest
    @ValueSource(strings = {"e\u0301.\u0301com", "evil.\u200Bcom", "@\u200Bevil", "a\n@b", "x#"})
    @DisplayName("a combining mark or invisible character around the symbol does not hide it")
    void should_defuse_when_markOrInvisibleCharacterFollows(String text) {
        String defused = TelegramEntityGuard.defuse(text);

        assertThat(defused).contains("\u2060");
        assertThat(defused.replace("\u2060", "")).isEqualTo(text);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Манікюр/педикюр", "24/7", "10/2", "14:30", "27.10.2026", "вул. Хрещатик", "+380 67 123 45 67",
            "Beautica: Ваш запис скасовано.\nМайстер Олена К.",
            "https://beautica.app/c/Ab3dE5gH7jK9mN1p",
            "https://beautica.app/r/Ab3dE5gH7jK9mN1p",
            "https://beautica.app/bookings/00000000-0000-0000-0000-000000000772",
            "http://localhost:3000/bookings/00000000-0000-0000-0000-000000000772",
            "Деталі: http://localhost:3000/c/Ab3dE5gH7jK9mN1p"
    })
    @DisplayName("ordinary text, dates, numbers and our links are unchanged")
    void should_keepTextByteIdentical_when_nothingIsTappable(String text) {
        assertThat(TelegramEntityGuard.defuse(text)).isEqualTo(text);
    }

    private static String decode(String text) {
        return text.replace("~", "\u2060").replace("^", "\u200D");
    }
}
