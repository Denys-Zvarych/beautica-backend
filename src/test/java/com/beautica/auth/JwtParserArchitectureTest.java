package com.beautica.auth;

import com.beautica.auth.appcheck.AppCheckVerifier;
import com.beautica.auth.phoneotp.GuestTokenProvider;
import com.beautica.auth.social.OidcIdTokenVerifier;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import io.jsonwebtoken.JweHeader;
import io.jsonwebtoken.JwsHeader;
import io.jsonwebtoken.JwtParserBuilder;
import io.jsonwebtoken.Jwts;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B700 — keeps {@code JweRefusedTest} complete: a new parser, a decryption key or unsecured decompression in main
 * code would reopen CVE-2026-142242, so each fails here. A new parser needs a row there first.
 */
@DisplayName("JWT parsers are a closed list with no decryption (B700)")
class JwtParserArchitectureTest {

    private static final Set<String> FORBIDDEN_BUILDER_METHODS =
            Set.of("decryptWith", "unsecuredDecompression", "unsecured", "setSigningKeyResolver");
    private static final Set<String> KNOWN_PARSER_CLASSES = Set.of(
            JwtTokenProvider.class.getName(),
            GuestTokenProvider.class.getName(),
            OidcIdTokenVerifier.class.getName(),
            AppCheckVerifier.class.getName());

    private static JavaClasses mainClasses;

    @BeforeAll
    static void importMainClasses() {
        mainClasses = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("com.beautica");
    }

    @Test
    @DisplayName("Jwts.parser() is called once by each of the four parsers JweRefusedTest covers, and nowhere else")
    void should_findOnlyFourKnownClasses_when_scanningForJwtsParser() {
        Map<String, Long> calls = mainClasses.stream()
                .flatMap(clazz -> clazz.getAccessesFromSelf().stream())
                .filter(access -> access.getTargetOwner().isEquivalentTo(Jwts.class)
                        && access.getName().equals("parser"))
                .collect(Collectors.groupingBy(
                        access -> access.getOriginOwner().getName(), Collectors.counting()));

        assertThat(calls).containsExactlyInAnyOrderEntriesOf(
                KNOWN_PARSER_CLASSES.stream().collect(Collectors.toMap(name -> name, name -> 1L)));
    }

    @Test
    @DisplayName("no parser gets a decryption key, unsecured tokens or unsecured decompression")
    void should_haveNoDecryption_when_mainCodeConfiguresParsers() {
        // Positive control: an empty import or an owner check that never matches would pass the ban below.
        Set<String> keyed = classesCallingBuilder(Set.of("verifyWith", "keyLocator"));
        assertThat(keyed).containsExactlyInAnyOrderElementsOf(KNOWN_PARSER_CLASSES);

        Set<String> users = classesCallingBuilder(FORBIDDEN_BUILDER_METHODS);

        assertThat(users).isEmpty();
    }

    @Test
    @DisplayName("only the two JWKS verifiers use a key locator")
    void should_findKeyLocatorOnlyInJwksVerifiers_when_scanningParsers() {
        Set<String> users = classesCallingBuilder(Set.of("keyLocator"));

        assertThat(users).containsExactlyInAnyOrder(
                OidcIdTokenVerifier.class.getName(), AppCheckVerifier.class.getName());
    }

    @Test
    @DisplayName("no main class refers to JweHeader")
    void should_neverReferToJweHeader_when_mainCodeLocatesKeys() {
        // Positive control: an empty import or a filter that never matches would pass the ban below.
        assertThat(classesDependingOn(JwsHeader.class)).isNotEmpty();

        Set<String> users = classesDependingOn(JweHeader.class);

        assertThat(users).isEmpty();
    }

    private static Set<String> classesDependingOn(Class<?> type) {
        return mainClasses.stream()
                .filter(clazz -> clazz.getDirectDependenciesFromSelf().stream()
                        .anyMatch(dependency -> dependency.getTargetClass().isAssignableTo(type)))
                .map(JavaClass::getName)
                .collect(Collectors.toSet());
    }

    /** Calls and method references alike. */
    private static Set<String> classesCallingBuilder(Set<String> methods) {
        return mainClasses.stream()
                .filter(clazz -> clazz.getAccessesFromSelf().stream()
                        .anyMatch(access -> access.getTargetOwner().isAssignableTo(JwtParserBuilder.class)
                                && methods.contains(access.getName())))
                .map(JavaClass::getName)
                .collect(Collectors.toSet());
    }
}
