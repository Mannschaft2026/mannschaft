package com.mannschaft.app.shift;

import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.shift.entity.ShiftPositionEntity;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.repository.ShiftPositionRepository;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.shift.service.ShiftPdfFacade;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * シフト表 PDF 生成の SQL 本数固定（CMP-261005-2105 ⑦ AC-20）。
 *
 * <p>是正前は {@code ShiftSlotService#toSlotResponse} が枠ごとに {@code positionRepository.findById} を呼び、
 * 氏名も枠・担当者ごとに引く余地があった。ポジション名・氏名は一括取得にし、
 * 「枠 1 件」と「異なるポジション・異なる担当者を持つ枠 6 件」で PDF 生成全体（認可＋tx 本体）の SQL 本数が同じになることを固定する。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("シフト表 PDF 生成の SQL 本数（N+1 解消）")
class ShiftPdfQueryCountIT extends AbstractMySqlIntegrationTest {

    @Autowired
    private ShiftPdfFacade facade;
    @Autowired
    private ShiftScheduleRepository scheduleRepository;
    @Autowired
    private ShiftSlotRepository slotRepository;
    @Autowired
    private ShiftPositionRepository positionRepository;

    @PersistenceContext
    private EntityManager em;

    private Long teamId;
    private Long adminId;

    @Test
    @DisplayName("AC-20: 枠 1 件と、異なるポジション・担当者を持つ枠 6 件で、PDF 生成全体の SQL 本数が同じ")
    void 枠数に依らず同じSQL本数() throws Exception {
        teamId = insertTeam("PDFQ チーム");
        adminId = insertUser("pdfq-admin@example.com");
        MembershipTestHelper.insertMembership(em, adminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamId, null);

        Long single = schedule("PDFQ 枠1件", 1);
        Long many = schedule("PDFQ 枠6件", 6);

        long singleCount = measure(single);
        long manyCount = measure(many);

        assertThat(singleCount).as("SQL 記録が有効であること").isPositive();
        assertThat(manyCount).as("枠 6 件（異なるポジション・担当者）の SQL 本数は枠 1 件と同じ").isEqualTo(singleCount);

        // 内容も正しい（一括取得した氏名・ポジション名が PDF に出る）
        try (PDDocument document = Loader.loadPDF(facade.generateTeamPdf(many, adminId))) {
            String text = new PDFTextStripper().getText(document).replaceAll("\\s+", " ");
            assertThat(text).contains("PDFQ チーム").contains("ポジション5").contains("姓5 名5").contains("姓6 名6");
        }
    }

    private long measure(Long scheduleId) {
        facade.generateTeamPdf(scheduleId, adminId); // 初回コスト（テンプレート・フォント・メタデータ）を外す
        em.flush();
        em.clear();
        SqlIntentCounter.reset();
        try (SqlIntentCounter.CurrentThreadCapture capture = SqlIntentCounter.captureCurrentThread()) {
            facade.generateTeamPdf(scheduleId, adminId);
            return capture.totalCount();
        }
    }

    private Long schedule(String title, int slotCount) {
        Long scheduleId = scheduleRepository.save(ShiftScheduleEntity.builder()
                .teamId(teamId)
                .title(title)
                .periodType(ShiftPeriodType.WEEKLY)
                .startDate(LocalDate.of(2026, 10, 1))
                .endDate(LocalDate.of(2026, 10, 7))
                .status(ShiftScheduleStatus.PUBLISHED)
                .publishedAt(LocalDateTime.of(2026, 9, 25, 9, 0))
                .createdBy(adminId)
                .build()).getId();
        List<Long> userIds = new ArrayList<>();
        for (int i = 1; i <= slotCount; i++) {
            Long positionId = positionRepository.save(ShiftPositionEntity.builder()
                    .teamId(teamId).name("ポジション" + i).displayOrder(i).build()).getId();
            Long u1 = insertUser("pdfq-" + title.hashCode() + "-" + i + "a@example.com", "姓" + i, "名" + i);
            Long u2 = insertUser("pdfq-" + title.hashCode() + "-" + i + "b@example.com", "副" + i, "員" + i);
            userIds.add(u1);
            slotRepository.save(ShiftSlotEntity.builder()
                    .scheduleId(scheduleId)
                    .slotDate(LocalDate.of(2026, 10, 1).plusDays(i % 7))
                    .startTime(LocalTime.of(9, 0))
                    .endTime(LocalTime.of(17, 0))
                    .positionId(positionId)
                    .requiredCount(2)
                    .assignedUserIds("[" + u1 + "," + u2 + "]")
                    .build());
        }
        em.flush();
        return scheduleId;
    }

    private Long insertUser(String email) {
        return insertUser(email, "PDFQ", "テスト");
    }

    private Long insertUser(String email, String lastName, String firstName) {
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, :ln, :fn, 'PDFQ ニックネーム', 'ACTIVE', "
                                + "1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, "
                                + "NOW(), NOW())")
                .setParameter("email", email)
                .setParameter("ln", lastName)
                .setParameter("fn", firstName)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM users WHERE email = :email")
                .setParameter("email", email)
                .getSingleResult()).longValue();
    }

    private Long insertTeam(String name) {
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) "
                                + "VALUES (:name, 'PUBLIC', 1, 0, 0, "
                                + "CONCAT('pq-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }
}
