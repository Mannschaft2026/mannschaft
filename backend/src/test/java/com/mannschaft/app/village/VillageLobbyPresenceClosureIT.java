package com.mannschaft.app.village;

import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.village.entity.VillageEntity;
import com.mannschaft.app.village.entity.VillageMembershipEntity;
import com.mannschaft.app.village.entity.enums.VillageBulletinVisibility;
import com.mannschaft.app.village.entity.enums.VillageJoinPolicy;
import com.mannschaft.app.village.entity.enums.VillageRole;
import com.mannschaft.app.village.entity.enums.VillageSubjectType;
import com.mannschaft.app.village.entity.enums.VillageType;
import com.mannschaft.app.village.entity.enums.VillageVisibility;
import com.mannschaft.app.village.repository.VillageMembershipRepository;
import com.mannschaft.app.village.repository.VillageRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.UUID;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 陣 A2・受け入れ条件 AC11: A1 の閉鎖から漏れていた素の {@code @Controller}
 * （{@code VillageLobbyPresenceController}）の HTTP 入口 {@code GET /api/v1/villages/{id}/lobby/presence} が、
 * 閉鎖キーが閉じていれば<b>誰が叩いても</b> 403 {@code FEATURE_GATE_001} になる。
 *
 * <p>権限あり（当該村のメンバー）／権限なし（非メンバー。従来は業務の 404 NOT_MEMBER）／他テナント（別の村のメンバー）の
 * 三様で確かめ、閉鎖 ON の対照（メンバー 200・非メンバー 404）で業務側の認可が生きていることも押さえる。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("陣 A2 AC11: 村ロビー在席 GET の閉鎖")
class VillageLobbyPresenceClosureIT extends AbstractMySqlIntegrationTest {

    private static final String GATE_CODE = "FEATURE_GATE_001";
    private static final long MEMBER = 926_120_801L;
    private static final long NON_MEMBER = 926_120_802L;
    private static final long OTHER_VILLAGE_MEMBER = 926_120_803L;

    private static UUID villageId;

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private VillageRepository villageRepository;
    @Autowired
    private VillageMembershipRepository villageMembershipRepository;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @PersistenceContext
    private EntityManager em;

    enum Persona {
        MEMBER(VillageLobbyPresenceClosureIT.MEMBER),
        NON_MEMBER(VillageLobbyPresenceClosureIT.NON_MEMBER),
        OTHER_VILLAGE_MEMBER(VillageLobbyPresenceClosureIT.OTHER_VILLAGE_MEMBER);

        final long userId;

        Persona(long userId) {
            this.userId = userId;
        }
    }

    @BeforeEach
    void ensureFixture() {
        if (villageId != null) {
            return;
        }
        villageId = new TransactionTemplate(transactionManager).execute(tx -> {
            for (long id : new long[]{MEMBER, NON_MEMBER, OTHER_VILLAGE_MEMBER}) {
                MembershipTestHelper.insertActiveUser(em, id);
            }
            UUID target = village(MEMBER);
            village(OTHER_VILLAGE_MEMBER);
            return target;
        });
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Persona.class)
    @ExtendedScopeClosed
    @DisplayName("(AC11) 閉鎖OFF: 在席 GET は村メンバー/非メンバー/別の村のメンバーの誰でも 403 FEATURE_GATE_001")
    void 閉鎖OFFで在席GETは403(Persona persona) throws Exception {
        mockMvc.perform(get("/api/v1/villages/" + villageId + "/lobby/presence")
                        .with(user(Long.toString(persona.userId)).roles("USER")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value(GATE_CODE));
    }

    @Test
    @DisplayName("(AC11 対照) 閉鎖ON: メンバーは 200、非メンバーは業務の 404（閉鎖が業務認可を置き換えていないこと）")
    void 閉鎖ONなら従来の契約() throws Exception {
        mockMvc.perform(get("/api/v1/villages/" + villageId + "/lobby/presence")
                        .with(user(Long.toString(MEMBER)).roles("USER")))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/villages/" + villageId + "/lobby/presence")
                        .with(user(Long.toString(NON_MEMBER)).roles("USER")))
                .andExpect(status().isNotFound());
    }

    private UUID village(long villager) {
        String slug = "a2-lobby-" + UUID.randomUUID().toString().substring(0, 12);
        VillageEntity village = villageRepository.save(VillageEntity.builder().slug(slug).name("A2在席の村")
                .type(VillageType.COMMUNITY).joinPolicy(VillageJoinPolicy.FREE)
                .visibility(VillageVisibility.PUBLIC)
                .bulletinVisibility(VillageBulletinVisibility.MEMBERS_ONLY).build());
        villageMembershipRepository.save(VillageMembershipEntity.builder().villageId(village.getId())
                .subjectType(VillageSubjectType.USER).subjectId(villager).role(VillageRole.VILLAGER)
                .joinedAt(LocalDateTime.now()).build());
        return village.getId();
    }
}
