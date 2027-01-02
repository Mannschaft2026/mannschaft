package com.mannschaft.app.committee;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.committee.entity.CommitteeEntity;
import com.mannschaft.app.committee.entity.CommitteeInvitationEntity;
import com.mannschaft.app.committee.entity.CommitteeMemberEntity;
import com.mannschaft.app.committee.entity.CommitteeRole;
import com.mannschaft.app.committee.entity.CommitteeStatus;
import com.mannschaft.app.committee.error.CommitteeErrorCode;
import com.mannschaft.app.committee.repository.CommitteeInvitationRepository;
import com.mannschaft.app.committee.repository.CommitteeMemberRepository;
import com.mannschaft.app.committee.repository.CommitteeRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.N1SeedSupport;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.hibernate.stat.Statistics;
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
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 委員会ドメインの認可 API 契約テスト（認可根治 Wave4 ロット B）。
 *
 * <p>委員会の認可は<b>委員会メンバーシップと委員会内ロール</b>に基づき、判定は
 * {@code CommitteeAccessGuard} に一元化されている。本テストは以下を固定する:</p>
 * <ul>
 *   <li>{@code CommitteeController#updateCommittee} / {@code #listMembers} /
 *       {@code #updateMemberRole} / {@code #removeMember} / {@code #leaveCommittee}</li>
 *   <li>{@code CommitteeDistributionController#distribute} / {@code #listDistributions} /
 *       {@code #getDistribution}</li>
 *   <li>{@code CommitteeInvitationController#sendInvitations} / {@code #listPendingInvitations} /
 *       {@code #cancelInvitation} / {@code #acceptInvitation} / {@code #declineInvitation}</li>
 *   <li>{@code CommitteeMinutesController#confirmMinutes}</li>
 * </ul>
 *
 * <p>いずれも拒否側（他委員会の CHAIR・非メンバー・宛先でない利用者）と許可側（正当な役職者）の
 * 双方を検証する。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("委員会ドメイン 認可 API 契約テスト（認可根治 Wave4 ロットB）")
class CommitteeAuthzScopeContractIT extends AbstractMySqlIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private CommitteeRepository committeeRepository;

    @Autowired
    private CommitteeMemberRepository committeeMemberRepository;

    @Autowired
    private CommitteeInvitationRepository committeeInvitationRepository;

    @PersistenceContext
    private EntityManager em;

    /** 他人の識別子として使う十分に大きい値（実在しないことを担保する）。 */
    private static final long FOREIGN_USER_ID = 900_000_001L;

    private Long orgAId;
    private Long chairAId;
    private Long viceChairAId;
    private Long secretaryAId;
    private Long memberAId;
    /** 組織 A の一般会員だが、委員会 A のメンバーではない利用者。 */
    private Long orgOnlyId;
    /** 別委員会 B の CHAIR。委員会 A に対しては何の権限も持たない。 */
    private Long chairBId;

    private Long committeeAId;
    private Long committeeBId;

    @BeforeEach
    void setUp() {
        orgAId = insertOrganization("委員会認可契約 組織A");

        chairAId = insertUser("cmt-authz-chair-a@example.com");
        viceChairAId = insertUser("cmt-authz-vice-a@example.com");
        secretaryAId = insertUser("cmt-authz-sec-a@example.com");
        memberAId = insertUser("cmt-authz-member-a@example.com");
        orgOnlyId = insertUser("cmt-authz-orgonly@example.com");
        chairBId = insertUser("cmt-authz-chair-b@example.com");

        for (Long userId : List.of(chairAId, viceChairAId, secretaryAId, memberAId, orgOnlyId, chairBId)) {
            MembershipTestHelper.insertMembership(em, userId, ScopeType.ORGANIZATION, orgAId, RoleKind.MEMBER);
        }
        em.flush();

        committeeAId = insertCommittee("認可契約 委員会A");
        committeeBId = insertCommittee("認可契約 委員会B");

        insertMember(committeeAId, chairAId, CommitteeRole.CHAIR);
        insertMember(committeeAId, viceChairAId, CommitteeRole.VICE_CHAIR);
        insertMember(committeeAId, secretaryAId, CommitteeRole.SECRETARY);
        insertMember(committeeAId, memberAId, CommitteeRole.MEMBER);
        insertMember(committeeBId, chairBId, CommitteeRole.CHAIR);

        em.flush();
        em.clear();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 委員会情報更新 / メンバー管理
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("委員会情報更新(updateCommittee)")
    class UpdateCommittee {

        @Test
        @DisplayName("一般委員の更新は403")
        void 一般委員の更新は403() throws Exception {
            setAuthentication(memberAId);
            mockMvc.perform(patch("/api/v1/committees/{id}", committeeAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("name", "改名"))))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }

        @Test
        @DisplayName("X8: 別委員会のCHAIRの更新は404（委員会の非メンバーの書込は不在と等価）")
        void 別委員会のCHAIRの更新は404() throws Exception {
            // CMP-261125-2349 X8: 旧期待値は 403 COMMON_002。委員会の非メンバーによる書込は、委員会が組織に
            // 可視でも不在と等価な 404 とする（F04.10 §7-1・マスター決定）。403 のままだと委員会 ID の実在が漏れる。
            setAuthentication(chairBId);
            mockMvc.perform(patch("/api/v1/committees/{id}", committeeAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("name", "乗っ取り"))))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value(CommitteeErrorCode.NOT_FOUND.getCode()));
        }

        @Test
        @DisplayName("CHAIRの更新は200")
        void CHAIRの更新は200() throws Exception {
            setAuthentication(chairAId);
            mockMvc.perform(patch("/api/v1/committees/{id}", committeeAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("name", "改名済み委員会A"))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.name").value("改名済み委員会A"));
        }
    }

    @Nested
    @DisplayName("メンバー一覧(listMembers)")
    class ListMembers {

        @Test
        @DisplayName("非メンバーの一覧取得は403")
        void 非メンバーの一覧取得は403() throws Exception {
            setAuthentication(orgOnlyId);
            mockMvc.perform(get("/api/v1/committees/{id}/members", committeeAId))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }

        @Test
        @DisplayName("委員の一覧取得は200")
        void 委員の一覧取得は200() throws Exception {
            setAuthentication(memberAId);
            mockMvc.perform(get("/api/v1/committees/{id}/members", committeeAId))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data").isArray());
        }

        @Test
        @DisplayName("一覧の各メンバーに displayName が含まれる（FE の member.displayName.charAt の TypeError 防止）")
        void 一覧の各メンバーにdisplayNameが含まれる() throws Exception {
            setAuthentication(memberAId);
            mockMvc.perform(get("/api/v1/committees/{id}/members", committeeAId))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.length()").value(4))
                    .andExpect(jsonPath("$.data[*].displayName",
                            org.hamcrest.Matchers.hasSize(4)))
                    .andExpect(jsonPath("$.data[*].displayName",
                            org.hamcrest.Matchers.everyItem(org.hamcrest.Matchers.is("委員会契約 テスト"))));
        }
    }

    @Nested
    @DisplayName("メンバーロール変更(updateMemberRole) / 解任(removeMember)")
    class MemberManagement {

        @Test
        @DisplayName("VICE_CHAIRのロール変更は403（CHAIR のみ）")
        void VICE_CHAIRのロール変更は403() throws Exception {
            setAuthentication(viceChairAId);
            mockMvc.perform(patch("/api/v1/committees/{id}/members/{userId}", committeeAId, memberAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("role", "SECRETARY"))))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }

        @Test
        @DisplayName("CHAIRのロール変更は200")
        void CHAIRのロール変更は200() throws Exception {
            setAuthentication(chairAId);
            mockMvc.perform(patch("/api/v1/committees/{id}/members/{userId}", committeeAId, memberAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("role", "SECRETARY"))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.role").value("SECRETARY"));
        }

        @Test
        @DisplayName("X8: 別委員会のCHAIRによる解任は404（委員会の非メンバーの書込は不在と等価）")
        void 別委員会のCHAIRによる解任は404() throws Exception {
            // CMP-261125-2349 X8: 旧期待値は 403 COMMON_002。委員会の非メンバーによる書込は、委員会が組織に
            // 可視でも不在と等価な 404 とする（F04.10 §7-1・マスター決定）。403 のままだと委員会 ID の実在が漏れる。
            setAuthentication(chairBId);
            mockMvc.perform(delete("/api/v1/committees/{id}/members/{userId}", committeeAId, memberAId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value(CommitteeErrorCode.NOT_FOUND.getCode()));
        }

        @Test
        @DisplayName("CHAIRの解任は204")
        void CHAIRの解任は204() throws Exception {
            setAuthentication(chairAId);
            mockMvc.perform(delete("/api/v1/committees/{id}/members/{userId}", committeeAId, memberAId))
                    .andExpect(status().isNoContent());
        }
    }

    @Nested
    @DisplayName("委員会離脱(leaveCommittee)")
    class LeaveCommittee {

        @Test
        @DisplayName("X8: 非メンバーの離脱は404（委員会の非メンバーの書込は不在と等価）")
        void 非メンバーの離脱は404() throws Exception {
            // CMP-261125-2349 X8: 旧期待値は 403 COMMON_002。委員会の非メンバーによる書込は、委員会が組織に
            // 可視でも不在と等価な 404 とする（F04.10 §7-1・マスター決定）。403 のままだと委員会 ID の実在が漏れる。
            setAuthentication(orgOnlyId);
            mockMvc.perform(post("/api/v1/committees/{id}/members/me/leave", committeeAId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value(CommitteeErrorCode.NOT_FOUND.getCode()));
        }

        @Test
        @DisplayName("委員本人の離脱は204")
        void 委員本人の離脱は204() throws Exception {
            setAuthentication(memberAId);
            mockMvc.perform(post("/api/v1/committees/{id}/members/me/leave", committeeAId))
                    .andExpect(status().isNoContent());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 伝達
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("伝達実行(distribute) / 履歴(listDistributions, getDistribution)")
    class Distribution {

        @Test
        @DisplayName("一般委員の伝達実行は403（CHAIR/VICE_CHAIR/SECRETARY のみ）")
        void 一般委員の伝達実行は403() throws Exception {
            setAuthentication(memberAId);
            mockMvc.perform(post("/api/v1/committees/{id}/distributions", committeeAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(distributeBody())))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }

        @Test
        @DisplayName("非メンバーの履歴一覧取得は403")
        void 非メンバーの履歴一覧取得は403() throws Exception {
            setAuthentication(orgOnlyId);
            mockMvc.perform(get("/api/v1/committees/{id}/distributions", committeeAId))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }

        @Test
        @DisplayName("委員の履歴一覧取得は200")
        void 委員の履歴一覧取得は200() throws Exception {
            setAuthentication(memberAId);
            mockMvc.perform(get("/api/v1/committees/{id}/distributions", committeeAId))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("非メンバーの履歴詳細取得は403")
        void 非メンバーの履歴詳細取得は403() throws Exception {
            Long distributionId = insertDistributionLog(committeeAId, chairAId);

            setAuthentication(orgOnlyId);
            mockMvc.perform(get("/api/v1/committees/{id}/distributions/{distributionId}",
                            committeeAId, distributionId))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }

        @Test
        @DisplayName("別委員会のパスに他委員会の履歴IDを差し込むと404（実体が属する委員会と照合する）")
        void 委員会をまたぐ履歴IDの差し込みは404() throws Exception {
            Long distributionId = insertDistributionLog(committeeAId, chairAId);

            setAuthentication(chairBId);
            mockMvc.perform(get("/api/v1/committees/{id}/distributions/{distributionId}",
                            committeeBId, distributionId))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("委員の履歴詳細取得は200")
        void 委員の履歴詳細取得は200() throws Exception {
            Long distributionId = insertDistributionLog(committeeAId, chairAId);

            setAuthentication(memberAId);
            mockMvc.perform(get("/api/v1/committees/{id}/distributions/{distributionId}",
                            committeeAId, distributionId))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.id").value(distributionId));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 招集
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("招集状送付(sendInvitations) / 招集中一覧(listPendingInvitations)")
    class Invitations {

        @Test
        @DisplayName("一般委員の招集状送付は403")
        void 一般委員の招集状送付は403() throws Exception {
            setAuthentication(memberAId);
            mockMvc.perform(post("/api/v1/committees/{id}/invitations", committeeAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    Map.of("inviteeUserIds", List.of(orgOnlyId)))))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }

        @Test
        @DisplayName("CHAIRの招集状送付は201")
        void CHAIRの招集状送付は201() throws Exception {
            setAuthentication(chairAId);
            mockMvc.perform(post("/api/v1/committees/{id}/invitations", committeeAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    Map.of("inviteeUserIds", List.of(orgOnlyId)))))
                    .andExpect(status().isCreated());
        }

        @Test
        @DisplayName("別委員会のCHAIRの招集中一覧取得は403")
        void 別委員会のCHAIRの招集中一覧取得は403() throws Exception {
            setAuthentication(chairBId);
            mockMvc.perform(get("/api/v1/committees/{id}/invitations", committeeAId))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }

        @Test
        @DisplayName("CHAIRの招集中一覧取得は200")
        void CHAIRの招集中一覧取得は200() throws Exception {
            insertInvitation(committeeAId, orgOnlyId, chairAId);

            setAuthentication(chairAId);
            mockMvc.perform(get("/api/v1/committees/{id}/invitations", committeeAId))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data").isArray());
        }

        @Test
        @DisplayName("副委員長の招集中一覧取得は200、書記・一般委員・委員会の非メンバーは403（閲覧範囲は従来どおり）")
        void 招集中一覧の閲覧範囲() throws Exception {
            insertInvitation(committeeAId, orgOnlyId, chairAId);

            setAuthentication(viceChairAId);
            mockMvc.perform(get("/api/v1/committees/{id}/invitations", committeeAId))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.length()").value(1));
            for (Long deniedUserId : List.of(secretaryAId, memberAId, orgOnlyId)) {
                setAuthentication(deniedUserId);
                mockMvc.perform(get("/api/v1/committees/{id}/invitations", committeeAId))
                        .andExpect(status().isForbidden())
                        .andExpect(jsonPath("$.error.code").value("COMMON_002"));
            }
        }

        @Test
        @DisplayName("一覧は親組織に在籍する宛先の実名（姓 名）と状態を返す（MEMBER・SUPPORTER・期限切れ）")
        void 一覧は在籍者の実名と状態を返す() throws Exception {
            Long inviteeId = insertNamedUser("cmt-inv-member@example.com", "在籍", "花子");
            MembershipTestHelper.insertMembership(
                    em, inviteeId, ScopeType.ORGANIZATION, orgAId, RoleKind.MEMBER);
            Long supporterId = insertNamedUser("cmt-inv-supporter@example.com", "応援", "次郎");
            MembershipTestHelper.insertMembership(
                    em, supporterId, ScopeType.ORGANIZATION, orgAId, RoleKind.SUPPORTER);
            Long pendingId = insertInvitation(committeeAId, inviteeId, chairAId).getId();
            Long expiredId = insertInvitation(
                    committeeAId, supporterId, chairAId, LocalDateTime.now().minusDays(1)).getId();
            em.flush();
            em.clear();

            setAuthentication(chairAId);
            JsonNode data = listInvitations();

            assertThat(data).hasSize(2);
            assertThat(rowOf(data, pendingId).path("inviteeDisplayName").asText()).isEqualTo("在籍 花子");
            assertThat(rowOf(data, pendingId).path("invitationStatus").asText()).isEqualTo("PENDING");
            assertThat(rowOf(data, expiredId).path("inviteeDisplayName").asText()).isEqualTo("応援 次郎");
            assertThat(rowOf(data, expiredId).path("invitationStatus").asText()).isEqualTo("EXPIRED");
        }

        @Test
        @DisplayName("一覧は親組織に在籍しない宛先の実名を返さない（部外者・脱退者・GUEST・SYSTEM_ADMIN は null）")
        void 一覧は非在籍者の実名を返さない() throws Exception {
            Long outsiderId = insertNamedUser("cmt-inv-outsider@example.com", "部外秘密", "太郎");
            Long leftId = insertNamedUser("cmt-inv-left@example.com", "脱退秘密", "三郎");
            MembershipTestHelper.insertMembership(em, leftId, ScopeType.ORGANIZATION, orgAId, RoleKind.MEMBER);
            em.createNativeQuery("UPDATE memberships SET left_at = NOW() WHERE user_id = :userId")
                    .setParameter("userId", leftId)
                    .executeUpdate();
            Long guestId = insertNamedUser("cmt-inv-guest@example.com", "来客秘密", "四郎");
            MembershipTestHelper.insertUserRole(em, guestId, "GUEST", null, orgAId);
            Long systemAdminId = insertNamedUser("cmt-inv-sysadmin@example.com", "運営秘密", "五郎");
            MembershipTestHelper.insertUserRole(em, systemAdminId, "SYSTEM_ADMIN", null, null);
            for (Long inviteeId : List.of(outsiderId, leftId, guestId, systemAdminId)) {
                insertInvitation(committeeAId, inviteeId, chairAId);
            }
            em.flush();
            em.clear();

            setAuthentication(chairAId);
            JsonNode data = listInvitations();

            assertThat(data).hasSize(4);
            for (JsonNode row : data) {
                assertThat(row.has("inviteeDisplayName")).as("キー自体は返す").isTrue();
                assertThat(row.get("inviteeDisplayName").isNull()).as("非在籍の宛先は null").isTrue();
            }
            assertThat(data.toString()).doesNotContain("秘密");
        }

        @Test
        @DisplayName("発行応答も同じ規則で、在籍者だけ実名を返し部外者は null にする")
        void 発行応答も在籍者だけ実名を返す() throws Exception {
            Long inviteeId = insertNamedUser("cmt-inv-issue-member@example.com", "在籍", "花子");
            MembershipTestHelper.insertMembership(
                    em, inviteeId, ScopeType.ORGANIZATION, orgAId, RoleKind.MEMBER);
            Long outsiderId = insertNamedUser("cmt-inv-issue-outsider@example.com", "部外秘密", "太郎");
            em.flush();
            em.clear();

            setAuthentication(chairAId);
            String body = mockMvc.perform(post("/api/v1/committees/{id}/invitations", committeeAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    Map.of("inviteeUserIds", List.of(inviteeId, outsiderId)))))
                    .andExpect(status().isCreated())
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            JsonNode issued = objectMapper.readTree(body).path("data").path("invitations");

            assertThat(issued).hasSize(2);
            assertThat(issued.get(0).path("inviteToken").asText()).isNotBlank();
            assertThat(issued.get(0).path("inviteeDisplayName").asText()).isEqualTo("在籍 花子");
            assertThat(issued.get(1).has("inviteeDisplayName")).isTrue();
            assertThat(issued.get(1).get("inviteeDisplayName").isNull()).isTrue();
            assertThat(body).doesNotContain("秘密");
        }

        @Test
        @DisplayName("一覧の SQL 数は宛先の件数に依らず一定（N+1 を出さない）")
        void 一覧のSQL数は宛先の件数に依らず一定() throws Exception {
            Statistics statistics = new N1SeedSupport(em).stats();
            setAuthentication(chairAId);
            inviteOrgMembers(1, 1);
            countListSql(statistics, 1); // 初回だけの読み込みを計測から外す
            long one = countListSql(statistics, 1);

            inviteOrgMembers(2, 7);
            long seven = countListSql(statistics, 7);

            assertThat(seven).as("宛先 1 件 = %d 本", one).isEqualTo(one);
        }

        private void inviteOrgMembers(int from, int to) {
            for (int i = from; i <= to; i++) {
                Long inviteeId = insertNamedUser("cmt-inv-n1-" + i + "@example.com", "在籍", "会員" + i);
                MembershipTestHelper.insertMembership(
                        em, inviteeId, ScopeType.ORGANIZATION, orgAId, RoleKind.MEMBER);
                insertInvitation(committeeAId, inviteeId, chairAId);
            }
        }

        private long countListSql(Statistics statistics, int expectedRows) throws Exception {
            em.flush();
            em.clear();
            statistics.clear();
            JsonNode data = listInvitations();
            long count = statistics.getPrepareStatementCount();
            assertThat(data).hasSize(expectedRows)
                    .allSatisfy(row -> assertThat(row.path("inviteeDisplayName").asText()).startsWith("在籍 会員"));
            return count;
        }

        private JsonNode listInvitations() throws Exception {
            return objectMapper.readTree(mockMvc
                    .perform(get("/api/v1/committees/{id}/invitations", committeeAId))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
        }

        private JsonNode rowOf(JsonNode data, Long invitationId) {
            for (JsonNode row : data) {
                if (row.path("id").asLong() == invitationId) {
                    return row;
                }
            }
            throw new AssertionError("招集状 " + invitationId + " が一覧に無い: " + data);
        }
    }

    @Nested
    @DisplayName("招集取り下げ(cancelInvitation)")
    class CancelInvitation {

        @Test
        @DisplayName("X8: 招集状の委員会の非メンバー（別委員会のCHAIR）の取り下げは招集状不在と同じ404")
        void 権限のない利用者の取り下げは404() throws Exception {
            // CMP-261125-2349 X8: 旧期待値は 403 COMMON_002。招集状 ID は連番のため、委員会の非メンバーに
            // 403 を返すと招集状 ID の実在が列挙できる。招集状不在（COMMITTEE_INVITATION_NOT_FOUND）と等価にする。
            CommitteeInvitationEntity invitation = insertInvitation(committeeAId, orgOnlyId, chairAId);

            setAuthentication(chairBId);
            mockMvc.perform(delete("/api/v1/committee-invitations/{invitationId}", invitation.getId()))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value(CommitteeErrorCode.INVITATION_NOT_FOUND.getCode()));
        }

        @Test
        @DisplayName("当該委員会のCHAIRの取り下げは204")
        void CHAIRの取り下げは204() throws Exception {
            CommitteeInvitationEntity invitation = insertInvitation(committeeAId, orgOnlyId, viceChairAId);

            setAuthentication(chairAId);
            mockMvc.perform(delete("/api/v1/committee-invitations/{invitationId}", invitation.getId()))
                    .andExpect(status().isNoContent());
        }
    }

    @Nested
    @DisplayName("招集受諾(acceptInvitation) / 辞退(declineInvitation)")
    class ResolveInvitation {

        @Test
        @DisplayName("X8: 宛先でない利用者の受諾は無効トークンと同じ400")
        void 宛先でない利用者の受諾は無効トークンと同じ400() throws Exception {
            // CMP-261125-2349 X7/X8: 旧期待値は 403 COMMON_002。403 だと「そのトークンは有効な招集状のもの」と
            // 判別できるため、無効トークン（COMMITTEE_INVITATION_TOKEN_INVALID）と等価にする。
            CommitteeInvitationEntity invitation = insertInvitation(committeeAId, orgOnlyId, chairAId);

            setAuthentication(chairBId);
            mockMvc.perform(post("/api/v1/committee-invitations/accept-by-token")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    Map.of("inviteToken", plaintextOf(invitation)))))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value(CommitteeErrorCode.INVITATION_TOKEN_INVALID.getCode()));
        }

        @Test
        @DisplayName("宛先本人の受諾は200でメンバーになる")
        void 宛先本人の受諾は200() throws Exception {
            CommitteeInvitationEntity invitation = insertInvitation(committeeAId, orgOnlyId, chairAId);

            setAuthentication(orgOnlyId);
            mockMvc.perform(post("/api/v1/committee-invitations/accept-by-token")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    Map.of("inviteToken", plaintextOf(invitation)))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.userId").value(orgOnlyId));
        }

        @Test
        @DisplayName("X8: 宛先でない利用者の辞退は無効トークンと同じ400")
        void 宛先でない利用者の辞退は無効トークンと同じ400() throws Exception {
            // CMP-261125-2349 X7/X8: 旧期待値は 403 COMMON_002。403 だと「そのトークンは有効な招集状のもの」と
            // 判別できるため、無効トークン（COMMITTEE_INVITATION_TOKEN_INVALID）と等価にする。
            CommitteeInvitationEntity invitation = insertInvitation(committeeAId, orgOnlyId, chairAId);

            setAuthentication(chairBId);
            mockMvc.perform(post("/api/v1/committee-invitations/decline-by-token")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    Map.of("inviteToken", plaintextOf(invitation)))))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value(CommitteeErrorCode.INVITATION_TOKEN_INVALID.getCode()));
        }

        @Test
        @DisplayName("宛先本人の辞退は200")
        void 宛先本人の辞退は200() throws Exception {
            CommitteeInvitationEntity invitation = insertInvitation(committeeAId, orgOnlyId, chairAId);

            setAuthentication(orgOnlyId);
            mockMvc.perform(post("/api/v1/committee-invitations/decline-by-token")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    Map.of("inviteToken", plaintextOf(invitation)))))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 議事録確定
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("議事録確定(confirmMinutes)")
    class ConfirmMinutes {

        @Test
        @DisplayName("一般委員の議事録確定は403（CHAIR/VICE_CHAIR のみ）")
        void 一般委員の議事録確定は403() throws Exception {
            Long recordId = insertCommitteeActivityRecord(committeeAId, chairAId);

            setAuthentication(memberAId);
            mockMvc.perform(patch("/api/v1/committees/{id}/activity-records/{recordId}/confirm",
                            committeeAId, recordId))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }

        @Test
        @DisplayName("X8: 別委員会のCHAIRの議事録確定は404（委員会の非メンバーの書込は不在と等価）")
        void 別委員会のCHAIRの議事録確定は404() throws Exception {
            Long recordId = insertCommitteeActivityRecord(committeeAId, chairAId);

            // CMP-261125-2349 X8: 旧期待値は 403 COMMON_002。委員会の非メンバーによる書込は、委員会が組織に
            // 可視でも不在と等価な 404 とする（F04.10 §7-1・マスター決定）。403 のままだと委員会 ID の実在が漏れる。
            setAuthentication(chairBId);
            mockMvc.perform(patch("/api/v1/committees/{id}/activity-records/{recordId}/confirm",
                            committeeAId, recordId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value(CommitteeErrorCode.NOT_FOUND.getCode()));
        }

        @Test
        @DisplayName("VICE_CHAIRの議事録確定は200")
        void VICE_CHAIRの議事録確定は200() throws Exception {
            Long recordId = insertCommitteeActivityRecord(committeeAId, chairAId);

            setAuthentication(viceChairAId);
            mockMvc.perform(patch("/api/v1/committees/{id}/activity-records/{recordId}/confirm",
                            committeeAId, recordId))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.activityRecordId").value(recordId));
        }

        // ─────────────────────────────────────────────────────────────
        // 存在オラクル封じ（越境は不在と同一ステータス 404）
        //
        // confirmMinutes は活動記録が不在でも他委員会スコープの記録でも COMMITTEE_NOT_FOUND を投げる。
        // status/code/message が割れると、正当な CHAIR が recordId を列挙するだけで
        // 「他委員会の議事録が実在するか」を応答差から判別できる。
        // 下の2ケースは 404 の絶対値を各々固定し、さらに両者の一致も突き合わせる
        // （一致だけを見ると「両方 500」でも通る偽 green になるため絶対値の併存が必須）。
        // ─────────────────────────────────────────────────────────────

        /**
         * 不在 recordId の確定は 404（存在オラクルの基準側）。
         *
         * <p><b>非空虚性</b>: chairA は委員会 A の CHAIR であり
         * {@code requireCommitteeRole} を通過する。認可で弾かれた 403 ではないことを
         * エラーコードで併せて固定する。</p>
         */
        @Test
        @DisplayName("不在recordIdの議事録確定は404（COMMITTEE_NOT_FOUND）")
        void 不在recordIdの議事録確定は404() throws Exception {
            setAuthentication(chairAId);
            mockMvc.perform(patch("/api/v1/committees/{id}/activity-records/{recordId}/confirm",
                            committeeAId, 999_999_999L))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code")
                            .value(CommitteeErrorCode.NOT_FOUND.getCode()));
        }

        /**
         * 他委員会の recordId の確定は 404（不在と同一ステータスで存在秘匿）かつ DB 上不変。
         *
         * <p><b>非空虚性</b>: chairA は委員会 A の CHAIR なので認可ゲートは通過し、
         * 記録自体も実在する。スコープ突合だけが他委員会の議事録の確定を防いでいる。</p>
         */
        @Test
        @DisplayName("越境recordId（他委員会）の議事録確定は404かつDB上DRAFTのまま")
        void 越境recordIdの議事録確定は404() throws Exception {
            Long recordBId = insertCommitteeActivityRecord(committeeBId, chairBId);

            setAuthentication(chairAId);
            mockMvc.perform(patch("/api/v1/committees/{id}/activity-records/{recordId}/confirm",
                            committeeAId, recordBId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code")
                            .value(CommitteeErrorCode.NOT_FOUND.getCode()));

            em.flush();
            em.clear();

            String fieldValues = (String) em.createNativeQuery(
                            "SELECT field_values FROM activity_results WHERE id = :id")
                    .setParameter("id", recordBId)
                    .getSingleResult();
            assertThat(fieldValues)
                    .as("越境確定で委員会Bの議事録が CONFIRMED に書き換えられてはならない")
                    .contains("DRAFT")
                    .doesNotContain("CONFIRMED");
        }

        /**
         * 不在と越境で同一ステータスであること（存在オラクルが閉じていることの直接照合）。
         *
         * <p>上の2ケースはそれぞれ 404 の絶対値を固定しているが、両者が同一であること自体を
         * 1つのテストで突き合わせておくと、片方だけが将来書き換えられた際に意図が残る。</p>
         */
        @Test
        @DisplayName("不在recordIdと越境recordIdは同一ステータスで応答する（存在オラクル封じ）")
        void 不在と越境は同一ステータス() throws Exception {
            Long recordBId = insertCommitteeActivityRecord(committeeBId, chairBId);

            setAuthentication(chairAId);
            int absentStatus = mockMvc.perform(
                            patch("/api/v1/committees/{id}/activity-records/{recordId}/confirm",
                                    committeeAId, 999_999_999L))
                    .andReturn().getResponse().getStatus();

            setAuthentication(chairAId);
            int crossStatus = mockMvc.perform(
                            patch("/api/v1/committees/{id}/activity-records/{recordId}/confirm",
                                    committeeAId, recordBId))
                    .andReturn().getResponse().getStatus();

            assertThat(absentStatus).as("不在側は 404 で存在秘匿すること").isEqualTo(404);
            assertThat(crossStatus).as("越境側は 404 で存在秘匿すること").isEqualTo(404);
            assertThat(crossStatus)
                    .as("不在と越境でステータスが割れると recordId の実在が判別できる")
                    .isEqualTo(absentStatus);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private void setAuthentication(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private Map<String, Object> distributeBody() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("contentType", "CUSTOM_MESSAGE");
        body.put("customTitle", "伝達タイトル");
        body.put("customBody", "伝達本文");
        body.put("targetScope", "COMMITTEE_ONLY");
        body.put("announcementEnabled", false);
        body.put("confirmationMode", "NONE");
        return body;
    }

    private Long insertCommittee(String name) {
        CommitteeEntity committee = CommitteeEntity.builder()
                .organizationId(orgAId)
                .name(name)
                .status(CommitteeStatus.ACTIVE)
                .createdBy(FOREIGN_USER_ID)
                .build();
        return committeeRepository.save(committee).getId();
    }

    private void insertMember(Long committeeId, Long userId, CommitteeRole role) {
        committeeMemberRepository.save(CommitteeMemberEntity.builder()
                .committeeId(committeeId)
                .userId(userId)
                .role(role)
                .joinedAt(LocalDateTime.now())
                .build());
    }

    /** 発行時の平文（DB にはハッシュだけを置くため、受諾・辞退の要求で使う平文は招集ごとにここへ控える）。 */
    private final Map<Long, String> plaintextByInvitationId = new java.util.concurrent.ConcurrentHashMap<>();

    private CommitteeInvitationEntity insertInvitation(Long committeeId, Long inviteeUserId, Long invitedBy) {
        return insertInvitation(committeeId, inviteeUserId, invitedBy, LocalDateTime.now().plusDays(7));
    }

    private CommitteeInvitationEntity insertInvitation(
            Long committeeId, Long inviteeUserId, Long invitedBy, LocalDateTime expiresAt) {
        com.mannschaft.app.common.token.IssuedToken issued =
                new com.mannschaft.app.common.token.SecretTokenVault().issueBase64Url();
        CommitteeInvitationEntity saved = committeeInvitationRepository.save(CommitteeInvitationEntity.builder()
                .committeeId(committeeId)
                .inviteeUserId(inviteeUserId)
                .proposedRole(CommitteeRole.MEMBER)
                .inviteTokenHash(issued.hash())
                .invitedBy(invitedBy)
                .expiresAt(expiresAt)
                .build());
        plaintextByInvitationId.put(saved.getId(), issued.plaintext());
        return saved;
    }

    private String plaintextOf(CommitteeInvitationEntity invitation) {
        return plaintextByInvitationId.get(invitation.getId());
    }

    /**
     * committee_distribution_logs へ 1 行 INSERT する。
     *
     * <p>test profile は {@code ddl-auto=create}（Flyway 無効）でスキーマを Entity から生成するため、
     * 生 SQL では NOT NULL 列を全て明示的に埋める。</p>
     */
    private Long insertDistributionLog(Long committeeId, Long createdBy) {
        String title = "伝達ログ " + System.nanoTime();
        em.createNativeQuery(
                        "INSERT INTO committee_distribution_logs "
                                + "(committee_id, content_type, custom_title, custom_body, target_scope, "
                                + "announcement_enabled, confirmation_mode, created_by, created_at, updated_at) "
                                + "VALUES (:committeeId, 'CUSTOM_MESSAGE', :title, '本文', 'COMMITTEE_ONLY', "
                                + "0, 'NONE', :createdBy, NOW(), NOW())")
                .setParameter("committeeId", committeeId)
                .setParameter("title", title)
                .setParameter("createdBy", createdBy)
                .executeUpdate();
        return ((Number) em.createNativeQuery(
                        "SELECT id FROM committee_distribution_logs WHERE custom_title = :title")
                .setParameter("title", title)
                .getSingleResult()).longValue();
    }

    /** activity_results へ COMMITTEE スコープの活動記録を 1 行 INSERT する。 */
    private Long insertCommitteeActivityRecord(Long committeeId, Long createdBy) {
        String fieldValues = "{\"_meta\":{\"status\":\"DRAFT\"}}";
        em.createNativeQuery(
                        "INSERT INTO activity_results "
                                + "(scope_type, scope_id, title, activity_date, field_values, "
                                + "visibility, status, created_by, created_at, updated_at) "
                                + "VALUES ('COMMITTEE', :scopeId, :title, CURDATE(), :fieldValues, "
                                + "'MEMBERS_ONLY', 'PUBLISHED', :createdBy, NOW(), NOW())")
                .setParameter("scopeId", committeeId)
                .setParameter("title", "議事録 " + System.nanoTime())
                .setParameter("fieldValues", fieldValues)
                .setParameter("createdBy", createdBy)
                .executeUpdate();
        return ((Number) em.createNativeQuery(
                        "SELECT id FROM activity_results WHERE scope_type = 'COMMITTEE' "
                                + "AND scope_id = :scopeId ORDER BY id DESC LIMIT 1")
                .setParameter("scopeId", committeeId)
                .getSingleResult()).longValue();
    }

    private Long insertNamedUser(String email, String lastName, String firstName) {
        Long userId = insertUser(email);
        em.createNativeQuery("UPDATE users SET last_name = :lastName, first_name = :firstName WHERE id = :id")
                .setParameter("lastName", lastName)
                .setParameter("firstName", firstName)
                .setParameter("id", userId)
                .executeUpdate();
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
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, '委員会契約', 'テスト', '委員会契約テスト', 'ACTIVE', "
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

    private Long insertOrganization(String name) {
        em.createNativeQuery(
                        "INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                                + "supporter_enabled, version, slug, created_at, updated_at) "
                                + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, "
                                + "CONCAT('cmt-o-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }
}
