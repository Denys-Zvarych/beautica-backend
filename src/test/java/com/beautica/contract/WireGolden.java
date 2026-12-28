package com.beautica.contract;

import org.junit.jupiter.api.extension.AfterTestExecutionCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 702 (D3, D4) — golden files under {@code contract/boot-upgrade}. A missing file fails; files are written only
 * with {@code -Dcontract.update=true}. Frozen across the Boot upgrades: never regenerate them to make B705/B709/B710 green.
 */
final class WireGolden {

    private static final Path DIRECTORY = Path.of("src/test/resources/contract/boot-upgrade");

    private static volatile boolean rewritten;

    private WireGolden() {
    }

    /** A run that wrote goldens compared them with themselves, so it must not be green. */
    static final class FailAfterRewrite implements AfterTestExecutionCallback {
        @Override
        public void afterTestExecution(ExtensionContext context) {
            boolean wrote = rewritten;
            rewritten = false;
            if (wrote) {
                throw new AssertionError("goldens rewritten, rerun without the flag");
            }
        }
    }

    static void assertMatches(String name, String actual) {
        Path file = DIRECTORY.resolve(name + ".txt");
        String text = actual + "\n";
        try {
            if (Boolean.getBoolean("contract.update")) {
                Files.createDirectories(DIRECTORY);
                Files.writeString(file, text, StandardCharsets.UTF_8);
                rewritten = true;
            }
            assertThat(file).as("golden file (written only with -Dcontract.update=true)").exists();
            assertThat(text).as("wire text of %s", name).isEqualTo(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
