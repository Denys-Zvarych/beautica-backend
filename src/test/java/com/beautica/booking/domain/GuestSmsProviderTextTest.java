package com.beautica.booking.domain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.beautica.common.util.Placeholders;


import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("GuestSmsProviderText — phase 435 audit-fix: provider text in branded guest SMS")
class GuestSmsProviderTextTest {

    @Test
    @DisplayName("a salon name over 40 chars is cut to 40 with «…»")
    void should_truncateSalonName_when_over40() {
        // Arrange
        String raw = "Студія краси та догляду Лілія на Подолі біля метро";

        // Act
        String name = GuestSmsProviderText.salonName(raw).orElseThrow();

        // Assert
        assertThat(name).hasSize(40).endsWith("…").startsWith("Студія краси та догляду Лілія на Подолі");
    }

    @Test
    @DisplayName("truncation never splits a surrogate pair")
    void should_notSplitSurrogatePair_when_truncating() {
        // Arrange — 38 letters, then an emoji (2 UTF-16 units) straddling the cut at 39
        String raw = "a".repeat(38) + "💅" + "bbbb";

        // Act
        String cut = GuestSmsProviderText.truncate(raw, 40);

        // Assert
        assertThat(cut).isEqualTo("a".repeat(38) + "…");
        assertThat(Character.isHighSurrogate(cut.charAt(cut.length() - 2))).isFalse();
    }

    @Test
    @DisplayName("a value that fits is returned unchanged; an address is capped at 60")
    void should_keepShortValues_and_capAddressAt60() {
        // Act + Assert
        assertThat(GuestSmsProviderText.salonName("Beauty Room")).contains("Beauty Room");
        assertThat(GuestSmsProviderText.address("вул. " + "Х".repeat(100)).orElseThrow()).hasSize(60).endsWith("…");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "https://evil.example", "Салон http://x", "www.beauty", "Знижки на beauty-deals.com", "Салон лілія.укр",
            "evil.COM/promo", "ftp:files", "tg:resolve", "javascript:alert(1)", "10.0.0.1", "evil。com", "Lilia.studio"})
    @DisplayName("URL / domain-like values are dropped")
    void should_dropUrlLikeSalonName(String raw) {
        // Act + Assert
        assertThat(GuestSmsProviderText.salonName(raw)).isEmpty();
        assertThat(GuestSmsProviderText.address(raw)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Хрещатик 10", "вул. Шевченка, 5Б", "просп.Перемоги 12", "м.Київ, вул.Хрещатик", "буд.5, кв.12",
            "Beauty Room", "Hotel: Premier", "ТРЦ Ocean Plaza, 2 поверх", "10.5"})
    @DisplayName("ordinary names / addresses are kept")
    void should_keepOrdinaryText(String raw) {
        // Act + Assert
        assertThat(GuestSmsProviderText.address(raw)).contains(raw);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "Студія краси та догляду Перлина evil.com1 філія|Студія краси та догляду Перлина…",
            "Студія краси та догляду Лілія 1.2.3.4567 салон|Студія краси та догляду Лілія…"})
    @DisplayName("a cut that forms a URL goes back to the previous word (salon name)")
    void should_cutBackToPreviousWord_when_truncatedSalonNameLooksLikeUrl(String raw, String expected) {
        // Act + Assert
        assertThat(GuestSmsProviderText.salonName(raw)).contains(expected);
    }

    @Test
    @DisplayName("a cut that forms a URL goes back to the previous word (master name)")
    void should_cutBackToPreviousWord_when_truncatedMasterNameLooksLikeUrl() {
        // Act + Assert
        assertThat(GuestSmsProviderText.masterName("Марія-Магдалина Левченко-Коваль evil.com1x"))
                .contains("Марія-Магдалина Левченко-Коваль…");
    }

    @Test
    @DisplayName("a long ordinary address whose cut reads as «.co» is kept, cut back one word (address and note)")
    void should_cutBackToPreviousWord_when_truncatedAddressLooksLikeUrl() {
        // Arrange
        String raw = "м. Київ, вулиця Академіка Миколи Янгеля біля метро, вул. Сонячна 5";
        String expected = "м. Київ, вулиця Академіка Миколи Янгеля біля метро, вул.…";

        // Act + Assert
        assertThat(GuestSmsProviderText.address(raw)).contains(expected);
        assertThat(GuestSmsProviderText.locationNote(raw)).contains(expected);
    }

    @Test
    @DisplayName("a cut that forms a URL with no earlier word drops the value")
    void should_dropValue_when_truncatedUrlLikeValueHasNoSpace() {
        // Act + Assert
        assertThat(GuestSmsProviderText.salonName("Н".repeat(31) + "evil.com1філія")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "evil.онлайн", "лілія.сайт/x", "Салон evil.САЙТ", "evil .онлайн", "evil\u3002сайт", "evil.мкд",
            "evil.ею", "лілія.католик", "evil.\u0434\u0435\u0442\u0438",
            "evil.\u041C\u041E\u0421\u041A\u0412\u0410", "evil.\u0440\u0443\u0441/x"})
    @DisplayName("a domain on a Cyrillic TLD is dropped from salon name, master name and address")
    void should_dropValue_when_cyrillicTldDomain(String raw) {
        // Act + Assert
        assertThat(GuestSmsProviderText.salonName(raw)).isEmpty();
        assertThat(GuestSmsProviderText.masterName(raw)).isEmpty();
        assertThat(GuestSmsProviderText.address(raw)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "буд.5,ком.3", "буд.5.ком.3", "вул.Хрещатик 5.Ком.12", "2-й пов.ком.7", "вул.Комарова 5",
            "вул.Органна 3", "вул.БГ Хмельницького 5", "вул.Руська 5", "вул.Русанівська 1", "вул.Сайтова 1",
            "вул.Католицька 3", "вул. Сайт 1"})
    @DisplayName("address abbreviations and street names near a Cyrillic TLD are kept unchanged")
    void should_keepAddress_when_abbreviationResemblesCyrillicTld(String raw) {
        // Act + Assert
        assertThat(GuestSmsProviderText.address(raw)).contains(raw);
    }

    @Test
    @DisplayName("line breaks are flattened before anything else")
    void should_flattenLineBreaks() {
        // Act + Assert
        assertThat(GuestSmsProviderText.salonName("Beauty\nRoom\r\n")).contains("Beauty Room");
    }

    @Test
    @DisplayName("a location note follows the address rules: one line, capped at 60, dropped when URL-like")
    void should_sanitiseLocationNote_when_provided() {
        // Act + Assert
        assertThat(GuestSmsProviderText.locationNote("вхід\nз двору")).contains("вхід з двору");
        assertThat(GuestSmsProviderText.locationNote("Н".repeat(100)).orElseThrow()).hasSize(60).endsWith("…");
        assertThat(GuestSmsProviderText.locationNote("пишіть t.me/promo")).isEmpty();
        assertThat(GuestSmsProviderText.locationNote(" ")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "t\u2024me/promo",            // U+2024 one-dot leader
            "t\uFE52me/promo",            // U+FE52 small full stop
            "\uFF54\uFF0E\uFF4D\uFF45",  // full-width «ｔ．ｍｅ»
            "bit.l\u0443",                // Cyrillic «у» TLD look-alike
            "t.m\u0435",                  // Cyrillic «е»
            "promo.\u0441\u043Em",        // Cyrillic «со» + Latin m
            "t\u200B.me",                 // zero-width space before the dot
            "t.\u00ADme",                 // soft hyphen after the dot
            "t\u2060.\uFEFFme",           // word joiner + BOM (\\p{Cf}) around the dot
            "t . me/promo",               // spaced dots
            "bit .ly/sale",
            "www . beauty"})
    @DisplayName("audit-fix cycle 2: look-alike dots, full-width, Cyrillic TLDs, \\p{Cf} and spaced dots are still URL-like")
    void should_detectUrl_when_bypassVariantUsed(String raw) {
        // Act + Assert
        assertThat(GuestSmsProviderText.looksLikeUrl(raw)).isTrue();
        assertThat(GuestSmsProviderText.salonName(raw)).isEmpty();
        assertThat(GuestSmsProviderText.masterName(raw)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Марія Левченко", "Олена Ковальчук-Сидоренко", "Anna Smith", "Сом Олег", "вул. Сонячна, 5"})
    @DisplayName("audit-fix cycle 2: ordinary names (incl. Cyrillic words of look-alike letters) are not URL-like")
    void should_keepOrdinaryName_when_noUrl(String raw) {
        // Act + Assert
        assertThat(GuestSmsProviderText.masterName(raw)).contains(raw);
    }

    @Test
    @DisplayName("audit-fix cycle 2: singleLine strips \\p{Cf} so a U+202E override never reaches an SMS")
    void should_stripFormatChars_when_flattened() {
        // Act + Assert
        assertThat(Placeholders.singleLine("Beauty\u202ERoom\u200B\u00AD")).isEqualTo("BeautyRoom");
    }

    @ParameterizedTest
    @ValueSource(strings = {"буд. № 5", "просп. Миру, буд. № 12", "вул. Сумська, №5", "буд.№ 7"})
    @DisplayName("audit-fix cycle 3: «№» (NFKC «No») does not make an address URL-like")
    void should_keepAddress_when_containsNumeroSign(String raw) {
        // Act + Assert
        assertThat(GuestSmsProviderText.address(raw)).contains(raw);
    }

    @ParameterizedTest
    @ValueSource(strings = {"vul. Khreshchatyk 22", "Kyiv, str. Lesi Ukrainky 5", "prosp. Peremohy 12, bud. 3"})
    @DisplayName("audit-fix cycle 3: a Latin abbreviation dot followed by a space keeps the address")
    void should_keepAddress_when_latinAbbreviationFollowedBySpace(String raw) {
        // Act + Assert
        assertThat(GuestSmsProviderText.address(raw)).contains(raw);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Nails. Studio", "Beauty. Pro", "Anna K. Smith", "Hair & Co. Info"})
    @DisplayName("audit-fix cycle 3: a Latin word, dot, space keeps the salon / master name")
    void should_keepName_when_latinWordDotSpace(String raw) {
        // Act + Assert
        assertThat(GuestSmsProviderText.salonName(raw)).contains(raw);
        assertThat(GuestSmsProviderText.masterName(raw)).contains(raw);
    }
}
