package com.beautica.config;

import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.databind.cfg.DateTimeFeature;
import tools.jackson.databind.json.JsonMapper;
import org.springframework.boot.actuate.endpoint.jackson.EndpointJsonMapper;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.http.converter.autoconfigure.ServerHttpMessageConvertersCustomizer;
import org.springframework.boot.jackson.autoconfigure.JsonFactoryBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.converter.yaml.JacksonYamlHttpMessageConverter;

/**
 * Hardens Jackson's parser against DoS-amplification by capping the size of the
 * primitive tokens it will materialise, <em>before</em> Bean Validation runs.
 *
 * <h2>Mechanism</h2>
 * Spring Boot builds the application {@code JsonMapper} (the one the MVC JSON converter uses) on a
 * {@code JsonFactory} of its own, and applies every {@link JsonFactoryBuilderCustomizer} to that
 * factory. So the constraints installed here hold on the real request-parsing mapper, not a side
 * mapper. They cover that factory only, not other parsers, so {@link #noYamlBodyConverter()} removes
 * the YAML converter Spring MVC would add by itself.
 *
 * @see JsonConstraintsProperties for the cap values and their justification
 */
@Configuration
@EnableConfigurationProperties(JsonConstraintsProperties.class)
public class JsonConfig {

    /**
     * Applies {@link StreamReadConstraints} to the {@code JsonFactory} of the Boot-managed mapper.
     *
     * <p>A JSON string token longer than {@code maxStringLength} causes the parser to
     * throw {@code StreamConstraintsException} during read. Spring MVC wraps that in
     * {@code HttpMessageNotReadableException}, which {@code GlobalExceptionHandler} maps
     * to a generic HTTP 400 — never a 500, and never an OOM.
     */
    @Bean
    public JsonFactoryBuilderCustomizer streamReadConstraintsCustomizer(
            JsonConstraintsProperties properties) {
        StreamReadConstraints constraints = StreamReadConstraints.builder()
                .maxStringLength(properties.getMaxStringLength())
                .maxNestingDepth(properties.getMaxNestingDepth())
                .maxNumberLength(properties.getMaxNumberLength())
                .build();

        return builder -> builder.streamReadConstraints(constraints);
    }

    /**
     * The actuator's mapper, with the Jackson 2 behaviour it had before: fields in declared order, nulls left out,
     * dates as text. Boot's own one is switched off by {@code management.endpoints.jackson.isolated-json-mapper}.
     */
    @Bean
    public EndpointJsonMapper endpointJsonMapper() {
        JsonMapper mapper = JsonMapper.builderWithJackson2Defaults()
                .changeDefaultPropertyInclusion(inclusion -> inclusion
                        .withValueInclusion(JsonInclude.Include.NON_NULL)
                        .withContentInclusion(JsonInclude.Include.NON_NULL))
                .disable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS, DateTimeFeature.WRITE_DURATIONS_AS_TIMESTAMPS)
                .build();
        return () -> mapper;
    }

    /** The API is JSON only; a YAML body would be parsed without the limits above (phase 709). */
    @Bean
    public ServerHttpMessageConvertersCustomizer noYamlBodyConverter() {
        return builder -> builder.configureMessageConvertersList(
                converters -> converters.removeIf(JacksonYamlHttpMessageConverter.class::isInstance));
    }
}
