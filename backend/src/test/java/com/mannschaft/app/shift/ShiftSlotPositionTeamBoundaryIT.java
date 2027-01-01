package com.mannschaft.app.shift;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.shift.dto.BulkCreateShiftSlotRequest;
import com.mannschaft.app.shift.dto.CreateShiftSlotRequest;
import com.mannschaft.app.shift.dto.ShiftSlotResponse;
import com.mannschaft.app.shift.dto.UpdateShiftSlotRequest;
import com.mannschaft.app.shift.entity.ShiftPositionEntity;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.repository.ShiftPositionRepository;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.shift.service.ShiftSlotService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * シフト枠のポジションはスケジュールの所属チームのものに限る（CMP-261005-2105 検分差し戻し・高）。
 *
 * <p>書き込み（作成・一括作成・更新）は他チームのポジション ID を 404 SHIFT_004（存在しない ID と同じ）で拒否し、
 * 読み取り（一覧）は既存の越境参照を「ポジション名なし」に倒す（他チームのポジション名を返さない）。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("シフト枠のポジションのチーム境界")
class ShiftSlotPositionTeamBoundaryIT extends AbstractMySqlIntegrationTest {

    private static final LocalDate DATE = LocalDate.of(2026, 10, 2);

    @Autowired
    private ShiftSlotService slotService;
    @Autowired
    private ShiftScheduleRepository scheduleRepository;
    @Autowired
    private ShiftSlotRepository slotRepository;
    @Autowired
    private ShiftPositionRepository positionRepository;

    @PersistenceContext
    private EntityManager em;

    private Long scheduleId;
    private Long ownPosition;
    private Long foreignPosition;
    private Long slotId;

    @BeforeEach
    void setUp() {
        Long teamA = TeamOrgFixtureHelper.insertTeam(em, "PBND チームA", "pbnd-a-" + System.nanoTime());
        Long teamB = TeamOrgFixtureHelper.insertTeam(em, "PBND チームB", "pbnd-b-" + System.nanoTime());
        ownPosition = positionRepository.save(ShiftPositionEntity.builder()
                .teamId(teamA).name("自チームのポジション").displayOrder(1).build()).getId();
        foreignPosition = positionRepository.save(ShiftPositionEntity.builder()
                .teamId(teamB).name("他チームのポジション").displayOrder(1).build()).getId();
        ShiftScheduleEntity schedule = scheduleRepository.save(ShiftScheduleEntity.builder()
                .teamId(teamA).title("PBND").periodType(ShiftPeriodType.WEEKLY)
                .startDate(DATE).endDate(DATE.plusDays(6)).status(ShiftScheduleStatus.PUBLISHED)
                .publishedAt(java.time.LocalDateTime.of(2026, 9, 25, 9, 0)).build());
        scheduleId = schedule.getId();
        slotId = slotRepository.save(ShiftSlotEntity.builder().scheduleId(scheduleId).slotDate(DATE)
                .startTime(LocalTime.of(9, 0)).endTime(LocalTime.of(10, 0)).positionId(ownPosition)
                .requiredCount(1).build()).getId();
        em.flush();
        em.clear();
    }

    private CreateShiftSlotRequest create(Long positionId) {
        return new CreateShiftSlotRequest(DATE, LocalTime.of(11, 0), LocalTime.of(12, 0), positionId, 1, null);
    }

    private void assertPositionNotFound(Throwable thrown) {
        assertThat(thrown).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) thrown).getErrorCode()).isEqualTo(ShiftErrorCode.SHIFT_POSITION_NOT_FOUND);
    }

    @Test
    @DisplayName("作成: 他チームのポジション ID は 404 SHIFT_004 で、枠は作られない。自チームは作れる")
    void 作成は他チームのポジションを拒否() {
        long before = slotRepository.count();

        assertPositionNotFound(catchThrowable(() -> slotService.createSlot(scheduleId, create(foreignPosition), slotService.resolveScheduleScope(scheduleId).teamId(), 0L)));
        assertThat(slotRepository.count()).isEqualTo(before);
        assertThat(slotService.createSlot(scheduleId, create(ownPosition), slotService.resolveScheduleScope(scheduleId).teamId(), 0L).getPosition().positionName())
                .isEqualTo("自チームのポジション");
    }

    @Test
    @DisplayName("一括作成: 1 件でも他チームのポジションがあれば 404 SHIFT_004 で全体を拒否する")
    void 一括作成は他チームのポジションを拒否() {
        long before = slotRepository.count();

        assertPositionNotFound(catchThrowable(() -> slotService.bulkCreateSlots(scheduleId,
                new BulkCreateShiftSlotRequest(List.of(create(ownPosition), create(foreignPosition))), slotService.resolveScheduleScope(scheduleId).teamId(), 0L)));
        assertThat(slotRepository.count()).isEqualTo(before);
    }

    @Test
    @DisplayName("更新: 他チームのポジション ID への変更は 404 SHIFT_004")
    void 更新は他チームのポジションを拒否() {
        UpdateShiftSlotRequest req = new UpdateShiftSlotRequest(null, null, null, foreignPosition, null, null, null);

        assertPositionNotFound(catchThrowable(() -> slotService.updateSlot(slotId, req, 1L, ids -> { }, slotService.resolveSlotTeamId(slotId), 0L)));
    }

    @Test
    @DisplayName("読み取り: 既存の越境参照は一覧・一括作成の応答ともポジション名なし（他チームの名前を返さない）")
    void 読み取りは越境参照を名前なしにする() {
        Long foreignSlot = slotRepository.save(ShiftSlotEntity.builder().scheduleId(scheduleId).slotDate(DATE)
                .startTime(LocalTime.of(13, 0)).endTime(LocalTime.of(14, 0)).positionId(foreignPosition)
                .requiredCount(1).build()).getId();
        em.flush();
        em.clear();

        List<ShiftSlotResponse> slots = slotService.listSlots(scheduleId, true);

        assertThat(slots).filteredOn(s -> s.getId().equals(foreignSlot))
                .singleElement().satisfies(s -> assertThat(s.getPosition().positionName()).isNull());
        assertThat(slots).filteredOn(s -> s.getId().equals(slotId))
                .singleElement().satisfies(s -> assertThat(s.getPosition().positionName())
                        .isEqualTo("自チームのポジション"));
    }
}
