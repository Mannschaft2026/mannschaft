package com.mannschaft.app.common.storage.quota;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.storage.quota.entity.StoragePlanEntity;
import com.mannschaft.app.common.storage.quota.entity.StorageSubscriptionEntity;
import com.mannschaft.app.common.storage.quota.repository.StoragePlanRepository;
import com.mannschaft.app.common.storage.quota.repository.StorageSubscriptionRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * {@link StorageSubscriptionProvisioningService} の単体テスト（Phase 4-D 根治）。
 *
 * <p>デフォルトサブスクリプションの自動作成（未存在時 INSERT・既存時は再利用・
 * デフォルトプラン未登録エラー・並行作成レース時の取り直し）を検証する。
 * 本 Bean は {@code REQUIRES_NEW} で外側 readOnly トランザクションから分離され、
 * INSERT が確実にプライマリで実行される（read-only コネクション INSERT 500 の根治）。</p>
 *
 * <p>CMP-261217-0206 S-2 で書き直した: 一意制約違反を捕まえて同じ取引の素の SELECT で再検索する旧実装は、
 * REPEATABLE READ のスナップショットで相手の行が見えず、失敗した flush の後のセッションも使い続けていた（Codex 重大①）。
 * 新しい設計は「既にあれば何もしない INSERT」→「ロックを掛けた読み取り」で取り直す。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("StorageSubscriptionProvisioningService 単体テスト")
class StorageSubscriptionProvisioningServiceTest {

    private static final Long USER_ID = 100L;
    private static final Long PLAN_ID = 1L;

    @Mock private StoragePlanRepository planRepository;
    @Mock private StorageSubscriptionRepository subscriptionRepository;

    @InjectMocks private StorageSubscriptionProvisioningService service;

    private StoragePlanEntity defaultPersonalPlan() {
        return StoragePlanEntity.builder()
                .id(PLAN_ID).name("フリー（個人）").scopeLevel("PERSONAL")
                .includedBytes(1024L * 1024 * 1024).isDefault(true)
                .build();
    }

    @Test
    @DisplayName("CMP-261217-0206 S-2 未存在なら既定プランで「既にあれば何もしない INSERT」を行い、ロックを掛けた読み取りで取り直して返す（saveAndFlush は使わない）")
    void 未存在で作成() {
        StorageSubscriptionEntity created = StorageSubscriptionEntity.builder()
                .id(11L).scopeType("PERSONAL").scopeId(USER_ID)
                .planId(PLAN_ID).usedBytes(0L).fileCount(0).build();
        given(subscriptionRepository.findByScopeTypeAndScopeId("PERSONAL", USER_ID))
                .willReturn(Optional.empty());
        given(planRepository.findFirstByScopeLevelAndIsDefaultTrueAndDeletedAtIsNull("PERSONAL"))
                .willReturn(Optional.of(defaultPersonalPlan()));
        given(subscriptionRepository.insertDefaultIfAbsent(eq("PERSONAL"), eq(USER_ID), eq(PLAN_ID),
                any(LocalDateTime.class))).willReturn(1);
        given(subscriptionRepository.findForUpdate("PERSONAL", USER_ID)).willReturn(Optional.of(created));

        StorageSubscriptionEntity result =
                service.getOrCreateDefault(StorageScopeType.PERSONAL, USER_ID);

        assertThat(result).isSameAs(created);
        InOrder order = inOrder(subscriptionRepository);
        order.verify(subscriptionRepository).findByScopeTypeAndScopeId("PERSONAL", USER_ID);
        order.verify(subscriptionRepository).insertDefaultIfAbsent(eq("PERSONAL"), eq(USER_ID), eq(PLAN_ID),
                any(LocalDateTime.class));
        order.verify(subscriptionRepository).findForUpdate("PERSONAL", USER_ID);
        verify(subscriptionRepository, never()).saveAndFlush(any());
        verify(subscriptionRepository, never()).save(any());
    }

    @Test
    @DisplayName("既存があれば INSERT せず再利用する")
    void 既存を再利用() {
        StorageSubscriptionEntity existing = StorageSubscriptionEntity.builder()
                .id(11L).scopeType("PERSONAL").scopeId(USER_ID)
                .planId(PLAN_ID).usedBytes(5L).fileCount(1).build();
        given(subscriptionRepository.findByScopeTypeAndScopeId("PERSONAL", USER_ID))
                .willReturn(Optional.of(existing));

        StorageSubscriptionEntity result =
                service.getOrCreateDefault(StorageScopeType.PERSONAL, USER_ID);

        assertThat(result).isSameAs(existing);
        verify(subscriptionRepository, never()).saveAndFlush(any());
        verify(subscriptionRepository, never()).insertDefaultIfAbsent(any(), any(), any(), any());
        verify(planRepository, never())
                .findFirstByScopeLevelAndIsDefaultTrueAndDeletedAtIsNull(any());
    }

    @Test
    @DisplayName("デフォルトプラン未登録なら SUBSCRIPTION_NOT_FOUND")
    void デフォルトプラン未登録() {
        given(subscriptionRepository.findByScopeTypeAndScopeId("PERSONAL", USER_ID))
                .willReturn(Optional.empty());
        given(planRepository.findFirstByScopeLevelAndIsDefaultTrueAndDeletedAtIsNull("PERSONAL"))
                .willReturn(Optional.empty());

        assertThatThrownBy(() -> service.getOrCreateDefault(StorageScopeType.PERSONAL, USER_ID))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode",
                        StorageQuotaErrorCode.SUBSCRIPTION_NOT_FOUND);
        verify(subscriptionRepository, never()).insertDefaultIfAbsent(any(), any(), any(), any());
    }

    @Test
    @DisplayName("CMP-261217-0206 S-2 並行初回作成で相手が先に INSERT していても例外にせず（影響 0 行）、素の SELECT で再検索せずにロックを掛けた読み取りで相手の行を返す")
    void 並行作成レースではロックを掛けた読み取りで取り直す() {
        StorageSubscriptionEntity concurrent = StorageSubscriptionEntity.builder()
                .id(12L).scopeType("PERSONAL").scopeId(USER_ID)
                .planId(PLAN_ID).usedBytes(0L).fileCount(0).build();
        given(subscriptionRepository.findByScopeTypeAndScopeId("PERSONAL", USER_ID))
                .willReturn(Optional.empty());
        given(planRepository.findFirstByScopeLevelAndIsDefaultTrueAndDeletedAtIsNull("PERSONAL"))
                .willReturn(Optional.of(defaultPersonalPlan()));
        // 相手が先に作っていた（ON DUPLICATE KEY UPDATE の何もしない更新で影響 0 行）
        given(subscriptionRepository.insertDefaultIfAbsent(eq("PERSONAL"), eq(USER_ID), eq(PLAN_ID),
                any(LocalDateTime.class))).willReturn(0);
        given(subscriptionRepository.findForUpdate("PERSONAL", USER_ID)).willReturn(Optional.of(concurrent));

        StorageSubscriptionEntity result =
                service.getOrCreateDefault(StorageScopeType.PERSONAL, USER_ID);

        assertThat(result).isSameAs(concurrent);
        // REPEATABLE READ では同じ取引の素の SELECT に相手のコミットが見えないので、素の再検索は 1 回目だけ
        verify(subscriptionRepository, times(1)).findByScopeTypeAndScopeId("PERSONAL", USER_ID);
        verify(subscriptionRepository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("CMP-261217-0206 S-2 INSERT の後にロックを掛けた読み取りでも行が見つからなければ SUBSCRIPTION_NOT_FOUND")
    void 作成後も見つからなければSUBSCRIPTION_NOT_FOUND() {
        given(subscriptionRepository.findByScopeTypeAndScopeId("PERSONAL", USER_ID))
                .willReturn(Optional.empty());
        given(planRepository.findFirstByScopeLevelAndIsDefaultTrueAndDeletedAtIsNull("PERSONAL"))
                .willReturn(Optional.of(defaultPersonalPlan()));
        given(subscriptionRepository.insertDefaultIfAbsent(eq("PERSONAL"), eq(USER_ID), eq(PLAN_ID),
                any(LocalDateTime.class))).willReturn(1);
        given(subscriptionRepository.findForUpdate("PERSONAL", USER_ID)).willReturn(Optional.empty());

        assertThatThrownBy(() -> service.getOrCreateDefault(StorageScopeType.PERSONAL, USER_ID))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", StorageQuotaErrorCode.SUBSCRIPTION_NOT_FOUND);
    }
}
