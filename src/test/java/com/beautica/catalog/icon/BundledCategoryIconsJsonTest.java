package com.beautica.catalog.icon;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.core.exc.StreamReadException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.InputStream;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("BundledCategoryIcons — a broken manifest (phase 710)")
class BundledCategoryIconsJsonTest {

    @Test
    @DisplayName("should name the manifest when it cannot be parsed")
    void should_nameTheManifest_when_jsonIsBroken() {
        ObjectMapper mapper = mock(ObjectMapper.class);
        when(mapper.readValue(any(InputStream.class), any(TypeReference.class)))
                .thenThrow(new StreamReadException(null, "broken"));

        assertThatThrownBy(() -> new BundledCategoryIcons(mapper))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Cannot load the bundled category icon manifest");
    }
}
