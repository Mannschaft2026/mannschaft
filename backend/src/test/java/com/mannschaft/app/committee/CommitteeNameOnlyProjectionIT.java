package com.mannschaft.app.committee;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.committee.entity.CommitteeEntity;
import com.mannschaft.app.committee.entity.CommitteeMemberEntity;
import com.mannschaft.app.committee.entity.CommitteePurposeTag;
import com.mannschaft.app.committee.entity.CommitteeRole;
import com.mannschaft.app.committee.entity.CommitteeStatus;
import com.mannschaft.app.committee.entity.CommitteeVisibility;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.organization.entity.OrganizationEntity;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 委員会の非委員向け縮小表示（名前だけ＋委員会ごとに選んだ項目）を、実 Security・Controller・Service・MySQL で固定する
 * （CMP-261126-1101 試練）。
 *
 * <p>契約の要点:</p>
 * <ul>
 *   <li>非委員（委員会に現役所属していない組織メンバー・退会済み委員・親組織に在籍しない委員）には、
 *       {@link #BASE_KEYS} ＋ 開示を選んだ項目だけを返す。キー集合は完全一致で検査する
 *       （値が null の項目も「隠す項目」ならキーごと出さない）。</li>
 *   <li>開示を選べる項目は 4 つ: 状態 {@code status}・活動期間 {@code startDate/endDate}・目的タグ {@code purposeTag}・
 *       説明文 {@code description}。NAME_AND_PURPOSE は目的タグと説明文を常に開示する。</li>
 *   <li>作成者・default*・archivedAt・updatedAt・createdAt・visibilityToOrg・memberCount・myRole・disclose* は
 *       非委員に常に出さない。</li>
 *   <li>現役委員（親組織在籍）・組織 ADMIN・DEPUTY_ADMIN は全項目＋myRole（委員でない ADMIN は myRole=null がキーとして存在）。</li>
 *   <li>DRAFT / CANCELLED_DRAFT は非委員の一覧から除外し、詳細は不在 ID と同じ 404（F04.10 §654,658）。</li>
 *   <li>他組織・SYSTEM_ADMIN（組織非所属）はデータを返さない。具体 status（403/404）は CMP-261125-2349 で別途扱うため固定しない。</li>
 * </ul>
 *
 * <p>開示フラグの列（{@code disclose_status} 等）はテストから native UPDATE で設定する。実装前は列が無いため
 * そこで失敗する（red の理由は「未実装」）。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class CommitteeNameOnlyProjectionIT extends AbstractMySqlIntegrationTest {

    /**
     * 非委員に常に返す識別子・名前と、全項目表示と見分けるための viewLevel（LIMITED）。
     * 殿の決定: FE が縮小表示と全項目表示を型で見分けられるよう、両 DTO に viewLevel（FULL / LIMITED）を入れる。
     */
    static final Set<String> BASE_KEYS = Set.of("id", "organizationId", "name", "viewLevel");

    /** 委員・管理者向け詳細が必ず含むキー（全項目＋開示設定＋myRole）。 */
    static final Set<String> FULL_DETAIL_KEYS = Set.of(
            "id", "organizationId", "name", "description", "purposeTag", "startDate", "endDate", "status",
            "visibilityToOrg", "defaultConfirmationMode", "defaultAnnouncementEnabled", "defaultDistributionScope",
            "archivedAt", "createdBy", "createdAt", "updatedAt",
            "discloseStatus", "disclosePeriod", "disclosePurposeTag", "discloseDescription", "myRole", "viewLevel");

    /** 非委員には決して出してはならないキー。 */
    static final Set<String> NEVER_FOR_NON_MEMBER = Set.of(
            "createdBy", "defaultConfirmationMode", "defaultAnnouncementEnabled", "defaultDistributionScope",
            "archivedAt", "updatedAt", "createdAt", "visibilityToOrg", "memberCount", "myRole",
            "discloseStatus", "disclosePeriod", "disclosePurposeTag", "discloseDescription");

    private static final String DESCRIPTION = "非委員に既定では見せない説明文";
    private static final LocalDate START = LocalDate.of(2026, 4, 1);
    private static final LocalDate END = LocalDate.of(2027, 3, 31);

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @PersistenceContext private EntityManager em;

    private Long organizationId;
    private Long creatorId;
    private Long nonMemberId;
    private Long activeMemberId;
    private Long leftMemberId;
    private Long nonResidentMemberId;
    private Long adminId;
    private Long deputyId;
    private Long outsiderId;
    private Long systemAdminId;

    @BeforeEach
    void setUp() {
        organizationId = organization();
        creatorId = user();
        nonMemberId = user();
        activeMemberId = user();
        leftMemberId = user();
        nonResidentMemberId = user();
        adminId = user();
        deputyId = user();
        outsiderId = user();
        systemAdminId = user();
        for (Long id : List.of(creatorId, nonMemberId, activeMemberId, leftMemberId, adminId, deputyId)) {
            MembershipTestHelper.insertMembership(em, id, ScopeType.ORGANIZATION, organizationId, RoleKind.MEMBER);
        }
        // roles 行は MembershipTestHelper 内で RoleSeedSupport.ensureCanonical 経由で用意される（直接 INSERT しない）
        MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", null, organizationId);
        MembershipTestHelper.insertUserRole(em, deputyId, "DEPUTY_ADMIN", null, organizationId);
        MembershipTestHelper.insertMembership(em, outsiderId, ScopeType.ORGANIZATION, organization(), RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, systemAdminId, "SYSTEM_ADMIN", null, null);
        em.flush();
    }

    // ========================================
    // AC1: NAME_ONLY × 非委員
    // ========================================

    @ParameterizedTest(name = "NAME_ONLY status={0} period={1} purposeTag={2} description={3}")
    @CsvSource({
            "false,false,false,false",
            "true,false,false,false",
            "false,true,false,false",
            "false,false,true,false",
            "false,false,false,true",
            "true,true,false,false",
            "false,false,true,true",
            "true,true,true,true"})
    void NAME_ONLYの非委員には名前と開示を選んだ項目だけを詳細と一覧で同じキー集合で返す(
            boolean status, boolean period, boolean purposeTag, boolean description) throws Exception {
        Long committeeId = committee(CommitteeVisibility.NAME_ONLY, CommitteeStatus.ACTIVE);
        disclose(committeeId, status, period, purposeTag, description);

        Set<String> expected = expectedPublicKeys(status, period, purposeTag, description);
        JsonNode detail = detailOk(nonMemberId, committeeId);
        assertThat(keys(detail)).as("詳細のキー集合").isEqualTo(expected);
        assertDisclosedValues(detail, committeeId);

        JsonNode item = listItem(nonMemberId, committeeId);
        assertThat(keys(item)).as("一覧のキー集合は詳細と一致").isEqualTo(expected);
        assertDisclosedValues(item, committeeId);
    }

    // ========================================
    // AC2: NAME_AND_PURPOSE × 非委員
    // ========================================

    @ParameterizedTest(name = "NAME_AND_PURPOSE status={0} period={1} (purposeTag/description フラグ={2})")
    @CsvSource({
            "false,false,false",
            "true,false,false",
            "false,true,false",
            "true,true,false",
            "true,true,true"})
    void NAME_AND_PURPOSEの非委員には目的タグと説明文を常に返し状態と期間は選択どおり(
            boolean status, boolean period, boolean purposeFlags) throws Exception {
        Long committeeId = committee(CommitteeVisibility.NAME_AND_PURPOSE, CommitteeStatus.ACTIVE);
        // 目的タグ・説明文のフラグが false でも NAME_AND_PURPOSE では常に開示される
        disclose(committeeId, status, period, purposeFlags, purposeFlags);

        Set<String> expected = expectedPublicKeys(status, period, true, true);
        JsonNode detail = detailOk(nonMemberId, committeeId);
        assertThat(keys(detail)).isEqualTo(expected);
        assertThat(detail.path("purposeTag").asText()).isEqualTo("GOVERNANCE");
        assertThat(detail.path("description").asText()).isEqualTo(DESCRIPTION);
        assertDisclosedValues(detail, committeeId);

        JsonNode item = listItem(nonMemberId, committeeId);
        assertThat(keys(item)).isEqualTo(expected);
        assertDisclosedValues(item, committeeId);
    }

    // ========================================
    // AC3: 現役委員・ADMIN・DEPUTY_ADMIN は全項目＋myRole
    // ========================================

    @ParameterizedTest
    @EnumSource(value = CommitteeVisibility.class)
    void 現役委員と組織ADMINとDEPUTY_ADMINは開示設定に関係なく全項目とmyRoleを受け取る(CommitteeVisibility visibility)
            throws Exception {
        Long committeeId = committee(visibility, CommitteeStatus.ACTIVE);
        member(committeeId, activeMemberId, CommitteeRole.VICE_CHAIR, false);
        disclose(committeeId, false, false, false, false);

        for (Long actor : List.of(activeMemberId, adminId, deputyId)) {
            JsonNode detail = detailOk(actor, committeeId);
            assertThat(keys(detail)).as("actor=%s の詳細は全項目", actor).containsAll(FULL_DETAIL_KEYS);
            assertThat(detail.path("viewLevel").asText()).as("全項目表示は viewLevel=FULL").isEqualTo("FULL");
            assertThat(detail.path("description").asText()).isEqualTo(DESCRIPTION);
            assertThat(detail.path("purposeTag").asText()).isEqualTo("GOVERNANCE");
            assertThat(detail.path("startDate").asText()).isEqualTo(START.toString());
            assertThat(detail.path("endDate").asText()).isEqualTo(END.toString());
            assertThat(detail.path("status").asText()).isEqualTo("ACTIVE");
            assertThat(detail.path("createdBy").asLong()).isEqualTo(creatorId);
            assertThat(detail.path("discloseStatus").asBoolean(true)).isFalse();
            assertThat(detail.path("disclosePeriod").asBoolean(true)).isFalse();
            assertThat(detail.path("disclosePurposeTag").asBoolean(true)).isFalse();
            assertThat(detail.path("discloseDescription").asBoolean(true)).isFalse();

            JsonNode item = listItem(actor, committeeId);
            assertThat(keys(item)).as("actor=%s の一覧も縮小しない", actor)
                    .contains("status", "purposeTag", "startDate", "endDate", "myRole", "viewLevel");
            assertThat(item.path("viewLevel").asText()).isEqualTo("FULL");
            assertThat(item.path("purposeTag").asText()).isEqualTo("GOVERNANCE");
        }
        assertThat(detailOk(activeMemberId, committeeId).path("myRole").asText()).isEqualTo("VICE_CHAIR");
        for (Long admin : List.of(adminId, deputyId)) {
            JsonNode detail = detailOk(admin, committeeId);
            assertThat(detail.has("myRole")).as("委員でない管理者も myRole キーを持つ").isTrue();
            assertThat(detail.path("myRole").isNull()).as("委員でない管理者の myRole は null").isTrue();
        }
    }

    // ========================================
    // AC4: 退会済み委員・親組織に在籍しない委員は縮小表示
    // ========================================

    @Test
    void 退会済み委員は非委員と同じ縮小表示を詳細と一覧で受け取る() throws Exception {
        Long committeeId = committee(CommitteeVisibility.NAME_ONLY, CommitteeStatus.ACTIVE);
        member(committeeId, leftMemberId, CommitteeRole.MEMBER, true);
        disclose(committeeId, true, false, false, false);

        Set<String> expected = expectedPublicKeys(true, false, false, false);
        assertThat(keys(detailOk(leftMemberId, committeeId))).isEqualTo(expected);
        assertThat(keys(listItem(leftMemberId, committeeId))).isEqualTo(expected);
    }

    @Test
    void 親組織に在籍しない現役委員は全項目を受け取らない() throws Exception {
        Long committeeId = committee(CommitteeVisibility.NAME_ONLY, CommitteeStatus.ACTIVE);
        member(committeeId, nonResidentMemberId, CommitteeRole.CHAIR, false);
        disclose(committeeId, false, false, false, false);

        // 殿の決定: 親組織に在籍しない委員は「組織の外の人」。縮小表示ではなく、データを返さない（2xx 以外）
        MockHttpServletResponse response = detailRaw(nonResidentMemberId, committeeId);
        assertThat(response.getStatus() >= 200 && response.getStatus() < 300).as(response.getContentAsString()).isFalse();
        assertThat(objectMapper.readTree(response.getContentAsString()).has("data")).isFalse();
    }

    // ========================================
    // AC5: 他組織ユーザー・SYSTEM_ADMIN はデータを返さない
    // ========================================

    @Test
    void 他組織ユーザーとSYSTEM_ADMINには詳細も一覧もデータを返さない() throws Exception {
        Long committeeId = committee(CommitteeVisibility.NAME_AND_PURPOSE, CommitteeStatus.ACTIVE);
        disclose(committeeId, true, true, true, true);
        for (Long actor : List.of(outsiderId, systemAdminId)) {
            assertNoData(detailRaw(actor, committeeId));
            assertNoData(mockMvc.perform(get("/api/v1/organizations/{orgId}/committees", organizationId)
                    .with(as(actor))).andReturn().getResponse());
        }
    }

    // ========================================
    // AC6: HIDDEN / DRAFT / CANCELLED_DRAFT
    // ========================================

    @Test
    void HIDDENは非委員に詳細404で一覧にも出さない() throws Exception {
        Long hidden = committee(CommitteeVisibility.HIDDEN, CommitteeStatus.ACTIVE);
        member(hidden, leftMemberId, CommitteeRole.MEMBER, true);
        disclose(hidden, true, true, true, true);
        for (Long actor : List.of(nonMemberId, leftMemberId)) {
            assertSameAsAbsent(actor, hidden);
            assertThat(listIds(actor)).doesNotContain(hidden);
        }
    }

    @ParameterizedTest
    @EnumSource(value = CommitteeStatus.class, names = {"DRAFT", "CANCELLED_DRAFT"})
    void 草案状態は非委員の一覧から除外し詳細は不在IDと同じ404で委員と管理者には見える(CommitteeStatus draft)
            throws Exception {
        Long committeeId = committee(CommitteeVisibility.NAME_AND_PURPOSE, draft);
        member(committeeId, activeMemberId, CommitteeRole.CHAIR, false);
        member(committeeId, leftMemberId, CommitteeRole.MEMBER, true);
        disclose(committeeId, true, true, true, true);

        for (Long actor : List.of(nonMemberId, leftMemberId)) {
            assertSameAsAbsent(actor, committeeId);
            assertThat(listIds(actor)).as("非委員の一覧から草案を除外").doesNotContain(committeeId);
            // status 絞り込みで直接指定しても出さない
            assertThat(listIds(actor, draft)).doesNotContain(committeeId);
        }
        for (Long actor : List.of(activeMemberId, adminId, deputyId)) {
            assertThat(detailOk(actor, committeeId).path("status").asText()).isEqualTo(draft.name());
            assertThat(listIds(actor)).contains(committeeId);
        }
    }

    @ParameterizedTest
    @EnumSource(value = CommitteeStatus.class, names = {"DRAFT", "CANCELLED_DRAFT"})
    void 草案の作成者本人は委員でなくても親組織在籍なら自分の草案を一覧と詳細で全項目で見られる(CommitteeStatus draft)
            throws Exception {
        // 作成者（creatorId）は初期委員長とは限らない。委員ではない作成者が自分の草案を見失わない。
        Long committeeId = committee(CommitteeVisibility.HIDDEN, draft);
        member(committeeId, activeMemberId, CommitteeRole.CHAIR, false);

        JsonNode detail = detailOk(creatorId, committeeId);
        assertThat(keys(detail)).containsAll(FULL_DETAIL_KEYS);
        assertThat(detail.path("viewLevel").asText()).isEqualTo("FULL");
        assertThat(detail.path("description").asText()).isEqualTo(DESCRIPTION);
        JsonNode item = listItem(creatorId, committeeId);
        assertThat(item.path("viewLevel").asText()).isEqualTo("FULL");
        assertThat(listIds(creatorId, draft)).contains(committeeId);
        // 他人の草案は、作成者でない非委員には引き続き見えない
        assertSameAsAbsent(nonMemberId, committeeId);
        assertThat(listIds(nonMemberId)).doesNotContain(committeeId);
    }

    @Test
    void 作成者でも親組織に在籍しなければ草案を見られず作成後の状態では作成者の特例は効かない() throws Exception {
        Long draftId = committee(CommitteeVisibility.NAME_ONLY, CommitteeStatus.DRAFT);
        // 親組織に在籍しない作成者
        em.createNativeQuery("UPDATE committees SET created_by = :u WHERE id = :id")
                .setParameter("u", nonResidentMemberId).setParameter("id", draftId).executeUpdate();
        em.clear();
        assertNoData(detailRaw(nonResidentMemberId, draftId));

        // 草案でなくなった委員会（ACTIVE）では、作成者でも委員でなければ縮小表示（特例は草案のみ）
        Long activeId = committee(CommitteeVisibility.NAME_ONLY, CommitteeStatus.ACTIVE);
        assertThat(detailOk(creatorId, activeId).path("viewLevel").asText()).isEqualTo("LIMITED");
    }

    // ========================================
    // 書込み系も親組織在籍を要求する
    // ========================================

    @Test
    void 親組織に在籍しない委員長はPATCHとステータス遷移でもデータを受け取れず書き込めない() throws Exception {
        Long committeeId = committee(CommitteeVisibility.NAME_ONLY, CommitteeStatus.ACTIVE);
        member(committeeId, nonResidentMemberId, CommitteeRole.CHAIR, false);

        MockHttpServletResponse patched = mockMvc.perform(patch("/api/v1/committees/{id}", committeeId)
                        .with(as(nonResidentMemberId)).contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("description", "書換え"))))
                .andReturn().getResponse();
        assertNoData(patched);

        MockHttpServletResponse transitioned = mockMvc.perform(post("/api/v1/committees/{id}/status", committeeId)
                        .with(as(nonResidentMemberId)).contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("action", "CLOSE"))))
                .andReturn().getResponse();
        assertNoData(transitioned);

        em.clear();
        CommitteeEntity reloaded = em.find(CommitteeEntity.class, committeeId);
        assertThat(reloaded.getStatus()).isEqualTo(CommitteeStatus.ACTIVE);
        assertThat(reloaded.getDescription()).isEqualTo(DESCRIPTION);
    }

    // ========================================
    // AC7: URL 直打ちでも一覧と同じ縮小表示
    // ========================================

    @Test
    void 一覧を経由せず詳細URLを直打ちしても縮小表示で一覧と同じキー集合() throws Exception {
        Long committeeId = committee(CommitteeVisibility.NAME_ONLY, CommitteeStatus.ACTIVE);
        disclose(committeeId, false, true, false, false);
        // 一覧より先に詳細を叩く
        Set<String> detailKeys = keys(detailOk(nonMemberId, committeeId));
        assertThat(detailKeys).doesNotContainAnyElementsOf(NEVER_FOR_NON_MEMBER)
                .isEqualTo(expectedPublicKeys(false, true, false, false));
        assertThat(keys(listItem(nonMemberId, committeeId))).isEqualTo(detailKeys);
    }

    // ========================================
    // AC8: 作成・更新 API と反映
    // ========================================

    @Test
    void PATCHで開示フラグと公開範囲を変えた直後の非委員GETに反映し応答にも開示設定を返す() throws Exception {
        Long committeeId = committee(CommitteeVisibility.NAME_ONLY, CommitteeStatus.ACTIVE);
        member(committeeId, activeMemberId, CommitteeRole.CHAIR, false);
        assertThat(keys(detailOk(nonMemberId, committeeId))).isEqualTo(BASE_KEYS);

        JsonNode patched = patchCommittee(committeeId, Map.of(
                "discloseStatus", true, "disclosePeriod", true));
        assertThat(patched.path("discloseStatus").asBoolean()).isTrue();
        assertThat(patched.path("disclosePeriod").asBoolean()).isTrue();
        assertThat(patched.path("disclosePurposeTag").asBoolean(true)).isFalse();
        assertThat(patched.path("discloseDescription").asBoolean(true)).isFalse();
        assertThat(keys(detailOk(nonMemberId, committeeId))).isEqualTo(expectedPublicKeys(true, true, false, false));
        assertThat(keys(listItem(nonMemberId, committeeId))).isEqualTo(expectedPublicKeys(true, true, false, false));

        patchCommittee(committeeId, Map.of("visibilityToOrg", "NAME_AND_PURPOSE", "discloseStatus", false));
        assertThat(keys(detailOk(nonMemberId, committeeId))).isEqualTo(expectedPublicKeys(false, true, true, true));

        patchCommittee(committeeId, Map.of("visibilityToOrg", "HIDDEN"));
        assertSameAsAbsent(nonMemberId, committeeId);
    }

    @Test
    void 作成APIは開示フラグを受けて返し未指定なら全てfalseで名前だけになる() throws Exception {
        Map<String, Object> withFlags = new HashMap<>(Map.of(
                "name", "開示指定あり-" + UUID.randomUUID().toString().substring(0, 8),
                "description", DESCRIPTION, "purposeTag", "PROJECT",
                "startDate", START.toString(), "endDate", END.toString(),
                "initialChairUserId", activeMemberId,
                "discloseStatus", true, "discloseDescription", true));
        JsonNode created = createCommittee(withFlags);
        assertThat(created.path("discloseStatus").asBoolean()).isTrue();
        assertThat(created.path("disclosePeriod").asBoolean(true)).isFalse();
        assertThat(created.path("disclosePurposeTag").asBoolean(true)).isFalse();
        assertThat(created.path("discloseDescription").asBoolean()).isTrue();
        Long createdId = created.path("id").asLong();
        activate(createdId);
        assertThat(keys(detailOk(nonMemberId, createdId))).isEqualTo(expectedPublicKeys(true, false, false, true));

        JsonNode defaults = createCommittee(new HashMap<>(Map.of(
                "name", "開示指定なし-" + UUID.randomUUID().toString().substring(0, 8),
                "description", DESCRIPTION, "purposeTag", "PROJECT",
                "initialChairUserId", activeMemberId)));
        for (String flag : List.of("discloseStatus", "disclosePeriod", "disclosePurposeTag", "discloseDescription")) {
            assertThat(defaults.has(flag)).as("%s を応答に含む", flag).isTrue();
            assertThat(defaults.path(flag).asBoolean(true)).as("%s の既定は false", flag).isFalse();
        }
        Long defaultId = defaults.path("id").asLong();
        activate(defaultId);
        assertThat(keys(detailOk(nonMemberId, defaultId))).isEqualTo(BASE_KEYS);
    }

    // ========================================
    // ヘルパ
    // ========================================

    private static Set<String> expectedPublicKeys(boolean status, boolean period, boolean purposeTag,
                                                  boolean description) {
        Set<String> expected = new LinkedHashSet<>(BASE_KEYS);
        if (status) {
            expected.add("status");
        }
        if (period) {
            expected.add("startDate");
            expected.add("endDate");
        }
        if (purposeTag) {
            expected.add("purposeTag");
        }
        if (description) {
            expected.add("description");
        }
        return expected;
    }

    private void assertDisclosedValues(JsonNode node, Long committeeId) {
        assertThat(node.path("viewLevel").asText()).as("縮小表示は viewLevel=LIMITED").isEqualTo("LIMITED");
        assertThat(node.path("id").asLong()).isEqualTo(committeeId);
        assertThat(node.path("organizationId").asLong()).isEqualTo(organizationId);
        assertThat(node.path("name").asText()).startsWith("縮小表示");
        if (node.has("status")) {
            assertThat(node.path("status").asText()).isEqualTo("ACTIVE");
        }
        if (node.has("startDate")) {
            assertThat(node.path("startDate").asText()).isEqualTo(START.toString());
            assertThat(node.path("endDate").asText()).isEqualTo(END.toString());
        }
        if (node.has("purposeTag")) {
            assertThat(node.path("purposeTag").asText()).isEqualTo("GOVERNANCE");
        }
        if (node.has("description")) {
            assertThat(node.path("description").asText()).isEqualTo(DESCRIPTION);
        }
    }

    private static Set<String> keys(JsonNode node) {
        Set<String> keys = new LinkedHashSet<>();
        node.fieldNames().forEachRemaining(keys::add);
        return keys;
    }

    private JsonNode detailOk(Long actor, Long committeeId) throws Exception {
        MockHttpServletResponse response = detailRaw(actor, committeeId);
        assertThat(response.getStatus()).as("GET /committees/%s by %s: %s", committeeId, actor,
                response.getContentAsString()).isEqualTo(200);
        return objectMapper.readTree(response.getContentAsString()).path("data");
    }

    private MockHttpServletResponse detailRaw(Long actor, Long committeeId) throws Exception {
        em.flush();
        return mockMvc.perform(get("/api/v1/committees/{id}", committeeId).with(as(actor)))
                .andReturn().getResponse();
    }

    private void assertNoData(MockHttpServletResponse response) throws Exception {
        assertThat(response.getStatus()).isGreaterThanOrEqualTo(400);
        assertThat(objectMapper.readTree(response.getContentAsString()).has("data")).isFalse();
    }

    private void assertSameAsAbsent(Long actor, Long committeeId) throws Exception {
        MockHttpServletResponse target = detailRaw(actor, committeeId);
        MockHttpServletResponse absent = detailRaw(actor, Long.MAX_VALUE);
        assertThat(target.getStatus()).isEqualTo(404);
        assertThat(target.getStatus()).isEqualTo(absent.getStatus());
        JsonNode targetError = objectMapper.readTree(target.getContentAsString()).path("error");
        JsonNode absentError = objectMapper.readTree(absent.getContentAsString()).path("error");
        assertThat(targetError.path("code").asText()).isNotBlank().isEqualTo(absentError.path("code").asText());
        assertThat(targetError.path("message").asText()).isEqualTo(absentError.path("message").asText());
        assertThat(objectMapper.readTree(target.getContentAsString()).has("data")).isFalse();
    }

    private JsonNode listPage(Long actor, CommitteeStatus filter) throws Exception {
        em.flush();
        var request = get("/api/v1/organizations/{orgId}/committees", organizationId).with(as(actor))
                .param("page", "0").param("size", "100").param("sort", "id,asc");
        if (filter != null) {
            request.param("status", filter.name());
        }
        MockHttpServletResponse response = mockMvc.perform(request).andReturn().getResponse();
        assertThat(response.getStatus()).as("一覧 by %s: %s", actor, response.getContentAsString()).isEqualTo(200);
        return objectMapper.readTree(response.getContentAsString()).path("data");
    }

    private List<Long> listIds(Long actor) throws Exception {
        return listIds(actor, null);
    }

    private List<Long> listIds(Long actor, CommitteeStatus filter) throws Exception {
        List<Long> ids = new java.util.ArrayList<>();
        listPage(actor, filter).path("content").forEach(item -> ids.add(item.path("id").asLong()));
        return ids;
    }

    private JsonNode listItem(Long actor, Long committeeId) throws Exception {
        for (JsonNode item : listPage(actor, null).path("content")) {
            if (item.path("id").asLong() == committeeId) {
                return item;
            }
        }
        throw new AssertionError("一覧に委員会 " + committeeId + " が無い（actor=" + actor + "）");
    }

    private JsonNode patchCommittee(Long committeeId, Map<String, Object> body) throws Exception {
        em.flush();
        MockHttpServletResponse response = mockMvc.perform(patch("/api/v1/committees/{id}", committeeId)
                        .with(as(activeMemberId)).contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andReturn().getResponse();
        assertThat(response.getStatus()).as("PATCH: %s", response.getContentAsString()).isEqualTo(200);
        return objectMapper.readTree(response.getContentAsString()).path("data");
    }

    private JsonNode createCommittee(Map<String, Object> body) throws Exception {
        em.flush();
        MockHttpServletResponse response = mockMvc.perform(post("/api/v1/organizations/{orgId}/committees",
                        organizationId).with(as(adminId)).contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andReturn().getResponse();
        assertThat(response.getStatus()).as("POST: %s", response.getContentAsString()).isEqualTo(201);
        return objectMapper.readTree(response.getContentAsString()).path("data");
    }

    private void activate(Long committeeId) throws Exception {
        MockHttpServletResponse response = mockMvc.perform(post("/api/v1/committees/{id}/status", committeeId)
                        .with(as(adminId)).contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("action", "ACTIVATE"))))
                .andReturn().getResponse();
        assertThat(response.getStatus()).as("ACTIVATE: %s", response.getContentAsString()).isEqualTo(200);
    }

    /** 開示フラグを列へ直接設定する（実装前は列が無く失敗する＝未実装による red）。 */
    private void disclose(Long committeeId, boolean status, boolean period, boolean purposeTag, boolean description) {
        em.flush();
        int updated = em.createNativeQuery("UPDATE committees SET disclose_status = :s, disclose_period = :p, "
                        + "disclose_purpose_tag = :t, disclose_description = :d WHERE id = :id")
                .setParameter("s", status).setParameter("p", period).setParameter("t", purposeTag)
                .setParameter("d", description).setParameter("id", committeeId).executeUpdate();
        assertThat(updated).isEqualTo(1);
        em.clear();
    }

    private static RequestPostProcessor as(Long userId) {
        return authentication(new UsernamePasswordAuthenticationToken(userId, null, List.of()));
    }

    private Long user() {
        UserEntity user = UserEntity.builder().email(UUID.randomUUID() + "@committee-projection.example")
                .lastName("縮小").firstName("表示").displayName("縮小表示")
                .isSearchable(false).locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
        em.persist(user);
        return user.getId();
    }

    private Long organization() {
        OrganizationEntity organization = OrganizationEntity.builder().name("委員会縮小表示")
                .slug("cnp-" + UUID.randomUUID().toString().substring(0, 20))
                .orgType(OrganizationEntity.OrgType.OTHER).visibility(OrganizationEntity.Visibility.PUBLIC)
                .hierarchyVisibility(OrganizationEntity.HierarchyVisibility.NONE).supporterEnabled(true).build();
        em.persist(organization);
        return organization.getId();
    }

    /** 名前以外の全項目に実値を入れた委員会を作る（非委員に漏れたら検出できるように）。 */
    private Long committee(CommitteeVisibility visibility, CommitteeStatus status) {
        CommitteeEntity committee = CommitteeEntity.builder().organizationId(organizationId)
                .name("縮小表示-" + UUID.randomUUID().toString().substring(0, 8))
                .description(DESCRIPTION).purposeTag(CommitteePurposeTag.GOVERNANCE)
                .startDate(START).endDate(END)
                .visibilityToOrg(visibility).status(status).createdBy(creatorId).build();
        em.persist(committee);
        committee.setArchivedAt(LocalDateTime.of(2026, 1, 1, 0, 0));
        em.flush();
        return committee.getId();
    }

    private void member(Long committeeId, Long userId, CommitteeRole role, boolean left) {
        CommitteeMemberEntity member = CommitteeMemberEntity.builder().committeeId(committeeId).userId(userId)
                .role(role).joinedAt(LocalDateTime.now()).build();
        if (left) {
            member.leave();
        }
        em.persist(member);
        em.flush();
    }
}
