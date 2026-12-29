package com.beautica.service.service;

import com.beautica.master.entity.Master;
import com.beautica.master.repository.MasterRepository;
import com.beautica.salon.repository.SalonRepository;
import com.beautica.service.dto.CatalogCategoryResponse;
import com.beautica.service.dto.PlatformServiceTypeResponse;
import com.beautica.service.dto.SalonServiceCatalogResponse;
import com.beautica.service.dto.ServiceDefinitionResponse;
import com.beautica.service.dto.ServiceTypeResponse;
import com.beautica.service.dto.SuggestServiceTypeRequest;
import com.beautica.service.entity.CatalogCategory;
import com.beautica.service.entity.MasterServiceAssignment;
import com.beautica.service.entity.OwnerType;
import com.beautica.service.entity.PriceType;
import com.beautica.service.entity.ServiceDefinition;
import com.beautica.service.entity.ServiceType;
import com.beautica.service.repository.MasterServiceRepository;
import com.beautica.service.repository.PlatformCategoryRepository;
import com.beautica.service.repository.ServiceRepository;
import com.beautica.service.repository.ServiceTypeRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.cache.CacheManager;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.beautica.common.exception.BusinessException;
import com.beautica.common.exception.NotFoundException;
import com.beautica.service.entity.PlatformCategoryStatus;
import org.springframework.http.HttpStatus;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("ServiceCatalogService — catalog methods unit")
class ServiceCatalogServiceCatalogTest {

    // ── Constructor-wiring collaborators (2026-09-13 audit Q19, corrected in cycle 2 by B11) ────
    //
    // THIS class does NOT use @InjectMocks: setUp() below calls `new ServiceCatalogService(...)`
    // explicitly, listing all seventeen collaborators positionally. The rationale originally pasted
    // here — "a missing @Mock makes Mockito inject NULL" — is a property of @InjectMocks and is
    // simply FALSE for this file: deleting a @Mock field here is a COMPILE ERROR at the constructor
    // call, never a silent null, so the sibling files' hazard does not exist. (It is accurate where
    // it still stands: ServiceCatalogServiceTest and ServiceCatalogServiceBulkCreateTest do use
    // @InjectMocks, and ServiceCatalogServiceCacheTest is a @SpringBootTest whose context fails to
    // start on a missing @MockitoBean.)
    //
    // What keeps the unused mocks here is therefore a different, weaker reason: the constructor
    // demands a value for every parameter, and an inert mock (which returns a default) is strictly
    // safer than a `null` that NPEs the moment a future test in this file reaches the collaborator.
    //
    // Q19 sweep, completed (B11) — the mocks referenced ONLY by the constructor call in this file,
    // i.e. never stubbed and never verified, are: serviceRepository, salonRepository,
    // masterRepository, cacheManager, salonCatalogCacheEvictor and bookingRepository. They are kept
    // deliberately, for the reason above; the list is recorded so the next reader does not have to
    // re-derive it, and so that a future test which DOES stub one is visibly narrowing this set.
    // The only genuinely removable case the sweep found remains MasterCachePrefixEvictor: it was a
    // never-read field on the PRODUCTION class too, so the fix was deleting the constructor
    // parameter, not the mock.
    @Mock private ServiceRepository serviceRepository;
    @Mock private MasterServiceRepository masterServiceRepository;
    @Mock private SalonRepository salonRepository;
    @Mock private MasterRepository masterRepository;
    @Mock private CatalogCategoryLookup catalogCategoryLookup;
    @Mock private PlatformCategoryRepository platformCategoryRepository;
    @Mock private PlatformCategoryOrderLookup platformCategoryOrderLookup;
    @Mock private ServiceTypeSuggestionService serviceTypeSuggestionService;
    @Mock private ServiceTypeLookup serviceTypeLookup;
    @Mock private ServiceTypeSearchService serviceTypeSearchService;
    @Mock private ServiceTypeRepository serviceTypeRepository;
    @Mock private CacheManager cacheManager;
    @Mock private com.beautica.common.security.AuthorizationService authz;
    @Mock private com.beautica.booking.service.SlotCalculationService slotCalculationService;
    @Mock private SalonCatalogCacheEvictor salonCatalogCacheEvictor;
    @Mock private com.beautica.common.cache.MasterProfileCacheEvictor masterProfileCacheEvictor;
    @Mock private ServicePhotoBlobPurger servicePhotoBlobPurger;
    @Mock private com.beautica.booking.repository.BookingRepository bookingRepository;

    // Fixed, not mocked — this test class never exercises the D4 future-booking guard, so a real
    // pinned Clock is simpler than stubbing clock.instant() on every unrelated test.
    private final java.time.Clock clock =
            java.time.Clock.fixed(java.time.Instant.parse("2026-09-09T00:00:00Z"), java.time.ZoneOffset.UTC);

    @Mock
    private com.beautica.master.service.MasterSearchVisibilityGuard searchVisibilityGuard;

    private ServiceCatalogService service;

    @BeforeEach
    void setUp() {
        service = new ServiceCatalogService(
                serviceRepository,
                masterServiceRepository,
                salonRepository,
                masterRepository,
                catalogCategoryLookup,
                platformCategoryRepository,
                platformCategoryOrderLookup,
                serviceTypeSuggestionService,
                serviceTypeLookup,
                serviceTypeSearchService,
                serviceTypeRepository,
                cacheManager,
                authz,
                slotCalculationService,
                salonCatalogCacheEvictor,
                masterProfileCacheEvictor,
                searchVisibilityGuard,
                servicePhotoBlobPurger,
                bookingRepository,
                clock,
                null // DuplicateServiceCopyLookup — only the flush-time V233 race path reads it
        );
    }

    // ── getCategories ──────────────────────────────────────────────────────────

    @Test
    @DisplayName("returns categories ordered by sortOrder from repository")
    void should_returnCategories_when_repositoryReturnsSortedList() {
        var cat1 = new CatalogCategoryResponse(UUID.randomUUID(), "Нігті", "Nails", 1);
        var cat2 = new CatalogCategoryResponse(UUID.randomUUID(), "Брови", "Brows", 2);

        when(catalogCategoryLookup.getAll()).thenReturn(List.of(cat1, cat2));

        List<CatalogCategoryResponse> result = service.getCategories();

        assertThat(result).hasSize(2);
        assertThat(result.get(0).nameUk()).isEqualTo("Нігті");
        assertThat(result.get(1).nameUk()).isEqualTo("Брови");
    }

    @Test
    @DisplayName("returns empty list when no categories exist")
    void should_returnEmptyList_when_noCategoriesExist() {
        when(catalogCategoryLookup.getAll()).thenReturn(List.of());

        List<CatalogCategoryResponse> result = service.getCategories();

        assertThat(result).isEmpty();
    }

    // ── searchServiceTypes — all active (no params) ───────────────────────────

    @Test
    @DisplayName("returns all active types when categoryId and q are both null")
    void should_returnAllActive_when_noCategoryIdAndNoQuery() {
        var category = mock(CatalogCategory.class);
        when(category.getId()).thenReturn(UUID.randomUUID());

        var type = mock(ServiceType.class);
        when(type.getId()).thenReturn(UUID.randomUUID());
        when(type.getCategory()).thenReturn(category);
        when(type.getNameUk()).thenReturn("Гель-лак");
        when(type.getNameEn()).thenReturn("Gel Polish");
        when(type.getSlug()).thenReturn("gel-polish");

        when(serviceTypeLookup.getByCategory(null)).thenReturn(List.of(type));

        List<ServiceTypeResponse> result = service.searchServiceTypes(null, null);

        assertThat(result).hasSize(1);
        assertThat(result.get(0).nameUk()).isEqualTo("Гель-лак");
        verify(serviceTypeLookup).getByCategory(null);
    }

    // ── searchServiceTypes — by categoryId ────────────────────────────────────

    @Test
    @DisplayName("returns types for category when categoryId provided and q is null")
    void should_returnTypesForCategory_when_categoryIdProvidedAndQIsNull() {
        UUID categoryId = UUID.randomUUID();

        var category = mock(CatalogCategory.class);
        when(category.getId()).thenReturn(categoryId);

        var type = mock(ServiceType.class);
        when(type.getId()).thenReturn(UUID.randomUUID());
        when(type.getCategory()).thenReturn(category);
        when(type.getNameUk()).thenReturn("Манікюр");
        when(type.getNameEn()).thenReturn("Manicure");
        when(type.getSlug()).thenReturn("manicure");

        when(catalogCategoryLookup.getAll()).thenReturn(
                List.of(new CatalogCategoryResponse(categoryId, "Нігті", "Nails", 1)));
        when(serviceTypeLookup.getByCategory(categoryId)).thenReturn(List.of(type));

        List<ServiceTypeResponse> result = service.searchServiceTypes(categoryId, null);

        assertThat(result).hasSize(1);
        assertThat(result.get(0).categoryId()).isEqualTo(categoryId);
        verify(serviceTypeLookup).getByCategory(categoryId);
    }

    // ── searchServiceTypes — with q ≥ 3 chars ────────────────────────────────

    @Test
    @DisplayName("delegates to searchByName when q has 3 or more characters")
    void should_delegateToSearchByName_when_qHasThreeOrMoreChars() {
        UUID categoryId = UUID.randomUUID();
        var expected = new ServiceTypeResponse(UUID.randomUUID(), categoryId, "Манікюр класичний", "Classic Manicure", "manicure-classic");

        when(serviceTypeSearchService.searchByName("ман", null)).thenReturn(List.of(expected));

        List<ServiceTypeResponse> result = service.searchServiceTypes(null, "Ман");

        assertThat(result).hasSize(1);
        assertThat(result.get(0).nameUk()).isEqualTo("Манікюр класичний");
        verify(serviceTypeSearchService).searchByName("ман", null);
    }

    @Test
    @DisplayName("strips whitespace and lowercases q before delegating to search service")
    void should_stripWhitespace_when_qHasLeadingOrTrailingSpaces() {
        when(serviceTypeSearchService.searchByName("гель", null)).thenReturn(List.of());

        service.searchServiceTypes(null, "  Гель  ");

        verify(serviceTypeSearchService).searchByName("гель", null);
    }

    @Test
    @DisplayName("falls back to all-active when q has fewer than 3 chars after stripping")
    void should_fallbackToAllActive_when_qHasFewerThanTwoCharsAfterStrip() {
        when(serviceTypeLookup.getByCategory(null)).thenReturn(List.of());

        List<ServiceTypeResponse> result = service.searchServiceTypes(null, "М");

        assertThat(result).isEmpty();
        verify(serviceTypeLookup).getByCategory(null);
    }

    @Test
    @DisplayName("delegates to searchByNameAndCategory when both q and categoryId are provided")
    void should_delegateToSearchByNameAndCategory_when_qAndCategoryIdBothProvided() {
        UUID categoryId = UUID.randomUUID();
        var expected = new ServiceTypeResponse(UUID.randomUUID(), categoryId, "Манікюр", "Manicure", "manicure");

        when(catalogCategoryLookup.getAll()).thenReturn(
                List.of(new CatalogCategoryResponse(categoryId, "Нігті", "Nails", 1)));
        when(serviceTypeSearchService.searchByName("ман", categoryId)).thenReturn(List.of(expected));

        List<ServiceTypeResponse> result = service.searchServiceTypes(categoryId, "Ман");

        assertThat(result).hasSize(1);
        assertThat(result.get(0).categoryId()).isEqualTo(categoryId);
        // serviceTypeSearchService.searchByName receives the categoryId so the DB query is category-scoped
        verify(serviceTypeSearchService).searchByName("ман", categoryId);
        verify(serviceTypeSearchService, never()).searchByName(eq("ман"), eq(null));
    }

    @Test
    @DisplayName("uses plain searchByName (categoryId=null) when categoryId is null and q >= 3 chars")
    void should_useSearchByName_when_categoryIdIsNull() {
        when(serviceTypeSearchService.searchByName("ман", null)).thenReturn(List.of());

        service.searchServiceTypes(null, "Ман");

        verify(serviceTypeSearchService).searchByName("ман", null);
        // searchByName with a non-null categoryId must never be called
        verify(serviceTypeSearchService, never()).searchByName(anyString(), any(UUID.class));
    }

    // ── suggestServiceType ────────────────────────────────────────────────────

    @Test
    @DisplayName("delegates to suggestion service with the validated slug, name, description and userId")
    void should_delegateToSubmitSuggestion_when_suggestServiceTypeCalled() {
        UUID userId = UUID.randomUUID();
        String categoryName = "LASH_EXTENSIONS";
        when(platformCategoryRepository.existsByNameAndActiveTrueAndStatus(
                eq(categoryName), any())).thenReturn(true);
        var request = new SuggestServiceTypeRequest("Ламінування вій", categoryName, "Детальний опис");

        service.suggestServiceType(request, userId);

        verify(serviceTypeSuggestionService).submitSuggestion(
                categoryName,
                "Ламінування вій",
                "Детальний опис",
                userId
        );
    }

    @Test
    @DisplayName("a name made only of NBSP / U+2007 / U+3000 separators passes @NotBlank but is rejected 400 after NFKC+strip — nothing submitted")
    void should_throw400_when_suggestedNameIsOnlyUnicodeSpaceSeparators() {
        UUID userId = UUID.randomUUID();
        var request = new SuggestServiceTypeRequest("\u00A0\u2007\u3000", "LASH_EXTENSIONS", null);

        assertThatThrownBy(() -> service.suggestServiceType(request, userId))
                .isInstanceOf(BusinessException.class)
                .hasMessage("Name is required")
                .extracting("status").isEqualTo(HttpStatus.BAD_REQUEST);

        verifyNoInteractions(serviceTypeSuggestionService);
    }

    @Test
    @DisplayName("the suggested name is submitted in canonical form — NBSP folded, edges stripped, runs collapsed")
    void should_submitCanonicalName_when_suggestedNameHasUnicodeSpacePadding() {
        UUID userId = UUID.randomUUID();
        String categoryName = "LASH_EXTENSIONS";
        when(platformCategoryRepository.existsByNameAndActiveTrueAndStatus(
                eq(categoryName), any())).thenReturn(true);
        var request = new SuggestServiceTypeRequest("\u00A0Ламінування\u00A0\u00A0вій\u2007", categoryName, null);

        service.suggestServiceType(request, userId);

        verify(serviceTypeSuggestionService).submitSuggestion(categoryName, "Ламінування вій", null, userId);
    }

    @Test
    @DisplayName("passes the suggested name through to the suggestion service")
    void should_passNameToSubmitSuggestion_when_suggestServiceTypeCalled() {
        UUID userId = UUID.randomUUID();
        String categoryName = "LASH_EXTENSIONS";
        when(platformCategoryRepository.existsByNameAndActiveTrueAndStatus(
                eq(categoryName), any())).thenReturn(true);
        var request = new SuggestServiceTypeRequest("Ламінування вій", categoryName, null);

        service.suggestServiceType(request, userId);

        // Subject composition moved into ServiceTypeSuggestionService/EmailService (Phase 16.8)
        // and is no longer observable here; at this layer we only assert the name is delegated.
        var nameCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(serviceTypeSuggestionService).submitSuggestion(
                eq(categoryName),
                nameCaptor.capture(),
                eq(null),
                eq(userId)
        );
        assertThat(nameCaptor.getValue()).isEqualTo("Ламінування вій");
    }

    @Test
    @DisplayName("delegates a null description as-is to the suggestion service")
    void should_delegateNullDescription_when_descriptionIsNull() {
        UUID userId = UUID.randomUUID();
        String categoryName = "LASH_EXTENSIONS";
        when(platformCategoryRepository.existsByNameAndActiveTrueAndStatus(
                eq(categoryName), any())).thenReturn(true);
        var request = new SuggestServiceTypeRequest("Ламінування вій", categoryName, null);

        service.suggestServiceType(request, userId);

        // The em-dash placeholder for a null description is now composed inside
        // ServiceTypeSuggestionService's email body (Phase 16.8) and is not observable
        // at this layer — we only assert the raw null is forwarded untouched.
        verify(serviceTypeSuggestionService).submitSuggestion(
                categoryName,
                "Ламінування вій",
                null,
                userId
        );
    }

    @Test
    @DisplayName("passes the requesting userId through to the suggestion service")
    void should_passUserIdToSubmitSuggestion_when_suggestServiceTypeCalled() {
        UUID userId = UUID.randomUUID();
        String categoryName = "LASH_EXTENSIONS";
        when(platformCategoryRepository.existsByNameAndActiveTrueAndStatus(
                eq(categoryName), any())).thenReturn(true);
        var request = new SuggestServiceTypeRequest("Ламінування вій", categoryName, "Опис");

        service.suggestServiceType(request, userId);

        // Rendering the userId into the admin email body moved into
        // ServiceTypeSuggestionService (Phase 16.8); here we assert the userId is delegated.
        var userIdCaptor = org.mockito.ArgumentCaptor.forClass(UUID.class);
        verify(serviceTypeSuggestionService).submitSuggestion(
                eq(categoryName),
                eq("Ламінування вій"),
                eq("Опис"),
                userIdCaptor.capture()
        );
        assertThat(userIdCaptor.getValue())
                .as("the requester userId must be delegated to the suggestion service")
                .isEqualTo(userId);
    }

    // ── suggestServiceType — Phase 16.7 System-B slug validation + hardening ────
    // The catalog authority is now platform_categories (System-B name slug), not the
    // deprecated System-A UUID. validateCategoryActive(categoryName) must run BEFORE
    // any admin email is composed: an unknown / inactive / non-APPROVED slug yields a
    // clean 400 and dispatches NO email (admin-inbox-flood protection).

    @Test
    @DisplayName("suggestServiceType — rejects an unknown slug with BusinessException(400) and dispatches NO admin email")
    void should_rejectWith400AndNotEmail_when_categoryNameUnknown() {
        UUID userId = UUID.randomUUID();
        String unknownSlug = "TOTALLY_MADE_UP";
        // platform_categories has no APPROVED+active row for this slug → existence check false.
        when(platformCategoryRepository.existsByNameAndActiveTrueAndStatus(
                eq(unknownSlug), eq(PlatformCategoryStatus.APPROVED))).thenReturn(false);
        var request = new SuggestServiceTypeRequest("Нова послуга", unknownSlug, "Опис");

        assertThatThrownBy(() -> service.suggestServiceType(request, userId))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getStatus())
                        .as("unknown System-B slug must surface as 400 BAD_REQUEST")
                        .isEqualTo(HttpStatus.BAD_REQUEST))
                .hasMessageContaining("Unknown category");

        // The validation gate runs BEFORE delegating — the suggestion service is never invoked,
        // so no row is persisted and no admin notification leaks out.
        verifyNoInteractions(serviceTypeSuggestionService);
    }

    @Test
    @DisplayName("suggestServiceType — rejects an inactive/PENDING slug with 400 and dispatches NO admin email")
    void should_rejectWith400AndNotEmail_when_categoryNameInactiveOrPending() {
        UUID userId = UUID.randomUUID();
        // A PENDING (self-service request) or deactivated slug exists in the table but is
        // NOT APPROVED+active, so existsByNameAndActiveTrueAndStatus(...,APPROVED) is false.
        String inactiveSlug = "PENDING_CATEGORY";
        when(platformCategoryRepository.existsByNameAndActiveTrueAndStatus(
                eq(inactiveSlug), eq(PlatformCategoryStatus.APPROVED))).thenReturn(false);
        var request = new SuggestServiceTypeRequest("Послуга", inactiveSlug, null);

        assertThatThrownBy(() -> service.suggestServiceType(request, userId))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getStatus())
                        .as("inactive/PENDING slug must surface as 400 BAD_REQUEST")
                        .isEqualTo(HttpStatus.BAD_REQUEST));

        verifyNoInteractions(serviceTypeSuggestionService);
        // The APPROVED+active gate was the rejection point.
        verify(platformCategoryRepository).existsByNameAndActiveTrueAndStatus(
                inactiveSlug, PlatformCategoryStatus.APPROVED);
    }

    @Test
    @DisplayName("suggestServiceType — forwards the resolved category slug (not a UUID) to the suggestion service")
    void should_includeSlugNotUuidInBody_when_suggestServiceTypeCalled() {
        UUID userId = UUID.randomUUID();
        String categoryName = "HAIRDRESSING";
        when(platformCategoryRepository.existsByNameAndActiveTrueAndStatus(
                eq(categoryName), eq(PlatformCategoryStatus.APPROVED))).thenReturn(true);
        var request = new SuggestServiceTypeRequest("Стрижка модельна", categoryName, "Опис");

        service.suggestServiceType(request, userId);

        // The admin email body is composed inside ServiceTypeSuggestionService (Phase 16.8);
        // at this layer the contract is that the System-B slug — not a System-A UUID — is the
        // category argument delegated to submitSuggestion.
        var categoryCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(serviceTypeSuggestionService).submitSuggestion(
                categoryCaptor.capture(), eq("Стрижка модельна"), eq("Опис"), eq(userId));
        String delegatedCategory = categoryCaptor.getValue();
        assertThat(delegatedCategory)
                .as("the resolved System-B slug must be forwarded, actual=%s", delegatedCategory)
                .isEqualTo("HAIRDRESSING");
        // Regression guard: the old contract interpolated a raw System-A UUID. The delegated
        // category must not be a UUID-shaped token (8-4-4-4-12 hex).
        assertThat(delegatedCategory)
                .as("category arg must not regress to a UUID, actual=%s", delegatedCategory)
                .doesNotMatch("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    }

    @Test
    @DisplayName("suggestServiceType — validates the slug BEFORE delegating to the suggestion service (gate precedes dispatch)")
    void should_validateSlugBeforeEmail_when_suggestServiceTypeCalled() {
        UUID userId = UUID.randomUUID();
        String categoryName = "NAIL_SERVICE";
        when(platformCategoryRepository.existsByNameAndActiveTrueAndStatus(
                eq(categoryName), eq(PlatformCategoryStatus.APPROVED))).thenReturn(true);
        var request = new SuggestServiceTypeRequest("Манікюр", categoryName, null);

        var inOrder = org.mockito.Mockito.inOrder(platformCategoryRepository, serviceTypeSuggestionService);
        service.suggestServiceType(request, userId);

        inOrder.verify(platformCategoryRepository).existsByNameAndActiveTrueAndStatus(
                categoryName, PlatformCategoryStatus.APPROVED);
        inOrder.verify(serviceTypeSuggestionService).submitSuggestion(
                categoryName, "Манікюр", null, userId);
    }

    @Test
    @DisplayName("falls back to findAllActiveWithCategory when q is an empty string")
    void should_fallbackToAllActive_when_qIsEmptyString() {
        when(serviceTypeLookup.getByCategory(null)).thenReturn(List.of());

        service.searchServiceTypes(null, "");

        verify(serviceTypeLookup).getByCategory(null);
    }

    @Test
    @DisplayName("should not check category existence when categoryId is null")
    void should_notCheckCategoryExistence_when_categoryIdIsNull() {
        when(serviceTypeLookup.getByCategory(null)).thenReturn(List.of());

        service.searchServiceTypes(null, null);

        verify(catalogCategoryLookup, never()).getAll();
    }

    @Test
    @DisplayName("should throw NotFoundException when categoryId does not exist")
    void should_throwNotFoundException_when_categoryIdDoesNotExist() {
        UUID unknownCategoryId = UUID.randomUUID();
        when(catalogCategoryLookup.getAll()).thenReturn(List.of());

        assertThatThrownBy(() -> service.searchServiceTypes(unknownCategoryId, null))
                .isInstanceOf(NotFoundException.class)
                .hasMessage("Category not found");
    }

    // ── findServiceTypesByPlatformCategory (Phase 16.2) ───────────────────────

    @Test
    @DisplayName("maps ServiceType to PlatformServiceTypeResponse with nameUk and categoryName populated")
    void should_mapNameUkAndCategoryName_when_findByPlatformCategory() {
        UUID typeId = UUID.randomUUID();
        var type = mock(ServiceType.class);
        when(type.getId()).thenReturn(typeId);
        when(type.getSlug()).thenReturn("lash-classic");
        when(type.getNameUk()).thenReturn("Нарощування вій (класика)");
        when(type.getPlatformCategoryName()).thenReturn("EYELASH");

        when(serviceTypeRepository.findActiveByPlatformCategoryName("EYELASH"))
                .thenReturn(List.of(type));

        List<PlatformServiceTypeResponse> result =
                service.findServiceTypesByPlatformCategory("EYELASH");

        assertThat(result)
                .extracting(
                        PlatformServiceTypeResponse::id,
                        PlatformServiceTypeResponse::slug,
                        PlatformServiceTypeResponse::nameUk,
                        PlatformServiceTypeResponse::categoryName)
                .containsExactly(tuple(typeId, "lash-classic", "Нарощування вій (класика)", "EYELASH"));
        verify(serviceTypeRepository).findActiveByPlatformCategoryName("EYELASH");
    }

    @Test
    @DisplayName("returns empty list and never hits the repository when categoryName is null")
    void should_returnEmptyAndSkipRepo_when_categoryNameIsNull() {
        List<PlatformServiceTypeResponse> result =
                service.findServiceTypesByPlatformCategory(null);

        assertThat(result).isEmpty();
        verify(serviceTypeRepository, never()).findActiveByPlatformCategoryName(any());
    }

    @Test
    @DisplayName("returns empty list and never hits the repository when categoryName is blank/whitespace")
    void should_returnEmptyAndSkipRepo_when_categoryNameIsBlank() {
        List<PlatformServiceTypeResponse> result =
                service.findServiceTypesByPlatformCategory("   ");

        assertThat(result).isEmpty();
        verify(serviceTypeRepository, never()).findActiveByPlatformCategoryName(any());
    }

    @Test
    @DisplayName("returns empty list (not 404) when the repository finds no rows for a known-shaped slug")
    void should_returnEmptyList_when_repositoryReturnsNoRows() {
        when(serviceTypeRepository.findActiveByPlatformCategoryName("NOPE"))
                .thenReturn(List.of());

        List<PlatformServiceTypeResponse> result =
                service.findServiceTypesByPlatformCategory("NOPE");

        assertThat(result).isEmpty();
        verify(serviceTypeRepository).findActiveByPlatformCategoryName("NOPE");
    }

    // ── getSalonServiceCatalog — Phase 314 D3's rendering table (unit level) ─────────────────
    //
    // Every fixture below deliberately makes the aggregate DIVERGE from the definition's own
    // band (per the phase doc's fixture rule) so a bug that reads sd.getBasePrice()/getPriceMax()
    // instead of the resolved per-master band cannot hide behind a coincidental match.

    @Test
    @DisplayName("Case 21 (D3): min == max across bookable masters renders FIXED with priceMax null "
            + "— the common case, not a degenerate range")
    void should_renderFixed_when_aggregateMinEqualsMax() {
        UUID salonId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();
        Master master = master(masterId);
        ServiceDefinition sd = serviceDefinition("MANICURE", PriceType.FIXED, "700.00", null);
        MasterServiceAssignment inherited = assignment(master, sd, null, null, null);

        stubBookable(salonId, List.of(inherited), Map.of(masterId, List.of(inherited)));

        ServiceDefinitionResponse row = onlyRow(service.getSalonServiceCatalog(salonId));

        assertThat(row.priceType()).isEqualTo(PriceType.FIXED);
        assertThat(row.priceMin()).isEqualByComparingTo("700.00");
        assertThat(row.priceMax()).isNull();
        assertThat(row.priceDisplay()).isEqualTo("700 ₴");
    }

    @Test
    @DisplayName("Case 22 (D3): min < max across bookable masters renders RANGE, with neither bound "
            + "equal to the definition's own band — a coincidental match cannot defang this")
    void should_renderRange_when_aggregateMinLessThanMax() {
        UUID salonId = UUID.randomUUID();
        UUID masterAId = UUID.randomUUID();
        UUID masterBId = UUID.randomUUID();
        Master masterA = master(masterAId);
        Master masterB = master(masterBId);
        // Definition's own band (400 FIXED) matches NEITHER the aggregate floor (500) nor
        // ceiling (800) — a fixture where they coincide would defang this assertion.
        ServiceDefinition sd = serviceDefinition("MANICURE", PriceType.FIXED, "400.00", null);
        MasterServiceAssignment a = assignment(masterA, sd, PriceType.FIXED, new BigDecimal("500.00"), null);
        MasterServiceAssignment b = assignment(masterB, sd, PriceType.FIXED, new BigDecimal("800.00"), null);

        stubBookable(salonId, List.of(a, b),
                Map.of(masterAId, List.of(a), masterBId, List.of(b)));

        ServiceDefinitionResponse row = onlyRow(service.getSalonServiceCatalog(salonId));

        assertThat(row.priceType()).isEqualTo(PriceType.RANGE);
        assertThat(row.priceMin()).isEqualByComparingTo("500.00");
        assertThat(row.priceMax()).isEqualByComparingTo("800.00");
        assertThat(row.priceDisplay()).isEqualTo("від 500 до 800 ₴");
    }

    @Test
    @DisplayName("Case 23a (D3): exactly one bookable FIXED-band master reproduces that master's "
            + "own band exactly — case 21's path")
    void should_reproduceSoleMastersOwnBand_when_onlyOneMasterContributesFixed() {
        UUID salonId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();
        Master master = master(masterId);
        ServiceDefinition sd = serviceDefinition("MANICURE", PriceType.RANGE, "400.00", "900.00");
        MasterServiceAssignment ownBand =
                assignment(master, sd, PriceType.FIXED, new BigDecimal("650.00"), null);

        stubBookable(salonId, List.of(ownBand), Map.of(masterId, List.of(ownBand)));

        ServiceDefinitionResponse row = onlyRow(service.getSalonServiceCatalog(salonId));

        assertThat(row.priceType()).isEqualTo(PriceType.FIXED);
        assertThat(row.priceMin()).isEqualByComparingTo("650.00");
        assertThat(row.priceMax()).isNull();
    }

    @Test
    @DisplayName("Case 23b (D3): exactly one bookable RANGE-band master reproduces that master's "
            + "own band exactly — case 22's path")
    void should_reproduceSoleMastersOwnBand_when_onlyOneMasterContributesRange() {
        UUID salonId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();
        Master master = master(masterId);
        ServiceDefinition sd = serviceDefinition("MANICURE", PriceType.FIXED, "700.00", null);
        MasterServiceAssignment ownBand = assignment(
                master, sd, PriceType.RANGE, new BigDecimal("500.00"), new BigDecimal("800.00"));

        stubBookable(salonId, List.of(ownBand), Map.of(masterId, List.of(ownBand)));

        ServiceDefinitionResponse row = onlyRow(service.getSalonServiceCatalog(salonId));

        assertThat(row.priceType()).isEqualTo(PriceType.RANGE);
        assertThat(row.priceMin()).isEqualByComparingTo("500.00");
        assertThat(row.priceMax()).isEqualByComparingTo("800.00");
    }

    @Test
    @DisplayName("D3/D1: a RANGE definition where every bookable master took the same FIXED band "
            + "renders FIXED — the rendered shape is computed, never read from sd.getPriceType()")
    void should_renderFixed_when_everyMasterTookTheSameFixedBandOnARangeDefinition() {
        UUID salonId = UUID.randomUUID();
        UUID masterAId = UUID.randomUUID();
        UUID masterBId = UUID.randomUUID();
        Master masterA = master(masterAId);
        Master masterB = master(masterBId);
        ServiceDefinition sd = serviceDefinition("MANICURE", PriceType.RANGE, "400.00", "900.00");
        MasterServiceAssignment a = assignment(masterA, sd, PriceType.FIXED, new BigDecimal("700.00"), null);
        MasterServiceAssignment b = assignment(masterB, sd, PriceType.FIXED, new BigDecimal("700.00"), null);

        stubBookable(salonId, List.of(a, b), Map.of(masterAId, List.of(a), masterBId, List.of(b)));

        ServiceDefinitionResponse row = onlyRow(service.getSalonServiceCatalog(salonId));

        assertThat(row.priceType())
                .as("computed display shape, not sd.getPriceType() (which is RANGE here)")
                .isEqualTo(PriceType.FIXED);
        assertThat(row.priceMin()).isEqualByComparingTo("700.00");
        assertThat(row.priceMax()).isNull();
    }

    @Test
    @DisplayName("D1: a null base_price whose masters are all Inherited falls back to the "
            + "definition rendering rather than emitting a half-formed band")
    void should_fallBackToDefinition_when_everyContributorResolvesToANullFloor() {
        UUID salonId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();
        Master master = master(masterId);
        ServiceDefinition sd = serviceDefinition("MANICURE", PriceType.FIXED, null, null);
        MasterServiceAssignment inherited = assignment(master, sd, null, null, null);

        stubBookable(salonId, List.of(inherited), Map.of(masterId, List.of(inherited)));

        ServiceDefinitionResponse row = onlyRow(service.getSalonServiceCatalog(salonId));

        assertThat(row.priceMin()).isNull();
        assertThat(row.priceDisplay()).isNull();
    }

    // ── Q8 (2026-09-13 audit): getSalonServiceCatalog's TWO empty-return branches ───────────────
    //
    // Both were reached by existing cache tests, but NONE of them asserted the returned value —
    // they only counted cache calls — and neither had a never-verification. A mutant returning
    // `null`, or one that fell through to the category lookup with an empty map, survived both.

    @Test
    @DisplayName("Q8: no candidate assignments at all returns an EMPTY catalogue and never runs the "
            + "free-slot gate — the cheapest possible miss")
    void should_returnEmptyCatalogueWithoutGating_when_salonHasNoCandidateAssignments() {
        UUID salonId = UUID.randomUUID();
        when(masterServiceRepository.findBookableAssignmentsBySalon(salonId)).thenReturn(List.of());

        SalonServiceCatalogResponse response = service.getSalonServiceCatalog(salonId);

        assertThat(response).isNotNull();
        assertThat(response.categories())
                .as("an empty catalogue is an empty category LIST, never null")
                .isEmpty();
        verify(slotCalculationService, never()).filterBookableAssignmentsBatch(any());
        verifyNoInteractions(platformCategoryOrderLookup);
    }

    @Test
    @DisplayName("Q8: candidates exist but the free-slot gate filters ALL of them out — still an "
                + "empty catalogue, and the category-order lookup is never consulted")
    void should_returnEmptyCatalogue_when_everyCandidateIsFilteredOutByTheBookabilityGate() {
        UUID salonId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();
        Master master = master(masterId);
        ServiceDefinition sd = serviceDefinition("MANICURE", PriceType.FIXED, "700.00", null);
        MasterServiceAssignment candidate = assignment(master, sd, null, null, null);

        when(masterServiceRepository.findBookableAssignmentsBySalon(salonId))
                .thenReturn(List.of(candidate));
        // Non-empty candidates, zero survivors — the branch no test reached at all.
        when(slotCalculationService.filterBookableAssignmentsBatch(any()))
                .thenReturn(Map.of(masterId, List.of()));

        SalonServiceCatalogResponse response = service.getSalonServiceCatalog(salonId);

        assertThat(response.categories()).isEmpty();
        verify(slotCalculationService).filterBookableAssignmentsBatch(any());
        verifyNoInteractions(platformCategoryOrderLookup);
    }

    // ── Q9 (2026-09-13 audit): the null-floor contributor SKIP, in a MIXED list ─────────────────

    @Test
    @DisplayName("Q9: one contributor resolving to a null floor is SKIPPED while a valid sibling "
            + "still prices the row — the branch's actual purpose, which the all-null degenerate "
            + "case cannot exercise")
    void should_skipNullFloorContributorAndPriceFromTheRest_when_theListIsMixed() {
        UUID salonId = UUID.randomUUID();
        UUID nullFloorMasterId = UUID.randomUUID();
        UUID pricedMasterId = UUID.randomUUID();

        // A legacy definition with NO base_price: an Inherited assignment against it resolves to a
        // null floor. The second master carries an own band, so the hull is theirs alone.
        ServiceDefinition sd = serviceDefinition("MANICURE", PriceType.FIXED, null, null);
        MasterServiceAssignment nullFloor = assignment(master(nullFloorMasterId), sd, null, null, null);
        MasterServiceAssignment priced = assignment(
                master(pricedMasterId), sd, PriceType.RANGE, new BigDecimal("600.00"), new BigDecimal("950.00"));

        stubBookable(salonId, List.of(nullFloor, priced),
                Map.of(nullFloorMasterId, List.of(nullFloor), pricedMasterId, List.of(priced)));

        ServiceDefinitionResponse row = onlyRow(service.getSalonServiceCatalog(salonId));

        assertThat(row.priceMin())
                .as("the null-floor contributor must neither corrupt the hull nor trigger the "
                        + "all-null fallback — the priced master alone sets the band")
                .isEqualByComparingTo("600.00");
        assertThat(row.priceMax()).isEqualByComparingTo("950.00");
        assertThat(row.priceType()).isEqualTo(PriceType.RANGE);
    }

    /**
     * Stubs {@code findBookableAssignmentsBySalon} + the batched free-slot gate (Phase 315). The
     * mocked slice stubs the batch method's RESULT directly ({@code byMaster}, masterId -> its
     * bookable subset) rather than re-deriving it from {@code candidates} — these unit tests exercise
     * the pricing/grouping reshape downstream of the gate, not the gate itself (that is the
     * Testcontainers {@code SalonCatalogueBatchLoadIT}'s job).
     */
    // ── getSalonCatalogSnapshot — phase 391 audit (perf MEDIUM-1): catalogue + coverage from ONE batch ──

    @Test
    @DisplayName("phase 391 audit: snapshot = the app's catalogue + per-service (masterId, masterServiceId) "
            + "from ONE candidate load and ONE batch gate; gated-out rows absent")
    void should_buildCatalogueAndCoverageFromOneBatch_when_snapshotRequested() {
        UUID salonId = UUID.randomUUID();
        UUID annaId = UUID.randomUUID();
        UUID olhaId = UUID.randomUUID();
        Master anna = master(annaId);
        Master olha = master(olhaId);
        ServiceDefinition shared = serviceDefinition("MANICURE", PriceType.FIXED, "700.00", null);
        ServiceDefinition annaOnly = serviceDefinition("PEDICURE", PriceType.FIXED, "900.00", null);
        MasterServiceAssignment annaShared = assignment(anna, shared, null, null, null);
        MasterServiceAssignment annaExclusive = assignment(anna, annaOnly, null, null, null);
        MasterServiceAssignment olhaShared = assignment(olha, shared, null, null, null);
        MasterServiceAssignment olhaGatedOut = assignment(olha, annaOnly, null, null, null);
        stubBookable(salonId, List.of(annaShared, annaExclusive, olhaShared, olhaGatedOut),
                Map.of(annaId, List.of(annaShared, annaExclusive), olhaId, List.of(olhaShared)));

        com.beautica.service.dto.SalonCatalogSnapshot snapshot = service.getSalonCatalogSnapshot(salonId);

        assertThat(snapshot.catalog()).isEqualTo(service.getSalonServiceCatalog(salonId));
        assertThat(snapshot.coverage()).containsOnlyKeys(shared.getId(), annaOnly.getId());
        assertThat(snapshot.coverage().get(shared.getId())).containsExactlyInAnyOrder(
                new com.beautica.booking.dto.SalonServiceMasterRef(annaId, annaShared.getId(), 60),
                new com.beautica.booking.dto.SalonServiceMasterRef(olhaId, olhaShared.getId(), 60));
        assertThat(snapshot.coverage().get(annaOnly.getId())).containsExactly(
                new com.beautica.booking.dto.SalonServiceMasterRef(annaId, annaExclusive.getId(), 60));
        org.mockito.Mockito.verify(masterServiceRepository, org.mockito.Mockito.times(2))
                .findBookableAssignmentsBySalon(salonId);
        org.mockito.Mockito.verify(slotCalculationService, org.mockito.Mockito.times(2))
                .filterBookableAssignmentsBatch(any());
    }

    @Test
    @DisplayName("phase 391 audit: no catalogue candidates → EMPTY snapshot, the batch gate never runs")
    void should_returnEmptySnapshotWithoutBatch_when_salonHasNoCandidates() {
        UUID salonId = UUID.randomUUID();
        when(masterServiceRepository.findBookableAssignmentsBySalon(salonId)).thenReturn(List.of());

        com.beautica.service.dto.SalonCatalogSnapshot snapshot = service.getSalonCatalogSnapshot(salonId);

        assertThat(snapshot.catalog().categories()).isEmpty();
        assertThat(snapshot.coverage()).isEmpty();
        org.mockito.Mockito.verifyNoInteractions(slotCalculationService);
    }

    private void stubBookable(UUID salonId, List<MasterServiceAssignment> candidates,
            Map<UUID, List<MasterServiceAssignment>> byMaster) {
        when(platformCategoryOrderLookup.getApprovedIncludingHidden()).thenReturn(List.of());
        when(masterServiceRepository.findBookableAssignmentsBySalon(salonId)).thenReturn(candidates);
        when(slotCalculationService.filterBookableAssignmentsBatch(any())).thenReturn(byMaster);
    }

    private ServiceDefinitionResponse onlyRow(SalonServiceCatalogResponse response) {
        List<ServiceDefinitionResponse> rows = response.categories().stream()
                .flatMap(g -> g.services().stream())
                .toList();
        assertThat(rows).as("expected exactly one aggregated catalogue row").hasSize(1);
        return rows.get(0);
    }

    private Master master(UUID id) {
        return Master.builder().id(id).build();
    }

    private ServiceDefinition serviceDefinition(
            String category, PriceType priceType, String basePrice, String priceMax) {
        return ServiceDefinition.builder()
                .id(UUID.randomUUID())
                .ownerType(OwnerType.SALON)
                .ownerId(UUID.randomUUID())
                .name("Манікюр")
                .category(category)
                .baseDurationMinutes(60)
                .bufferMinutesAfter(0)
                .priceType(priceType)
                .basePrice(basePrice != null ? new BigDecimal(basePrice) : null)
                .priceMax(priceMax != null ? new BigDecimal(priceMax) : null)
                .isActive(true)
                .build();
    }

    private MasterServiceAssignment assignment(Master master, ServiceDefinition sd,
            PriceType typeOverride, BigDecimal priceOverride, BigDecimal maxOverride) {
        return MasterServiceAssignment.builder()
                .id(UUID.randomUUID())
                .master(master)
                .serviceDefinition(sd)
                .priceTypeOverride(typeOverride)
                .priceOverride(priceOverride)
                .priceMaxOverride(maxOverride)
                .isActive(true)
                .build();
    }
}
