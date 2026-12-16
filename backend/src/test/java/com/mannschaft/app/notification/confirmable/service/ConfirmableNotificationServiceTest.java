package com.mannschaft.app.notification.confirmable.service;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.mail.outbox.EmailOutboxService;
import com.mannschaft.app.membership.ScopeType;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationDeliveryStatus;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationEntity;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationPriority;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationSettingsEntity;
import com.mannschaft.app.notification.confirmable.entity.UnconfirmedVisibility;
import com.mannschaft.app.notification.confirmable.event.ConfirmableNotificationCreatedEvent;
import com.mannschaft.app.notification.confirmable.repository.ConfirmableNotificationRecipientRepository;
import com.mannschaft.app.notification.confirmable.repository.ConfirmableNotificationRepository;
import com.mannschaft.app.notification.confirmable.repository.ConfirmableNotificationDraftRepository;
import com.mannschaft.app.notification.confirmable.repository.ConfirmableNotificationTargetRepository;
import com.mannschaft.app.notification.confirmable.dto.ConfirmableNotificationCreateRequest;
import com.mannschaft.app.notification.confirmable.dto.ConfirmableRecipientPreviewResponse;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationDraftEntity;
import com.mannschaft.app.notification.fanout.NotificationFanoutJobService;
import com.mannschaft.app.common.BusinessException;
import org.springframework.test.util.ReflectionTestUtils;
import com.mannschaft.app.notification.credit.service.NotificationCreditService;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.entity.NotificationEntity;
import com.mannschaft.app.notification.service.NotificationDispatchService;
import com.mannschaft.app.notification.service.NotificationHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.context.MessageSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link ConfirmableNotificationService} の単体テスト。
 *
 * <p>リファクタリング第9弾でファサード分割した結果、本テストは
 * ファサードが直接実装している {@code send} 系のみを対象にする。
 * 確認系（confirm/cancel/resendReminder）は
 * {@link ConfirmableNotificationConfirmServiceTest}、
 * 参照系（getDetail/getRecipients/listByScope 等）は
 * {@link ConfirmableNotificationQueryServiceTest} で検証する。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("ConfirmableNotificationService 単体テスト")
class ConfirmableNotificationServiceTest {

    @Mock
    private ConfirmableNotificationRepository notificationRepository;

    @Mock
    private ConfirmableNotificationRecipientRepository recipientRepository;

    @Mock
    private ConfirmableNotificationSettingsService settingsService;

    @Mock
    private UserRepository userRepository;

    @Mock
    private NotificationHelper notificationHelper;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    @Mock
    private NotificationCreditService notificationCreditService;

    @Mock
    private ConfirmableNotificationConfirmService confirmService;

    @Mock
    private ConfirmableNotificationQueryService queryService;

    /** CMP-261002-1559: 受信者行・アプリ内通知の多値 INSERT（実 SQL は ConfirmableNotificationSyncSendBulkIT で検証）。 */
    @Mock
    private ConfirmableRecipientBulkWriter bulkWriter;

    /** CMP-261002-1559: コミット後の WebSocket / Push 一括配信。 */
    @Mock
    private NotificationDispatchService dispatchService;

    // CMP-261126-1558（AC5）: sendAsync 経路の協調者と下書きリポジトリ
    @Mock
    private ConfirmableNotificationTargetRepository targetRepository;

    @Mock
    private ConfirmableTargetAuthorizationValidator targetAuthorizationValidator;

    @Mock
    private ConfirmableTargetSelectionValidator targetSelectionValidator;

    @Mock
    private ConfirmableRecipientGroupService recipientGroupService;

    @Mock
    private ConfirmableRecipientPreviewService recipientPreviewService;

    @Mock
    private NotificationFanoutJobService fanoutJobService;

    @Mock
    private ConfirmableNotificationDraftRepository draftRepository;

    @InjectMocks
    private ConfirmableNotificationService notificationService;

    // ========================================
    // テスト用定数・ヘルパー
    // ========================================

    private static final Long SCOPE_ID = 10L;
    private static final Long USER_ID_1 = 1L;
    private static final Long USER_ID_2 = 2L;
    private static final Long USER_ID_3 = 3L;

    private ConfirmableNotificationEntity createActiveNotification() {
        return ConfirmableNotificationEntity.builder()
                .scopeType(ScopeType.TEAM)
                .scopeId(SCOPE_ID)
                .title("テスト確認通知")
                .priority(ConfirmableNotificationPriority.NORMAL)
                .totalRecipientCount(3)
                .build();
    }

    private ConfirmableNotificationSettingsEntity createSettings(
            Integer firstReminderMinutes, Integer secondReminderMinutes) {
        return ConfirmableNotificationSettingsEntity.builder()
                .scopeType(ScopeType.TEAM)
                .scopeId(SCOPE_ID)
                .defaultFirstReminderMinutes(firstReminderMinutes)
                .defaultSecondReminderMinutes(secondReminderMinutes)
                .build();
    }

    /** 受信者行の多値 INSERT に渡った利用者を、呼び出し順に連結して返す。 */
    private List<Long> insertedRecipientUserIds() {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Long>> captor = ArgumentCaptor.forClass(List.class);
        verify(bulkWriter, atLeastOnce()).insertRecipients(any(), captor.capture(), anyInt(), anyInt());
        List<Long> all = new ArrayList<>();
        captor.getAllValues().forEach(all::addAll);
        return all;
    }

    private void stubSuccessfulAsyncSend(long estimatedRecipients, Integer firstDefault, Integer secondDefault) {
        given(targetSelectionValidator.resolve(any(), any(), any()))
                .willReturn(new ConfirmableTargetSelectionValidator.Resolution(null, null));
        given(recipientPreviewService.preview(any(), any(), any(), any()))
                .willReturn(ConfirmableRecipientPreviewResponse.builder()
                        .estimatedRecipientCount(estimatedRecipients).build());
        given(settingsService.getOrCreate(ScopeType.TEAM, SCOPE_ID)).willReturn(createSettings(firstDefault, secondDefault));
        given(userRepository.findById(USER_ID_1)).willReturn(Optional.empty());
        given(notificationRepository.save(any(ConfirmableNotificationEntity.class))).willAnswer(invocation -> {
            ConfirmableNotificationEntity notification = invocation.getArgument(0);
            ReflectionTestUtils.setField(notification, "id", 123L);
            return notification;
        });
        given(targetRepository.saveAll(any())).willAnswer(invocation -> invocation.getArgument(0));
    }

    // ========================================
    // send
    // ========================================

    @Nested
    @DisplayName("send")
    class Send {

        @Test
        @DisplayName("PLATFORM確認通知は組織通知クレジットを消費しない")
        void send_platform_doesNotConsumeOrganizationCredit() {
            List<Long> recipientIds = List.of(USER_ID_1);
            ConfirmableNotificationSettingsEntity settings = ConfirmableNotificationSettingsEntity.builder()
                    .scopeType(ScopeType.PLATFORM)
                    .scopeId(USER_ID_1)
                    .build();
            given(settingsService.getOrCreate(ScopeType.PLATFORM, USER_ID_1)).willReturn(settings);
            given(userRepository.findById(USER_ID_1)).willReturn(Optional.empty());
            given(userRepository.getReferenceById(USER_ID_1)).willReturn(mock(UserEntity.class));
            given(notificationRepository.save(any(ConfirmableNotificationEntity.class)))
                    .willReturn(createActiveNotification());

            notificationService.send(
                    ScopeType.PLATFORM, USER_ID_1, "個人札の最終認証", null,
                    ConfirmableNotificationPriority.HIGH, null,
                    null, null, null, null, null, USER_ID_1, recipientIds);

            verify(notificationCreditService, never()).consume(any(), anyInt(), any());
        }

        @Test
        @DisplayName("send_正常系_受信者3名でsendを呼ぶとnotificationと3件のrecipientが作成される")
        void send_正常系_受信者3名でsendを呼ぶとnotificationと3件のrecipientが作成される() {
            // given
            List<Long> recipientIds = List.of(USER_ID_1, USER_ID_2, USER_ID_3);
            ConfirmableNotificationSettingsEntity settings = createSettings(null, null);
            ConfirmableNotificationEntity savedNotification = createActiveNotification();

            given(settingsService.getOrCreate(ScopeType.TEAM, SCOPE_ID)).willReturn(settings);
            given(userRepository.findById(USER_ID_1)).willReturn(Optional.empty());
            given(userRepository.getReferenceById(USER_ID_1)).willReturn(mock(UserEntity.class));
            given(userRepository.getReferenceById(USER_ID_2)).willReturn(mock(UserEntity.class));
            given(userRepository.getReferenceById(USER_ID_3)).willReturn(mock(UserEntity.class));
            given(notificationRepository.save(any(ConfirmableNotificationEntity.class)))
                    .willReturn(savedNotification);

            // when
            ConfirmableNotificationEntity result = notificationService.send(
                    ScopeType.TEAM, SCOPE_ID, "テスト通知", null,
                    ConfirmableNotificationPriority.NORMAL, null,
                    null, null, null, null, null, USER_ID_1, recipientIds);

            // then
            assertThat(result).isNotNull();
            verify(notificationRepository).save(any(ConfirmableNotificationEntity.class));

            assertThat(insertedRecipientUserIds()).containsExactly(USER_ID_1, USER_ID_2, USER_ID_3);
            verify(bulkWriter).insertAppNotifications(any(), eq(recipientIds), eq("CONFIRMABLE_NOTIFICATION"));

            verify(eventPublisher).publishEvent(any(ConfirmableNotificationCreatedEvent.class));
        }

        @Test
        @DisplayName("send_リマインド分数フォールバック_個別設定なしスコープ設定あり_スコープ設定が使われる")
        void send_リマインド分数フォールバック_個別設定なしスコープ設定あり_スコープ設定が使われる() {
            // given
            List<Long> recipientIds = List.of(USER_ID_1);
            // スコープ設定に 60/30 分を設定
            ConfirmableNotificationSettingsEntity settings = createSettings(60, 30);
            ConfirmableNotificationEntity savedNotification = createActiveNotification();

            given(settingsService.getOrCreate(ScopeType.TEAM, SCOPE_ID)).willReturn(settings);
            given(userRepository.findById(USER_ID_1)).willReturn(Optional.empty());
            given(userRepository.getReferenceById(USER_ID_1)).willReturn(mock(UserEntity.class));
            given(notificationRepository.save(any(ConfirmableNotificationEntity.class)))
                    .willReturn(savedNotification);

            // when
            notificationService.send(
                    ScopeType.TEAM, SCOPE_ID, "テスト通知", null,
                    ConfirmableNotificationPriority.NORMAL, null,
                    null, null, null, null, null, USER_ID_1, recipientIds);

            // then: 受信者行の多値 INSERT に、スコープ設定の 60/30 分が解決済みの値として渡る
            verify(bulkWriter).insertRecipients(any(), eq(recipientIds), eq(60), eq(30));
        }
    }

    // ========================================
    // F04.9 Phase D: send() の unconfirmedVisibility フォールバック
    // ========================================

    @Nested
    @DisplayName("send unconfirmedVisibility フォールバック")
    class SendUnconfirmedVisibilityFallback {

        @Test
        @DisplayName("send_unconfirmedVisibility省略_スコープ設定がCREATOR_AND_ADMIN_スコープ設定値が採用される")
        void send_unconfirmedVisibility省略時にスコープ設定値が採用される() {
            // given: スコープ設定の default を ALL_MEMBERS に設定
            List<Long> recipientIds = List.of(USER_ID_1);
            ConfirmableNotificationSettingsEntity settings = ConfirmableNotificationSettingsEntity.builder()
                    .scopeType(ScopeType.TEAM)
                    .scopeId(SCOPE_ID)
                    .defaultUnconfirmedVisibility(UnconfirmedVisibility.ALL_MEMBERS)
                    .build();

            given(settingsService.getOrCreate(ScopeType.TEAM, SCOPE_ID)).willReturn(settings);
            given(userRepository.findById(USER_ID_1)).willReturn(Optional.empty());
            given(userRepository.getReferenceById(USER_ID_1)).willReturn(mock(UserEntity.class));
            given(notificationRepository.save(any(ConfirmableNotificationEntity.class)))
                    .willAnswer(invocation -> invocation.getArgument(0));

            // when: リクエストの unconfirmedVisibility は null（省略）
            ConfirmableNotificationEntity result = notificationService.send(
                    ScopeType.TEAM, SCOPE_ID, "テスト通知", null,
                    ConfirmableNotificationPriority.NORMAL, null,
                    null, null, null, null, null, USER_ID_1, recipientIds);

            // then: スコープ設定の ALL_MEMBERS が採用される
            ArgumentCaptor<ConfirmableNotificationEntity> captor =
                    ArgumentCaptor.forClass(ConfirmableNotificationEntity.class);
            verify(notificationRepository).save(captor.capture());
            assertThat(captor.getValue().getUnconfirmedVisibility())
                    .isEqualTo(UnconfirmedVisibility.ALL_MEMBERS);
        }

        @Test
        @DisplayName("send_unconfirmedVisibility指定あり_リクエスト値が優先される")
        void send_unconfirmedVisibility指定あり_リクエスト値が優先される() {
            // given: スコープ設定が CREATOR_AND_ADMIN だが、リクエストで HIDDEN を明示
            List<Long> recipientIds = List.of(USER_ID_1);
            ConfirmableNotificationSettingsEntity settings = ConfirmableNotificationSettingsEntity.builder()
                    .scopeType(ScopeType.TEAM)
                    .scopeId(SCOPE_ID)
                    .defaultUnconfirmedVisibility(UnconfirmedVisibility.CREATOR_AND_ADMIN)
                    .build();

            given(settingsService.getOrCreate(ScopeType.TEAM, SCOPE_ID)).willReturn(settings);
            given(userRepository.findById(USER_ID_1)).willReturn(Optional.empty());
            given(userRepository.getReferenceById(USER_ID_1)).willReturn(mock(UserEntity.class));
            given(notificationRepository.save(any(ConfirmableNotificationEntity.class)))
                    .willAnswer(invocation -> invocation.getArgument(0));

            // when: リクエストで HIDDEN を明示
            notificationService.send(
                    ScopeType.TEAM, SCOPE_ID, "テスト通知", null,
                    ConfirmableNotificationPriority.NORMAL, null,
                    null, null, null, null, UnconfirmedVisibility.HIDDEN, USER_ID_1, recipientIds);

            // then: リクエスト値の HIDDEN が採用される
            ArgumentCaptor<ConfirmableNotificationEntity> captor =
                    ArgumentCaptor.forClass(ConfirmableNotificationEntity.class);
            verify(notificationRepository).save(captor.capture());
            assertThat(captor.getValue().getUnconfirmedVisibility())
                    .isEqualTo(UnconfirmedVisibility.HIDDEN);
        }
    }

    // ========================================
    // CMP-260920-1040 AC-28: 内部の同期経路でも受信者 ID を一意化してから保存・課金する
    //
    // 軍議第8版確定稿 §2 の実測事実（origin/main 27bc64c37e）:
    // 「recipientUserIds は一意化されていない。受信者表には UNIQUE 制約があるため、
    //   同じ ID を2度渡すと一意制約違反になる」。§4 AC-28 はこれを根治させる。
    //
    // このテストは骨格段階では red（現状の send() は一意化しないため、
    // saveAll に渡る受信者リストが重複したまま=3件になり、hasSize(2) の期待に落ちる）。
    // ========================================
    @Nested
    @DisplayName("send 受信者IDの一意化（AC-28）")
    class SendRecipientDeduplication {

        @Test
        @DisplayName("AC-28: 同じユーザーIDを複数回含むrecipientUserIdsを渡しても受信者行は1人1行になる")
        void send_重複したrecipientUserIds_一意化されて保存される() {
            // given: USER_ID_1 を2回、USER_ID_2 を1回含む（実務上は委員会伝達等の内部呼び出しで
            // 複数の役職を兼務するユーザーが重複計上されるケースを想定）
            List<Long> recipientIdsWithDuplicate = List.of(USER_ID_1, USER_ID_1, USER_ID_2);
            ConfirmableNotificationSettingsEntity settings = createSettings(null, null);
            ConfirmableNotificationEntity savedNotification = createActiveNotification();

            given(settingsService.getOrCreate(ScopeType.TEAM, SCOPE_ID)).willReturn(settings);
            given(userRepository.findById(USER_ID_1)).willReturn(Optional.empty());
            given(userRepository.getReferenceById(USER_ID_1)).willReturn(mock(UserEntity.class));
            given(userRepository.getReferenceById(USER_ID_2)).willReturn(mock(UserEntity.class));
            given(notificationRepository.save(any(ConfirmableNotificationEntity.class)))
                    .willReturn(savedNotification);

            // when
            notificationService.send(
                    ScopeType.TEAM, SCOPE_ID, "委員会伝達テスト", null,
                    ConfirmableNotificationPriority.NORMAL, null,
                    null, null, null, null, null, USER_ID_1, recipientIdsWithDuplicate);

            // then: 一意化後の2件（USER_ID_1, USER_ID_2）だけが受信者行・アプリ内通知の多値 INSERT に渡る
            assertThat(insertedRecipientUserIds()).containsExactly(USER_ID_1, USER_ID_2);
            verify(bulkWriter).insertAppNotifications(any(), eq(List.of(USER_ID_1, USER_ID_2)),
                    eq("CONFIRMABLE_NOTIFICATION"));
        }

        /**
         * CMP-260930-1932 AC-9: 同期 send は自動・システム通知専用の経路であり、組織スコープでも
         * 通知クレジットを消費しない（F09.13 カウント対象外）。一意化（AC-28）の検証は維持する。
         * 手動送信の課金は sendAsync→ConfirmableFanoutChunkSink 経路で別途担保（AC-3）。
         */
        @Test
        @DisplayName("AC-9(CMP-260930-1932)/AC-28: 組織スコープの同期 send は一意化して保存し、課金しない")
        void send_重複したrecipientUserIds_一意化して保存し課金されない() {
            // given: 組織スコープで USER_ID_1 を2回、USER_ID_2 を1回渡す → 一意化後は2件のはず
            List<Long> recipientIdsWithDuplicate = List.of(USER_ID_1, USER_ID_1, USER_ID_2);
            ConfirmableNotificationSettingsEntity settings = ConfirmableNotificationSettingsEntity.builder()
                    .scopeType(ScopeType.ORGANIZATION)
                    .scopeId(SCOPE_ID)
                    .build();
            ConfirmableNotificationEntity savedNotification = ConfirmableNotificationEntity.builder()
                    .scopeType(ScopeType.ORGANIZATION)
                    .scopeId(SCOPE_ID)
                    .title("テスト")
                    .priority(ConfirmableNotificationPriority.NORMAL)
                    .totalRecipientCount(2)
                    .build();

            given(settingsService.getOrCreate(ScopeType.ORGANIZATION, SCOPE_ID)).willReturn(settings);
            given(userRepository.findById(USER_ID_1)).willReturn(Optional.empty());
            given(userRepository.getReferenceById(USER_ID_1)).willReturn(mock(UserEntity.class));
            given(userRepository.getReferenceById(USER_ID_2)).willReturn(mock(UserEntity.class));
            given(notificationRepository.save(any(ConfirmableNotificationEntity.class)))
                    .willReturn(savedNotification);

            // when
            notificationService.send(
                    ScopeType.ORGANIZATION, SCOPE_ID, "組織テスト", null,
                    ConfirmableNotificationPriority.NORMAL, null,
                    null, null, null, null, null, USER_ID_1, recipientIdsWithDuplicate);

            // then: 一意化（AC-28）は維持 — 受信者行は2件
            assertThat(insertedRecipientUserIds()).containsExactly(USER_ID_1, USER_ID_2);

            // then: AC-9 — 同期 send は組織スコープでも課金しない。現状は consume(10, 2, CONFIRMABLE) が呼ばれるため red
            verify(notificationCreditService, never()).consume(any(), anyInt(), any());
        }
    }

    // ========================================
    // CMP-261002-1559: アプリ内通知の WebSocket / Push 配信はコミット後に一括で行う
    // ========================================
    @Nested
    @DisplayName("send リアルタイム配信（CMP-261002-1559）")
    class SendRealtimeDispatch {

        private List<NotificationEntity> stubSend() {
            ConfirmableNotificationEntity saved = createActiveNotification();
            given(settingsService.getOrCreate(ScopeType.TEAM, SCOPE_ID)).willReturn(createSettings(null, null));
            given(notificationRepository.save(any(ConfirmableNotificationEntity.class))).willReturn(saved);
            List<NotificationEntity> created = List.of(
                    NotificationEntity.builder().id(901L).userId(USER_ID_1).notificationType("CONFIRMABLE_NOTIFICATION")
                            .title("t").sourceType("CONFIRMABLE_NOTIFICATION").scopeType(NotificationScopeType.TEAM)
                            .createdAt(java.time.LocalDateTime.now()).build());
            given(bulkWriter.insertAppNotifications(any(), any(), any())).willReturn(created);
            return created;
        }

        private void sendOne() {
            notificationService.send(ScopeType.TEAM, SCOPE_ID, "配信", null,
                    ConfirmableNotificationPriority.NORMAL, null,
                    null, null, null, null, null, USER_ID_1, List.of(USER_ID_1));
        }

        @Test
        @DisplayName("コミット前は配信せず、コミット後に採番 id 付きの通知を dispatchBatch へ一括で渡す（1件ずつの dispatch は使わない）")
        void コミット後に一括配信する() {
            List<NotificationEntity> created = stubSend();
            TransactionSynchronizationManager.initSynchronization();
            try {
                sendOne();
                verify(dispatchService, never()).dispatchBatch(any());

                for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
                    sync.afterCommit();
                }
            } finally {
                TransactionSynchronizationManager.clearSynchronization();
            }

            verify(dispatchService).dispatchBatch(created);
            verify(dispatchService, never()).dispatch(any());
        }

        @Test
        @DisplayName("ロールバックされたときは配信しない（DB に無い通知だけが外部へ届かない）")
        void ロールバック時は配信しない() {
            stubSend();
            TransactionSynchronizationManager.initSynchronization();
            try {
                sendOne();
                // afterCommit を呼ばずに終了（ロールバック相当）
            } finally {
                TransactionSynchronizationManager.clearSynchronization();
            }

            verify(dispatchService, never()).dispatchBatch(any());
        }
    }

    // ========================================
    // CMP-261126-1558 AC5: draftId 付き sendAsync の下書き削除
    // ========================================

    @Nested
    @DisplayName("AC5: sendAsync 成功時の下書き削除（CMP-261126-1558）")
    class SendAsyncDeletesDraft {

        private final UUID draftId = UUID.fromString("0190c0de-0000-7000-8000-0000000000d1");

        private ConfirmableNotificationCreateRequest request(UUID draft) {
            ConfirmableNotificationCreateRequest request = new ConfirmableNotificationCreateRequest();
            ReflectionTestUtils.setField(request, "title", "下書きからの送信");
            ReflectionTestUtils.setField(request, "draftId", draft);
            return request;
        }

        @Test
        @DisplayName("draftId 付きで sendAsync が成功すると、本人・同スコープの条件でその下書きを削除する")
        void success_deletesOwnDraft() {
            stubSuccessfulAsyncSend(3, null, null);

            notificationService.sendAsync(ScopeType.TEAM, SCOPE_ID, request(draftId), USER_ID_1);

            verify(draftRepository).deleteByIdAndScopeTypeAndScopeIdAndUserId(
                    draftId, ScopeType.TEAM, SCOPE_ID, USER_ID_1);
        }

        @Test
        @DisplayName("draftId を省略した sendAsync は下書きに触れない（従来どおり）")
        void noDraftId_doesNotTouchDrafts() {
            stubSuccessfulAsyncSend(3, null, null);

            notificationService.sendAsync(ScopeType.TEAM, SCOPE_ID, request(null), USER_ID_1);

            verifyNoInteractions(draftRepository);
        }

        @Test
        @DisplayName("他人の draftId を渡しても、その下書きは削除しない（削除は送信者本人・送信スコープで絞る）")
        void othersDraftId_isNotDeleted() {
            stubSuccessfulAsyncSend(3, null, null);
            ConfirmableNotificationDraftEntity othersDraft = ConfirmableNotificationDraftEntity.builder()
                    .scopeType(ScopeType.TEAM).scopeId(SCOPE_ID).userId(USER_ID_2).title("他人の下書き").build();
            othersDraft.setId(draftId);
            given(draftRepository.findById(draftId)).willReturn(Optional.of(othersDraft));

            notificationService.sendAsync(ScopeType.TEAM, SCOPE_ID, request(draftId), USER_ID_1);

            verify(draftRepository).deleteByIdAndScopeTypeAndScopeIdAndUserId(
                    draftId, ScopeType.TEAM, SCOPE_ID, USER_ID_1);
            verify(draftRepository, never()).deleteByIdAndScopeTypeAndScopeIdAndUserId(
                    eq(draftId), any(), any(), eq(USER_ID_2));
            verify(draftRepository, never()).deleteById(any());
            verify(draftRepository, never()).delete(any());
            verify(draftRepository, never()).deleteByUserId(any());
        }

        @Test
        @DisplayName("送信が失敗（RECIPIENTS_EMPTY）したら下書きを削除しない")
        void failure_keepsDraft() {
            stubSuccessfulAsyncSend(0, null, null);

            assertThatThrownBy(() -> notificationService.sendAsync(
                    ScopeType.TEAM, SCOPE_ID, request(draftId), USER_ID_1))
                    .isInstanceOf(BusinessException.class);

            verifyNoInteractions(draftRepository);
        }
    }

    @ParameterizedTest(name = "通知個別値 {3}/{4}、受信者解決値 {5}/{6}")
    @CsvSource(delimiter = '|', textBlock = """
            {"title":"試験","firstReminderMinutes":240,"secondReminderMinutes":60} | 90 | 45 | 240 | 60 | 240 | 60
            {"title":"試験","firstReminderMinutes":null,"secondReminderMinutes":60} | 90 | 45 | | 60 | 90 | 60
            {"title":"試験","firstReminderMinutes":240} | 90 | | 240 | | 240 | 120
            {"title":"試験"} | | | | | 180 | 120
            """)
    void 非同期送信は個別リマインド分数を保存して受信者ごとに解決する(
            String body, Integer firstDefault, Integer secondDefault, Integer firstOverride, Integer secondOverride,
            int resolvedFirst, int resolvedSecond) throws Exception {
        stubSuccessfulAsyncSend(1, firstDefault, secondDefault);
        var request = new ObjectMapper().readValue(body, ConfirmableNotificationCreateRequest.class);

        var accepted = notificationService.sendAsync(ScopeType.TEAM, SCOPE_ID, request, USER_ID_1);

        var captured = ArgumentCaptor.forClass(ConfirmableNotificationEntity.class);
        verify(notificationRepository).save(captured.capture());
        verifyNoInteractions(recipientRepository);
        var notification = captured.getValue();
        verify(fanoutJobService).enqueueInCurrentTransaction(any(), any(), any(), any(), any(), any(), any(), any(),
                eq(notification.getId()));
        assertThat(accepted.getDeliveryStatus()).isEqualTo(ConfirmableNotificationDeliveryStatus.QUEUED);
        assertThat(accepted.getId()).isEqualTo(notification.getId());
        assertThat(accepted.getEstimatedRecipientCount()).isEqualTo(1);

        var jdbc = mock(JdbcTemplate.class);
        given(jdbc.query(startsWith("SELECT default_first_reminder_minutes"),
                org.mockito.ArgumentMatchers.<RowMapper<Integer[]>>any(), eq(ScopeType.TEAM.name()), eq(SCOPE_ID)))
                .willReturn(List.<Integer[]>of(new Integer[]{firstDefault, secondDefault}));
        var transactionManager = mock(PlatformTransactionManager.class);
        given(transactionManager.getTransaction(any())).willReturn(new SimpleTransactionStatus());
        given(notificationRepository.findByIdForUpdate(notification.getId())).willReturn(Optional.of(notification));
        var sink = new ConfirmableFanoutChunkSink(notificationRepository, notificationCreditService,
                mock(EmailOutboxService.class), jdbc,
                new ConfirmableRecipientBulkWriter(jdbc, mock(org.springframework.core.env.Environment.class), java.time.Clock.systemDefaultZone()),
                mock(MessageSource.class), fanoutJobService, transactionManager);

        sink.processChunk(UUID.randomUUID(), notification.getId(), List.of(USER_ID_2));

        var bindings = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(startsWith("INSERT INTO confirmable_notification_recipients"), bindings.capture());
        Object[] inserted = bindings.getValue();
        assertSoftly(softly -> {
            softly.assertThat(notification.getFirstReminderMinutes()).as("本体の1回目").isEqualTo(firstOverride);
            softly.assertThat(notification.getSecondReminderMinutes()).as("本体の2回目").isEqualTo(secondOverride);
            softly.assertThat(inserted[3]).as("受信者の1回目").isEqualTo(resolvedFirst);
            softly.assertThat(inserted[4]).as("受信者の2回目").isEqualTo(resolvedSecond);
        });
    }
}
