package com.mannschaft.app.committee;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.organization.entity.OrganizationEntity;
import com.mannschaft.app.committee.entity.CommitteeEntity;
import com.mannschaft.app.committee.entity.CommitteeInvitationEntity;
import com.mannschaft.app.committee.entity.CommitteeInvitationResolution;
import com.mannschaft.app.committee.entity.CommitteeMemberEntity;
import com.mannschaft.app.committee.entity.CommitteeRole;
import com.mannschaft.app.committee.entity.CommitteeStatus;
import com.mannschaft.app.committee.error.CommitteeErrorCode;
import com.mannschaft.app.committee.repository.CommitteeInvitationRepository;
import com.mannschaft.app.committee.repository.CommitteeMemberRepository;
import com.mannschaft.app.committee.repository.CommitteeRepository;
import com.mannschaft.app.common.token.SecretTokenVault;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 実際のコミットを跨いで招集の解決と再招集を検証する。テスト全体を TX で包まない。 */
@AutoConfigureMockMvc(addFilters = false)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class CommitteeInvitationResolutionCommitIT extends AbstractMySqlIntegrationTest {
    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private CommitteeRepository committees;
    @Autowired private CommitteeMemberRepository members;
    @Autowired private CommitteeInvitationRepository invitations;
    @Autowired private PlatformTransactionManager transactionManager;
    @PersistenceContext private EntityManager em;

    private Long orgId;
    private Long chairId;
    private Long inviteeId;
    private Long committeeId;
    private Long invitationId;
    private String token;

    private TransactionTemplate tx() { return new TransactionTemplate(transactionManager); }

    @BeforeEach
    void setUp() {
        tx().executeWithoutResult(status -> {
            String suffix = UUID.randomUUID().toString();
            String orgName = "招集コミット試験 " + suffix;
            OrganizationEntity org = OrganizationEntity.builder().name(orgName)
                    .slug("invite-" + suffix.substring(0, 20)).orgType(OrganizationEntity.OrgType.OTHER)
                    .visibility(OrganizationEntity.Visibility.PUBLIC)
                    .hierarchyVisibility(OrganizationEntity.HierarchyVisibility.NONE).supporterEnabled(true).build();
            em.persist(org);
            orgId = org.getId();
            chairId = insertUser("chair-" + suffix + "@example.com");
            inviteeId = insertUser("invitee-" + suffix + "@example.com");
            MembershipTestHelper.insertMembership(em, chairId, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, inviteeId, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
            committeeId = committees.save(CommitteeEntity.builder().organizationId(orgId).name(orgName)
                    .status(CommitteeStatus.ACTIVE).createdBy(chairId).build()).getId();
            members.save(CommitteeMemberEntity.builder().committeeId(committeeId).userId(chairId)
                    .role(CommitteeRole.CHAIR).joinedAt(LocalDateTime.now()).build());
            var issued = new SecretTokenVault().issueBase64Url();
            token = issued.plaintext();
            invitationId = invitations.save(CommitteeInvitationEntity.builder().committeeId(committeeId)
                    .inviteeUserId(inviteeId).invitedBy(chairId).proposedRole(CommitteeRole.MEMBER)
                    .inviteTokenHash(issued.hash()).expiresAt(LocalDateTime.now().plusDays(1)).build()).getId();
            em.flush();
        });
    }

    @AfterEach
    void cleanUp() {
        SecurityContextHolder.clearContext();
        if (orgId == null) return;
        tx().executeWithoutResult(status -> {
            if (committeeId != null) {
                em.createNativeQuery("DELETE FROM committee_invitations WHERE committee_id = :id")
                        .setParameter("id", committeeId).executeUpdate();
                em.createNativeQuery("DELETE FROM committee_members WHERE committee_id = :id")
                        .setParameter("id", committeeId).executeUpdate();
                em.createNativeQuery("DELETE FROM committees WHERE id = :id").setParameter("id", committeeId).executeUpdate();
            }
            em.createNativeQuery("DELETE FROM memberships WHERE scope_type = 'ORGANIZATION' AND scope_id = :id")
                    .setParameter("id", orgId).executeUpdate();
            em.createNativeQuery("DELETE FROM organizations WHERE id = :id").setParameter("id", orgId).executeUpdate();
            if (chairId != null) em.createNativeQuery("DELETE FROM users WHERE id = :id").setParameter("id", chairId).executeUpdate();
            if (inviteeId != null) em.createNativeQuery("DELETE FROM users WHERE id = :id").setParameter("id", inviteeId).executeUpdate();
        });
    }

    @Test
    void 期限切れ受諾を拒否してコミットし再招集できる() throws Exception {
        tx().executeWithoutResult(status -> em.createNativeQuery(
                        "UPDATE committee_invitations SET expires_at = :expired WHERE id = :id")
                .setParameter("expired", LocalDateTime.now().minusMinutes(1))
                .setParameter("id", invitationId).executeUpdate());
        authenticate(inviteeId);
        mockMvc.perform(post("/api/v1/committee-invitations/accept-by-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("inviteToken", token))))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.error.code").value(CommitteeErrorCode.INVITATION_EXPIRED.getCode()));

        tx().executeWithoutResult(status -> {
            CommitteeInvitationEntity stored = invitations.findById(invitationId).orElseThrow();
            assertThat(stored.getResolution()).isEqualTo(CommitteeInvitationResolution.EXPIRED);
            assertThat(stored.getResolvedAt()).isNotNull();
            assertThat(invitations.existsByCommitteeIdAndInviteeUserIdAndResolvedAtIsNull(committeeId, inviteeId)).isFalse();
        });

        authenticate(chairId);
        mockMvc.perform(post("/api/v1/committees/{id}/invitations", committeeId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("inviteeUserIds", List.of(inviteeId)))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.invitations.length()").value(1))
                .andExpect(jsonPath("$.data.skippedExistingInvitationCount").value(0));
        tx().executeWithoutResult(status -> assertThat(invitations
                .existsByCommitteeIdAndInviteeUserIdAndResolvedAtIsNull(committeeId, inviteeId)).isTrue());
    }

    @Test
    void 辞退済み招集は受諾で上書きされない() throws Exception {
        tx().executeWithoutResult(status -> invitations.findById(invitationId).orElseThrow().markDeclined());
        authenticate(inviteeId);
        mockMvc.perform(post("/api/v1/committee-invitations/accept-by-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("inviteToken", token))))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.error.code").value(CommitteeErrorCode.INVITATION_EXPIRED.getCode()));
        tx().executeWithoutResult(status -> {
            CommitteeInvitationEntity stored = invitations.findById(invitationId).orElseThrow();
            assertThat(stored.getResolution()).isEqualTo(CommitteeInvitationResolution.DECLINED);
            assertThat(stored.getResolvedAt()).isNotNull();
            assertThat(members.existsByCommitteeIdAndUserIdAndLeftAtIsNull(committeeId, inviteeId)).isFalse();
        });
    }

    @Test
    void 親組織に所属しなければ受諾できない() throws Exception {
        tx().executeWithoutResult(status -> em.createNativeQuery(
                        "DELETE FROM memberships WHERE user_id = :user AND scope_type = 'ORGANIZATION' AND scope_id = :org")
                .setParameter("user", inviteeId).setParameter("org", orgId).executeUpdate());
        authenticate(inviteeId);
        mockMvc.perform(post("/api/v1/committee-invitations/accept-by-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("inviteToken", token))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        tx().executeWithoutResult(status -> {
            CommitteeInvitationEntity stored = invitations.findById(invitationId).orElseThrow();
            assertThat(stored.getResolvedAt()).isNull();
            assertThat(members.existsByCommitteeIdAndUserIdAndLeftAtIsNull(committeeId, inviteeId)).isFalse();
        });
    }

    private void authenticate(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private Long insertUser(String email) {
        UserEntity user = UserEntity.builder().email(email).lastName("試験").firstName("招集")
                .displayName("招集試験").isSearchable(false).locale("ja").timezone("Asia/Tokyo")
                .status(UserEntity.UserStatus.ACTIVE).build();
        em.persist(user);
        return user.getId();
    }
}
