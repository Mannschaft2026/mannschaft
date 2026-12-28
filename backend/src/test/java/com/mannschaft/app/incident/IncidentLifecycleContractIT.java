package com.mannschaft.app.incident;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.RoleSeedSupport;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * インシデントのステータス遷移・変更コメント・履歴・表示用カテゴリ項目の API 契約テスト（F07.6）。
 *
 * <p>実 MySQL と実認可で確かめる。保存した値は応答だけでなく DB から読み直す。認可の枠組み（越境 404・非所属 403）の
 * 契約は {@link IncidentScopeContractIT} が正本で、ここでは遷移・役割の判定と、画面に渡す
 * {@code allowedTransitions} / {@code canEdit} が実際の更新結果と一致することを固定する。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("インシデントのライフサイクル API 契約テスト")
class IncidentLifecycleContractIT extends AbstractMySqlIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @PersistenceContext
    private EntityManager em;

    private Long teamId;
    private Long adminId;
    private Long reporterId;
    private Long assigneeId;
    private Long unrelatedId;
    private Long supporterId;
    private Long otherTeamAdminId;
    private Long systemAdminId;

    @BeforeEach
    void setUp() {
        RoleSeedSupport.ensureCanonical(em, "ADMIN");
        RoleSeedSupport.ensureCanonical(em, "SYSTEM_ADMIN");
        teamId = insertTeam("INCライフサイクルA");
        Long otherTeamId = insertTeam("INCライフサイクルB");
        adminId = insertMember("inc-life-admin@example.com", teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamId, null);
        reporterId = insertMember("inc-life-reporter@example.com", teamId, RoleKind.MEMBER);
        assigneeId = insertMember("inc-life-assignee@example.com", teamId, RoleKind.MEMBER);
        unrelatedId = insertMember("inc-life-unrelated@example.com", teamId, RoleKind.MEMBER);
        supporterId = insertMember("inc-life-supporter@example.com", teamId, RoleKind.SUPPORTER);
        otherTeamAdminId = insertMember("inc-life-other-admin@example.com", otherTeamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, otherTeamAdminId, "ADMIN", otherTeamId, null);
        systemAdminId = insertUser("inc-life-sysadmin@example.com");
        MembershipTestHelper.insertUserRole(em, systemAdminId, "SYSTEM_ADMIN", null, null);
        em.flush();
        em.clear();
    }

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    @Nested
    @DisplayName("ステータス遷移と役割")
    class Transitions {

        @Test
        @DisplayName("報告から確認・クローズまで、役割どおりに一周できる")
        void 役割どおりに一周できる() throws Exception {
            Long id = insertAssignedIncident("REPORTED");
            changeStatus(adminId, id, "ACKNOWLEDGED", null).andExpect(status().isOk());
            changeStatus(assigneeId, id, "IN_PROGRESS", null).andExpect(status().isOk());
            changeStatus(assigneeId, id, "RESOLVED", null).andExpect(status().isOk());
            changeStatus(reporterId, id, "REOPENED", "まだ直っていません").andExpect(status().isOk());
            changeStatus(assigneeId, id, "IN_PROGRESS", null).andExpect(status().isOk());
            changeStatus(adminId, id, "RESOLVED", null).andExpect(status().isOk());
            changeStatus(reporterId, id, "CONFIRMED", null).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.status").value("CONFIRMED"))
                    .andExpect(jsonPath("$.data.allowedTransitions", empty()));
            changeStatus(adminId, id, "CLOSED", null).andExpect(status().isOk());
            assertThat(storedStatus(id)).isEqualTo("CLOSED");
        }

        @Test
        @DisplayName("全ての状態・役割・遷移先で、allowedTransitions と実際の変更結果が一致する")
        void allowedTransitionsと変更結果が一致する() throws Exception {
            Map<String, Long> actors = new LinkedHashMap<>();
            actors.put("管理者", adminId);
            actors.put("担当者", assigneeId);
            actors.put("報告者", reporterId);
            for (IncidentStatus from : IncidentStatus.values()) {
                for (Map.Entry<String, Long> actor : actors.entrySet()) {
                    assertAllowedTransitionsMatch(actor.getKey(), actor.getValue(), reporterId, from);
                }
                assertAllowedTransitionsMatch("報告者兼管理者", adminId, adminId, from);
                assertAllowedTransitionsMatch("報告者兼担当者", assigneeId, assigneeId, from);
            }
        }

        private void assertAllowedTransitionsMatch(String label, Long actorId, Long reportedBy, IncidentStatus from)
                throws Exception {
            Long shown = insertIncident(reportedBy, from.name());
            insertAssignment(shown, assigneeId);
            List<String> allowed = new ArrayList<>();
            detail(actorId, shown).path("allowedTransitions").forEach(node -> allowed.add(node.asText()));
            List<String> accepted = new ArrayList<>();
            for (IncidentStatus to : IncidentStatus.values()) {
                Long id = insertIncident(reportedBy, from.name());
                insertAssignment(id, assigneeId);
                int code = changeStatus(actorId, id, to.name(), "理由").andReturn().getResponse().getStatus();
                assertThat(code).as("%s: %s -> %s", label, from, to).isIn(200, 403, 409);
                if (code == 200) {
                    accepted.add(to.name());
                }
                assertThat(storedStatus(id)).isEqualTo(code == 200 ? to.name() : from.name());
            }
            assertThat(accepted).as("%s が %s から変更できた遷移", label, from).isEqualTo(allowed);
        }

        @Test
        @DisplayName("遷移表にはあるが役割が足りない変更は 403")
        void 役割が足りない変更は403() throws Exception {
            assertForbidden(changeStatus(assigneeId, insertAssignedIncident("REPORTED"), "ACKNOWLEDGED", null));
            assertForbidden(changeStatus(reporterId, insertAssignedIncident("REPORTED"), "ACKNOWLEDGED", null));
            assertForbidden(changeStatus(reporterId, insertAssignedIncident("ACKNOWLEDGED"), "IN_PROGRESS", null));
            assertForbidden(changeStatus(adminId, insertAssignedIncident("RESOLVED"), "CONFIRMED", null));
            assertForbidden(changeStatus(adminId, insertAssignedIncident("RESOLVED"), "REOPENED", "理由"));
            assertForbidden(changeStatus(assigneeId, insertAssignedIncident("CONFIRMED"), "CLOSED", null));
        }

        @Test
        @DisplayName("未知の値・遷移表に無い遷移・同じ状態・CLOSED からの変更は 409")
        void 遷移表に無い変更は409() throws Exception {
            assertConflict(changeStatus(adminId, insertAssignedIncident("REPORTED"), "OPEN", null));
            assertConflict(changeStatus(adminId, insertAssignedIncident("REPORTED"), "", null));
            assertConflict(changeStatus(assigneeId, insertAssignedIncident("REPORTED"), "IN_PROGRESS", null));
            assertConflict(changeStatus(adminId, insertAssignedIncident("REPORTED"), "REPORTED", null));
            assertConflict(changeStatus(adminId, insertAssignedIncident("CLOSED"), "CLOSED", null));
            assertConflict(changeStatus(adminId, insertAssignedIncident("CLOSED"), "REOPENED", "理由"));
        }

        @Test
        @DisplayName("無関係なメンバーは、未知の値や遷移表に無い遷移でも 403（409 より先に判定する）")
        void 無関係なメンバーは常に403() throws Exception {
            Long id = insertAssignedIncident("REPORTED");
            assertForbidden(changeStatus(unrelatedId, id, "ACKNOWLEDGED", null));
            assertForbidden(changeStatus(unrelatedId, id, "OPEN", null));
            assertForbidden(changeStatus(unrelatedId, id, "REPORTED", null));
        }

        @Test
        @DisplayName("SUPPORTER は報告者・担当者であっても変更できない")
        void サポーターは変更できない() throws Exception {
            Long reported = insertIncident(supporterId, "RESOLVED");
            assertForbidden(changeStatus(supporterId, reported, "CONFIRMED", null));
            Long assigned = insertIncident(reporterId, "ACKNOWLEDGED");
            insertAssignment(assigned, supporterId);
            assertForbidden(changeStatus(supporterId, assigned, "IN_PROGRESS", null));
            assertThat(storedStatus(reported)).isEqualTo("RESOLVED");
            assertThat(storedStatus(assigned)).isEqualTo("ACKNOWLEDGED");
        }

        @Test
        @DisplayName("他チームの管理者・所属していない SYSTEM_ADMIN・不在 ID は 404")
        void 越境は404() throws Exception {
            Long id = insertAssignedIncident("REPORTED");
            assertConcealed(changeStatus(otherTeamAdminId, id, "ACKNOWLEDGED", null));
            assertConcealed(changeStatus(systemAdminId, id, "ACKNOWLEDGED", null));
            assertConcealed(changeStatus(otherTeamAdminId, id, "OPEN", null));
            assertConcealed(changeStatus(adminId, 999_999_999L, "ACKNOWLEDGED", null));
        }

        @Test
        @DisplayName("status の指定が無い変更は 400")
        void statusなしは400() throws Exception {
            changeStatus(adminId, insertAssignedIncident("REPORTED"), null, null).andExpect(status().isBadRequest());
        }
    }

    @Nested
    @DisplayName("変更コメントと履歴")
    class CommentsAndHistory {

        @Test
        @DisplayName("コメントは履歴に保存され、空白だけのコメントは null になる")
        void コメントが履歴に保存される() throws Exception {
            Long id = insertAssignedIncident("REPORTED");
            changeStatus(adminId, id, "ACKNOWLEDGED", "業者に連絡しました").andExpect(status().isOk());
            changeStatus(assigneeId, id, "IN_PROGRESS", " 　\n").andExpect(status().isOk());
            em.flush();
            em.clear();

            @SuppressWarnings("unchecked")
            List<Object[]> rows = em.createNativeQuery(
                            "SELECT from_status, to_status, changed_by, comment FROM incident_status_histories "
                                    + "WHERE incident_id = :id ORDER BY id")
                    .setParameter("id", id).getResultList();
            assertThat(rows).hasSize(2);
            assertThat(rows.get(0)[0]).isEqualTo("REPORTED");
            assertThat(rows.get(0)[1]).isEqualTo("ACKNOWLEDGED");
            assertThat(((Number) rows.get(0)[2]).longValue()).isEqualTo(adminId);
            assertThat(rows.get(0)[3]).isEqualTo("業者に連絡しました");
            assertThat(rows.get(1)[3]).isNull();
        }

        @Test
        @DisplayName("コメントは 500 文字まで保存でき、501 文字は 400 で何も変わらない")
        void コメントは500文字まで() throws Exception {
            Long ok = insertAssignedIncident("REPORTED");
            changeStatus(adminId, ok, "ACKNOWLEDGED", "あ".repeat(500)).andExpect(status().isOk());
            Long tooLong = insertAssignedIncident("REPORTED");
            changeStatus(adminId, tooLong, "ACKNOWLEDGED", "あ".repeat(501)).andExpect(status().isBadRequest());
            assertThat(storedStatus(tooLong)).isEqualTo("REPORTED");
            assertThat(historyCount(ok)).isEqualTo(1);
            assertThat(historyCount(tooLong)).isZero();
        }

        @Test
        @DisplayName("再オープンは理由が必須（空白・未指定は 400）。権限の判定が先")
        void 再オープンは理由が必須() throws Exception {
            Long id = insertAssignedIncident("RESOLVED");
            changeStatus(reporterId, id, "REOPENED", null).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("COMMON_001"));
            changeStatus(reporterId, id, "REOPENED", "　 ").andExpect(status().isBadRequest());
            assertForbidden(changeStatus(assigneeId, id, "REOPENED", null));
            assertThat(storedStatus(id)).isEqualTo("RESOLVED");
            assertThat(historyCount(id)).isZero();
        }

        @Test
        @DisplayName("履歴は古い順（同時刻は id 順）で、変更者の表示名とオフセット付き日時を返す")
        void 履歴は古い順で返る() throws Exception {
            Long id = insertAssignedIncident("IN_PROGRESS");
            // 後から入れた行ほど id は大きい。最古の行を最後に入れて、id 順ではなく日時順であることを確かめる
            Long same1 = insertHistory(id, "REPORTED", "ACKNOWLEDGED", adminId, null, "2026-12-01 10:00:00");
            Long same2 = insertHistory(id, "ACKNOWLEDGED", "IN_PROGRESS", assigneeId, "着手", "2026-12-01 10:00:00");
            Long oldest = insertHistory(id, null, "REPORTED", reporterId, null, "2026-12-01 09:00:00");

            for (Long viewer : List.of(adminId, assigneeId, reporterId)) {
                ResultActions result = histories(viewer, id).andExpect(status().isOk())
                        .andExpect(jsonPath("$.data[*].id",
                                contains(oldest.intValue(), same1.intValue(), same2.intValue())))
                        .andExpect(jsonPath("$.data[0].fromStatus", nullValue()))
                        .andExpect(jsonPath("$.data[0].toStatus").value("REPORTED"))
                        .andExpect(jsonPath("$.data[0].comment", nullValue()))
                        .andExpect(jsonPath("$.data[2].comment").value("着手"))
                        .andExpect(jsonPath("$.data[2].user.id").value(assigneeId))
                        .andExpect(jsonPath("$.data[2].user.displayName").value("INC契約 テスト"));
                String createdAt = body(result).path("data").get(0).path("createdAt").asText();
                // DB には UTC の壁時計で入っている。オフセットを含めて同じ瞬間を指すことを確かめる
                assertThat(OffsetDateTime.parse(createdAt).toInstant())
                        .isEqualTo(Instant.parse("2026-12-01T09:00:00Z"));
            }
        }

        @Test
        @DisplayName("状態変更の直後に履歴 API で読み返せる")
        void 変更直後に履歴を読み返せる() throws Exception {
            Long id = insertAssignedIncident("RESOLVED");
            changeStatus(reporterId, id, "REOPENED", "点滅が続いています").andExpect(status().isOk());
            histories(adminId, id).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.length()").value(1))
                    .andExpect(jsonPath("$.data[0].fromStatus").value("RESOLVED"))
                    .andExpect(jsonPath("$.data[0].toStatus").value("REOPENED"))
                    .andExpect(jsonPath("$.data[0].comment").value("点滅が続いています"))
                    .andExpect(jsonPath("$.data[0].user.id").value(reporterId));
        }

        @Test
        @DisplayName("詳細を見られない人には履歴も 404")
        void 詳細を見られない人には404() throws Exception {
            Long id = insertAssignedIncident("REPORTED");
            assertConcealed(histories(unrelatedId, id));
            assertConcealed(histories(otherTeamAdminId, id));
            assertConcealed(histories(adminId, 999_999_999L));
            assertConcealed(histories(supporterId, insertIncident(supporterId, "REPORTED")));
        }
    }

    @Nested
    @DisplayName("allowedTransitions / canEdit と更新")
    class ResponseFlags {

        @Test
        @DisplayName("canEdit は、実際に更新できる管理者・報告者だけ true")
        void canEditは更新可否と一致する() throws Exception {
            Long id = insertAssignedIncident("REPORTED");
            for (Long actor : List.of(adminId, reporterId, assigneeId)) {
                boolean canEdit = detail(actor, id).path("canEdit").booleanValue();
                int code = update(actor, id, Map.of("title", "更新")).andReturn().getResponse().getStatus();
                assertThat(code == 200).as("userId=%s の更新可否", actor).isEqualTo(canEdit);
            }
            assertThat(detail(reporterId, id).path("canEdit").booleanValue()).isTrue();
            assertThat(detail(assigneeId, id).path("canEdit").booleanValue()).isFalse();
        }

        @Test
        @DisplayName("所属していない SYSTEM_ADMIN は部外者と同じく詳細・更新・履歴とも 404（CMP-261225-1240）")
        void 非所属SYSTEM_ADMINは404() throws Exception {
            Long id = insertAssignedIncident("REPORTED");
            authenticate(systemAdminId);
            assertConcealed(mockMvc.perform(get("/api/v1/incidents/{id}", id)));
            assertConcealed(update(systemAdminId, id, Map.of("title", "更新")));
            assertConcealed(histories(systemAdminId, id));
        }

        @Test
        @DisplayName("報告・更新・割当の応答にも、変更後の内容で両項目が入る")
        void 各応答に両項目が入る() throws Exception {
            authenticate(adminId);
            ResultActions reported = mockMvc.perform(post("/api/v1/incidents")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(Map.of(
                            "scopeType", "TEAM", "scopeId", teamId, "title", "新規", "description", "本文"))))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.data.allowedTransitions", contains("ACKNOWLEDGED", "CLOSED")))
                    .andExpect(jsonPath("$.data.canEdit").value(true));
            Long id = body(reported).path("data").path("id").asLong();
            update(adminId, id, Map.of("title", "更新後")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.allowedTransitions", contains("ACKNOWLEDGED", "CLOSED")))
                    .andExpect(jsonPath("$.data.canEdit").value(true));
            authenticate(adminId);
            mockMvc.perform(post("/api/v1/incidents/{id}/assign", id)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    Map.of("assigneeId", assigneeId, "assigneeType", "USER"))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.assignees[*].userId", contains(assigneeId.intValue())))
                    .andExpect(jsonPath("$.data.allowedTransitions", contains("ACKNOWLEDGED", "CLOSED")))
                    .andExpect(jsonPath("$.data.canEdit").value(true));
            changeStatus(adminId, id, "ACKNOWLEDGED", null).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.assignees[*].userId", contains(assigneeId.intValue())))
                    .andExpect(jsonPath("$.data.allowedTransitions", contains("IN_PROGRESS", "CLOSED")))
                    .andExpect(jsonPath("$.data.canEdit").value(true));
        }

        @Test
        @DisplayName("更新の description は空文字で空にでき、未指定なら変わらない")
        void 説明を空にできる() throws Exception {
            Long id = insertAssignedIncident("REPORTED");
            update(reporterId, id, Map.of("title", "説明は据え置き")).andExpect(status().isOk());
            assertThat(storedDescription(id)).isEqualTo("本文");
            update(reporterId, id, Map.of("description", "")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.description").value(""));
            assertThat(storedDescription(id)).isEmpty();
        }

        private String storedDescription(Long id) {
            em.flush();
            em.clear();
            return (String) em.createNativeQuery("SELECT description FROM incidents WHERE id = :id")
                    .setParameter("id", id).getSingleResult();
        }
    }

    @Nested
    @DisplayName("カテゴリの表示用項目")
    class Categories {

        @Test
        @DisplayName("作成した全項目が DB に保存され、一覧で返る")
        void 作成した全項目が往復する() throws Exception {
            Long id = createCategory(categoryBody("漏水", 3)).andExpect(status().isCreated())
                    .andExpect(jsonPath("$.data.description").value("水漏れの報告"))
                    .andExpect(jsonPath("$.data.icon").value("💧"))
                    .andExpect(jsonPath("$.data.color").value("#3B82F6"))
                    .andExpect(jsonPath("$.data.sortOrder").value(3))
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)
                    .transform(this::readId);
            assertThat(storedCategory(id)).containsExactly("漏水", "水漏れの報告", "💧", "#3B82F6", 3, 24, true);
            listCategories(reporterId, null).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[0].description").value("水漏れの報告"))
                    .andExpect(jsonPath("$.data[0].icon").value("💧"))
                    .andExpect(jsonPath("$.data[0].color").value("#3B82F6"))
                    .andExpect(jsonPath("$.data[0].sortOrder").value(3));
        }

        @Test
        @DisplayName("表示用項目を省いた作成は null と表示順 0 になる")
        void 省略時の既定値() throws Exception {
            Long id = createdCategory(minimalBody("最小"));
            assertThat(storedCategory(id)).containsExactly("最小", null, null, null, 0, 72, true);
        }

        @Test
        @DisplayName("更新は名前を含む全項目を保存し、未指定・null は変えず、空文字は消去する")
        void 更新の保存と据え置きと消去() throws Exception {
            Long id = createdCategory(categoryBody("漏水", 3));
            Map<String, Object> all = new HashMap<>();
            all.put("name", "水回り");
            all.put("description", "水回り全般");
            all.put("icon", "🚰");
            all.put("color", "#ef4444");
            all.put("slaHours", 48);
            all.put("isActive", false);
            all.put("sortOrder", 7);
            updateCategory(id, all).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.name").value("水回り"))
                    .andExpect(jsonPath("$.data.sortOrder").value(7));
            assertThat(storedCategory(id)).containsExactly("水回り", "水回り全般", "🚰", "#ef4444", 7, 48, false);

            Map<String, Object> nulls = new HashMap<>();
            for (String key : all.keySet()) {
                nulls.put(key, null);
            }
            updateCategory(id, nulls).andExpect(status().isOk());
            updateCategory(id, Map.of()).andExpect(status().isOk());
            assertThat(storedCategory(id)).containsExactly("水回り", "水回り全般", "🚰", "#ef4444", 7, 48, false);

            updateCategory(id, Map.of("description", "", "icon", "", "color", "")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.color", nullValue()));
            assertThat(storedCategory(id)).containsExactly("水回り", null, null, null, 7, 48, false);
        }

        @Test
        @DisplayName("一覧は表示順の昇順、同じ表示順なら id の昇順")
        void 一覧の並び順() throws Exception {
            createdCategory(categoryBody("三番", 5));
            createdCategory(categoryBody("四番", 5));
            createdCategory(categoryBody("二番", 1));
            createdCategory(minimalBody("一番"));
            listCategories(reporterId, null).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[*].name", contains("一番", "二番", "三番", "四番")));
        }

        @Test
        @DisplayName("無効カテゴリは既定で返らず、管理者だけが includeInactive=true で取得できる")
        void 無効カテゴリの取得() throws Exception {
            Long inactive = createdCategory(categoryBody("無効", 0));
            createdCategory(categoryBody("有効", 1));
            updateCategory(inactive, Map.of("isActive", false)).andExpect(status().isOk());

            listCategories(adminId, null).andExpect(jsonPath("$.data[*].name", contains("有効")));
            listCategories(adminId, false).andExpect(jsonPath("$.data[*].name", contains("有効")));
            listCategories(adminId, true).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[*].name", contains("無効", "有効")))
                    .andExpect(jsonPath("$.data[0].isActive").value(false));
            for (Long rejected : List.of(reporterId, supporterId, otherTeamAdminId, systemAdminId)) {
                assertForbidden(listCategories(rejected, true));
            }
        }

        @Test
        @DisplayName("有効カテゴリが上限 20 件のとき、無効カテゴリを有効に戻せない（作成と同じエラー）")
        void 有効に戻すときも上限を守る() throws Exception {
            Long inactive = createdCategory(minimalBody("休眠"));
            updateCategory(inactive, Map.of("isActive", false)).andExpect(status().isOk());
            Long active = null;
            for (int i = 0; i < 20; i++) {
                active = createdCategory(minimalBody("有効" + i));
            }
            String createError = body(createCategory(minimalBody("21件目"))).path("error").path("code").asText();
            assertThat(createError).isNotEmpty();
            ResultActions rejected = updateCategory(inactive, Map.of("isActive", true, "name", "変わらない"));
            assertThat(rejected.andReturn().getResponse().getStatus()).isGreaterThanOrEqualTo(400);
            rejected.andExpect(jsonPath("$.error.code").value(createError));
            // 既に有効なカテゴリに isActive=true を送るのは件数を増やさないので通る
            updateCategory(active, Map.of("isActive", true)).andExpect(status().isOk());
            // 1 件無効にすれば戻せる
            updateCategory(active, Map.of("isActive", false)).andExpect(status().isOk());
            updateCategory(inactive, Map.of("isActive", true)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.isActive").value(true));
        }

        @Test
        @DisplayName("作成・更新の入力違反は 400、最大長ちょうどは保存できる")
        void 入力検証() throws Exception {
            Long id = createdCategory(minimalBody("検証対象"));
            Map<String, Object> noName = minimalBody("x");
            noName.remove("name");
            createCategory(noName).andExpect(status().isBadRequest());

            Map<String, Object> invalid = new LinkedHashMap<>();
            invalid.put("name", List.of("", "  ", "a".repeat(101)));
            invalid.put("description", List.of("a".repeat(501)));
            invalid.put("icon", List.of("a".repeat(31)));
            invalid.put("color", List.of("#12345", "3B82F6", "#GGGGGG", "#3B82F6A", "red"));
            invalid.put("sortOrder", List.of(-1));
            for (Map.Entry<String, Object> entry : invalid.entrySet()) {
                for (Object value : (List<?>) entry.getValue()) {
                    Map<String, Object> create = minimalBody("検証");
                    create.put(entry.getKey(), value);
                    assertThat(createCategory(create).andReturn().getResponse().getStatus())
                            .as("作成 %s=%s", entry.getKey(), value).isEqualTo(400);
                    assertThat(updateCategory(id, Map.of(entry.getKey(), value)).andReturn().getResponse().getStatus())
                            .as("更新 %s=%s", entry.getKey(), value).isEqualTo(400);
                }
            }
            updateCategory(id, Map.of("name", "n".repeat(100), "description", "d".repeat(500), "icon", "i".repeat(30),
                    "color", "#abCDef", "sortOrder", 0)).andExpect(status().isOk());
            assertThat(storedCategory(id)).containsExactly(
                    "n".repeat(100), "d".repeat(500), "i".repeat(30), "#abCDef", 0, 72, true);
        }

        private Long createdCategory(Map<String, Object> body) throws Exception {
            return readId(createCategory(body).andExpect(status().isCreated())
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
        }

        private Long readId(String json) {
            try {
                return objectMapper.readTree(json).path("data").path("id").asLong();
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException(e);
            }
        }

        private ResultActions createCategory(Map<String, Object> body) throws Exception {
            authenticate(adminId);
            return mockMvc.perform(post("/api/v1/incidents/categories")
                    .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body)));
        }

        private ResultActions updateCategory(Long id, Map<String, Object> body) throws Exception {
            authenticate(adminId);
            return mockMvc.perform(put("/api/v1/incidents/categories/{id}", id)
                    .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body)));
        }

        private ResultActions listCategories(Long userId, Boolean includeInactive) throws Exception {
            authenticate(userId);
            var request = get("/api/v1/incidents/categories")
                    .param("scopeType", "TEAM").param("scopeId", teamId.toString());
            if (includeInactive != null) {
                request.param("includeInactive", includeInactive.toString());
            }
            return mockMvc.perform(request);
        }

        private Map<String, Object> minimalBody(String name) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("scopeType", "TEAM");
            body.put("scopeId", teamId);
            body.put("name", name);
            return body;
        }

        private Map<String, Object> categoryBody(String name, int sortOrder) {
            Map<String, Object> body = minimalBody(name);
            body.put("description", "水漏れの報告");
            body.put("icon", "💧");
            body.put("color", "#3B82F6");
            body.put("slaHours", 24);
            body.put("sortOrder", sortOrder);
            return body;
        }

        /** name, description, icon, color, sort_order, sla_hours, is_active を DB から読み直す。 */
        private List<Object> storedCategory(Long id) {
            em.flush();
            em.clear();
            Object[] row = (Object[]) em.createNativeQuery(
                            "SELECT name, description, icon, color, sort_order, sla_hours, is_active "
                                    + "FROM incident_categories WHERE id = :id")
                    .setParameter("id", id).getSingleResult();
            List<Object> values = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                values.add(row[i]);
            }
            values.add(((Number) row[4]).intValue());
            values.add(((Number) row[5]).intValue());
            values.add(row[6] instanceof Boolean b ? b : ((Number) row[6]).intValue() == 1);
            return values;
        }
    }

    // ───────── ヘルパー ─────────

    private void authenticate(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private ResultActions changeStatus(Long userId, Long id, String newStatus, String comment) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", newStatus);
        body.put("comment", comment);
        authenticate(userId);
        return mockMvc.perform(patch("/api/v1/incidents/{id}/status", id)
                .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body)));
    }

    private ResultActions update(Long userId, Long id, Map<String, Object> body) throws Exception {
        authenticate(userId);
        return mockMvc.perform(put("/api/v1/incidents/{id}", id)
                .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body)));
    }

    private ResultActions histories(Long userId, Long id) throws Exception {
        authenticate(userId);
        return mockMvc.perform(get("/api/v1/incidents/{id}/status-histories", id));
    }

    private JsonNode detail(Long userId, Long id) throws Exception {
        authenticate(userId);
        JsonNode data = body(mockMvc.perform(get("/api/v1/incidents/{id}", id)).andExpect(status().isOk()))
                .path("data");
        assertThat(data.has("allowedTransitions")).as("応答に allowedTransitions がある").isTrue();
        assertThat(data.has("canEdit")).as("応答に canEdit がある").isTrue();
        return data;
    }

    private JsonNode body(ResultActions result) throws Exception {
        return objectMapper.readTree(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private void assertForbidden(ResultActions result) throws Exception {
        result.andExpect(status().isForbidden()).andExpect(jsonPath("$.error.code").value("COMMON_002"));
    }

    private void assertConflict(ResultActions result) throws Exception {
        result.andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("INCIDENT_004"));
    }

    private void assertConcealed(ResultActions result) throws Exception {
        result.andExpect(status().isNotFound()).andExpect(jsonPath("$.error.code").value("INCIDENT_002"));
    }

    private String storedStatus(Long id) {
        em.flush();
        em.clear();
        return (String) em.createNativeQuery("SELECT status FROM incidents WHERE id = :id")
                .setParameter("id", id).getSingleResult();
    }

    private long historyCount(Long id) {
        return ((Number) em.createNativeQuery(
                        "SELECT COUNT(*) FROM incident_status_histories WHERE incident_id = :id")
                .setParameter("id", id).getSingleResult()).longValue();
    }

    private Long insertAssignedIncident(String incidentStatus) {
        Long id = insertIncident(reporterId, incidentStatus);
        insertAssignment(id, assigneeId);
        return id;
    }

    private Long insertIncident(Long reportedBy, String incidentStatus) {
        em.createNativeQuery(
                        "INSERT INTO incidents (scope_type, scope_id, title, description, status, priority, "
                                + "is_sla_breached, reported_by, version, created_at, updated_at) "
                                + "VALUES ('TEAM', :sid, 'ライフサイクル', '本文', :status, 'MEDIUM', "
                                + "0, :reportedBy, 0, NOW(), NOW())")
                .setParameter("sid", teamId).setParameter("status", incidentStatus)
                .setParameter("reportedBy", reportedBy).executeUpdate();
        return lastInsertId();
    }

    private void insertAssignment(Long incidentId, Long userId) {
        em.createNativeQuery(
                        "INSERT INTO incident_assignments (incident_id, assignee_type, user_id, created_at) "
                                + "VALUES (:incidentId, 'USER', :userId, NOW())")
                .setParameter("incidentId", incidentId).setParameter("userId", userId).executeUpdate();
    }

    private Long insertHistory(Long incidentId, String from, String to, Long changedBy, String comment, String at) {
        em.createNativeQuery(
                        "INSERT INTO incident_status_histories "
                                + "(incident_id, from_status, to_status, changed_by, comment, created_at) "
                                + "VALUES (:incidentId, :from, :to, :changedBy, :comment, :at)")
                .setParameter("incidentId", incidentId).setParameter("from", from).setParameter("to", to)
                .setParameter("changedBy", changedBy).setParameter("comment", comment).setParameter("at", at)
                .executeUpdate();
        return lastInsertId();
    }

    private Long lastInsertId() {
        return ((Number) em.createNativeQuery("SELECT LAST_INSERT_ID()").getSingleResult()).longValue();
    }

    private Long insertMember(String email, Long scopeId, RoleKind roleKind) {
        Long userId = insertUser(email);
        MembershipTestHelper.insertMembership(em, userId, ScopeType.TEAM, scopeId, roleKind);
        return userId;
    }

    private Long insertUser(String email) {
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, 'INC契約', 'テスト', 'INC契約テスト', 'ACTIVE', "
                                + "1, 1, 1, 'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

    private Long insertTeam(String name) {
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) VALUES (:name, 'PUBLIC', 1, 0, 0, "
                                + "CONCAT('inc-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name).executeUpdate();
        return lastInsertId();
    }
}
