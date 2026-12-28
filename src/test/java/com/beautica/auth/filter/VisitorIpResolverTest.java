package com.beautica.auth.filter;

import com.beautica.config.BookingInfoWorkerProperties;
import com.beautica.config.ClientIpProperties;
import com.beautica.support.ClientIpHeaders;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;

/** Phase 382 audit #10 — Worker-forwarded visitor IP, same trust rule as the guest-info rate limit. */
@DisplayName("VisitorIpResolver — CF-Connecting-IP only behind a valid Worker key")
class VisitorIpResolverTest {

    private static final String KEY = "k".repeat(40);

    private static VisitorIpResolver resolver(String key) {
        BookingInfoWorkerProperties props = new BookingInfoWorkerProperties();
        props.setWorkerKey(key);
        return new VisitorIpResolver(props, new ClientIpResolver(ClientIpProperties.trustingForwardedHeaders()));
    }

    private static MockHttpServletRequest request(String workerKey, String cfIp) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("172.16.0.9");
        ClientIpHeaders.set(request, "198.51.100.20");
        if (workerKey != null) {
            request.addHeader("X-Beautica-Worker-Key", workerKey);
        }
        if (cfIp != null) {
            request.addHeader("CF-Connecting-IP", cfIp);
        }
        return request;
    }

    @Test
    @DisplayName("should_useForwardedVisitorIp_when_workerKeyMatches")
    void should_useForwardedVisitorIp_when_workerKeyMatches() {
        assertThat(resolver(KEY).resolve(request(KEY, "203.0.113.7"))).isEqualTo("203.0.113.7");
        assertThat(resolver(KEY).resolve(request(KEY, " 2001:db8::1 "))).isEqualTo("2001:db8::1");
    }

    @Test
    @DisplayName("wrong key or feature off with CF-Connecting-IP → the shared 0.0.0.0")
    void should_useSharedAddress_when_keyWrongMissingOrFeatureOffWithCfHeader() {
        assertThat(resolver(KEY).resolve(request("wrong-key-wrong-key-wrong-key-wrong-key", "203.0.113.7")))
                .isEqualTo("0.0.0.0");
        assertThat(resolver(KEY).resolve(request(null, "203.0.113.7"))).isEqualTo("0.0.0.0");
        assertThat(resolver("").resolve(request(KEY, "203.0.113.7"))).isEqualTo("0.0.0.0");
    }

    @Test
    @DisplayName("valid key with a junk CF-Connecting-IP → the shared 0.0.0.0")
    void should_useSharedAddress_when_forwardedValueIsNotAnIpLiteral() {
        assertThat(resolver(KEY).resolve(request(KEY, "not-an-ip"))).isEqualTo("0.0.0.0");
        assertThat(resolver(KEY).resolve(request(KEY, "evil.example.com"))).isEqualTo("0.0.0.0");
    }

    @Test
    @DisplayName("no CF-Connecting-IP: wrong key or a valid key falls back to X-Real-IP")
    void should_fallBackToRealIp_when_noVisitorHeader() {
        assertThat(resolver(KEY).resolve(request("wrong-key-wrong-key-wrong-key-wrong-key", null)))
                .isEqualTo("198.51.100.20");
        assertThat(resolver(KEY).resolve(request(KEY, null))).isEqualTo("198.51.100.20");
    }

    @Test
    @DisplayName("should_preferBeauticaClientIp_when_workerKeyMatches")
    void should_preferBeauticaClientIp_when_workerKeyMatches() {
        MockHttpServletRequest both = request(KEY, "203.0.113.7");
        both.addHeader("X-Beautica-Client-IP", "198.51.100.77");
        MockHttpServletRequest clientIpOnly = request(KEY, null);
        clientIpOnly.addHeader("X-Beautica-Client-IP", "198.51.100.78");
        MockHttpServletRequest badClientIp = request(KEY, "203.0.113.8");
        badClientIp.addHeader("X-Beautica-Client-IP", "not-an-ip");

        String fromBoth = resolver(KEY).resolve(both);
        String fromClientIpOnly = resolver(KEY).resolve(clientIpOnly);
        String fromBadClientIp = resolver(KEY).resolve(badClientIp);

        assertThat(fromBoth).isEqualTo("198.51.100.77");
        assertThat(fromClientIpOnly).isEqualTo("198.51.100.78");
        assertThat(fromBadClientIp).isEqualTo("203.0.113.8");
    }

    @Test
    @DisplayName("should_ignoreBeauticaClientIp_when_workerKeyMissingOrWrong")
    void should_ignoreBeauticaClientIp_when_workerKeyMissingOrWrong() {
        MockHttpServletRequest noKey = request(null, null);
        noKey.addHeader("X-Beautica-Client-IP", "198.51.100.77");
        MockHttpServletRequest wrongKey = request("wrong-key-wrong-key-wrong-key-wrong-key", null);
        wrongKey.addHeader("X-Beautica-Client-IP", "198.51.100.77");

        String fromNoKey = resolver(KEY).resolve(noKey);
        String fromWrongKey = resolver(KEY).resolve(wrongKey);

        assertThat(fromNoKey).isEqualTo("198.51.100.20");
        assertThat(fromWrongKey).isEqualTo("198.51.100.20");
    }
}
