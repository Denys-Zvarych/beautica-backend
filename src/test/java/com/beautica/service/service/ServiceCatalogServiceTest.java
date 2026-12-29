package com.beautica.service.service;

import com.beautica.common.exception.BusinessException;
import com.beautica.common.exception.DuplicateServiceException;
import com.beautica.common.exception.ForbiddenException;
import com.beautica.common.exception.NotFoundException;
import com.beautica.master.entity.Master;
import com.beautica.master.entity.MasterType;
import com.beautica.master.repository.MasterRepository;
import com.beautica.notification.EmailService;
import com.beautica.salon.entity.Salon;
import com.beautica.salon.repository.SalonRepository;
import com.beautica.service.dto.AssignServiceToMasterRequest;
import com.beautica.service.dto.CreateServiceDefinitionRequest;
import com.beautica.service.dto.MasterServiceResponse;
import com.beautica.service.dto.SalonServiceCategoryGroup;
import com.beautica.service.dto.ServiceDefinitionResponse;
import com.beautica.service.entity.MasterServiceAssignment;
import com.beautica.service.entity.OwnerType;
import com.beautica.service.entity.PlatformCategoryStatus;
import com.beautica.service.entity.PriceType;
import com.beautica.service.entity.ServiceDefinition;
import com.beautica.service.entity.ServiceType;
import com.beautica.service.repository.MasterServiceRepository;
import com.beautica.service.repository.PlatformCategoryRepository;
import com.beautica.service.repository.ServiceRepository;
import com.beautica.service.service.CatalogCategoryLookup;
import com.beautica.user.User;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.cache.CacheManager;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("ServiceCatalogService — unit")
class ServiceCatalogServiceTest {

    /**
     * The authenticated actor id every service call under test is invoked with.
     * {@code authz} is a mock, so its {@code enforce*} guards are no-ops here — the point
     * of a named constant is that the VERIFICATIONS below can assert the exact actor the
     * production code passed to the authorization service (2026-09-13 audit, Q17).
     */
    private static final UUID ACTOR_ID = UUID.fromString("0000ac70-0000-4000-8000-000000000001");

    /** The page the controller supplies by default (@PageableDefault(size = 200)) — P7. */
    private static final Pageable DEFAULT_PAGE = PageRequest.of(0, 200);

    // ── Constructor-wiring collaborators (2026-09-13 audit, Q19) ────────────────────────────────
    //
    // Some of the mocks below are never stubbed and never verified by this file. That is NOT dead
    // weight and they must NOT be deleted: ServiceCatalogService is @RequiredArgsConstructor, so a
    // missing @Mock makes Mockito inject NULL for that parameter (and a missing @MockitoBean makes the
    // Spring context fail to start). An inert mock returns a default; a null NPEs the moment any
    // future test reaches the collaborator. The audit's own S1 fix proved this the hard way — adding
    // the AuthorizationService guard to the bulk path NPE'd every salon-branch test in
    // ServiceCatalogServiceBulkCreateTest because that file had no authz mock at all.
    //
    // The ONE genuinely removable case was MasterCachePrefixEvictor: it was a never-read field on
    // the PRODUCTION class too, so the fix was deleting the constructor parameter, not the mock.
    @Mock
    private ServiceRepository serviceRepository;

    @Mock
    private MasterServiceRepository masterServiceRepository;

    @Mock
    private SalonRepository salonRepository;

    @Mock
    private MasterRepository masterRepository;

    @Mock
    private ServiceTypeLookup serviceTypeLookup;

    @Mock
    private ServiceTypeSearchService serviceTypeSearchService;

    @Mock
    private CatalogCategoryLookup catalogCategoryLookup;

    @Mock
    private PlatformCategoryRepository platformCategoryRepository;

    @Mock
    private PlatformCategoryOrderLookup platformCategoryOrderLookup;

    @Mock
    private EmailService emailService;

    @Mock
    private CacheManager cacheManager;

    @Mock
    private com.beautica.common.security.AuthorizationService authz;

    @Mock
    private com.beautica.booking.service.SlotCalculationService slotCalculationService;

    @Mock
    private SalonCatalogCacheEvictor salonCatalogCacheEvictor;

    @Mock
    private com.beautica.common.cache.MasterProfileCacheEvictor masterProfileCacheEvictor;

    @Mock
    private com.beautica.master.service.MasterSearchVisibilityGuard searchVisibilityGuard;

    // Phase 307 D4 — unassignServiceFromMaster's per-assignment future-CONFIRMED-booking guard.
    // Only the unassign tests below stub these; every other test in this class throws (or
    // succeeds) before that guard is reached, so they never touch either mock.
    @Mock
    private com.beautica.booking.repository.BookingRepository bookingRepository;

    @Mock
    private java.time.Clock clock;

    @Mock
    private ServicePhotoBlobPurger servicePhotoBlobPurger;

    // Flush-time V233 race lookup; unstubbed = empty list = the pre-lookup 409 payload.
    @Mock
    private DuplicateServiceCopyLookup duplicateServiceCopyLookup;

    @InjectMocks
    private ServiceCatalogService serviceCatalogService;

    // Logback ListAppender — attached to ServiceCatalogService's logger only for the
    // getSalonMasterServices page-cap boundary tests below (Phase 309 audit-fix LOW-1).
    private ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> logAppender;

    @org.junit.jupiter.api.BeforeEach
    void attachLogAppender() {
        ch.qos.logback.classic.Logger serviceCatalogServiceLogger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(ServiceCatalogService.class);
        logAppender = new ch.qos.logback.core.read.ListAppender<>();
        logAppender.start();
        serviceCatalogServiceLogger.addAppender(logAppender);
    }

    @org.junit.jupiter.api.AfterEach
    void detachLogAppender() {
        ch.qos.logback.classic.Logger serviceCatalogServiceLogger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(ServiceCatalogService.class);
        serviceCatalogServiceLogger.detachAppender(logAppender);
        logAppender.stop();
    }

    // ── helpers ────────────────────────────────────────────────────────────────

    /**
     * A create request WITHOUT a service type (serviceTypeId + category both null). Since Phase
     * 16.x / V111 the service type is MANDATORY on every create path, so this request is now the
     * canonical INVALID one — every create entry point rejects it with 400 "Service type is
     * required" before touching the repository. Kept for the missing-type negative tests.
     */
    /** The partial unique index behind {@code DUPLICATE_SERVICE} (V121). */
    private static final String DUPLICATE_SERVICE_INDEX =
            DuplicateServiceViolations.DUPLICATE_SERVICE_INDEX;

    private CreateServiceDefinitionRequest buildCreateRequest() {
        return new CreateServiceDefinitionRequest(
                "Manicure",
                "Classic manicure",
                null,
                60,
                10,
                PriceType.FIXED,
                new BigDecimal("350.00"),
                null,
                null,
                null
        );
    }

    /**
     * A valid create request carrying a MANICURE service type — the happy-path shape now that
     * a service type is mandatory. The category matches the type's platform category so the
     * Phase 16.3 cross-field guard passes.
     */
    private CreateServiceDefinitionRequest buildTypedCreateRequest(UUID serviceTypeId) {
        return new CreateServiceDefinitionRequest(
                "Manicure",
                "Classic manicure",
                "MANICURE",
                60,
                10,
                PriceType.FIXED,
                new BigDecimal("350.00"),
                null,
                null,
                serviceTypeId
        );
    }

    /**
     * Stubs {@code serviceTypeLookup}/{@code platformCategoryRepository} for a valid, active MANICURE
     * type. Only the calls the create flow actually makes are stubbed (active + category checks +
     * lookup) so strict stubbing stays satisfied when the request name is non-blank and the saved
     * mock carries no serviceType.
     */
    private ServiceType stubActiveManicureType(UUID serviceTypeId) {
        ServiceType serviceType = mock(ServiceType.class);
        when(serviceType.isActive()).thenReturn(true);
        when(serviceType.getPlatformCategoryName()).thenReturn("MANICURE");
        when(platformCategoryRepository.existsByNameAndActiveTrueAndStatus(
                "MANICURE", PlatformCategoryStatus.APPROVED)).thenReturn(true);
        when(serviceTypeLookup.getById(serviceTypeId)).thenReturn(serviceType);
        return serviceType;
    }

    private ServiceDefinition buildSavedDefinition(UUID salonId) {
        return ServiceDefinition.builder()
                .id(UUID.randomUUID())
                .ownerType(OwnerType.SALON)
                .ownerId(salonId)
                .name("Manicure")
                .baseDurationMinutes(60)
                .bufferMinutesAfter(10)
                .isActive(true)
                .build();
    }

    // ── addServiceToSalon ──────────────────────────────────────────────────────

    @Test
    @DisplayName("creates ServiceDefinition when owner adds a salon service (with mandatory service type)")
    void should_createServiceDefinition_when_ownerAddsSalonService() {
        UUID salonId = UUID.randomUUID();
        UUID serviceTypeId = UUID.randomUUID();

        ServiceDefinition savedDef = buildSavedDefinition(salonId);

        when(salonRepository.existsById(salonId)).thenReturn(true);
        stubActiveManicureType(serviceTypeId);
        when(serviceRepository.saveAndFlush(any(ServiceDefinition.class))).thenReturn(savedDef);

        ServiceDefinitionResponse result = serviceCatalogService.addServiceToSalon(
                salonId, buildTypedCreateRequest(serviceTypeId));

        assertThat(result).isNotNull();
        assertThat(result.id()).as("id must be populated from the saved entity").isNotNull();
        assertThat(result.name()).as("name must match the request input").isEqualTo("Manicure");
        assertThat(result.isActive()).as("newly created service definition must be active").isTrue();

        ArgumentCaptor<ServiceDefinition> captor = ArgumentCaptor.forClass(ServiceDefinition.class);
        verify(serviceRepository).saveAndFlush(captor.capture());
        assertThat(captor.getValue().getOwnerType()).isEqualTo(OwnerType.SALON);
        assertThat(captor.getValue().getOwnerId()).isEqualTo(salonId);
    }

    @Test
    @DisplayName("throws NotFoundException when salon does not exist on service add")
    void should_throwNotFound_when_salonDoesNotExistOnServiceAdd() {
        UUID salonId = UUID.randomUUID();

        when(salonRepository.existsById(salonId)).thenReturn(false);

        assertThatThrownBy(() ->
                serviceCatalogService.addServiceToSalon(salonId, buildCreateRequest()))
                .isInstanceOf(NotFoundException.class);

        verify(serviceRepository, never()).saveAndFlush(any());
    }

    // ── duplicate-service guard (V233 ux_service_def_owner_type_duration_name_active) ─

    @Test
    @DisplayName("throws DUPLICATE_SERVICE 409 when the salon already offers this service type")
    void should_throwDuplicateService_when_salonAlreadyOffersServiceType() {
        UUID salonId = UUID.randomUUID();
        UUID serviceTypeId = UUID.randomUUID();
        UUID existingDefId = UUID.randomUUID();

        when(salonRepository.existsById(salonId)).thenReturn(true);
        ServiceType serviceType = stubActiveManicureType(serviceTypeId);
        when(serviceType.getId()).thenReturn(serviceTypeId);
        when(serviceType.getNameUk()).thenReturn("Класичне нарощення");
        when(serviceRepository.findActiveDuplicateId(
                OwnerType.SALON, salonId, serviceTypeId, 60, "Manicure", null))
                .thenReturn(Optional.of(existingDefId));

        assertThatThrownBy(() ->
                serviceCatalogService.addServiceToSalon(salonId, buildTypedCreateRequest(serviceTypeId)))
                .isInstanceOf(DuplicateServiceException.class)
                .satisfies(ex -> {
                    DuplicateServiceException dup = (DuplicateServiceException) ex;
                    assertThat(dup.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(dup.getExistingServiceDefId())
                            .as("client must be able to deep-link to the existing service")
                            .isEqualTo(existingDefId);
                    assertThat(dup.getServiceName()).isEqualTo("Класичне нарощення");
                });

        verify(serviceRepository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("phase 464 D3 — price is irrelevant: same type, same duration and same name at another price is still a duplicate")
    void should_throwDuplicateService_when_sameCopySubmittedWithDifferentPrice() {
        UUID masterId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID serviceTypeId = UUID.randomUUID();

        Master master = mock(Master.class);
        when(master.getId()).thenReturn(masterId);
        when(master.getMasterType()).thenReturn(MasterType.INDEPENDENT_MASTER);
        when(masterRepository.findByUserId(userId)).thenReturn(Optional.of(master));

        ServiceType serviceType = stubActiveManicureType(serviceTypeId);
        when(serviceType.getId()).thenReturn(serviceTypeId);
        when(serviceType.getNameUk()).thenReturn("Класичне нарощення");
        when(serviceRepository.findActiveDuplicateId(
                OwnerType.INDEPENDENT_MASTER, masterId, serviceTypeId, 60, "Manicure", null))
                .thenReturn(Optional.of(UUID.randomUUID()));

        // Deliberately a DIFFERENT price (999.00 vs the helper's 350.00), same duration and name.
        CreateServiceDefinitionRequest differentPrice = new CreateServiceDefinitionRequest(
                "Manicure", "Classic manicure", "MANICURE", 60, 10,
                PriceType.FIXED, new BigDecimal("999.00"), null, null, serviceTypeId);

        assertThatThrownBy(() ->
                serviceCatalogService.addIndependentMasterService(userId, differentPrice))
                .isInstanceOf(DuplicateServiceException.class);

        verify(serviceRepository, never()).save(any());
    }

    @Test
    @DisplayName("phase 464 — the guard is keyed by the copy: it is queried with the request's duration and effective name")
    void should_queryGuardWithDurationAndEffectiveName_when_creatingSalonService() {
        UUID salonId = UUID.randomUUID();
        UUID serviceTypeId = UUID.randomUUID();

        when(salonRepository.existsById(salonId)).thenReturn(true);
        ServiceType serviceType = stubActiveManicureType(serviceTypeId);
        when(serviceType.getId()).thenReturn(serviceTypeId);
        when(serviceType.getNameUk()).thenReturn("Класичне нарощення");
        when(serviceRepository.saveAndFlush(any(ServiceDefinition.class))).thenAnswer(inv -> inv.getArgument(0));

        // No name in the request → the effective (stored) name is the type's nameUk.
        CreateServiceDefinitionRequest unnamed90 = new CreateServiceDefinitionRequest(
                null, null, "MANICURE", 90, 10,
                PriceType.FIXED, new BigDecimal("350.00"), null, null, serviceTypeId);

        serviceCatalogService.addServiceToSalon(salonId, unnamed90);

        verify(serviceRepository).findActiveDuplicateId(
                OwnerType.SALON, salonId, serviceTypeId, 90, "Класичне нарощення", null);
    }

    @Test
    @DisplayName("translates the index violation into DUPLICATE_SERVICE when the pre-check loses the race")
    void should_translateIndexViolation_when_preCheckRaces() {
        UUID salonId = UUID.randomUUID();
        UUID serviceTypeId = UUID.randomUUID();

        when(salonRepository.existsById(salonId)).thenReturn(true);
        ServiceType serviceType = stubActiveManicureType(serviceTypeId);
        when(serviceType.getId()).thenReturn(serviceTypeId);
        // Pre-check passes (a concurrent transaction has not committed yet)…
        when(serviceRepository.findActiveDuplicateId(
                OwnerType.SALON, salonId, serviceTypeId, 60, "Manicure", null))
                .thenReturn(Optional.empty());
        // …and the DB index is the one that catches it at flush.
        when(serviceRepository.saveAndFlush(any(ServiceDefinition.class)))
                .thenThrow(DuplicateServiceViolations.violationOf(DUPLICATE_SERVICE_INDEX));

        assertThatThrownBy(() ->
                serviceCatalogService.addServiceToSalon(salonId, buildTypedCreateRequest(serviceTypeId)))
                .isInstanceOf(DuplicateServiceException.class)
                .satisfies(ex -> {
                    DuplicateServiceException dup = (DuplicateServiceException) ex;
                    assertThat(dup.getExistingServiceDefId())
                            .as("the index reports the constraint, not the surviving row")
                            .isNull();
                    // serviceName is NOT null on this path, contrary to the obvious reading of
                    // "the index caught it": the transaction is aborted so nothing can be looked
                    // up, but the name the caller just SUBMITTED is still in memory and is what
                    // ships. This is the wire value DuplicateServiceResponse's @Schema documents.
                    assertThat(dup.getServiceName())
                            .as("the race path still names the service, from the submitted request")
                            .isEqualTo("Manicure");
                });
    }

    @Test
    @DisplayName("translates the index violation into DUPLICATE_SERVICE on the independent-master "
            + "path too, where the flush is DEFERRED until after the assignment insert")
    void should_translateIndexViolation_when_preCheckRacesOnTheDeferredFlushPath() {
        UUID masterId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID serviceTypeId = UUID.randomUUID();

        Master master = mock(Master.class);
        when(master.getId()).thenReturn(masterId);
        when(master.getMasterType()).thenReturn(MasterType.INDEPENDENT_MASTER);
        when(masterRepository.findByUserId(userId)).thenReturn(Optional.of(master));

        ServiceType serviceType = stubActiveManicureType(serviceTypeId);
        when(serviceType.getId()).thenReturn(serviceTypeId);
        // Pre-check passes (a concurrent transaction has not committed yet)…
        when(serviceRepository.findActiveDuplicateId(
                OwnerType.INDEPENDENT_MASTER, masterId, serviceTypeId, 60, "Manicure", null))
                .thenReturn(Optional.empty());
        // …and the DB index catches it at the DEFERRED flush. This path no longer goes through
        // saveAndFlush: the definition and the assignment are saved plainly and one explicit
        // flush emits both, so the violation must still be classified from THERE. Without the
        // flush sitting inside the same try/catch it would surface at commit — outside any catch
        // — and degrade to the generic 409 with no data.code for the client to branch on.
        when(serviceRepository.save(any(ServiceDefinition.class))).thenAnswer(inv -> inv.getArgument(0));
        doThrow(DuplicateServiceViolations.violationOf(DUPLICATE_SERVICE_INDEX))
                .when(serviceRepository).flush();

        assertThatThrownBy(() ->
                serviceCatalogService.addIndependentMasterService(userId, buildTypedCreateRequest(serviceTypeId)))
                .isInstanceOf(DuplicateServiceException.class)
                .satisfies(ex -> {
                    DuplicateServiceException dup = (DuplicateServiceException) ex;
                    assertThat(dup.getExistingServiceDefId())
                            .as("the committed-winner lookup found nothing (unstubbed) → null id fallback")
                            .isNull();
                    // Fallback payload: the SUBMITTED name survives even when the lookup finds no
                    // winner — the deferred flush here knows exactly which single row it queued.
                    assertThat(dup.getServiceName())
                            .as("the deferred-flush race path still names the service")
                            .isEqualTo("Manicure");
                });

        // The whole point of deferring: the assignment insert is queued BEFORE the single flush,
        // so both statements leave in one flush cycle rather than two round-trips.
        verify(masterServiceRepository).save(any(MasterServiceAssignment.class));
        verify(serviceRepository).flush();
        verify(serviceRepository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("rethrows a foreign-key violation untouched even when the caller stuffed the duplicate-index name into a free-text field")
    void should_rethrowGenericViolation_when_userFieldContainsIndexName() {
        UUID salonId = UUID.randomUUID();
        UUID serviceTypeId = UUID.randomUUID();

        // The attacker's payload: the duplicate index's name, verbatim, in a free-text field.
        CreateServiceDefinitionRequest request = new CreateServiceDefinitionRequest(
                "Manicure",
                DUPLICATE_SERVICE_INDEX,
                "MANICURE",
                60,
                10,
                PriceType.FIXED,
                new BigDecimal("350.00"),
                null,
                null,
                serviceTypeId);

        when(salonRepository.existsById(salonId)).thenReturn(true);
        ServiceType serviceType = stubActiveManicureType(serviceTypeId);
        when(serviceType.getId()).thenReturn(serviceTypeId);
        when(serviceRepository.findActiveDuplicateId(
                OwnerType.SALON, salonId, serviceTypeId, 60, "Manicure", null))
                .thenReturn(Optional.empty());
        // A DIFFERENT constraint fails, but PgJDBC renders the offending row — description and
        // all — into the message, so the message now contains the duplicate index's name while
        // getConstraintName() correctly reports the FK. Classification must follow the structured
        // field, never the message, or the caller gets to pick their own error code.
        when(serviceRepository.saveAndFlush(any(ServiceDefinition.class)))
                .thenThrow(DuplicateServiceViolations.violationOf(
                        "service_definitions_service_type_id_fkey",
                        "ERROR: insert or update on table \"service_definitions\" violates foreign key "
                                + "constraint \"service_definitions_service_type_id_fkey\"\n"
                                + "  Detail: Failing row contains (…, Manicure, "
                                + DUPLICATE_SERVICE_INDEX + ", …)."));

        assertThatThrownBy(() -> serviceCatalogService.addServiceToSalon(salonId, request))
                .as("a caller-supplied string must not be able to buy a DUPLICATE_SERVICE 409")
                .isInstanceOf(DataIntegrityViolationException.class)
                .isNotInstanceOf(DuplicateServiceException.class);
    }

    @Test
    @DisplayName("rethrows an unrelated integrity violation untouched (generic handler keeps its opacity)")
    void should_rethrowUnrelatedIntegrityViolation_when_notTheDuplicateIndex() {
        UUID salonId = UUID.randomUUID();
        UUID serviceTypeId = UUID.randomUUID();

        when(salonRepository.existsById(salonId)).thenReturn(true);
        ServiceType serviceType = stubActiveManicureType(serviceTypeId);
        when(serviceType.getId()).thenReturn(serviceTypeId);
        when(serviceRepository.findActiveDuplicateId(
                OwnerType.SALON, salonId, serviceTypeId, 60, "Manicure", null))
                .thenReturn(Optional.empty());
        when(serviceRepository.saveAndFlush(any(ServiceDefinition.class)))
                .thenThrow(DuplicateServiceViolations.violationOf("service_definitions_service_type_id_fkey"));

        assertThatThrownBy(() ->
                serviceCatalogService.addServiceToSalon(salonId, buildTypedCreateRequest(serviceTypeId)))
                .isInstanceOf(DataIntegrityViolationException.class)
                .isNotInstanceOf(DuplicateServiceException.class);
    }

    // ── assignServiceToMaster ──────────────────────────────────────────────────

    @Test
    @DisplayName("creates MasterServiceAssignment when request is valid")
    void should_createMasterServiceAssignment_when_validAssignRequest() {
        UUID salonId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();
        UUID serviceDefId = UUID.randomUUID();

        Salon salon = mock(Salon.class);
        when(salon.getId()).thenReturn(salonId);

        Master master = mock(Master.class);
        when(master.getId()).thenReturn(masterId);
        when(master.getSalon()).thenReturn(salon);

        ServiceDefinition serviceDef = mock(ServiceDefinition.class);
        when(serviceDef.getId()).thenReturn(serviceDefId);
        when(serviceDef.getOwnerType()).thenReturn(OwnerType.SALON);
        when(serviceDef.getOwnerId()).thenReturn(salonId);
        when(serviceDef.getBasePrice()).thenReturn(new BigDecimal("350.00"));
        when(serviceDef.getBaseDurationMinutes()).thenReturn(60);
        // Phase 313 D1 — assignServiceToMaster now guards on this; every test that expects the
        // method to proceed past the ownership check must stub it true.
        when(serviceDef.isActive()).thenReturn(true);

        MasterServiceAssignment savedAssignment = mock(MasterServiceAssignment.class);
        when(savedAssignment.getId()).thenReturn(UUID.randomUUID());
        when(savedAssignment.getMaster()).thenReturn(master);
        when(savedAssignment.getServiceDefinition()).thenReturn(serviceDef);
        when(savedAssignment.isActive()).thenReturn(true);

        when(masterRepository.findById(masterId)).thenReturn(Optional.of(master));
        when(serviceRepository.findByIdWithServiceType(serviceDefId)).thenReturn(Optional.of(serviceDef));
        when(masterServiceRepository.findByMasterIdAndServiceDefinitionId(masterId, serviceDefId))
                .thenReturn(Optional.empty());
        when(masterServiceRepository.save(any(MasterServiceAssignment.class))).thenReturn(savedAssignment);

        AssignServiceToMasterRequest request = new AssignServiceToMasterRequest(serviceDefId, null, null, null, null);

        MasterServiceResponse result = serviceCatalogService.assignServiceToMaster(
                ACTOR_ID, salonId, masterId, request);

        assertThat(result).isNotNull();
        assertThat(result.masterId())
                .as("masterId on response must match the master used in the request")
                .isEqualTo(masterId);
        assertThat(result.serviceDefinition().id())
                .as("serviceDefinitionId on response must match the serviceDefId used in the request")
                .isEqualTo(serviceDefId);
        assertThat(result.isActive())
                .as("isActive on response must be true as returned by the saved assignment")
                .isTrue();
        verify(masterServiceRepository).save(any(MasterServiceAssignment.class));
        // MEDIUM-1: service must refresh the pre-computed min_effective_price index after saving the assignment.
        verify(masterRepository).refreshMinEffectivePrice(masterId);
    }

    @Test
    @DisplayName("does not throw LazyInitializationException and populates serviceTypeNameUk when the "
            + "assigned service definition has a serviceType (regression for the findById/findByIdWithServiceType bug)")
    void should_populateServiceTypeNameUk_when_assignedServiceDefinitionHasServiceType() {
        UUID salonId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();
        UUID serviceDefId = UUID.randomUUID();
        UUID serviceTypeId = UUID.randomUUID();

        Salon salon = mock(Salon.class);
        when(salon.getId()).thenReturn(salonId);

        Master master = mock(Master.class);
        when(master.getId()).thenReturn(masterId);
        when(master.getSalon()).thenReturn(salon);

        // Mirrors production: ServiceDefinition.serviceType is a lazy @ManyToOne. In production this
        // would be an uninitialized Hibernate proxy unless the repository eagerly fetches it via
        // findByIdWithServiceType (LEFT JOIN FETCH). Mockito mocks can't reproduce the proxy/session
        // detachment itself, but this test pins the service to call findByIdWithServiceType (not the
        // plain findById) and asserts the resulting DTO is fully populated — if the service regresses
        // to findById, this stub is never hit, findByIdWithServiceType returns empty by default, and
        // the call throws NotFoundException instead of succeeding.
        ServiceType serviceType = mock(ServiceType.class);
        when(serviceType.getId()).thenReturn(serviceTypeId);
        when(serviceType.getNameUk()).thenReturn("Манікюр");

        ServiceDefinition serviceDef = mock(ServiceDefinition.class);
        when(serviceDef.getId()).thenReturn(serviceDefId);
        when(serviceDef.getOwnerType()).thenReturn(OwnerType.SALON);
        when(serviceDef.getOwnerId()).thenReturn(salonId);
        when(serviceDef.getBasePrice()).thenReturn(new BigDecimal("350.00"));
        when(serviceDef.getBaseDurationMinutes()).thenReturn(60);
        when(serviceDef.getServiceType()).thenReturn(serviceType);
        // Phase 313 D1 — must proceed past the guard for this test to reach the assignment save.
        when(serviceDef.isActive()).thenReturn(true);

        MasterServiceAssignment savedAssignment = mock(MasterServiceAssignment.class);
        when(savedAssignment.getId()).thenReturn(UUID.randomUUID());
        when(savedAssignment.getMaster()).thenReturn(master);
        when(savedAssignment.getServiceDefinition()).thenReturn(serviceDef);
        when(savedAssignment.isActive()).thenReturn(true);

        when(masterRepository.findById(masterId)).thenReturn(Optional.of(master));
        when(serviceRepository.findByIdWithServiceType(serviceDefId)).thenReturn(Optional.of(serviceDef));
        when(masterServiceRepository.findByMasterIdAndServiceDefinitionId(masterId, serviceDefId))
                .thenReturn(Optional.empty());
        when(masterServiceRepository.save(any(MasterServiceAssignment.class))).thenReturn(savedAssignment);

        AssignServiceToMasterRequest request = new AssignServiceToMasterRequest(serviceDefId, null, null, null, null);

        MasterServiceResponse result = serviceCatalogService.assignServiceToMaster(
                ACTOR_ID, salonId, masterId, request);

        assertThat(result).isNotNull();
        assertThat(result.serviceDefinition().serviceTypeId())
                .as("serviceTypeId must be lifted from the assigned service definition's serviceType")
                .isEqualTo(serviceTypeId);
        assertThat(result.serviceDefinition().serviceTypeNameUk())
                .as("serviceTypeNameUk must be populated, not null, when the service definition has a serviceType")
                .isEqualTo("Манікюр");
        assertThat(result.serviceTypeNameUk())
                .as("serviceTypeNameUk must also be lifted onto the top-level MasterServiceResponse")
                .isEqualTo("Манікюр");

        verify(serviceRepository).findByIdWithServiceType(serviceDefId);
        verify(serviceRepository, never()).findById(serviceDefId);
    }

    @Test
    @DisplayName("assignServiceToMaster — Phase 345: the owner-row guard's 403 propagates before any "
            + "definition lookup or write (SALON_ADMIN on the owner's own row)")
    void should_throwForbidden_when_ownerRowGuardDeniesAssign() {
        UUID salonId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();
        Salon salon = mock(Salon.class);
        when(salon.getId()).thenReturn(salonId);
        Master master = mock(Master.class);
        when(master.getSalon()).thenReturn(salon);
        when(masterRepository.findById(masterId)).thenReturn(Optional.of(master));
        doThrow(new ForbiddenException("Access denied"))
                .when(authz).enforceOwnerMasterRowWritableByOwnerOnly(ACTOR_ID, master);
        AssignServiceToMasterRequest request =
                new AssignServiceToMasterRequest(UUID.randomUUID(), null, null, null, null);

        assertThatThrownBy(() ->
                serviceCatalogService.assignServiceToMaster(ACTOR_ID, salonId, masterId, request))
                .isInstanceOf(ForbiddenException.class);

        verifyNoInteractions(serviceRepository);
        verify(masterServiceRepository, never()).save(any());
    }

    @Test
    @DisplayName("assignServiceToMaster — Phase 345 audit: the service-layer salon-management re-check "
            + "denies before the master is even loaded")
    void should_throwForbiddenBeforeAnyLoad_when_salonManagementRecheckDeniesAssign() {
        UUID salonId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();
        doThrow(new ForbiddenException("Access denied"))
                .when(authz).enforceCanManageSalon(ACTOR_ID, salonId);
        AssignServiceToMasterRequest request =
                new AssignServiceToMasterRequest(UUID.randomUUID(), null, null, null, null);

        assertThatThrownBy(() ->
                serviceCatalogService.assignServiceToMaster(ACTOR_ID, salonId, masterId, request))
                .isInstanceOf(ForbiddenException.class);

        verifyNoInteractions(masterRepository, serviceRepository, masterServiceRepository);
    }

    @Test
    @DisplayName("assignServiceToMaster — Phase 345 audit: the happy path re-proves salon management "
            + "for the caller-supplied actor")
    void should_reCheckSalonManagement_when_assignSucceeds() {
        UUID salonId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();
        UUID serviceDefId = UUID.randomUUID();
        Salon salon = mock(Salon.class);
        when(salon.getId()).thenReturn(salonId);
        Master master = mock(Master.class);
        when(master.getId()).thenReturn(masterId);
        when(master.getSalon()).thenReturn(salon);
        ServiceDefinition serviceDef = mock(ServiceDefinition.class);
        when(serviceDef.getId()).thenReturn(serviceDefId);
        when(serviceDef.getOwnerType()).thenReturn(OwnerType.SALON);
        when(serviceDef.getOwnerId()).thenReturn(salonId);
        when(serviceDef.getBasePrice()).thenReturn(new BigDecimal("350.00"));
        when(serviceDef.getBaseDurationMinutes()).thenReturn(60);
        when(serviceDef.isActive()).thenReturn(true);
        MasterServiceAssignment savedAssignment = mock(MasterServiceAssignment.class);
        when(savedAssignment.getId()).thenReturn(UUID.randomUUID());
        when(savedAssignment.getMaster()).thenReturn(master);
        when(savedAssignment.getServiceDefinition()).thenReturn(serviceDef);
        when(savedAssignment.isActive()).thenReturn(true);
        when(masterRepository.findById(masterId)).thenReturn(Optional.of(master));
        when(serviceRepository.findByIdWithServiceType(serviceDefId)).thenReturn(Optional.of(serviceDef));
        when(masterServiceRepository.findByMasterIdAndServiceDefinitionId(masterId, serviceDefId))
                .thenReturn(Optional.empty());
        when(masterServiceRepository.save(any(MasterServiceAssignment.class))).thenReturn(savedAssignment);
        AssignServiceToMasterRequest request = new AssignServiceToMasterRequest(serviceDefId, null, null, null, null);

        serviceCatalogService.assignServiceToMaster(ACTOR_ID, salonId, masterId, request);

        var order = org.mockito.Mockito.inOrder(authz, masterRepository);
        order.verify(authz).enforceCanManageSalon(ACTOR_ID, salonId);
        order.verify(masterRepository).findById(masterId);
    }

    @Test
    @DisplayName("unassignServiceFromMaster — Phase 345: the owner-row guard's 403 propagates before "
            + "the future-booking check or any write")
    void should_throwForbidden_when_ownerRowGuardDeniesUnassign() {
        UUID salonId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();
        UUID serviceDefId = UUID.randomUUID();
        Salon salon = mock(Salon.class);
        when(salon.getId()).thenReturn(salonId);
        Master master = mock(Master.class);
        when(master.getSalon()).thenReturn(salon);
        MasterServiceAssignment assignment = mock(MasterServiceAssignment.class);
        when(assignment.isActive()).thenReturn(true);
        when(assignment.getMaster()).thenReturn(master);
        when(masterServiceRepository.findByMasterIdAndServiceDefinitionId(masterId, serviceDefId))
                .thenReturn(Optional.of(assignment));
        doThrow(new ForbiddenException("Access denied"))
                .when(authz).enforceOwnerMasterRowWritableByOwnerOnly(ACTOR_ID, master);

        assertThatThrownBy(() ->
                serviceCatalogService.unassignServiceFromMaster(ACTOR_ID, salonId, masterId, serviceDefId))
                .isInstanceOf(ForbiddenException.class);

        verify(assignment, never()).setActive(false);
        verifyNoInteractions(bookingRepository);
        verify(masterServiceRepository, never()).save(any());
    }

    @Test
    @DisplayName("throws ForbiddenException when master belongs to a different salon")
    void should_throwForbidden_when_masterBelongsToAnotherSalon() {
        UUID salonId = UUID.randomUUID();
        UUID differentSalonId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();
        UUID serviceDefId = UUID.randomUUID();

        Salon differentSalon = mock(Salon.class);
        when(differentSalon.getId()).thenReturn(differentSalonId);

        Master master = mock(Master.class);
        when(master.getSalon()).thenReturn(differentSalon);

        when(masterRepository.findById(masterId)).thenReturn(Optional.of(master));

        AssignServiceToMasterRequest request = new AssignServiceToMasterRequest(serviceDefId, null, null, null, null);

        assertThatThrownBy(() ->
                serviceCatalogService.assignServiceToMaster(ACTOR_ID, salonId, masterId, request))
                .isInstanceOf(ForbiddenException.class);

        verify(masterServiceRepository, never()).save(any());
    }

    @Test
    @DisplayName("throws ForbiddenException when serviceDefId belongs to a different salon (cross-salon injection)")
    void should_throwForbidden_when_serviceDefBelongsToDifferentSalon() {
        UUID salonId = UUID.randomUUID();
        UUID attackerSalonId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();
        UUID serviceDefId = UUID.randomUUID();

        Salon salon = mock(Salon.class);
        when(salon.getId()).thenReturn(salonId);

        Master master = mock(Master.class);
        when(master.getSalon()).thenReturn(salon);

        // serviceDefId belongs to a *different* salon — the cross-salon injection vector
        ServiceDefinition foreignServiceDef = mock(ServiceDefinition.class);
        when(foreignServiceDef.getOwnerType()).thenReturn(OwnerType.SALON);
        when(foreignServiceDef.getOwnerId()).thenReturn(attackerSalonId);

        when(masterRepository.findById(masterId)).thenReturn(Optional.of(master));
        when(serviceRepository.findByIdWithServiceType(serviceDefId)).thenReturn(Optional.of(foreignServiceDef));

        AssignServiceToMasterRequest request = new AssignServiceToMasterRequest(serviceDefId, null, null, null, null);

        assertThatThrownBy(() ->
                serviceCatalogService.assignServiceToMaster(ACTOR_ID, salonId, masterId, request))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining("does not belong to this salon");

        verify(masterServiceRepository, never()).save(any());
    }

    @Test
    @DisplayName("Phase 313 D2: throws the TYPED DuplicateServiceException (not a bare "
            + "BusinessException) carrying serviceName + existingServiceDefId when service already "
            + "assigned to master")
    void should_throwTypedDuplicateServiceException_when_serviceAlreadyAssignedToMaster() {
        UUID salonId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();
        UUID serviceDefId = UUID.randomUUID();

        Salon salon = mock(Salon.class);
        when(salon.getId()).thenReturn(salonId);

        Master master = mock(Master.class);
        when(master.getSalon()).thenReturn(salon);

        ServiceDefinition serviceDef = mock(ServiceDefinition.class);
        when(serviceDef.getId()).thenReturn(serviceDefId);
        when(serviceDef.getOwnerType()).thenReturn(OwnerType.SALON);
        when(serviceDef.getOwnerId()).thenReturn(salonId);
        when(serviceDef.getName()).thenReturn("Манікюр");
        when(serviceDef.isActive()).thenReturn(true);

        MasterServiceAssignment activeAssignment = mock(MasterServiceAssignment.class);
        when(activeAssignment.isActive()).thenReturn(true);

        when(masterRepository.findById(masterId)).thenReturn(Optional.of(master));
        when(serviceRepository.findByIdWithServiceType(serviceDefId)).thenReturn(Optional.of(serviceDef));
        when(masterServiceRepository.findByMasterIdAndServiceDefinitionId(masterId, serviceDefId))
                .thenReturn(Optional.of(activeAssignment));

        AssignServiceToMasterRequest request = new AssignServiceToMasterRequest(serviceDefId, null, null, null, null);

        assertThatThrownBy(() ->
                serviceCatalogService.assignServiceToMaster(ACTOR_ID, salonId, masterId, request))
                .isInstanceOf(DuplicateServiceException.class)
                .satisfies(ex -> {
                    DuplicateServiceException dup = (DuplicateServiceException) ex;
                    assertThat(dup.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(dup.getServiceName())
                            .as("D2 — serviceName is the definition's OWN name, not the type's")
                            .isEqualTo("Манікюр");
                    assertThat(dup.getExistingServiceDefId())
                            .as("D2 — existingServiceDefId is the definition the caller just named")
                            .isEqualTo(serviceDefId);
                });

        verify(masterServiceRepository, never()).save(any());
    }

    @Test
    @DisplayName("Phase 313 D1: throws NotFoundException (not 201) when the service definition is "
            + "deactivated (is_active = false), even though ownership and everything else is valid")
    void should_throwNotFound_when_serviceDefinitionIsDeactivated() {
        UUID salonId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();
        UUID serviceDefId = UUID.randomUUID();

        Salon salon = mock(Salon.class);
        when(salon.getId()).thenReturn(salonId);

        Master master = mock(Master.class);
        when(master.getSalon()).thenReturn(salon);

        ServiceDefinition serviceDef = mock(ServiceDefinition.class);
        when(serviceDef.getOwnerType()).thenReturn(OwnerType.SALON);
        when(serviceDef.getOwnerId()).thenReturn(salonId);
        when(serviceDef.isActive()).thenReturn(false);

        when(masterRepository.findById(masterId)).thenReturn(Optional.of(master));
        when(serviceRepository.findByIdWithServiceType(serviceDefId)).thenReturn(Optional.of(serviceDef));

        AssignServiceToMasterRequest request = new AssignServiceToMasterRequest(serviceDefId, null, null, null, null);

        assertThatThrownBy(() ->
                serviceCatalogService.assignServiceToMaster(ACTOR_ID, salonId, masterId, request))
                .isInstanceOf(NotFoundException.class);

        // D1 must fire before the assignment lookup is ever consulted — no reactivation branch
        // (D3) can run for a definition that is gone.
        verify(masterServiceRepository, never()).findByMasterIdAndServiceDefinitionId(any(), any());
        verify(masterServiceRepository, never()).save(any());
    }

    @Test
    @DisplayName("Phase 313 D1 (QA addition): throws NotFoundException, not DuplicateServiceException, "
            + "when the master ALREADY ACTIVELY offers the now-deactivated definition — D1 must win "
            + "over D2's duplicate branch too, not merely over D3's reactivation branch (case 8 covers "
            + "only the inactive-assignment side of that boundary)")
    void should_throwNotFound_notDuplicate_when_definitionDeactivatedWhileAssignmentStaysActive() {
        UUID salonId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();
        UUID serviceDefId = UUID.randomUUID();

        Salon salon = mock(Salon.class);
        when(salon.getId()).thenReturn(salonId);

        Master master = mock(Master.class);
        when(master.getSalon()).thenReturn(salon);

        ServiceDefinition serviceDef = mock(ServiceDefinition.class);
        when(serviceDef.getOwnerType()).thenReturn(OwnerType.SALON);
        when(serviceDef.getOwnerId()).thenReturn(salonId);
        when(serviceDef.isActive()).thenReturn(false);

        // An ACTIVE existing assignment for this exact pair — deliberately lenient: under the
        // CORRECT implementation D1 fires before this repository call is ever made, so the stub
        // must not trip Mockito's strict-stubs UnnecessaryStubbingException. If a future
        // regression moves D1's guard so it only runs in the "no assignment" / "inactive
        // assignment" branches (exactly the two states cases 1 and 8 exercise), this stub IS
        // consulted, the duplicate branch fires, and the assertion below goes red.
        MasterServiceAssignment activeAssignment = mock(MasterServiceAssignment.class);
        org.mockito.Mockito.lenient().when(activeAssignment.isActive()).thenReturn(true);
        org.mockito.Mockito.lenient()
                .when(masterServiceRepository.findByMasterIdAndServiceDefinitionId(masterId, serviceDefId))
                .thenReturn(Optional.of(activeAssignment));

        when(masterRepository.findById(masterId)).thenReturn(Optional.of(master));
        when(serviceRepository.findByIdWithServiceType(serviceDefId)).thenReturn(Optional.of(serviceDef));

        AssignServiceToMasterRequest request = new AssignServiceToMasterRequest(serviceDefId, null, null, null, null);

        assertThatThrownBy(() ->
                serviceCatalogService.assignServiceToMaster(ACTOR_ID, salonId, masterId, request))
                .as("an existing ACTIVE assignment must not route this into D2's duplicate branch "
                        + "once the definition itself is deactivated")
                .isInstanceOf(NotFoundException.class)
                .isNotInstanceOf(DuplicateServiceException.class);

        verify(masterServiceRepository, never()).save(any());
    }

    @Test
    @DisplayName("Phase 313 D1 ordering: a foreign salon's deactivated definition still throws "
            + "ForbiddenException, not NotFoundException — the ownership check runs first")
    void should_throwForbidden_notNotFound_when_deactivatedServiceDefBelongsToDifferentSalon() {
        UUID salonId = UUID.randomUUID();
        UUID attackerSalonId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();
        UUID serviceDefId = UUID.randomUUID();

        Salon salon = mock(Salon.class);
        when(salon.getId()).thenReturn(salonId);

        Master master = mock(Master.class);
        when(master.getSalon()).thenReturn(salon);

        ServiceDefinition foreignServiceDef = mock(ServiceDefinition.class);
        when(foreignServiceDef.getOwnerType()).thenReturn(OwnerType.SALON);
        when(foreignServiceDef.getOwnerId()).thenReturn(attackerSalonId);
        // Deliberately NOT stubbing isActive(): the 403 must fire from the ownership mismatch
        // alone, without D1's isActive() guard ever being consulted — asserting that would be an
        // unnecessary stubbing under Mockito's strict stubs, which is itself the proof that D1's
        // check is unreached here.

        when(masterRepository.findById(masterId)).thenReturn(Optional.of(master));
        when(serviceRepository.findByIdWithServiceType(serviceDefId)).thenReturn(Optional.of(foreignServiceDef));

        AssignServiceToMasterRequest request = new AssignServiceToMasterRequest(serviceDefId, null, null, null, null);

        assertThatThrownBy(() ->
                serviceCatalogService.assignServiceToMaster(ACTOR_ID, salonId, masterId, request))
                .as("a caller probing another salon's id must get 403, not a 404 that would "
                        + "confirm the id exists")
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining("does not belong to this salon");

        verify(masterServiceRepository, never()).save(any());
        verify(foreignServiceDef, never())
                .isActive();
    }

    // ── unassignServiceFromMaster (Phase 307 perf audit MEDIUM-1/2, LOW-6) ──────

    /**
     * Phase-307 perf audit LOW-6 — no test previously asserted that the two 404s
     * {@code unassignServiceFromMaster} can throw carry DISTINCT internal messages.
     * {@code GlobalExceptionHandler} deliberately genericises every {@code NotFoundException} to
     * {@code "Resource not found"} at the HTTP boundary (never echo internal messages — anti-bug
     * §I/§N), so the only place the distinction is observable at all is here, against the raw
     * exception the service throws — which is exactly the layer MEDIUM-1/2's cold-path
     * {@code notFoundForUnassign} fallback could silently collapse.
     */
    @Test
    @DisplayName("unassignServiceFromMaster throws NotFoundException naming the MASTER when the "
            + "master row itself does not exist (Phase 307 LOW-6)")
    void should_throwNotFoundNamingMaster_when_masterDoesNotExistForUnassign() {
        UUID salonId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();
        UUID serviceDefId = UUID.randomUUID();

        when(masterServiceRepository.findByMasterIdAndServiceDefinitionId(masterId, serviceDefId))
                .thenReturn(Optional.empty());
        when(masterRepository.existsById(masterId)).thenReturn(false);

        assertThatThrownBy(() ->
                serviceCatalogService.unassignServiceFromMaster(ACTOR_ID, salonId, masterId, serviceDefId))
                .isInstanceOf(NotFoundException.class)
                .hasMessageContaining("Master not found")
                .hasMessageContaining(masterId.toString());
    }

    @Test
    @DisplayName("unassignServiceFromMaster throws NotFoundException naming the ASSIGNMENT when the "
            + "master exists but has no active assignment for the pair (Phase 307 LOW-6)")
    void should_throwNotFoundNamingAssignment_when_masterExistsWithNoActiveAssignment() {
        UUID salonId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();
        UUID serviceDefId = UUID.randomUUID();

        when(masterServiceRepository.findByMasterIdAndServiceDefinitionId(masterId, serviceDefId))
                .thenReturn(Optional.empty());
        when(masterRepository.existsById(masterId)).thenReturn(true);

        assertThatThrownBy(() ->
                serviceCatalogService.unassignServiceFromMaster(ACTOR_ID, salonId, masterId, serviceDefId))
                .isInstanceOf(NotFoundException.class)
                .hasMessageContaining("No active assignment")
                .satisfies(ex -> assertThat(ex.getMessage())
                        .as("must NOT be collapsed to the master-not-found message")
                        .doesNotContain("Master not found"));
    }

    /**
     * Phase-307 audit "judgement call" item — {@code MasterServiceUnassignIT} case 17 documents
     * that the definition-ownerId re-check added alongside the security audit is unreachable via
     * the public API today: the write-path invariant means a {@code master_services} row can only
     * ever link a master to a same-salon definition, so no request can construct an assignment
     * whose {@code serviceDefinition} is owned by a DIFFERENT salon than the one on the path.
     *
     * <p>Chosen resolution: pin the branch directly at THIS unit level with a mocked repository
     * returning exactly that unconstructable shape — the honest way to test a guard that is
     * unreachable by construction end-to-end, rather than leaving it completely unexercised.
     */
    @Test
    @DisplayName("unassignServiceFromMaster throws ForbiddenException when the resolved assignment's "
            + "service definition is owned by a DIFFERENT salon (defense-in-depth guard, "
            + "unreachable end-to-end by the master_services write-path invariant — see "
            + "MasterServiceUnassignIT case 17)")
    void should_throwForbidden_when_assignmentServiceDefinitionOwnedByAnotherSalon() {
        UUID salonId = UUID.randomUUID();
        UUID otherSalonId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();
        UUID serviceDefId = UUID.randomUUID();

        Salon salon = mock(Salon.class);
        when(salon.getId()).thenReturn(salonId);

        Master master = mock(Master.class);
        when(master.getSalon()).thenReturn(salon);

        // Unconstructable in production (write-path invariant) but exactly what the ownerId
        // re-check exists to defend against if that invariant were ever broken.
        ServiceDefinition foreignServiceDef = mock(ServiceDefinition.class);
        when(foreignServiceDef.getOwnerType()).thenReturn(OwnerType.SALON);
        when(foreignServiceDef.getOwnerId()).thenReturn(otherSalonId);

        MasterServiceAssignment assignment = mock(MasterServiceAssignment.class);
        when(assignment.isActive()).thenReturn(true);
        when(assignment.getMaster()).thenReturn(master);
        when(assignment.getServiceDefinition()).thenReturn(foreignServiceDef);

        when(masterServiceRepository.findByMasterIdAndServiceDefinitionId(masterId, serviceDefId))
                .thenReturn(Optional.of(assignment));

        assertThatThrownBy(() ->
                serviceCatalogService.unassignServiceFromMaster(ACTOR_ID, salonId, masterId, serviceDefId))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining("does not belong to this salon");
    }

    @Test
    @DisplayName("unassignServiceFromMaster resolves master + assignment in ONE finder call on the "
            + "happy path — never a separate masterRepository.findById (Phase 307 MEDIUM-1/2)")
    void should_resolveInOneQuery_when_activeAssignmentExistsForUnassign() {
        UUID salonId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();
        UUID serviceDefId = UUID.randomUUID();
        UUID assignmentId = UUID.randomUUID();

        Salon salon = mock(Salon.class);
        when(salon.getId()).thenReturn(salonId);

        Master master = mock(Master.class);
        when(master.getSalon()).thenReturn(salon);

        ServiceDefinition serviceDef = mock(ServiceDefinition.class);
        when(serviceDef.getOwnerType()).thenReturn(OwnerType.SALON);
        when(serviceDef.getOwnerId()).thenReturn(salonId);

        MasterServiceAssignment assignment = mock(MasterServiceAssignment.class);
        when(assignment.getId()).thenReturn(assignmentId);
        when(assignment.isActive()).thenReturn(true);
        when(assignment.getMaster()).thenReturn(master);
        when(assignment.getServiceDefinition()).thenReturn(serviceDef);

        when(masterServiceRepository.findByMasterIdAndServiceDefinitionId(masterId, serviceDefId))
                .thenReturn(Optional.of(assignment));
        when(clock.instant()).thenReturn(java.time.Instant.parse("2026-06-01T00:00:00Z"));
        when(clock.getZone()).thenReturn(java.time.ZoneOffset.UTC);
        when(bookingRepository.countConfirmedFutureByMasterServiceId(
                eq(masterId), eq(assignmentId), any())).thenReturn(0L);

        serviceCatalogService.unassignServiceFromMaster(ACTOR_ID, salonId, masterId, serviceDefId);

        verify(masterServiceRepository, times(1))
                .findByMasterIdAndServiceDefinitionId(masterId, serviceDefId);
        verify(masterRepository, never()).findById(any());
        verify(assignment).setActive(false);
        verify(masterRepository).refreshMinEffectivePrice(masterId);
    }

    // ── addIndependentMasterService ────────────────────────────────────────────

    @Test
    @DisplayName("creates both ServiceDefinition and MasterServiceAssignment when independent master adds a service (with mandatory service type)")
    void should_createBothDefinitionAndAssignment_when_independentMasterAddsService() {
        UUID userId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();
        UUID savedDefId = UUID.randomUUID();
        UUID serviceTypeId = UUID.randomUUID();

        Master master = mock(Master.class);
        when(master.getId()).thenReturn(masterId);
        when(master.getMasterType()).thenReturn(MasterType.INDEPENDENT_MASTER);

        ServiceDefinition savedDef = ServiceDefinition.builder()
                .id(savedDefId)
                .ownerType(OwnerType.INDEPENDENT_MASTER)
                .ownerId(masterId)
                .name("Manicure")
                .baseDurationMinutes(60)
                .bufferMinutesAfter(10)
                .isActive(true)
                .build();

        MasterServiceAssignment savedAssignment = mock(MasterServiceAssignment.class);
        when(savedAssignment.getId()).thenReturn(UUID.randomUUID());
        when(savedAssignment.getMaster()).thenReturn(master);
        when(savedAssignment.getServiceDefinition()).thenReturn(savedDef);
        when(savedAssignment.isActive()).thenReturn(true);

        when(masterRepository.findByUserId(userId)).thenReturn(Optional.of(master));
        stubActiveManicureType(serviceTypeId);
        when(serviceRepository.save(any(ServiceDefinition.class))).thenReturn(savedDef);
        when(masterServiceRepository.save(any(MasterServiceAssignment.class))).thenReturn(savedAssignment);

        MasterServiceResponse result = serviceCatalogService.addIndependentMasterService(
                userId, buildTypedCreateRequest(serviceTypeId));

        assertThat(result).isNotNull();
        assertThat(result.masterId())
                .as("masterId on response must match the independent master's id")
                .isEqualTo(masterId);
        assertThat(result.serviceDefinition().id())
                .as("serviceDefinitionId on response must match the saved ServiceDefinition id")
                .isEqualTo(savedDefId);
        assertThat(result.isActive())
                .as("isActive on response must be true as returned by the saved assignment")
                .isTrue();
        verify(serviceRepository).save(any(ServiceDefinition.class));
        verify(masterServiceRepository).save(any(MasterServiceAssignment.class));
        // MEDIUM-2: service must refresh the pre-computed min_effective_price index for the independent master.
        verify(masterRepository).refreshMinEffectivePrice(masterId);
    }

    @Test
    @DisplayName("throws ForbiddenException when a salon master attempts to add an independent master service")
    void should_throwForbidden_when_salonMasterAddsIndependentMasterService() {
        UUID userId = UUID.randomUUID();

        Master master = mock(Master.class);
        when(master.getMasterType()).thenReturn(MasterType.SALON_MASTER);

        when(masterRepository.findByUserId(userId)).thenReturn(Optional.of(master));

        assertThatThrownBy(() ->
                serviceCatalogService.addIndependentMasterService(userId, buildCreateRequest()))
                .isInstanceOf(ForbiddenException.class);

        verify(serviceRepository, never()).save(any());
        verify(masterServiceRepository, never()).save(any());
    }

    // ── getMasterServices ──────────────────────────────────────────────────────

    @Test
    @DisplayName("returns empty list when master does not exist")
    void should_returnEmptyList_when_masterDoesNotExistOnGetMasterServices() {
        UUID masterId = UUID.randomUUID();

        when(masterServiceRepository.findByMasterIdAndIsActiveTrueWithGraph(any(), any(Pageable.class)))
                .thenReturn(List.of());

        List<MasterServiceResponse> result = serviceCatalogService.getMasterServices(masterId);

        assertThat(result).isEmpty();
    }

    @Test
    @DisplayName("returns mapped list with correct fields when master exists and has active assignments")
    void should_returnMappedList_when_masterExistsWithActiveAssignments() {
        UUID masterId = UUID.randomUUID();
        UUID serviceDefId = UUID.randomUUID();
        UUID assignmentId = UUID.randomUUID();

        Master master = mock(Master.class);
        when(master.getId()).thenReturn(masterId);

        ServiceDefinition serviceDef = ServiceDefinition.builder()
                .id(serviceDefId)
                .ownerType(OwnerType.INDEPENDENT_MASTER)
                .ownerId(masterId)
                .name("Manicure")
                .baseDurationMinutes(60)
                .bufferMinutesAfter(0)
                .isActive(true)
                .build();

        MasterServiceAssignment assignment = mock(MasterServiceAssignment.class);
        when(assignment.getId()).thenReturn(assignmentId);
        when(assignment.getMaster()).thenReturn(master);
        when(assignment.getServiceDefinition()).thenReturn(serviceDef);
        when(assignment.isActive()).thenReturn(true);
        when(assignment.getPriceOverride()).thenReturn(null);
        when(assignment.getDurationOverrideMinutes()).thenReturn(null);

        when(masterServiceRepository.findByMasterIdAndIsActiveTrueWithGraph(any(), any(Pageable.class)))
                .thenReturn(List.of(assignment));

        List<MasterServiceResponse> result = serviceCatalogService.getMasterServices(masterId);

        assertThat(result).hasSize(1);
        MasterServiceResponse item = result.get(0);
        assertThat(item.masterId()).isEqualTo(masterId);
        assertThat(item.serviceDefinition().id()).isEqualTo(serviceDefId);
        assertThat(item.isActive()).isTrue();
    }

    /**
     * The public/authenticated split for {@code priceOverride}. {@code getMasterServices} backs the
     * {@code permitAll} browse route {@code GET /masters/&#123;masterId&#125;/services}, so an
     * anonymous caller must not be able to read whether — or by how much — a master prices away
     * from their salon's definition price. {@code getMyServices} serves the master themselves and
     * must keep it.
     *
     * <p>Both halves are asserted in ONE test on purpose: the property under test is the
     * DIFFERENCE between the two paths, and split across two tests a refactor that accidentally
     * masked both (or neither) could leave one green in isolation. The override value here is
     * deliberately different from {@code basePrice} so that {@code effectivePrice} proves the
     * override is still APPLIED — masking must hide the provider's bookkeeping field without
     * changing the price the client is quoted.
     */
    @Test
    @DisplayName("getMasterServices serves priceOverride UNMASKED on the public browse route, "
            + "identically to getMyServices — S5 retired the mask that did not mask")
    void should_servePriceOverrideUnmasked_when_masterHasAnOverride() {
        UUID userId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();
        BigDecimal override = new BigDecimal("700.00");

        Master master = mock(Master.class);
        when(master.getId()).thenReturn(masterId);
        when(masterRepository.findByUserId(userId)).thenReturn(Optional.of(master));

        ServiceDefinition serviceDef = ServiceDefinition.builder()
                .id(UUID.randomUUID())
                .ownerType(OwnerType.SALON)
                .ownerId(UUID.randomUUID())
                .name("Manicure")
                .baseDurationMinutes(60)
                .basePrice(new BigDecimal("500.00"))
                .bufferMinutesAfter(0)
                .isActive(true)
                .build();

        MasterServiceAssignment assignment = mock(MasterServiceAssignment.class);
        when(assignment.getId()).thenReturn(UUID.randomUUID());
        when(assignment.getMaster()).thenReturn(master);
        when(assignment.getServiceDefinition()).thenReturn(serviceDef);
        when(assignment.isActive()).thenReturn(true);
        when(assignment.getPriceOverride()).thenReturn(override);
        when(assignment.getDurationOverrideMinutes()).thenReturn(null);
        when(masterServiceRepository.findByMasterIdAndIsActiveTrueWithGraph(eq(masterId), any(Pageable.class)))
                .thenReturn(List.of(assignment));

        MasterServiceResponse publicRow = serviceCatalogService.getMasterServices(masterId).get(0);
        MasterServiceResponse ownRow = serviceCatalogService.getMyServices(userId).get(0);

        // S5 (2026-09-13 audit). The mask that used to null this field was recoverable by
        // subtraction — the SAME response still carries effectivePrice (700) and the nested
        // definition's priceMin (= base_price, 500), so "does this master deviate, and by how
        // much" was answerable from the masked payload. The assertions below pin the RESOLUTION:
        // the ineffective control is gone and the field is served, because catalogue prices on
        // this route are public by product design.
        assertThat(publicRow.priceOverride())
                .as("S5 — the public browse no longer pretends to mask a field that was derivable "
                        + "from effectivePrice minus the nested definition's priceMin")
                .isEqualByComparingTo(override);
        assertThat(publicRow.effectivePrice())
                .as("the override is APPLIED, exactly as before — this never depended on the mask")
                .isEqualByComparingTo(override);
        assertThat(publicRow.serviceDefinition().priceMin())
                .as("the non-vacuity of this test: base_price is ALSO on the public row, which is "
                        + "precisely why masking priceOverride alone controlled nothing")
                .isEqualByComparingTo(new BigDecimal("500.00"));
        assertThat(ownRow.priceOverride())
                .as("the master's own authenticated view is unchanged — and now identical to the "
                        + "public one for this field")
                .isEqualByComparingTo(override);
    }

    // ── getMyServices ───────────────────────────────────────────────────────────

    @Test
    @DisplayName("getMyServices resolves the master from userId and returns the master's active services")
    void should_returnActiveServices_when_getMyServicesForResolvedMaster() {
        UUID userId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();
        UUID serviceDefId = UUID.randomUUID();
        UUID assignmentId = UUID.randomUUID();

        Master master = mock(Master.class);
        when(master.getId()).thenReturn(masterId);
        when(masterRepository.findByUserId(userId)).thenReturn(Optional.of(master));

        ServiceDefinition serviceDef = ServiceDefinition.builder()
                .id(serviceDefId)
                .ownerType(OwnerType.INDEPENDENT_MASTER)
                .ownerId(masterId)
                .name("Manicure")
                .baseDurationMinutes(60)
                .bufferMinutesAfter(0)
                .isActive(true)
                .build();

        MasterServiceAssignment assignment = mock(MasterServiceAssignment.class);
        when(assignment.getId()).thenReturn(assignmentId);
        when(assignment.getMaster()).thenReturn(master);
        when(assignment.getServiceDefinition()).thenReturn(serviceDef);
        when(assignment.isActive()).thenReturn(true);
        when(assignment.getPriceOverride()).thenReturn(null);
        when(assignment.getDurationOverrideMinutes()).thenReturn(null);

        when(masterServiceRepository.findByMasterIdAndIsActiveTrueWithGraph(eq(masterId), any(Pageable.class)))
                .thenReturn(List.of(assignment));

        List<MasterServiceResponse> result = serviceCatalogService.getMyServices(userId);

        assertThat(result).hasSize(1);
        assertThat(result.get(0).masterId()).isEqualTo(masterId);
        assertThat(result.get(0).serviceDefinition().id()).isEqualTo(serviceDefId);
        assertThat(result.get(0).isActive()).isTrue();
    }

    @Test
    @DisplayName("getMyServices throws NotFoundException when no master exists for the userId")
    void should_throwNotFound_when_getMyServicesForUnknownUser() {
        UUID userId = UUID.randomUUID();
        when(masterRepository.findByUserId(userId)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> serviceCatalogService.getMyServices(userId))
                .isInstanceOf(NotFoundException.class);

        verify(masterServiceRepository, never())
                .findByMasterIdAndIsActiveTrueWithGraph(any(), any(Pageable.class));
    }

    // ── getSalonMasterServices (Phase 309, own-row branch added Phase 310) ────────
    //
    // QA audit gap-fill: the IT suite (SalonMasterServicesReadIT) exercises this method only
    // through the real @PreAuthorize AOP proxy, which independently re-checks
    // `@authz.canReadSalonMasterServices`. A mutation removing the service-layer
    // `authz.hasManagementAccess(...)` re-check below (Phase 309 D2's defense-in-depth claim,
    // "a future non-HTTP caller cannot bypass the SpEL gate") left the ENTIRE IT + slice suite
    // green — confirmed by deliberately deleting that check and re-running
    // ServiceControllerTest + SalonMasterServicesReadIT (109/109 still passed). These three
    // tests call the plain Java method directly, bypassing the Spring Security proxy entirely,
    // so they are the only tests that can catch that specific regression.
    //
    // Phase 310 added an own-row branch below the hasManagementAccess check — the identical
    // defense-in-depth idiom for the SALON_MASTER-reads-their-OWN-row grant the SpEL gate now
    // proves. It only runs once hasManagementAccess has already failed, so it costs the
    // owner/admin fast path nothing.

    @Test
    @DisplayName("getSalonMasterServices returns the FULL, unmasked service list when the actor "
            + "manages the salon and the master belongs to it")
    void should_returnUnmaskedServices_when_actorManagesSalonAndMasterBelongsToIt() {
        UUID actorId = UUID.randomUUID();
        UUID salonId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();
        UUID serviceDefId = UUID.randomUUID();
        BigDecimal override = new BigDecimal("300.00");

        when(authz.hasManagementAccess(salonId, actorId)).thenReturn(true);
        when(masterRepository.existsByIdAndSalonId(masterId, salonId)).thenReturn(true);

        Master master = mock(Master.class);
        when(master.getId()).thenReturn(masterId);

        ServiceDefinition serviceDef = ServiceDefinition.builder()
                .id(serviceDefId)
                .ownerType(OwnerType.SALON)
                .ownerId(salonId)
                .name("Gel Nails")
                .baseDurationMinutes(60)
                .basePrice(new BigDecimal("500.00"))
                .bufferMinutesAfter(0)
                .isActive(true)
                .build();

        MasterServiceAssignment assignment = mock(MasterServiceAssignment.class);
        when(assignment.getId()).thenReturn(UUID.randomUUID());
        when(assignment.getMaster()).thenReturn(master);
        when(assignment.getServiceDefinition()).thenReturn(serviceDef);
        when(assignment.isActive()).thenReturn(true);
        when(assignment.getPriceOverride()).thenReturn(override);
        when(assignment.getDurationOverrideMinutes()).thenReturn(null);
        when(masterServiceRepository.findByMasterIdAndIsActiveTrueWithGraph(eq(masterId), any(Pageable.class)))
                .thenReturn(List.of(assignment));

        List<MasterServiceResponse> result =
                serviceCatalogService.getSalonMasterServices(actorId, salonId, masterId, DEFAULT_PAGE);

        assertThat(result).hasSize(1);
        assertThat(result.get(0).priceOverride())
                .as("D1 — the management read must return priceOverride unmasked, unlike fromPublic")
                .isEqualByComparingTo(override);
        // Phase 311 D9 changed priceMin's resolution to COALESCE(override, base_price), so for a
        // FIXED own band priceMin now legitimately EQUALS priceOverride — comparing against
        // priceMin no longer proves anything about masking. Compare against the DEFINITION's own
        // base_price directly instead.
        assertThat(result.get(0).priceOverride())
                .as("override must differ from the definition's own base_price so masking could "
                        + "not pass unnoticed")
                .isNotEqualByComparingTo(serviceDef.getBasePrice());
        verify(authz).hasManagementAccess(salonId, actorId);
        verify(masterRepository).existsByIdAndSalonId(masterId, salonId);
    }

    @Test
    @DisplayName("getSalonMasterServices throws ForbiddenException and never queries services when "
            + "the actor does not manage the salon AND does not own masterId either (D2/Phase 310 "
            + "defense-in-depth — regression net for the service-layer re-check the @PreAuthorize "
            + "SpEL duplicates)")
    void should_throwForbiddenAndSkipMasterLookup_when_actorCannotManageSalon() {
        UUID actorId = UUID.randomUUID();
        UUID salonId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();

        when(authz.hasManagementAccess(salonId, actorId)).thenReturn(false);
        // Own-row check (Phase 310): masterId resolves to nobody in particular here, so the
        // Mockito default Optional.empty() correctly represents "not the actor's own row".
        when(masterRepository.findByIdWithUserAndSalon(masterId)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> serviceCatalogService.getSalonMasterServices(actorId, salonId, masterId, DEFAULT_PAGE))
                .isInstanceOf(ForbiddenException.class);

        verify(masterRepository).findByIdWithUserAndSalon(masterId);
        verify(masterRepository, never()).existsByIdAndSalonId(any(), any());
        verify(masterServiceRepository, never())
                .findByMasterIdAndIsActiveTrueWithGraph(any(), any(Pageable.class));
    }

    @Test
    @DisplayName("getSalonMasterServices returns the FULL, unmasked service list when a SALON_MASTER "
            + "reads their OWN row (Phase 310 D2), even though they never satisfy hasManagementAccess")
    void should_returnUnmaskedServices_when_salonMasterOwnsTheirOwnRow() {
        UUID actorId = UUID.randomUUID();
        UUID salonId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();
        UUID serviceDefId = UUID.randomUUID();

        when(authz.hasManagementAccess(salonId, actorId)).thenReturn(false);

        User masterUser = mock(User.class);
        when(masterUser.getId()).thenReturn(actorId);
        Master ownRowMaster = mock(Master.class);
        when(ownRowMaster.getUser()).thenReturn(masterUser);
        when(ownRowMaster.getId()).thenReturn(masterId);
        when(masterRepository.findByIdWithUserAndSalon(masterId)).thenReturn(Optional.of(ownRowMaster));
        when(authz.masterBelongsToSalon(masterId, salonId)).thenReturn(true);

        ServiceDefinition serviceDef = ServiceDefinition.builder()
                .id(serviceDefId)
                .ownerType(OwnerType.SALON)
                .ownerId(salonId)
                .name("Gel Nails")
                .baseDurationMinutes(60)
                .basePrice(new BigDecimal("500.00"))
                .bufferMinutesAfter(0)
                .isActive(true)
                .build();

        MasterServiceAssignment assignment = mock(MasterServiceAssignment.class);
        when(assignment.getId()).thenReturn(UUID.randomUUID());
        when(assignment.getMaster()).thenReturn(ownRowMaster);
        when(assignment.getServiceDefinition()).thenReturn(serviceDef);
        when(assignment.isActive()).thenReturn(true);
        when(assignment.getPriceOverride()).thenReturn(new BigDecimal("300.00"));
        when(assignment.getDurationOverrideMinutes()).thenReturn(null);
        when(masterServiceRepository.findByMasterIdAndIsActiveTrueWithGraph(eq(masterId), any(Pageable.class)))
                .thenReturn(List.of(assignment));

        List<MasterServiceResponse> result =
                serviceCatalogService.getSalonMasterServices(actorId, salonId, masterId, DEFAULT_PAGE);

        assertThat(result).hasSize(1);
        assertThat(result.get(0).priceOverride())
                .as("D4 — the master's own read must return priceOverride unmasked")
                .isEqualByComparingTo("300.00");
        // Perf MEDIUM (2026-09-11): D3 must reuse the own-row masterBelongsToSalon result, never
        // re-query the identical existsByIdAndSalonId(masterId, salonId) predicate a second time.
        verify(masterRepository, never()).existsByIdAndSalonId(any(), any());
    }

    @Test
    @DisplayName("getSalonMasterServices throws ForbiddenException when a SALON_MASTER owns "
            + "masterId but the path's salonId does NOT (D2.4 defense-in-depth)")
    void should_throwForbidden_when_salonMasterOwnRowButMasterBelongsToAnotherSalon() {
        UUID actorId = UUID.randomUUID();
        UUID foreignSalonId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();

        when(authz.hasManagementAccess(foreignSalonId, actorId)).thenReturn(false);

        User masterUser = mock(User.class);
        when(masterUser.getId()).thenReturn(actorId);
        Master ownRowMaster = mock(Master.class);
        when(ownRowMaster.getUser()).thenReturn(masterUser);
        when(masterRepository.findByIdWithUserAndSalon(masterId)).thenReturn(Optional.of(ownRowMaster));
        when(authz.masterBelongsToSalon(masterId, foreignSalonId)).thenReturn(false);

        assertThatThrownBy(() ->
                serviceCatalogService.getSalonMasterServices(actorId, foreignSalonId, masterId, DEFAULT_PAGE))
                .isInstanceOf(ForbiddenException.class);

        verify(masterServiceRepository, never())
                .findByMasterIdAndIsActiveTrueWithGraph(any(), any(Pageable.class));
    }

    @Test
    @DisplayName("getSalonMasterServices throws NotFoundException and never queries services when "
            + "masterId does not belong to salonId (D2 — cross-salon and nonexistent masters must "
            + "be indistinguishable)")
    void should_throwNotFoundAndSkipServicesLookup_when_masterDoesNotBelongToSalon() {
        UUID actorId = UUID.randomUUID();
        UUID salonId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();

        when(authz.hasManagementAccess(salonId, actorId)).thenReturn(true);
        // Only existsByIdAndSalonId may gate this check — a bare existsById(masterId) would
        // return the Mockito default `false` here too, so this alone would not distinguish
        // "calls existsByIdAndSalonId" from "calls existsById"; the mutation-testing pass in
        // the QA audit exercised that distinction directly against the real repository instead
        // (mutating existsByIdAndSalonId -> existsById turned SalonMasterServicesReadIT's Case 3
        // red). This test still pins the NotFoundException contract and the short-circuit below.
        when(masterRepository.existsByIdAndSalonId(masterId, salonId)).thenReturn(false);

        assertThatThrownBy(() -> serviceCatalogService.getSalonMasterServices(actorId, salonId, masterId, DEFAULT_PAGE))
                .isInstanceOf(NotFoundException.class)
                .hasMessageContaining(masterId.toString());

        verify(masterServiceRepository, never())
                .findByMasterIdAndIsActiveTrueWithGraph(any(), any(Pageable.class));
    }

    /**
     * Builds {@code count} mocked, minimally-stubbed {@link MasterServiceAssignment} rows for the
     * page-cap boundary tests below. A Mockito mock per row is cheap and does not require
     * building real {@code ServiceDefinition}/{@code Master} fixtures or a DB — the boundary
     * check only cares about the SIZE of the list {@code getSalonMasterServices} maps, not the
     * content of each row, so this stays a realistic unit-test fixture rather than an invented
     * 200-row DB scenario.
     */
    private List<MasterServiceAssignment> buildAssignments(int count, UUID masterId) {
        Master master = mock(Master.class);
        when(master.getId()).thenReturn(masterId);

        ServiceDefinition serviceDef = ServiceDefinition.builder()
                .id(UUID.randomUUID())
                .ownerType(OwnerType.SALON)
                .ownerId(UUID.randomUUID())
                .name("Gel Nails")
                .baseDurationMinutes(60)
                .basePrice(new BigDecimal("500.00"))
                .bufferMinutesAfter(0)
                .isActive(true)
                .build();

        List<MasterServiceAssignment> assignments = new java.util.ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            MasterServiceAssignment assignment = mock(MasterServiceAssignment.class);
            when(assignment.getId()).thenReturn(UUID.randomUUID());
            when(assignment.getMaster()).thenReturn(master);
            when(assignment.getServiceDefinition()).thenReturn(serviceDef);
            when(assignment.isActive()).thenReturn(true);
            when(assignment.getPriceOverride()).thenReturn(null);
            when(assignment.getDurationOverrideMinutes()).thenReturn(null);
            assignments.add(assignment);
        }
        return assignments;
    }

    @Test
    @DisplayName("getSalonMasterServices logs a WARN naming salonId/masterId/cap when the result "
            + "hits exactly the 200-row page cap (Phase 309 audit-fix LOW-1 — the cap is silent "
            + "otherwise)")
    void should_logWarnNamingSalonAndMasterAndCap_when_resultHitsThe200RowCap() {
        UUID actorId = UUID.randomUUID();
        UUID salonId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();

        when(authz.hasManagementAccess(salonId, actorId)).thenReturn(true);
        when(masterRepository.existsByIdAndSalonId(masterId, salonId)).thenReturn(true);
        // Built BEFORE the when(...).thenReturn(...) call below — nesting a second when(...) call
        // (buildAssignments mocks its own Master) as an argument expression inside an outer
        // ongoing when(...).thenReturn(...) trips Mockito's UnfinishedStubbingException.
        List<MasterServiceAssignment> capacityAssignments = buildAssignments(200, masterId);
        when(masterServiceRepository.findByMasterIdAndIsActiveTrueWithGraph(eq(masterId), any(Pageable.class)))
                .thenReturn(capacityAssignments);

        List<MasterServiceResponse> result =
                serviceCatalogService.getSalonMasterServices(actorId, salonId, masterId, DEFAULT_PAGE);

        assertThat(result).hasSize(200);

        List<ch.qos.logback.classic.spi.ILoggingEvent> warnings = logAppender.list.stream()
                .filter(event -> event.getLevel() == ch.qos.logback.classic.Level.WARN)
                .toList();
        assertThat(warnings).hasSize(1);
        assertThat(warnings.get(0).getFormattedMessage())
                .contains(salonId.toString())
                .contains(masterId.toString())
                .contains("200");
    }

    @Test
    @DisplayName("getSalonMasterServices logs nothing when the result is one row below the "
            + "200-row page cap")
    void should_notLogWarn_when_resultIsOneRowBelowThe200RowCap() {
        UUID actorId = UUID.randomUUID();
        UUID salonId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();

        when(authz.hasManagementAccess(salonId, actorId)).thenReturn(true);
        when(masterRepository.existsByIdAndSalonId(masterId, salonId)).thenReturn(true);
        // Built BEFORE the when(...).thenReturn(...) call below — see the sibling cap test for why.
        List<MasterServiceAssignment> belowCapAssignments = buildAssignments(199, masterId);
        when(masterServiceRepository.findByMasterIdAndIsActiveTrueWithGraph(eq(masterId), any(Pageable.class)))
                .thenReturn(belowCapAssignments);

        List<MasterServiceResponse> result =
                serviceCatalogService.getSalonMasterServices(actorId, salonId, masterId, DEFAULT_PAGE);

        assertThat(result).hasSize(199);

        List<ch.qos.logback.classic.spi.ILoggingEvent> warnings = logAppender.list.stream()
                .filter(event -> event.getLevel() == ch.qos.logback.classic.Level.WARN)
                .toList();
        assertThat(warnings).isEmpty();
    }

    // ── deactivateServiceDefinition ────────────────────────────────────────────

    @Test
    @DisplayName("deactivates ServiceDefinition when actor is the owner and service definition exists")
    void should_deactivateServiceDefinition_when_serviceDefinitionExists() {
        UUID actorId = UUID.randomUUID();
        UUID serviceDefId = UUID.randomUUID();
        UUID masterA = UUID.randomUUID();
        UUID masterB = UUID.randomUUID();

        // Owner passes the B14 service-layer ownership guard (void → default no-op).
        // MEDIUM-3: the service loads affected master IDs before the bulk UPDATE so it can
        // refresh their min_effective_price after deactivation — stub must be present.
        when(masterServiceRepository.findMasterIdsByServiceDefinitionId(serviceDefId))
                .thenReturn(List.of(masterA, masterB));
        when(serviceRepository.findByIdForUpdate(serviceDefId)).thenReturn(
                java.util.Optional.of(ServiceDefinition.builder().id(serviceDefId).build()));
        when(serviceRepository.deactivateById(serviceDefId)).thenReturn(1);

        serviceCatalogService.deactivateServiceDefinition(actorId, serviceDefId);

        // B14: ownership guard is invoked at method entry with the actor + target id.
        verify(authz).enforceCanManageServiceDefinition(actorId, serviceDefId);
        verify(serviceRepository).deactivateById(serviceDefId);
        // Fix MEDIUM-6: refreshMinEffectivePriceForAll collapses N round-trips into one bulk UPDATE.
        verify(masterRepository).refreshMinEffectivePriceForAll(List.of(masterA, masterB));
        // Single-ID variant must NOT be called — verifies the loop was replaced.
        verify(masterRepository, never()).refreshMinEffectivePrice(any());
    }

    @Test
    @DisplayName("throws NotFoundException when owner deactivates a service definition that does not exist")
    void should_throwNotFoundException_when_serviceDefinitionDoesNotExist() {
        UUID actorId = UUID.randomUUID();
        UUID missing = UUID.randomUUID();
        // lock finds no row → 404 before any UPDATE
        when(serviceRepository.findByIdForUpdate(missing)).thenReturn(java.util.Optional.empty());

        assertThatThrownBy(() -> serviceCatalogService.deactivateServiceDefinition(actorId, missing))
                .isInstanceOf(NotFoundException.class)
                .hasMessageContaining(missing.toString());
    }

    @Test
    @DisplayName("deactivate row-locks the definition BEFORE the UPDATE and purges the key read from the LOCKED row")
    void should_purgeKeyFromLockedRow_when_deactivatingDefinitionWithPhoto() {
        UUID actorId = UUID.randomUUID();
        UUID serviceDefId = UUID.randomUUID();
        String key = "services/" + serviceDefId + "/1-a.jpg";
        when(serviceRepository.findByIdForUpdate(serviceDefId)).thenReturn(java.util.Optional.of(
                ServiceDefinition.builder().id(serviceDefId).photoR2Key(key).build()));
        when(serviceRepository.deactivateById(serviceDefId)).thenReturn(1);

        serviceCatalogService.deactivateServiceDefinition(actorId, serviceDefId);

        var order = org.mockito.Mockito.inOrder(serviceRepository, servicePhotoBlobPurger);
        order.verify(serviceRepository).findByIdForUpdate(serviceDefId);
        order.verify(serviceRepository).deactivateById(serviceDefId);
        order.verify(servicePhotoBlobPurger).purgeAfterCommit(serviceDefId, key);
    }

    @Test
    @DisplayName("deactivate of a definition without an uploaded photo registers no blob purge")
    void should_notPurge_when_deactivatedDefinitionHasNoPhotoKey() {
        UUID actorId = UUID.randomUUID();
        UUID serviceDefId = UUID.randomUUID();
        when(serviceRepository.findByIdForUpdate(serviceDefId)).thenReturn(java.util.Optional.of(
                ServiceDefinition.builder().id(serviceDefId).build()));
        when(serviceRepository.deactivateById(serviceDefId)).thenReturn(1);

        serviceCatalogService.deactivateServiceDefinition(actorId, serviceDefId);

        verifyNoInteractions(servicePhotoBlobPurger);
    }

    @Test
    @DisplayName("uses deactivateById (bulk UPDATE) rather than save — deactivation must not trigger a full entity replace")
    void should_useDeactivateById_not_save_when_deactivating() {
        UUID actorId = UUID.randomUUID();
        UUID serviceDefId = UUID.randomUUID();

        when(serviceRepository.findByIdForUpdate(serviceDefId)).thenReturn(

                java.util.Optional.of(ServiceDefinition.builder().id(serviceDefId).build()));

        when(serviceRepository.deactivateById(serviceDefId)).thenReturn(1);

        serviceCatalogService.deactivateServiceDefinition(actorId, serviceDefId);

        verify(serviceRepository).deactivateById(serviceDefId);
        verify(serviceRepository, never()).save(any());
    }

    @Test
    @DisplayName("Q20: a definition no master performs SKIPS the bulk min_effective_price refresh "
            + "entirely — the affectedMasterIds.isEmpty() guard had no never-verification")
    void should_skipMinEffectivePriceRefresh_when_noMasterPerformsTheDefinition() {
        UUID actorId = UUID.randomUUID();
        UUID serviceDefId = UUID.randomUUID();

        // No master performs it — the branch the guard exists for.
        when(masterServiceRepository.findMasterIdsByServiceDefinitionId(serviceDefId))
                .thenReturn(List.of());
        when(serviceRepository.findByIdForUpdate(serviceDefId)).thenReturn(
                java.util.Optional.of(ServiceDefinition.builder().id(serviceDefId).build()));
        when(serviceRepository.deactivateById(serviceDefId)).thenReturn(1);

        serviceCatalogService.deactivateServiceDefinition(actorId, serviceDefId);

        verify(serviceRepository).deactivateById(serviceDefId);
        verify(masterRepository, never()).refreshMinEffectivePriceForAll(any());
        verify(masterRepository, never()).refreshMinEffectivePrice(any());
    }

    @Test
    @DisplayName("B14: propagates ForbiddenException and performs no UPDATE or cache eviction when actor is NOT the owner")
    void should_throwForbiddenAndSkipUpdate_when_actorIsNotTheOwner() {
        UUID actorId = UUID.randomUUID();
        UUID serviceDefId = UUID.randomUUID();

        // The B14 defense-in-depth guard rejects a non-owner actor at method entry, before any
        // cache-eviction registration or the deactivation UPDATE.
        org.mockito.Mockito.doThrow(new ForbiddenException("Access denied"))
                .when(authz).enforceCanManageServiceDefinition(actorId, serviceDefId);

        assertThatThrownBy(() -> serviceCatalogService.deactivateServiceDefinition(actorId, serviceDefId))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining("Access denied");

        // No state change: the UPDATE never runs, no affected-master lookup, no price refresh.
        verify(serviceRepository, never()).deactivateById(any());
        verify(masterServiceRepository, never()).findMasterIdsByServiceDefinitionId(any());
        verify(masterRepository, never()).refreshMinEffectivePriceForAll(any());
        verify(masterRepository, never()).refreshMinEffectivePrice(any());
        // No cache eviction registered/performed (guard throws before evict wiring).
        verify(cacheManager, never()).getCache(any());
    }

    // ── serviceType linkage ────────────────────────────────────────────────────

    @Test
    @DisplayName("links ServiceType when serviceTypeId is present in the request")
    void should_setServiceType_when_serviceTypeIdIsProvided() {
        UUID salonId = UUID.randomUUID();
        UUID serviceTypeId = UUID.randomUUID();

        ServiceType serviceType = mock(ServiceType.class);
        when(serviceType.getId()).thenReturn(serviceTypeId);
        when(serviceType.getNameUk()).thenReturn("Манікюр");
        when(serviceType.isActive()).thenReturn(true);
        when(serviceType.getPlatformCategoryName()).thenReturn("MANICURE");

        CreateServiceDefinitionRequest request = new CreateServiceDefinitionRequest(
                "Manicure", "Classic manicure", "MANICURE", 60, 10, PriceType.FIXED, new BigDecimal("350.00"), null, null, serviceTypeId);

        ServiceDefinition savedDef = ServiceDefinition.builder()
                .id(UUID.randomUUID())
                .ownerType(OwnerType.SALON)
                .ownerId(salonId)
                .name("Manicure")
                .baseDurationMinutes(60)
                .bufferMinutesAfter(10)
                .isActive(true)
                .build();
        savedDef.setServiceType(serviceType);

        when(salonRepository.existsById(salonId)).thenReturn(true);
        when(platformCategoryRepository.existsByNameAndActiveTrueAndStatus(
                "MANICURE", PlatformCategoryStatus.APPROVED)).thenReturn(true);
        when(serviceTypeLookup.getById(serviceTypeId)).thenReturn(serviceType);
        when(serviceRepository.saveAndFlush(any(ServiceDefinition.class))).thenReturn(savedDef);

        ServiceDefinitionResponse result = serviceCatalogService.addServiceToSalon(salonId, request);

        assertThat(result.serviceTypeId()).isEqualTo(serviceTypeId);
        assertThat(result.serviceTypeNameUk()).isEqualTo("Манікюр");
        verify(serviceTypeLookup).getById(serviceTypeId);

        ArgumentCaptor<ServiceDefinition> captor = ArgumentCaptor.forClass(ServiceDefinition.class);
        verify(serviceRepository).saveAndFlush(captor.capture());
        assertThat(captor.getValue().getServiceType()).isSameAs(serviceType);
    }

    @Test
    @DisplayName("throws 400 'Service type is required' and never persists when serviceTypeId is null — addServiceToSalon")
    void should_throw400_when_serviceTypeIdIsNull_addServiceToSalon() {
        UUID salonId = UUID.randomUUID();

        // Mandatory-type contract (V111): a null serviceTypeId is rejected at resolveRequiredServiceType
        // before the type lookup or the repository save is ever reached.
        when(salonRepository.existsById(salonId)).thenReturn(true);

        assertThatThrownBy(() -> serviceCatalogService.addServiceToSalon(salonId, buildCreateRequest()))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("Service type is required")
                .satisfies(ex -> assertThat(((BusinessException) ex).getStatus())
                        .as("missing service type must surface as 400 BAD_REQUEST")
                        .isEqualTo(HttpStatus.BAD_REQUEST));

        verify(serviceTypeLookup, never()).getById(any());
        verify(serviceRepository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("throws NotFoundException when serviceTypeId does not match any service type")
    void should_throwNotFoundException_when_serviceTypeIdNotFound() {
        UUID salonId = UUID.randomUUID();
        UUID unknownTypeId = UUID.randomUUID();

        CreateServiceDefinitionRequest request = new CreateServiceDefinitionRequest(
                "Manicure", "Classic manicure", null, 60, 10, PriceType.FIXED, new BigDecimal("350.00"), null, null, unknownTypeId);

        when(salonRepository.existsById(salonId)).thenReturn(true);
        when(serviceTypeLookup.getById(unknownTypeId)).thenThrow(new NotFoundException("Service type not found: " + unknownTypeId));

        assertThatThrownBy(() -> serviceCatalogService.addServiceToSalon(salonId, request))
                .isInstanceOf(NotFoundException.class)
                .hasMessageContaining("Service type not found");

        verify(serviceRepository, never()).saveAndFlush(any());
    }

    // ── serviceType linkage via addIndependentMasterService ───────────────────
    // applyServiceType() is also called from this path — these tests verify the
    // shared private helper is exercised through the independent master entry point.

    @Test
    @DisplayName("links ServiceType when serviceTypeId is present in addIndependentMasterService request")
    void should_setServiceType_when_independentMasterServiceCreatedWithServiceTypeId() {
        UUID userId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();
        UUID serviceTypeId = UUID.randomUUID();

        Master master = mock(Master.class);
        when(master.getId()).thenReturn(masterId);
        when(master.getMasterType()).thenReturn(MasterType.INDEPENDENT_MASTER);

        ServiceType serviceType = mock(ServiceType.class);
        when(serviceType.getId()).thenReturn(serviceTypeId);
        when(serviceType.getNameUk()).thenReturn("Педикюр");
        when(serviceType.isActive()).thenReturn(true);
        when(serviceType.getPlatformCategoryName()).thenReturn("PEDICURE");

        CreateServiceDefinitionRequest request = new CreateServiceDefinitionRequest(
                "Pedicure", "Basic pedicure", "PEDICURE", 60, 10, PriceType.FIXED, new BigDecimal("400.00"), null, null, serviceTypeId);

        ServiceDefinition savedDef = ServiceDefinition.builder()
                .id(UUID.randomUUID())
                .ownerType(OwnerType.INDEPENDENT_MASTER)
                .ownerId(masterId)
                .name("Pedicure")
                .baseDurationMinutes(60)
                .bufferMinutesAfter(10)
                .isActive(true)
                .build();
        savedDef.setServiceType(serviceType);

        MasterServiceAssignment savedAssignment = mock(MasterServiceAssignment.class);
        when(savedAssignment.getId()).thenReturn(UUID.randomUUID());
        when(savedAssignment.getMaster()).thenReturn(master);
        when(savedAssignment.getServiceDefinition()).thenReturn(savedDef);
        when(savedAssignment.isActive()).thenReturn(true);

        when(masterRepository.findByUserId(userId)).thenReturn(Optional.of(master));
        when(platformCategoryRepository.existsByNameAndActiveTrueAndStatus(
                "PEDICURE", PlatformCategoryStatus.APPROVED)).thenReturn(true);
        when(serviceTypeLookup.getById(serviceTypeId)).thenReturn(serviceType);
        when(serviceRepository.save(any(ServiceDefinition.class))).thenReturn(savedDef);
        when(masterServiceRepository.save(any(MasterServiceAssignment.class))).thenReturn(savedAssignment);

        MasterServiceResponse result = serviceCatalogService.addIndependentMasterService(userId, request);

        assertThat(result).isNotNull();
        assertThat(result.masterId()).as("masterId must match the independent master").isEqualTo(masterId);
        assertThat(result.serviceDefinition().id())
                .as("serviceDefinitionId must be populated from the saved entity").isNotNull();
        assertThat(result.isActive()).as("newly assigned service must be active").isTrue();
        verify(serviceTypeLookup).getById(serviceTypeId);

        ArgumentCaptor<ServiceDefinition> captor = ArgumentCaptor.forClass(ServiceDefinition.class);
        verify(serviceRepository).save(captor.capture());
        assertThat(captor.getValue().getServiceType())
                .as("serviceType must be set on the ServiceDefinition before save")
                .isSameAs(serviceType);
    }

    @Test
    @DisplayName("throws NotFoundException when serviceTypeId not found via addIndependentMasterService")
    void should_throwNotFoundException_when_serviceTypeIdNotFound_viaIndependentMaster() {
        UUID userId = UUID.randomUUID();
        UUID unknownTypeId = UUID.randomUUID();

        Master master = mock(Master.class);
        when(master.getMasterType()).thenReturn(MasterType.INDEPENDENT_MASTER);

        CreateServiceDefinitionRequest request = new CreateServiceDefinitionRequest(
                "Pedicure", null, null, 60, 0, PriceType.FIXED, new BigDecimal("400.00"), null, null, unknownTypeId);

        when(masterRepository.findByUserId(userId)).thenReturn(Optional.of(master));
        when(serviceTypeLookup.getById(unknownTypeId)).thenThrow(new NotFoundException("Service type not found: " + unknownTypeId));

        assertThatThrownBy(() -> serviceCatalogService.addIndependentMasterService(userId, request))
                .isInstanceOf(NotFoundException.class)
                .hasMessageContaining("Service type not found");

        verify(serviceRepository, never()).save(any());
        verify(masterServiceRepository, never()).save(any());
    }

    @Test
    @DisplayName("throws 400 when linked ServiceType is inactive — addServiceToSalon")
    void should_throw400_when_linkedServiceTypeIsInactive_addServiceToSalon() {
        UUID salonId = UUID.randomUUID();
        UUID serviceTypeId = UUID.randomUUID();

        ServiceType inactiveType = mock(ServiceType.class);
        when(inactiveType.isActive()).thenReturn(false);

        CreateServiceDefinitionRequest request = new CreateServiceDefinitionRequest(
                "Manicure", "Classic manicure", null, 60, 10, PriceType.FIXED, new BigDecimal("350.00"), null, null, serviceTypeId);

        when(salonRepository.existsById(salonId)).thenReturn(true);
        when(serviceTypeLookup.getById(serviceTypeId)).thenReturn(inactiveType);

        assertThatThrownBy(() -> serviceCatalogService.addServiceToSalon(salonId, request))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getStatus())
                        .isEqualTo(HttpStatus.BAD_REQUEST));

        verify(serviceRepository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("throws 400 when linked ServiceType is inactive — addIndependentMasterService")
    void should_throw400_when_linkedServiceTypeIsInactive_addIndependentMasterService() {
        UUID userId = UUID.randomUUID();
        UUID serviceTypeId = UUID.randomUUID();

        Master master = mock(Master.class);
        when(master.getMasterType()).thenReturn(MasterType.INDEPENDENT_MASTER);

        ServiceType inactiveType = mock(ServiceType.class);
        when(inactiveType.isActive()).thenReturn(false);

        CreateServiceDefinitionRequest request = new CreateServiceDefinitionRequest(
                "Lash Lift", "Full lash lift", null, 90, 15, PriceType.FIXED, new BigDecimal("600.00"), null, null, serviceTypeId);

        when(masterRepository.findByUserId(userId)).thenReturn(Optional.of(master));
        when(serviceTypeLookup.getById(serviceTypeId)).thenReturn(inactiveType);

        assertThatThrownBy(() -> serviceCatalogService.addIndependentMasterService(userId, request))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getStatus())
                        .isEqualTo(HttpStatus.BAD_REQUEST));

        verify(serviceRepository, never()).save(any());
        verify(masterServiceRepository, never()).save(any());
    }

    // ── Phase 16.3 cross-field create validation ─────────────────────────────────
    // A present serviceTypeId whose platform-category slug differs from the request
    // category must be rejected with a 400 BusinessException — the service type and the
    // selected top-level category must agree. validateCategoryActive runs BEFORE the
    // guard, so the REQUEST category must be stubbed active for the flow to reach it.

    @Test
    @DisplayName("throws 400 when serviceTypeId category differs from request category — addServiceToSalon")
    void should_throw400_when_serviceTypeCategoryMismatch_addServiceToSalon() {
        UUID salonId = UUID.randomUUID();
        UUID serviceTypeId = UUID.randomUUID();

        // Type belongs to HAIRCUT but the request selects MANICURE — cross-field mismatch.
        ServiceType serviceType = mock(ServiceType.class);
        when(serviceType.isActive()).thenReturn(true);
        when(serviceType.getPlatformCategoryName()).thenReturn("HAIRCUT");

        CreateServiceDefinitionRequest request = new CreateServiceDefinitionRequest(
                "Manicure", "Classic manicure", "MANICURE", 60, 10,
                PriceType.FIXED, new BigDecimal("350.00"), null, null, serviceTypeId);

        when(salonRepository.existsById(salonId)).thenReturn(true);
        when(platformCategoryRepository.existsByNameAndActiveTrueAndStatus(
                "MANICURE", PlatformCategoryStatus.APPROVED)).thenReturn(true);
        when(serviceTypeLookup.getById(serviceTypeId)).thenReturn(serviceType);

        assertThatThrownBy(() -> serviceCatalogService.addServiceToSalon(salonId, request))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getStatus())
                        .as("category mismatch must surface as 400 BAD_REQUEST")
                        .isEqualTo(HttpStatus.BAD_REQUEST))
                .hasMessageContaining("does not belong to the selected category");

        verify(serviceRepository, never()).saveAndFlush(any());
    }

    // ── Phase 16.4: serviceTypeNameUk lifted onto the MasterServiceResponse create path ─────
    // 16.3 already proves the type is resolved/set on the entity; these focus on the response
    // SHAPE — the top-level serviceTypeId + serviceTypeNameUk fields the client reads back.

    @Test
    @DisplayName("addIndependentMasterService response carries serviceTypeId + serviceTypeNameUk when a type is chosen")
    void should_liftServiceTypeFieldsToResponse_when_independentMasterCreatesWithServiceType() {
        UUID userId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();
        UUID serviceTypeId = UUID.randomUUID();

        Master master = mock(Master.class);
        when(master.getId()).thenReturn(masterId);
        when(master.getMasterType()).thenReturn(MasterType.INDEPENDENT_MASTER);

        ServiceType serviceType = mock(ServiceType.class);
        when(serviceType.getId()).thenReturn(serviceTypeId);
        when(serviceType.getNameUk()).thenReturn("Манікюр");
        when(serviceType.isActive()).thenReturn(true);
        when(serviceType.getPlatformCategoryName()).thenReturn("MANICURE");

        CreateServiceDefinitionRequest request = new CreateServiceDefinitionRequest(
                "Manicure", "Classic manicure", "MANICURE", 60, 10,
                PriceType.FIXED, new BigDecimal("350.00"), null, null, serviceTypeId);

        // The saved ServiceDefinition carries the linked ServiceType — from() lifts it to the response.
        ServiceDefinition savedDef = ServiceDefinition.builder()
                .id(UUID.randomUUID())
                .ownerType(OwnerType.INDEPENDENT_MASTER)
                .ownerId(masterId)
                .name("Manicure")
                .baseDurationMinutes(60)
                .bufferMinutesAfter(10)
                .priceType(PriceType.FIXED)
                .basePrice(new BigDecimal("350.00"))
                .isActive(true)
                .build();
        savedDef.setServiceType(serviceType);

        MasterServiceAssignment savedAssignment = mock(MasterServiceAssignment.class);
        when(savedAssignment.getId()).thenReturn(UUID.randomUUID());
        when(savedAssignment.getMaster()).thenReturn(master);
        when(savedAssignment.getServiceDefinition()).thenReturn(savedDef);
        when(savedAssignment.isActive()).thenReturn(true);

        when(masterRepository.findByUserId(userId)).thenReturn(Optional.of(master));
        when(platformCategoryRepository.existsByNameAndActiveTrueAndStatus(
                "MANICURE", PlatformCategoryStatus.APPROVED)).thenReturn(true);
        when(serviceTypeLookup.getById(serviceTypeId)).thenReturn(serviceType);
        when(serviceRepository.save(any(ServiceDefinition.class))).thenReturn(savedDef);
        when(masterServiceRepository.save(any(MasterServiceAssignment.class))).thenReturn(savedAssignment);

        MasterServiceResponse result = serviceCatalogService.addIndependentMasterService(userId, request);

        assertThat(result.serviceTypeId())
                .as("top-level serviceTypeId must be lifted onto the create response")
                .isEqualTo(serviceTypeId);
        assertThat(result.serviceTypeNameUk())
                .as("top-level serviceTypeNameUk must carry the type's Ukrainian display name")
                .isEqualTo("Манікюр");
    }

    @Test
    @DisplayName("throws 400 'Service type is required' and never persists when serviceTypeId is null — addIndependentMasterService")
    void should_throw400_when_serviceTypeIdIsNull_addIndependentMasterService() {
        UUID userId = UUID.randomUUID();

        Master master = mock(Master.class);
        when(master.getMasterType()).thenReturn(MasterType.INDEPENDENT_MASTER);
        when(masterRepository.findByUserId(userId)).thenReturn(Optional.of(master));

        // buildCreateRequest() has a null serviceTypeId — the mandatory-type guard rejects it
        // before any ServiceDefinition or MasterServiceAssignment is saved.
        assertThatThrownBy(() -> serviceCatalogService.addIndependentMasterService(userId, buildCreateRequest()))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("Service type is required")
                .satisfies(ex -> assertThat(((BusinessException) ex).getStatus())
                        .as("missing service type must surface as 400 BAD_REQUEST")
                        .isEqualTo(HttpStatus.BAD_REQUEST));

        verify(serviceTypeLookup, never()).getById(any());
        verify(serviceRepository, never()).save(any());
        verify(masterServiceRepository, never()).save(any());
    }

    @Test
    @DisplayName("throws 400 when serviceTypeId category differs from request category — addIndependentMasterService")
    void should_throw400_when_serviceTypeCategoryMismatch_addIndependentMasterService() {
        UUID userId = UUID.randomUUID();
        UUID serviceTypeId = UUID.randomUUID();

        Master master = mock(Master.class);
        when(master.getMasterType()).thenReturn(MasterType.INDEPENDENT_MASTER);

        // Type belongs to HAIRCUT but the request selects MANICURE — cross-field mismatch.
        ServiceType serviceType = mock(ServiceType.class);
        when(serviceType.isActive()).thenReturn(true);
        when(serviceType.getPlatformCategoryName()).thenReturn("HAIRCUT");

        CreateServiceDefinitionRequest request = new CreateServiceDefinitionRequest(
                "Manicure", "Classic manicure", "MANICURE", 60, 10,
                PriceType.FIXED, new BigDecimal("350.00"), null, null, serviceTypeId);

        when(masterRepository.findByUserId(userId)).thenReturn(Optional.of(master));
        when(platformCategoryRepository.existsByNameAndActiveTrueAndStatus(
                "MANICURE", PlatformCategoryStatus.APPROVED)).thenReturn(true);
        when(serviceTypeLookup.getById(serviceTypeId)).thenReturn(serviceType);

        assertThatThrownBy(() -> serviceCatalogService.addIndependentMasterService(userId, request))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getStatus())
                        .as("category mismatch must surface as 400 BAD_REQUEST")
                        .isEqualTo(HttpStatus.BAD_REQUEST))
                .hasMessageContaining("does not belong to the selected category");

        verify(serviceRepository, never()).save(any());
        verify(masterServiceRepository, never()).save(any());
    }

    // ── Phase 16.4 blank-name defaulting on create ───────────────────────────────
    // name no longer @NotBlank: a null/blank name defaults to the selected service type's
    // nameUk; a blank name with no service type → 400 "Name or service type is required".
    // Blank is never persisted.

    @Test
    @DisplayName("defaults a blank name to the service type's nameUk on create — addServiceToSalon")
    void should_defaultBlankNameToTypeNameUk_onCreate() {
        UUID salonId = UUID.randomUUID();
        UUID serviceTypeId = UUID.randomUUID();

        ServiceType serviceType = mock(ServiceType.class);
        when(serviceType.isActive()).thenReturn(true);
        when(serviceType.getPlatformCategoryName()).thenReturn("MANICURE");
        when(serviceType.getNameUk()).thenReturn("Манікюр");

        // Whitespace-only name + a valid serviceTypeId — name must default to the type's nameUk.
        CreateServiceDefinitionRequest request = new CreateServiceDefinitionRequest(
                "   ", "Classic manicure", "MANICURE", 60, 10,
                PriceType.FIXED, new BigDecimal("350.00"), null, null, serviceTypeId);

        when(salonRepository.existsById(salonId)).thenReturn(true);
        when(platformCategoryRepository.existsByNameAndActiveTrueAndStatus(
                "MANICURE", PlatformCategoryStatus.APPROVED)).thenReturn(true);
        when(serviceTypeLookup.getById(serviceTypeId)).thenReturn(serviceType);
        when(serviceRepository.saveAndFlush(any(ServiceDefinition.class))).thenAnswer(inv -> inv.getArgument(0));

        serviceCatalogService.addServiceToSalon(salonId, request);

        ArgumentCaptor<ServiceDefinition> captor = ArgumentCaptor.forClass(ServiceDefinition.class);
        verify(serviceRepository).saveAndFlush(captor.capture());
        assertThat(captor.getValue().getName())
                .as("blank name on create must default to the type's Ukrainian name — never persist blank")
                .isEqualTo("Манікюр");
    }

    @Test
    @DisplayName("defaults a null name to the service type's nameUk on create — addServiceToSalon")
    void should_defaultNullNameToTypeNameUk_onCreate() {
        UUID salonId = UUID.randomUUID();
        UUID serviceTypeId = UUID.randomUUID();

        ServiceType serviceType = mock(ServiceType.class);
        when(serviceType.isActive()).thenReturn(true);
        when(serviceType.getPlatformCategoryName()).thenReturn("MANICURE");
        when(serviceType.getNameUk()).thenReturn("Манікюр");

        // name null + a valid serviceTypeId — name must default to the type's nameUk.
        CreateServiceDefinitionRequest request = new CreateServiceDefinitionRequest(
                null, "Classic manicure", "MANICURE", 60, 10,
                PriceType.FIXED, new BigDecimal("350.00"), null, null, serviceTypeId);

        when(salonRepository.existsById(salonId)).thenReturn(true);
        when(platformCategoryRepository.existsByNameAndActiveTrueAndStatus(
                "MANICURE", PlatformCategoryStatus.APPROVED)).thenReturn(true);
        when(serviceTypeLookup.getById(serviceTypeId)).thenReturn(serviceType);
        when(serviceRepository.saveAndFlush(any(ServiceDefinition.class))).thenAnswer(inv -> inv.getArgument(0));

        serviceCatalogService.addServiceToSalon(salonId, request);

        ArgumentCaptor<ServiceDefinition> captor = ArgumentCaptor.forClass(ServiceDefinition.class);
        verify(serviceRepository).saveAndFlush(captor.capture());
        assertThat(captor.getValue().getName())
                .as("null name on create must default to the type's Ukrainian name")
                .isEqualTo("Манікюр");
    }

    @Test
    @DisplayName("throws 400 'Service type is required' when name is blank and no service type is supplied on create")
    void should_throw400_when_blankNameAndNoServiceType_onCreate() {
        UUID salonId = UUID.randomUUID();

        // Blank name + null serviceTypeId. Since V111 the mandatory-type guard
        // (resolveRequiredServiceType) fires BEFORE the name-defaulting step, so the missing
        // type — not the blank name — is what the caller is told to fix.
        CreateServiceDefinitionRequest request = new CreateServiceDefinitionRequest(
                "   ", "Classic manicure", "MANICURE", 60, 10,
                PriceType.FIXED, new BigDecimal("350.00"), null, null, null);

        when(salonRepository.existsById(salonId)).thenReturn(true);
        when(platformCategoryRepository.existsByNameAndActiveTrueAndStatus(
                "MANICURE", PlatformCategoryStatus.APPROVED)).thenReturn(true);

        assertThatThrownBy(() -> serviceCatalogService.addServiceToSalon(salonId, request))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("Service type is required")
                .satisfies(ex -> assertThat(((BusinessException) ex).getStatus())
                        .isEqualTo(HttpStatus.BAD_REQUEST));

        verify(serviceRepository, never()).saveAndFlush(any());
    }

    // ── getSalonServiceCatalog (Phase 13.6 — Public Salon Profile) ──────────────

    private ServiceDefinition buildCatalogDefinition(String category, String name) {
        return ServiceDefinition.builder()
                .id(UUID.randomUUID())
                .ownerType(OwnerType.SALON)
                .name(name)
                .category(category)
                .baseDurationMinutes(60)
                .bufferMinutesAfter(0)
                .isActive(true)
                .priceType(PriceType.FIXED)
                .basePrice(new BigDecimal("300.00"))
                .build();
    }

    /**
     * Wraps a catalog {@link ServiceDefinition} in a bookable {@link MasterServiceAssignment} performed
     * by a fresh master. Phase 23.x: the catalogue loads candidate ASSIGNMENTS
     * ({@code findBookableAssignmentsBySalon}) and runs them through the free-slot gate
     * ({@code slotCalculationService.filterBookableAssignmentsBatch} since Phase 315, batched once
     * across the whole salon rather than per master), so each catalog fixture is an assignment rather
     * than a bare definition.
     */
    private MasterServiceAssignment assignmentFor(ServiceDefinition def) {
        Master master = Master.builder().id(UUID.randomUUID()).isActive(true).build();
        return MasterServiceAssignment.builder()
                .id(UUID.randomUUID())
                .master(master)
                .serviceDefinition(def)
                .isActive(true)
                .build();
    }

    /**
     * Stubs the batched free-slot gate (Phase 315) as a pass-through: every candidate assignment is
     * bookable, for every master. Exclusion/booked-out behaviour is exercised end-to-end in the
     * Testcontainers catalogue ITs; here the unit tests focus on grouping/ordering/dedup over the
     * bookable set. The stub echoes back exactly the map it was called with — the batch method's
     * contract (D3) is "one entry per requested master, in the same shape it was asked about" for a
     * pass-through gate, so the identity answer is the correct fake, not a simplification of it.
     */
    private void stubAllAssignmentsBookable() {
        org.mockito.Mockito.lenient().when(slotCalculationService.filterBookableAssignmentsBatch(
                        org.mockito.ArgumentMatchers.any()))
                .thenAnswer(inv -> inv.getArgument(0));
    }

    private com.beautica.service.entity.PlatformCategory approvedCategory(String name) {
        return com.beautica.service.entity.PlatformCategory.ofApproved(name, name);
    }

    private com.beautica.service.entity.PlatformCategory approvedCategory(String name, String displayName) {
        return com.beautica.service.entity.PlatformCategory.ofApproved(name, displayName);
    }

    @Test
    @DisplayName("groups services by category, one group per distinct category")
    void should_groupServicesByCategory_when_multipleCategoriesPresent() {
        UUID salonId = UUID.randomUUID();

        ServiceDefinition manicure1 = buildCatalogDefinition("MANICURE", "Classic manicure");
        ServiceDefinition manicure2 = buildCatalogDefinition("MANICURE", "Gel manicure");
        ServiceDefinition haircut = buildCatalogDefinition("HAIRCUT", "Women's haircut");

        when(masterServiceRepository.findBookableAssignmentsBySalon(salonId))
                .thenReturn(List.of(assignmentFor(manicure1), assignmentFor(manicure2), assignmentFor(haircut)));
        stubAllAssignmentsBookable();
        when(platformCategoryOrderLookup.getApprovedIncludingHidden()).thenReturn(List.of());

        var result = serviceCatalogService.getSalonServiceCatalog(salonId);

        assertThat(result.categories()).hasSize(2);
        var manicureGroup = result.categories().stream()
                .filter(g -> g.category().equals("MANICURE")).findFirst().orElseThrow();
        assertThat(manicureGroup.count()).isEqualTo(2);
        assertThat(manicureGroup.services()).hasSize(2);
    }

    @Test
    @DisplayName("orders category groups using the approved+active platform-category display order")
    void should_orderCategories_byApprovedActiveDisplayOrder() {
        UUID salonId = UUID.randomUUID();

        ServiceDefinition haircut = buildCatalogDefinition("HAIRCUT", "Women's haircut");
        ServiceDefinition manicure = buildCatalogDefinition("MANICURE", "Classic manicure");

        // findApprovedActive is ORDER BY displayName — MANICURE listed before HAIRCUT here
        // to prove the group order follows THIS list's index, not alphabetical category order.
        when(masterServiceRepository.findBookableAssignmentsBySalon(salonId))
                .thenReturn(List.of(assignmentFor(haircut), assignmentFor(manicure)));
        stubAllAssignmentsBookable();
        when(platformCategoryOrderLookup.getApprovedIncludingHidden())
                .thenReturn(List.of(approvedCategory("MANICURE"), approvedCategory("HAIRCUT")));

        var result = serviceCatalogService.getSalonServiceCatalog(salonId);

        assertThat(result.categories())
                .extracting(SalonServiceCategoryGroup::category)
                .as("MANICURE must sort first — it has the lower index in findApprovedActive")
                .containsExactly("MANICURE", "HAIRCUT");
    }

    @Test
    @DisplayName("sorts a category with no match in the approved list alphabetically AFTER every known category")
    void should_sortUnknownCategoryAlphabeticallyAfterKnownCategories() {
        UUID salonId = UUID.randomUUID();

        ServiceDefinition legacy = buildCatalogDefinition("ZZZ_LEGACY", "Old-style service");
        ServiceDefinition manicure = buildCatalogDefinition("MANICURE", "Classic manicure");

        when(masterServiceRepository.findBookableAssignmentsBySalon(salonId))
                .thenReturn(List.of(assignmentFor(legacy), assignmentFor(manicure)));
        stubAllAssignmentsBookable();
        // ZZZ_LEGACY is intentionally absent from the approved+active list.
        when(platformCategoryOrderLookup.getApprovedIncludingHidden())
                .thenReturn(List.of(approvedCategory("MANICURE")));

        var result = serviceCatalogService.getSalonServiceCatalog(salonId);

        assertThat(result.categories())
                .extracting(SalonServiceCategoryGroup::category)
                .as("the known MANICURE category must sort before the unmatched ZZZ_LEGACY category")
                .containsExactly("MANICURE", "ZZZ_LEGACY");
    }

    @Test
    @DisplayName("resolves displayName from the matching approved+active platform category, not the raw category slug")
    void should_resolveDisplayName_fromMatchingApprovedActivePlatformCategory() {
        UUID salonId = UUID.randomUUID();

        ServiceDefinition haircut = buildCatalogDefinition("HAIRDRESSING", "Women's haircut");

        when(masterServiceRepository.findBookableAssignmentsBySalon(salonId))
                .thenReturn(List.of(assignmentFor(haircut)));
        stubAllAssignmentsBookable();
        // displayName deliberately differs from the category slug, so an accidental
        // "displayName == category" implementation (e.g. reusing the map key) would fail this.
        when(platformCategoryOrderLookup.getApprovedIncludingHidden())
                .thenReturn(List.of(approvedCategory("HAIRDRESSING", "Перукарські послуги")));

        var result = serviceCatalogService.getSalonServiceCatalog(salonId);

        assertThat(result.categories()).hasSize(1);
        assertThat(result.categories().get(0).displayName())
                .as("HAIRDRESSING must resolve to its approved+active PlatformCategory.displayName")
                .isEqualTo("Перукарські послуги");
    }

    @Test
    @DisplayName("falls back to the raw category slug as displayName when the category has no approved+active match")
    void should_fallBackToRawCategorySlugAsDisplayName_when_categoryHasNoApprovedActiveMatch() {
        UUID salonId = UUID.randomUUID();

        ServiceDefinition legacy = buildCatalogDefinition("ZZZ_LEGACY", "Old-style service");

        when(masterServiceRepository.findBookableAssignmentsBySalon(salonId))
                .thenReturn(List.of(assignmentFor(legacy)));
        stubAllAssignmentsBookable();
        // ZZZ_LEGACY is intentionally absent from the approved+active list.
        when(platformCategoryOrderLookup.getApprovedIncludingHidden())
                .thenReturn(List.of(approvedCategory("MANICURE", "Манікюр")));

        var result = serviceCatalogService.getSalonServiceCatalog(salonId);

        assertThat(result.categories()).hasSize(1);
        assertThat(result.categories().get(0).displayName())
                .as("an unmatched category must fall back to its own raw slug, never null/blank")
                .isEqualTo("ZZZ_LEGACY");
    }

    @Test
    @DisplayName("returns an empty category list when the salon has no bookable services")
    void should_returnEmptyCategories_when_salonHasNoBookableServices() {
        UUID salonId = UUID.randomUUID();

        when(masterServiceRepository.findBookableAssignmentsBySalon(salonId))
                .thenReturn(List.of());

        var result = serviceCatalogService.getSalonServiceCatalog(salonId);

        assertThat(result.categories()).isEmpty();
        verify(platformCategoryOrderLookup, never()).getApprovedIncludingHidden();
    }

    @Test
    @DisplayName("reuses ServiceDefinitionResponse as the leaf DTO with fields mapped through")
    void should_mapServiceDefinitionFields_intoLeafDto() {
        UUID salonId = UUID.randomUUID();
        ServiceDefinition manicure = buildCatalogDefinition("MANICURE", "Classic manicure");

        when(masterServiceRepository.findBookableAssignmentsBySalon(salonId))
                .thenReturn(List.of(assignmentFor(manicure)));
        stubAllAssignmentsBookable();
        when(platformCategoryOrderLookup.getApprovedIncludingHidden()).thenReturn(List.of());

        var result = serviceCatalogService.getSalonServiceCatalog(salonId);

        var leaf = result.categories().get(0).services().get(0);
        assertThat(leaf.id()).isEqualTo(manicure.getId());
        assertThat(leaf.name()).isEqualTo("Classic manicure");
        assertThat(leaf.category()).isEqualTo("MANICURE");
    }

    @Test
    @DisplayName("Phase 23.x — hides a service whose only performing master has NO free future slot (free-slot gate)")
    void should_hideService_when_onlyPerformingMasterHasNoFreeSlot() {
        UUID salonId = UUID.randomUUID();
        ServiceDefinition manicure = buildCatalogDefinition("MANICURE", "Classic manicure");

        // The candidate assignment exists, but the free-slot gate rejects it (fully booked / no schedule)
        // → the service must NOT surface in the catalogue. This is the unit-level lock on the batched
        // free-slot gate the Testcontainers catalogue ITs prove end-to-end.
        when(masterServiceRepository.findBookableAssignmentsBySalon(salonId))
                .thenReturn(List.of(assignmentFor(manicure)));
        when(slotCalculationService.filterBookableAssignmentsBatch(
                org.mockito.ArgumentMatchers.any()))
                .thenReturn(Map.of());

        var result = serviceCatalogService.getSalonServiceCatalog(salonId);

        assertThat(result.categories())
                .as("a service with zero bookable performing masters must be excluded from the catalogue")
                .isEmpty();
        verify(platformCategoryOrderLookup, never()).getApprovedIncludingHidden();
    }

    // ── phase 464 name ALLOW-LIST (create) ────────────────────────────────────────

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("com.beautica.service.service.ServiceNameCases#rejectedNames")
    @DisplayName("phase 464 — 400 on create when the name carries a character outside the allow-list")
    void should_throwBadRequest_when_createNameOutsideAllowList(String codePoint, String name) {
        UUID salonId = UUID.randomUUID();
        UUID serviceTypeId = UUID.randomUUID();
        ServiceType serviceType = mock(ServiceType.class);
        when(serviceType.isActive()).thenReturn(true);
        when(serviceType.getPlatformCategoryName()).thenReturn("MANICURE");
        CreateServiceDefinitionRequest request = new CreateServiceDefinitionRequest(
                name, "Classic manicure", "MANICURE", 60, 10,
                PriceType.FIXED, new BigDecimal("350.00"), null, null, serviceTypeId);
        when(salonRepository.existsById(salonId)).thenReturn(true);
        when(platformCategoryRepository.existsByNameAndActiveTrueAndStatus(
                "MANICURE", PlatformCategoryStatus.APPROVED)).thenReturn(true);
        when(serviceTypeLookup.getById(serviceTypeId)).thenReturn(serviceType);

        assertThatThrownBy(() -> serviceCatalogService.addServiceToSalon(salonId, request))
                .isInstanceOf(BusinessException.class)
                .hasMessage(ServiceNameCases.INVALID_NAME_MESSAGE)
                .extracting("status").hasToString("400 BAD_REQUEST");

        verify(serviceRepository, never()).saveAndFlush(any());
    }

    @ParameterizedTest(name = "[{index}] \"{0}\" -> \"{1}\"")
    @MethodSource("com.beautica.service.service.ServiceNameCases#acceptedNames")
    @DisplayName("phase 464 — an allow-listed create name is accepted and stored canonical")
    void should_storeCanonicalName_when_createNameIsAllowListed(String input, String stored) {
        UUID salonId = UUID.randomUUID();
        UUID serviceTypeId = UUID.randomUUID();
        ServiceType serviceType = mock(ServiceType.class);
        when(serviceType.isActive()).thenReturn(true);
        when(serviceType.getPlatformCategoryName()).thenReturn("MANICURE");
        CreateServiceDefinitionRequest request = new CreateServiceDefinitionRequest(
                input, "Classic manicure", "MANICURE", 60, 10,
                PriceType.FIXED, new BigDecimal("350.00"), null, null, serviceTypeId);
        when(salonRepository.existsById(salonId)).thenReturn(true);
        when(platformCategoryRepository.existsByNameAndActiveTrueAndStatus(
                "MANICURE", PlatformCategoryStatus.APPROVED)).thenReturn(true);
        when(serviceTypeLookup.getById(serviceTypeId)).thenReturn(serviceType);
        when(serviceRepository.saveAndFlush(any(ServiceDefinition.class))).thenAnswer(inv -> inv.getArgument(0));

        serviceCatalogService.addServiceToSalon(salonId, request);

        ArgumentCaptor<ServiceDefinition> captor = ArgumentCaptor.forClass(ServiceDefinition.class);
        verify(serviceRepository).saveAndFlush(captor.capture());
        assertThat(captor.getValue().getName()).isEqualTo(stored);
    }
}
