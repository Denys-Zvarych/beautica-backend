package com.beautica.common.validation;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("StrongPasswordValidator — unit")
class StrongPasswordValidatorTest {

    private final StrongPasswordValidator validator = new StrongPasswordValidator();

    @Test
    @DisplayName("accepts a strong password within the length bound")
    void should_accept_when_passwordIsStrong() {
        String input = "Str0ngP@ss1!";

        boolean valid = validator.isValid(input, null);

        assertThat(valid).as("password=%s", input).isTrue();
    }

    @Test
    @DisplayName("accepts null so @NotBlank owns the required message (Bean Validation skips null)")
    void should_accept_when_valueIsNull() {
        boolean valid = validator.isValid(null, null);

        assertThat(valid).as("password=%s", (Object) null).isTrue();
    }

    @Test
    @DisplayName("accepts blank so @NotBlank owns the required message")
    void should_accept_when_valueIsBlank() {
        String input = "   ";

        boolean valid = validator.isValid(input, null);

        assertThat(valid).as("password=%s", input).isTrue();
    }

    @Test
    @DisplayName("accepts a password of exactly the minimum length (length is the sole passing dimension)")
    void should_accept_when_passwordExactly8Chars() {
        String input = "Abcdef1g";

        boolean valid = validator.isValid(input, null);

        assertThat(valid).as("password=%s", input).isTrue();
    }

    @Test
    @DisplayName("rejects a password one char below the minimum length (length is the sole failing dimension)")
    void should_reject_when_passwordExactly7Chars() {
        String input = "Abcde1f";

        boolean valid = validator.isValid(input, null);

        assertThat(valid).as("password=%s", input).isFalse();
    }

    @Test
    @DisplayName("accepts 72 ASCII bytes (BCrypt limit) and rejects 73")
    void should_acceptAt72AndRejectAt73_when_asciiBytes() {
        String at72 = "A1" + "a".repeat(70);
        String at73 = "A1" + "a".repeat(71);

        assertThat(validator.isValid(at72, null)).as("72 bytes").isTrue();
        assertThat(validator.isValid(at73, null)).as("73 bytes").isFalse();
    }

    @Test
    @DisplayName("counts UTF-8 bytes, not characters: Cyrillic is 2 bytes per letter (72 accepted, 73 rejected)")
    void should_acceptAt72AndRejectAt73_when_cyrillicBytes() {
        String at72 = "A1" + "б".repeat(35);
        String at73 = at72 + "x";

        assertThat(at72.getBytes(StandardCharsets.UTF_8)).hasSize(72);
        assertThat(validator.isValid(at72, null)).as("72 bytes").isTrue();
        assertThat(validator.isValid(at73, null)).as("73 bytes").isFalse();
    }

    @Test
    @DisplayName("rejects a 4-byte emoji that carries the total over 72 bytes (75 bytes), accepts it at 72 bytes")
    void should_rejectEmojiCrossingLimit_when_bytesExceed72() {
        String crossing = "A1" + "a".repeat(69) + "\uD83D\uDE00";
        String fitting = "A1" + "a".repeat(66) + "\uD83D\uDE00";

        assertThat(crossing.getBytes(StandardCharsets.UTF_8)).hasSize(75);
        assertThat(validator.isValid(crossing, null)).isFalse();
        assertThat(fitting.getBytes(StandardCharsets.UTF_8)).hasSize(72);
        assertThat(validator.isValid(fitting, null)).isTrue();
    }

    @Test
    @DisplayName("rejects a password shorter than the minimum length")
    void should_reject_when_passwordTooShort() {
        String input = "short1!";

        boolean valid = validator.isValid(input, null);

        assertThat(valid).as("password=%s", input).isFalse();
    }

    @Test
    @DisplayName("rejects a password longer than the maximum length (length-only failure: has digit + uppercase)")
    void should_reject_when_passwordTooLong() {
        String tooLong = "A1" + "a".repeat(StrongPasswordValidator.MAX_LENGTH);

        boolean valid = validator.isValid(tooLong, null);

        assertThat(valid).as("password.length=%d", tooLong.length()).isFalse();
    }

    @Test
    @DisplayName("rejects a password with no digit")
    void should_reject_when_passwordHasNoDigit() {
        String input = "Strongpass!";

        boolean valid = validator.isValid(input, null);

        assertThat(valid).as("password=%s", input).isFalse();
    }

    @Test
    @DisplayName("rejects a password with no uppercase letter")
    void should_reject_when_passwordHasNoUppercase() {
        String input = "str0ngp@ss1";

        boolean valid = validator.isValid(input, null);

        assertThat(valid).as("password=%s", input).isFalse();
    }

    @Test
    @DisplayName("rejects a denylisted common password")
    void should_reject_when_passwordIsCommon() {
        String input = "password123";

        boolean valid = validator.isValid(input, null);

        assertThat(valid).as("password=%s", input).isFalse();
    }

    @Test
    @DisplayName("rejects a denylisted common password case-insensitively")
    void should_reject_when_commonPasswordDiffersOnlyInCase() {
        String input = "PassWord123";

        boolean valid = validator.isValid(input, null);

        assertThat(valid).as("password=%s", input).isFalse();
    }

    @Test
    @DisplayName("accepts when the only digit/uppercase sits after a newline (find scans across lines, unlike a .* full-match)")
    void should_accept_when_digitAndUppercaseAppearOnlyAfterNewline() {
        // Both the uppercase letter and the digit live on the line *after* the embedded
        // newline. A presence check that anchors to a non-DOTALL ".*X.*" full-match would
        // reject this (the '.' run cannot cross '\n'); Matcher.find() on a bare [0-9]/[A-Z]
        // class scans the whole string and accepts it. Pins the documented find() contract.
        String input = "abcdefg\nH1";

        boolean valid = validator.isValid(input, null);

        assertThat(valid).as("password=%s", input).isTrue();
    }
}
