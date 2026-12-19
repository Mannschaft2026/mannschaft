package com.mannschaft.app.gdpr.service;

import com.mannschaft.app.activity.event.ActivityStatsSettingsPurgeEventListener;
import com.mannschaft.app.dashboard.event.DashboardSettingsPurgeEventListener;
import com.mannschaft.app.gdpr.entity.AccountPurgeCompletionStatusEntity;
import com.mannschaft.app.gdpr.event.AccountPurgedEvent;
import com.mannschaft.app.gdpr.repository.AccountPurgeCompletionStatusRepository;
import com.mannschaft.app.member.event.TeamMemberProfilePurgeEventListener;
import com.mannschaft.app.shiftbudget.api.ShiftBudgetPublicationPrivacyApi;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link GdprSettingsPurgeRetryService} 単体テスト（Mockito）。
 *
 * <p>Phase F GDPR パージ手動 retry サービスのロジックを検証する。
 * リポジトリ・リスナーはすべて Mock で差し替え、純粋なビジネスロジックのみを検証する。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("GdprSettingsPurgeRetryService 単体テスト")
class GdprSettingsPurgeRetryServiceTest {

    private static final Instant RETRIED_AT = Instant.parse("2026-10-03T23:59:58Z");
    private static final Instant COMPLETED_AT = Instant.parse("2026-10-04T00:00:00Z");
    private static final LocalDateTime RETRIED_AT_SERVER = LocalDateTime.of(2026, 10, 4, 8, 59, 58);
    private static final LocalDateTime COMPLETED_AT_SERVER = LocalDateTime.of(2026, 10, 4, 9, 0);

    @Mock
    private AccountPurgeCompletionStatusRepository completionStatusRepository;
    @Mock
    private DashboardSettingsPurgeEventListener dashboardSettingsPurgeEventListener;
    @Mock
    private ActivityStatsSettingsPurgeEventListener activityStatsSettingsPurgeEventListener;
    @Mock
    private TeamMemberProfilePurgeEventListener teamMemberProfilePurgeEventListener;
    @Mock
    private com.mannschaft.app.social.event.SocialAnonymizationEventListener socialAnonymizationEventListener;
    @Mock
    private Clock clock;
    @Mock
    private ShiftBudgetPublicationPrivacyApi shiftBudgetPublicationPrivacyApi;
    @Mock
    private AccountPurgeCompletionService completionService;
    @Mock
    private AccountPurgeFailureRecorder failureRecorder;
    @Mock
    private EntityManager entityManager;
    @Mock
    private PlatformTransactionManager transactionManager;

    @InjectMocks
    private GdprSettingsPurgeRetryService service;

    // ---- テストヘルパー ----

    private AccountPurgeCompletionStatusEntity buildPendingEntity(Long userId, String domainName) {
        AccountPurgeCompletionStatusEntity entity = new AccountPurgeCompletionStatusEntity();
        entity.setUserId(userId);
        entity.setEmailHash("a".repeat(64));
        entity.setDomainName(domainName);
        entity.setStatus("PENDING");
        entity.setAttemptedAt(RETRIED_AT_SERVER.minusHours(3));
        entity.setRetryCount(0);
        return entity;
    }

    private AccountPurgeCompletionStatusEntity buildSuccessEntity(Long userId, String domainName) {
        AccountPurgeCompletionStatusEntity entity = new AccountPurgeCompletionStatusEntity();
        entity.setUserId(userId);
        entity.setEmailHash("a".repeat(64));
        entity.setDomainName(domainName);
        entity.setStatus("SUCCESS");
        entity.setAttemptedAt(RETRIED_AT_SERVER.minusHours(3));
        entity.setCompletedAt(RETRIED_AT_SERVER.minusHours(2));
        entity.setRetryCount(1);
        return entity;
    }

    @Test
    @DisplayName("設定owner proxyの完了失敗もPENDINGのまま試行回数へ記録する")
    void settingsOwnerCommitFailureRemainsPending() {
        Long userId = 909L;
        var entity = buildPendingEntity(userId, "dashboard");
        given(completionStatusRepository.findByUserIdAndDomainName(userId, "dashboard"))
                .willReturn(Optional.of(entity));
        given(clock.instant()).willReturn(RETRIED_AT);
        doThrow(new org.springframework.transaction.TransactionSystemException("owner commit"))
                .when(dashboardSettingsPurgeEventListener).retryPurge(userId);

        var result = service.retryDomainPurge(userId, "dashboard");

        assertThat(result.succeeded()).isFalse();
        assertThat(entity.getStatus()).isEqualTo("PENDING");
        assertThat(entity.getRetryCount()).isEqualTo(1);
        assertThat(entity.getLastRetriedAt()).isEqualTo(RETRIED_AT_SERVER);
        assertThat(entity.getCompletedAt()).isNull();
        verify(completionStatusRepository).save(entity);
    }

    @Test
    @DisplayName("設定owner proxyがcommit成立して返った後だけSUCCESSへ進む")
    void settingsSuccessFollowsOwnerProxyReturn() {
        Long userId = 910L;
        var entity = buildPendingEntity(userId, "dashboard");
        given(completionStatusRepository.findByUserIdAndDomainName(userId, "dashboard"))
                .willReturn(Optional.of(entity));
        given(clock.instant()).willReturn(RETRIED_AT, COMPLETED_AT);
        given(dashboardSettingsPurgeEventListener.retryPurge(userId)).willAnswer(invocation -> {
            assertThat(entity.getStatus()).isEqualTo("PENDING");
            assertThat(entity.getCompletedAt()).isNull();
            verify(clock, never()).instant();
            return true;
        });

        var result = service.retryDomainPurge(userId, "dashboard");

        assertThat(result.succeeded()).isTrue();
        assertThat(entity.getStatus()).isEqualTo("SUCCESS");
        assertThat(entity.getLastRetriedAt()).isEqualTo(RETRIED_AT_SERVER);
        assertThat(entity.getCompletedAt()).isEqualTo(COMPLETED_AT_SERVER);
        verify(completionStatusRepository).save(entity);
    }

    @Test
    @DisplayName("CMP-261008-1704 AC-20c: social（フォロー行の物理削除）の再試行は所有リスナーに委譲され、成功後に SUCCESS へ進む（試練）")
    void socialFollowPurgeCanRetry() {
        Long userId = 1704L;
        var social = buildPendingEntity(userId, "social");
        given(completionStatusRepository.findByUserIdAndDomainName(userId, "social"))
                .willReturn(Optional.of(social));
        given(clock.instant()).willReturn(RETRIED_AT, COMPLETED_AT);
        given(socialAnonymizationEventListener.retryPurge(userId)).willReturn(true);

        assertThat(service.supports("social")).isTrue();
        assertThat(service.retryDomainPurge(userId, "social").succeeded()).isTrue();

        verify(socialAnonymizationEventListener).retryPurge(userId);
        assertThat(social.getStatus()).isEqualTo("SUCCESS");
    }

    @Test
    @DisplayName("活動統計と歴代紹介の再試行は共存し、それぞれの所有リスナーに委譲される")
    void activityAndHistoricalProfilesCanBothRetry() {
        Long userId = 912L;
        var activity = buildPendingEntity(userId, "activity");
        var member = buildPendingEntity(userId, "member");
        given(completionStatusRepository.findByUserIdAndDomainName(userId, "activity"))
                .willReturn(Optional.of(activity));
        given(completionStatusRepository.findByUserIdAndDomainName(userId, "member"))
                .willReturn(Optional.of(member));
        given(clock.instant()).willReturn(RETRIED_AT);
        given(activityStatsSettingsPurgeEventListener.retryPurge(userId)).willReturn(true);
        given(teamMemberProfilePurgeEventListener.retryPurge(userId)).willReturn(true);

        assertThat(service.supports("activity")).isTrue();
        assertThat(service.supports("member")).isTrue();
        assertThat(service.retryDomainPurge(userId, "activity").succeeded()).isTrue();
        assertThat(service.retryDomainPurge(userId, "member").succeeded()).isTrue();

        verify(activityStatsSettingsPurgeEventListener).retryPurge(userId);
        verify(teamMemberProfilePurgeEventListener).retryPurge(userId);
        assertThat(activity.getStatus()).isEqualTo("SUCCESS");
        assertThat(member.getStatus()).isEqualTo("SUCCESS");
    }

    @Test
    @DisplayName("旧公開予算操作台帳は安全な消去がコミットしてから完了を記録する")
    void shiftBudgetCompletesOnlyAfterOwnerCommit() {
        Long userId = 4308L;
        given(shiftBudgetPublicationPrivacyApi.eraseWithdrawnUserOperations(userId)).willReturn(true);

        service.onShiftBudgetAccountPurged(new AccountPurgedEvent(userId, "hash"));

        var sequence = inOrder(shiftBudgetPublicationPrivacyApi, completionService);
        sequence.verify(shiftBudgetPublicationPrivacyApi).eraseWithdrawnUserOperations(userId);
        sequence.verify(completionService).markDomainSuccess(userId, "shiftbudget");
    }

    @Test
    @DisplayName("旧公開予算操作台帳に解放待ち行が残ると退会処理の完了を記録しない")
    void shiftBudgetRemainsPendingWhileRowsRemain() {
        Long userId = 4308L;
        given(shiftBudgetPublicationPrivacyApi.eraseWithdrawnUserOperations(userId)).willReturn(false);

        service.onShiftBudgetAccountPurged(new AccountPurgedEvent(userId, "hash"));

        verify(completionService, never()).markDomainSuccess(userId, "shiftbudget");
    }

    @Test
    @DisplayName("旧公開予算操作台帳の消去コミット失敗は監査に記録し完了を記録しない")
    void shiftBudgetOwnerFailureIsAudited() {
        Long userId = 4308L;
        var failure = new TransactionSystemException("owner commit");
        given(shiftBudgetPublicationPrivacyApi.eraseWithdrawnUserOperations(userId)).willThrow(failure);

        assertThatThrownBy(() -> service.onShiftBudgetAccountPurged(new AccountPurgedEvent(userId, "hash")))
                .isSameAs(failure);

        verify(failureRecorder).record(userId, "shiftbudget", failure);
        verify(completionService, never()).markDomainSuccess(userId, "shiftbudget");
    }

    @Test
    @DisplayName("旧操作台帳の手動再試行で残存したときは並行完了をPENDINGへ戻さない")
    void shiftBudgetRetryDoesNotOverwriteConcurrentSuccess() {
        Long userId = 4308L;
        var pending = buildPendingEntity(userId, "shiftbudget");
        var concurrentSuccess = buildSuccessEntity(userId, "shiftbudget");
        given(completionStatusRepository.findByUserIdAndDomainName(userId, "shiftbudget"))
                .willReturn(Optional.of(pending), Optional.of(concurrentSuccess));
        given(shiftBudgetPublicationPrivacyApi.eraseWithdrawnUserOperations(userId)).willReturn(false);
        given(clock.instant()).willReturn(RETRIED_AT);
        Query update = mock(Query.class, RETURNS_SELF);
        given(entityManager.createQuery(anyString())).willReturn(update);
        given(transactionManager.getTransaction(any())).willReturn(new SimpleTransactionStatus());

        var result = service.retryDomainPurge(userId, "shiftbudget");

        assertThat(result.succeeded()).isFalse();
        assertThat(result.newStatus()).isEqualTo("SUCCESS");
        assertThat(result.retryCount()).isEqualTo(1);
        var sequence = inOrder(shiftBudgetPublicationPrivacyApi, transactionManager, update);
        sequence.verify(shiftBudgetPublicationPrivacyApi).eraseWithdrawnUserOperations(userId);
        sequence.verify(transactionManager).getTransaction(any());
        sequence.verify(update).setParameter("succeeded", false);
        sequence.verify(update).executeUpdate();
        sequence.verify(transactionManager).commit(any());
        verify(completionStatusRepository, never()).save(any());
    }

    @Test
    @DisplayName("既SUCCESSの設定domainではownerへ再度入らず試行数も維持する")
    void settingsAlreadySuccessfulDoesNotRetry() {
        Long userId = 911L;
        var entity = buildSuccessEntity(userId, "dashboard");
        given(completionStatusRepository.findByUserIdAndDomainName(userId, "dashboard"))
                .willReturn(Optional.of(entity));

        var result = service.retryDomainPurge(userId, "dashboard");

        assertThat(result.succeeded()).isTrue();
        assertThat(result.retryCount()).isEqualTo(1);
        verify(dashboardSettingsPurgeEventListener, never()).retryPurge(userId);
        verify(clock, never()).instant();
        verify(completionStatusRepository, never()).save(entity);
    }
}
