package com.mannschaft.app.reservation.service;

import com.mannschaft.app.common.timezone.TeamTimezoneResolver;
import com.mannschaft.app.reservation.entity.ReservationEntity;
import com.mannschaft.app.reservation.entity.ReservationReminderEntity;
import com.mannschaft.app.reservation.entity.ReservationSlotEntity;
import com.mannschaft.app.reservation.event.ReservationReminderDispatchEvent;
import com.mannschaft.app.reservation.repository.ReservationRepository;
import com.mannschaft.app.reservation.repository.ReservationSlotRepository;
import com.mannschaft.app.team.api.TeamTimezoneResolverApi;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@link ReservationReminderDispatchBatchService} の単体テスト（F03.4 段階拡張 ⑥ / Issue #2997 G3）。
 *
 * <p>本バッチは<b>非 TX オーケストレータ</b>であり、通知は送らない。remind_at 到来済み PENDING について
 * reservation / slot を一括取得し、1 件ごとに {@link ReservationReminderDispatchRunner#publishOne} へ委譲する。
 * 実通知・印の先取り・戻しは配送リスナー側（{@code ReservationReminderDispatchNotificationListenerTest}）で検証する。
 * 解決不能（予約/枠なし）は publish せず PENDING のまま、1 件の失敗が他の行を巻き込まないことを番人化する。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ReservationReminderDispatchBatchService 単体テスト")
class ReservationReminderDispatchBatchServiceTest {

    @Mock
    private ReservationReminderService reminderService;

    @Mock
    private ReservationRepository reservationRepository;

    @Mock
    private ReservationSlotRepository slotRepository;

    @Mock
    private ReservationReminderDispatchRunner reminderRunner;

    /** 実 TZ 計算（toInstant）は本物を使い、チームの TZ 解決だけを差し替える。 */
    private final TeamTimezoneResolver timezoneResolver = spy(new TeamTimezoneResolver(new TeamTimezoneResolverApi(
            new com.mannschaft.app.team.service.TeamTimezoneResolver(null))));

    /** 現在時刻 = 2026-04-01 09:00 JST（既定の枠 2026-04-02 10:00 JST は未来）。 */
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-04-01T00:00:00Z"), java.time.ZoneOffset.UTC);

    private ReservationReminderDispatchBatchService batch;

    @BeforeEach
    void setUp() {
        lenient().doReturn(Map.of()).when(timezoneResolver).resolveZones(any());
        batch = new ReservationReminderDispatchBatchService(
                reminderService, reservationRepository, slotRepository, reminderRunner, timezoneResolver, CLOCK);
    }

    private static final Long RESERVATION_ID = 100L;
    private static final Long SLOT_ID = 200L;
    private static final Long TEAM_ID = 300L;
    private static final Long USER_ID = 400L;

    private static void setId(Object entity, Long id) {
        try {
            Field f = findIdField(entity.getClass());
            f.setAccessible(true);
            f.set(entity, id);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static Field findIdField(Class<?> clazz) throws NoSuchFieldException {
        Class<?> c = clazz;
        while (c != null) {
            try {
                return c.getDeclaredField("id");
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchFieldException("id");
    }

    private ReservationReminderEntity pendingReminder(long id, long reservationId) {
        ReservationReminderEntity reminder = ReservationReminderEntity.builder()
                .reservationId(reservationId)
                .remindAt(LocalDateTime.of(2026, 4, 1, 9, 0))
                .build();
        setId(reminder, id);
        return reminder;
    }

    private ReservationEntity reservation(long id, long slotId, long userId) {
        ReservationEntity reservation = ReservationEntity.builder()
                .reservationSlotId(slotId)
                .lineId(1L)
                .teamId(TEAM_ID)
                .userId(userId)
                .build();
        setId(reservation, id);
        return reservation;
    }

    private ReservationSlotEntity slot(long id) {
        return slot(id, LocalDate.of(2026, 4, 2), LocalTime.of(10, 0));
    }

    private ReservationSlotEntity slot(long id, LocalDate date, LocalTime start) {
        ReservationSlotEntity slot = ReservationSlotEntity.builder()
                .teamId(TEAM_ID)
                .title("整体60分コース")
                .slotDate(date)
                .startTime(start)
                .endTime(start.plusHours(1))
                .build();
        setId(slot, id);
        return slot;
    }

    @Nested
    @DisplayName("dispatchDueReminders")
    class DispatchDueReminders {

        @Test
        @DisplayName("正常系: remind_at 到来済み PENDING の配送要求を、解決済みの値を載せて publishOne へ渡す")
        void 配送要求を発行() {
            given(reminderService.findDueReminders()).willReturn(List.of(pendingReminder(1L, RESERVATION_ID)));
            given(reservationRepository.findAllById(any())).willReturn(List.of(reservation(RESERVATION_ID, SLOT_ID, USER_ID)));
            given(slotRepository.findAllById(any())).willReturn(List.of(slot(SLOT_ID)));
            given(reminderRunner.publishOne(any())).willReturn(true);

            batch.dispatchDueReminders();

            ArgumentCaptor<ReservationReminderDispatchEvent> captor =
                    ArgumentCaptor.forClass(ReservationReminderDispatchEvent.class);
            verify(reminderRunner).publishOne(captor.capture());
            ReservationReminderDispatchEvent event = captor.getValue();
            assertThat(event.reminderId()).isEqualTo(1L);
            assertThat(event.reservationId()).isEqualTo(RESERVATION_ID);
            assertThat(event.teamId()).isEqualTo(TEAM_ID);
            assertThat(event.userId()).isEqualTo(USER_ID);
            assertThat(event.slotDate()).isEqualTo(LocalDate.of(2026, 4, 2));
            assertThat(event.slotStartTime()).isEqualTo(LocalTime.of(10, 0));
            assertThat(event.slotTitle()).isEqualTo("整体60分コース");
        }

        @Test
        @DisplayName("正常系: 対象 0 件なら何もしない（一括取得も publish もしない）")
        void 対象なし() {
            given(reminderService.findDueReminders()).willReturn(List.of());

            batch.dispatchDueReminders();

            verifyNoInteractions(reservationRepository, slotRepository, reminderRunner);
        }

        @Test
        @DisplayName("スキップ: 予約が解決できない場合は publish しない（PENDING のまま）")
        void 予約解決不能() {
            given(reminderService.findDueReminders()).willReturn(List.of(pendingReminder(1L, RESERVATION_ID)));
            given(reservationRepository.findAllById(any())).willReturn(List.of());
            given(slotRepository.findAllById(any())).willReturn(List.of());

            batch.dispatchDueReminders();

            verify(reminderRunner, never()).publishOne(any());
        }

        @Test
        @DisplayName("スキップ: 枠が解決できない場合は publish しない（PENDING のまま）")
        void 枠解決不能() {
            given(reminderService.findDueReminders()).willReturn(List.of(pendingReminder(1L, RESERVATION_ID)));
            given(reservationRepository.findAllById(any())).willReturn(List.of(reservation(RESERVATION_ID, SLOT_ID, USER_ID)));
            given(slotRepository.findAllById(any())).willReturn(List.of());

            batch.dispatchDueReminders();

            verify(reminderRunner, never()).publishOne(any());
        }

        @Test
        @DisplayName("1 件の項目TX／投入が失敗しても（例外）、バッチは落ちず後続の行を処理する")
        void 一件の失敗は他の行を巻き込まない() {
            given(reminderService.findDueReminders()).willReturn(List.of(
                    pendingReminder(1L, 101L), pendingReminder(2L, 102L)));
            given(reservationRepository.findAllById(any())).willReturn(List.of(
                    reservation(101L, 201L, 401L), reservation(102L, 202L, 402L)));
            given(slotRepository.findAllById(any())).willReturn(List.of(slot(201L), slot(202L)));
            doThrow(new RuntimeException("項目TX失敗")).when(reminderRunner)
                    .publishOne(org.mockito.ArgumentMatchers.argThat(e -> e != null && e.reminderId() == 1L));

            batch.dispatchDueReminders();

            verify(reminderRunner, times(2)).publishOne(any());
        }

        @Test
        @DisplayName("AC8: 枠開始が過去（境界ちょうどを含む）のリマインドは publish せず cancelStale で CANCELLED へ送る")
        void 開始済み枠は送らず取り消す() {
            given(reminderService.findDueReminders()).willReturn(List.of(
                    pendingReminder(1L, 101L), pendingReminder(2L, 102L), pendingReminder(3L, 103L)));
            given(reservationRepository.findAllById(any())).willReturn(List.of(
                    reservation(101L, 201L, 401L), reservation(102L, 202L, 402L), reservation(103L, 203L, 403L)));
            given(slotRepository.findAllById(any())).willReturn(List.of(
                    // 昨日開始（停止明けに溜まった古い PENDING）
                    slot(201L, LocalDate.of(2026, 3, 31), LocalTime.of(10, 0)),
                    // ちょうど今開始（2026-04-01 09:00 JST = CLOCK）。開始済みとして送らない
                    slot(202L, LocalDate.of(2026, 4, 1), LocalTime.of(9, 0)),
                    // 1 分後に開始（まだ未来）。従来どおり送る
                    slot(203L, LocalDate.of(2026, 4, 1), LocalTime.of(9, 1))));
            given(reminderRunner.cancelStale(anyLong())).willReturn(true);
            given(reminderRunner.publishOne(any())).willReturn(true);

            batch.dispatchDueReminders();

            verify(reminderRunner).cancelStale(1L);
            verify(reminderRunner).cancelStale(2L);
            verify(reminderRunner, never()).cancelStale(3L);
            ArgumentCaptor<ReservationReminderDispatchEvent> captor =
                    ArgumentCaptor.forClass(ReservationReminderDispatchEvent.class);
            verify(reminderRunner, times(1)).publishOne(captor.capture());
            assertThat(captor.getValue().reminderId()).isEqualTo(3L);
        }

        @Test
        @DisplayName("AC8: 枠開始はチームの TZ で判定する（UTC チームの 03:30 開始は JST 12:30 で、JST 09:00 時点ではまだ未来）")
        void チームのTZで判定する() {
            doReturn(Map.of(TEAM_ID, ZoneId.of("UTC")))
                    .when(timezoneResolver).resolveZones(any());
            given(reminderService.findDueReminders()).willReturn(List.of(pendingReminder(1L, RESERVATION_ID)));
            given(reservationRepository.findAllById(any())).willReturn(List.of(reservation(RESERVATION_ID, SLOT_ID, USER_ID)));
            // JST 既定で読めば 2026-04-01 03:30 JST は過去だが、UTC チームなら 2026-04-01 03:30Z は未来。
            given(slotRepository.findAllById(any())).willReturn(List.of(
                    slot(SLOT_ID, LocalDate.of(2026, 4, 1), LocalTime.of(3, 30))));
            given(reminderRunner.publishOne(any())).willReturn(true);

            batch.dispatchDueReminders();

            verify(reminderRunner).publishOne(any());
            verify(reminderRunner, never()).cancelStale(any());
        }

        @Test
        @DisplayName("AC8: 取消（cancelStale）が例外でも publish せず、後続の行は処理を続ける")
        void 取消失敗でも送らず後続を続ける() {
            given(reminderService.findDueReminders()).willReturn(List.of(
                    pendingReminder(1L, 101L), pendingReminder(2L, 102L)));
            given(reservationRepository.findAllById(any())).willReturn(List.of(
                    reservation(101L, 201L, 401L), reservation(102L, 202L, 402L)));
            given(slotRepository.findAllById(any())).willReturn(List.of(
                    slot(201L, LocalDate.of(2026, 3, 1), LocalTime.of(10, 0)), slot(202L)));
            doThrow(new RuntimeException("取消TX失敗")).when(reminderRunner).cancelStale(1L);
            given(reminderRunner.publishOne(any())).willReturn(true);

            batch.dispatchDueReminders();

            verify(reminderRunner, times(1)).publishOne(any());
            verify(reminderRunner, never()).publishOne(org.mockito.ArgumentMatchers.argThat(
                    e -> e != null && e.reminderId() == 1L));
        }

        @Test
        @DisplayName("性能: reservation / slot は件数によらず一括取得を 1 回ずつだけ行う")
        void 一括取得を維持() {
            given(reminderService.findDueReminders()).willReturn(List.of(
                    pendingReminder(1L, 101L), pendingReminder(2L, 102L), pendingReminder(3L, 103L)));
            given(reservationRepository.findAllById(any())).willReturn(List.of(
                    reservation(101L, 201L, 401L), reservation(102L, 202L, 402L), reservation(103L, 203L, 403L)));
            given(slotRepository.findAllById(any())).willReturn(List.of(slot(201L), slot(202L), slot(203L)));

            batch.dispatchDueReminders();

            verify(reservationRepository, times(1)).findAllById(any());
            verify(slotRepository, times(1)).findAllById(any());
            verify(reservationRepository, never()).findById(any());
            verify(slotRepository, never()).findById(any());
            verify(reminderRunner, times(3)).publishOne(any());
        }
    }
}
