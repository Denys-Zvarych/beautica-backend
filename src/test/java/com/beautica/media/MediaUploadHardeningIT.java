package com.beautica.media;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.beautica.common.exception.ImageDimensionsTooLargeException;
import com.beautica.config.TestSecurityConfig;
import com.beautica.media.validation.ImageRejection;
import com.beautica.media.service.R2StorageService;
import com.beautica.service.ServiceTestFixtures;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

/**
 * Phase 615 — the structural gate, pixel cap, metadata strip and malformed-multipart 400, driven over HTTP against
 * ALL 5 upload endpoints (they share {@code MediaService.openAndSniff}). Real Postgres, mocked R2 that records
 * every put (key, stored bytes, length, content type).
 */
@Import(TestSecurityConfig.class)
@DisplayName("Media upload hardening — all 5 upload endpoints (phase 615)")
class MediaUploadHardeningIT extends AbstractMediaIntegrationTest {

    private static final String KEY_SHAPE = "^[a-z0-9/_-]+/\\d+-[0-9a-f-]{36}\\.%s$";

    @Autowired private TestRestTemplate restTemplate;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private PasswordEncoder passwordEncoder;
    @MockitoBean private R2StorageService r2;

    @Override protected TestRestTemplate restTemplate() { return restTemplate; }
    @Override protected ObjectMapper objectMapper() { return objectMapper; }
    @Override protected PasswordEncoder passwordEncoder() { return passwordEncoder; }

    /** {@code bytes} = the first {@code length} bytes of what R2 was handed; {@code arrayLength} = the backing array's size. */
    private record Put(String key, byte[] bytes, long length, String contentType, int arrayLength) {}

    private final List<Put> puts = new CopyOnWriteArrayList<>();
    private String ownerToken;
    private String masterToken;
    private UUID salonId;
    private UUID serviceDefId;
    private ListAppender<ILoggingEvent> logs;

    @BeforeEach
    void seed() throws Exception {
        puts.clear();
        reset(r2);
        when(r2.isEnabled()).thenReturn(true);
        when(r2.buildPublicUrl(anyString())).thenAnswer(inv -> "https://cdn.example/" + inv.getArgument(0));
        doAnswer(inv -> {
            byte[] array = inv.getArgument(1);
            int length = inv.getArgument(2);
            puts.add(new Put(inv.getArgument(0), java.util.Arrays.copyOf(array, length), length,
                    inv.getArgument(3), array.length));
            return null;
        }).when(r2).uploadFile(anyString(), any(byte[].class), org.mockito.ArgumentMatchers.anyInt(), anyString());

        ServiceTestFixtures fixtures = new ServiceTestFixtures(restTemplate, jdbcTemplate, objectMapper, passwordEncoder);
        ownerToken = fixtures.createSalonOwnerAndGetToken("p615-owner-" + System.nanoTime() + "@beautica.test");
        salonId = fixtures.createSalon(ownerToken, "P615 Salon " + System.nanoTime());
        serviceDefId = fixtures.createServiceDefinition(ownerToken, salonId, "Педикюр");
        String masterEmail = "p615-master-" + System.nanoTime() + "@beautica.test";
        UUID masterUser = insertUser(masterEmail, "INDEPENDENT_MASTER", null);
        jdbcTemplate.update("INSERT INTO masters (id, user_id, salon_id, master_type, avg_rating, review_count, "
                + "is_active, created_at, updated_at) VALUES (?, ?, NULL, 'INDEPENDENT_MASTER', 0, 0, true, NOW(), NOW())",
                UUID.randomUUID(), masterUser);
        masterToken = loginAndGetToken(masterEmail);

        logs = new ListAppender<>();
        logs.start();
        ((Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).addAppender(logs);
    }

    @AfterEach
    void detachLogs() {
        ((Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).detachAppender(logs);
    }

    // ----------------------------------------------------------------------------------- endpoints

    private record Target(String url, String token) {}

    private Target target(String endpoint) {
        return switch (endpoint) {
            case "avatar" -> new Target("/api/v1/media/avatar", ownerToken);
            case "master-portfolio" -> new Target("/api/v1/media/portfolio", masterToken);
            case "salon-logo" -> new Target("/api/v1/salons/" + salonId + "/media/logo", ownerToken);
            case "salon-portfolio" -> new Target("/api/v1/salons/" + salonId + "/portfolio", ownerToken);
            case "service-photo" -> new Target("/api/v1/services/" + serviceDefId + "/photo", ownerToken);
            default -> throw new IllegalArgumentException(endpoint);
        };
    }

    static Stream<String> endpoints() {
        return Stream.of("avatar", "master-portfolio", "salon-logo", "salon-portfolio", "service-photo");
    }

    private ResponseEntity<String> post(String endpoint, byte[] bytes, String filename, String partType) {
        Target t = target(endpoint);
        HttpHeaders partHeaders = new HttpHeaders();
        partHeaders.setContentType(MediaType.parseMediaType(partType));
        MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
        body.add("file", new HttpEntity<>(new ByteArrayResource(bytes) {
            @Override public String getFilename() { return filename; }
        }, partHeaders));
        return restTemplate.exchange(t.url(), HttpMethod.POST,
                new HttpEntity<>(body, bearerMultipartHeaders(t.token())), String.class);
    }

    // ----------------------------------------------------------------------------------- rejections

    private static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    /** name, bytes, expected data.code (null = the generic 400). */
    static Stream<Arguments> rejectedFixtures() {
        byte[] jpeg = ImageFixtures.jpeg();
        byte[] truncated = java.util.Arrays.copyOf(jpeg, jpeg.length - 2);
        return Stream.of(
                Arguments.of("polyglot jpeg+html", ImageFixtures.concat(jpeg, ascii("<html><script>1</script>")), null),
                Arguments.of("polyglot png+zip", ImageFixtures.concat(ImageFixtures.png(), ascii("PK\u0003\u0004zip")), null),
                Arguments.of("truncated jpeg", truncated, null),
                Arguments.of("pixel-bomb png", ImageFixtures.png(30000, 30000), "IMAGE_DIMENSIONS_TOO_LARGE"),
                Arguments.of("pixel-bomb webp", ImageFixtures.webpVp8x(0, 16384, 16384), "IMAGE_DIMENSIONS_TOO_LARGE"),
                Arguments.of("html as jpeg", ImageFixtures.concat(new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0},
                        ascii("<html><body>x</body></html>")), null),
                Arguments.of("gif", ascii("GIF89a\u0001\u0000\u0001\u0000\u0000\u0000\u0000;"), null),
                Arguments.of("heic", new byte[] {0, 0, 0, 0x18, 'f', 't', 'y', 'p', 'h', 'e', 'i', 'c', 0, 0, 0, 0}, null),
                Arguments.of("bmp", ascii("BM&\u0000\u0000\u0000\u0000\u0000\u0000\u00006\u0000\u0000\u0000"), null),
                Arguments.of("pdf", ascii("%PDF-1.4\n1 0 obj\n<<>>\nendobj\n%%EOF\n"), null));
    }

    @ParameterizedTest(name = "[{index}] {0} -> {1}")
    @MethodSource("rejectedEndpointFixtureMatrix")
    @DisplayName("every bad fixture (declared image/jpeg) gets 400 on every endpoint and never reaches R2")
    void should_return400AndStoreNothing_when_fixtureIsInvalid(
            String endpoint, String name, byte[] bytes, String expectedCode) throws Exception {
        ResponseEntity<String> resp = post(endpoint, bytes, "photo.jpg", "image/jpeg");

        assertThat(resp.getStatusCode()).as("%s / %s body=%s", endpoint, name, resp.getBody())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        if (expectedCode != null) {
            assertThat(objectMapper.readTree(resp.getBody()).path("data").path("code").asText()).isEqualTo(expectedCode);
        }
        assertThat(puts).as("nothing reaches R2").isEmpty();
    }

    static Stream<Arguments> rejectedEndpointFixtureMatrix() {
        return endpoints().flatMap(e -> rejectedFixtures().map(a ->
                Arguments.of(e, a.get()[0], a.get()[1], a.get()[2])));
    }

    // ----------------------------------------------------------------------------------- stored identity

    @ParameterizedTest
    @MethodSource("endpoints")
    @DisplayName("stored Content-Type and key come from detection, never from the client part type or filename")
    void should_storeDetectedTypeAndServerKey_when_clientLies(String endpoint) {
        byte[] png = ImageFixtures.png();

        ResponseEntity<String> asHtml = post(endpoint, png, "x.html", "text/html");

        assertThat(asHtml.getStatusCode()).as("body=%s", asHtml.getBody()).isIn(HttpStatus.OK, HttpStatus.CREATED);
        Put first = puts.get(0);
        assertThat(first.contentType()).isEqualTo("image/png");
        assertThat(first.key()).matches(KEY_SHAPE.formatted("png")).doesNotContain("html");
        assertThat(first.length()).isEqualTo(first.bytes().length).isEqualTo(png.length);

        byte[] jpeg = ImageFixtures.jpeg();
        ResponseEntity<String> traversal = post(endpoint, jpeg, "../../evil.jpg", "image/png");

        assertThat(traversal.getStatusCode()).as("body=%s", traversal.getBody()).isIn(HttpStatus.OK, HttpStatus.CREATED);
        Put second = puts.get(puts.size() - 1);
        assertThat(second.contentType()).isEqualTo("image/jpeg");
        assertThat(second.key()).matches(KEY_SHAPE.formatted("jpg")).doesNotContain("evil").doesNotContain("..");
        assertThat(second.length()).isEqualTo(second.bytes().length);
    }

    // ----------------------------------------------------------------------------------- strip + identity

    @ParameterizedTest
    @MethodSource("endpoints")
    @DisplayName("a GPS JPEG is stored without EXIF/GPS/XMP/COM; ICC and JFIF kept; stored length == stored bytes")
    void should_storeWithoutExif_when_jpegCarriesGps(String endpoint) {
        ResponseEntity<String> resp = post(endpoint, ImageFixtures.jpegWithGpsMetadata(), "gps.jpg", "image/jpeg");

        assertThat(resp.getStatusCode()).as("body=%s", resp.getBody()).isIn(HttpStatus.OK, HttpStatus.CREATED);
        Put put = puts.get(0);
        String stored = new String(put.bytes(), StandardCharsets.ISO_8859_1);
        assertThat(stored).doesNotContain("Exif").doesNotContain("GPS").doesNotContain("xmpmeta")
                .contains("JFIF").contains("ICC_PROFILE");
        byte[] expectedStripped = ImageFixtures.jpegWithSegments(64, 64, 0xC0, ImageFixtures.iccSegment());
        assertThat(put.length()).as("uploaded length == stripped length").isEqualTo(expectedStripped.length);
        assertThat(put.arrayLength()).as("stripped in place: no second array").isGreaterThan(expectedStripped.length);
        assertThat(put.bytes()).isEqualTo(expectedStripped);
    }

    @ParameterizedTest
    @MethodSource("endpoints")
    @DisplayName("a normal 2048x1536 app JPEG with no metadata is stored byte-identical (SHA-256 equal)")
    void should_storeByteIdentical_when_normalAppJpeg(String endpoint) throws Exception {
        byte[] upload = ImageFixtures.jpegOfSize(300_000, 2048, 1536);

        ResponseEntity<String> resp = post(endpoint, upload, "app.jpg", "image/jpeg");

        assertThat(resp.getStatusCode()).as("body=%s", resp.getBody()).isIn(HttpStatus.OK, HttpStatus.CREATED);
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        assertThat(HexFormat.of().formatHex(sha.digest(puts.get(0).bytes())))
                .isEqualTo(HexFormat.of().formatHex(sha.digest(upload)));
        assertThat(puts.get(0).length()).isEqualTo(upload.length);
    }

    // ----------------------------------------------------------------------------------- phase 615 QA additions

    private ResponseEntity<String> postOk(String endpoint, byte[] bytes) {
        ResponseEntity<String> resp = post(endpoint, bytes, "photo.bin", "application/octet-stream");
        assertThat(resp.getStatusCode()).as("%s body=%s", endpoint, resp.getBody()).isIn(HttpStatus.OK, HttpStatus.CREATED);
        return resp;
    }

    private static byte[] u8(String s) {
        return ascii(s);
    }

    /** MED-42: PNG tEXt, iTXt, eXIf, tIME and unknown ancillary chunks go; iCCP and IDAT stay byte for byte. */
    @ParameterizedTest
    @MethodSource("endpoints")
    @DisplayName("PNG metadata (tEXt, iTXt, eXIf, tIME, unknown ancillary) is stripped from the stored object, iCCP kept")
    void should_storePngWithoutMetadata_when_pngCarriesTextAndExif(String endpoint) {
        byte[] iccp = ImageFixtures.pngChunk("iCCP", u8("icc\0\0profile"));
        byte[] dirty = ImageFixtures.pngWithChunks(64, 64,
                ImageFixtures.pngChunk("tEXt", u8("GPS\0 50.45,30.52")),
                iccp,
                ImageFixtures.pngChunk("iTXt", u8("XML:com.adobe.xmp\0\0\0\0\0<x:xmpmeta/>")),
                ImageFixtures.pngChunk("eXIf", u8("MM\0*GPSLatitude")),
                ImageFixtures.pngChunk("tIME", new byte[7]),
                ImageFixtures.pngChunk("prVt", u8("private")));

        postOk(endpoint, dirty);

        Put put = puts.get(0);
        assertThat(put.contentType()).isEqualTo("image/png");
        assertThat(put.bytes()).isEqualTo(ImageFixtures.pngWithChunks(64, 64, iccp));
        assertThat(put.length()).isEqualTo(put.bytes().length);
    }

    /** MED-42: WebP EXIF + XMP chunks go, the VP8X flags are cleared, the RIFF size is rewritten, ICCP stays. */
    @ParameterizedTest
    @MethodSource("endpoints")
    @DisplayName("WebP EXIF/XMP chunks are stripped, VP8X flags cleared, RIFF size == length - 8, ICCP kept")
    void should_storeWebpWithoutMetadata_when_webpCarriesExifAndXmp(String endpoint) {
        byte[] iccp = ImageFixtures.webpChunk("ICCP", u8("icc-profile"));
        byte[] dirty = ImageFixtures.webpVp8x(0x20 | 0x08 | 0x04, 64, 64,
                iccp,
                ImageFixtures.losslessChunk(64, 64),
                ImageFixtures.webpChunk("EXIF", u8("MM\0*GPSLatitude")),
                ImageFixtures.webpChunk("XMP ", u8("<x:xmpmeta/>")));

        postOk(endpoint, dirty);

        Put put = puts.get(0);
        assertThat(put.contentType()).isEqualTo("image/webp");
        assertThat(put.bytes()).isEqualTo(ImageFixtures.webpVp8x(0x20, 64, 64, iccp, ImageFixtures.losslessChunk(64, 64)));
        long riffSize = (put.bytes()[4] & 0xFFL) | ((put.bytes()[5] & 0xFFL) << 8)
                | ((put.bytes()[6] & 0xFFL) << 16) | ((put.bytes()[7] & 0xFFL) << 24);
        assertThat(riffSize).isEqualTo(put.bytes().length - 8L);
    }

    @ParameterizedTest
    @MethodSource("endpoints")
    @DisplayName("WebP whose EXIF chunk is LAST: R2 is handed length == stripped length and no Exif in array[0, length)")
    void should_handOffStrippedLengthOnly_when_webpEndsWithExifChunk(String endpoint) {
        byte[] clean = ImageFixtures.webpVp8x(0x20, 64, 64, ImageFixtures.losslessChunk(64, 64));
        byte[] dirty = ImageFixtures.webpVp8x(0x20 | 0x08, 64, 64, ImageFixtures.losslessChunk(64, 64),
                ImageFixtures.webpChunk("EXIF", u8("Exif\0\0GPSLatitude")));

        postOk(endpoint, dirty);

        Put put = puts.get(0);
        assertThat(put.length()).as("uploaded length == stripped length").isEqualTo(clean.length);
        assertThat(put.arrayLength()).as("the stripped tail stays past length in the backing array")
                .isEqualTo(dirty.length);
        assertThat(new String(put.bytes(), StandardCharsets.ISO_8859_1)).doesNotContain("Exif");
        assertThat(put.bytes()[4] & 0xFF).isEqualTo((clean.length - 8) & 0xFF);
    }

    /** MED-E11: a direct-API JPEG whose EXIF orientation is not 1 is stored without it (the orientation is lost). */
    @ParameterizedTest
    @MethodSource("endpoints")
    @DisplayName("EXIF orientation is dropped with the APP1 block: stored JPEG has no EXIF and no orientation tag")
    void should_dropOrientation_when_jpegExifRotated(String endpoint) {
        byte[] exifOrientation6 = ImageFixtures.concat(u8("Exif\0\0MM\0*\0\0\0\b\0\1\1\u0012\0\3\0\0\0\1\0\6\0\0"));
        byte[] rotated = ImageFixtures.jpegWithSegments(64, 64, 0xC0, ImageFixtures.jpegSegment(0xE1, exifOrientation6));

        postOk(endpoint, rotated);

        Put put = puts.get(0);
        assertThat(put.bytes()).isEqualTo(ImageFixtures.jpeg(64, 64));
        assertThat(new String(put.bytes(), StandardCharsets.ISO_8859_1)).doesNotContain("Exif");
    }

    static Stream<Arguments> acceptedStillImages() {
        return endpoints().flatMap(e -> Stream.of(
                Arguments.of(e, "jpeg baseline", ImageFixtures.jpeg(), "image/jpeg", "jpg"),
                Arguments.of(e, "jpeg progressive", ImageFixtures.jpegWithSof(64, 64, 0xC2), "image/jpeg", "jpg"),
                Arguments.of(e, "png rgba", ImageFixtures.png(), "image/png", "png"),
                Arguments.of(e, "webp lossy", ImageFixtures.webpLossy(64, 64), "image/webp", "webp"),
                Arguments.of(e, "webp lossless", ImageFixtures.webpLossless(64, 64), "image/webp", "webp"),
                Arguments.of(e, "webp vp8x+alph", ImageFixtures.webpVp8xAlpha(64, 64), "image/webp", "webp")));
    }

    @ParameterizedTest(name = "[{index}] {0} / {1}")
    @MethodSource("acceptedStillImages")
    @DisplayName("every accepted format is stored byte-identical with the detected Content-Type and a server key")
    void should_storeByteIdenticalWithDetectedType_when_cleanStillImage(
            String endpoint, String name, byte[] image, String mime, String ext) {
        postOk(endpoint, image);

        Put put = puts.get(0);
        assertThat(put.bytes()).as(name).isEqualTo(image);
        assertThat(put.contentType()).isEqualTo(mime);
        assertThat(put.key()).matches(KEY_SHAPE.formatted(ext));
    }

    /** MED-41 boundary: 4096x4096 is accepted, 4096x4097 and 4097x10 are 400 IMAGE_DIMENSIONS_TOO_LARGE (JPEG SOF). */
    @ParameterizedTest
    @MethodSource("endpoints")
    @DisplayName("pixel cap boundary over HTTP: 4096x4096 stored, 4096x4097 and 4097x10 get IMAGE_DIMENSIONS_TOO_LARGE")
    void should_enforcePixelCapBoundary_when_jpegAtAndOverLimit(String endpoint) throws Exception {
        byte[] atLimit = ImageFixtures.jpeg(4096, 4096);
        postOk(endpoint, atLimit);
        assertThat(puts).hasSize(1);
        assertThat(puts.get(0).bytes()).isEqualTo(atLimit);

        for (byte[] over : List.of(ImageFixtures.jpeg(4096, 4097), ImageFixtures.jpeg(4097, 10))) {
            ResponseEntity<String> resp = post(endpoint, over, "big.jpg", "image/jpeg");

            assertThat(resp.getStatusCode()).as("body=%s", resp.getBody()).isEqualTo(HttpStatus.BAD_REQUEST);
            JsonNode body = objectMapper.readTree(resp.getBody());
            assertThat(body.path("success").asBoolean()).isFalse();
            assertThat(body.path("data").path("code").asText()).isEqualTo(ImageDimensionsTooLargeException.ERROR_CODE);
            // requestId is a random UUID that can legitimately contain "4096"/"4097"; strip it before the check
            ObjectNode withoutRequestId = body.deepCopy();
            withoutRequestId.remove("requestId");
            assertThat(withoutRequestId.toString()).as("no dimensions echoed").doesNotContain("4097").doesNotContain("4096");
        }
        assertThat(puts).as("only the at-limit image reached R2").hasSize(1);
    }

    /** MED-40: a structural failure is indistinguishable on the wire from the unsupported-type 400 (no oracle). */
    @Test
    @DisplayName("structural failure has the same 400 body as an unsupported type (GIF) and carries no data.code")
    void should_matchUnsupportedTypeBody_when_structureIsBroken() throws Exception {
        ResponseEntity<String> trailing = post("avatar", ImageFixtures.concat(ImageFixtures.jpeg(), u8("tail")), "a.jpg", "image/jpeg");
        ResponseEntity<String> gif = post("avatar", u8("GIF89a\u0001\u0000\u0001\u0000\u0000\u0000\u0000;"), "a.jpg", "image/jpeg");

        assertThat(trailing.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        com.fasterxml.jackson.databind.node.ObjectNode a = (com.fasterxml.jackson.databind.node.ObjectNode) objectMapper.readTree(trailing.getBody());
        com.fasterxml.jackson.databind.node.ObjectNode b = (com.fasterxml.jackson.databind.node.ObjectNode) objectMapper.readTree(gif.getBody());
        assertThat(a.without("requestId").toString()).isEqualTo(b.without("requestId").toString());
        assertThat(objectMapper.readTree(trailing.getBody()).path("data").path("code").isMissingNode()).isTrue();
        assertThat(trailing.getBody()).doesNotContain(ImageRejection.UNSUPPORTED_MESSAGE.substring(0, 20));
    }

    /** MED-42: ICC cap (1 MB total) and the marker allow-list, through the HTTP path. */
    @ParameterizedTest
    @MethodSource("endpoints")
    @DisplayName("ICC profiles over 1 MB total are rejected with 400 and nothing stored; one under the cap is kept")
    void should_rejectOversizedIcc_when_profilesExceedOneMegabyte(String endpoint) {
        byte[] body = new byte[60_000];
        System.arraycopy(u8("ICC_PROFILE\0\1\1"), 0, body, 0, 14);
        byte[] segment = ImageFixtures.jpegSegment(0xE2, body);
        byte[][] many = new byte[18][];
        java.util.Arrays.fill(many, segment);

        ResponseEntity<String> rejected = post(endpoint, ImageFixtures.jpegWithSegments(64, 64, 0xC0, many), "i.jpg", "image/jpeg");

        assertThat(rejected.getStatusCode()).as("body=%s", rejected.getBody()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(puts).isEmpty();

        byte[] withIcc = ImageFixtures.jpegWithSegments(64, 64, 0xC0, segment);
        postOk(endpoint, withIcc);
        assertThat(puts.get(0).bytes()).isEqualTo(withIcc);
    }

    @ParameterizedTest
    @MethodSource("endpoints")
    @DisplayName("JPEG marker allow-list: MPF APP2, JPGn and APP15 are dropped; a reserved marker is 400")
    void should_applyMarkerAllowList_when_jpegHasUnusualSegments(String endpoint) {
        byte[] mpf = ImageFixtures.jpegSegment(0xE2, u8("MPF\0MM\0*"));
        byte[] jpgn = ImageFixtures.jpegSegment(0xF0, u8("vendor"));
        byte[] app15 = ImageFixtures.jpegSegment(0xEF, u8("x"));

        postOk(endpoint, ImageFixtures.jpegWithSegments(64, 64, 0xC0, mpf, jpgn, app15));

        assertThat(puts.get(0).bytes()).isEqualTo(ImageFixtures.jpeg(64, 64));

        ResponseEntity<String> reserved = post(endpoint,
                ImageFixtures.jpegWithSegments(64, 64, 0xC0, ImageFixtures.jpegSegment(0xC8, new byte[] {1, 2, 3})),
                "r.jpg", "image/jpeg");

        assertThat(reserved.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(puts).hasSize(1);
    }

    @ParameterizedTest
    @MethodSource("endpoints")
    @DisplayName("an animated WebP and an APNG are 400 and never stored")
    void should_return400_when_imageIsAnimated(String endpoint) {
        byte[] apng = ImageFixtures.pngWithChunks(64, 64, ImageFixtures.pngChunk("acTL", new byte[8]));
        byte[] animWebp = ImageFixtures.webpVp8x(0x02, 64, 64, ImageFixtures.webpChunk("ANIM", new byte[6]));

        ResponseEntity<String> a = post(endpoint, apng, "a.png", "image/png");
        ResponseEntity<String> b = post(endpoint, animWebp, "a.webp", "image/webp");

        assertThat(a.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(b.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(puts).isEmpty();
    }

    @Test
    @DisplayName("a multipart request without the file part gets 400 and nothing is stored")
    void should_return400_when_filePartIsMissing() {
        MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
        body.add("other", "x");

        ResponseEntity<String> resp = restTemplate.exchange("/api/v1/media/avatar", HttpMethod.POST,
                new HttpEntity<>(body, bearerMultipartHeaders(ownerToken)), String.class);

        assertThat(resp.getStatusCode()).as("body=%s", resp.getBody()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(puts).isEmpty();
    }

    // ----------------------------------------------------------------------------------- multipart

    @Test
    @DisplayName("a truncated multipart body gets 400 MALFORMED_MULTIPART, no stack trace in the body, no ERROR log")
    void should_return400MalformedMultipart_when_bodyIsTruncated() throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(ownerToken);
        headers.set(HttpHeaders.CONTENT_TYPE, "multipart/form-data; boundary=p615boundary");
        String truncated = "--p615boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"a.jpg\"\r\n"
                + "Content-Type: image/jpeg\r\n\r\nabcdef";

        ResponseEntity<String> resp = restTemplate.exchange("/api/v1/media/avatar", HttpMethod.POST,
                new HttpEntity<>(truncated.getBytes(StandardCharsets.ISO_8859_1), headers), String.class);

        assertThat(resp.getStatusCode()).as("body=%s", resp.getBody()).isEqualTo(HttpStatus.BAD_REQUEST);
        JsonNode body = objectMapper.readTree(resp.getBody());
        assertThat(body.path("data").path("code").asText()).isEqualTo("MALFORMED_MULTIPART");
        assertThat(resp.getBody()).doesNotContain("Exception").doesNotContain("\tat ");
        assertThat(logs.list).filteredOn(e -> e.getLevel().isGreaterOrEqual(Level.ERROR))
                .as("no ERROR log for a malformed multipart").isEmpty();
        assertThat(puts).isEmpty();
    }

    @Test
    @DisplayName("an over-size part stays 413 (the more specific handler still wins)")
    void should_return413_when_partExceedsFiveMegabytes() {
        ResponseEntity<String> resp = post("avatar", ImageFixtures.jpegOfSize(FIVE_MB + 1), "big.jpg", "image/jpeg");

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE);
    }
}
