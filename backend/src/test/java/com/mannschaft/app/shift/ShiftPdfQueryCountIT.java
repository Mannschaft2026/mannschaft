package com.mannschaft.app.shift;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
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
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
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
    @Autowired
    private UserRepository userRepository;

    @PersistenceContext
    private EntityManager em;

    private Long teamId;
    private Long adminId;

    @Test
    @DisplayName("AC-20: 枠 1 件と、異なるポジション・担当者を持つ枠 6 件で、PDF 生成全体の SQL 本数が同じ")
    void 枠数に依らず同じSQL本数() throws Exception {
        setUpTeamAndAdmin();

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

    @Test
    @DisplayName("越境: 他チームのポジションを参照する既存枠は役割「未設定」で、他チームのポジション名は PDF に出ない。SQL 本数も一定")
    void 他チームのポジション名は出さない() throws Exception {
        setUpTeamAndAdmin();
        Long otherTeamId = TeamOrgFixtureHelper.insertTeam(em, "PDFQ 他チーム", "pdfq-o-" + System.nanoTime());
        Long foreignPosition = positionRepository.save(ShiftPositionEntity.builder()
                .teamId(otherTeamId).name("他チーム秘密ポジション").displayOrder(1).build()).getId();
        Long single = schedule("PDFQ 越境1件", 1);
        Long many = schedule("PDFQ 越境6件", 6);
        // 既存データとして、他チームのポジションを指す枠を紛れ込ませる（書き込み側の検証が無かった時代の行を想定）
        for (Long scheduleId : List.of(single, many)) {
            slotRepository.save(ShiftSlotEntity.builder().scheduleId(scheduleId)
                    .slotDate(LocalDate.of(2026, 10, 2)).startTime(LocalTime.of(10, 0)).endTime(LocalTime.of(11, 0))
                    .positionId(foreignPosition).requiredCount(1).build());
        }
        em.flush();

        assertThat(measure(many)).as("越境参照を含んでも枠数に依らず SQL 本数は同じ").isEqualTo(measure(single));
        try (PDDocument document = Loader.loadPDF(facade.generateTeamPdf(many, adminId))) {
            String text = new PDFTextStripper().getText(document).replaceAll("\\s+", " ");
            assertThat(text).doesNotContain("他チーム秘密ポジション").contains("10:00 11:00 未設定");
        }
    }

    @Test
    @DisplayName("AC-15: 実 DB の論理削除済みユーザー（退会者）を担当にした枠は「退会したユーザー」で、旧氏名・ID は PDF に出ない")
    void 論理削除済みユーザーは退会したユーザー() throws Exception {
        setUpTeamAndAdmin();
        Long scheduleId = scheduleRepository.save(ShiftScheduleEntity.builder()
                .teamId(teamId).title("PDFQ 退会者").periodType(ShiftPeriodType.WEEKLY)
                .startDate(LocalDate.of(2026, 10, 1)).endDate(LocalDate.of(2026, 10, 7))
                .status(ShiftScheduleStatus.PUBLISHED).publishedAt(LocalDateTime.of(2026, 9, 25, 9, 0))
                .createdBy(adminId).build()).getId();
        UserEntity active = newUser("現役", "太郎");
        UserEntity withdrawn = newUser("退会済", "花子");
        slotRepository.save(ShiftSlotEntity.builder().scheduleId(scheduleId)
                .slotDate(LocalDate.of(2026, 10, 2)).startTime(LocalTime.of(9, 0)).endTime(LocalTime.of(10, 0))
                .requiredCount(2)
                .assignedUserIds("[" + active.getId() + "," + withdrawn.getId() + "]").build());
        withdrawn.softDelete();
        userRepository.saveAndFlush(withdrawn);
        em.clear();

        try (PDDocument document = Loader.loadPDF(facade.generateTeamPdf(scheduleId, adminId))) {
            String text = new PDFTextStripper().getText(document).replaceAll("\\s+", " ");
            assertThat(text).contains("現役 太郎").contains("退会したユーザー")
                    .doesNotContain("退会済").doesNotContain("花子");
        }
    }

    private void setUpTeamAndAdmin() {
        teamId = TeamOrgFixtureHelper.insertTeam(em, "PDFQ チーム", "pdfq-" + System.nanoTime());
        adminId = newUser("管理", "者").getId();
        MembershipTestHelper.insertMembership(em, adminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamId, null);
    }

    private UserEntity newUser(String lastName, String firstName) {
        return userRepository.saveAndFlush(UserEntity.builder()
                .email("pdfq-" + java.util.UUID.randomUUID() + "@example.com")
                .lastName(lastName).firstName(firstName).displayName("PDFQ ニックネーム")
                .status(UserEntity.UserStatus.ACTIVE).isSearchable(false)
                .locale("ja").timezone("Asia/Tokyo").build());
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
            Long u1 = newUser("姓" + i, "名" + i).getId();
            Long u2 = newUser("副" + i, "員" + i).getId();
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
}
