package com.beautica.auth.filter;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class MaskedIpTest {

    private final MaskedIp masked = new MaskedIp();

    @Test
    @DisplayName("IPv4 loses its last octet")
    void should_maskLastOctet_when_ipv4() {
        assertThat(masked.render("203.0.113.57")).matches("203\\.0\\.113\\.x#[0-9a-f]{6}");
    }

    @Test
    @DisplayName("IPv6 keeps its first 64 bits")
    void should_keepFirst64Bits_when_ipv6() {
        assertThat(masked.render("2001:db8:1:2:aaaa:bbbb:cccc:dddd")).matches("2001:db8:1:2::x#[0-9a-f]{6}");
    }

    @Test
    @DisplayName("IPv4-mapped IPv6 renders as IPv4")
    void should_renderAsIpv4_when_ipv4MappedIpv6() {
        assertThat(masked.render("::ffff:203.0.113.57")).isEqualTo(masked.render("203.0.113.57"));
    }

    @Test
    @DisplayName("a port is replaced by the word port")
    void should_appendLiteralPortWord_when_addressHasPort() {
        assertThat(masked.render("203.0.113.57:8443")).isEqualTo(masked.render("203.0.113.57") + ":port");
        assertThat(masked.render("[2001:db8::1]:8443")).isEqualTo(masked.render("2001:db8::1") + ":port");
    }

    @Test
    @DisplayName("an absent value renders as a dash")
    void should_renderDash_when_absent() {
        assertThat(masked.render(null)).isEqualTo("-");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "", "not-an-ip", "localhost", "example.com:443", "cafe",
            "1111111111111111111111111111111111111111111111",
            "203.0.113.57\r\n\"CLIENT_IP_DIAG n=1", "[not-an-ip]:80"})
    @DisplayName("a non-address renders as its length only")
    void should_printOnlyLength_when_notAnAddress(String value) {
        assertThat(masked.render(value)).isEqualTo("bad(" + value.length() + ")");
        assertThat(masked.isAddress(value)).isFalse();
    }

    @Test
    @DisplayName("the tag tells addresses apart within one /24")
    void should_giveSameTag_when_sameAddress_and_differentTags_when_sameSlash24() {
        assertThat(masked.render("203.0.113.1")).isEqualTo(masked.render("203.0.113.1"));
        assertThat(masked.render("203.0.113.1")).isNotEqualTo(masked.render("203.0.113.2"));
    }

    @Test
    @DisplayName("another instance gives another tag")
    void should_giveDifferentTags_when_twoInstances() {
        assertThat(masked.render("203.0.113.1")).isNotEqualTo(new MaskedIp().render("203.0.113.1"));
    }

    @Test
    @DisplayName("the full address never appears")
    void should_neverContainFullAddress_when_rendered() {
        assertThat(masked.render("203.0.113.57")).doesNotContain("203.0.113.57");
        assertThat(masked.render("2001:db8:1:2:aaaa:bbbb:cccc:dddd")).doesNotContain("aaaa").doesNotContain("dddd");
    }
}
