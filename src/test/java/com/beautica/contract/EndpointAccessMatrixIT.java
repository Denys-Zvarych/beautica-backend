package com.beautica.contract;

import com.beautica.BeauticaApplication;
import com.beautica.auth.JwtTokenProvider;
import com.beautica.auth.Role;
import com.beautica.booking.BookingTestFixtures;
import com.beautica.support.ClientIpHeaders;
import com.beautica.support.NotATimedTest;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.type.classreading.CachingMetadataReaderFactory;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Controller;
import org.springframework.util.ClassUtils;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 703 (D1, D2) — every endpoint the running app maps, asked by anonymous and by each role. The recorded file
 * holds one line per endpoint: {@code open} (the request passed security, whatever the controller would answer),
 * {@code 401}/{@code 403} (refused by the filter chain) or {@code 401@method}/{@code 403@method} (passed the chain,
 * refused by method security). Where the answer changes once the ownership check says yes (D4), the line holds both,
 * e.g. {@code 403@method,owned=open}. After the answers, {@code checks[callers]=…} names the ownership checks asked
 * for those callers ({@code all} when every caller ran the same ones) and what each was given. Ids are random and
 * {@link AccessProbeConfig} stops every request before the controller, so no data changes. Regenerate only with
 * {@code -Dcontract.update=true} (never during an upgrade).
 */
@DisplayName("Phase 703 — access rules of every endpoint are frozen before the Boot upgrades")
class EndpointAccessMatrixIT extends AbstractBaselineSurfaceIT {

    private static final String GOLDEN = "endpoint-access-matrix";
    private static final String ANONYMOUS = "anonymous";
    private static final Pattern VARIABLE = Pattern.compile("\\{[^/]+}|\\*\\*|\\*");

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping handlerMapping;

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private PasswordEncoder passwordEncoder;

    private int probes;
    private final List<String> stubFailures = new ArrayList<>();

    private record Endpoint(HttpMethod method, String pattern, RequestMappingInfo info, String key) {
    }

    @Test
    @DisplayName("should answer every endpoint as recorded when asked by anonymous and every role")
    @NotATimedTest(reason = "about 1,500 requests (every endpoint x six callers): the full coverage is the experiment, "
            + "not latency; each request keeps the 10 s read timeout of TestHttpClients")
    void should_answerAsRecorded_when_everyRoleAsksEveryEndpoint() throws IOException {
        Map<String, String> tokens = tokens();
        Map<String, String> actual = new TreeMap<>();

        for (Endpoint endpoint : endpoints()) {
            List<String> answers = new ArrayList<>();
            Map<String, List<String>> callersByChecks = new LinkedHashMap<>();
            tokens.forEach((caller, token) -> {
                Reply reply = ask(endpoint, token);
                answers.add(caller + "=" + reply.verdict());
                if (!reply.checks().isEmpty()) {
                    callersByChecks.computeIfAbsent(reply.checks(), k -> new ArrayList<>()).add(caller);
                }
            });
            callersByChecks.forEach((checks, callers) -> answers.add("checks["
                    + (callers.size() == tokens.size() ? "all" : String.join(",", callers)) + "]=" + checks));
            String verdicts = String.join(" ", answers);
            assertThat(actual.put(endpoint.key(), verdicts)).as("duplicate key %s", endpoint.key()).isNull();
        }

        String text = actual.entrySet().stream()
                .map(e -> e.getKey() + " | " + e.getValue())
                .collect(Collectors.joining("\n"));
        assertThat(stubFailures).as("security expressions that passed null to authz").isEmpty();
        assertThat(refusedToEveryRole(actual)).as("rows no role can pass, even as the owner").isEmpty();
        assertNoDifference(actual);
        WireGolden.assertMatches(GOLDEN, text);
    }

    @Test
    @DisplayName("should leave only the staging smoke controller unmapped")
    void should_mapEveryController_when_stagingSmokeControllerIsExcepted() throws IOException {
        Set<String> mapped = handlerMapping.getHandlerMethods().values().stream()
                .map(handler -> ClassUtils.getUserClass(handler.getBeanType()).getName())
                .collect(Collectors.toSet());

        Set<String> unmapped = mainControllers();
        unmapped.removeAll(mapped);

        assertThat(unmapped).containsExactly("com.beautica.common.observability.SentrySmokeController");
    }

    /** Read from class metadata: a candidate scanner would skip conditional controllers. */
    private static Set<String> mainControllers() throws IOException {
        String mainClasses = location(BeauticaApplication.class);
        var readers = new CachingMetadataReaderFactory();
        Set<String> controllers = new TreeSet<>();
        for (Resource resource : new PathMatchingResourcePatternResolver()
                .getResources("classpath*:com/beautica/**/*.class")) {
            if (!resource.getURL().toString().startsWith(mainClasses)) {
                continue;
            }
            var metadata = readers.getMetadataReader(resource).getAnnotationMetadata();
            if (metadata.getAnnotations().isPresent(Controller.class)) {
                controllers.add(metadata.getClassName());
            }
        }
        return controllers;
    }

    private static List<String> refusedToEveryRole(Map<String, String> actual) {
        return actual.entrySet().stream()
                .filter(row -> !row.getKey().contains(" /api/v1/internal/"))
                .filter(row -> Arrays.stream(row.getValue().split(" "))
                        .filter(answer -> !answer.startsWith(ANONYMOUS + "="))
                        .noneMatch(answer -> answer.endsWith("=open")))
                .map(row -> row.getKey() + " | " + row.getValue())
                .toList();
    }

    /** Anonymous (no token) first, then one real signed token per role for a real user row. */
    private Map<String, String> tokens() {
        BookingTestFixtures fixtures = new BookingTestFixtures(restTemplate, jdbcTemplate, objectMapper, passwordEncoder);
        UUID salonId = fixtures.createSalon("matrix-salon-owner@beautica.test").salonId();
        Map<String, String> tokens = new LinkedHashMap<>();
        tokens.put(ANONYMOUS, null);
        for (Role role : List.of(Role.CLIENT, Role.SALON_OWNER, Role.SALON_ADMIN, Role.SALON_MASTER,
                Role.INDEPENDENT_MASTER)) {
            String email = "matrix-" + role.name().toLowerCase(java.util.Locale.ROOT) + "@beautica.test";
            boolean staff = role == Role.SALON_ADMIN || role == Role.SALON_MASTER;
            UUID userId = fixtures.createUser(email, role.name(), staff ? salonId : null);
            tokens.put(role.name(), jwtTokenProvider.generateAccessToken(userId, email, role));
        }
        assertThat(tokens.keySet()).as("anonymous plus every role").hasSize(Role.values().length + 1);
        return tokens;
    }

    /** Production controllers only: test-only controllers on the test classpath are not part of the contract. */
    private List<Endpoint> endpoints() {
        String testClasses = location(EndpointAccessMatrixIT.class);
        List<Endpoint> endpoints = new ArrayList<>();
        handlerMapping.getHandlerMethods().forEach((info, handler) -> {
            if (location(handler.getBeanType()).equals(testClasses)) {
                return;
            }
            var methods = info.getMethodsCondition().getMethods();
            for (String pattern : info.getPatternValues()) {
                for (RequestMethod method : methods.isEmpty() ? List.of(RequestMethod.GET) : methods) {
                    String consumes = info.getConsumesCondition().isEmpty() ? ""
                            : " [" + info.getConsumesCondition() + "]";
                    String params = info.getParamsCondition().isEmpty() ? "" : " " + info.getParamsCondition();
                    String produces = info.getProducesCondition().isEmpty() ? ""
                            : " produces " + info.getProducesCondition();
                    endpoints.add(new Endpoint(method.asHttpMethod(), pattern, info,
                            method + " " + pattern + consumes + params + produces));
                }
            }
        });
        assertThat(endpoints).as("endpoints read from the running app").hasSizeGreaterThan(200);
        return endpoints;
    }

    private static String location(Class<?> type) {
        var source = type.getProtectionDomain().getCodeSource();
        return source == null ? "" : source.getLocation().toString();
    }

    private record Reply(String verdict, String checks) {
        private static Reply bare(String verdict) {
            return new Reply(verdict, "");
        }
    }

    private Reply ask(Endpoint endpoint, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.set(AccessProbeConfig.PROBE_HEADER, "1");
        // A new client address per request, so no per-IP bucket can turn an answer into 429.
        ClientIpHeaders.set(headers, "10.70." + (probes / 250) + "." + (probes % 250 + 1));
        probes++;
        if (token != null) {
            headers.setBearerAuth(token);
        }
        var produces = endpoint.info().getProducesCondition().getProducibleMediaTypes();
        if (!produces.isEmpty()) {
            headers.setAccept(List.of(produces.iterator().next()));
        }
        endpoint.info().getHeadersCondition().getExpressions()
                .forEach(header -> headers.set(header.getName(), String.valueOf(header.getValue())));
        byte[] body = null;
        if (endpoint.method() != HttpMethod.GET && endpoint.method() != HttpMethod.HEAD) {
            var consumes = endpoint.info().getConsumesCondition().getConsumableMediaTypes();
            MediaType type = consumes.isEmpty() ? MediaType.APPLICATION_JSON : consumes.iterator().next();
            boolean multipart = "multipart".equals(type.getType());
            headers.set(HttpHeaders.CONTENT_TYPE, multipart ? type + ";boundary=probe" : type.toString());
            body = (multipart ? "--probe\r\nContent-Disposition: form-data; name=\"probe\"\r\n\r\n1\r\n--probe--\r\n"
                    : "{}").getBytes(StandardCharsets.UTF_8);
        }
        String path = VARIABLE.matcher(endpoint.pattern())
                .replaceAll(match -> Matcher.quoteReplacement(UUID.randomUUID().toString()));
        String query = endpoint.info().getParamsCondition().getExpressions().stream()
                .filter(param -> !param.isNegated())
                .map(param -> param.getName() + "=" + (param.getValue() == null ? "1" : param.getValue()))
                .collect(Collectors.joining("&"));
        URI uri = URI.create(restTemplate.getRootUri() + path + (query.isEmpty() ? "" : "?" + query));

        ResponseEntity<byte[]> response =
                restTemplate.exchange(uri, endpoint.method(), new HttpEntity<>(body, headers), byte[].class);

        String verdict = response.getHeaders().getFirst(AccessProbeConfig.VERDICT_HEADER);
        int status = response.getStatusCode().value();
        if (verdict == null) {
            return Reply.bare(status == 401 || status == 403 ? String.valueOf(status) : "unexpected:" + status);
        }
        String route = response.getHeaders().getFirst(AccessProbeConfig.ROUTE_HEADER);
        if (!endpoint.pattern().equals(route)) {
            return Reply.bare("routed-to:" + route);
        }
        String owned = response.getHeaders().getFirst(AccessProbeConfig.OWNED_VERDICT_HEADER);
        if (owned == null || owned.startsWith(AccessProbeConfig.STUB_FAILURE)) {
            stubFailures.add(endpoint.key() + ": " + owned);
        }
        String checks = response.getHeaders().getFirst(AccessProbeConfig.CHECKS_HEADER);
        return new Reply(verdict.equals(owned) ? verdict : verdict + ",owned=" + owned,
                checks == null ? "" : checks);
    }

    /** Names each differing endpoint and caller; the golden comparison afterwards still pins the file byte for byte. */
    private static void assertNoDifference(Map<String, String> actual) throws IOException {
        Path file = Path.of("src/test/resources/contract/boot-upgrade", GOLDEN + ".txt");
        if (Boolean.getBoolean("contract.update") || !Files.exists(file)) {
            return;
        }
        Map<String, String> recorded = new TreeMap<>();
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            int split = line.indexOf(" | ");
            recorded.put(line.substring(0, split), line.substring(split + 3));
        }
        List<String> differences = new ArrayList<>();
        actual.forEach((endpoint, verdicts) -> {
            String expected = recorded.get(endpoint);
            if (expected == null) {
                differences.add("NO RECORDED ROW: " + endpoint + " | " + verdicts);
                return;
            }
            List<String> was = List.of(expected.split(" "));
            List<String> is = List.of(verdicts.split(" "));
            for (int i = 0; i < Math.max(was.size(), is.size()); i++) {
                String before = i < was.size() ? was.get(i) : "nothing";
                String now = i < is.size() ? is.get(i) : "nothing";
                if (!before.equals(now)) {
                    differences.add(endpoint + ": recorded " + before + ", now " + now);
                }
            }
        });
        recorded.keySet().stream().filter(key -> !actual.containsKey(key))
                .forEach(key -> differences.add("RECORDED ENDPOINT IS GONE: " + key));
        assertThat(differences).as("access rules that differ from %s", file).isEmpty();
    }
}
