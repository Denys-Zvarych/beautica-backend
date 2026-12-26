package com.beautica.config;

import com.beautica.common.exception.GlobalExceptionHandler;
import com.beautica.service.dto.UpdateMasterServiceBandRequest;
import jakarta.validation.Valid;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.validation.ValidationAutoConfiguration;
import org.springframework.boot.autoconfigure.web.embedded.EmbeddedWebServerFactoryCustomizerAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.MultipartAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * Guards the dependency patch overrides in {@code build.gradle.kts} (Tomcat, Jackson) against a
 * real embedded Tomcat, using the shipped {@code application.yml} multipart limits. MockMvc never
 * parses a multipart body, so it cannot see any of this.
 */
@SpringBootTest(
        classes = DependencyCveRegressionTest.App.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("Dependency CVE regressions (embedded Tomcat)")
class DependencyCveRegressionTest {

    private static final String BOUNDARY = "cve-boundary";

    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration({
            ServletWebServerFactoryAutoConfiguration.class,
            EmbeddedWebServerFactoryCustomizerAutoConfiguration.class,
            DispatcherServletAutoConfiguration.class,
            WebMvcAutoConfiguration.class,
            MultipartAutoConfiguration.class,
            JacksonAutoConfiguration.class,
            HttpMessageConvertersAutoConfiguration.class,
            ValidationAutoConfiguration.class
    })
    @Import({JsonConfig.class, TomcatMultipartConfig.class, GlobalExceptionHandler.class, ProbeController.class})
    static class App {
    }

    @RestController
    static class ProbeController {

        @GetMapping("/probe/public")
        String open() {
            return "ok";
        }

        @PostMapping("/probe/upload")
        String upload(@RequestPart("attachments") List<MultipartFile> attachments) {
            return String.join("\n", attachments.stream().map(MultipartFile::getOriginalFilename).toList());
        }

        @PatchMapping("/probe/price")
        String price(@Valid @RequestBody UpdateMasterServiceBandRequest request) {
            return "ok";
        }
    }

    @LocalServerPort
    private int port;

    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @Test
    @DisplayName("CVE-2025-48988: 10 000 multipart parts on an anonymous GET are rejected with a 4xx")
    void should_rejectWith4xx_when_multipartBodyHasTenThousandParts() throws Exception {
        String body = field("p", "x").repeat(10_000) + closing();

        HttpResponse<String> response = send("GET", "/probe/public", multipartType(), body);

        assertThat(response.statusCode()).isBetween(400, 499);
    }

    @Test
    @DisplayName("exactly 50 multipart parts, Tomcat's default limit, are accepted")
    void should_return200_when_multipartBodyHasFiftyParts() throws Exception {
        String body = field("p", "x").repeat(50) + closing();

        HttpResponse<String> response = send("GET", "/probe/public", multipartType(), body);

        assertThat(response.statusCode()).isEqualTo(200);
    }

    @Test
    @DisplayName("51 multipart parts are rejected with a 4xx")
    void should_rejectWith4xx_when_multipartBodyHasFiftyOneParts() throws Exception {
        String body = field("p", "x").repeat(51) + closing();

        HttpResponse<String> response = send("GET", "/probe/public", multipartType(), body);

        assertThat(response.statusCode()).isBetween(400, 499);
    }

    @Test
    @DisplayName("a part whose headers exceed 1024 bytes is rejected with a 4xx")
    void should_rejectWith4xx_when_partHeadersExceedLimit() throws Exception {
        String body = file("a".repeat(1024) + ".pdf") + closing();

        HttpResponse<String> response = send("POST", "/probe/upload", multipartType(), body);

        assertThat(response.statusCode()).isBetween(400, 499);
    }

    @Test
    @DisplayName("CVE-2026-89407: a 60 000-digit price string is a 400 within seconds")
    void should_return400Promptly_when_priceIsVeryLongDigitString() throws Exception {
        // Warm-up outside the time limit: first-request initialisation must not eat into it.
        String valid = "{\"priceType\":\"FIXED\",\"price\":\"100\"}";
        assertThat(send("PATCH", "/probe/price", "application/json", valid).statusCode()).isEqualTo(200);
        String body = "{\"price\":\"" + "1".repeat(60_000) + "x\"}";

        HttpResponse<String> response = assertTimeoutPreemptively(Duration.ofSeconds(2),
                () -> send("PATCH", "/probe/price", "application/json", body));

        assertThat(response.statusCode()).isEqualTo(400);
    }

    @Test
    @DisplayName("the largest legitimate upload (request part + 5 files, 255-char Cyrillic names) still parses")
    void should_parseAllFileNames_when_namesAre255CyrillicCharacters() throws Exception {
        String name = "ї".repeat(251) + ".pdf";
        String body = field("request", "x") + file(name).repeat(5) + closing();

        HttpResponse<String> response = send("POST", "/probe/upload", multipartType(), body);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body().split("\n")).hasSize(5).containsOnly(name);
    }

    private HttpResponse<String> send(String method, String path, String contentType, String body)
            throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", contentType)
                .method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static String multipartType() {
        return "multipart/form-data; boundary=" + BOUNDARY;
    }

    private static String field(String name, String value) {
        return "--" + BOUNDARY + "\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n\r\n"
                + value + "\r\n";
    }

    private static String file(String fileName) {
        return "--" + BOUNDARY + "\r\nContent-Disposition: form-data; name=\"attachments\"; filename=\""
                + fileName + "\"\r\nContent-Type: application/pdf\r\n\r\n%PDF\r\n";
    }

    private static String closing() {
        return "--" + BOUNDARY + "--\r\n";
    }
}
