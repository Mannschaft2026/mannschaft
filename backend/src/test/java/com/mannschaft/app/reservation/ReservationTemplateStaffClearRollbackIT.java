package com.mannschaft.app.reservation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.reservation.entity.ReservationSlotTemplateEntity;
import com.mannschaft.app.reservation.repository.ReservationSlotTemplateRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

/**
 * CMP-261216-1048 PR-2 AC2-6: テンプレの更新で担当を外した（clearStaffUserId）・変えたあとに、後続の重複検証（007）で
 * 失敗すると、担当の変更も含めて行がロールバックされることを確かめる（実 MySQL + 実 Spring MVC）。
 *
 * <p>テストのトランザクションに更新を参加させると、失敗した更新の途中の変更が同じ永続化コンテキストに残って
 * 本番の「トランザクションごと戻る」を再現できない。そこで本クラスはテストのトランザクションを張らず、
 * 下準備をコミットしてから API を呼び、DB に確定した値を読む。作った行は後始末で消す（テストで作ったデータに限る）。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261216-1048 PR-2 テンプレの担当の変更・解除は、重複 007 で失敗するとロールバックされる")
class ReservationTemplateStaffClearRollbackIT extends AbstractMySqlIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private ReservationSlotTemplateRepository templateRepository;
    @Autowired private PlatformTransactionManager transactionManager;

    @PersistenceContext private EntityManager em;

    private TransactionTemplate tx;
    private Long teamId;
    private Long operator;
    private Long otherAdmin;
    private UUID target;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        tx.executeWithoutResult(s -> {
            em.createNativeQuery("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                            + "created_at, updated_at) VALUES (:name, 'PUBLIC', 1, 0, 0, :slug, NOW(), NOW())")
                    .setParameter("name", "RSVROLLBACK " + suffix).setParameter("slug", "rr-" + suffix).executeUpdate();
            teamId = ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                    .setParameter("name", "RSVROLLBACK " + suffix).getSingleResult()).longValue();
            operator = insertUser("rsvrollback-op-" + suffix);
            MembershipTestHelper.insertMembership(em, operator, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, operator, "ADMIN", teamId, null);
            otherAdmin = insertUser("rsvrollback-admin-" + suffix);
            MembershipTestHelper.insertMembership(em, otherAdmin, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, otherAdmin, "ADMIN", teamId, null);
            em.createNativeQuery("INSERT INTO reservation_lines (team_id, name, display_order, is_active, "
                            + "created_at, updated_at) VALUES (:tid, 'RSVROLLBACK line', 1, 1, NOW(), NOW())")
                    .setParameter("tid", teamId).executeUpdate();
            Long lineId = ((Number) em.createNativeQuery("SELECT MAX(id) FROM reservation_lines WHERE team_id = :tid")
                    .setParameter("tid", teamId).getSingleResult()).longValue();
            templateRepository.save(template(lineId, LocalTime.of(10, 0), LocalTime.of(11, 0)));
            target = templateRepository.save(template(lineId, LocalTime.of(14, 0), LocalTime.of(15, 0))).getId();
        });
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(operator.toString(), null, List.of()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        tx.executeWithoutResult(s -> {
            em.createNativeQuery("DELETE FROM reservation_slots WHERE team_id = :tid")
                    .setParameter("tid", teamId).executeUpdate();
            em.createNativeQuery("DELETE FROM reservation_slot_templates WHERE team_id = :tid")
                    .setParameter("tid", teamId).executeUpdate();
            em.createNativeQuery("DELETE FROM reservation_lines WHERE team_id = :tid")
                    .setParameter("tid", teamId).executeUpdate();
            for (Long userId : List.of(operator, otherAdmin)) {
                em.createNativeQuery("DELETE FROM user_roles WHERE user_id = :uid")
                        .setParameter("uid", userId).executeUpdate();
                em.createNativeQuery("DELETE FROM memberships WHERE user_id = :uid")
                        .setParameter("uid", userId).executeUpdate();
                em.createNativeQuery("DELETE FROM users WHERE id = :uid")
                        .setParameter("uid", userId).executeUpdate();
            }
            em.createNativeQuery("DELETE FROM teams WHERE id = :tid").setParameter("tid", teamId).executeUpdate();
        });
    }

    @Test
    @DisplayName("clearStaffUserId=true で外したあとに重複 007 で失敗すると、担当は外れずに残る")
    void clearThenOverlap_rollsBack() throws Exception {
        Map<String, Object> req = overlapping();
        req.put("clearStaffUserId", true);
        expectOverlapAndUnchanged(req, "clear");
    }

    @Test
    @DisplayName("担当者になれる人へ変えたあとに重複 007 で失敗すると、担当は元のまま残る")
    void changeThenOverlap_rollsBack() throws Exception {
        Map<String, Object> req = overlapping();
        req.put("staffUserId", otherAdmin);
        expectOverlapAndUnchanged(req, "変更");
    }

    private void expectOverlapAndUnchanged(Map<String, Object> req, String label) throws Exception {
        MvcResult result = mockMvc.perform(patch("/api/v1/teams/{teamId}/reservation-slot-templates/{id}", teamId, target)
                .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(req))).andReturn();
        String body = result.getResponse().getContentAsString();
        assertThat(result.getResponse().getStatus()).as("%s: %s", label, body).isEqualTo(400);
        assertThat((String) JsonPath.read(body, "$.error.code")).as(label).isEqualTo("RESERVATION_007");
        ReservationSlotTemplateEntity after = tx.execute(s -> templateRepository.findById(target).orElseThrow());
        assertThat(after.getStaffUserId()).as("%s: 担当がロールバックされる", label).isEqualTo(operator);
        assertThat(after.getStartTime()).as("%s: 時刻もロールバックされる", label).isEqualTo(LocalTime.of(14, 0));
        assertThat(after.getTitle()).as("%s: タイトルもロールバックされる", label).isEqualTo("RSVROLLBACK");
    }

    private static Map<String, Object> overlapping() {
        Map<String, Object> req = new HashMap<>();
        req.put("title", "RSVROLLBACK 更新後");
        req.put("startTime", "10:30");
        req.put("endTime", "11:30");
        return req;
    }

    private ReservationSlotTemplateEntity template(Long lineId, LocalTime start, LocalTime end) {
        return ReservationSlotTemplateEntity.builder()
                .teamId(teamId)
                .lineId(lineId)
                .dayOfWeek(ReservationDayOfWeek.MON)
                .startTime(start)
                .endTime(end)
                .staffUserId(operator)
                .title("RSVROLLBACK")
                .createdBy(operator)
                .build();
    }

    private Long insertUser(String key) {
        String email = key + "@example.com";
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, 'RSVROLLBACK', 'テスト', 'RSVROLLBACK テスト', 'ACTIVE', "
                                + "1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, "
                                + "NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }
}
