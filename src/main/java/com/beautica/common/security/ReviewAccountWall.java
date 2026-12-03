package com.beautica.common.security;

import com.beautica.common.exception.NotFoundException;
import com.beautica.master.entity.Master;
import com.beautica.master.repository.MasterRepository;
import com.beautica.salon.entity.Salon;
import com.beautica.user.User;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * B589 (BOOK-90, AUTH-90) — the review wall: a booking never crosses between a review account (Google Play reviewer,
 * {@code users.is_review_account}) and a real user. The ONE side helper every create / reschedule / walk-in path calls.
 *
 * <p>A <b>review provider</b> is a master whose user is flagged, or whose salon's owner is flagged (D3: a salon's masters
 * inherit the owner's side). A crossing answers the endpoint's existing unknown-master 404 — same type, same message — so
 * the wall reveals nothing (D2). Uses the caller's already-loaded master / user / salon; the salon owner's flag is the one
 * extra statement (the owner is a lazy association) and only for a salon master.
 */
@Component
public class ReviewAccountWall {

    /** Byte-identical to the unknown / inactive master 404 of {@code POST /bookings}, {@code /appointments}, walk-in. */
    public static final String UNKNOWN_MASTER_MESSAGE = "Master not found or inactive";

    private final MasterRepository masterRepository;

    public ReviewAccountWall(MasterRepository masterRepository) {
        this.masterRepository = masterRepository;
    }

    /** B589 (GST-89) — by booking id, for guest-facing senders with no master in hand. */
    public boolean isReviewProviderBooking(UUID bookingId) {
        return masterRepository.isReviewProviderBooking(bookingId);
    }

    /** B589 (GST-89) — by visit (appointment) id. */
    public boolean isReviewProviderVisit(UUID appointmentId) {
        return masterRepository.isReviewProviderVisit(appointmentId);
    }

    /** By-id twin for callers with no open session (after-commit, outbox drain): one read, nothing lazy touched. */
    public boolean isReviewProvider(UUID masterId) {
        return masterRepository.isReviewProvider(masterId);
    }

    /** {@code true} when the master's user, or its salon's owner, is a review account. */
    public boolean isReviewProvider(Master master) {
        User masterUser = master.getUser();
        if (masterUser != null && masterUser.isReviewAccount()) {
            return true;
        }
        Salon salon = master.getSalon();
        if (salon == null) {
            return false;
        }
        User owner = salon.getOwner();
        return owner != null && owner.isReviewAccount();
    }

    /** {@code true} when {@code account} and the master's provider are on different sides of the wall. */
    public boolean crossesWall(User account, Master master) {
        return account.isReviewAccount() != isReviewProvider(master);
    }

    /** @throws NotFoundException the unknown-master 404 when {@code account} and the provider are on different sides */
    public void requireSameSide(User account, Master master) {
        if (crossesWall(account, master)) {
            throw unknownMaster();
        }
    }

    /**
     * The staff walk-in's check: the acting account (known only by id) against the master, both flags read in ONE statement
     * (no lazy salon-owner read on top).
     *
     * @return {@code true} when the master is a review provider (the caller then never attaches by phone nor sends a message)
     * @throws NotFoundException the unknown-master 404 when the actor and the provider are on different sides
     */
    public boolean requireSameSide(UUID actorId, UUID masterId) {
        // Fail closed: no row (unknown master or actor) is the unknown-master 404, never a pass.
        MasterRepository.ReviewSides sides = masterRepository.findReviewSides(masterId, actorId)
                .orElseThrow(ReviewAccountWall::unknownMaster);
        if (sides.getActorFlag() != sides.getProviderFlag()) {
            throw unknownMaster();
        }
        return sides.getProviderFlag();
    }

    /** A booking row's own check (reschedule): a registered client vs the booking's provider; a guest row has no side. */
    public void requireSameSideOrGuest(User clientOrNull, Master master) {
        if (clientOrNull != null && clientOrNull.isReviewAccount() != isReviewProviderCheap(master)) {
            throw unknownMaster();
        }
    }

    /**
     * Same verdict as {@link #isReviewProvider(Master)} without lazily loading the salon owner: the master's own user
     * (already fetched by the full-graph loads) and the salon-less case answer from memory; only a salon master whose
     * own user is not flagged pays ONE id-keyed probe. Guests, and independent masters, pay none.
     */
    private boolean isReviewProviderCheap(Master master) {
        User masterUser = master.getUser();
        if (masterUser != null && masterUser.isReviewAccount()) {
            return true;
        }
        return master.getSalon() != null && masterRepository.isReviewProvider(master.getId());
    }

    private static NotFoundException unknownMaster() {
        return new NotFoundException(UNKNOWN_MASTER_MESSAGE);
    }
}
