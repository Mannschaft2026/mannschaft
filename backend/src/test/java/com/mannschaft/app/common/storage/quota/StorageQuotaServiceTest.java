package com.mannschaft.app.common.storage.quota;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.storage.quota.entity.StoragePlanEntity;
import com.mannschaft.app.common.storage.quota.entity.StorageSubscriptionEntity;
import com.mannschaft.app.common.storage.quota.entity.StorageUsageLogEntity;
import com.mannschaft.app.common.storage.quota.repository.StoragePlanRepository;
import com.mannschaft.app.common.storage.quota.repository.StorageSubscriptionRepository;
import com.mannschaft.app.common.storage.quota.repository.StorageUsageLogRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * F13 統合ストレージクォータサービスのユニットテスト。
 *
 * <p>Phase 4-α 救出 PR で新設。設計書 §4 のクォータチェック共通フロー（included_bytes 内許可・
 * pricePerExtraGb による超過課金許可・max_bytes ハードブロック・recordUpload/Deletion の
 * lost-update 防止）を検証する。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("StorageQuotaService ユニットテスト")
class StorageQuotaServiceTest {

    private static final Long USER_ID = 100L;
    private static final Long PLAN_ID = 1L;
    private static final Long SUBSCRIPTION_ID = 11L;

    @Mock private StoragePlanRepository planRepository;
    @Mock private StorageSubscriptionRepository subscriptionRepository;
    @Mock private StorageUsageLogRepository usageLogRepository;
    @Mock private StorageSubscriptionProvisioningService subscriptionProvisioningService;
    /** CMP-261217-0206 S-1: ロック後の読み直し（refresh(PESSIMISTIC_WRITE)）に使う。設計: コンストラクタ注入。 */
    @Mock private EntityManager entityManager;

    @InjectMocks private StorageQuotaService service;

    private StoragePlanEntity hardBlockPersonalPlan;

    @BeforeEach
    void setUp() {
        // 個人プラン: 1GB 無料・超過課金なし（ハードブロック）
        hardBlockPersonalPlan = StoragePlanEntity.builder()
                .id(PLAN_ID)
                .name("フリー（個人）")
                .scopeLevel("PERSONAL")
                .includedBytes(1024L * 1024 * 1024) // 1GB
                .maxBytes(1024L * 1024 * 1024)
                .priceMonthly(BigDecimal.ZERO)
                .pricePerExtraGb(null)   // ハードブロック
                .isDefault(true)
                .sortOrder((short) 1)
                .build();
    }

    @Nested
    @DisplayName("checkQuota")
    class CheckQuota {

        @Test
        @DisplayName("正常系: included_bytes 内なら許可（既存 subscription）")
        void 正常系_既存サブスクリプション内() {
            StorageSubscriptionEntity sub = StorageSubscriptionEntity.builder()
                    .id(SUBSCRIPTION_ID).scopeType("PERSONAL").scopeId(USER_ID)
                    .planId(PLAN_ID).usedBytes(500L * 1024 * 1024).fileCount(10).build();
            given(subscriptionRepository.findByScopeTypeAndScopeId("PERSONAL", USER_ID))
                    .willReturn(Optional.of(sub));
            given(planRepository.findById(PLAN_ID)).willReturn(Optional.of(hardBlockPersonalPlan));

            // 500MB 既使用 + 100MB 追加 = 600MB ≤ 1GB → 許可
            service.checkQuota(StorageScopeType.PERSONAL, USER_ID, 100L * 1024 * 1024);
        }

        @Test
        @DisplayName("正常系: subscription 未存在なら provisioning（REQUIRES_NEW）へ委譲し、自身では INSERT しない")
        void 正常系_未存在で自動作成を委譲() {
            given(subscriptionRepository.findByScopeTypeAndScopeId("PERSONAL", USER_ID))
                    .willReturn(Optional.empty());
            StorageSubscriptionEntity created = StorageSubscriptionEntity.builder()
                    .id(SUBSCRIPTION_ID).scopeType("PERSONAL").scopeId(USER_ID)
                    .planId(PLAN_ID).usedBytes(0L).fileCount(0).build();
            given(subscriptionProvisioningService.getOrCreateDefault(StorageScopeType.PERSONAL, USER_ID))
                    .willReturn(created);
            given(planRepository.findById(PLAN_ID)).willReturn(Optional.of(hardBlockPersonalPlan));

            service.checkQuota(StorageScopeType.PERSONAL, USER_ID, 1L);

            // 作成は別 Bean の REQUIRES_NEW トランザクションへ委譲される（read-only コネクション INSERT の根治）
            verify(subscriptionProvisioningService).getOrCreateDefault(StorageScopeType.PERSONAL, USER_ID);
            // StorageQuotaService 自身は subscription を保存しない
            verify(subscriptionRepository, never()).save(any());
        }

        @Test
        @DisplayName("異常系: included_bytes 超過かつハードブロック → StorageQuotaExceededException")
        void 異常系_ハードブロック() {
            StorageSubscriptionEntity sub = StorageSubscriptionEntity.builder()
                    .id(SUBSCRIPTION_ID).scopeType("PERSONAL").scopeId(USER_ID)
                    .planId(PLAN_ID).usedBytes(1023L * 1024 * 1024).fileCount(10).build();
            given(subscriptionRepository.findByScopeTypeAndScopeId("PERSONAL", USER_ID))
                    .willReturn(Optional.of(sub));
            given(planRepository.findById(PLAN_ID)).willReturn(Optional.of(hardBlockPersonalPlan));

            // 1023MB + 10MB = 1033MB > 1GB → 拒否
            assertThatThrownBy(() ->
                    service.checkQuota(StorageScopeType.PERSONAL, USER_ID, 10L * 1024 * 1024))
                    .isInstanceOf(StorageQuotaExceededException.class)
                    .hasFieldOrPropertyWithValue("scopeType", StorageScopeType.PERSONAL)
                    .hasFieldOrPropertyWithValue("scopeId", USER_ID);
        }

        @Test
        @DisplayName("正常系: included_bytes 超過でも pricePerExtraGb があれば max_bytes 内で許可")
        void 正常系_超過課金プラン() {
            StoragePlanEntity overagePlan = hardBlockPersonalPlan.toBuilder()
                    .pricePerExtraGb(BigDecimal.valueOf(100))   // 超過課金あり
                    .maxBytes(2L * 1024 * 1024 * 1024)           // 2GB ハード上限
                    .build();
            StorageSubscriptionEntity sub = StorageSubscriptionEntity.builder()
                    .id(SUBSCRIPTION_ID).scopeType("PERSONAL").scopeId(USER_ID)
                    .planId(PLAN_ID).usedBytes(1024L * 1024 * 1024).fileCount(10).build();
            given(subscriptionRepository.findByScopeTypeAndScopeId("PERSONAL", USER_ID))
                    .willReturn(Optional.of(sub));
            given(planRepository.findById(PLAN_ID)).willReturn(Optional.of(overagePlan));

            // 1GB 既使用 + 500MB 追加 = 1.5GB > included(1GB) だが max(2GB) 内 → 許可
            service.checkQuota(StorageScopeType.PERSONAL, USER_ID, 500L * 1024 * 1024);
        }

        @Test
        @DisplayName("異常系: max_bytes 超過は超過課金プランでも拒否")
        void 異常系_max_bytes超過() {
            StoragePlanEntity overagePlan = hardBlockPersonalPlan.toBuilder()
                    .pricePerExtraGb(BigDecimal.valueOf(100))
                    .maxBytes(2L * 1024 * 1024 * 1024)
                    .build();
            StorageSubscriptionEntity sub = StorageSubscriptionEntity.builder()
                    .id(SUBSCRIPTION_ID).scopeType("PERSONAL").scopeId(USER_ID)
                    .planId(PLAN_ID).usedBytes(2L * 1024 * 1024 * 1024).fileCount(10).build();
            given(subscriptionRepository.findByScopeTypeAndScopeId("PERSONAL", USER_ID))
                    .willReturn(Optional.of(sub));
            given(planRepository.findById(PLAN_ID)).willReturn(Optional.of(overagePlan));

            assertThatThrownBy(() ->
                    service.checkQuota(StorageScopeType.PERSONAL, USER_ID, 1L))
                    .isInstanceOf(StorageQuotaExceededException.class);
        }

        @Test
        @DisplayName("異常系: provisioning が SUBSCRIPTION_NOT_FOUND を投げたら伝播する")
        void 異常系_プロビジョニング失敗を伝播() {
            given(subscriptionRepository.findByScopeTypeAndScopeId("PERSONAL", USER_ID))
                    .willReturn(Optional.empty());
            given(subscriptionProvisioningService.getOrCreateDefault(StorageScopeType.PERSONAL, USER_ID))
                    .willThrow(new BusinessException(StorageQuotaErrorCode.SUBSCRIPTION_NOT_FOUND));

            assertThatThrownBy(() ->
                    service.checkQuota(StorageScopeType.PERSONAL, USER_ID, 1L))
                    .isInstanceOf(BusinessException.class)
                    .hasFieldOrPropertyWithValue("errorCode",
                            StorageQuotaErrorCode.SUBSCRIPTION_NOT_FOUND);
        }

        @Test
        @DisplayName("異常系: fileSizeBytes が負数なら IllegalArgumentException")
        void 異常系_負のサイズ() {
            assertThatThrownBy(() ->
                    service.checkQuota(StorageScopeType.PERSONAL, USER_ID, -1L))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    @DisplayName("recordUpload / recordDeletion（CMP-261217-0206 S-1: 存在確認は exists。findByScopeTypeAndScopeId で先に読まない）")
    class RecordOperations {

        @Test
        @DisplayName("正常系: recordUpload で used_bytes と file_count が加算され、ログが INSERT される")
        void 正常系_recordUpload() {
            StorageSubscriptionEntity sub = StorageSubscriptionEntity.builder()
                    .id(SUBSCRIPTION_ID).scopeType("PERSONAL").scopeId(USER_ID)
                    .planId(PLAN_ID).usedBytes(1000L).fileCount(5).build();
            given(subscriptionRepository.existsByScopeTypeAndScopeId("PERSONAL", USER_ID)).willReturn(true);
            given(subscriptionRepository.findForUpdate("PERSONAL", USER_ID))
                    .willReturn(Optional.of(sub));
            given(subscriptionRepository.save(any(StorageSubscriptionEntity.class)))
                    .willAnswer(inv -> inv.getArgument(0));

            service.recordUpload(StorageScopeType.PERSONAL, USER_ID, 500L,
                    StorageFeatureType.PERSONAL_TIMETABLE_NOTES,
                    "timetable_slot_user_note_attachments", 999L, USER_ID);

            assertThat(sub.getUsedBytes()).isEqualTo(1500L);
            assertThat(sub.getFileCount()).isEqualTo(6);

            ArgumentCaptor<StorageUsageLogEntity> captor =
                    ArgumentCaptor.forClass(StorageUsageLogEntity.class);
            verify(usageLogRepository).save(captor.capture());
            StorageUsageLogEntity logEntity = captor.getValue();
            assertThat(logEntity.getDeltaBytes()).isEqualTo(500L);
            assertThat(logEntity.getAfterBytes()).isEqualTo(1500L);
            assertThat(logEntity.getFeatureType()).isEqualTo("PERSONAL_TIMETABLE_NOTES");
            assertThat(logEntity.getReferenceType()).isEqualTo("timetable_slot_user_note_attachments");
            assertThat(logEntity.getReferenceId()).isEqualTo(999L);
            assertThat(logEntity.getAction()).isEqualTo("UPLOAD");
            assertThat(logEntity.getActorId()).isEqualTo(USER_ID);
        }

        @Test
        @DisplayName("正常系: recordDeletion で used_bytes が減算され、負数を 0 にクランプ")
        void 正常系_recordDeletion_クランプ() {
            StorageSubscriptionEntity sub = StorageSubscriptionEntity.builder()
                    .id(SUBSCRIPTION_ID).scopeType("PERSONAL").scopeId(USER_ID)
                    .planId(PLAN_ID).usedBytes(100L).fileCount(1).build();
            given(subscriptionRepository.existsByScopeTypeAndScopeId("PERSONAL", USER_ID)).willReturn(true);
            given(subscriptionRepository.findForUpdate("PERSONAL", USER_ID))
                    .willReturn(Optional.of(sub));
            given(subscriptionRepository.save(any(StorageSubscriptionEntity.class)))
                    .willAnswer(inv -> inv.getArgument(0));

            // used 100 から 1000 引いても 0 にクランプ
            service.recordDeletion(StorageScopeType.PERSONAL, USER_ID, 1000L,
                    StorageFeatureType.PERSONAL_TIMETABLE_NOTES,
                    "timetable_slot_user_note_attachments", 999L, USER_ID);

            assertThat(sub.getUsedBytes()).isEqualTo(0L);
            assertThat(sub.getFileCount()).isEqualTo(0);

            ArgumentCaptor<StorageUsageLogEntity> captor =
                    ArgumentCaptor.forClass(StorageUsageLogEntity.class);
            verify(usageLogRepository).save(captor.capture());
            assertThat(captor.getValue().getAction()).isEqualTo("DELETE");
            assertThat(captor.getValue().getDeltaBytes()).isEqualTo(-1000L);
        }

        @Test
        @DisplayName("正常系: findForUpdate で悲観ロックを取得しに行く")
        void ロック取得() {
            StorageSubscriptionEntity sub = StorageSubscriptionEntity.builder()
                    .id(SUBSCRIPTION_ID).scopeType("PERSONAL").scopeId(USER_ID)
                    .planId(PLAN_ID).usedBytes(0L).fileCount(0).build();
            given(subscriptionRepository.existsByScopeTypeAndScopeId("PERSONAL", USER_ID)).willReturn(true);
            given(subscriptionRepository.findForUpdate("PERSONAL", USER_ID))
                    .willReturn(Optional.of(sub));
            given(subscriptionRepository.save(any(StorageSubscriptionEntity.class)))
                    .willAnswer(inv -> inv.getArgument(0));

            service.recordUpload(StorageScopeType.PERSONAL, USER_ID, 1L,
                    StorageFeatureType.PERSONAL_TIMETABLE_NOTES,
                    "ref", 1L, USER_ID);

            verify(subscriptionRepository).findForUpdate(eq("PERSONAL"), eq(USER_ID));
        }
    }

    @Nested
    @DisplayName("recordDeletionIfCounted（CMP-261227-0758）")
    class RecordDeletionIfCounted {

        @Test
        @DisplayName("計上済みなら、使用量ログに残る量と 1 件を減算する")
        void 計上済みなら減算する() {
            StorageSubscriptionEntity sub = subscription(1000L, 3);
            givenLockable(sub);
            givenSaveReturnsArgument();
            givenBalance(1, 300L);

            assertThat(delete()).isTrue();

            assertThat(sub.getUsedBytes()).isEqualTo(700L);
            assertThat(sub.getFileCount()).isEqualTo(2);
            ArgumentCaptor<StorageUsageLogEntity> captor = ArgumentCaptor.forClass(StorageUsageLogEntity.class);
            verify(usageLogRepository).save(captor.capture());
            assertThat(captor.getValue().getAction()).isEqualTo("DELETE");
            assertThat(captor.getValue().getDeltaBytes()).isEqualTo(-300L);
            assertThat(captor.getValue().getReferenceType()).isEqualTo("circulation_attachments");
            assertThat(captor.getValue().getReferenceId()).isEqualTo(9L);
        }

        @Test
        @DisplayName("計上が無い・減算済みなら、使用量もログも変えない")
        void 計上が無ければ何もしない() {
            StorageSubscriptionEntity sub = subscription(1000L, 3);
            givenLockable(sub);
            givenBalance(0, 0L);

            assertThat(delete()).isFalse();

            assertThat(sub.getUsedBytes()).isEqualTo(1000L);
            assertThat(sub.getFileCount()).isEqualTo(3);
            verify(usageLogRepository, never()).save(any());
        }

        @Test
        @DisplayName("契約が無ければ計上も無いので、契約を作らずに終える")
        void 契約が無ければ作らない() {
            given(subscriptionRepository.existsByScopeTypeAndScopeId("PERSONAL", USER_ID)).willReturn(false);

            assertThat(delete()).isFalse();

            verifyNoInteractions(subscriptionProvisioningService, usageLogRepository);
        }

        private boolean delete() {
            return service.recordDeletionIfCounted(StorageScopeType.PERSONAL, USER_ID, StorageFeatureType.CIRCULATION,
                    "circulation_attachments", 9L, USER_ID);
        }

        private void givenBalance(long fileCount, long bytes) {
            given(usageLogRepository.findUsageBalance(SUBSCRIPTION_ID, "CIRCULATION", "circulation_attachments", 9L))
                    .willReturn(new StorageUsageLogRepository.UsageBalance() {
                        @Override
                        public long getFileCount() {
                            return fileCount;
                        }

                        @Override
                        public long getBytes() {
                            return bytes;
                        }
                    });
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // CMP-261217-0206 試練（第 1 陣・Service）
    // ═════════════════════════════════════════════════════════════════════

    private static StorageSubscriptionEntity subscription(long usedBytes, int fileCount) {
        return StorageSubscriptionEntity.builder()
                .id(SUBSCRIPTION_ID).scopeType("PERSONAL").scopeId(USER_ID)
                .planId(PLAN_ID).usedBytes(usedBytes).fileCount(fileCount).build();
    }

    /** 契約が既にあり、ロックが取れる状態にする（findByScopeTypeAndScopeId は使わない）。 */
    private void givenLockable(StorageSubscriptionEntity sub) {
        given(subscriptionRepository.existsByScopeTypeAndScopeId("PERSONAL", USER_ID)).willReturn(true);
        given(subscriptionRepository.findForUpdate("PERSONAL", USER_ID)).willReturn(Optional.of(sub));
    }

    /**
     * ロックを掛けた読み直し（refresh）で、待機中に他の取引がコミットした増減を反映した値に変わることを模す。
     * 判定・加算・ログが refresh の<b>後</b>の値で行われることを確かめるため。
     */
    private void givenRefreshAdds(StorageSubscriptionEntity sub, long committedBytes, int committedCount) {
        doAnswer(inv -> {
            sub.applyDelta(committedBytes, committedCount);
            return null;
        }).when(entityManager).refresh(sub, LockModeType.PESSIMISTIC_WRITE);
    }

    private void givenSaveReturnsArgument() {
        given(subscriptionRepository.save(any(StorageSubscriptionEntity.class))).willAnswer(inv -> inv.getArgument(0));
    }

    private StoragePlanEntity overagePlan(long includedBytes, Long maxBytes) {
        return hardBlockPersonalPlan.toBuilder()
                .includedBytes(includedBytes)
                .maxBytes(maxBytes)
                .pricePerExtraGb(BigDecimal.valueOf(100))
                .build();
    }

    private StoragePlanEntity hardBlockPlan(long includedBytes) {
        return hardBlockPersonalPlan.toBuilder().includedBytes(includedBytes).maxBytes(includedBytes).build();
    }

    private StorageUsageLogEntity capturedLog() {
        ArgumentCaptor<StorageUsageLogEntity> captor = ArgumentCaptor.forClass(StorageUsageLogEntity.class);
        verify(usageLogRepository).save(captor.capture());
        return captor.getValue();
    }

    private void recordUploadWithinQuota(long bytes) {
        service.recordUploadWithinQuota(StorageScopeType.PERSONAL, USER_ID, bytes, StorageFeatureType.CMS,
                "blog_media_uploads", 77L, USER_ID);
    }

    /** 使用量を変える 4 つの公開 API（AC-27）。 */
    enum MutatingApi { RECORD_UPLOAD, RECORD_UUID_UPLOAD, RECORD_DELETION, RECORD_UUID_DELETION }

    private void invoke(MutatingApi api, long bytes) {
        switch (api) {
            case RECORD_UPLOAD -> service.recordUpload(StorageScopeType.PERSONAL, USER_ID, bytes,
                    StorageFeatureType.CMS, "ref", 1L, USER_ID);
            case RECORD_UUID_UPLOAD -> service.recordUuidUpload(StorageScopeType.PERSONAL, USER_ID, bytes,
                    StorageFeatureType.SCHEDULE_MEDIA, "ref", UUID.randomUUID(), USER_ID);
            case RECORD_DELETION -> service.recordDeletion(StorageScopeType.PERSONAL, USER_ID, bytes,
                    StorageFeatureType.CMS, "ref", 1L, USER_ID);
            case RECORD_UUID_DELETION -> service.recordUuidDeletion(StorageScopeType.PERSONAL, USER_ID, bytes,
                    StorageFeatureType.SCHEDULE_MEDIA, "ref", UUID.randomUUID(), USER_ID);
        }
    }

    @Nested
    @DisplayName("CMP-261217-0206 S-1 ロックの入口（exists → findForUpdate → refresh(PESSIMISTIC_WRITE)）")
    class LockEntry {

        @ParameterizedTest(name = "AC-27 {0}")
        @EnumSource(MutatingApi.class)
        @DisplayName("AC-27 使用量を変える 4 つの API は findByScopeTypeAndScopeId を呼ばず、exists → findForUpdate → refresh の順でロックし、refresh 後の値に増減する")
        void AC27_使用量を変える4つのAPIはexists_findForUpdate_refreshの順でロックする(MutatingApi api) {
            StorageSubscriptionEntity sub = subscription(300L, 3);
            givenLockable(sub);
            givenRefreshAdds(sub, 100L, 1); // 待機中に他の取引が +100 をコミットした
            givenSaveReturnsArgument();

            invoke(api, 50L);

            InOrder order = inOrder(subscriptionRepository, entityManager);
            order.verify(subscriptionRepository).existsByScopeTypeAndScopeId("PERSONAL", USER_ID);
            order.verify(subscriptionRepository).findForUpdate("PERSONAL", USER_ID);
            order.verify(entityManager).refresh(sub, LockModeType.PESSIMISTIC_WRITE);
            order.verify(subscriptionRepository).save(sub);
            verify(subscriptionRepository, never()).findByScopeTypeAndScopeId(any(), any());
            boolean upload = api == MutatingApi.RECORD_UPLOAD || api == MutatingApi.RECORD_UUID_UPLOAD;
            long expected = upload ? 450L : 350L;
            assertThat(sub.getUsedBytes()).as("refresh 後の 400 から増減する").isEqualTo(expected);
            assertThat(sub.getFileCount()).isEqualTo(upload ? 5 : 3);
            assertThat(capturedLog().getAfterBytes()).isEqualTo(expected);
        }

        @Test
        @DisplayName("S-1 契約が無ければ自動作成（REQUIRES_NEW）へ委ねてから findForUpdate でロックし、自動作成の戻り値は使わない")
        void 契約が無ければ自動作成してからロックする() {
            StorageSubscriptionEntity locked = subscription(0L, 0);
            given(subscriptionRepository.existsByScopeTypeAndScopeId("PERSONAL", USER_ID)).willReturn(false);
            given(subscriptionRepository.findForUpdate("PERSONAL", USER_ID)).willReturn(Optional.of(locked));
            givenSaveReturnsArgument();

            service.recordUpload(StorageScopeType.PERSONAL, USER_ID, 10L, StorageFeatureType.CMS, "ref", 1L, USER_ID);

            InOrder order = inOrder(subscriptionRepository, subscriptionProvisioningService, entityManager);
            order.verify(subscriptionRepository).existsByScopeTypeAndScopeId("PERSONAL", USER_ID);
            order.verify(subscriptionProvisioningService).getOrCreateDefault(StorageScopeType.PERSONAL, USER_ID);
            order.verify(subscriptionRepository).findForUpdate("PERSONAL", USER_ID);
            order.verify(entityManager).refresh(locked, LockModeType.PESSIMISTIC_WRITE);
            verify(subscriptionRepository, never()).findByScopeTypeAndScopeId(any(), any());
            assertThat(locked.getUsedBytes()).isEqualTo(10L);
        }

        @Test
        @DisplayName("AC-12 findForUpdate が空なら SUBSCRIPTION_NOT_FOUND。ロックの無い Entity で進まず、保存もログも無い")
        void AC12_findForUpdateが空ならSUBSCRIPTION_NOT_FOUNDで進まない() {
            given(subscriptionRepository.existsByScopeTypeAndScopeId("PERSONAL", USER_ID)).willReturn(true);
            given(subscriptionRepository.findForUpdate("PERSONAL", USER_ID)).willReturn(Optional.empty());

            assertThatThrownBy(() -> service.recordUpload(StorageScopeType.PERSONAL, USER_ID, 10L,
                    StorageFeatureType.CMS, "ref", 1L, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .hasFieldOrPropertyWithValue("errorCode", StorageQuotaErrorCode.SUBSCRIPTION_NOT_FOUND);
            verify(subscriptionRepository, never()).save(any());
            verify(usageLogRepository, never()).save(any());
        }

        @Test
        @DisplayName("AC-38c ★ 上限判定の無い recordUpload でも、正の加算が long をあふれたら ArithmeticException で止まり、0 への丸めに化けない")
        void AC38c_recordUploadの正の加算があふれたら例外で止まる() {
            StorageSubscriptionEntity sub = subscription(100L, 1);
            givenLockable(sub);

            assertThatThrownBy(() -> service.recordUpload(StorageScopeType.PERSONAL, USER_ID, Long.MAX_VALUE,
                    StorageFeatureType.CMS, "ref", 1L, USER_ID))
                    .isInstanceOf(ArithmeticException.class);
            assertThat(sub.getUsedBytes()).as("使用量は変わらない（0 にならない）").isEqualTo(100L);
            verify(usageLogRepository, never()).save(any());
        }
    }

    @Nested
    @DisplayName("CMP-261217-0206 S-4 単発・UUID 版の within-quota（ロック後の値で判定して加算）")
    class WithinQuota {

        @Test
        @DisplayName("AC-9a 超過課金あり・max_bytes=200 で、ロック後の used=150 に +50 は許可（ちょうど max）")
        void AC9a_超過課金ありでちょうどmaxなら許可() {
            StorageSubscriptionEntity sub = subscription(0L, 0);
            givenLockable(sub);
            givenRefreshAdds(sub, 150L, 3);
            given(planRepository.findById(PLAN_ID)).willReturn(Optional.of(overagePlan(100L, 200L)));
            givenSaveReturnsArgument();

            recordUploadWithinQuota(50L);

            assertThat(sub.getUsedBytes()).isEqualTo(200L);
            assertThat(sub.getFileCount()).isEqualTo(4);
            StorageUsageLogEntity log = capturedLog();
            assertThat(log.getDeltaBytes()).isEqualTo(50L);
            assertThat(log.getAfterBytes()).isEqualTo(200L);
            assertThat(log.getReferenceId()).isEqualTo(77L);
            assertThat(log.getReferenceUuid()).isNull();
            assertThat(log.getAction()).isEqualTo("UPLOAD");
        }

        @Test
        @DisplayName("AC-9b 同じ条件で +51 は拒否（StorageQuotaExceededException）。使用量・件数・ログは変わらない")
        void AC9b_超過課金ありでもmaxを1バイト超えれば拒否() {
            StorageSubscriptionEntity sub = subscription(0L, 0);
            givenLockable(sub);
            givenRefreshAdds(sub, 150L, 3);
            given(planRepository.findById(PLAN_ID)).willReturn(Optional.of(overagePlan(100L, 200L)));

            assertThatThrownBy(() -> recordUploadWithinQuota(51L)).isInstanceOf(StorageQuotaExceededException.class);
            assertThat(sub.getUsedBytes()).isEqualTo(150L);
            assertThat(sub.getFileCount()).isEqualTo(3);
            verify(subscriptionRepository, never()).save(any());
            verify(usageLogRepository, never()).save(any());
        }

        @Test
        @DisplayName("AC-9c 超過課金ありで max_bytes=NULL なら、基本容量を超える +1,000 も許可")
        void AC9c_超過課金ありでmax未設定なら基本容量を超えても許可() {
            StorageSubscriptionEntity sub = subscription(0L, 0);
            givenLockable(sub);
            givenRefreshAdds(sub, 150L, 3);
            given(planRepository.findById(PLAN_ID)).willReturn(Optional.of(overagePlan(100L, null)));
            givenSaveReturnsArgument();

            recordUploadWithinQuota(1_000L);

            assertThat(sub.getUsedBytes()).isEqualTo(1_150L);
        }

        @Test
        @DisplayName("AC-13a 使用量が上限内なら 0 バイトの within-quota は許可され、件数が +1")
        void AC13a_上限内なら0バイトも許可して件数を数える() {
            StorageSubscriptionEntity sub = subscription(0L, 0);
            givenLockable(sub);
            givenRefreshAdds(sub, 50L, 1);
            given(planRepository.findById(PLAN_ID)).willReturn(Optional.of(hardBlockPlan(100L)));
            givenSaveReturnsArgument();

            recordUploadWithinQuota(0L);

            assertThat(sub.getUsedBytes()).isEqualTo(50L);
            assertThat(sub.getFileCount()).isEqualTo(2);
            assertThat(capturedLog().getDeltaBytes()).isZero();
        }

        @Test
        @DisplayName("AC-13b すでに上限を超えている（ハードブロック）とき、0 バイトの within-quota も既存の判定式どおり拒否")
        void AC13b_既に上限超過なら0バイトも拒否() {
            StorageSubscriptionEntity sub = subscription(0L, 0);
            givenLockable(sub);
            givenRefreshAdds(sub, 101L, 1);
            given(planRepository.findById(PLAN_ID)).willReturn(Optional.of(hardBlockPlan(100L)));

            assertThatThrownBy(() -> recordUploadWithinQuota(0L)).isInstanceOf(StorageQuotaExceededException.class);
            verify(usageLogRepository, never()).save(any());
        }

        @Test
        @DisplayName("AC-13c 負のサイズは IllegalArgumentException で、ロックを取らない（契約にもプランにも触れない）")
        void AC13c_負のサイズはロックを取らずに拒否() {
            assertThatThrownBy(() -> recordUploadWithinQuota(-1L)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> service.recordUuidUploadWithinQuota(StorageScopeType.PERSONAL, USER_ID, -1L,
                    StorageFeatureType.SCHEDULE_MEDIA, "schedule_media_uploads", UUID.randomUUID(), USER_ID))
                    .isInstanceOf(IllegalArgumentException.class);
            verifyNoInteractions(subscriptionRepository, entityManager, subscriptionProvisioningService,
                    planRepository, usageLogRepository);
        }

        @Test
        @DisplayName("AC-38a used + requested が long の上限を超える within-quota は容量超過で拒否し、使用量・件数・ログは変わらない")
        void AC38a_使用量との加算があふれたら容量超過で拒否する() {
            StorageSubscriptionEntity sub = subscription(0L, 0);
            givenLockable(sub);
            givenRefreshAdds(sub, 100L, 1);
            given(planRepository.findById(PLAN_ID)).willReturn(Optional.of(hardBlockPlan(1024L * 1024 * 1024)));

            assertThatThrownBy(() -> recordUploadWithinQuota(Long.MAX_VALUE))
                    .isInstanceOf(StorageQuotaExceededException.class);
            assertThat(sub.getUsedBytes()).isEqualTo(100L);
            assertThat(sub.getFileCount()).isEqualTo(1);
            verify(subscriptionRepository, never()).save(any());
            verify(usageLogRepository, never()).save(any());
        }

        @Test
        @DisplayName("S-4 UUID 版は ロック後の値で判定して加算し、ログに reference_uuid を残す（reference_id は NULL）")
        void UUID版はreference_uuidを記録する() {
            StorageSubscriptionEntity sub = subscription(0L, 0);
            givenLockable(sub);
            givenRefreshAdds(sub, 100L, 1);
            given(planRepository.findById(PLAN_ID)).willReturn(Optional.of(hardBlockPlan(150L)));
            givenSaveReturnsArgument();
            UUID ref = UUID.randomUUID();

            service.recordUuidUploadWithinQuota(StorageScopeType.PERSONAL, USER_ID, 50L,
                    StorageFeatureType.SCHEDULE_MEDIA, "schedule_media_uploads", ref, USER_ID);

            assertThat(sub.getUsedBytes()).isEqualTo(150L);
            StorageUsageLogEntity log = capturedLog();
            assertThat(log.getReferenceUuid()).isEqualTo(ref);
            assertThat(log.getReferenceId()).isNull();
            assertThat(log.getAfterBytes()).isEqualTo(150L);
            verify(entityManager).refresh(sub, LockModeType.PESSIMISTIC_WRITE);
        }

        @Test
        @DisplayName("S-4 UUID 版も refresh 後の値で上限を判定する（ロック前の 0 では通るが、refresh 後の 100 + 51 > 150 で拒否）")
        void UUID版もrefresh後の値で拒否する() {
            StorageSubscriptionEntity sub = subscription(0L, 0);
            givenLockable(sub);
            givenRefreshAdds(sub, 100L, 1);
            given(planRepository.findById(PLAN_ID)).willReturn(Optional.of(hardBlockPlan(150L)));

            assertThatThrownBy(() -> service.recordUuidUploadWithinQuota(StorageScopeType.PERSONAL, USER_ID, 51L,
                    StorageFeatureType.SCHEDULE_MEDIA, "schedule_media_uploads", UUID.randomUUID(), USER_ID))
                    .isInstanceOf(StorageQuotaExceededException.class);
            verify(usageLogRepository, never()).save(any());
        }
    }

    @Nested
    @DisplayName("CMP-261217-0206 一括 within-quota（recordUploadsWithinQuota）の空・負・桁あふれ・refresh")
    class BulkWithinQuota {

        private void bulk(List<StorageQuotaService.UploadUsage> uploads) {
            service.recordUploadsWithinQuota(StorageScopeType.PERSONAL, USER_ID, uploads, StorageFeatureType.CMS,
                    "blog_media_uploads", USER_ID);
        }

        @Test
        @DisplayName("AC-14a null のリストは何もせず、ロックもログも無い")
        void AC14a_nullは何もしない() {
            bulk(null);
            verifyNoInteractions(subscriptionRepository, entityManager, subscriptionProvisioningService,
                    planRepository, usageLogRepository);
        }

        @Test
        @DisplayName("AC-14b 空のリストも同じく何もしない")
        void AC14b_空は何もしない() {
            bulk(List.of());
            verifyNoInteractions(subscriptionRepository, entityManager, subscriptionProvisioningService,
                    planRepository, usageLogRepository);
        }

        @Test
        @DisplayName("AC-14c 途中に負の値があれば全件を処理せずに IllegalArgumentException。ロックを取らない")
        void AC14c_途中の負の値はロック前に拒否() {
            assertThatThrownBy(() -> bulk(List.of(new StorageQuotaService.UploadUsage(1L, 10L),
                    new StorageQuotaService.UploadUsage(2L, -1L),
                    new StorageQuotaService.UploadUsage(3L, 20L))))
                    .isInstanceOf(IllegalArgumentException.class);
            verifyNoInteractions(subscriptionRepository, entityManager, subscriptionProvisioningService,
                    planRepository, usageLogRepository);
        }

        @Test
        @DisplayName("AC-38b 各サイズは正しくても合計があふれるならロックを取る前に拒否し、ロックもログも無い")
        void AC38b_合計があふれたらロック前に拒否() {
            assertThatThrownBy(() -> bulk(List.of(new StorageQuotaService.UploadUsage(1L, Long.MAX_VALUE),
                    new StorageQuotaService.UploadUsage(2L, 1L))))
                    .isInstanceOf(ArithmeticException.class);
            verifyNoInteractions(subscriptionRepository, entityManager, subscriptionProvisioningService,
                    planRepository, usageLogRepository);
        }

        @Test
        @DisplayName("S-1 一括も refresh 後の値で合計を判定する（ロック前の 0 では通るが、refresh 後の 100 + 50 > 120 で拒否・ログ 0 行）")
        void 一括もrefresh後の値で拒否する() {
            StorageSubscriptionEntity sub = subscription(0L, 0);
            givenLockable(sub);
            givenRefreshAdds(sub, 100L, 1);
            given(planRepository.findById(PLAN_ID)).willReturn(Optional.of(hardBlockPlan(120L)));

            assertThatThrownBy(() -> bulk(List.of(new StorageQuotaService.UploadUsage(1L, 20L),
                    new StorageQuotaService.UploadUsage(2L, 30L))))
                    .isInstanceOf(StorageQuotaExceededException.class);
            verify(entityManager).refresh(sub, LockModeType.PESSIMISTIC_WRITE);
            verify(usageLogRepository, never()).saveAll(any());
        }
    }
}
