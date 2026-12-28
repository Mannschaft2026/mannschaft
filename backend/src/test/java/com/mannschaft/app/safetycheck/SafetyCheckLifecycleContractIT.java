package com.mannschaft.app.safetycheck;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.safetycheck.entity.SafetyCheckEntity;
import com.mannschaft.app.safetycheck.entity.SafetyCheckTemplateEntity;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 安否確認の発動→回答→集計→終了を、画面が使う HTTP の要求・応答 JSON の形で固定する統合テスト
 * （CMP-261226-0027。実 MySQL・サービスのモックなし）。
 *
 * <p>AC 番号は同戦役の受け入れ条件。通知（AC-8 / AC-14）は {@code AFTER_COMMIT} なので
 * コミットする {@link SafetyCheckNotificationCommittedIT} で確かめる。</p>
 */
@Isolated("SessionFactory 全体で共有する Hibernate Statistics を AC-15 で読むため")
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("安否確認 発動〜回答〜集計〜終了の HTTP 契約（CMP-261226-0027）")
class SafetyCheckLifecycleContractIT extends AbstractMySqlIntegrationTest {

    private static final String BASE = "/api/v1/safety-checks";

    /** 実在 ID に足すと、確実に存在しない ID になる値。 */
    private static final long ABSENT_OFFSET = 1_000_000_000L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @PersistenceContext
    private EntityManager em;

    @ParameterizedTest
    @EnumSource(ScopeType.class)
    @DisplayName("AC-1/AC-2/AC-5: 数値 scopeId で発動 201。分母は回答できる在籍者だけ（GUEST・在籍なし・退会済みを除く）")
    void 発動すると対象者数が在籍者の数になる(ScopeType scopeType) throws Exception {
        SafetyCheckTestFixtures f = SafetyCheckTestFixtures.create(em, scopeType);

        JsonNode created = create(f, false);

        assertThat(created.path("scopeType").asText()).isEqualTo(scopeType.name());
        assertThat(created.path("scopeId").asLong()).isEqualTo(f.scopeId());
        assertThat(created.path("status").asText()).isEqualTo("ACTIVE");
        assertThat(created.path("isDrill").asBoolean()).isFalse();
        assertThat(created.path("totalTargetCount").asInt()).isEqualTo(f.expectedTargets().size());
        assertRespondedCount(created, 0);
        assertNoMyResponse(created);
    }

    @ParameterizedTest
    @EnumSource(ScopeType.class)
    @DisplayName("AC-3: 訓練で発動でき、一覧・詳細にも isDrill が残る")
    void 訓練の印が残る(ScopeType scopeType) throws Exception {
        SafetyCheckTestFixtures f = SafetyCheckTestFixtures.create(em, scopeType);

        long id = create(f, true).path("id").asLong();

        assertThat(list(f, f.adminId()).path(0).path("isDrill").asBoolean()).isTrue();
        assertThat(detail(f.memberAId(), id).path("isDrill").asBoolean()).isTrue();
    }

    @ParameterizedTest
    @EnumSource(ScopeType.class)
    @DisplayName("AC-4: 記録0件は空配列、回答0件は件数がすべて 0 と全員の未回答で返る（null・欠落なし）")
    void 空の状態でも数値がそろう(ScopeType scopeType) throws Exception {
        SafetyCheckTestFixtures f = SafetyCheckTestFixtures.create(em, scopeType);
        assertThat(list(f, f.adminId())).isEmpty();

        long id = create(f, false).path("id").asLong();

        JsonNode results = results(f, id);
        for (String key : List.of("respondedCount", "safeCount", "needSupportCount", "otherCount")) {
            assertThat(results.path(key).isIntegralNumber()).as(key).isTrue();
            assertThat(results.path(key).asLong()).as(key).isZero();
        }
        assertThat(results.path("unrespondedCount").asLong()).isEqualTo(f.expectedTargets().size());
        assertThat(results.path("responses").isArray()).isTrue();
        assertThat(results.path("responses")).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(ScopeType.class)
    @DisplayName("AC-6/AC-7/AC-10: 回答が結果（氏名・アバター・件数）と一覧に反映され、未回答件数は未回答者一覧の件数と一致する")
    void 回答が結果と一覧に反映される(ScopeType scopeType) throws Exception {
        SafetyCheckTestFixtures f = SafetyCheckTestFixtures.create(em, scopeType);
        long id = create(f, false).path("id").asLong();

        respond(f.memberAId(), id, "SAFE", "無事です", 201);
        respond(f.memberBId(), id, "NEED_SUPPORT", null, 201);

        JsonNode results = results(f, id);
        assertThat(results.path("safetyCheckId").asLong()).isEqualTo(id);
        assertThat(results.path("totalTargetCount").asInt()).isEqualTo(4);
        assertThat(results.path("respondedCount").asLong()).isEqualTo(2);
        assertThat(results.path("safeCount").asLong()).isEqualTo(1);
        assertThat(results.path("needSupportCount").asLong()).isEqualTo(1);
        assertThat(results.path("otherCount").asLong()).isZero();

        JsonNode first = byUser(results.path("responses"), f.memberAId());
        assertThat(first.path("displayName").asText()).isEqualTo(SafetyCheckTestFixtures.displayName("member-a"));
        assertThat(first.has("avatarUrl")).isTrue();
        assertThat(first.path("avatarUrl").isNull()).isTrue();
        assertThat(first.path("status").asText()).isEqualTo("SAFE");
        assertThat(first.path("message").asText()).isEqualTo("無事です");
        assertThat(first.path("respondedAt").asText()).isNotBlank();
        JsonNode second = byUser(results.path("responses"), f.memberBId());
        assertThat(second.path("displayName").asText()).isEqualTo(SafetyCheckTestFixtures.displayName("member-b"));
        // URL の署名には認証情報が要り、無い環境（CI）では null に縮退する。
        // 値が本人に付くことは SafetyCheckProfileAssemblerTest で確かめる
        assertThat(second.has("avatarUrl")).isTrue();
        if (!second.path("avatarUrl").isNull()) {
            assertThat(second.path("avatarUrl").asText()).contains(SafetyCheckTestFixtures.AVATAR_KEY);
        }

        JsonNode unresponded = unresponded(f, id);
        assertThat(userIds(unresponded)).containsExactly(sorted(f.adminId(), f.supporterId()));
        assertThat(byUser(unresponded, f.supporterId()).path("displayName").asText())
                .isEqualTo(SafetyCheckTestFixtures.displayName("supporter"));
        assertThat(byUser(unresponded, f.supporterId()).has("avatarUrl")).isTrue();
        assertThat(results.path("unrespondedCount").asLong()).isEqualTo(unresponded.size());

        JsonNode row = list(f, f.adminId()).path(0);
        assertRespondedCount(row, 2);
        assertThat(row.path("totalTargetCount").asInt()).isEqualTo(4);
        assertNoMyResponse(row);
        assertRespondedCount(detail(f.adminId(), id), 2);
    }

    @ParameterizedTest
    @EnumSource(ScopeType.class)
    @DisplayName("AC-4/AC-7: 対象者全員が回答すると未回答は 0 件・空配列")
    void 全員回答済み(ScopeType scopeType) throws Exception {
        SafetyCheckTestFixtures f = SafetyCheckTestFixtures.create(em, scopeType);
        long id = create(f, false).path("id").asLong();
        for (Long target : f.expectedTargets()) {
            respond(target, id, "SAFE", null, 201);
        }

        assertThat(results(f, id).path("unrespondedCount").asLong()).isZero();
        assertThat(unresponded(f, id)).isEmpty();
        assertRespondedCount(list(f, f.adminId()).path(0), 4);
    }

    @ParameterizedTest
    @EnumSource(ScopeType.class)
    @DisplayName("AC-10/AC-12: 一般メンバーには自分の回答だけが返り、集計（respondedCount）と他人の回答は見えない")
    void 一般メンバーには自分の回答だけ見える(ScopeType scopeType) throws Exception {
        SafetyCheckTestFixtures f = SafetyCheckTestFixtures.create(em, scopeType);
        long id = create(f, false).path("id").asLong();
        respond(f.memberBId(), id, "NEED_SUPPORT", "他人には見せない内容", 201);
        respond(f.memberAId(), id, "OTHER", "移動中です", 201);

        for (JsonNode view : List.of(list(f, f.memberAId()).path(0), detail(f.memberAId(), id))) {
            assertThat(view.has("respondedCount")).isTrue();
            assertThat(view.path("respondedCount").isNull()).isTrue();
            assertThat(view.path("myResponse").path("status").asText()).isEqualTo("OTHER");
            assertThat(view.path("myResponse").path("message").asText()).isEqualTo("移動中です");
            assertThat(view.path("myResponse").path("respondedAt").asText()).isNotBlank();
            assertThat(view.toString()).doesNotContain("他人には見せない内容");
        }
        assertNoMyResponse(detail(f.supporterId(), id));
    }

    @ParameterizedTest
    @EnumSource(ScopeType.class)
    @DisplayName("AC-12: 一般メンバーは results / unresponded / remind / close / 発動 / 代理回答が 403")
    void 一般メンバーは管理操作ができない(ScopeType scopeType) throws Exception {
        SafetyCheckTestFixtures f = SafetyCheckTestFixtures.create(em, scopeType);
        long id = create(f, false).path("id").asLong();

        call(f.memberAId(), get(BASE + "/{id}/results", id), 403);
        call(f.memberAId(), get(BASE + "/{id}/unresponded", id), 403);
        call(f.memberAId(), post(BASE + "/{id}/remind", id), 403);
        call(f.memberAId(), post(BASE + "/{id}/close", id), 403);
        call(f.memberAId(), json(post(BASE), createBody(f, false)), 403);
        call(f.memberAId(), json(post(BASE + "/{id}/respond/bulk", id), bulkBody(f.memberBId())), 403);
    }

    @ParameterizedTest
    @EnumSource(ScopeType.class)
    @DisplayName("AC-13: 部外者・他スコープの管理者は一覧 403、詳細・回答 404")
    void 他スコープの利用者は見えない(ScopeType scopeType) throws Exception {
        SafetyCheckTestFixtures f = SafetyCheckTestFixtures.create(em, scopeType);
        SafetyCheckTestFixtures other = SafetyCheckTestFixtures.create(em, scopeType);
        long id = create(f, false).path("id").asLong();

        for (Long stranger : List.of(f.outsiderId(), f.leftMemberId(), other.adminId(), other.memberAId())) {
            call(stranger, listRequest(f), 403);
            call(stranger, get(BASE + "/{id}", id), 404);
            respond(stranger, id, "SAFE", null, 404);
        }
        assertThat(results(f, id).path("respondedCount").asLong()).isZero();
    }

    @ParameterizedTest
    @EnumSource(ScopeType.class)
    @DisplayName("対象者の定義: 明示の GUEST ロールを持つ人は在籍行があっても回答できない（404・保存しない）")
    void GUESTは回答できない(ScopeType scopeType) throws Exception {
        SafetyCheckTestFixtures f = SafetyCheckTestFixtures.create(em, scopeType);
        long id = create(f, false).path("id").asLong();

        assertThat(respond(f.guestId(), id, "SAFE", null, 404).path("error").path("code").asText())
                .isEqualTo("SAFETY_001");

        assertThat(results(f, id).path("respondedCount").asLong()).isZero();
    }

    @ParameterizedTest
    @EnumSource(ScopeType.class)
    @DisplayName("代理一括回答は対象者の分だけ登録し、対象外の利用者は登録しない（回答率 100% 超え・氏名の漏れを作らない）")
    void 代理一括回答は対象者だけ(ScopeType scopeType) throws Exception {
        SafetyCheckTestFixtures f = SafetyCheckTestFixtures.create(em, scopeType);
        long id = create(f, false).path("id").asLong();

        JsonNode registered = call(f.adminId(), json(post(BASE + "/{id}/respond/bulk", id),
                bulkBody(f.memberAId(), f.outsiderId(), f.guestId(), f.roleOnlyId())), 201).path("data");

        assertThat(userIds(registered)).containsExactly(f.memberAId());
        JsonNode results = results(f, id);
        assertThat(userIds(results.path("responses"))).containsExactly(f.memberAId());
        assertThat(results.path("unrespondedCount").asLong()).isEqualTo(3);
    }

    @ParameterizedTest
    @EnumSource(ScopeType.class)
    @DisplayName("AC-9/AC-11: 二重回答は 409 SAFETY_003。終了後は回答・リマインド・再終了が 409 SAFETY_002 で、応答は CLOSED と集計を持つ")
    void 二重回答と終了後の操作は409(ScopeType scopeType) throws Exception {
        SafetyCheckTestFixtures f = SafetyCheckTestFixtures.create(em, scopeType);
        long id = create(f, false).path("id").asLong();
        respond(f.memberAId(), id, "SAFE", null, 201);
        assertCode(respond(f.memberAId(), id, "OTHER", null, 409), "SAFETY_003");

        JsonNode closed = call(f.adminId(), post(BASE + "/{id}/close", id), 200).path("data");
        assertThat(closed.path("status").asText()).isEqualTo("CLOSED");
        assertThat(closed.path("closedAt").asText()).isNotBlank();
        assertRespondedCount(closed, 1);

        assertCode(respond(f.memberBId(), id, "SAFE", null, 409), "SAFETY_002");
        assertCode(call(f.adminId(), post(BASE + "/{id}/remind", id), 409), "SAFETY_002");
        assertCode(call(f.adminId(), post(BASE + "/{id}/close", id), 409), "SAFETY_002");

        JsonNode history = call(f.adminId(), get(BASE + "/history").param("scopeType", scopeType.name())
                .param("scopeId", String.valueOf(f.scopeId())), 200).path("data");
        assertThat(history).hasSize(1);
        assertRespondedCount(history.path(0), 1);
        JsonNode memberHistory = call(f.memberAId(), get(BASE + "/history").param("scopeType", scopeType.name())
                .param("scopeId", String.valueOf(f.scopeId())), 200).path("data");
        assertThat(memberHistory.path(0).path("respondedCount").isNull()).isTrue();
        assertThat(memberHistory.path(0).path("myResponse").path("status").asText()).isEqualTo("SAFE");
    }

    @ParameterizedTest
    @EnumSource(ScopeType.class)
    @DisplayName("在籍行が残る GUEST は、在籍の無い GUEST と同じく一覧・履歴が 403 SAFETY_010、詳細と回答が 404 SAFETY_001")
    void 在籍行が残るGUESTは読めない(ScopeType scopeType) throws Exception {
        SafetyCheckTestFixtures f = SafetyCheckTestFixtures.create(em, scopeType);
        long id = create(f, false).path("id").asLong();

        assertGuestRefused(f, id);
        assertThat(executeOnMembership(f, f.guestId(), "SET m.left_at = c.created_at", id)).isEqualTo(1);
        assertGuestRefused(f, id);

        // 同じスコープの正規の在籍者は従来どおり読める
        call(f.memberAId(), listRequest(f), 200);
        call(f.memberAId(), historyRequest(f), 200);
        call(f.memberAId(), get(BASE + "/{id}", id), 200);
    }

    private void assertGuestRefused(SafetyCheckTestFixtures f, long id) throws Exception {
        assertCode(call(f.guestId(), listRequest(f), 403), "SAFETY_010");
        assertCode(call(f.guestId(), historyRequest(f), 403), "SAFETY_010");
        assertCode(call(f.guestId(), get(BASE + "/{id}", id), 404), "SAFETY_001");
        assertCode(respond(f.guestId(), id, "SAFE", null, 404), "SAFETY_001");
    }

    private static MockHttpServletRequestBuilder historyRequest(SafetyCheckTestFixtures f) {
        return get(BASE + "/history").param("scopeType", f.scopeType().name())
                .param("scopeId", String.valueOf(f.scopeId()));
    }

    // ── 存在の秘匿（CMP-261226-0028。docs/security/01_authorization_baseline.md §3.3.2） ──────

    @ParameterizedTest
    @EnumSource(ScopeType.class)
    @DisplayName("管理5操作: 部外者・他スコープ ADMIN・GUEST・退会者・所属なし SYSTEM_ADMIN には、実在 ID も不在 ID も同じ 404 SAFETY_001（受付中・リマインド直後・終了後とも）")
    void 管理操作は実在と不在を見分けさせない(ScopeType scopeType) throws Exception {
        SafetyCheckTestFixtures f = SafetyCheckTestFixtures.create(em, scopeType);
        SafetyCheckTestFixtures other = SafetyCheckTestFixtures.create(em, scopeType);
        MembershipTestHelper.insertUserRole(em, other.outsiderId(), "SYSTEM_ADMIN", null, null);
        List<Long> strangers = List.of(f.outsiderId(), other.adminId(), f.guestId(), f.leftMemberId(),
                other.outsiderId());
        long id = create(f, false).path("id").asLong();

        assertManagementConcealed(f, strangers, id);
        assertThat(checkState(id)).containsExactly("ACTIVE", null, 0L);

        call(f.adminId(), post(BASE + "/{id}/remind", id), 204);
        List<Object> reminded = checkState(id);
        assertThat(reminded.get(1)).isNotNull();
        assertManagementConcealed(f, strangers, id);
        assertThat(checkState(id)).isEqualTo(reminded);

        call(f.adminId(), post(BASE + "/{id}/close", id), 200);
        List<Object> closed = checkState(id);
        assertManagementConcealed(f, strangers, id);
        assertThat(checkState(id)).isEqualTo(closed);
    }

    @ParameterizedTest
    @EnumSource(ScopeType.class)
    @DisplayName("管理5操作: 同じスコープの一般メンバー・サポーターは 403 COMMON_002 のまま")
    void 在籍する非管理者は403のまま(ScopeType scopeType) throws Exception {
        SafetyCheckTestFixtures f = SafetyCheckTestFixtures.create(em, scopeType);
        long id = create(f, false).path("id").asLong();

        for (Long member : List.of(f.memberAId(), f.supporterId())) {
            for (MockHttpServletRequestBuilder request : managementRequests(f, id)) {
                assertThat(send(member, request)).startsWith("403|COMMON_002|");
            }
        }
        assertThat(checkState(id)).containsExactly("ACTIVE", null, 0L);
    }

    @ParameterizedTest
    @EnumSource(ScopeType.class)
    @DisplayName("管理5操作: 在籍行の無い ADMIN / DEPUTY_ADMIN は今までどおり通る")
    void 在籍行の無い管理者は通る(ScopeType scopeType) throws Exception {
        SafetyCheckTestFixtures f = SafetyCheckTestFixtures.create(em, scopeType);
        long first = create(f, false).path("id").asLong();
        long second = create(f, false).path("id").asLong();
        assertThat(executeOnMembership(f, f.adminId(), "SET m.left_at = c.created_at", first)).isEqualTo(1);

        assertManagementAllowed(f, f.adminId(), first);
        assertManagementAllowed(f, f.roleOnlyId(), second);
    }

    @Test
    @DisplayName("管理5操作: 非公開チームで在籍を失った元 ADMIN は、GET が不在と同じ 404 SAFETY_001、POST は今までどおり通る")
    void 非公開チームの元管理者は結果を読めない() throws Exception {
        SafetyCheckTestFixtures f = SafetyCheckTestFixtures.create(em, ScopeType.TEAM);
        em.createNativeQuery("UPDATE teams SET visibility = 'MEMBERS_AND_ABOVE' WHERE id = :id")
                .setParameter("id", f.scopeId()).executeUpdate();
        long id = create(f, false).path("id").asLong();
        assertThat(executeOnMembership(f, f.adminId(), "SET m.left_at = c.created_at", id)).isEqualTo(1);

        for (String path : List.of("/{id}/results", "/{id}/unresponded")) {
            String refused = send(f.adminId(), get(BASE + path, id));
            assertThat(refused).startsWith("404|SAFETY_001|");
            assertThat(refused).isEqualTo(send(f.adminId(), get(BASE + path, id + ABSENT_OFFSET)));
        }
        call(f.adminId(), json(post(BASE + "/{id}/respond/bulk", id), bulkBody(f.memberAId())), 201);
        call(f.adminId(), post(BASE + "/{id}/remind", id), 204);
        call(f.adminId(), post(BASE + "/{id}/close", id), 200);
    }

    @Test
    @DisplayName("GROUP の安否確認は、同じ番号の組織・チームの ADMIN にも管理操作をさせず、誰も回答できない（不在と同じ 404 SAFETY_001）")
    void GROUPの安否確認は管理も回答もできない() throws Exception {
        for (ScopeType scopeType : ScopeType.values()) {
            SafetyCheckTestFixtures f = SafetyCheckTestFixtures.create(em, scopeType);
            SafetyCheckEntity check = SafetyCheckEntity.builder().scopeType(SafetyCheckScopeType.GROUP)
                    .scopeId(f.scopeId()).title("グループ").status(SafetyCheckStatus.ACTIVE).totalTargetCount(0)
                    .createdBy(f.adminId()).build();
            em.persist(check);

            assertManagementConcealed(f, List.of(f.adminId()), check.getId());
            Map<String, Object> answer = Map.of("status", "SAFE");
            for (Long userId : List.of(f.adminId(), f.memberAId(), f.outsiderId())) {
                String refused = send(userId, json(post(BASE + "/{id}/respond", check.getId()), answer));
                assertThat(refused).as("回答・利用者 %d", userId).startsWith("404|SAFETY_001|").isEqualTo(
                        send(userId, json(post(BASE + "/{id}/respond", check.getId() + ABSENT_OFFSET), answer)));
            }
            assertThat(checkState(check.getId())).containsExactly("ACTIVE", null, 0L);
        }
    }

    @Test
    @DisplayName("scopeType=GROUP の発動は、同じ番号の組織・チームの ADMIN でも 403 SAFETY_010 で、何も作らない")
    void GROUPは発動できない() throws Exception {
        for (ScopeType scopeType : ScopeType.values()) {
            SafetyCheckTestFixtures f = SafetyCheckTestFixtures.create(em, scopeType);
            Map<String, Object> body = createBody(f, false);
            body.put("scopeType", "GROUP");

            for (Long userId : List.of(f.adminId(), f.memberAId(), f.outsiderId())) {
                assertThat(send(userId, json(post(BASE), body))).startsWith("403|SAFETY_010|");
            }
            assertThat(count("SELECT COUNT(*) FROM safety_checks WHERE scope_type = 'GROUP' AND scope_id = :id",
                    f.scopeId())).isZero();
        }
    }

    @ParameterizedTest
    @EnumSource(ScopeType.class)
    @DisplayName("テンプレート: 在籍行が残る GUEST は一覧 403 SAFETY_010、詳細・更新は不在と同じ 404 SAFETY_006。一般メンバー・システム既定は不変")
    void 在籍行が残るGUESTはテンプレートを扱えない(ScopeType scopeType) throws Exception {
        SafetyCheckTestFixtures f = SafetyCheckTestFixtures.create(em, scopeType);
        SafetyCheckTemplateEntity own = SafetyCheckTemplateEntity.builder()
                .scopeType(SafetyCheckScopeType.valueOf(scopeType.name())).scopeId(f.scopeId())
                .templateName("自前").title("自前").message("本文").build();
        SafetyCheckTemplateEntity system = SafetyCheckTemplateEntity.builder()
                .templateName("既定").title("既定").message("本文").isSystemDefault(true).build();
        em.persist(own);
        em.persist(system);
        String one = BASE + "/templates/{id}";
        long absent = own.getId() + ABSENT_OFFSET;
        Map<String, Object> update = Map.of("title", "書き換え");

        assertThat(send(f.guestId(), templatesRequest(scopeType.name(), f.scopeId()))).startsWith("403|SAFETY_010|");
        for (Long stranger : List.of(f.guestId(), f.outsiderId(), f.leftMemberId())) {
            String read = send(stranger, get(one, own.getId()));
            assertThat(read).startsWith("404|SAFETY_006|").isEqualTo(send(stranger, get(one, absent)));
            String write = send(stranger, json(patch(one, own.getId()), update));
            assertThat(write).startsWith("404|SAFETY_006|")
                    .isEqualTo(send(stranger, json(patch(one, absent), update)));
        }
        assertThat(count("SELECT COUNT(*) FROM safety_check_templates WHERE id = :id AND title = '自前'",
                own.getId())).isEqualTo(1);

        call(f.guestId(), get(one, system.getId()), 200);
        assertThat(send(f.guestId(), templatesRequest("不正", f.scopeId()))).startsWith("400|SAFETY_005|");
        call(f.memberAId(), templatesRequest(scopeType.name(), f.scopeId()), 200);
        call(f.memberAId(), get(one, own.getId()), 200);
        assertThat(send(f.memberAId(), json(patch(one, own.getId()), update))).startsWith("403|SAFETY_010|");
        call(f.adminId(), json(patch(one, own.getId()), update), 200);
    }

    @ParameterizedTest
    @EnumSource(ScopeType.class)
    @DisplayName("フォローアップ更新: 在籍する管理者以外は回答した本人・一般メンバー・GUEST・在籍行の無い ADMIN / DEPUTY_ADMIN も含め、不在と同じ 404 SAFETY_008（要支援者の有無を見分けさせない）")
    void フォローアップは管理者以外に存在を見せない(ScopeType scopeType) throws Exception {
        SafetyCheckTestFixtures f = SafetyCheckTestFixtures.create(em, scopeType);
        SafetyCheckTestFixtures other = SafetyCheckTestFixtures.create(em, scopeType);
        long id = create(f, false).path("id").asLong();
        respond(f.memberBId(), id, "NEED_SUPPORT", null, 201);
        em.flush();
        long followupId = count("SELECT fu.id FROM safety_response_followups fu JOIN safety_responses r "
                + "ON r.id = fu.safety_response_id WHERE r.safety_check_id = :id", id);
        String url = BASE + "/followups/{id}";
        Map<String, Object> body = Map.of("followupStatus", "COMPLETED");

        for (Long userId : List.of(f.memberAId(), f.memberBId(), f.supporterId(), f.guestId(), f.outsiderId(),
                f.leftMemberId(), f.roleOnlyId(), other.adminId())) {
            String refused = send(userId, json(patch(url, followupId), body));
            assertThat(refused).startsWith("404|SAFETY_008|")
                    .isEqualTo(send(userId, json(patch(url, followupId + ABSENT_OFFSET), body)));
        }
        assertThat(count("SELECT COUNT(*) FROM safety_response_followups WHERE id = :id "
                + "AND followup_status = 'PENDING'", followupId)).isEqualTo(1);
        call(f.adminId(), json(patch(url, followupId), body), 200);

        // ADMIN ロールが残っていても、在籍を閉じれば更新できない
        assertThat(executeOnMembership(f, f.adminId(), "SET m.left_at = c.created_at", id)).isEqualTo(1);
        Map<String, Object> reopen = Map.of("followupStatus", "IN_PROGRESS");
        assertThat(send(f.adminId(), json(patch(url, followupId), reopen))).startsWith("404|SAFETY_008|")
                .isEqualTo(send(f.adminId(), json(patch(url, followupId + ABSENT_OFFSET), reopen)));
        assertThat(count("SELECT COUNT(*) FROM safety_response_followups WHERE id = :id "
                + "AND followup_status = 'COMPLETED'", followupId)).isEqualTo(1);
    }

    /** 実在 ID への応答が、絶対値（404 SAFETY_001）でも不在 ID への応答との比較でもそろう。 */
    private void assertManagementConcealed(SafetyCheckTestFixtures f, List<Long> userIds, long id) throws Exception {
        for (Long userId : userIds) {
            List<MockHttpServletRequestBuilder> real = managementRequests(f, id);
            List<MockHttpServletRequestBuilder> absent = managementRequests(f, id + ABSENT_OFFSET);
            for (int i = 0; i < real.size(); i++) {
                String refused = send(userId, real.get(i));
                assertThat(refused).as("操作 %d・利用者 %d", i, userId).startsWith("404|SAFETY_001|");
                assertThat(refused).as("操作 %d・利用者 %d", i, userId).isEqualTo(send(userId, absent.get(i)));
            }
        }
    }

    private void assertManagementAllowed(SafetyCheckTestFixtures f, Long userId, long id) throws Exception {
        call(userId, get(BASE + "/{id}/results", id), 200);
        call(userId, get(BASE + "/{id}/unresponded", id), 200);
        call(userId, json(post(BASE + "/{id}/respond/bulk", id), bulkBody(f.memberAId())), 201);
        call(userId, post(BASE + "/{id}/remind", id), 204);
        call(userId, post(BASE + "/{id}/close", id), 200);
    }

    private List<MockHttpServletRequestBuilder> managementRequests(SafetyCheckTestFixtures f, long id)
            throws Exception {
        return List.of(get(BASE + "/{id}/results", id), get(BASE + "/{id}/unresponded", id),
                json(post(BASE + "/{id}/respond/bulk", id), bulkBody(f.memberBId())),
                post(BASE + "/{id}/remind", id), post(BASE + "/{id}/close", id));
    }

    private static MockHttpServletRequestBuilder templatesRequest(String scopeType, Long scopeId) {
        return get(BASE + "/templates").param("scopeType", scopeType).param("scopeId", String.valueOf(scopeId));
    }

    /** 状態・最後のリマインド・回答数。 */
    private List<Object> checkState(long id) {
        em.flush();
        Object[] row = (Object[]) em.createNativeQuery("SELECT CAST(status AS CHAR), last_reminder_at, "
                        + "(SELECT COUNT(*) FROM safety_responses WHERE safety_check_id = :id) "
                        + "FROM safety_checks WHERE id = :id").setParameter("id", id).getSingleResult();
        return java.util.Arrays.asList(row);
    }

    private long count(String sql, long id) {
        em.flush();
        return ((Number) em.createNativeQuery(sql).setParameter("id", id).getSingleResult()).longValue();
    }

    @ParameterizedTest
    @EnumSource(ScopeType.class)
    @DisplayName("AC-7: 発動後・終了後に加入した人は未回答者に出ない（同じ秒の加入は落とさない）。受付中なら回答はできる")
    void 発動後の加入者は未回答者に出ない(ScopeType scopeType) throws Exception {
        SafetyCheckTestFixtures f = SafetyCheckTestFixtures.create(em, scopeType);
        long id = create(f, false).path("id").asLong();
        joinAt(f, f.outsiderId(), "TIMESTAMPADD(SECOND, 1, c.created_at)", id);
        // 在籍 B は発動と同じ秒のうちに（発動時刻より後のマイクロ秒で）記録されている
        updateJoinedAt(f, f.memberBId(),
                "TIMESTAMPADD(MICROSECOND, 999999 - MICROSECOND(c.created_at), c.created_at)", id);

        assertUnresponded(f, id, f.adminId(), f.memberAId(), f.memberBId(), f.supporterId());

        respond(f.outsiderId(), id, "SAFE", null, 201);
        assertThat(results(f, id).path("respondedCount").asLong()).isEqualTo(1);
        assertUnresponded(f, id, f.adminId(), f.memberAId(), f.memberBId(), f.supporterId());

        call(f.adminId(), post(BASE + "/{id}/close", id), 200);
        joinAt(f, f.leftMemberId(), "TIMESTAMPADD(MINUTE, 1, c.closed_at)", id);
        assertUnresponded(f, id, f.adminId(), f.memberAId(), f.memberBId(), f.supporterId());
    }

    @ParameterizedTest
    @EnumSource(ScopeType.class)
    @DisplayName("AC-7: 発動時に在籍していた人は、いったん退会して再加入しても未回答者に残る。退会したままなら出ない")
    void 再加入した人は未回答者に残る(ScopeType scopeType) throws Exception {
        SafetyCheckTestFixtures f = SafetyCheckTestFixtures.create(em, scopeType);
        long id = create(f, false).path("id").asLong();
        for (Long userId : List.of(f.memberAId(), f.memberBId())) {
            executeOnMembership(f, userId, "SET m.left_at = TIMESTAMPADD(MINUTE, 1, c.created_at)", id);
        }
        joinAt(f, f.memberAId(), "TIMESTAMPADD(MINUTE, 2, c.created_at)", id);

        assertUnresponded(f, id, f.adminId(), f.memberAId(), f.supporterId());
    }

    @Test
    @DisplayName("非公開チーム（MEMBERS_AND_ABOVE）の対象者は正式メンバー以上だけ（SUPPORTER を分母にも未回答者にも含めない）")
    void 非公開チームの対象者は正式メンバー以上() throws Exception {
        SafetyCheckTestFixtures f = SafetyCheckTestFixtures.create(em, ScopeType.TEAM);
        em.createNativeQuery("UPDATE teams SET visibility = 'MEMBERS_AND_ABOVE' WHERE id = :id")
                .setParameter("id", f.scopeId()).executeUpdate();

        JsonNode created = create(f, false);

        assertThat(created.path("totalTargetCount").asInt()).isEqualTo(3);
        assertUnresponded(f, created.path("id").asLong(), f.adminId(), f.memberAId(), f.memberBId());
    }

    @Test
    @DisplayName("手動リマインドは直前から5分以内だと 409 SAFETY_011、ちょうど5分で送れる。設定間隔が長ければそちらに従う")
    void リマインドの連打は拒否する() throws Exception {
        SafetyCheckTestFixtures f = SafetyCheckTestFixtures.create(em, ScopeType.TEAM);
        long id = create(f, false).path("id").asLong();
        call(f.adminId(), post(BASE + "/{id}/remind", id), 204);

        assertCode(call(f.adminId(), post(BASE + "/{id}/remind", id), 409), "SAFETY_011");
        rewindLastReminder(id, 4);
        assertCode(call(f.adminId(), post(BASE + "/{id}/remind", id), 409), "SAFETY_011");
        rewindLastReminder(id, 1);
        call(f.adminId(), post(BASE + "/{id}/remind", id), 204);

        em.createNativeQuery("UPDATE safety_checks SET reminder_interval_minutes = 30 WHERE id = :id")
                .setParameter("id", id).executeUpdate();
        rewindLastReminder(id, 29);
        assertCode(call(f.adminId(), post(BASE + "/{id}/remind", id), 409), "SAFETY_011");
        rewindLastReminder(id, 1);
        call(f.adminId(), post(BASE + "/{id}/remind", id), 204);
    }

    @Test
    @DisplayName("AC-16: 回答メッセージは 200 字まで成功、201 字は 400")
    void メッセージの上限() throws Exception {
        SafetyCheckTestFixtures f = SafetyCheckTestFixtures.create(em, ScopeType.TEAM);
        long id = create(f, false).path("id").asLong();

        respond(f.memberAId(), id, "SAFE", "あ".repeat(201), 400);
        respond(f.memberAId(), id, "SAFE", "あ".repeat(200), 201);

        assertThat(byUser(results(f, id).path("responses"), f.memberAId()).path("message").asText()).hasSize(200);
    }

    @Test
    @DisplayName("AC-15: 一覧の SQL 数は、件数・回答数が増えても変わらない（管理者・一般メンバーとも）")
    void 一覧の照会数は件数に比例しない() throws Exception {
        SafetyCheckTestFixtures f = SafetyCheckTestFixtures.create(em, ScopeType.TEAM);
        createAnswered(f);
        long adminWithOne = countListStatements(f, f.adminId(), 1);
        long memberWithOne = countListStatements(f, f.memberAId(), 1);

        for (int i = 0; i < 5; i++) {
            createAnswered(f);
        }

        assertThat(countListStatements(f, f.adminId(), 6)).isEqualTo(adminWithOne);
        assertThat(countListStatements(f, f.memberAId(), 6)).isEqualTo(memberWithOne);
    }

    // ── 時刻を動かす操作（安否確認の列と同じ基準で動かし、Java の時計を混ぜない） ──

    private void joinAt(SafetyCheckTestFixtures f, Long userId, String timeSql, long checkId) {
        em.createNativeQuery("DELETE FROM memberships WHERE user_id = :uid AND scope_type = :st "
                        + "AND scope_id = :sid AND left_at IS NOT NULL AND :uid = " + f.leftMemberId())
                .setParameter("uid", userId).setParameter("st", f.scopeType().name())
                .setParameter("sid", f.scopeId()).executeUpdate();
        // 退会済みの先の在籍行は joined_at がフィクスチャ作成時の NOW() のままで、同じ秒に 2 行目を作ると本番の一意索引
        // uq_memberships_history (user_id, scope_type, scope_id, joined_at) に反する行になる。left_at は安否確認の
        // created_at 基準で決めてあり AC の意味（発動時に在籍していた）を担うので動かさず、joined_at だけを過去へずらす
        em.flush();
        em.createNativeQuery("UPDATE memberships SET joined_at = TIMESTAMPADD(HOUR, -1, joined_at) WHERE user_id = :uid "
                        + "AND scope_type = :st AND scope_id = :sid AND left_at IS NOT NULL")
                .setParameter("uid", userId).setParameter("st", f.scopeType().name())
                .setParameter("sid", f.scopeId()).executeUpdate();
        Number invertedRows = (Number) em.createNativeQuery("SELECT COUNT(*) FROM memberships WHERE user_id = :uid "
                        + "AND scope_type = :st AND scope_id = :sid AND left_at IS NOT NULL AND joined_at >= left_at")
                .setParameter("uid", userId).setParameter("st", f.scopeType().name())
                .setParameter("sid", f.scopeId()).getSingleResult();
        assertThat(invertedRows.longValue()).isZero();
        MembershipTestHelper.insertMembership(em, userId, f.scopeType(), f.scopeId(), RoleKind.MEMBER);
        updateJoinedAt(f, userId, timeSql, checkId);
    }

    private void updateJoinedAt(SafetyCheckTestFixtures f, Long userId, String timeSql, long checkId) {
        assertThat(executeOnMembership(f, userId, "SET m.joined_at = " + timeSql, checkId)).isEqualTo(1);
    }

    /** 在籍中の行だけを更新する。 */
    private int executeOnMembership(SafetyCheckTestFixtures f, Long userId, String setSql, long checkId) {
        em.flush();
        return em.createNativeQuery("UPDATE memberships m JOIN safety_checks c ON c.id = :cid " + setSql
                        + " WHERE m.user_id = :uid AND m.scope_type = :st AND m.scope_id = :sid AND m.left_at IS NULL")
                .setParameter("cid", checkId).setParameter("uid", userId)
                .setParameter("st", f.scopeType().name()).setParameter("sid", f.scopeId()).executeUpdate();
    }

    private void rewindLastReminder(long id, int minutes) {
        em.flush();
        em.createNativeQuery("UPDATE safety_checks SET last_reminder_at = "
                        + "TIMESTAMPADD(MINUTE, :minutes, last_reminder_at) WHERE id = :id")
                .setParameter("minutes", -minutes).setParameter("id", id).executeUpdate();
    }

    // ── 操作 ─────────────────────────────────────────────────────────────

    private void createAnswered(SafetyCheckTestFixtures f) throws Exception {
        long id = create(f, false).path("id").asLong();
        respond(f.memberAId(), id, "SAFE", null, 201);
        respond(f.memberBId(), id, "SAFE", null, 201);
    }

    private long countListStatements(SafetyCheckTestFixtures f, Long viewerId, int expectedRows) throws Exception {
        em.flush();
        em.clear();
        Statistics stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        boolean originallyEnabled = stats.isStatisticsEnabled();
        try {
            stats.setStatisticsEnabled(true);
            stats.clear();
            JsonNode rows = list(f, viewerId);
            long count = stats.getPrepareStatementCount();
            assertThat(rows).hasSize(expectedRows);
            assertThat(rows).allSatisfy(row -> {
                assertThat(row.has("respondedCount")).isTrue();
                assertThat(row.has("myResponse")).isTrue();
            });
            return count;
        } finally {
            stats.setStatisticsEnabled(originallyEnabled);
        }
    }

    private JsonNode create(SafetyCheckTestFixtures f, boolean drill) throws Exception {
        return call(f.adminId(), json(post(BASE), createBody(f, drill)), 201).path("data");
    }

    private JsonNode list(SafetyCheckTestFixtures f, Long viewerId) throws Exception {
        return call(viewerId, listRequest(f), 200).path("data");
    }

    private MockHttpServletRequestBuilder listRequest(SafetyCheckTestFixtures f) {
        return get(BASE).param("scopeType", f.scopeType().name()).param("scopeId", String.valueOf(f.scopeId()));
    }

    private JsonNode detail(Long viewerId, long id) throws Exception {
        return call(viewerId, get(BASE + "/{id}", id), 200).path("data");
    }

    private JsonNode results(SafetyCheckTestFixtures f, long id) throws Exception {
        return call(f.adminId(), get(BASE + "/{id}/results", id), 200).path("data");
    }

    private JsonNode unresponded(SafetyCheckTestFixtures f, long id) throws Exception {
        return call(f.adminId(), get(BASE + "/{id}/unresponded", id), 200).path("data");
    }

    private JsonNode respond(Long userId, long id, String status, String message, int expected) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", status);
        if (message != null) {
            body.put("message", message);
        }
        return call(userId, json(post(BASE + "/{id}/respond", id), body), expected);
    }

    private static Map<String, Object> createBody(SafetyCheckTestFixtures f, boolean drill) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("title", "地震発生に伴う安否確認");
        body.put("message", "安否を報告してください");
        body.put("scopeType", f.scopeType().name());
        body.put("scopeId", f.scopeId());
        body.put("isDrill", drill);
        return body;
    }

    private static Map<String, Object> bulkBody(Long... userIds) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (Long userId : userIds) {
            items.add(Map.of("userId", userId, "status", "SAFE"));
        }
        return Map.of("items", items);
    }

    private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder builder, Object body) throws Exception {
        return builder.contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body));
    }

    private JsonNode call(Long userId, MockHttpServletRequestBuilder builder, int expectedStatus) throws Exception {
        MvcResult result = perform(userId, builder);
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(result.getResponse().getStatus()).as("応答: %s", body).isEqualTo(expectedStatus);
        return body.isEmpty() ? objectMapper.createObjectNode() : objectMapper.readTree(body);
    }

    /** 応答を「status|error.code|error.message」にする（拒否の応答どうしを丸ごと比べるため）。 */
    private String send(Long userId, MockHttpServletRequestBuilder builder) throws Exception {
        MvcResult result = perform(userId, builder);
        JsonNode error = objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("error");
        return result.getResponse().getStatus() + "|" + error.path("code").asText() + "|"
                + error.path("message").asText();
    }

    private MvcResult perform(Long userId, MockHttpServletRequestBuilder builder) throws Exception {
        em.flush();
        em.clear();
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
        return mockMvc.perform(builder).andReturn();
    }

    // ── 検査 ─────────────────────────────────────────────────────────────

    private static void assertRespondedCount(JsonNode check, long expected) {
        assertThat(check.path("respondedCount").isIntegralNumber()).as("respondedCount が数値: %s", check).isTrue();
        assertThat(check.path("respondedCount").asLong()).isEqualTo(expected);
    }

    private static void assertNoMyResponse(JsonNode check) {
        assertThat(check.has("myResponse")).as("myResponse の項目がある: %s", check).isTrue();
        assertThat(check.path("myResponse").isNull()).isTrue();
    }

    /** 未回答者一覧の顔ぶれと、結果の未回答件数がそろって expected になる。 */
    private void assertUnresponded(SafetyCheckTestFixtures f, long id, Long... expected) throws Exception {
        assertThat(userIds(unresponded(f, id))).containsExactly(sorted(expected));
        assertThat(results(f, id).path("unrespondedCount").asInt()).isEqualTo(expected.length);
    }

    private static void assertCode(JsonNode body, String code) {
        assertThat(body.path("error").path("code").asText()).isEqualTo(code);
    }

    private static JsonNode byUser(JsonNode array, Long userId) {
        for (JsonNode node : array) {
            if (node.path("userId").asLong() == userId) {
                return node;
            }
        }
        throw new AssertionError("userId=" + userId + " が無い: " + array);
    }

    private static List<Long> userIds(JsonNode array) {
        List<Long> ids = new ArrayList<>();
        array.forEach(node -> ids.add(node.path("userId").asLong()));
        return ids;
    }

    private static Long[] sorted(Long... ids) {
        java.util.Arrays.sort(ids);
        return ids;
    }
}
