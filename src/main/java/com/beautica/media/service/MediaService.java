package com.beautica.media.service;

import com.beautica.auth.Role;
import com.beautica.common.cache.MasterProfileCacheEvictor;
import com.beautica.common.cache.UserProfileCacheEvictor;
import com.beautica.common.exception.BusinessException;
import com.beautica.common.exception.ForbiddenException;
import com.beautica.common.exception.NotFoundException;
import com.beautica.common.exception.PortfolioBusyException;
import com.beautica.common.exception.PortfolioLimitReachedException;
import com.beautica.common.exception.ServiceUnavailableMessages;
import com.beautica.common.security.AuthorizationService;
import com.beautica.master.repository.MasterRepository;
import com.beautica.media.dto.AvatarResponse;
import com.beautica.media.dto.MediaFileResponse;
import com.beautica.media.entity.EntityType;
import com.beautica.media.entity.MediaFile;
import com.beautica.media.entity.MediaType;
import com.beautica.media.repository.MediaFileKey;
import com.beautica.media.repository.MediaRepository;
import com.beautica.media.validation.ImageRejection;
import com.beautica.media.validation.ImageStructureValidator;
import com.beautica.media.validation.ValidatedImage;
import com.beautica.salon.dto.SalonResponse;
import com.beautica.salon.entity.SalonImagePointer;
import com.beautica.salon.entity.SalonImageSlot;
import com.beautica.salon.repository.SalonRepository;
import com.beautica.salon.service.SalonService;
import com.beautica.service.dto.ServiceDefinitionResponse;
import com.beautica.service.entity.OwnerType;
import com.beautica.service.entity.ServiceDefinition;
import com.beautica.service.repository.ServiceRepository;
import com.beautica.service.service.ServiceCatalogService;
import com.beautica.service.service.ServicePhotoBlobPurger;
import com.beautica.user.User;
import com.beautica.user.UserRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;

import java.io.IOException;
import java.io.InputStream;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Media service for avatar and portfolio uploads/deletes.
 *
 * <p><b>Key contract — server-generated R2 keys only.</b> Keys are always built from
 * the detected MIME type (never the client-supplied filename or Content-Type header).
 * The resulting key matches the pattern {@code [A-Za-z0-9/_\-.]{1,256}}, so the
 * defense-in-depth key validator in {@code R2StorageService} is not required here.
 *
 * <p><b>Content-type spoofing defense.</b> {@link #openAndSniff(MultipartFile)} reads
 * the first 12 bytes of the file and matches against the magic-byte signatures for
 * JPEG, PNG, and WebP, then {@link ImageStructureValidator} proves structure, caps dimensions and strips metadata. SVG is intentionally rejected (it is XML and can carry
 * {@code <script>}). The detected MIME — never {@code file.getContentType()} — is
 * what gets passed to {@link R2StorageService#uploadFile} and stored as the extension.
 *
 * <p><b>Upload bytes.</b> The part is read ONCE into an exactly-sized array (≤ 5 MB); R2 receives the validated
 * bytes through {@link R2StorageService#uploadFile(String, byte[], int, String)}.
 *
 * <p><b>Transaction scoping (Perf MEDIUM #1 + #2).</b> There is no class-level
 * {@link Transactional} annotation — R2 HTTP calls (which can block up to the 30 s
 * socket timeout) must never run while a HikariCP connection is held. Each public
 * method uses two {@link TransactionTemplate}s: {@code txRead} for short read-only
 * lookups and {@code txWrite} for the persistence step. R2 calls never run inside one:
 * uploads happen before the write transaction, and every delete of a blob a live row
 * pointed at runs strictly AFTER that row's transaction commits, on {@code blobPurgeExecutor}
 * ({@link AfterCommitBlobPurger}) — a failed or rolled-back write never touches R2 (M1).
 *
 * <p><b>SEC-2 / §O8 — account deletion.</b> Since V193 {@code media_files.uploader_id} is audit-only
 * ({@code ON DELETE SET NULL}, Phase 363): a user deletion removes only the account's OWN rows (its USER rows and
 * its master's MASTER portfolio, entity-keyed via {@code MediaRepository#findAccountMediaKeys}/
 * {@code #deleteAccountMedia}) — never a SALON row, which only salon deletion removes. Every user-deletion
 * flow pre-reads those pointers BEFORE the delete and registers {@link #purgeUserBlobsAfterCommit}
 * via {@code AccountBlobPurgeRegistrar} (client/staff self-delete, staff disposal).
 *
 * <p><b>Phase 7.7 — portfolio cache.</b> {@link #getPortfolio} is the public
 * unauthenticated read path; it is annotated with {@link Cacheable} on the
 * {@code portfolio} cache keyed by {@code (entityType, entityId)}. Eviction on
 * writes is programmatic — not {@link org.springframework.cache.annotation.CacheEvict} —
 * so the cache is only invalidated AFTER the write transaction commits. The
 * existing {@link TransactionTemplate#execute} returns post-commit, so calling
 * {@link Cache#evictIfPresent} right after that block is naturally post-commit.
 */
@Slf4j
@Service
public class MediaService {

    /** Recognized image MIME types and their canonical extensions (used in R2 keys). */
    private static final Map<String, String> MIME_TO_EXT = Map.of(
            "image/jpeg", "jpg",
            "image/png", "png",
            "image/webp", "webp"
    );

    /** 5 MB upload cap — applied before reading the magic bytes. */
    private static final long MAX_FILE_BYTES = 5L * 1024L * 1024L;

    /** Number of bytes inspected for the magic-byte check. WebP's signature needs the 9th–12th. */
    private static final int HEADER_BYTES = 12;

    /** Phase 362 D5: per-(entity_type, entity_id) portfolio cap — below the 50-row public read page. */
    public static final int MAX_PORTFOLIO_PHOTOS = 30;

    /** Cache name for the public portfolio listing — must match {@code CacheConfig.cacheManager()}. */
    static final String PORTFOLIO_CACHE = "portfolio";

    /** Log-only labels for {@link AfterCommitBlobPurger} (never a key). */
    private static final String AVATAR_PURGE_CONTEXT = "avatar";
    private static final String ACCOUNT_PURGE_CONTEXT = "account-delete";
    private static final String PORTFOLIO_PURGE_CONTEXT = "portfolio-delete";
    private static final String SALON_IMAGE_PURGE_CONTEXT = "salon-image";

    /** Phase 343 D4 key root for salon logo/cover blobs: {@code salons/<salonId>/{logo,cover}/...}. */
    private static final String SALON_IMAGE_KEY_ROOT = "salons/";
    /** Portfolio key roots built by {@link #portfolioKeyPrefix} — used by {@link #storePortfolioPhoto}, the ONLY {@code media_files} writer. */
    private static final String SALON_PORTFOLIO_KEY_ROOT = "portfolio/salons/";
    /** Phase 614 D2: the {@code independent} root is kept for SALON_MASTER photos too — renaming breaks the SEC-N1 own-prefix check for existing rows. */
    private static final String MASTER_PORTFOLIO_KEY_ROOT = "portfolio/independent/";

    private final R2StorageService r2;
    private final MediaRepository mediaRepo;
    private final UserRepository userRepo;
    private final SalonRepository salonRepo;
    private final MasterRepository masterRepo;
    private final Clock clock;
    private final TransactionTemplate txRead;
    private final TransactionTemplate txWrite;
    private final CacheManager cacheManager;
    private final ServiceRepository serviceRepo;
    private final ServiceCatalogService serviceCatalogService;
    /** Phase 345: service-layer ownership + owner-performed catalogue gate on the service-photo writes. */
    private final AuthorizationService authz;
    private final ServicePhotoBlobPurger servicePhotoBlobPurger;
    private final AfterCommitBlobPurger afterCommitBlobPurger;
    private final UserProfileCacheEvictor userProfileCacheEvictor;
    private final MasterProfileCacheEvictor masterProfileCacheEvictor;
    /**
     * Phase 343 salon-side steps (read-gate, locked pointer write, cache evictions, response mapping). Resolved
     * lazily: {@code SalonService} already depends on this class (salon teardown sweep), so a direct constructor
     * dependency would be a bean cycle.
     */
    private final Supplier<SalonService> salonService;

    @Autowired
    public MediaService(R2StorageService r2,
                        MediaRepository mediaRepo,
                        UserRepository userRepo,
                        SalonRepository salonRepo,
                        MasterRepository masterRepo,
                        Clock clock,
                        PlatformTransactionManager transactionManager,
                        CacheManager cacheManager,
                        ServiceRepository serviceRepo,
                        ServiceCatalogService serviceCatalogService,
                        AuthorizationService authz,
                        ServicePhotoBlobPurger servicePhotoBlobPurger,
                        AfterCommitBlobPurger afterCommitBlobPurger,
                        UserProfileCacheEvictor userProfileCacheEvictor,
                        MasterProfileCacheEvictor masterProfileCacheEvictor,
                        ObjectProvider<SalonService> salonServiceProvider) {
        this.r2 = r2;
        this.mediaRepo = mediaRepo;
        this.userRepo = userRepo;
        this.salonRepo = salonRepo;
        this.masterRepo = masterRepo;
        this.clock = clock;
        this.txRead = new TransactionTemplate(transactionManager);
        this.txRead.setReadOnly(true);
        this.txRead.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.txWrite = new TransactionTemplate(transactionManager);
        this.txWrite.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.cacheManager = cacheManager;
        this.serviceRepo = serviceRepo;
        this.serviceCatalogService = serviceCatalogService;
        this.authz = authz;
        this.servicePhotoBlobPurger = servicePhotoBlobPurger;
        this.afterCommitBlobPurger = afterCommitBlobPurger;
        this.userProfileCacheEvictor = userProfileCacheEvictor;
        this.masterProfileCacheEvictor = masterProfileCacheEvictor;
        this.salonService = salonServiceProvider::getObject;
    }

    /**
     * Test-only constructor that accepts pre-built {@link TransactionTemplate}s so the
     * Spring infrastructure does not need to be stood up in unit tests. Production code
     * uses the {@link PlatformTransactionManager} constructor above.
     */
    MediaService(R2StorageService r2,
                 MediaRepository mediaRepo,
                 UserRepository userRepo,
                 SalonRepository salonRepo,
                 MasterRepository masterRepo,
                 Clock clock,
                 TransactionTemplate txRead,
                 TransactionTemplate txWrite,
                 CacheManager cacheManager,
                 ServiceRepository serviceRepo,
                 ServiceCatalogService serviceCatalogService,
                 AuthorizationService authz,
                 ServicePhotoBlobPurger servicePhotoBlobPurger,
                 AfterCommitBlobPurger afterCommitBlobPurger,
                 UserProfileCacheEvictor userProfileCacheEvictor,
                 MasterProfileCacheEvictor masterProfileCacheEvictor) {
        this(r2, mediaRepo, userRepo, salonRepo, masterRepo, clock, txRead, txWrite, cacheManager, serviceRepo,
                serviceCatalogService, authz, servicePhotoBlobPurger, afterCommitBlobPurger, userProfileCacheEvictor,
                masterProfileCacheEvictor, null);
    }

    /** Test-only constructor with the Phase 343 {@link SalonService} collaborator ({@code null} = not wired). */
    MediaService(R2StorageService r2,
                 MediaRepository mediaRepo,
                 UserRepository userRepo,
                 SalonRepository salonRepo,
                 MasterRepository masterRepo,
                 Clock clock,
                 TransactionTemplate txRead,
                 TransactionTemplate txWrite,
                 CacheManager cacheManager,
                 ServiceRepository serviceRepo,
                 ServiceCatalogService serviceCatalogService,
                 AuthorizationService authz,
                 ServicePhotoBlobPurger servicePhotoBlobPurger,
                 AfterCommitBlobPurger afterCommitBlobPurger,
                 UserProfileCacheEvictor userProfileCacheEvictor,
                 MasterProfileCacheEvictor masterProfileCacheEvictor,
                 SalonService salonService) {
        this.r2 = r2;
        this.mediaRepo = mediaRepo;
        this.userRepo = userRepo;
        this.salonRepo = salonRepo;
        this.masterRepo = masterRepo;
        this.clock = clock;
        this.txRead = txRead;
        this.txWrite = txWrite;
        this.cacheManager = cacheManager;
        this.serviceRepo = serviceRepo;
        this.serviceCatalogService = serviceCatalogService;
        this.authz = authz;
        this.servicePhotoBlobPurger = servicePhotoBlobPurger;
        this.afterCommitBlobPurger = afterCommitBlobPurger;
        this.userProfileCacheEvictor = userProfileCacheEvictor;
        this.masterProfileCacheEvictor = masterProfileCacheEvictor;
        this.salonService = () -> {
            if (salonService == null) {
                throw new IllegalStateException("SalonService not wired in this test fixture");
            }
            return salonService;
        };
    }

    /**
     * Uploads must fail loudly when storage is off — otherwise an empty URL and a key for a
     * non-existent blob would be persisted. Deletes stay no-ops (account/salon sweeps).
     */
    private void requireStorageEnabled() {
        if (!r2.isEnabled()) {
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, ServiceUnavailableMessages.MEDIA_STORAGE_NOT_CONFIGURED);
        }
    }

    // ------------------------------------------------------------------ avatar

    public AvatarResponse uploadAvatar(UUID userId, MultipartFile file) {
        requireStorageEnabled();
        SniffedUpload upload = openAndSniff(file);
        return uploadAvatarSniffed(userId, file, upload);
    }

    private AvatarResponse uploadAvatarSniffed(UUID userId, MultipartFile file, SniffedUpload upload) {
        String detectedMime = upload.mime();

        // Step 1 — read-gate (404 for an unknown user); no lock held, connection released before R2.
        // existsById: a COUNT-style probe, no User entity hydrated just to be discarded.
        if (!txRead(() -> userRepo.existsById(userId))) {
            throw new NotFoundException("User not found: " + userId);
        }

        // Step 2 — upload the NEW blob first, under a fresh unique key, outside any transaction. The old
        // blob is untouched, so a failed upload leaves the old avatar fully intact (same flow as the
        // service photo — see uploadServicePhoto).
        String newKey = buildKey(avatarPrefix(userId), detectedMime);
        r2.uploadFile(newKey, upload.array(), upload.length(), detectedMime);
        String newUrl = r2.buildPublicUrl(newKey);

        // Step 3 — short write tx: row-lock the user, read the CURRENT pointers (whatever a concurrent
        // replace committed), write the new ones, and register the after-commit delete of exactly the
        // superseded blob. If the write fails, delete the NEW blob — but only if it is not referenced.
        try {
            txWrite.execute(status -> replaceAvatarLocked(userId, newKey, newUrl));
        } catch (RuntimeException ex) {
            discardAvatarBlobUnlessCommitted(userId, newKey);
            throw ex;
        }

        return new AvatarResponse(newUrl);
    }

    /** Locked write step of the avatar replace: runs inside {@code txWrite}. */
    private Void replaceAvatarLocked(UUID userId, String newKey, String newUrl) {
        User u = userRepo.findByIdForUpdate(userId)
                .orElseThrow(() -> new NotFoundException("User not found: " + userId));
        String supersededKey = resolveAvatarKey(userId, u.getAvatarR2Key(), u.getAvatarUrl());
        u.setAvatarR2Key(newKey);
        u.setAvatarUrl(newUrl);
        // No save(): u is MANAGED (loaded by findByIdForUpdate in this tx) — dirty checking flushes it on commit.
        // afterCommit hooks (we are inside txWrite): a rolled-back write fires neither. Cache evictions are
        // registered BEFORE the blob purge so a throwing purge callback can never skip them.
        evictAvatarRenderingCachesAfterCommit(userId, u.getRole());
        purgeAvatarKeyAfterCommit(userId, supersededKey);
        return null;
    }

    /**
     * Failure cleanup for the avatar replace — same "discard unless committed" rule as
     * {@link #discardBlobUnlessCommitted}: a failure from the COMMIT acknowledgement may have committed, so the
     * row is re-read and the new blob deleted ONLY when positively known not to be referenced.
     */
    private void discardAvatarBlobUnlessCommitted(UUID userId, String newKey) {
        discardBlobUnlessReferenced(newKey, "avatar",
                () -> userRepo.findById(userId).map(User::getAvatarR2Key).orElse(null));
    }

    /**
     * Removes the avatar. DB pointers are cleared FIRST under the row lock (both, whenever either is set —
     * a legacy row carries only {@code avatar_url}); the blob is deleted after commit, so an R2 failure never
     * leaves a live pointer to a deleted object. A legacy row's key is recovered from its URL.
     */
    public void deleteAvatar(UUID userId) {
        txWrite.execute(status -> {
            User u = userRepo.findByIdForUpdate(userId)
                    .orElseThrow(() -> new NotFoundException("User not found: " + userId));
            if (u.getAvatarR2Key() == null && u.getAvatarUrl() == null) {
                return null;
            }
            String key = resolveAvatarKey(userId, u.getAvatarR2Key(), u.getAvatarUrl());
            u.setAvatarR2Key(null);
            u.setAvatarUrl(null);
            // No save(): u is MANAGED (findByIdForUpdate in this tx) — dirty checking flushes it on commit.
            // Evictions registered BEFORE the blob purge so a throwing purge callback can never skip them.
            evictAvatarRenderingCachesAfterCommit(userId, u.getRole());
            purgeAvatarKeyAfterCommit(userId, key);
            return null;
        });
    }

    /**
     * Registers the after-commit eviction of every cache that renders {@code users.avatar_url} (Phase 344):
     * {@code user-profile} for every role, plus — only when the user owns a {@code masters} row — the
     * master-profile caches ({@code master-detail-by-user}, {@code master-by-user}, {@code master-detail},
     * {@code booking-slug-info}; discovery only for an {@code INDEPENDENT_MASTER}). Must run inside
     * {@code txWrite}: the master keys are resolved there and the evictions fire only if that transaction
     * commits (§F-2). A role that can never own a {@code masters} row ({@link Role#canOwnMasterRow}) skips the
     * key lookup — the same short-circuit {@code UserService} applies.
     */
    private void evictAvatarRenderingCachesAfterCommit(UUID userId, Role role) {
        userProfileCacheEvictor.evictAfterCommit(userId);
        // users.role is NOT NULL; a null here (unreachable) falls through to the lookup — a spare
        // evict is harmless, a skipped one serves a stale avatar.
        if (role != null && !role.canOwnMasterRow()) {
            return;
        }
        masterRepo.findCacheKeysByUserId(userId).ifPresent(keys ->
                masterProfileCacheEvictor.evictAfterCommit(userId, keys.masterId(), keys.bookingSlug(), role));
    }

    private static String avatarPrefix(UUID userId) {
        return "avatars/" + userId + "/";
    }

    /**
     * The single place that decides which R2 object an avatar owns. Prefers the stored key; for a legacy row
     * (URL set, key null) recovers it from the public URL via {@link R2StorageService#extractKeyFromPublicUrl}
     * (host/prefix verified, no traversal). Either way the key is accepted ONLY under {@code avatars/<userId>/}
     * — a foreign or corrupted pointer must never become an arbitrary-object delete. Returns {@code null}
     * when there is nothing safe to delete.
     */
    public String resolveAvatarKey(UUID userId, String avatarR2Key, String avatarUrl) {
        String prefix = avatarPrefix(userId);
        String candidate = avatarR2Key != null
                ? avatarR2Key
                : r2.extractKeyFromPublicUrl(avatarUrl).orElse(null);
        return candidate != null && candidate.startsWith(prefix) && !candidate.contains("..")
                ? candidate
                : null;
    }

    /**
     * After-commit best-effort delete of a superseded/cleared avatar blob. The R2 round-trip runs on the
     * bounded {@code blobPurgeExecutor} (P-M2), never on the committing thread; a rollback purges nothing.
     */
    private void purgeAvatarKeyAfterCommit(UUID userId, String key) {
        if (key == null || !key.startsWith(avatarPrefix(userId))) {
            return;
        }
        afterCommitBlobPurger.purgeAfterCommit(List.of(key), AVATAR_PURGE_CONTEXT);
    }

    // ----------------------------------------------------------- service photo

    /**
     * Sets or replaces the single photo of a service definition (Phase 342). Authorization is a
     * role gate on the controller plus {@code enforceCanManageServiceDefinition} below; an
     * inactive definition (or one whose salon is inactive) answers 404 like every other service endpoint.
     *
     * <p><b>Deliberately NOT the avatar flow's "SEC-2 ordering"</b> (delete old blob, upload new, write
     * row). That order loses the old photo when the upload fails, and two concurrent uploads both read the
     * same old key so one orphans a blob. This flow is instead:
     * <ol>
     *   <li>read-gate (404 when inactive), no lock held;</li>
     *   <li>upload the NEW blob under a fresh unique key, outside any transaction;</li>
     *   <li>{@code txWrite}: row-lock the definition ({@code FOR UPDATE}), re-check it is still active
     *       (race with deactivate), read the CURRENT key (whatever a concurrent upload committed), write
     *       the new key/url;</li>
     *   <li>after commit, delete exactly that superseded key via {@link ServicePhotoBlobPurger}
     *       (best-effort — a failure is an accepted orphan, never a lost photo);</li>
     *   <li>if the write fails or the definition went inactive, delete the NEW blob best-effort and
     *       rethrow, so the old photo and its pointer stay intact — but ONLY after re-reading the row and
     *       confirming it does not reference the new key (see {@link #discardBlobUnlessCommitted}): a
     *       failure surfacing from the COMMIT acknowledgement may have actually committed.</li>
     * </ol>
     * Because unique keys are never reused and every committed writer deletes the key it replaced under
     * the row lock, N concurrent uploads leave exactly one live blob.
     */
    public ServiceDefinitionResponse uploadServicePhoto(UUID actorId, UUID serviceDefId, MultipartFile file) {
        // Phase 345: ownership + SALON_ADMIN owner-performed gate at the service layer — the controller is
        // role-only (anti-bug §D), so a non-HTTP caller cannot bypass it. Runs before the storage probe so a
        // forbidden caller never learns whether storage is enabled.
        authz.enforceCanManageServiceDefinition(actorId, serviceDefId);
        requireStorageEnabled();
        SniffedUpload upload = openAndSniff(file);
        return uploadServicePhotoSniffed(serviceDefId, file, upload);
    }

    private ServiceDefinitionResponse uploadServicePhotoSniffed(
            UUID serviceDefId, MultipartFile file, SniffedUpload upload) {
        requireActiveServiceDefinition(serviceDefId);

        String newKey = buildKey("services/" + serviceDefId + "/", upload.mime());
        r2.uploadFile(newKey, upload.array(), upload.length(), upload.mime());
        String newUrl = r2.buildPublicUrl(newKey);

        PhotoResult result;
        try {
            result = txWrite.execute(status -> replacePhotoLocked(serviceDefId, newKey, newUrl));
        } catch (RuntimeException ex) {
            discardBlobUnlessCommitted(serviceDefId, newKey);
            throw ex;
        }

        // Post-commit by construction (txWrite.execute returned) — same cache set the former PATCH evicted.
        serviceCatalogService.evictServicePhotoCaches(serviceDefId, result.ownerType(), result.ownerId());
        return result.body();
    }

    /** Locked write step of the replace: runs inside {@code txWrite}. */
    private PhotoResult replacePhotoLocked(UUID serviceDefId, String newKey, String newUrl) {
        ServiceDefinition definition = lockActiveDefinition(serviceDefId);
        String supersededKey = definition.getPhotoR2Key();
        definition.setPhotoR2Key(newKey);
        definition.setPhotoUrl(newUrl);
        ServiceDefinition saved = serviceRepo.save(definition);
        // Registered as an afterCommit hook (we are inside txWrite); a rolled-back write never fires it.
        servicePhotoBlobPurger.purgeAfterCommit(serviceDefId, supersededKey);
        return toPhotoResult(saved);
    }

    /**
     * Removes a service definition's photo. Idempotent: a definition with no photo is a no-op (204, no R2
     * call). DB pointers are cleared FIRST under the row lock; the blob (by stored KEY) is deleted after
     * commit via {@link ServicePhotoBlobPurger}, so an R2 failure still leaves the DB cleared (accepted
     * orphan) and never a live pointer to a deleted blob. A legacy row (URL, no key) has its URL cleared
     * and nothing deleted in R2.
     */
    public void deleteServicePhoto(UUID actorId, UUID serviceDefId) {
        // Phase 345: same service-layer gate as uploadServicePhoto (controller is role-only).
        authz.enforceCanManageServiceDefinition(actorId, serviceDefId);
        requireActiveServiceDefinition(serviceDefId);

        PhotoCleared cleared = txWrite.execute(status -> {
            ServiceDefinition definition = lockActiveDefinition(serviceDefId);
            if (definition.getPhotoR2Key() == null && definition.getPhotoUrl() == null) {
                return null;
            }
            String key = definition.getPhotoR2Key();
            definition.setPhotoR2Key(null);
            definition.setPhotoUrl(null);
            serviceRepo.save(definition);
            servicePhotoBlobPurger.purgeAfterCommit(serviceDefId, key);
            return new PhotoCleared(definition.getOwnerType(), definition.getOwnerId());
        });

        if (cleared != null) {
            serviceCatalogService.evictServicePhotoCaches(serviceDefId, cleared.ownerType(), cleared.ownerId());
        }
    }

    /** Read-gate: 404 unless the definition AND (for a salon-owned one) its salon are active. */
    private void requireActiveServiceDefinition(UUID serviceDefId) {
        txRead(() -> serviceRepo.findIdIfDefinitionAndOwnerActive(serviceDefId)
                .orElseThrow(() -> new NotFoundException("Service definition not found: " + serviceDefId)));
    }

    /**
     * Row-locks the definition and re-checks it is still active — the in-lock half of the 404 rule (a
     * deactivate that committed between the read-gate and here). An owning salon's deactivation
     * deactivates all its definitions in the same transaction, so the definition's own flag covers it.
     */
    private ServiceDefinition lockActiveDefinition(UUID serviceDefId) {
        return serviceRepo.findByIdForUpdate(serviceDefId)
                .filter(ServiceDefinition::isActive)
                .orElseThrow(() -> new NotFoundException("Service definition not found: " + serviceDefId));
    }

    /**
     * Failure cleanup for the replace. A {@link RuntimeException} out of {@code txWrite.execute} does not
     * prove the write rolled back: a failure on the COMMIT acknowledgement (connection drop, timeout) can
     * leave the new key committed, and deleting that blob would leave the row pointing at a deleted object.
     * So rather than classify exceptions as pre- or post-commit, re-read the row's current key in a fresh
     * read transaction and delete the new blob ONLY when the row is positively known NOT to reference it.
     * If the re-read itself fails the outcome is unknown, so the blob is kept: an orphaned blob is an
     * accepted, harmless leak, a dangling pointer is user-visible data loss.
     */
    private void discardBlobUnlessCommitted(UUID serviceDefId, String newKey) {
        discardBlobUnlessReferenced(newKey, "service photo",
                () -> serviceRepo.findById(serviceDefId).map(ServiceDefinition::getPhotoR2Key).orElse(null));
    }

    /**
     * The shared "discard unless committed" body of every upload-first replace (avatar, service photo, salon
     * logo/cover): re-reads the row's CURRENT key in a fresh read transaction and deletes {@code newKey} ONLY
     * when the row is positively known not to reference it. An unreadable outcome keeps the blob (accepted
     * orphan) — a dangling pointer would be user-visible data loss.
     *
     * @param label        non-PII log label ("avatar", "service photo", ...)
     * @param currentKeyOf reads the row's current key ({@code null} when the row or key is absent)
     */
    private void discardBlobUnlessReferenced(String newKey, String label, Supplier<String> currentKeyOf) {
        boolean referenced;
        try {
            referenced = newKey.equals(txRead(currentKeyOf));
        } catch (RuntimeException readEx) {
            log.warn("Could not verify {} commit state; keeping new blob (key=[key omitted]): {}",
                    label, readEx.getClass().getSimpleName());
            return;
        }
        if (!referenced) {
            discardUnreferencedBlob(newKey);
        }
    }

    /** Best-effort delete of a freshly uploaded blob that no committed row references. */
    private void discardUnreferencedBlob(String key) {
        try {
            r2.deleteFile(key);
        } catch (RuntimeException cleanupEx) {
            // Key embeds the definition UUID — omit it from the log.
            log.warn("Failed to discard unreferenced blob (key=[key omitted]): {}",
                    cleanupEx.getClass().getSimpleName());
        }
    }

    private record PhotoCleared(OwnerType ownerType, UUID ownerId) {}

    private record PhotoResult(ServiceDefinitionResponse body,
                               OwnerType ownerType, UUID ownerId) {}

    private static PhotoResult toPhotoResult(ServiceDefinition saved) {
        return new PhotoResult(ServiceDefinitionResponse.from(saved), saved.getOwnerType(), saved.getOwnerId());
    }

    // ------------------------------------------------------- salon logo / cover

    /**
     * Sets or replaces a salon's logo or cover (Phase 343). OWNER only: the controller's
     * {@code @PreAuthorize} admits only the salon's {@code SALON_OWNER}, and the salon-side steps re-prove
     * ownership both before the R2 upload ({@link SalonService#requireOwnedActiveSalon}) and under the row
     * lock ({@link SalonService#replaceSalonImageLocked}). Same flow as {@link #uploadServicePhoto}: storage
     * gate (503), single-open sniff, read-gate (403/404), upload the NEW blob under a fresh unique key outside
     * any transaction, then a short locked write that captures the superseded pointer; after commit, the
     * superseded blob is purged (only under {@code salons/<salonId>/<slot>/}); a failed write discards the new
     * blob unless the row is found to reference it ({@link #discardBlobUnlessReferenced}).
     */
    public SalonResponse uploadSalonImage(UUID actorId, UUID salonId, SalonImageSlot slot, MultipartFile file) {
        requireStorageEnabled();
        SniffedUpload upload = openAndSniff(file);
        return uploadSalonImageSniffed(actorId, salonId, slot, file, upload);
    }

    private SalonResponse uploadSalonImageSniffed(
            UUID actorId, UUID salonId, SalonImageSlot slot, MultipartFile file, SniffedUpload upload) {
        salonService.get().requireOwnedActiveSalon(actorId, salonId);

        String newKey = buildKey(slot.keyPrefix(salonId), upload.mime());
        r2.uploadFile(newKey, upload.array(), upload.length(), upload.mime());
        String newUrl = r2.buildPublicUrl(newKey);

        try {
            return txWrite.execute(status -> replaceSalonImageLocked(actorId, salonId, slot, newKey, newUrl));
        } catch (RuntimeException ex) {
            discardBlobUnlessReferenced(newKey, "salon image", () -> salonRepo.findById(salonId)
                    .map(salon -> salon.imagePointer(slot).key())
                    .orElse(null));
            throw ex;
        }
    }

    /** Locked write step of the salon-image replace: runs inside {@code txWrite}. */
    private SalonResponse replaceSalonImageLocked(
            UUID actorId, UUID salonId, SalonImageSlot slot, String newKey, String newUrl) {
        SalonService.SalonImageWrite write =
                salonService.get().replaceSalonImageLocked(actorId, salonId, slot, newUrl, newKey);
        // Registered AFTER SalonService's cache evictions, so a throwing purge callback can never skip them.
        purgeSalonImageKeyAfterCommit(salonId, slot, write.superseded());
        return write.body();
    }

    /**
     * Removes a salon's logo or cover (Phase 343 D7). Storage off answers 503 BEFORE any DB change (unlike the
     * avatar delete, the salon images are R2-only, so clearing the pointer while the blob cannot be deleted is
     * refused). An empty slot is a 204 no-op with no R2 call. Otherwise both pointers are cleared under the row
     * lock and the blob is purged after commit.
     */
    public void deleteSalonImage(UUID actorId, UUID salonId, SalonImageSlot slot) {
        requireStorageEnabled();
        txWrite.execute(status -> {
            SalonImagePointer cleared = salonService.get().clearSalonImageLocked(actorId, salonId, slot);
            purgeSalonImageKeyAfterCommit(salonId, slot, cleared);
            return null;
        });
    }

    /**
     * After-commit purge of a superseded/cleared salon image (D5 step 6, D6). Prefers the stored key; a legacy
     * row (URL only) has its key recovered from the URL. Either way the key is purged ONLY under
     * {@code salons/<salonId>/<slot>/} — anything else is an accepted orphan, WARN-logged without the URL/key.
     */
    private void purgeSalonImageKeyAfterCommit(UUID salonId, SalonImageSlot slot, SalonImagePointer pointer) {
        if (pointer == null || pointer.isEmpty()) {
            return;
        }
        String candidate = pointer.key() != null
                ? pointer.key()
                : r2.extractKeyFromPublicUrl(pointer.url()).orElse(null);
        if (candidate == null || !candidate.startsWith(slot.keyPrefix(salonId)) || candidate.contains("..")) {
            log.warn("Salon image purge skipped: superseded pointer outside the salon's own slot prefix; blob left "
                    + "as an accepted orphan (salon={}, slot={}, pointer=[omitted])", salonId, slot);
            return;
        }
        log.debug("Salon image purge registered (salon={}, slot={})", salonId, slot);
        afterCommitBlobPurger.purgeAfterCommit(List.of(candidate), SALON_IMAGE_PURGE_CONTEXT);
    }

    // --------------------------------------------------------------- portfolio

    /**
     * Personal master portfolio upload ({@code POST /media/portfolio}). Phase 362 D4 + phase 614: the controller
     * admits INDEPENDENT_MASTER and SALON_MASTER (the role gate is the controller's, B614 L2) — the target is resolved server-side from the principal (SEC-1); salon portfolios go through
     * {@link #uploadSalonPortfolioPhoto}.
     */
    public MediaFileResponse uploadPortfolioPhoto(UUID actorId, MultipartFile file) {
        // SEC-1: never trust a UUID from the request — the master is resolved from the principal. Resolved FIRST
        // (like the salon route's authz gate): a caller without an active master row is 403 before the storage
        // probe or the body is opened, so a forbidden caller never learns whether storage is on.
        PortfolioTarget target = txRead(() -> resolvePortfolioTarget(actorId));
        requireStorageEnabled();
        SniffedUpload upload = openAndSniff(file);
        // F2: the unlocked cap fast-fail — no R2 PUT at the cap.
        txRead(() -> {
            requireBelowPortfolioCap(mediaRepo.countByEntityTypeAndEntityIdAndMediaType(
                    EntityType.MASTER, target.entityId(), MediaType.PORTFOLIO));
            return null;
        });
        return storePortfolioPhoto(actorId, target, file, upload);
    }

    /**
     * Salon portfolio upload ({@code POST /salons/{salonId}/portfolio}, Phase 362 D1). The controller gate is
     * {@code canManageSalon} (owner or the salon's bound SALON_ADMIN); {@code enforceCanManageSalon} is its
     * service-layer twin, run before the storage probe so a forbidden caller never learns whether storage is on.
     * Then: storage gate (503), single-open sniff (400), read-gate (inactive/unknown salon -> 404, already at
     * the cap -> 409, one unlocked query), R2 upload outside any transaction, and the locked, capped insert
     * ({@link #storePortfolioPhoto}).
     */
    public MediaFileResponse uploadSalonPortfolioPhoto(UUID actorId, UUID salonId, MultipartFile file) {
        authz.enforceCanManageSalon(actorId, salonId);
        requireStorageEnabled();
        SniffedUpload upload = openAndSniff(file);
        requireActiveSalonBelowCap(salonId);
        PortfolioTarget target = new PortfolioTarget(EntityType.SALON, salonId,
                portfolioKeyPrefix(EntityType.SALON, salonId));
        return storePortfolioPhoto(actorId, target, file, upload);
    }

    /**
     * The shared upload-then-locked-write body of both portfolio uploads (Phase 362 D6):
     * <ol>
     *   <li>R2 upload OUTSIDE any transaction, under a fresh server-generated key;</li>
     *   <li>{@code txWrite}: row-lock the owning salon/master, count its portfolio, reject at the cap (409),
     *       insert — see {@link #enforcePortfolioCapLocked}. This locked check is authoritative; the unlocked
     *       pre-check before the R2 PUT is only a fast-fail;</li>
     *   <li>on failure of step 2 the new blob is discarded. A cap 409 or inactive 404 raised under the lock
     *       rolled back before {@code save}, and so does a lock timeout (the lock precedes the insert), so no
     *       row can reference the blob — it is deleted directly (F3, G4). Anything else (commit or DB error
     *       after save) is ambiguous, so the blob is deleted only when no committed row is found to reference
     *       it ({@link #discardBlobUnlessReferenced}). A lock timeout is reported as {@link PortfolioBusyException} (503 + {@code Retry-After}, F6a), never the 409
     *       the global {@code 55P03} mapping would give — 409 on this path always means the cap;</li>
     *   <li>post-commit eviction of the entity's {@code portfolio} cache entry (Phase 7.7 / D8).</li>
     * </ol>
     */
    private MediaFileResponse storePortfolioPhoto(
            UUID actorId, PortfolioTarget target, MultipartFile file, SniffedUpload upload) {
        String key = buildKey(target.prefix(), upload.mime());
        r2.uploadFile(key, upload.array(), upload.length(), upload.mime());
        String publicUrl = r2.buildPublicUrl(key);

        MediaFile saved;
        try {
            saved = txWrite.execute(status -> insertPortfolioRowLocked(actorId, target, key, publicUrl));
        } catch (PortfolioLimitReachedException | NotFoundException rolledBackBeforeSave) {
            discardUnreferencedBlob(key);
            throw rolledBackBeforeSave;
        } catch (PessimisticLockingFailureException lockLost) {
            // G4: the row lock is taken before save, so a lock timeout means no row can reference the blob.
            discardUnreferencedBlob(key);
            throw new PortfolioBusyException();
        } catch (RuntimeException ex) {
            discardPortfolioBlobUnlessReferenced(target, key);
            throw ex;
        }

        // Post-commit by construction — txWrite.execute() returns only after the transaction has committed.
        evictPortfolioCache(target.entityType(), target.entityId());
        return MediaFileResponse.from(saved);
    }

    /** Ambiguous-failure cleanup: the blob goes only when no committed row of the target references it. */
    private void discardPortfolioBlobUnlessReferenced(PortfolioTarget target, String key) {
        discardBlobUnlessReferenced(key, "portfolio", () ->
                mediaRepo.existsByEntityTypeAndEntityIdAndR2Key(target.entityType(), target.entityId(), key)
                        ? key : null);
    }

    /** Locked write step of a portfolio upload: runs inside {@code txWrite}. */
    private MediaFile insertPortfolioRowLocked(UUID actorId, PortfolioTarget target, String key, String publicUrl) {
        enforcePortfolioCapLocked(target.entityType(), target.entityId());
        return mediaRepo.save(MediaFile.builder()
                .uploader(userRepo.getReferenceById(actorId))
                .entityType(target.entityType())
                .entityId(target.entityId())
                .mediaType(MediaType.PORTFOLIO)
                .r2Key(key)
                .r2Url(publicUrl)
                .build());
    }

    /**
     * Phase 362 D5/D6 — the single portfolio cap check, shared by the salon and master upload paths. MUST run
     * inside the write transaction: it first row-locks the owning salon/master ({@code FOR NO KEY UPDATE},
     * self-conflicting), so two concurrent uploads for the same entity serialise and the second one counts the
     * first one's committed row. Without the lock both would read {@code MAX - 1} and both insert (the
     * {@code PortfolioCapConcurrencyIT} mutation target). The salon must still be active under the lock (a
     * deactivate committed since the read-gate) — 404 otherwise.
     *
     * @throws PortfolioLimitReachedException when the entity already holds {@link #MAX_PORTFOLIO_PHOTOS} photos
     */
    private void enforcePortfolioCapLocked(EntityType entityType, UUID entityId) {
        lockPortfolioOwner(entityType, entityId);
        requireBelowPortfolioCap(
                mediaRepo.countByEntityTypeAndEntityIdAndMediaType(entityType, entityId, MediaType.PORTFOLIO));
    }

    /** The cap rule, shared by the unlocked fast-fail and the authoritative locked check. */
    private static void requireBelowPortfolioCap(long count) {
        if (count >= MAX_PORTFOLIO_PHOTOS) {
            throw new PortfolioLimitReachedException();
        }
    }

    /**
     * Takes the owning row lock. Scalar projections only (F4/F5): no {@code Salon}/{@code Master} entity enters
     * the persistence context, so nothing is dirty-checked at commit.
     */
    private void lockPortfolioOwner(EntityType entityType, UUID entityId) {
        boolean locked = switch (entityType) {
            case SALON -> salonRepo.lockIsActiveForUpdate(entityId).orElse(false);
            case MASTER -> masterRepo.lockIdForUpdate(entityId).isPresent();
            case USER -> throw new IllegalStateException("USER has no portfolio");
        };
        if (!locked) {
            throw new NotFoundException(entityType == EntityType.SALON
                    ? "Salon not found: " + entityId
                    : "Master not found: " + entityId);
        }
    }

    /**
     * Read-gate before the R2 upload, ONE unlocked query (F2): 404 for an unknown or inactive salon, 409 when
     * the salon already holds {@link #MAX_PORTFOLIO_PHOTOS} photos — so a full portfolio never costs an R2 PUT
     * plus a DELETE. Not authoritative: the locked re-check in {@link #enforcePortfolioCapLocked} is.
     */
    private void requireActiveSalonBelowCap(UUID salonId) {
        long count = txRead(() -> mediaRepo.countPortfolioOfActiveSalon(salonId))
                .orElseThrow(() -> new NotFoundException("Salon not found: " + salonId));
        requireBelowPortfolioCap(count);
    }

    /**
     * Removes one master portfolio photo (INDEPENDENT_MASTER or SALON_MASTER, phase 614) ({@code DELETE /media/portfolio/{mediaId}}). Phase 362 D4:
     * MASTER rows only — a SALON row answers 404 (it is managed through
     * {@link #deleteSalonPortfolioPhoto}). Authorized by the row's OWNING ENTITY ({@code entity_id} = the
     * actor's own master id), never by who uploaded it. Phase 362 audit cycle 3 (H3, 2026-10-12): ONE query
     * ({@link MediaRepository#findPortfolioRowOfMasterUser}), and every not-yours case — missing, a SALON row,
     * another master's row — is the same 404 (formerly 403 for another master's row, an existence oracle).
     *
     * <p>Same M1 invariant as {@link #deleteAvatar}: the DB row is deleted FIRST, inside {@code txWrite}, and the
     * blob is purged only AFTER that transaction commits (via {@link AfterCommitBlobPurger#purgeAfterCommit}, on
     * {@code blobPurgeExecutor}). A failed or rolled-back row delete never touches R2. Security SEC-N1: the key
     * reaches R2 only when it sits under its own row's portfolio root.
     */
    public void deletePortfolioPhoto(UUID actorId, UUID mediaId) {
        DeleteTarget target = txWrite.execute(status -> {
            MediaFile mf = mediaRepo.findPortfolioRowOfMasterUser(mediaId, actorId)
                    .orElseThrow(() -> new NotFoundException("Media not found: " + mediaId));
            return deletePortfolioRow(mf);
        });

        // Phase 7.7: post-commit cache eviction. txWrite.execute() returns only after commit.
        evictPortfolioCache(target.entityType(), target.entityId());
    }

    /**
     * Removes one salon portfolio photo ({@code DELETE /salons/{salonId}/portfolio/{mediaId}}, Phase 362 D3).
     * <b>Locked rule (2026-10-12): salon photos belong to the salon.</b> Authorization is ONLY "can manage this
     * salon" ({@code enforceCanManageSalon}: owner or bound admin) — the uploader is never compared, so any
     * manager deletes any photo of that salon. The row must be a PORTFOLIO row of exactly {@code salonId}
     * (another salon's row addressed through this path -> 404), and the salon must be active (404).
     */
    public void deleteSalonPortfolioPhoto(UUID actorId, UUID salonId, UUID mediaId) {
        authz.enforceCanManageSalon(actorId, salonId);
        // G3: one query — the row loads only when it is this salon's PORTFOLIO row AND the salon is active.
        DeleteTarget target = txWrite.execute(status -> deletePortfolioRow(
                mediaRepo.findPortfolioRowOfActiveSalon(mediaId, salonId)
                        .orElseThrow(() -> new NotFoundException("Media not found: " + mediaId))));

        evictPortfolioCache(target.entityType(), target.entityId());
    }

    /**
     * Phase 396 D4 — support takedown of one portfolio photo (MASTER or SALON row), called only by
     * {@code ModerationService} behind {@code X-Internal-Key}: no actor, so no ownership check. Same M1 invariant as
     * the owner deletes ({@link #deletePortfolioRow}: row deleted in its own {@code txWrite}, blob purged only after
     * that commits) and the same post-commit portfolio-cache eviction.
     *
     * @return {@code false} when no {@code PORTFOLIO} row with this id exists (already deleted)
     */
    public boolean deletePortfolioPhotoForModeration(UUID mediaId) {
        Optional<DeleteTarget> target = txWrite.execute(status -> mediaRepo.findById(mediaId)
                .filter(mf -> mf.getMediaType() == MediaType.PORTFOLIO)
                .map(this::deletePortfolioRow));
        if (target == null || target.isEmpty()) {
            return false;
        }
        evictPortfolioCache(target.get().entityType(), target.get().entityId());
        return true;
    }

    /** Shared write step of both portfolio deletes: runs inside {@code txWrite}; registers the after-commit purge. */
    private DeleteTarget deletePortfolioRow(MediaFile mf) {
        DeleteTarget target = new DeleteTarget(mf.getR2Key(), mf.getEntityType(), mf.getEntityId());
        mediaRepo.delete(mf);
        if (isOwnPortfolioKey(target.entityType(), target.entityId(), target.r2Key())) {
            // afterCommit hook (we are inside txWrite): a rolled-back delete never fires it.
            afterCommitBlobPurger.purgeAfterCommit(List.of(target.r2Key()), PORTFOLIO_PURGE_CONTEXT);
        } else {
            logSkippedPortfolioKeys(1);
        }
        return target;
    }

    /** Resolved data for a portfolio delete — captured inside the write tx, scalars only. */
    private record DeleteTarget(String r2Key, EntityType entityType, UUID entityId) {}

    /**
     * Key builder shared by {@link Cacheable} SpEL expressions and the programmatic
     * {@link #evictPortfolioCache} helper. Using a plain {@code String} key avoids the
     * {@link SimpleKey} vs {@code List} mismatch that arises when mixing annotation-based
     * and programmatic cache access (Anti-Bug Playbook §F).
     */
    static String portfolioCacheKey(EntityType entityType, UUID entityId) {
        return entityType.name() + '_' + entityId;
    }

    /**
     * Non-paginated portfolio listing — kept for internal callers and tests.
     *
     * <p><b>Not cached.</b> The paginated overload
     * {@link #getPortfolio(EntityType, UUID, PageRequest)} owns the
     * {@code portfolio} cache slot for {@code (entityType, entityId)}. Caching
     * this overload with the same key caused a {@code ClassCastException} when
     * Caffeine returned a cached {@code List} to a caller expecting
     * {@code Page<MediaFileResponse>} (MEDIUM cache-key collision fix,
     * Anti-Bug Playbook §F). Internal callers that do not need pagination bear
     * the cost of an uncached read; the paginated controller path is the hot
     * public code path and remains cached.
     */
    @Transactional(readOnly = true)
    public List<MediaFileResponse> getPortfolio(EntityType entityType, UUID entityId) {
        // No need to touch getUploader() — MediaFileResponse.from does not access it,
        // so the LAZY association stays untouched and the listing avoids N+1.
        return mediaRepo.findByEntityTypeAndEntityId(entityType, entityId).stream()
                .map(MediaFileResponse::from)
                .toList();
    }

    /**
     * Paginated portfolio listing for the public GET portfolio controller endpoints
     * (PERF-M3).
     *
     * <p><b>This is the sole cached overload.</b> The non-paginated sibling
     * {@link #getPortfolio(EntityType, UUID)} is intentionally uncached to
     * prevent a {@code ClassCastException} from the shared cache key
     * {@code (entityType, entityId)}: Caffeine stores the first result and
     * returns it verbatim on the next hit, so a cached {@code List} returned to
     * a {@code Page}-expecting caller caused a 500 (MEDIUM fix, §F).
     *
     * <p>The controller always passes a fixed {@link PageRequest} (50 items,
     * sorted by {@code createdAt} DESC), ensuring the key is stable per entity
     * and avoids unbounded per-page cache entries. {@code sync = true} prevents
     * a thundering herd on popular public keys (Anti-Bug Playbook §F rule 7).
     * The inline SpEL string expression avoids the CGLIB-proxy visibility issue
     * that arises when referencing a non-public static method via
     * {@code T(ClassName).method()} (Anti-Bug §F).
     */
    /** Fixed sort applied regardless of the caller-supplied {@link PageRequest} sort. */
    private static final Sort PORTFOLIO_SORT = Sort.by(Sort.Direction.DESC, "createdAt");

    @Cacheable(value = PORTFOLIO_CACHE, sync = true,
               key = "#entityType.name() + '_' + #entityId")
    @Transactional(readOnly = true)
    public Page<MediaFileResponse> getPortfolio(EntityType entityType, UUID entityId, PageRequest pageable) {
        // Strip any caller-supplied sort and enforce createdAt DESC. The controller always
        // passes PORTFOLIO_PAGE (fixed sort), but this guard prevents a future call site
        // or test from accidentally injecting a different sort order, which would both
        // corrupt the deterministic cache key and allow arbitrary column enumeration.
        PageRequest sortedPageable = PageRequest.of(
                pageable.getPageNumber(),
                pageable.getPageSize(),
                PORTFOLIO_SORT
        );
        // B614 L1b: a deactivated master's photos are not public and the master can no longer delete them. Matches
        // MasterService#getMasterDetail's "profile is served" only for attached masters; the portfolio of an inactive
        // (or unknown) master is an empty page, never a 404. The cache key is unchanged.
        if (entityType == EntityType.MASTER && !masterRepo.existsByIdAndIsActiveTrue(entityId)) {
            return Page.empty(sortedPageable);
        }
        return mediaRepo.findByEntityTypeAndEntityId(entityType, entityId, sortedPageable)
                .map(MediaFileResponse::from);
    }

    /**
     * The newest {@code limit} photos of one entity, read straight from the database and NEVER cached.
     *
     * <p>Exists for {@code GET /book/{slug}/info} (phase 380), which embeds the first 12 photos. It must not
     * go through the cached {@link #getPortfolio(EntityType, UUID, PageRequest)}: that entry's key ignores
     * the page size, so whichever caller filled it first would dictate the page for the other (a 12-photo
     * page served to {@code /masters/{id}/portfolio}, or 50 photos embedded in the info payload). The info
     * payload is itself cached under {@code booking-slug-info}, so this read costs one statement per miss.
     * Same {@code createdAt DESC} order as the public portfolio endpoint.
     */
    @Transactional(readOnly = true)
    public List<MediaFileResponse> getLatestPortfolio(EntityType entityType, UUID entityId, int limit) {
        // List window, not a Page: no COUNT statement when the portfolio is as large as the cap.
        return mediaRepo.findWindowByEntityTypeAndEntityId(entityType, entityId, PageRequest.of(0, limit, PORTFOLIO_SORT))
                .stream()
                .map(MediaFileResponse::from)
                .toList();
    }

    /**
     * Narrow eviction of a single {@code portfolio} cache entry. Called from the
     * write paths AFTER {@link TransactionTemplate#execute} has returned (and the
     * transaction has therefore committed), so a parallel reader cannot repopulate
     * stale data between the commit and the eviction.
     *
     * <p>Uses the same String key as the {@link Cacheable} annotation on
     * {@link #getPortfolio(EntityType, UUID, PageRequest)} — the sole cached
     * read path since the non-paginated overload was decached to fix the
     * MEDIUM cache-key collision (§F).
     */
    private void evictPortfolioCache(EntityType entityType, UUID entityId) {
        Cache cache = cacheManager.getCache(PORTFOLIO_CACHE);
        if (cache != null) {
            cache.evictIfPresent(portfolioCacheKey(entityType, entityId));
        }
        if (entityType == EntityType.SALON) {
            // Phase 384 D5: the public salon booking page carries the salon portfolio.
            masterProfileCacheEvictor.evictSalonBookingPageAfterCommit(entityId);
        }
        if (entityType == EntityType.MASTER) {
            // Phase 380 D6: the public master booking page carries the first 12 portfolio photos.
            masterProfileCacheEvictor.evictBookingSlugInfoAfterCommit(entityId);
        }
    }

    // ---------------------------------------------------------- salon sweeper

    /**
     * Shared R2-plus-DB sweep body (REUSE-FIRST, Phase 268 D3), called only by {@link #deleteBySalon} — which
     * itself runs strictly after the salon-deletion transaction has committed, so this method is NOT bound by the
     * after-commit M1 rule that governs live writes (there is no live pointer left to protect: the salon is gone).
     *
     * <p><b>Order:</b> R2 FIRST — {@code extraKeys} (blobs that live OUTSIDE {@code media_files}, i.e. a salon's
     * logo/cover), then every own-prefix {@code rows} key in one batched {@code DeleteObjects} — THEN one batched
     * DB delete of {@code rows}, THEN post-commit portfolio-cache eviction. R2 deletion is best-effort: a failed
     * key is WARN-logged (key omitted) and the DB rows are still dropped — an accepted orphan blob, never a live
     * pointer to a deleted one.
     *
     * <p><b>Deliberately does NOT short-circuit on {@code rows.isEmpty()}</b> — a salon with a logo/cover but
     * zero portfolio photos (or the reverse) must still be swept. The only no-op is BOTH lists empty.
     *
     * @param rows      scalar {@code media_files} pointers (no entities), pre-read by the caller
     * @param extraKeys already-verified R2 keys for blobs that are not {@code media_files} rows
     * @param evictType together with {@code evictId}, an explicit portfolio-cache entry to evict in addition to
     *                  whatever {@code rows} themselves resolve to (covers the rows-empty case)
     */
    private void sweepBlobs(List<MediaFileKey> rows, List<String> extraKeys, EntityType evictType, UUID evictId) {
        if (rows.isEmpty() && extraKeys.isEmpty()) {
            return;
        }

        // R2 deletes OUTSIDE any transaction, batched into as few DeleteObjects round-trips as
        // R2StorageService#deleteFiles allows. Extra keys first, then rows.
        List<String> allKeys = new ArrayList<>(extraKeys.size() + rows.size());
        allKeys.addAll(extraKeys);
        int skipped = 0;
        for (MediaFileKey row : rows) {
            if (isOwnPortfolioKey(row.entityType(), row.entityId(), row.r2Key())) {
                allKeys.add(row.r2Key());
            } else {
                skipped++;
            }
        }
        logSkippedPortfolioKeys(skipped);

        // r2.deleteFiles never throws for a delete failure, partial or total (see its Javadoc) — it returns the
        // keys it could not delete. Only logged, never re-thrown; the DB rows are still dropped below.
        Set<String> failedKeys = allKeys.isEmpty() ? Set.of() : r2.deleteFiles(allKeys);
        for (String ignored : failedKeys) {
            // Key may encode an entity UUID — omit from WARN log to avoid PII in log aggregators.
            log.warn("R2 delete failed during media sweep (key=[key omitted])");
        }

        if (!rows.isEmpty()) {
            // deleteAllByIdInBatch: ONE `DELETE ... WHERE id IN (...)` (perf PERF-1) — no per-row merge SELECT.
            // Safe because MediaFile has no cascades, no orphanRemoval and no removal listener.
            List<UUID> ids = rows.stream().map(MediaFileKey::id).toList();
            txWrite.execute(status -> {
                mediaRepo.deleteAllByIdInBatch(ids);
                return null;
            });
        }

        Set<String> distinctKeys = new HashSet<>();
        for (MediaFileKey row : rows) {
            distinctKeys.add(portfolioCacheKey(row.entityType(), row.entityId()));
        }
        if (evictType != null && evictId != null) {
            distinctKeys.add(portfolioCacheKey(evictType, evictId));
        }
        evictPortfolioCacheKeys(distinctKeys);
    }

    /**
     * Purges a salon's imagery from R2 permanently — the Phase 268 D2/D3 sweep that {@code SalonService} runs on
     * {@code blobPurgeExecutor} AFTER its deletion transaction commits (D4/D8: never inline inside that
     * transaction, since {@link #txWrite} would otherwise hold a connection across R2 round-trips).
     *
     * <p>Covers all three imagery sets a deleted salon can carry (phase doc D2 table): the {@code media_files}
     * portfolio rows ({@code preReadRows}, captured as scalars INSIDE the deletion transaction, before a staff
     * hard-delete could cascade one away), and the logo/cover keys the caller resolved from
     * {@code salons.avatar_url}/{@code cover_image_url} via {@link #resolveSalonImageKey}.
     *
     * <p>Every {@code salonImageKeys} entry is RE-VERIFIED here against {@code salons/<salonId>/} (security S-M1,
     * defence in depth — no caller can hand this method an unchecked key); a mismatch is skipped and counted. The
     * {@code salons} pointer columns are nulled by the caller AFTER this returns (D4 R2-first-then-DB).
     *
     * @param salonId        the deleted salon's id — scopes the key check and names the explicit cache eviction
     * @param salonImageKeys logo/cover keys already resolved by {@link #resolveSalonImageKey} (never URLs)
     * @param preReadRows    the salon's {@code media_files} pointers, read before any staff hard-delete
     */
    public void deleteBySalon(UUID salonId, List<String> salonImageKeys, List<MediaFileKey> preReadRows) {
        List<String> extraKeys = new ArrayList<>(salonImageKeys.size());
        int skipped = 0;
        for (String key : salonImageKeys) {
            if (isOwnSalonImageKey(salonId, key)) {
                extraKeys.add(key);
            } else {
                skipped++;
            }
        }
        if (skipped > 0) {
            log.warn("Salon image purge skipped keys outside the salon's own prefix (salon={}, skippedCount={}, "
                    + "keys=[omitted])", salonId, skipped);
        }

        sweepBlobs(preReadRows, extraKeys, EntityType.SALON, salonId);
    }

    /**
     * The single place that decides which R2 object a salon logo/cover URL owns (security S-M1, mirrors
     * {@link #resolveAvatarKey(UUID, String, String)}). The key is recovered from the public URL via
     * {@link R2StorageService#extractKeyFromPublicUrl} (host verified, no traversal) and accepted ONLY under
     * the salon's own phase-343 root {@code salons/<salonId>/} — a foreign or corrupted pointer (another
     * salon's object, a user avatar, a portfolio key) must never become an arbitrary-object delete. A
     * mismatch is skipped with a WARN that omits the URL/key. Returns {@code null} when nothing is safe.
     *
     * <p>Phase 343 D8 key-first: the stored {@code r2Key} (V189) wins and is accepted only under
     * {@code salons/<salonId>/}; a NULL key (legacy row) falls back to recovering it from {@code url}.
     */
    public String resolveSalonImageKey(UUID salonId, String r2Key, String url) {
        if (r2Key == null) {
            return resolveSalonImageKey(salonId, url);
        }
        if (isOwnSalonImageKey(salonId, r2Key)) {
            return r2Key;
        }
        log.warn("Salon image purge skipped: key outside the salon's own key prefix (salon={}, key=[omitted])",
                salonId);
        return null;
    }

    /** URL-only form of {@link #resolveSalonImageKey(UUID, String, String)} — a legacy (key-less) row. */
    public String resolveSalonImageKey(UUID salonId, String url) {
        if (url == null) {
            return null;
        }
        String candidate = r2.extractKeyFromPublicUrl(url).orElse(null);
        if (isOwnSalonImageKey(salonId, candidate)) {
            return candidate;
        }
        log.warn("Salon image purge skipped: URL outside the salon's own key prefix (salon={}, url=[omitted])",
                salonId);
        return null;
    }

    /** S-M1 shape check shared by {@link #resolveSalonImageKey} and {@link #deleteBySalon}'s re-verification. */
    static boolean isOwnSalonImageKey(UUID salonId, String key) {
        return salonId != null && key != null && key.startsWith(SALON_IMAGE_KEY_ROOT + salonId + "/")
                && !key.contains("..");
    }

    private static void addIfPresent(List<String> keys, String key) {
        if (key != null) {
            keys.add(key);
        }
    }

    /**
     * The {@code media_files.r2_key} root a portfolio blob of {@code (entityType, entityId)} must live under —
     * the roots {@link #storePortfolioPhoto} (the only writer) uploads under: {@code portfolio/salons/<salonId>/} for
     * {@code SALON}, {@code portfolio/independent/<masterId>/} for {@code MASTER}. {@code USER} (and a null
     * type/id) has no portfolio root, so returns {@code null}.
     */
    static String portfolioKeyPrefix(EntityType entityType, UUID entityId) {
        if (entityType == null || entityId == null) {
            return null;
        }
        return switch (entityType) {
            case SALON -> SALON_PORTFOLIO_KEY_ROOT + entityId + "/";
            case MASTER -> MASTER_PORTFOLIO_KEY_ROOT + entityId + "/";
            case USER -> null;
        };
    }

    /**
     * Security S-L5: a {@code media_files.r2_key} reaches an R2 delete only when it sits under its OWN row's
     * portfolio root (plus V39's no-traversal shape), so a corrupted or raw-SQL-written row can never turn an
     * account/salon sweep into an arbitrary-object delete.
     */
    static boolean isOwnPortfolioKey(EntityType entityType, UUID entityId, String key) {
        String prefix = portfolioKeyPrefix(entityType, entityId);
        return prefix != null && key != null && key.startsWith(prefix) && !key.contains("..");
    }

    private static void logSkippedPortfolioKeys(int skipped) {
        if (skipped > 0) {
            log.warn("Media purge skipped keys outside their entity's portfolio prefix (skippedCount={}, keys=[omitted])",
                    skipped);
        }
    }

    /**
     * Permanently purges the R2 blobs of one or more hard-deleted accounts — called from the single
     * {@code afterCommit} that {@code AccountBlobPurgeRegistrar} registers (client/staff self-delete, and ONE
     * registration for a whole staff-disposal batch — P-M1). By then the {@code users} rows and the
     * accounts' own {@code media_files} rows (deleted by entity in that transaction, Phase 363 D4) are gone, so this is R2-only plus portfolio-cache eviction (never
     * {@link #sweepBlobs}, whose {@code mediaRepo.deleteAllByIdInBatch} would target vanished rows).
     *
     * <p>The avatar pointer is RE-VERIFIED here against {@code avatars/<userId>/} (S-L1); the R2 round-trip
     * is handed to {@code blobPurgeExecutor} via {@link AfterCommitBlobPurger#dispatch} so the committing
     * thread does not hold its JDBC connection across R2 (P-M2). Best-effort: failures are WARN-logged
     * (keys omitted) and never re-thrown.
     *
     * @param accounts scalar pointers captured BEFORE the delete (no entities — P-L3)
     */
    public void purgeUserBlobsAfterCommit(List<AccountBlobPointers> accounts) {
        List<String> keys = new ArrayList<>();
        Set<String> distinctCacheKeys = new HashSet<>();
        int skipped = 0;
        for (AccountBlobPointers account : accounts) {
            addIfPresent(keys, verifiedAccountAvatarKey(account));
            for (MediaFileKey media : account.media()) {
                if (isOwnPortfolioKey(media.entityType(), media.entityId(), media.r2Key())) {
                    keys.add(media.r2Key());
                } else {
                    skipped++;
                }
                distinctCacheKeys.add(portfolioCacheKey(media.entityType(), media.entityId()));
            }
        }
        logSkippedPortfolioKeys(skipped);
        evictPortfolioCacheKeys(distinctCacheKeys);
        // ONE batched DeleteObjects hand-off for every account (P-M1; deleteFiles chunks at 1000), run on
        // blobPurgeExecutor so the committing thread releases its JDBC connection without waiting on R2 (P-M2).
        afterCommitBlobPurger.dispatch(keys, ACCOUNT_PURGE_CONTEXT);
    }

    /**
     * Re-checks the avatar pointer against {@code avatars/<userId>/} at the purge boundary (security S-L1):
     * no caller can hand this method an unchecked key. A non-null pointer that fails the check is skipped
     * with a WARN (key/url omitted).
     */
    private String verifiedAccountAvatarKey(AccountBlobPointers account) {
        if (account.avatarR2Key() == null && account.avatarUrl() == null) {
            return null;
        }
        String key = resolveAvatarKey(account.userId(), account.avatarR2Key(), account.avatarUrl());
        if (key == null) {
            log.warn("Account avatar purge skipped: pointer outside avatars/<userId>/ (user={}, key=[omitted])",
                    account.userId());
        }
        return key;
    }

    private void evictPortfolioCacheKeys(Set<String> cacheKeys) {
        if (cacheKeys.isEmpty()) {
            return;
        }
        Cache cache = cacheManager.getCache(PORTFOLIO_CACHE);
        if (cache != null) {
            for (String key : cacheKeys) {
                cache.evictIfPresent(key);
            }
        }
    }

    // -------------------------------------------------------------- internals

    /** Run a read-only supplier inside {@link #txRead}. */
    private <T> T txRead(Supplier<T> work) {
        return txRead.execute(status -> work.get());
    }

    /**
     * Resolve the master a {@code /media/portfolio} upload belongs to from the authenticated actor. Phase 362
     * D4 + phase 614: INDEPENDENT_MASTER and SALON_MASTER (own master row only) — the former SALON_OWNER branch (oldest active salon) is gone; salon portfolios
     * take an explicit salon id via {@link #uploadSalonPortfolioPhoto}.
     */
    private PortfolioTarget resolvePortfolioTarget(UUID actorId) {
        // B614 L2: the role gate lives on the controller (@PreAuthorize); the service enforces ownership only —
        // an ACTIVE master row of the actor must exist (L1: a deactivated master is 403 before any R2 PUT).
        UUID masterId = masterRepo.findActiveIdByUserId(actorId)
                .orElseThrow(() -> new ForbiddenException("No master profile found for user"));
        return new PortfolioTarget(EntityType.MASTER, masterId, portfolioKeyPrefix(EntityType.MASTER, masterId));
    }

    /** Resolved owning entity for a portfolio upload — value object, no identity. */
    private record PortfolioTarget(EntityType entityType, UUID entityId, String prefix) {}

    /** The validated, metadata-stripped upload (what R2 receives): {@code bytes[0, length)} with the detected MIME. */
    public record SniffedUpload(String mime, byte[] array, int length) {
        /** {@code array} may hold stripped leftovers past {@code length}; only {@code array[0, length)} may be stored. */
        public SniffedUpload {
            if (length <= 0) {
                throw new IllegalArgumentException("length must be positive");
            }
            java.util.Objects.checkFromIndexSize(0, length, array.length);
        }

        /** The canonical extension of the detected MIME ({@code jpg}, {@code png}, {@code webp}). */
        public String extension() {
            return MIME_TO_EXT.get(mime);
        }
    }

    /**
     * Phase 622 (MED-66) — the shared upload gate for callers outside the media package (client-note photos): the same
     * 5 MB cap, magic-byte sniff, {@link ImageStructureValidator} structure / dimension check and metadata strip as the
     * five media endpoints (MED-13, MED-40, MED-42). Throws the same 400s; stores nothing.
     */
    public SniffedUpload sniffAndValidate(MultipartFile file) {
        return openAndSniff(file);
    }

    /**
     * The single validation choke point of all 5 upload endpoints (phase 615): reads the (5 MB-capped) part once,
     * sniffs the magic bytes, runs {@link ImageStructureValidator} and returns the validated, metadata-stripped
     * bytes with the detected MIME and their length.
     */
    private SniffedUpload openAndSniff(MultipartFile file) {
        if (file.isEmpty()) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "File must not be empty");
        }
        if (file.getSize() > MAX_FILE_BYTES) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "File exceeds 5 MB limit");
        }

        byte[] raw = readBounded(file);
        if (raw.length < 4) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "File too small");
        }
        String mime = detectMimeType(Arrays.copyOf(raw, HEADER_BYTES));
        // Phase 615: the one structural gate for all 5 upload endpoints (MED-40..42); the validated bytes are
        // what reaches R2, never the raw part.
        ValidatedImage image = ImageStructureValidator.validate(raw, mime);
        return new SniffedUpload(image.mime(), image.array(), image.length());
    }

    /**
     * Reads the whole part into an exactly-sized array (the declared size was already checked against
     * {@link #MAX_FILE_BYTES}). A stream shorter or longer than the declared size is a 400 (lying size).
     */
    private static byte[] readBounded(MultipartFile file) {
        byte[] raw = new byte[(int) file.getSize()];
        try (InputStream in = file.getInputStream()) {
            if (in.readNBytes(raw, 0, raw.length) != raw.length || in.read() != -1) {
                throw new BusinessException(HttpStatus.BAD_REQUEST, "Failed to read uploaded file");
            }
            return raw;
        } catch (IOException ex) {
            log.warn("Failed to read upload: {}", ex.getClass().getSimpleName());
            throw new BusinessException(HttpStatus.BAD_REQUEST, "Failed to read uploaded file");
        }
    }

    private String detectMimeType(byte[] header) {
        // JPEG: FF D8 FF
        if ((header[0] & 0xFF) == 0xFF
                && (header[1] & 0xFF) == 0xD8
                && (header[2] & 0xFF) == 0xFF) {
            return "image/jpeg";
        }
        // PNG: 89 50 4E 47
        if ((header[0] & 0xFF) == 0x89
                && header[1] == 0x50
                && header[2] == 0x4E
                && header[3] == 0x47) {
            return "image/png";
        }
        // WebP: RIFF....WEBP — 'RIFF' at 0..3 and 'WEBP' at 8..11
        if (header[0] == 0x52
                && header[1] == 0x49
                && header[2] == 0x46
                && header[3] == 0x46
                && header[8] == 0x57
                && header[9] == 0x45
                && header[10] == 0x42
                && header[11] == 0x50) {
            return "image/webp";
        }

        throw new BusinessException(HttpStatus.BAD_REQUEST, ImageRejection.UNSUPPORTED_MESSAGE);
    }

    // INVARIANT: every upload gets a never-reused key and objects are never overwritten.
    // R2StorageService.IMMUTABLE_CACHE_CONTROL (immutable plus a 7-day edge TTL) depends on this.
    // Never derive keys from client input or entity ids alone. See phase 417.
    /**
     * Build a server-generated R2 key from a stable prefix + millis + UUID + the
     * canonical extension for the detected MIME. Client filenames are never used.
     */
    private String buildKey(String prefix, String detectedMime) {
        String ext = MIME_TO_EXT.get(detectedMime);
        return prefix + Instant.now(clock).toEpochMilli() + "-" + UUID.randomUUID() + "." + ext;
    }
}
