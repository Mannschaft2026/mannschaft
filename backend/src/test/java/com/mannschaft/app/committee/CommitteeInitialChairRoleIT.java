package com.mannschaft.app.committee;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.committee.entity.CommitteeMemberEntity;
import com.mannschaft.app.committee.entity.CommitteeRole;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.organization.entity.OrganizationEntity;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** CMP-261125-2045。設立者は組織管理者に固定し、初代委員長の組織内での資格だけを変える。 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class CommitteeInitialChairRoleIT extends AbstractMySqlIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @PersistenceContext private EntityManager em;

    private Long orgId;
    private Long founderId;
    private Long candidateId;

    @BeforeEach
    void setUp() {
        OrganizationEntity org = OrganizationEntity.builder().name("初代委員長の資格")
                .slug("chair-" + UUID.randomUUID().toString().substring(0, 20))
                .orgType(OrganizationEntity.OrgType.OTHER).visibility(OrganizationEntity.Visibility.PUBLIC)
                .hierarchyVisibility(OrganizationEntity.HierarchyVisibility.NONE).supporterEnabled(true).build();
        em.persist(org);
        orgId = org.getId();
        founderId = user();
        candidateId = user();
        MembershipTestHelper.insertMembership(em, founderId, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, founderId, "ADMIN", null, orgId);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ADMIN", "DEPUTY_ADMIN", "MEMBER"})
    void 執行部または正式メンバーなら指定した本人が初代委員長になる(String role) throws Exception {
        MembershipTestHelper.insertMembership(em, candidateId, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        if (!"MEMBER".equals(role)) {
            MembershipTestHelper.insertUserRole(em, candidateId, role, null, orgId);
        }

        var response = createCommittee().andExpect(status().isCreated())
                .andReturn().getResponse();
        long id = objectMapper.readTree(response.getContentAsByteArray()).path("data").required("id").asLong();
        em.flush();
        em.clear();
        var members = em.createQuery("select m from CommitteeMemberEntity m "
                        + "where m.committeeId = :id and m.leftAt is null", CommitteeMemberEntity.class)
                .setParameter("id", id).getResultList();
        assertThat(members).singleElement().satisfies(member -> {
            assertThat(member.getUserId()).isEqualTo(candidateId);
            assertThat(member.getRole()).isEqualTo(CommitteeRole.CHAIR);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"SUPPORTER", "GUEST", "OUTSIDER"})
    void 支援者とゲストと非所属者は初代委員長にできず委員会も残らない(String role) throws Exception {
        switch (role) {
            case "SUPPORTER" -> MembershipTestHelper.insertMembership(
                    em, candidateId, ScopeType.ORGANIZATION, orgId, RoleKind.SUPPORTER);
            case "GUEST" -> MembershipTestHelper.insertUserRole(em, candidateId, "GUEST", null, orgId);
            case "OUTSIDER" -> { /* この組織には在籍も役割もない。 */ }
            default -> throw new IllegalArgumentException(role);
        }

        createCommittee().andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        assertThat(em.createQuery("select count(c) from CommitteeEntity c where c.organizationId = :org",
                        Long.class).setParameter("org", orgId).getSingleResult()).isZero();
    }

    private ResultActions createCommittee() throws Exception {
        em.flush();
        var founder = new UsernamePasswordAuthenticationToken(founderId, null, List.of());
        return mockMvc.perform(post("/api/v1/organizations/{orgId}/committees", orgId)
                .with(authentication(founder)).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of(
                        "name", "運営委員会", "initialChairUserId", candidateId))));
    }

    private Long user() {
        UserEntity user = UserEntity.builder().email(UUID.randomUUID() + "@committee-chair.example")
                .lastName("委員会").firstName("試験").displayName("委員会試験")
                .isSearchable(false).locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
        em.persist(user);
        return user.getId();
    }
}
