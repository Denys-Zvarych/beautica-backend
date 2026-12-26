package com.beautica.config;

import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Raises only Tomcat's per-part header limit. Tomcat 10.1.42+ defaults to 512 bytes, which rejects
 * an upload whose 255-character Cyrillic file name is 510 bytes of UTF-8 before the rest of the
 * headers. The part-count limit stays at Tomcat's default (50). Spring Boot 3.4.5 has no
 * {@code server.tomcat.*} property for either, hence the connector customizer.
 */
@Configuration(proxyBeanMethods = false)
public class TomcatMultipartConfig {

    static final int MAX_PART_HEADER_BYTES = 1024;

    @Bean
    WebServerFactoryCustomizer<TomcatServletWebServerFactory> multipartPartHeaderLimit() {
        return factory -> factory.addConnectorCustomizers(
                connector -> connector.setMaxPartHeaderSize(MAX_PART_HEADER_BYTES));
    }
}
