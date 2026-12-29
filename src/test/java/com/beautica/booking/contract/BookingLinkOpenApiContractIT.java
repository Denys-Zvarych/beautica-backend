package com.beautica.booking.contract;

import com.beautica.AbstractIntegrationTest;
import com.beautica.support.SpringDocWarmup;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springdoc.webmvc.api.OpenApiWebMvcResource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 375 — the {@code GET /booking-links/mine} contract mobile 413 generates its client from.
 * Asserts the shape only; never commit a spec dumped from a test context. Same property set as the
 * sibling api-docs contract ITs so the cached Spring context is reused.
 */
@TestPropertySource(properties = {
        "springdoc.api-docs.enabled=true",
        "springdoc.api-docs.path=/api-docs"
})
@DisplayName("/api-docs — phase 375 booking-links contract")
class BookingLinkOpenApiContractIT extends AbstractIntegrationTest {

    @Autowired private TestRestTemplate restTemplate;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private OpenApiWebMvcResource openApiResource;

    private JsonNode spec() throws Exception {
        SpringDocWarmup.warm(openApiResource);
        ResponseEntity<String> response = restTemplate.getForEntity("/api-docs", String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return objectMapper.readTree(response.getBody());
    }

    private static List<String> texts(JsonNode array) {
        List<String> out = new ArrayList<>();
        array.forEach(n -> out.add(n.asText()));
        return out;
    }

    @Test
    @DisplayName("/api-docs exposes /booking-links/mine with required fields, nullable salonId and MASTER/SALON kind enum")
    void should_exposeBookingLinksSchemas_when_specRendered() throws Exception {
        JsonNode spec = spec();
        JsonNode schemas = spec.path("components").path("schemas");

        assertThat(spec.path("paths").has("/api/v1/booking-links/mine")).isTrue();
        assertThat(texts(schemas.path("BookingLinksResponse").path("required")))
                .containsExactlyInAnyOrder("shareEnabled", "links");
        JsonNode link = schemas.path("BookingLinkResponse");
        assertThat(texts(link.path("required")))
                .containsExactlyInAnyOrder("kind", "status", "slug", "url", "displayName", "bookable");
        assertThat(texts(link.path("properties").path("salonId").path("type")))
                .containsExactlyInAnyOrder("string", "null");
        assertThat(texts(link.path("properties").path("kind").path("enum")))
                .containsExactlyInAnyOrder("MASTER", "SALON");
    }

    @Test
    @DisplayName("phase 376: /booking-links/mine operation documents SALON links for owner/admin, the /book/s/{slug} URL and the 409 lock timeout")
    void should_documentSalonLinks_when_specRendered() throws Exception {
        JsonNode spec = spec();
        JsonNode get = spec.path("paths").path("/api/v1/booking-links/mine").path("get");
        String description = get.path("description").asText();
        String tagDescription = "";
        for (JsonNode tag : spec.path("tags")) {
            if ("Booking links".equals(tag.path("name").asText())) {
                tagDescription = tag.path("description").asText();
            }
        }

        assertThat(description)
                .as("mobile 413/414 read the role matrix from this text, actual=%s", description)
                .contains("SALON_OWNER", "SALON_ADMIN", "SALON link", "https://beautica.app/book/s/{slug}");
        assertThat(description)
                .as("2026-10-20: owner gets SALON links only, actual=%s", description)
                .contains("SALON_OWNER gets ONLY SALON links", "no personal MASTER link")
                .doesNotContain("SALON_OWNER get their own MASTER link", "INDEPENDENT_MASTER and SALON_OWNER");
        assertThat(spec.path("components").path("schemas").path("BookingLinkResponse").path("description").asText())
                .as("record-level schema doc")
                .contains("MASTER: INDEPENDENT_MASTER only", "no MASTER link");
        assertThat(tagDescription).as("tag, actual=%s", tagDescription).contains("beautica.app/book/s/{slug}");
        assertThat(get.path("responses").has("409")).as("lock-timeout 409 documented").isTrue();
        assertThat(spec.path("components").path("schemas").path("BookingLinkResponse")
                .path("properties").path("url").path("description").asText())
                .contains("/book/s/{slug}");
    }

    @Test
    @DisplayName("phase 377: /api-docs exposes GET /book/s/{slug}/info with the salon page schema and no private fields")
    void should_exposeSalonBookingPage_when_specRendered() throws Exception {
        JsonNode spec = spec();
        JsonNode schemas = spec.path("components").path("schemas");

        assertThat(spec.path("paths").path("/api/v1/book/s/{slug}/info").has("get")).isTrue();
        JsonNode page = schemas.path("SalonBookingSlugInfoResponse");
        List<String> pageFields = new ArrayList<>();
        page.path("properties").propertyNames().iterator().forEachRemaining(pageFields::add);
        assertThat(pageFields).containsExactlyInAnyOrder(
                "salonId", "name", "city", "avatarUrl", "coverImageUrl", "avgRating", "reviewCount",
                "bookable", "masters", "region", "street", "buildingNo", "updatedAt", "description", "locationNote",
                "portfolio", "serviceCategories", "ratingDistribution", "latestReviews", "serviceCoverage");
        assertThat(texts(page.path("required")))
                .containsExactlyInAnyOrder("salonId", "name", "reviewCount", "bookable", "masters", "updatedAt",
                        "portfolio", "serviceCategories", "ratingDistribution", "latestReviews", "serviceCoverage");
        for (String nullable : List.of("region", "street", "buildingNo", "description", "locationNote")) {
            assertThat(texts(page.path("properties").path(nullable).path("type")))
                    .as(nullable).containsExactlyInAnyOrder("string", "null");
        }
        assertThat(texts(page.path("properties").path("avgRating").path("type")))
                .containsExactlyInAnyOrder("number", "null");
        JsonNode master = schemas.path("SalonBookingSlugMasterItem");
        List<String> masterFields = new ArrayList<>();
        master.path("properties").propertyNames().iterator().forEachRemaining(masterFields::add);
        assertThat(masterFields).containsExactlyInAnyOrder("masterSlug", "name", "avatarUrl", "professionalTitle",
                "avgRating", "reviewCount", "masterId");
        // Phase 391 D3: masterSlug is nullable (slug-less masters are listed); masterId is the required key.
        assertThat(texts(master.path("required"))).containsExactlyInAnyOrder("masterId", "name", "reviewCount");
        assertThat(texts(master.path("properties").path("masterSlug").path("type")))
                .containsExactlyInAnyOrder("string", "null");
        JsonNode coverage = schemas.path("SalonServiceCoverage");
        assertThat(texts(coverage.path("required"))).containsExactlyInAnyOrder("serviceId", "masters");
        JsonNode ref = schemas.path("SalonServiceMasterRef");
        List<String> refFields = new ArrayList<>();
        ref.path("properties").propertyNames().iterator().forEachRemaining(refFields::add);
        assertThat(refFields).containsExactlyInAnyOrder("masterId", "masterServiceId", "durationMinutes");
        assertThat(texts(ref.path("required"))).containsExactlyInAnyOrder("masterId", "masterServiceId", "durationMinutes");
        assertThat(texts(master.path("properties").path("avgRating").path("type")))
                .containsExactlyInAnyOrder("number", "null");
    }

    @Test
    @DisplayName("phase 380: /api-docs exposes the enriched master page with required/nullable markers per field")
    void should_exposeEnrichedMasterPage_when_specRendered() throws Exception {
        JsonNode schemas = spec().path("components").path("schemas");

        JsonNode page = schemas.path("BookingSlugInfoResponse");
        List<String> fields = new ArrayList<>();
        page.path("properties").propertyNames().iterator().forEachRemaining(fields::add);
        assertThat(fields).containsExactlyInAnyOrder(
                "masterName", "avatarUrl", "bio", "services", "masterId", "masterType", "professionalTitle", "city",
                "region", "salon", "avgRating", "reviewCount", "categories", "portfolio", "latestReviews",
                "bookable", "updatedAt", "ratingDistribution", "street", "buildingNo", "locationNote");
        assertThat(texts(page.path("required"))).containsExactlyInAnyOrder(
                "masterName", "services", "masterId", "masterType", "reviewCount", "categories", "portfolio",
                "latestReviews", "bookable", "updatedAt", "ratingDistribution");
        for (String nullable : List.of("avatarUrl", "bio", "professionalTitle", "city", "region", "avgRating",
                "street", "buildingNo", "locationNote")) {
            assertThat(texts(page.path("properties").path(nullable).path("type")))
                    .as(nullable).contains("null");
        }
        JsonNode salonRef = schemas.path("BookingSlugSalonRef");
        assertThat(texts(salonRef.path("required"))).containsExactlyInAnyOrder("name");
        assertThat(texts(salonRef.path("properties").path("bookingSlug").path("type")))
                .containsExactlyInAnyOrder("string", "null");
        assertThat(texts(schemas.path("CategoryRef").path("required"))).containsExactlyInAnyOrder("id", "name", "key");
        assertThat(schemas.path("ServiceSummaryDto").path("properties").has("category")).isTrue();
        assertThat(spec().path("paths").path("/api/v1/book/{slug}/reviews").has("get"))
                .as("phase 383 reviews route in the spec").isTrue();
        JsonNode reviewsParams = spec().path("paths").path("/api/v1/book/{slug}/reviews").path("get").path("parameters");
        List<String> paramNames = new ArrayList<>();
        reviewsParams.forEach(p -> paramNames.add(p.path("name").asText()));
        assertThat(paramNames).contains("slug", "sort");
        JsonNode salonReviews = spec().path("paths").path("/api/v1/book/s/{slug}/reviews").path("get");
        assertThat(salonReviews.isMissingNode()).as("phase 384 salon reviews route in the spec").isFalse();
    }

    @Test
    @DisplayName("phase 385: the guest booking request documents the optional clientComment (maxLength 1000, not required)")
    void should_exposeOptionalClientComment_when_specRendered() throws Exception {
        JsonNode request = spec().path("components").path("schemas").path("GuestBookingRequest");

        assertThat(request.path("properties").has("clientComment")).isTrue();
        assertThat(request.path("properties").path("clientComment").path("maxLength").asInt()).isEqualTo(1000);
        assertThat(texts(request.path("required"))).doesNotContain("clientComment");
    }

    @Test
    @DisplayName("GST-80/CLI-D08: BookingDetailResponse.guestPhone is a retired nullable string documented as always null")
    void should_documentGuestPhoneAsAlwaysNull_when_specRendered() throws Exception {
        JsonNode guestPhone = spec().path("components").path("schemas").path("BookingDetailResponse")
                .path("properties").path("guestPhone");

        assertThat(guestPhone.isMissingNode()).isFalse();
        assertThat(texts(guestPhone.path("type"))).containsExactlyInAnyOrder("string", "null");
        assertThat(guestPhone.path("description").asText())
                .contains("ALWAYS null").contains("GST-80").contains("CLI-D08");
        assertThat(texts(spec().path("components").path("schemas").path("BookingDetailResponse").path("required")))
                .doesNotContain("guestPhone");
    }

    @Test
    @DisplayName("phase 378: four regenerate/revoke operations, status enum, nullable slug/url, nullable currentSlug body, 409/429 documented")
    void should_exposeRegenerateRevokeOperations_when_specRendered() throws Exception {
        JsonNode spec = spec();
        JsonNode paths = spec.path("paths");
        JsonNode schemas = spec.path("components").path("schemas");

        assertThat(paths.path("/api/v1/booking-links/master/regenerate").has("post")).isTrue();
        assertThat(paths.path("/api/v1/booking-links/master").has("delete")).isTrue();
        assertThat(paths.path("/api/v1/booking-links/salons/{salonId}/regenerate").has("post")).isTrue();
        assertThat(paths.path("/api/v1/booking-links/salons/{salonId}").has("delete")).isTrue();
        JsonNode regenerate = paths.path("/api/v1/booking-links/master/regenerate").path("post");
        assertThat(texts(fieldNames(regenerate.path("responses"))))
                .contains("200", "400", "401", "403", "404", "409", "429");
        JsonNode link = schemas.path("BookingLinkResponse");
        assertThat(texts(link.path("properties").path("status").path("enum"))).containsExactlyInAnyOrder("ACTIVE", "REVOKED");
        for (String nullable : List.of("slug", "url")) {
            assertThat(texts(link.path("properties").path(nullable).path("type")))
                    .as(nullable).containsExactlyInAnyOrder("string", "null");
        }
        JsonNode request = schemas.path("BookingLinkMutationRequest");
        assertThat(texts(request.path("properties").path("currentSlug").path("type"))).contains("null");
        assertThat(texts(request.path("required"))).doesNotContain("currentSlug");
    }

    private static JsonNode fieldNames(JsonNode node) {
        tools.jackson.databind.node.ArrayNode names = tools.jackson.databind.json.JsonMapper.builderWithJackson2Defaults().build().createArrayNode();
        node.propertyNames().iterator().forEachRemaining(names::add);
        return names;
    }
}
