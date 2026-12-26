package com.beautica.appconfig.controller;

import com.beautica.appconfig.dto.AppConfigResponse;
import com.beautica.auth.social.SocialProviderGate;
import com.beautica.config.ClientVersionProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("AppConfigController — socialProviders reflects the provider flags (B672)")
class AppConfigControllerTest {

    private final ClientVersionProperties versions = new ClientVersionProperties(
            new ClientVersionProperties.Android(10, 20, "https://play.google.com/store/apps/details?id=x"), null);
    private final SocialProviderGate gate = mock(SocialProviderGate.class);

    private AppConfigResponse serve(List<String> providers) {
        when(gate.enabledProviderNames()).thenReturn(providers);
        var response = new AppConfigController(versions, gate).getConfig();
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return response.getBody().data();
    }

    @Test
    void should_listGoogle_when_onlyGoogleEnabled() {
        assertThat(serve(List.of("GOOGLE")).socialProviders()).containsExactly("GOOGLE");
    }

    @Test
    void should_listBoth_when_bothEnabled() {
        assertThat(serve(List.of("GOOGLE", "APPLE")).socialProviders()).containsExactly("GOOGLE", "APPLE");
    }

    @Test
    void should_beEmpty_when_noneEnabled() {
        assertThat(serve(List.of()).socialProviders()).isEmpty();
    }

    @Test
    void should_keepAndroidBlockUnchanged_when_providersChange() {
        assertThat(serve(List.of("GOOGLE")).android()).isEqualTo(serve(List.of()).android());
    }
}
