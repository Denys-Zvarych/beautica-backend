package com.beautica.common.security;

import com.beautica.common.exception.NotFoundException;
import com.beautica.master.entity.Master;
import com.beautica.master.repository.MasterRepository;
import com.beautica.salon.entity.Salon;
import com.beautica.user.User;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("ReviewAccountWall — B589 review wall side helper")
class ReviewAccountWallTest {

    @Mock private MasterRepository masterRepository;

    private ReviewAccountWall wall() {
        return new ReviewAccountWall(masterRepository);
    }

    private static User user(boolean review) {
        User u = mock(User.class);
        when(u.isReviewAccount()).thenReturn(review);
        return u;
    }

    private static Master independentMaster(boolean masterUserReview) {
        User masterUser = user(masterUserReview);
        Master m = mock(Master.class);
        when(m.getUser()).thenReturn(masterUser);
        when(m.getSalon()).thenReturn(null);
        return m;
    }

    private static Master salonMaster(boolean ownerReview) {
        User owner = user(ownerReview);
        User masterUser = user(false);
        Salon salon = mock(Salon.class);
        when(salon.getOwner()).thenReturn(owner);
        Master m = mock(Master.class);
        when(m.getUser()).thenReturn(masterUser);
        when(m.getSalon()).thenReturn(salon);
        return m;
    }

    @Test
    @DisplayName("should_beReviewProvider_when_independentMasterUserIsFlagged")
    void should_beReviewProvider_when_independentMasterUserIsFlagged() {
        assertThat(wall().isReviewProvider(independentMaster(true))).isTrue();
    }

    @Test
    @DisplayName("should_notBeReviewProvider_when_independentMasterUserIsNotFlagged")
    void should_notBeReviewProvider_when_independentMasterUserIsNotFlagged() {
        assertThat(wall().isReviewProvider(independentMaster(false))).isFalse();
    }

    @Test
    @DisplayName("should_beReviewProvider_when_salonOwnerIsFlaggedAndMasterUserIsNot")
    void should_beReviewProvider_when_salonOwnerIsFlaggedAndMasterUserIsNot() {
        assertThat(wall().isReviewProvider(salonMaster(true))).isTrue();
    }

    @Test
    @DisplayName("should_notBeReviewProvider_when_salonOwnerIsNotFlagged")
    void should_notBeReviewProvider_when_salonOwnerIsNotFlagged() {
        assertThat(wall().isReviewProvider(salonMaster(false))).isFalse();
    }

    @Test
    @DisplayName("should_notBeReviewProvider_when_masterIsDetachedAndSalonless")
    void should_notBeReviewProvider_when_masterIsDetachedAndSalonless() {
        Master m = mock(Master.class);
        when(m.getUser()).thenReturn(null);
        when(m.getSalon()).thenReturn(null);

        assertThat(wall().isReviewProvider(m)).isFalse();
    }

    @Test
    @DisplayName("should_passSameSide_when_bothFlaggedOrBothReal")
    void should_passSameSide_when_bothFlaggedOrBothReal() {
        assertThatCode(() -> wall().requireSameSide(user(true), independentMaster(true))).doesNotThrowAnyException();
        assertThatCode(() -> wall().requireSameSide(user(false), independentMaster(false))).doesNotThrowAnyException();
        assertThatCode(() -> wall().requireSameSide(user(true), salonMaster(true))).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("should_throwUnknownMaster404_when_flaggedClientBooksRealMaster")
    void should_throwUnknownMaster404_when_flaggedClientBooksRealMaster() {
        assertThatThrownBy(() -> wall().requireSameSide(user(true), independentMaster(false)))
                .isExactlyInstanceOf(NotFoundException.class)
                .hasMessage("Master not found or inactive");
    }

    @Test
    @DisplayName("should_throwUnknownMaster404_when_realClientBooksReviewSalonMaster")
    void should_throwUnknownMaster404_when_realClientBooksReviewSalonMaster() {
        assertThatThrownBy(() -> wall().requireSameSide(user(false), salonMaster(true)))
                .isExactlyInstanceOf(NotFoundException.class)
                .hasMessage("Master not found or inactive");
    }

    private MasterRepository.ReviewSides sides(boolean actor, boolean provider) {
        MasterRepository.ReviewSides sides = mock(MasterRepository.ReviewSides.class);
        when(sides.getActorFlag()).thenReturn(actor);
        when(sides.getProviderFlag()).thenReturn(provider);
        return sides;
    }

    @Test
    @DisplayName("should_throwUnknownMaster404_when_actorIsFlaggedAndMasterIsReal")
    void should_throwUnknownMaster404_when_actorIsFlaggedAndMasterIsReal() {
        UUID actor = UUID.randomUUID();
        UUID master = UUID.randomUUID();
        MasterRepository.ReviewSides crossing = sides(true, false);
        when(masterRepository.findReviewSides(master, actor)).thenReturn(Optional.of(crossing));

        assertThatThrownBy(() -> wall().requireSameSide(actor, master))
                .isExactlyInstanceOf(NotFoundException.class)
                .hasMessage(ReviewAccountWall.UNKNOWN_MASTER_MESSAGE);
    }

    @Test
    @DisplayName("should_throwUnknownMaster404_when_actorIsRealAndMasterIsReview")
    void should_throwUnknownMaster404_when_actorIsRealAndMasterIsReview() {
        UUID actor = UUID.randomUUID();
        UUID master = UUID.randomUUID();
        MasterRepository.ReviewSides crossing = sides(false, true);
        when(masterRepository.findReviewSides(master, actor)).thenReturn(Optional.of(crossing));

        assertThatThrownBy(() -> wall().requireSameSide(actor, master)).isExactlyInstanceOf(NotFoundException.class);
    }

    @Test
    @DisplayName("should_returnProviderSide_when_actorAndMasterAreOnTheSameSide")
    void should_returnProviderSide_when_actorAndMasterAreOnTheSameSide() {
        UUID actor = UUID.randomUUID();
        UUID real = UUID.randomUUID();
        UUID review = UUID.randomUUID();
        MasterRepository.ReviewSides realSides = sides(false, false);
        MasterRepository.ReviewSides reviewSides = sides(true, true);
        when(masterRepository.findReviewSides(real, actor)).thenReturn(Optional.of(realSides));
        when(masterRepository.findReviewSides(review, actor)).thenReturn(Optional.of(reviewSides));

        assertThat(wall().requireSameSide(actor, real)).isFalse();
        assertThat(wall().requireSameSide(actor, review)).isTrue();
    }

    @Test
    @DisplayName("should_failClosed_when_noSidesRowIsFound")
    void should_failClosed_when_noSidesRowIsFound() {
        UUID actor = UUID.randomUUID();
        UUID master = UUID.randomUUID();
        when(masterRepository.findReviewSides(master, actor)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> wall().requireSameSide(actor, master))
                .isExactlyInstanceOf(NotFoundException.class)
                .hasMessage(ReviewAccountWall.UNKNOWN_MASTER_MESSAGE);
    }

    @Test
    @DisplayName("should_beReviewProvider_when_masterUserIsFlaggedInARealSalon")
    void should_beReviewProvider_when_masterUserIsFlaggedInARealSalon() {
        User owner = user(false);
        User masterUser = user(true);
        Salon salon = mock(Salon.class);
        when(salon.getOwner()).thenReturn(owner);
        Master m = mock(Master.class);
        when(m.getUser()).thenReturn(masterUser);
        when(m.getSalon()).thenReturn(salon);

        assertThat(wall().isReviewProvider(m)).isTrue();
    }

    @Test
    @DisplayName("should_askOneIdProbeAndNeverTouchTheOwner_when_realClientMeetsSalonMaster")
    void should_askOneIdProbeAndNeverTouchTheOwner_when_realClientMeetsSalonMaster() {
        Salon salon = mock(Salon.class);
        Master m = mock(Master.class);
        UUID masterId = UUID.randomUUID();
        User masterUser = user(false);
        User client = user(false);
        when(m.getUser()).thenReturn(masterUser);
        when(m.getSalon()).thenReturn(salon);
        when(m.getId()).thenReturn(masterId);
        when(masterRepository.isReviewProvider(masterId)).thenReturn(true);

        assertThatThrownBy(() -> wall().requireSameSideOrGuest(client, m)).isInstanceOf(NotFoundException.class);

        verify(masterRepository).isReviewProvider(masterId);
        verify(salon, never()).getOwner();
    }

    @Test
    @DisplayName("should_askNoRepository_when_independentMasterOrGuest")
    void should_askNoRepository_when_independentMasterOrGuest() {
        User client = user(false);
        Master independent = independentMaster(false);
        wall().requireSameSideOrGuest(client, independent);
        wall().requireSameSideOrGuest(null, independent);

        verifyNoInteractions(masterRepository);
    }

    @Test
    @DisplayName("should_skipTheWall_when_theBookingRowIsAGuest")
    void should_skipTheWall_when_theBookingRowIsAGuest() {
        assertThatCode(() -> wall().requireSameSideOrGuest(null, independentMaster(true))).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("should_delegateToTheRepository_when_askedByMasterId")
    void should_delegateToTheRepository_when_askedByMasterId() {
        UUID masterId = UUID.randomUUID();
        when(masterRepository.isReviewProvider(masterId)).thenReturn(true);

        assertThat(wall().isReviewProvider(masterId)).isTrue();
    }
}
