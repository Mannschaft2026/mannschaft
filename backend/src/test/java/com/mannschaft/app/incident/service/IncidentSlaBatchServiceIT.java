package com.mannschaft.app.incident.service;

import com.mannschaft.app.incident.IncidentStatus;
import com.mannschaft.app.incident.entity.IncidentEntity;
import com.mannschaft.app.incident.repository.IncidentRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SLA 超過チェックバッチが、期限切れのインシデントを状態ごとに正しく検出するかの検証（F07.6 §3・§5）。
 *
 * <p>検出の SQL は JdbcTemplate の直書きのため、実 MySQL でバッチを動かして確かめる。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("インシデント SLA 超過チェックバッチ — 状態ごとの検出対象")
class IncidentSlaBatchServiceIT extends AbstractMySqlIntegrationTest {

    @Autowired
    private IncidentSlaBatchService batchService;

    @Autowired
    private IncidentRepository incidentRepository;

    @PersistenceContext
    private EntityManager em;

    private Long reporterId;

    @BeforeEach
    void setUp() {
        reporterId = insertUser("incident-sla-reporter@example.com");
    }

    @ParameterizedTest(name = "{0} → 超過フラグ {1}")
    @CsvSource({
            "REPORTED, true",
            "ACKNOWLEDGED, true",
            "IN_PROGRESS, true",
            "REOPENED, true",
            "RESOLVED, false",
            "CONFIRMED, false",
            "CLOSED, false"
    })
    @DisplayName("期限切れは、解決済み・確認済み・クローズ以外の状態なら超過として検出される")
    void 期限切れの検出は状態で決まる(IncidentStatus status, boolean breached) {
        Long overdueId = saveIncident(status, LocalDateTime.now().minusDays(2));
        Long withinDeadlineId = saveIncident(status, LocalDateTime.now().plusDays(2));

        batchService.runSlaCheck();
        em.flush();
        em.clear();

        assertThat(incidentRepository.findById(overdueId).orElseThrow().getIsSlaBreached()).isEqualTo(breached);
        assertThat(incidentRepository.findById(withinDeadlineId).orElseThrow().getIsSlaBreached()).isFalse();
    }

    private Long saveIncident(IncidentStatus status, LocalDateTime slaDeadline) {
        return incidentRepository.saveAndFlush(IncidentEntity.builder()
                .scopeType("TEAM").scopeId(100L).title("SLA 検証").status(status.name()).priority("MEDIUM")
                .slaDeadline(slaDeadline).isSlaBreached(false).reportedBy(reporterId).build()).getId();
    }

    private Long insertUser(String email) {
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery("INSERT INTO users (email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                        + "is_searchable, handle_searchable, contact_approval_required, online_visibility, "
                        + "dm_receive_from, encryption_key_version, locale, timezone, reporting_restricted, "
                        + "follow_list_visibility, care_notification_enabled, offline_only, created_at, updated_at) "
                        + "VALUES (:email, :emailLookup, 'IT', 'User', 'IT User', 'ACTIVE', 1, 1, 1, 'NOBODY', 'ANYONE', "
                        + "1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }
}
