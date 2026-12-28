package com.mannschaft.app.recruitment.service;

import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.market.MarketErrorCode;
import com.mannschaft.app.recruitment.CancellationPaymentStatus;
import com.mannschaft.app.recruitment.RecruitmentErrorCode;
import com.mannschaft.app.recruitment.RecruitmentPenaltyActiveException;
import com.mannschaft.app.recruitment.RecruitmentListingStatus;
import com.mannschaft.app.recruitment.RecruitmentMapper;
import com.mannschaft.app.recruitment.RecruitmentParticipantStatus;
import com.mannschaft.app.recruitment.RecruitmentParticipantType;
import com.mannschaft.app.recruitment.RecruitmentParticipationType;
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import com.mannschaft.app.recruitment.RecruitmentVisibility;
import com.mannschaft.app.recruitment.dto.ApplyToRecruitmentRequest;
import com.mannschaft.app.recruitment.dto.CancelMyApplicationRequest;
import com.mannschaft.app.recruitment.entity.RecruitmentListingEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentParticipantEntity;
import com.mannschaft.app.recruitment.repository.RecruitmentCancellationRecordRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentListingRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentParticipantHistoryRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentParticipantRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentUserPenaltyRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;
import java.lang.reflect.Field;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link RecruitmentParticipantService} の単体テスト。
 * §5.2 申込・§5.3 キャンセル・§9.10 acknowledged_fee 必須を中心に検証する。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("RecruitmentParticipantService 単体テスト")
class RecruitmentParticipantServiceTest {

    @Mock private ScopeLifecycleLockService scopeLifecycleLockService;

    @Mock
    private RecruitmentParticipantRepository participantRepository;

    @Mock
    private RecruitmentListingRepository listingRepository;

    @Mock
    private RecruitmentParticipantHistoryRepository historyRepository;

    @Mock
    private RecruitmentCancellationRecordRepository cancellationRecordRepository;

    @Mock
    private RecruitmentUserPenaltyRepository penaltyRepository;

    @Mock
    private RecruitmentCancellationPolicyService policyService;

    @Mock
    private RecruitmentListingService listingService;

    @Mock
    private AccessControlService accessControlService;

    @Mock
    private RecruitmentMapper mapper;

    /**
     * CMP-260930-1932: FULL 到達時は最終認証通知を同期送信せず、MarketListingReachedFullEvent を publish する
     * （旧: MarketFinalizeService#sendFinalizeConfirmation の同期呼び出し）。
     */
    @Mock
    private org.springframework.context.ApplicationEventPublisher eventPublisher;

    @Mock
    private com.mannschaft.app.common.visibility.ContentVisibilityChecker visibilityChecker;

    @InjectMocks
    private RecruitmentParticipantService service;

    private static final Long LISTING_ID = 200L;
    private static final Long USER_ID = 1L;

    // ========================================
    // §9.10 acknowledged_fee 必須
    // ========================================

    @Nested
    @DisplayName("cancelMyApplication - §9.10")
    class CancelAcknowledgement {

        @Test
        @DisplayName("acknowledged_fee=false → FEE_NOT_ACKNOWLEDGED (RECRUITMENT_304)")
        void cancel_notAcknowledged_throws304() {
            CancelMyApplicationRequest request = new CancelMyApplicationRequest(false, null);

            assertThatThrownBy(() -> service.cancelMyApplication(LISTING_ID, USER_ID, request))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(RecruitmentErrorCode.FEE_NOT_ACKNOWLEDGED);
        }

        @Test
        @DisplayName("request=null → FEE_NOT_ACKNOWLEDGED")
        void cancel_nullRequest_throws304() {
            assertThatThrownBy(() -> service.cancelMyApplication(LISTING_ID, USER_ID, null))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(RecruitmentErrorCode.FEE_NOT_ACKNOWLEDGED);
        }

        @Test
        @DisplayName("fee_amount_at_request != 計算値 → CANCELLATION_FEE_MISMATCH (RECRUITMENT_308)")
        void cancel_feeMismatch_throws308() throws Exception {
            CancelMyApplicationRequest request = new CancelMyApplicationRequest(true, 1000); // 表示額 1000

            RecruitmentListingEntity listing = buildOpenListing();
            RecruitmentParticipantEntity participant = buildConfirmedParticipant();

            given(listingRepository.findByIdForUpdate(LISTING_ID)).willReturn(Optional.of(listing));
            given(participantRepository.findActiveByListingAndUser(LISTING_ID, USER_ID))
                    .willReturn(Optional.of(participant));
            given(policyService.calculateFee(any(), any()))
                    .willReturn(new RecruitmentCancellationPolicyService.CalculatedFee(
                            null, null, null, null, 2500, false, 50.0)); // 実際は 2500

            assertThatThrownBy(() -> service.cancelMyApplication(LISTING_ID, USER_ID, request))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(RecruitmentErrorCode.CANCELLATION_FEE_MISMATCH);
        }
    }

    // ========================================
    // §5.2 申込
    // ========================================

    @Nested
    @DisplayName("apply - §5.2")
    class Apply {

        @Test
        @DisplayName("DRAFT 状態 → DRAFT_NOT_APPLICABLE")
        void apply_draftStatus_throws() throws Exception {
            RecruitmentListingEntity listing = buildOpenListing();
            setField(listing, "status", RecruitmentListingStatus.DRAFT);
            given(listingRepository.findByIdForUpdate(LISTING_ID)).willReturn(Optional.of(listing));
            // 未払いチェック (空)
            lenient().when(cancellationRecordRepository.existsByUserIdAndPaymentStatusIn(
                    eq(USER_ID), any(Collection.class))).thenReturn(false);

            ApplyToRecruitmentRequest request = new ApplyToRecruitmentRequest(
                    RecruitmentParticipantType.USER, null, null);

            assertThatThrownBy(() -> service.apply(LISTING_ID, USER_ID, request
                    .withMutationScope(new RecruitmentMutationScope(RecruitmentScopeType.TEAM, 10L, 0L))))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(RecruitmentErrorCode.DRAFT_NOT_APPLICABLE);
        }

        @Test
        @DisplayName("CMP-260930-1932 AC-7: 申込で FULL に到達したら MarketListingReachedFullEvent を publish する（同期送信しない）")
        void apply_reachesFull_publishesReachedFullEvent() throws Exception {
            RecruitmentListingEntity listing = buildOpenListing();
            setField(listing, "visibility", RecruitmentVisibility.PUBLIC);
            RecruitmentListingEntity afterIncrement = buildOpenListing();
            setField(afterIncrement, "status", RecruitmentListingStatus.FULL);
            given(listingRepository.findByIdForUpdate(LISTING_ID)).willReturn(Optional.of(listing));
            given(listingRepository.incrementConfirmedAtomic(LISTING_ID)).willReturn(1);
            given(listingRepository.findById(LISTING_ID)).willReturn(Optional.of(afterIncrement));
            given(participantRepository.save(any(RecruitmentParticipantEntity.class)))
                    .willAnswer(invocation -> invocation.getArgument(0));

            service.apply(LISTING_ID, USER_ID + 1,
                    new ApplyToRecruitmentRequest(RecruitmentParticipantType.USER, null, null)
                            .withMutationScope(new RecruitmentMutationScope(RecruitmentScopeType.TEAM, 10L, 0L)));

            verify(eventPublisher).publishEvent(
                    new com.mannschaft.app.recruitment.event.MarketListingReachedFullEvent(LISTING_ID));
        }

        @Test
        @DisplayName("CMP-260930-1932: 申込で FULL に達しなければ MarketListingReachedFullEvent を publish しない")
        void apply_notFull_doesNotPublishReachedFullEvent() throws Exception {
            RecruitmentListingEntity listing = buildOpenListing();
            setField(listing, "visibility", RecruitmentVisibility.PUBLIC);
            given(listingRepository.findByIdForUpdate(LISTING_ID)).willReturn(Optional.of(listing));
            given(listingRepository.incrementConfirmedAtomic(LISTING_ID)).willReturn(1);
            given(listingRepository.findById(LISTING_ID)).willReturn(Optional.of(listing));
            given(participantRepository.save(any(RecruitmentParticipantEntity.class)))
                    .willAnswer(invocation -> invocation.getArgument(0));

            service.apply(LISTING_ID, USER_ID + 1,
                    new ApplyToRecruitmentRequest(RecruitmentParticipantType.USER, null, null)
                            .withMutationScope(new RecruitmentMutationScope(RecruitmentScopeType.TEAM, 10L, 0L)));

            verify(eventPublisher, org.mockito.Mockito.never()).publishEvent(
                    any(com.mannschaft.app.recruitment.event.MarketListingReachedFullEvent.class));
        }

        @Test
        @DisplayName("公開PERSONAL札へ札主以外のユーザーが応募できる")
        void apply_personalByAnotherUser_succeeds() throws Exception {
            RecruitmentListingEntity listing = buildOpenListing();
            setField(listing, "scopeType", RecruitmentScopeType.PERSONAL);
            setField(listing, "scopeId", USER_ID);
            given(listingRepository.findByIdForUpdate(LISTING_ID)).willReturn(Optional.of(listing));
            given(listingRepository.incrementConfirmedAtomic(LISTING_ID)).willReturn(1);
            given(listingRepository.findById(LISTING_ID)).willReturn(Optional.of(listing));
            given(participantRepository.save(any(RecruitmentParticipantEntity.class)))
                    .willAnswer(invocation -> invocation.getArgument(0));

            assertThatCode(() -> service.apply(LISTING_ID, USER_ID + 1,
                    new ApplyToRecruitmentRequest(RecruitmentParticipantType.USER, null, null)
                            .withMutationScope(new RecruitmentMutationScope(RecruitmentScopeType.PERSONAL, USER_ID, 0L))))
                    .doesNotThrowAnyException();

            verify(visibilityChecker).assertCanView(
                    com.mannschaft.app.common.visibility.ReferenceType.RECRUITMENT_LISTING,
                    LISTING_ID, USER_ID + 1);
            verify(participantRepository).save(any(RecruitmentParticipantEntity.class));
        }

        @Test
        @DisplayName("PERSONAL札主本人の応募はMARKET_007を優先し後段Repositoryを呼ばない")
        void apply_personalOwner_throwsMarket007First() throws Exception {
            RecruitmentListingEntity listing = buildOpenListing();
            setField(listing, "scopeType", RecruitmentScopeType.PERSONAL);
            setField(listing, "scopeId", USER_ID);
            given(listingRepository.findByIdForUpdate(LISTING_ID)).willReturn(Optional.of(listing));

            assertThatThrownBy(() -> service.apply(LISTING_ID, USER_ID,
                    new ApplyToRecruitmentRequest(RecruitmentParticipantType.USER, null, null)
                            .withMutationScope(new RecruitmentMutationScope(RecruitmentScopeType.PERSONAL, USER_ID, 0L))))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(MarketErrorCode.SELF_APPLICATION_FORBIDDEN);

            verify(cancellationRecordRepository, never()).existsByUserIdAndPaymentStatusIn(anyLong(), any());
        }

        @Test
        @DisplayName("締切過ぎ → DEADLINE_EXCEEDED")
        void apply_deadlineExceeded_throws() throws Exception {
            RecruitmentListingEntity listing = buildOpenListing();
            setField(listing, "applicationDeadline", LocalDateTime.now().minusHours(1));
            given(listingRepository.findByIdForUpdate(LISTING_ID)).willReturn(Optional.of(listing));

            ApplyToRecruitmentRequest request = new ApplyToRecruitmentRequest(
                    RecruitmentParticipantType.USER, null, null);

            assertThatThrownBy(() -> service.apply(LISTING_ID, USER_ID, request
                    .withMutationScope(new RecruitmentMutationScope(RecruitmentScopeType.TEAM, 10L, 0L))))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(RecruitmentErrorCode.DEADLINE_EXCEEDED);
        }

        @Test
        @DisplayName("有効なローカルまたは GLOBAL ペナルティ中は募集への申込を拒否する")
        void apply_activePenalty_throws300() throws Exception {
            RecruitmentListingEntity listing = buildOpenListing();
            given(listingRepository.findByIdForUpdate(LISTING_ID)).willReturn(Optional.of(listing));
            LocalDateTime expiresAt = LocalDateTime.now().plusDays(5);
            given(penaltyRepository.findApplicableActivePenaltyExpiry(
                    eq(USER_ID), eq(listing.getScopeType()), eq(listing.getScopeId()),
                    any(LocalDateTime.class))).willReturn(expiresAt);

            assertThatThrownBy(() -> service.apply(LISTING_ID, USER_ID,
                    new ApplyToRecruitmentRequest(RecruitmentParticipantType.USER, null, null)
                            .withMutationScope(new RecruitmentMutationScope(RecruitmentScopeType.TEAM, 10L, 0L))))
                    .isInstanceOfSatisfying(RecruitmentPenaltyActiveException.class, ex -> {
                        assertThat(ex.getErrorCode()).isEqualTo(RecruitmentErrorCode.PENALTY_ACTIVE);
                        assertThat(ex.getExpiresAt()).isEqualTo(expiresAt.atZone(
                                com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser.SERVER_ZONE).toInstant());
                    });
            verify(participantRepository, never()).save(any());
        }

        @Test
        @DisplayName("INDIVIDUAL listing に TEAM 申込 → PARTICIPATION_TYPE_MISMATCH")
        void apply_typeMismatch_throws() throws Exception {
            RecruitmentListingEntity listing = buildOpenListing(); // INDIVIDUAL
            given(listingRepository.findByIdForUpdate(LISTING_ID)).willReturn(Optional.of(listing));

            ApplyToRecruitmentRequest request = new ApplyToRecruitmentRequest(
                    RecruitmentParticipantType.TEAM, 99L, null);

            assertThatThrownBy(() -> service.apply(LISTING_ID, USER_ID, request
                    .withMutationScope(new RecruitmentMutationScope(RecruitmentScopeType.TEAM, 10L, 0L))))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(RecruitmentErrorCode.PARTICIPATION_TYPE_MISMATCH);
        }

        @Test
        @DisplayName("未払いキャンセル料あり → CANCELLATION_PAYMENT_FAILED")
        void apply_unpaidCancellation_throws() throws Exception {
            RecruitmentListingEntity listing = buildOpenListing();
            given(listingRepository.findByIdForUpdate(LISTING_ID)).willReturn(Optional.of(listing));
            given(cancellationRecordRepository.existsByUserIdAndPaymentStatusIn(
                    eq(USER_ID), any(Collection.class))).willReturn(true);

            ApplyToRecruitmentRequest request = new ApplyToRecruitmentRequest(
                    RecruitmentParticipantType.USER, null, null);

            assertThatThrownBy(() -> service.apply(LISTING_ID, USER_ID, request
                    .withMutationScope(new RecruitmentMutationScope(RecruitmentScopeType.TEAM, 10L, 0L))))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(RecruitmentErrorCode.CANCELLATION_PAYMENT_FAILED);
        }
    }

    @Nested
    @DisplayName("PERSONAL運用経路")
    class PersonalOperationalRouteGuard {

        @Test
        @DisplayName("応募者本人はPERSONAL札への応募を取り消せる")
        void cancel_personal_succeeds() throws Exception {
            RecruitmentListingEntity listing = buildOpenListing();
            setField(listing, "scopeType", RecruitmentScopeType.PERSONAL);
            RecruitmentParticipantEntity participant = buildConfirmedParticipant();
            given(listingRepository.findByIdForUpdate(LISTING_ID)).willReturn(Optional.of(listing));
            given(participantRepository.findActiveByListingAndUser(LISTING_ID, USER_ID))
                    .willReturn(Optional.of(participant));
            given(policyService.calculateFee(any(), any()))
                    .willReturn(new RecruitmentCancellationPolicyService.CalculatedFee(
                            null, null, null, null, 0, true, 48.0));
            given(cancellationRecordRepository.save(any()))
                    .willAnswer(invocation -> invocation.getArgument(0));

            assertThatCode(() -> service.cancelMyApplication(LISTING_ID, USER_ID,
                    new CancelMyApplicationRequest(true, 0)))
                    .doesNotThrowAnyException();

            verify(participantRepository).save(participant);
        }

        @Test
        @DisplayName("参加者一覧はPERSONAL札を不在と同じ RECRUITMENT_001 で存在秘匿し参加者Repositoryを呼ばない")
        void listParticipants_personal_doesNotQueryParticipant() throws Exception {
            RecruitmentListingEntity listing = buildOpenListing();
            setField(listing, "scopeType", RecruitmentScopeType.PERSONAL);
            given(listingService.findOrThrow(LISTING_ID)).willReturn(listing);

            assertThatThrownBy(() -> service.listParticipants(LISTING_ID,
                    org.springframework.data.domain.PageRequest.of(0, 20)))
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(RecruitmentErrorCode.LISTING_NOT_FOUND);

            verify(participantRepository, never()).findByListingIdOrderByAppliedAtAsc(anyLong(), any());
        }

        @Test
        @DisplayName("出席記録はPERSONAL札を不在と同じ RECRUITMENT_001 で存在秘匿し参加者Repositoryを呼ばない")
        void markAttended_personal_doesNotQueryParticipant() throws Exception {
            RecruitmentListingEntity listing = buildOpenListing();
            setField(listing, "scopeType", RecruitmentScopeType.PERSONAL);
            given(listingRepository.findByIdForUpdate(LISTING_ID)).willReturn(Optional.of(listing));

            assertThatThrownBy(() -> service.markAttended(LISTING_ID, 999L, USER_ID,
                    new RecruitmentMutationScope(RecruitmentScopeType.PERSONAL, 10L, 0L)))
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(RecruitmentErrorCode.LISTING_NOT_FOUND);

            verify(participantRepository, never()).findByIdAndListingId(anyLong(), anyLong());
        }
    }

    // ========================================
    // ヘルパー
    // ========================================

    private RecruitmentListingEntity buildOpenListing() throws Exception {
        RecruitmentListingEntity listing = RecruitmentListingEntity.builder()
                .scopeType(RecruitmentScopeType.TEAM)
                .scopeId(10L)
                .categoryId(100L)
                .title("test")
                .participationType(RecruitmentParticipationType.INDIVIDUAL)
                .startAt(LocalDateTime.now().plusDays(2))
                .endAt(LocalDateTime.now().plusDays(2).plusHours(2))
                .applicationDeadline(LocalDateTime.now().plusDays(1))
                .autoCancelAt(LocalDateTime.now().plusDays(1))
                .capacity(10)
                .minCapacity(1)
                .visibility(RecruitmentVisibility.SCOPE_ONLY)
                .createdBy(USER_ID)
                .build();
        setField(listing, "id", LISTING_ID);
        setField(listing, "status", RecruitmentListingStatus.OPEN);
        return listing;
    }

    private RecruitmentParticipantEntity buildConfirmedParticipant() throws Exception {
        RecruitmentParticipantEntity p = RecruitmentParticipantEntity.builder()
                .listingId(LISTING_ID)
                .participantType(RecruitmentParticipantType.USER)
                .userId(USER_ID)
                .appliedBy(USER_ID)
                .status(RecruitmentParticipantStatus.CONFIRMED)
                .build();
        setField(p, "id", 999L);
        return p;
    }

    private void setField(Object entity, String name, Object value) throws Exception {
        Class<?> clazz = entity.getClass();
        while (clazz != null) {
            try {
                Field f = clazz.getDeclaredField(name);
                f.setAccessible(true);
                f.set(entity, value);
                return;
            } catch (NoSuchFieldException e) {
                clazz = clazz.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }
}
