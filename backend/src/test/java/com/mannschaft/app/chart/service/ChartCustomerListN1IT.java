package com.mannschaft.app.chart.service;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.chart.dto.ChartRecordSummaryResponse;
import com.mannschaft.app.chart.entity.ChartPhotoEntity;
import com.mannschaft.app.chart.entity.ChartRecordEntity;
import com.mannschaft.app.chart.repository.ChartPhotoRepository;
import com.mannschaft.app.chart.repository.ChartRecordRepository;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.team.entity.TeamEntity;
import com.mannschaft.app.team.repository.TeamRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.Locale;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** 顧客別カルテ一覧の写真件数を、実認可と実 MySQL で検証する。 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class ChartCustomerListN1IT extends AbstractMySqlIntegrationTest {

    @Autowired private ChartRecordService service;
    @Autowired private ChartRecordRepository records;
    @Autowired private ChartPhotoRepository photos;
    @Autowired private UserRepository users;
    @Autowired private TeamRepository teams;
    @PersistenceContext private EntityManager em;

    private Long user(String label) {
        return users.save(UserEntity.builder().email("chart-n1-" + UUID.randomUUID() + "@example.com")
                .lastName(label).firstName("試験").displayName(label).isSearchable(false)
                .status(UserEntity.UserStatus.ACTIVE).locale("ja").timezone("Asia/Tokyo").build()).getId();
    }

    private void seed(Long teamId, Long customerId, int count) {
        for (int i = 0; i < count; i++) {
            ChartRecordEntity record = records.save(ChartRecordEntity.builder()
                    .teamId(teamId).customerUserId(customerId)
                    .visitDate(LocalDate.of(2026, 1, 1).plusDays(i)).build());
            if (i % 2 == 0) {
                for (int p = 0; p < 3; p++) {
                    photos.save(ChartPhotoEntity.builder().chartRecordId(record.getId())
                            .photoType("BEFORE").s3Key("test/" + UUID.randomUUID())
                            .originalFilename("f.jpg").fileSizeBytes(1).contentType("image/jpeg")
                            .isSharedToCustomer(p < 2).sortOrder(p).build());
                }
            }
        }
        em.flush();
        em.clear();
    }

    private record Measured(Page<ChartRecordSummaryResponse> page, long photoSelects, int totalSql) { }

    private Measured measure(Long teamId, Long customerId, Long actorId, PageRequest request) {
        em.flush();
        em.clear();
        try (var capture = SqlIntentCounter.captureCurrentThread()) {
            Page<ChartRecordSummaryResponse> page = service.listCustomerCharts(teamId, customerId, actorId, request);
            long photoSelects = capture.capturedSqls().stream()
                    .map(sql -> sql.toLowerCase(Locale.ROOT).stripLeading())
                    .filter(sql -> sql.startsWith("select") && sql.contains("chart_photos"))
                    .count();
            return new Measured(page, photoSelects, capture.totalCount());
        }
    }

    @Test
    @DisplayName("顧客別一覧の写真取得はページ件数に比例せず、非共有写真も数える")
    void customerPhotoCountsAreBatchedAndPaginationIsPreserved() {
        Long actor = user("管理者");
        Long smallCustomer = user("顧客1");
        Long largeCustomer = user("顧客20");
        Long emptyCustomer = user("顧客0");
        TeamEntity team = teams.save(TeamEntity.builder().slug("chartn1-" + UUID.randomUUID().toString().substring(0, 8))
                .name("カルテ試験チーム").visibility(TeamEntity.Visibility.PUBLIC).supporterEnabled(false).build());
        MembershipTestHelper.insertMembership(em, actor, ScopeType.TEAM, team.getId(), RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, actor, "ADMIN", team.getId(), null);
        seed(team.getId(), smallCustomer, 1);
        seed(team.getId(), largeCustomer, 20);

        // 共通認可の初期化等を測定外にし、キャプチャできていることも各測定で確認する。
        service.listCustomerCharts(team.getId(), smallCustomer, actor, PageRequest.of(0, 50));
        Measured small = measure(team.getId(), smallCustomer, actor, PageRequest.of(0, 50));
        Measured large = measure(team.getId(), largeCustomer, actor, PageRequest.of(0, 50));
        Measured empty = measure(team.getId(), emptyCustomer, actor, PageRequest.of(0, 50));
        Measured secondPage = measure(team.getId(), largeCustomer, actor, PageRequest.of(1, 5));

        assertThat(small.totalSql()).as("SQL計測が有効").isPositive();
        assertThat(large.totalSql()).as("SQL計測が有効").isPositive();
        assertThat(small.page().getContent()).hasSize(1);
        assertThat(small.page().getContent().get(0).getPhotoCount()).isEqualTo(3);
        assertThat(large.page().getTotalElements()).isEqualTo(20);
        assertThat(large.page().getContent()).hasSize(20);
        assertThat(large.page().getContent().get(0).getPhotoCount()).isZero();
        assertThat(large.page().getContent().get(1).getPhotoCount()).isEqualTo(3);
        assertThat(empty.page().getContent()).isEmpty();
        assertThat(empty.photoSelects()).as("空ページでは写真SQLを発行しない").isZero();
        assertThat(secondPage.page().getTotalElements()).isEqualTo(20);
        assertThat(secondPage.page().getContent()).hasSize(5);
        assertThat(secondPage.page().getContent().get(0).getId())
                .isEqualTo(large.page().getContent().get(5).getId());
        assertThat(secondPage.page().getContent().get(0).getPhotoCount()).isEqualTo(3);
        System.out.printf("顧客別写真SELECT: 1件=%d 20件=%d 空=%d%n",
                small.photoSelects(), large.photoSelects(), empty.photoSelects());
        assertThat(small.photoSelects()).as("1件の写真SQL").isEqualTo(1);
        assertThat(large.photoSelects()).as("20件でも写真SQLは1回").isEqualTo(1);
    }
}
