package com.mannschaft.app.reflection.service;

import com.mannschaft.app.common.timezone.UserTimezoneCache;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.service.NotificationHelper;
import com.mannschaft.app.reflection.ReflectionReminderKind;
import com.mannschaft.app.reflection.ReflectionReminderStatus;
import com.mannschaft.app.reflection.entity.ReflectionEntryEntity;
import com.mannschaft.app.reflection.entity.ReflectionSpacedReminderEntity;
import com.mannschaft.app.reflection.entity.ReflectionThemeEntity;
import com.mannschaft.app.reflection.repository.ReflectionEntryRepository;
import com.mannschaft.app.reflection.repository.ReflectionSpacedReminderRepository;
import com.mannschaft.app.reflection.repository.ReflectionThemeRepository;
import org.junit.jupiter.api.DisplayName;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.MessageSource;

import java.lang.reflect.Field;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link ReflectionSpacedReminderService} 単体テスト（F06.5・§5）。
 *
 * <p>カバー AC: AC-9（保存で SPACED 1/3/7/14 生成）/ AC-11（ユーザー TZ で remind_at 生成）/
 * AC-12（PRE_EXAM 14/7/3/1＋過去日スキップ）/ AC-22（FORGOT 翌日 SPACED）/ AC-10（due は SENT 遷移・孤児 CANCEL）。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ReflectionSpacedReminderService 単体テスト（間隔反復 §5）")
class ReflectionSpacedReminderServiceTest {

    @Mock private ReflectionSpacedReminderRepository reminderRepository;
    @Mock private ReflectionEntryRepository entryRepository;
    @Mock private ReflectionThemeRepository themeRepository;
    @Mock private ReflectionSettingsService settingsService;
    @Mock private UserTimezoneCache userTimezoneCache;
    @Mock private NotificationHelper notificationHelper;

    /** Issue #2715 CMP-055 lot C-5/C-6: newly added i18n dependencies. */
    @Mock private UserLocaleCache userLocaleCache;
    @Mock private MessageSource messageSource;

    @InjectMocks private ReflectionSpacedReminderService service;

    /** 利用者 TZ（モックが返す値）。日付は本体と同じくこの TZ で数える（JVM 既定の TZ に依存させない）。 */
    private static final ZoneId USER_ZONE = ZoneId.of("Asia/Tokyo");

    /** remind_at を保存する軸（本体の STORAGE_ZONE と同じ）。期限到来の基準時刻もこの TZ の壁時計で作る。 */
    private static final ZoneId STORAGE_ZONE = ZoneId.of("Asia/Tokyo");


    /**
     * Issue #2715 CMP-055 lot C-5/C-6: the bare MessageSource mock would return null for
     * title/body. Return the supplied default message so existing assertions keep working.
     */
    @org.junit.jupiter.api.BeforeEach
    void stubI18nMessageSource() {
        org.mockito.Mockito.lenient().when(messageSource.getMessage(
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.any()))
                .thenAnswer(inv -> inv.getArgument(2));
    }
    private static final Long USER_ID = 100L;

    private static void setId(Object entity, UUID id) {
        try {
            Field f = entity.getClass().getSuperclass().getDeclaredField("id");
            f.setAccessible(true);
            f.set(entity, id);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private ReflectionEntryEntity entry(LocalDate targetDate) {
        ReflectionEntryEntity e = ReflectionEntryEntity.builder()
                .themeId(UUID.randomUUID()).userId(USER_ID).targetDate(targetDate)
                .structuredContent("{}").build();
        setId(e, UUID.randomUUID());
        return e;
    }

    private ReflectionThemeEntity theme(String intervals, LocalDate examDate) {
        ReflectionThemeEntity t = ReflectionThemeEntity.builder()
                .userId(USER_ID).title("数学").recallIntervalDays(intervals).examDate(examDate).build();
        setId(t, UUID.randomUUID());
        return t;
    }

    @Test
    @DisplayName("AC-9/AC-11: SPACED は interval 分（1/3/7/14）生成され、remind_at はユーザー TZ ×時刻で算出")
    void generateSpacedReminders_createsRowsWithUserTz() {
        given(userTimezoneCache.getTimezone(USER_ID)).willReturn("Asia/Tokyo");
        given(settingsService.remindHour(USER_ID)).willReturn(8);
        ReflectionEntryEntity e = entry(LocalDate.of(2026, 6, 1));

        service.generateSpacedReminders(e, theme("1,3,7,14", null));

        ArgumentCaptor<ReflectionSpacedReminderEntity> captor =
                ArgumentCaptor.forClass(ReflectionSpacedReminderEntity.class);
        verify(reminderRepository, org.mockito.Mockito.times(4)).save(captor.capture());
        List<ReflectionSpacedReminderEntity> saved = captor.getAllValues();
        assertThat(saved).allMatch(r -> r.getKind() == ReflectionReminderKind.SPACED);
        assertThat(saved).allMatch(r -> r.getStatus() == ReflectionReminderStatus.PENDING);
        assertThat(saved).extracting(ReflectionSpacedReminderEntity::getIntervalDays)
                .containsExactlyInAnyOrder(1, 3, 7, 14);
        // 1日後（6/2 08:00 JST）の remind_at を確認。
        assertThat(saved).anyMatch(r -> r.getRemindAt().equals(LocalDateTime.of(2026, 6, 2, 8, 0)));
    }

    @Test
    @DisplayName("AC-11: 非 JST ユーザーの remind_at は JST 正規化される（New York 8時 → JST 21時想定）")
    void generateSpacedReminders_nonJstNormalizedToJst() {
        given(userTimezoneCache.getTimezone(USER_ID)).willReturn("America/New_York");
        given(settingsService.remindHour(USER_ID)).willReturn(8);
        ReflectionEntryEntity e = entry(LocalDate.of(2026, 6, 1));

        service.generateSpacedReminders(e, theme("1", null));

        ArgumentCaptor<ReflectionSpacedReminderEntity> captor =
                ArgumentCaptor.forClass(ReflectionSpacedReminderEntity.class);
        verify(reminderRepository).save(captor.capture());
        // 6/2 08:00 America/New_York (EDT -4) = 6/2 12:00 UTC = 6/2 21:00 JST
        assertThat(captor.getValue().getRemindAt()).isEqualTo(LocalDateTime.of(2026, 6, 2, 21, 0));
    }

    @Test
    @DisplayName("AC-22: FORGOT で翌日（recall_date+1）の SPACED 行を 1 件追加生成")
    void scheduleNextDaySpacedReminder_createsNextDayRow() {
        given(userTimezoneCache.getTimezone(USER_ID)).willReturn("Asia/Tokyo");
        given(settingsService.remindHour(USER_ID)).willReturn(8);
        ReflectionEntryEntity e = entry(LocalDate.of(2026, 6, 1));

        service.scheduleNextDaySpacedReminder(e, LocalDate.of(2026, 6, 10));

        ArgumentCaptor<ReflectionSpacedReminderEntity> captor =
                ArgumentCaptor.forClass(ReflectionSpacedReminderEntity.class);
        verify(reminderRepository).save(captor.capture());
        assertThat(captor.getValue().getKind()).isEqualTo(ReflectionReminderKind.SPACED);
        assertThat(captor.getValue().getRemindAt()).isEqualTo(LocalDateTime.of(2026, 6, 11, 8, 0));
    }

    @Test
    @DisplayName("AC-12: exam_date 設定で PRE_EXAM が 14/7/3/1 日前に 4 件生成（全て未来）")
    void generatePreExamReminders_fourRowsWhenFuture() {
        given(userTimezoneCache.getTimezone(USER_ID)).willReturn(USER_ZONE.getId());
        given(settingsService.remindHour(USER_ID)).willReturn(8);
        // exam_date を十分未来にして全 4 件が未来になるようにする。
        LocalDate examDate = LocalDate.now(USER_ZONE).plusDays(60);

        service.generatePreExamReminders(theme("1,3,7,14", examDate));

        ArgumentCaptor<ReflectionSpacedReminderEntity> captor =
                ArgumentCaptor.forClass(ReflectionSpacedReminderEntity.class);
        verify(reminderRepository, org.mockito.Mockito.times(4)).save(captor.capture());
        assertThat(captor.getAllValues())
                .allMatch(r -> r.getKind() == ReflectionReminderKind.PRE_EXAM)
                .extracting(ReflectionSpacedReminderEntity::getIntervalDays)
                .containsExactlyInAnyOrder(14, 7, 3, 1);
    }

    @Test
    @DisplayName("AC-12: exam_date が過去日なら PRE_EXAM は 0 件（過去日ガード・§5.5）")
    void generatePreExamReminders_pastExamDate_noRows() {
        given(userTimezoneCache.getTimezone(USER_ID)).willReturn(USER_ZONE.getId());
        given(settingsService.remindHour(USER_ID)).willReturn(8);
        LocalDate pastExam = LocalDate.now(USER_ZONE).minusDays(10);

        service.generatePreExamReminders(theme("1,3,7,14", pastExam));

        verify(reminderRepository, never()).save(any());
    }

    @Test
    @DisplayName("AC-10: due（PENDING）は通知送信後 SENT 遷移（二重送信防止）")
    void processDueReminders_sendsAndMarksSent() {
        ReflectionEntryEntity e = entry(LocalDate.of(2026, 6, 1));
        ReflectionThemeEntity t = theme("1,3,7,14", null);
        ReflectionSpacedReminderEntity r = ReflectionSpacedReminderEntity.builder()
                .entryId(e.getId()).userId(USER_ID)
                .remindAt(LocalDateTime.now(STORAGE_ZONE).minusMinutes(1))
                .intervalDays(1).kind(ReflectionReminderKind.SPACED)
                .status(ReflectionReminderStatus.PENDING).build();
        setId(r, UUID.randomUUID());

        given(reminderRepository.findByStatusAndRemindAtLessThanEqual(eq(ReflectionReminderStatus.PENDING), any()))
                .willReturn(List.of(r));
        given(entryRepository.findById(e.getId())).willReturn(Optional.of(e));
        given(themeRepository.findById(e.getThemeId())).willReturn(Optional.of(t));

        service.processDueReminders();

        verify(notificationHelper).notify(eq(USER_ID), eq("REFLECTION_RECALL_REMINDER"),
                any(), any(), eq("REFLECTION"), eq(null),
                eq(NotificationScopeType.PERSONAL), eq(USER_ID), any(), eq(null));
        assertThat(r.getStatus()).isEqualTo(ReflectionReminderStatus.SENT);
        assertThat(r.getSentAt()).isNotNull();
        verify(reminderRepository).save(r);
    }

    @Test
    @DisplayName("AC-10: 親エントリ不在の due は孤児 fail-safe で CANCELLED（通知しない）")
    void processDueReminders_orphan_cancelled() {
        UUID missingEntryId = UUID.randomUUID();
        ReflectionSpacedReminderEntity r = ReflectionSpacedReminderEntity.builder()
                .entryId(missingEntryId).userId(USER_ID)
                .remindAt(LocalDateTime.now(STORAGE_ZONE).minusMinutes(1))
                .intervalDays(1).kind(ReflectionReminderKind.SPACED)
                .status(ReflectionReminderStatus.PENDING).build();
        setId(r, UUID.randomUUID());

        given(reminderRepository.findByStatusAndRemindAtLessThanEqual(eq(ReflectionReminderStatus.PENDING), any()))
                .willReturn(List.of(r));
        given(entryRepository.findById(missingEntryId)).willReturn(Optional.empty());

        service.processDueReminders();

        assertThat(r.getStatus()).isEqualTo(ReflectionReminderStatus.CANCELLED);
        verify(notificationHelper, never()).notify(anyLong(), any(), any(), any(), any(), any(),
                any(), anyLong(), any(), any());
        verify(reminderRepository).save(r);
    }

    // ─── Issue #2997 G8: 送信済み状態の契約（共通AC-D） ───────────────────────────

    private ReflectionSpacedReminderEntity dueReminder(ReflectionEntryEntity e, Long userId) {
        ReflectionSpacedReminderEntity r = ReflectionSpacedReminderEntity.builder()
                .entryId(e.getId()).userId(userId)
                .remindAt(LocalDateTime.now(STORAGE_ZONE).minusMinutes(1))
                .intervalDays(1).kind(ReflectionReminderKind.SPACED)
                .status(ReflectionReminderStatus.PENDING).build();
        setId(r, UUID.randomUUID());
        return r;
    }

    private void givenParents(ReflectionEntryEntity e) {
        given(entryRepository.findById(e.getId())).willReturn(Optional.of(e));
        given(themeRepository.findById(e.getThemeId())).willReturn(Optional.of(theme("1,3,7,14", null)));
    }

    @Test
    @DisplayName("AC-D-1: 通知が例外で失敗した項目は SENT にならず PENDING のまま残り、他の項目の送信・SENT 遷移は止まらない")
    void processDueReminders_notifyFailure_staysPendingAndOthersContinue() {
        ReflectionEntryEntity e1 = entry(LocalDate.of(2026, 6, 1));
        ReflectionEntryEntity e2 = entry(LocalDate.of(2026, 6, 1));
        ReflectionSpacedReminderEntity failing = dueReminder(e1, 101L);
        ReflectionSpacedReminderEntity ok = dueReminder(e2, 102L);
        given(reminderRepository.findByStatusAndRemindAtLessThanEqual(eq(ReflectionReminderStatus.PENDING), any()))
                .willReturn(List.of(failing, ok));
        givenParents(e1);
        givenParents(e2);
        // strict stubs は「同じメソッドを別引数で呼ぶ」ことを PotentialStubbingProblem にするため lenient で仕込む。
        org.mockito.Mockito.lenient().doThrow(new RuntimeException("通知の永続化失敗（模擬）"))
                .when(notificationHelper).notify(eq(101L), any(), any(), any(), any(), any(),
                        any(), any(), any(), any());

        service.processDueReminders();

        assertThat(failing.getStatus()).as("通知に失敗した項目は送信済みにしない").isEqualTo(ReflectionReminderStatus.PENDING);
        assertThat(ok.getStatus()).as("他の項目は送信済みになる").isEqualTo(ReflectionReminderStatus.SENT);
        verify(reminderRepository, never()).save(failing);
        verify(reminderRepository).save(ok);
    }

    @Test
    @DisplayName("AC-D-2: visibility deny（通知は作られず例外も出ない）の項目は SENT にする（現行どおり。毎分の再送ループを避ける）")
    void processDueReminders_visibilityDeny_isMarkedSent() {
        ReflectionEntryEntity e = entry(LocalDate.of(2026, 6, 1));
        ReflectionSpacedReminderEntity r = dueReminder(e, USER_ID);
        given(reminderRepository.findByStatusAndRemindAtLessThanEqual(eq(ReflectionReminderStatus.PENDING), any()))
                .willReturn(List.of(r));
        givenParents(e);
        // NotificationHelper#notify は deny のとき何もせず void で復帰する（モックの既定動作と同じ）。

        service.processDueReminders();

        assertThat(r.getStatus()).isEqualTo(ReflectionReminderStatus.SENT);
        verify(reminderRepository).save(r);
    }

    @Test
    @DisplayName("AC-D-3: 通知は成功したが SENT の保存に失敗した項目は、永続状態が PENDING のまま残り、次回の実行で再送される。他の項目は止まらない")
    void processDueReminders_sentSaveFailure_staysPersistedPending_andIsResentNextRun() {
        // 状態を持つ偽の Repository: 永続状態は id -> status の Map。due 走査は永続状態から detached な複製を返し、
        // save が成功したときだけ永続状態を更新する（エンティティのメモリ上の status 変更は永続化とみなさない）。
        // 是正前（全体が 1 つの @Transactional）は due 行が managed で、markAsSent のメモリ変更がコミット時に
        // flush されるため、save が失敗しても SENT が永続化されてしまう。本テストの「永続状態は PENDING のまま」は
        // その実装では成り立たない（実DBでの裏付けは ReflectionDueReminderSentStateIT）。
        ReflectionEntryEntity e1 = entry(LocalDate.of(2026, 6, 1));
        ReflectionEntryEntity e2 = entry(LocalDate.of(2026, 6, 1));
        ReflectionSpacedReminderEntity saveFails = dueReminder(e1, 101L);
        ReflectionSpacedReminderEntity ok = dueReminder(e2, 102L);
        java.util.Map<UUID, ReflectionSpacedReminderEntity> persisted = new java.util.LinkedHashMap<>();
        persisted.put(saveFails.getId(), saveFails);
        persisted.put(ok.getId(), ok);
        java.util.Map<UUID, ReflectionReminderStatus> persistedStatus = new java.util.HashMap<>();
        persisted.keySet().forEach(id -> persistedStatus.put(id, ReflectionReminderStatus.PENDING));
        java.util.concurrent.atomic.AtomicBoolean failSentSave = new java.util.concurrent.atomic.AtomicBoolean(true);

        given(reminderRepository.findByStatusAndRemindAtLessThanEqual(eq(ReflectionReminderStatus.PENDING), any()))
                .willAnswer(inv -> persisted.values().stream()
                        .filter(r -> persistedStatus.get(r.getId()) == ReflectionReminderStatus.PENDING)
                        .map(r -> {
                            ReflectionSpacedReminderEntity copy = ReflectionSpacedReminderEntity.builder()
                                    .entryId(r.getEntryId()).userId(r.getUserId()).remindAt(r.getRemindAt())
                                    .intervalDays(r.getIntervalDays()).kind(r.getKind())
                                    .status(ReflectionReminderStatus.PENDING).build();
                            setId(copy, r.getId());
                            return copy;
                        }).toList());
        org.mockito.Mockito.lenient().when(reminderRepository.save(any(ReflectionSpacedReminderEntity.class)))
                .thenAnswer(inv -> {
                    ReflectionSpacedReminderEntity arg = inv.getArgument(0);
                    if (failSentSave.get() && arg.getId().equals(saveFails.getId())
                            && arg.getStatus() == ReflectionReminderStatus.SENT) {
                        throw new RuntimeException("SENT の保存失敗（模擬）");
                    }
                    persistedStatus.put(arg.getId(), arg.getStatus());
                    return arg;
                });
        givenParents(e1);
        givenParents(e2);

        service.processDueReminders();

        assertThat(persistedStatus.get(saveFails.getId())).as("保存失敗: 永続状態は PENDING のまま")
                .isEqualTo(ReflectionReminderStatus.PENDING);
        assertThat(persistedStatus.get(ok.getId())).as("他の項目は止まらず SENT").isEqualTo(ReflectionReminderStatus.SENT);
        verify(notificationHelper, org.mockito.Mockito.times(1)).notify(eq(101L), any(), any(), any(), any(), any(),
                any(), any(), any(), any());

        // 2 回目: 保存が通る。PENDING が残っていた 101 だけが再送され（二重送信を許容する契約）、SENT 済みの 102 には再送しない。
        failSentSave.set(false);
        service.processDueReminders();

        verify(notificationHelper, org.mockito.Mockito.times(2)).notify(eq(101L), any(), any(), any(), any(), any(),
                any(), any(), any(), any());
        verify(notificationHelper, org.mockito.Mockito.times(1)).notify(eq(102L), any(), any(), any(), any(), any(),
                any(), any(), any(), any());
        assertThat(persistedStatus.get(saveFails.getId())).isEqualTo(ReflectionReminderStatus.SENT);
    }

    @Test
    @DisplayName("AC-D-4: 部分成功の後で再実行しても、SENT 済みの項目には再送しない（PENDING だけが対象）")
    void processDueReminders_rerunAfterPartialSuccess_doesNotResendSent() {
        ReflectionEntryEntity e1 = entry(LocalDate.of(2026, 6, 1));
        ReflectionEntryEntity e2 = entry(LocalDate.of(2026, 6, 1));
        ReflectionSpacedReminderEntity first = dueReminder(e1, 101L);
        ReflectionSpacedReminderEntity second = dueReminder(e2, 102L);
        List<ReflectionSpacedReminderEntity> all = List.of(first, second);
        // 実リポジトリと同じく PENDING の行だけを返す。
        given(reminderRepository.findByStatusAndRemindAtLessThanEqual(eq(ReflectionReminderStatus.PENDING), any()))
                .willAnswer(inv -> all.stream()
                        .filter(r -> r.getStatus() == ReflectionReminderStatus.PENDING).toList());
        givenParents(e1);
        givenParents(e2);
        // 1 回目: second の通知だけ失敗する。
        org.mockito.Mockito.lenient().doThrow(new RuntimeException("通知の永続化失敗（模擬）"))
                .doNothing()
                .when(notificationHelper).notify(eq(102L), any(), any(), any(), any(), any(),
                        any(), any(), any(), any());

        service.processDueReminders();
        assertThat(first.getStatus()).isEqualTo(ReflectionReminderStatus.SENT);
        assertThat(second.getStatus()).isEqualTo(ReflectionReminderStatus.PENDING);

        // 2 回目: second だけが再送され、first には再送されない。
        service.processDueReminders();

        verify(notificationHelper, org.mockito.Mockito.times(1)).notify(eq(101L), any(), any(), any(), any(),
                any(), any(), any(), any(), any());
        verify(notificationHelper, org.mockito.Mockito.times(2)).notify(eq(102L), any(), any(), any(), any(),
                any(), any(), any(), any(), any());
        assertThat(second.getStatus()).isEqualTo(ReflectionReminderStatus.SENT);
    }

    // ─── 陣 A2b（再開時の下限）AC7: 下限より古い PENDING は送らず CANCELLED ─────────────

    /** 判定基準時刻（JST の壁時計。保存列 remind_at と同じ軸）。 */
    private static final LocalDateTime A2B_NOW = LocalDateTime.of(2026, 6, 10, 9, 0);

    private ReflectionSpacedReminderEntity spacedDueAt(ReflectionEntryEntity e, LocalDateTime remindAt) {
        ReflectionSpacedReminderEntity r = ReflectionSpacedReminderEntity.builder()
                .entryId(e.getId()).userId(USER_ID).remindAt(remindAt)
                .intervalDays(1).kind(ReflectionReminderKind.SPACED)
                .status(ReflectionReminderStatus.PENDING).build();
        setId(r, UUID.randomUUID());
        return r;
    }

    private ReflectionSpacedReminderEntity preExamDue(ReflectionThemeEntity t) {
        ReflectionSpacedReminderEntity r = ReflectionSpacedReminderEntity.builder()
                .themeId(t.getId()).userId(USER_ID).remindAt(A2B_NOW.minusMinutes(1))
                .intervalDays(1).kind(ReflectionReminderKind.PRE_EXAM)
                .status(ReflectionReminderStatus.PENDING).build();
        setId(r, UUID.randomUUID());
        return r;
    }

    @Test
    @DisplayName("AC7: remind_at が now−25h の SPACED は送らず CANCELLED にする")
    void 間隔反復_25時間前_送らずCANCELLED() {
        ReflectionEntryEntity e = entry(LocalDate.of(2026, 6, 1));
        ReflectionSpacedReminderEntity stale = spacedDueAt(e, A2B_NOW.minusHours(25));
        given(reminderRepository.findByStatusAndRemindAtLessThanEqual(ReflectionReminderStatus.PENDING, A2B_NOW))
                .willReturn(List.of(stale));
        given(entryRepository.findById(e.getId())).willReturn(Optional.of(e));
        given(themeRepository.findById(e.getThemeId())).willReturn(Optional.of(theme("1,3,7,14", null)));

        service.processDueReminders(A2B_NOW);

        assertThat(stale.getStatus()).isEqualTo(ReflectionReminderStatus.CANCELLED);
        verify(reminderRepository).save(stale);
        verify(notificationHelper, never()).notify(anyLong(), any(), any(), any(), any(), any(),
                any(), anyLong(), any(), any());
    }

    @Test
    @DisplayName("AC7: remind_at が now−1h の SPACED は従来どおり送って SENT")
    void 間隔反復_1時間前_送ってSENT() {
        ReflectionEntryEntity e = entry(LocalDate.of(2026, 6, 1));
        ReflectionSpacedReminderEntity fresh = spacedDueAt(e, A2B_NOW.minusHours(1));
        given(reminderRepository.findByStatusAndRemindAtLessThanEqual(ReflectionReminderStatus.PENDING, A2B_NOW))
                .willReturn(List.of(fresh));
        given(entryRepository.findById(e.getId())).willReturn(Optional.of(e));
        given(themeRepository.findById(e.getThemeId())).willReturn(Optional.of(theme("1,3,7,14", null)));

        service.processDueReminders(A2B_NOW);

        assertThat(fresh.getStatus()).isEqualTo(ReflectionReminderStatus.SENT);
        verify(notificationHelper).notify(eq(USER_ID), eq("REFLECTION_RECALL_REMINDER"),
                any(), any(), eq("REFLECTION"), eq(null),
                eq(NotificationScopeType.PERSONAL), eq(USER_ID), any(), eq(null));
    }

    @Test
    @DisplayName("AC7: exam_date が利用者 TZ の昨日の PRE_EXAM は送らず CANCELLED にする")
    void 考査前_考査日が昨日_送らずCANCELLED() {
        given(userTimezoneCache.getTimezone(USER_ID)).willReturn("Asia/Tokyo");
        ReflectionThemeEntity t = theme("1,3,7,14", A2B_NOW.toLocalDate().minusDays(1));
        ReflectionSpacedReminderEntity stale = preExamDue(t);
        given(reminderRepository.findByStatusAndRemindAtLessThanEqual(ReflectionReminderStatus.PENDING, A2B_NOW))
                .willReturn(List.of(stale));
        given(themeRepository.findById(t.getId())).willReturn(Optional.of(t));

        service.processDueReminders(A2B_NOW);

        assertThat(stale.getStatus()).isEqualTo(ReflectionReminderStatus.CANCELLED);
        verify(reminderRepository).save(stale);
        verify(notificationHelper, never()).notify(anyLong(), any(), any(), any(), any(), any(),
                any(), anyLong(), any(), any());
    }

    @Test
    @DisplayName("AC7: exam_date の「今日」は利用者 TZ で判定する（JST では昨日でも New York では今日なら送る）")
    void 考査前_利用者TZで今日なら送る() {
        // A2B_NOW = 2026-06-10 09:00 JST = 2026-06-09 20:00 New York。
        given(userTimezoneCache.getTimezone(USER_ID)).willReturn("America/New_York");
        ReflectionThemeEntity t = theme("1,3,7,14", LocalDate.of(2026, 6, 9));
        ReflectionSpacedReminderEntity r = preExamDue(t);
        given(reminderRepository.findByStatusAndRemindAtLessThanEqual(ReflectionReminderStatus.PENDING, A2B_NOW))
                .willReturn(List.of(r));
        given(themeRepository.findById(t.getId())).willReturn(Optional.of(t));

        service.processDueReminders(A2B_NOW);

        assertThat(r.getStatus()).isEqualTo(ReflectionReminderStatus.SENT);
    }
}
