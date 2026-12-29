package com.beautica.config;

import com.beautica.common.exception.GlobalExceptionHandler;
import com.beautica.service.dto.UpdateMasterServiceBandRequest;
import jakarta.validation.Valid;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.validation.autoconfigure.ValidationAutoConfiguration;
import org.springframework.boot.tomcat.autoconfigure.servlet.TomcatServletWebServerAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration;
import org.springframework.boot.servlet.autoconfigure.MultipartAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.boot.tomcat.autoconfigure.TomcatServerProperties;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.util.unit.DataSize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLOutputFactory;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * Guards the dependency patch overrides in {@code build.gradle.kts}. Tomcat and Jackson are probed against a real
 * embedded Tomcat, using the shipped {@code application.yml} multipart limits (MockMvc never parses a multipart body,
 * so it cannot see any of this). Netty, Thymeleaf, Logback, Log4j API, commons-lang3, pgjdbc, Tomcat, Jackson, Guava,
 * protobuf, gRPC and the OpenTelemetry API are also checked by the version actually on the classpath.
 */
@SpringBootTest(
        classes = DependencyCveRegressionTest.App.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("Dependency CVE regressions (embedded Tomcat)")
class DependencyCveRegressionTest {

    private static final String BOUNDARY = "cve-boundary";
    private static final Pattern VERSION = Pattern.compile("(\\d+(?:\\.\\d+){2,3})(?:\\.Final|\\.RELEASE|-jre)?");

    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration({
            TomcatServletWebServerAutoConfiguration.class,
            DispatcherServletAutoConfiguration.class,
            WebMvcAutoConfiguration.class,
            MultipartAutoConfiguration.class,
            JacksonAutoConfiguration.class,
            HttpMessageConvertersAutoConfiguration.class,
            ValidationAutoConfiguration.class
    })
    @Import({JsonConfig.class, GlobalExceptionHandler.class, ProbeController.class})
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

    @Autowired
    private TomcatServerProperties tomcatProperties;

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
    @DisplayName("51 multipart parts are rejected with 413, not as a malformed body (phase 705 D11)")
    void should_return413_when_multipartBodyHasFiftyOneParts() throws Exception {
        String body = field("p", "x").repeat(51) + closing();

        HttpResponse<String> response = send("GET", "/probe/public", multipartType(), body);

        assertThat(response.statusCode()).isEqualTo(413);
        assertThat(response.body())
                .contains("Upload exceeds the maximum allowed size")
                .doesNotContain("MALFORMED_MULTIPART");
    }

    @Test
    @DisplayName("a part whose headers exceed 1024 bytes is rejected with a 4xx")
    void should_rejectWith4xx_when_partHeadersExceedLimit() throws Exception {
        String body = file("a".repeat(1024) + ".pdf") + closing();

        HttpResponse<String> response = send("POST", "/probe/upload", multipartType(), body);

        assertThat(response.statusCode()).isBetween(400, 499);
    }

    @Test
    @DisplayName("the shipped per-part header limit is 1024 bytes")
    void should_bindPartHeaderLimitOf1024Bytes_when_applicationYmlLoaded() {
        assertThat(tomcatProperties.getMaxPartHeaderSize()).isEqualTo(DataSize.ofBytes(1024));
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

    @Test
    @DisplayName("every Netty module on the classpath is at least 4.2.22")
    void should_haveOnlyPatchedNettyModules_when_classpathRead() throws IOException {
        Map<String, String> modules = nettyModuleVersions();

        assertThat(modules).containsKeys("netty-common", "netty-handler", "netty-codec-http", "netty-codec-http2");
        modules.forEach((module, version) -> assertAtLeast(module, version, "4.2.22"));
    }

    /**
     * Module to version, from the version file every Netty jar carries. grpc-netty-shaded ships such a file for its
     * private, relocated Netty copy, which follows firebase-admin's gRPC and no override here, so it is skipped
     * (phase 706, D9).
     */
    private static Map<String, String> nettyModuleVersions() throws IOException {
        Map<String, String> modules = new TreeMap<>();
        for (URL url : Collections.list(DependencyCveRegressionTest.class.getClassLoader()
                .getResources("META-INF/io.netty.versions.properties"))) {
            if (url.getPath().contains("/grpc-netty-shaded")) {
                continue;
            }
            var properties = new Properties();
            try (InputStream in = url.openStream()) {
                properties.load(in);
            }
            properties.stringPropertyNames().stream()
                    .filter(key -> key.endsWith(".version") && !key.startsWith("netty-tcnative"))
                    .forEach(key -> modules.put(key.substring(0, key.length() - ".version".length()),
                            properties.getProperty(key)));
        }
        return modules;
    }

    @Test
    @DisplayName("Thymeleaf on the classpath is at least 3.1.8")
    void should_havePatchedThymeleaf_when_classpathRead() {
        assertAtLeast("thymeleaf", org.thymeleaf.Thymeleaf.getVersion(), "3.1.8");
    }

    @Test
    @DisplayName("thymeleaf-spring6 on the classpath is at least 3.1.8")
    void should_havePatchedThymeleafSpring_when_classpathRead() {
        // Its jar carries no pom.properties; the version is in its manifest.
        String version = org.thymeleaf.spring6.SpringTemplateEngine.class.getPackage().getImplementationVersion();

        assertAtLeast("thymeleaf-spring6", version, "3.1.8");
    }

    @Test
    @DisplayName("log4j-api on the classpath is at least 2.26.1")
    void should_havePatchedLog4jApi_when_classpathRead() throws IOException {
        assertAtLeast("log4j-api", pomVersion("org.apache.logging.log4j", "log4j-api"), "2.26.1");
    }

    @Test
    @DisplayName("commons-lang3 on the classpath is at least 3.21.0")
    void should_havePatchedCommonsLang_when_classpathRead() throws IOException {
        assertAtLeast("commons-lang3", pomVersion("org.apache.commons", "commons-lang3"), "3.21.0");
    }

    @Test
    @DisplayName("logback-core and logback-classic on the classpath are at least 1.6.8")
    void should_havePatchedLogback_when_classpathRead() throws IOException {
        for (String artifact : List.of("logback-core", "logback-classic")) {
            assertAtLeast(artifact, pomVersion("ch.qos.logback", artifact), "1.6.8");
        }
    }

    @Test
    @DisplayName("CVE-2026-42198: pgjdbc on the classpath is at least 42.7.15")
    void should_havePatchedPostgresDriver_when_classpathRead() throws ReflectiveOperationException {
        // Reflection on purpose: the driver is runtimeOnly, and a compile-time constant would be inlined.
        Object version = Class.forName("org.postgresql.util.DriverInfo").getField("DRIVER_VERSION").get(null);

        assertAtLeast("postgresql", String.valueOf(version), "42.7.15");
    }

    /** A library that brings jackson-dataformat-xml would make Spring MVC accept and answer XML (phase 706). */
    @Test
    @DisplayName("an XML request body is a 415: no XML converter is registered")
    void should_return415_when_requestBodyIsXml() throws Exception {
        String body = "<r><priceType>FIXED</priceType><price>100</price></r>";

        HttpResponse<String> response = send("PATCH", "/probe/price", "application/xml", body);

        assertThat(response.statusCode()).isEqualTo(415);
    }

    /** woodstox registers itself as the StAX parser of the whole JVM, S3 answers included (phase 706, D7). */
    @Test
    @DisplayName("the XML parser and writer are the JDK's own")
    void should_useJdkStaxImplementation_when_factoriesAreCreated() {
        String jdk = "com.sun.xml.internal.stream.";

        assertThat(XMLInputFactory.newFactory().getClass().getName()).startsWith(jdk);
        assertThat(XMLOutputFactory.newFactory().getClass().getName()).startsWith(jdk);
    }

    @Test
    @DisplayName("embedded Tomcat on the classpath is at least 11.0.30")
    void should_havePatchedTomcat_when_classpathRead() {
        assertAtLeast("tomcat", org.apache.catalina.util.ServerInfo.getServerNumber(), "11.0.30");
    }

    @Test
    @DisplayName("jackson-core and jackson-databind on the classpath are at least 2.21.10")
    void should_havePatchedJackson_when_classpathRead() throws IOException {
        for (String artifact : List.of("jackson-core", "jackson-databind")) {
            assertAtLeast(artifact, pomVersion("com.fasterxml.jackson.core", artifact), "2.21.10");
        }
    }

    /** The line Boot 4 brings beside Jackson 2 (phase 709). Floor: the version in the bootJar. */
    @Test
    @DisplayName("Jackson 3 core, databind and YAML on the classpath are at least 3.1.9")
    void should_havePatchedJackson3_when_classpathRead() throws IOException {
        for (String artifact : List.of("jackson-core", "jackson-databind")) {
            assertAtLeast(artifact, pomVersion("tools.jackson.core", artifact), "3.1.9");
        }
        assertAtLeast("jackson-dataformat-yaml",
                pomVersion("tools.jackson.dataformat", "jackson-dataformat-yaml"), "3.1.9");
    }

    @Test
    @DisplayName("Dependabot alert 145: Guava on the classpath is at least 33.7.2")
    void should_havePatchedGuava_when_classpathRead() throws IOException {
        assertAtLeast("guava", pomVersion("com.google.guava", "guava"), "33.7.2");
    }

    /** Alert 3 is fixed in 3.25.5, 4.27.5 and 4.28.2; the floor is the one for the 4.x line in use (phase 706, D1). */
    @Test
    @DisplayName("Dependabot alert 3: protobuf-java on the classpath is at least 4.28.2")
    void should_havePatchedProtobuf_when_classpathRead() throws ReflectiveOperationException {
        // Reflection on purpose: compile-time constants would be inlined.
        Class<?> runtime = Class.forName("com.google.protobuf.RuntimeVersion");
        String version = runtime.getField("MAJOR").get(null) + "." + runtime.getField("MINOR").get(null)
                + "." + runtime.getField("PATCH").get(null);

        assertAtLeast("protobuf-java", version, "4.28.2");
    }

    @Test
    @DisplayName("Dependabot alert 19: gRPC, its shaded Netty transport included, is at least 1.75.0")
    void should_havePatchedGrpc_when_classpathRead() throws ClassNotFoundException {
        Map<String, String> classes = Map.of(
                "grpc-api", "io.grpc.ManagedChannel",
                "grpc-netty-shaded", "io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder");

        for (var artifact : classes.entrySet()) {
            // Neither jar carries pom.properties; the version is in its manifest.
            String version = Class.forName(artifact.getValue()).getPackage().getImplementationVersion();
            assertAtLeast(artifact.getKey(), version, "1.75.0");
        }
    }

    /** 1.67.0 is the first release without GHSA-ccrj-gw8r-854m and GHSA-rcgg-9c38-7xpx (phase 706, D3). */
    @Test
    @DisplayName("opentelemetry-api on the classpath is at least 1.67.0")
    void should_havePatchedOpenTelemetry_when_classpathRead() throws IOException {
        String path = "io/opentelemetry/api/version.properties";
        try (InputStream in = DependencyCveRegressionTest.class.getClassLoader().getResourceAsStream(path)) {
            assertThat(in).as("%s on the classpath", path).isNotNull();
            var properties = new Properties();
            properties.load(in);
            assertAtLeast("opentelemetry-api", properties.getProperty("sdk.version"), "1.67.0");
        }
    }

    private static String pomVersion(String group, String artifact) throws IOException {
        String path = "META-INF/maven/" + group + "/" + artifact + "/pom.properties";
        try (InputStream in = DependencyCveRegressionTest.class.getClassLoader().getResourceAsStream(path)) {
            assertThat(in).as("%s on the classpath", path).isNotNull();
            var properties = new Properties();
            properties.load(in);
            return properties.getProperty("version");
        }
    }

    /** Numeric comparison, part by part; an absent or unreadable version fails. */
    private static void assertAtLeast(String library, String actual, String minimum) {
        assertThat(actual).as("readable version of %s", library).isNotNull().matches(VERSION);
        assertThat(Arrays.compare(numbers(actual), numbers(minimum)))
                .as("%s %s must be at least %s", library, actual, minimum)
                .isNotNegative();
    }

    private static int[] numbers(String version) {
        Matcher matcher = VERSION.matcher(version);
        assertThat(matcher.matches()).as("readable version %s", version).isTrue();
        return Arrays.stream(matcher.group(1).split("\\.")).mapToInt(Integer::parseInt).toArray();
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
