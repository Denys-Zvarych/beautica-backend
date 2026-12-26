package com.beautica.auth.filter;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

@ExtendWith(OutputCaptureExtension.class)
@DisplayName("social 429 leaves a bucket-only log line (B687, B-E6)")
class SocialRateLimitLogTest {

    @Test
    void should_logBucketNameOnly_when_socialSignInLimited(CapturedOutput output) throws Exception {
        AuthRateLimitFilter filter = AuthRateLimitFilterTestFactory.withBuckets(Map.of());
        MockHttpServletResponse response = null;
        for (int i = 0; i < 40; i++) {
            MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/auth/social/google");
            request.setRemoteAddr("10.9.8.7");
            response = new MockHttpServletResponse();
            filter.doFilter(request, response, new MockFilterChain());
        }

        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(output.getAll().lines().filter(l -> l.contains("rate_limited")))
                .isNotEmpty()
                .allSatisfy(line -> assertThat(line).endsWith("rate_limited bucket=social_signin suppressed=0")
                        .doesNotContain("10.9.8.7"));
    }
}
