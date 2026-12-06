package com.mannschaft.app.parking;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.RoleSeedSupport;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261124-2329 試練: 駐車場サブリース申込の車両所有検証・代理入力の API 契約（TEAM / ORGANIZATION 共通部）。
 *
 * <p>正本: {@code docs/features/F09.3_parking.md} サブリース申込 EP。マスター裁定: 他人・不存在・削除済みの
 * vehicleId は 404（PARKING_002）に統一。代理入力は譲渡希望申込（{@link AbstractParkingApplicationVisibilityContractIT}
 * AC-23）とそろえる（申込者は代理対象者・車両照合も対象者・同意スコープ PARKING_APPLICATION・SUPPORTER は 403）。</p>
 *
 * <p>基底 {@link AbstractMySqlIntegrationTest} の MOCK 設定（addFilters=true）をそのまま使い、実 Security フィルタ鎖・
 * 実 Controller・実 AccessControlService・実 MySQL を通す。JUnit の {@code @EnabledIf} は継承されないため派生で再宣言する。</p>
 */
@Transactional
abstract class AbstractParkingSubleaseVehicleOwnershipContractIT extends AbstractMySqlIntegrationTest {

    private static final String SUBLEASE_APP_TYPE = "PARKING_SUBLEASE_APPLICATION";

    @Autowired
    protected MockMvc mockMvc;

    @Autowired
    protected ObjectMapper objectMapper;

    @PersistenceContext
    protected EntityManager em;

    protected Long scopeAId;
    protected Long scopeBId;
    protected Long adminAId;
    protected Long adminBId;
    protected Long memberAId;
    protected Long memberA2Id;
    protected Long outsiderId;
    protected Long spaceA1Id;
    protected Long spaceB1Id;
    /** 代理入力の同意書の有効範囲（組織）。ORGANIZATION は scopeA そのもの、TEAM は scopeA の ACTIVE な親組織。 */
    protected Long consentOrgAId;

    protected abstract String scopeType();

    protected abstract Long insertScope(String name);

    protected abstract String urlSegment();

    protected abstract String emailPrefix();

    /** scopeA への代理入力を許す同意書の組織を用意して返す（TEAM は親組織を作って加盟させる）。 */
    protected abstract Long prepareConsentOrganization(Long scopeId);

    protected final ScopeType membershipScopeType() {
        return ScopeType.valueOf(scopeType());
    }

    protected final String parkingBase(Long scopeId) {
        return "/api/v1/" + urlSegment() + "/" + scopeId + "/parking";
    }

    @BeforeEach
    void setUpSubleaseFixture() {
        RoleSeedSupport.ensureCanonical(em, "ADMIN");

        scopeAId = insertScope("PKSL-" + scopeType() + "-A-" + shortUuid());
        scopeBId = insertScope("PKSL-" + scopeType() + "-B-" + shortUuid());

        adminAId = insertUser(emailPrefix() + "-admin-a");
        adminBId = insertUser(emailPrefix() + "-admin-b");
        memberAId = insertUser(emailPrefix() + "-member-a");
        memberA2Id = insertUser(emailPrefix() + "-member-a2");
        outsiderId = insertUser(emailPrefix() + "-outsider");

        makeAdmin(adminAId, scopeAId);
        makeAdmin(adminBId, scopeBId);
        makeMember(memberAId, scopeAId);
        makeMember(memberA2Id, scopeAId);

        spaceA1Id = insertParkingSpace(scopeAId, "SL-A-01");
        spaceB1Id = insertParkingSpace(scopeBId, "SL-B-01");
        consentOrgAId = prepareConsentOrganization(scopeAId);

        em.flush();
        em.clear();
    }

    // ═════════════════════════════════════════════════════════════════
    // AC1: 他人・不存在・削除済みの車両は 404（PARKING_002）で区別不能
    // ═════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC1: 他人・存在しない・削除済みの vehicleId は status・code・message が完全一致の 404（PARKING_002）・申込も代理記録も残らない")
    void AC1_他人不存在削除済みの車両は404で区別不能() throws Exception {
        Long subleaseId = insertOpenSublease(spaceA1Id, memberA2Id);
        Long othersVehicle = insertVehicle(memberA2Id);
        Long deletedVehicle = insertVehicle(memberAId);
        long missingVehicle = deletedVehicle + 900_000L;
        em.createNativeQuery("UPDATE registered_vehicles SET deleted_at = NOW() WHERE id = :id")
                .setParameter("id", deletedVehicle).executeUpdate();
        em.flush();

        MvcResult others = applySublease(memberAId, subleaseId, othersVehicle);
        MvcResult missing = applySublease(memberAId, subleaseId, missingVehicle);
        MvcResult deleted = applySublease(memberAId, subleaseId, deletedVehicle);

        for (MvcResult r : List.of(others, missing, deleted)) {
            assertThat(r.getResponse().getStatus()).isEqualTo(404);
            assertThat(errorCode(r)).isEqualTo("PARKING_002");
        }
        JsonNode e1 = objectMapper.readTree(others.getResponse().getContentAsString()).path("error");
        JsonNode e2 = objectMapper.readTree(missing.getResponse().getContentAsString()).path("error");
        JsonNode e3 = objectMapper.readTree(deleted.getResponse().getContentAsString()).path("error");
        assertThat(e1.path("message").asText()).isNotBlank().isEqualTo(e2.path("message").asText())
                .isEqualTo(e3.path("message").asText());
        assertThat(e1).as("エラー本文全体が一致（存在オラクル封じ）").isEqualTo(e2).isEqualTo(e3);
        assertThat(countSubleaseApplications()).as("404 のとき申込行は作られない").isZero();
        assertThat(countProxyRecords()).isZero();
    }

    // ═════════════════════════════════════════════════════════════════
    // AC2: 本人の車両なら 201・申込者は本人
    // ═════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC2: 本人の車両なら 201・申込者は本人・代理記録なし")
    void AC2_本人の車両なら201() throws Exception {
        Long subleaseId = insertOpenSublease(spaceA1Id, memberA2Id);
        Long ownVehicle = insertVehicle(memberAId);
        em.flush();

        MvcResult r = applySublease(memberAId, subleaseId, ownVehicle);

        assertThat(r.getResponse().getStatus()).as("応答: %s", r.getResponse().getContentAsString()).isEqualTo(201);
        JsonNode data = objectMapper.readTree(r.getResponse().getContentAsString()).path("data");
        assertThat(data.path("userId").asLong()).isEqualTo(memberAId);
        assertThat(data.path("vehicleId").asLong()).isEqualTo(ownVehicle);
        assertThat(countSubleaseApplicationsOf(memberAId)).isEqualTo(1L);
        assertThat(countProxyRecords()).isZero();
    }

    // ═════════════════════════════════════════════════════════════════
    // AC3: 代理入力
    // ═════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC3: 代理入力は対象者の車両で 201・申込者は代理対象者・代理記録あり（代理者の申込は作られない）")
    void AC3_代理入力は対象者の車両で201() throws Exception {
        Long subleaseId = insertOpenSublease(spaceA1Id, memberA2Id);
        Long subjectVehicle = insertVehicle(memberAId);
        Long consentId = insertProxyConsent(memberAId, adminAId, "PARKING_APPLICATION");
        em.flush();

        MvcResult r = applySubleaseAsProxy(adminAId, memberAId, consentId, subleaseId, subjectVehicle);

        assertThat(r.getResponse().getStatus()).as("応答: %s", r.getResponse().getContentAsString()).isEqualTo(201);
        JsonNode data = objectMapper.readTree(r.getResponse().getContentAsString()).path("data");
        assertThat(data.path("userId").asLong()).as("申込者は代理者ではなく代理対象者").isEqualTo(memberAId);
        assertThat(countSubleaseApplicationsOf(adminAId)).isZero();
        Number records = (Number) em.createNativeQuery(
                        "SELECT COUNT(*) FROM proxy_input_records WHERE target_entity_type = :t "
                                + "AND target_entity_id = :id AND subject_user_id = :s AND proxy_user_id = :p")
                .setParameter("t", SUBLEASE_APP_TYPE)
                .setParameter("id", data.path("id").asLong())
                .setParameter("s", memberAId)
                .setParameter("p", adminAId)
                .getSingleResult();
        assertThat(records.longValue()).as("代理記録が残る").isEqualTo(1L);

        // F14.1: 代理実行は監査ログ PROXY_INPUT_EXECUTED にも残り、代理記録 ID（source_id）から引ける
        Long recordId = ((Number) em.createNativeQuery(
                        "SELECT id FROM proxy_input_records WHERE target_entity_type = :t AND target_entity_id = :id")
                .setParameter("t", SUBLEASE_APP_TYPE)
                .setParameter("id", data.path("id").asLong())
                .getSingleResult()).longValue();
        Number audits = (Number) em.createNativeQuery(
                        "SELECT COUNT(*) FROM audit_logs WHERE event_type = 'PROXY_INPUT_EXECUTED' "
                                + "AND JSON_UNQUOTE(JSON_EXTRACT(metadata, '$.source')) = 'PROXY_INPUT_RECORD' "
                                + "AND JSON_EXTRACT(metadata, '$.source_id') = :rid "
                                + "AND user_id = :p AND target_user_id = :s AND organization_id = :org")
                .setParameter("rid", recordId)
                .setParameter("p", adminAId)
                .setParameter("s", memberAId)
                .setParameter("org", consentOrgAId)
                .getSingleResult();
        assertThat(audits.longValue()).as("代理実行の監査ログ").isEqualTo(1L);
    }

    @Test
    @DisplayName("AC6: 別の組織で承認された同意書での代理入力は 403（COMMON_002）・申込も代理記録も監査も残らない")
    void AC6_別組織の同意書は403() throws Exception {
        Long subleaseId = insertOpenSublease(spaceA1Id, memberA2Id);
        Long subjectVehicle = insertVehicle(memberAId);
        Long otherOrg = insertOrganization("PKSL-OTHER-ORG-" + shortUuid());
        Long foreignConsent = insertProxyConsent(memberAId, adminAId, "PARKING_APPLICATION", otherOrg);
        em.flush();

        MvcResult r = applySubleaseAsProxy(adminAId, memberAId, foreignConsent, subleaseId, subjectVehicle);

        assertThat(r.getResponse().getStatus()).as("応答: %s", r.getResponse().getContentAsString()).isEqualTo(403);
        assertThat(errorCode(r)).as("同意スコープ不足と同じ拒否").isEqualTo("COMMON_002");
        assertThat(countSubleaseApplications()).isZero();
        assertThat(countProxyRecords()).isZero();
        Number audits = (Number) em.createNativeQuery(
                        "SELECT COUNT(*) FROM audit_logs WHERE event_type = 'PROXY_INPUT_EXECUTED' AND target_user_id = :s")
                .setParameter("s", memberAId)
                .getSingleResult();
        assertThat(audits.longValue()).isZero();
    }

    @Test
    @DisplayName("AC3: 代理者本人の車両は 404、同意スコープ不足・資格不足（対象者が非所属・SUPPORTER）は 403・申込も代理記録も残らない")
    void AC3_代理入力の異常系() throws Exception {
        Long subleaseId = insertOpenSublease(spaceA1Id, memberA2Id);
        Long proxyOwnVehicle = insertVehicle(adminAId);
        Long consentOk = insertProxyConsent(memberAId, adminAId, "PARKING_APPLICATION");
        Long surveyConsent = insertProxyConsent(memberA2Id, adminAId, "SURVEY");
        Long subjectVehicle2 = insertVehicle(memberA2Id);
        Long outsiderVehicle = insertVehicle(outsiderId);
        Long outsiderConsent = insertProxyConsent(outsiderId, adminAId, "PARKING_APPLICATION");
        Long supporter = insertUser(emailPrefix() + "-proxy-supporter");
        makeSupporter(supporter, scopeAId);
        Long supporterVehicle = insertVehicle(supporter);
        Long supporterConsent = insertProxyConsent(supporter, adminAId, "PARKING_APPLICATION");
        em.flush();

        assertThat(applySubleaseAsProxy(adminAId, memberAId, consentOk, subleaseId, proxyOwnVehicle)
                .getResponse().getStatus()).as("代理者の車両").isEqualTo(404);
        assertThat(applySubleaseAsProxy(adminAId, memberA2Id, surveyConsent, subleaseId, subjectVehicle2)
                .getResponse().getStatus()).as("同意スコープ不足").isEqualTo(403);
        assertThat(applySubleaseAsProxy(adminAId, outsiderId, outsiderConsent, subleaseId, outsiderVehicle)
                .getResponse().getStatus()).as("非所属の対象者").isEqualTo(403);
        assertThat(applySubleaseAsProxy(adminAId, supporter, supporterConsent, subleaseId, supporterVehicle)
                .getResponse().getStatus()).as("SUPPORTER の対象者").isEqualTo(403);
        assertThat(countSubleaseApplications()).isZero();
        assertThat(countProxyRecords()).isZero();
    }

    // ═════════════════════════════════════════════════════════════════
    // AC4: 入力検証・別スコープ・非所属
    // ═════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC4: vehicleId 欠落は 400・申込は作られない")
    void AC4_vehicleId欠落は400() throws Exception {
        Long subleaseId = insertOpenSublease(spaceA1Id, memberA2Id);
        em.flush();

        MvcResult r = mockMvc.perform(as(memberAId, post(parkingBase(scopeAId) + "/subleases/" + subleaseId + "/apply")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))).andReturn();

        assertThat(r.getResponse().getStatus()).as("応答: %s", r.getResponse().getContentAsString()).isEqualTo(400);
        assertThat(countSubleaseApplications()).isZero();
    }

    @Test
    @DisplayName("AC4: 別スコープの募集 ID は存在しない募集 ID と同じ 404（本人の車両でも）・申込は作られない")
    void AC4_別スコープの募集は不存在と同じ404() throws Exception {
        Long inB = insertOpenSublease(spaceB1Id, adminBId);
        Long ownVehicle = insertVehicle(memberAId);
        em.flush();

        MvcResult cross = applySublease(memberAId, inB, ownVehicle);
        MvcResult missing = applySublease(memberAId, inB + 900_000L, ownVehicle);

        assertThat(cross.getResponse().getStatus()).isEqualTo(404);
        assertThat(missing.getResponse().getStatus()).isEqualTo(404);
        assertThat(objectMapper.readTree(cross.getResponse().getContentAsString()).path("error"))
                .isEqualTo(objectMapper.readTree(missing.getResponse().getContentAsString()).path("error"));
        assertThat(countSubleaseApplications()).isZero();
    }

    @Test
    @DisplayName("AC4: 非所属（他スコープの ADMIN・無関係ユーザー）は 403・申込は作られない")
    void AC4_非所属は403() throws Exception {
        Long subleaseId = insertOpenSublease(spaceA1Id, memberA2Id);
        Long outsiderVehicle = insertVehicle(outsiderId);
        Long adminBVehicle = insertVehicle(adminBId);
        em.flush();

        assertThat(applySublease(outsiderId, subleaseId, outsiderVehicle).getResponse().getStatus()).isEqualTo(403);
        assertThat(applySublease(adminBId, subleaseId, adminBVehicle).getResponse().getStatus()).isEqualTo(403);
        assertThat(countSubleaseApplications()).isZero();
    }

    // ═════════════════════════════════════════════════════════════════
    // AC5: SUPPORTER（譲渡希望申込 AC-23 と同じ）
    // ═════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC5: SUPPORTER のサブリース申込は 403（COMMON_002）・自分の車両でも不可・申込は作られない")
    void AC5_SUPPORTERの申込は403() throws Exception {
        Long subleaseId = insertOpenSublease(spaceA1Id, memberA2Id);
        Long supporter = insertUser(emailPrefix() + "-supporter");
        makeSupporter(supporter, scopeAId);
        Long ownVehicle = insertVehicle(supporter);
        em.flush();

        MvcResult r = applySublease(supporter, subleaseId, ownVehicle);

        assertThat(r.getResponse().getStatus()).isEqualTo(403);
        assertThat(errorCode(r)).isEqualTo("COMMON_002");
        assertThat(countSubleaseApplicationsOf(supporter)).isZero();
    }

    // ═════════════════════════════════════════════════════════════════
    // HTTP ヘルパー
    // ═════════════════════════════════════════════════════════════════

    protected MockHttpServletRequestBuilder as(Long userId, MockHttpServletRequestBuilder builder) {
        return builder.with(authentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of())));
    }

    private MvcResult applySublease(Long userId, Long subleaseId, Long vehicleId) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("vehicleId", vehicleId);
        return mockMvc.perform(as(userId, post(parkingBase(scopeAId) + "/subleases/" + subleaseId + "/apply")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body)))).andReturn();
    }

    private MvcResult applySubleaseAsProxy(Long proxyUserId, Long subjectUserId, Long consentId,
                                           Long subleaseId, Long vehicleId) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("vehicleId", vehicleId);
        return mockMvc.perform(as(proxyUserId, post(parkingBase(scopeAId) + "/subleases/" + subleaseId + "/apply")
                .header("X-Proxy-For-User-Id", subjectUserId.toString())
                .header("X-Proxy-Consent-Id", consentId.toString())
                .header("X-Proxy-Input-Source", "PAPER_FORM")
                .header("X-Proxy-Original-Storage", "cabinet-A-2026")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body)))).andReturn();
    }

    protected String errorCode(MvcResult r) throws Exception {
        return objectMapper.readTree(r.getResponse().getContentAsString()).path("error").path("code").asText();
    }

    // ═════════════════════════════════════════════════════════════════
    // DB fixture ヘルパー
    // ═════════════════════════════════════════════════════════════════

    protected static String shortUuid() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    protected void makeAdmin(Long userId, Long scopeId) {
        MembershipTestHelper.insertMembership(em, userId, membershipScopeType(), scopeId, RoleKind.MEMBER);
        boolean team = "TEAM".equals(scopeType());
        MembershipTestHelper.insertUserRole(em, userId, "ADMIN", team ? scopeId : null, team ? null : scopeId);
    }

    protected void makeMember(Long userId, Long scopeId) {
        MembershipTestHelper.insertMembership(em, userId, membershipScopeType(), scopeId, RoleKind.MEMBER);
    }

    protected void makeSupporter(Long userId, Long scopeId) {
        MembershipTestHelper.insertMembership(em, userId, membershipScopeType(), scopeId, RoleKind.SUPPORTER);
    }

    protected Long insertUser(String localPart) {
        String email = localPart + "-" + shortUuid() + "@example.com";
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, 'PKSL', 'テスト', 'PKサブリーステスト', 'ACTIVE', "
                                + "1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, "
                                + "NOW(), NOW())")
                .setParameter("email", email)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM users WHERE email = :email")
                .setParameter("email", email)
                .getSingleResult()).longValue();
    }

    protected Long insertParkingSpace(Long scopeId, String spaceNumber) {
        em.createNativeQuery(
                        "INSERT INTO parking_spaces (scope_type, scope_id, space_number, space_type, "
                                + "status, application_status, created_by, created_at, updated_at) "
                                + "VALUES (:st, :sid, :num, 'INDOOR', 'VACANT', 'ACCEPTING', :createdBy, NOW(), NOW())")
                .setParameter("createdBy", adminAId != null ? adminAId : adminBId)
                .setParameter("st", scopeType())
                .setParameter("sid", scopeId)
                .setParameter("num", spaceNumber)
                .executeUpdate();
        return ((Number) em.createNativeQuery(
                        "SELECT id FROM parking_spaces WHERE scope_type = :st AND scope_id = :sid AND space_number = :num")
                .setParameter("st", scopeType())
                .setParameter("sid", scopeId)
                .setParameter("num", spaceNumber)
                .getSingleResult()).longValue();
    }

    protected Long insertVehicle(Long ownerUserId) {
        em.createNativeQuery(
                        "INSERT INTO registered_vehicles (user_id, vehicle_type, plate_number, plate_number_hash, "
                                + "created_at, updated_at) "
                                + "VALUES (:uid, 'CAR', :plate, SHA2(UUID(), 256), NOW(), NOW())")
                .setParameter("uid", ownerUserId)
                .setParameter("plate", ("ENC-PLATE-" + shortUuid()).getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT MAX(id) FROM registered_vehicles WHERE user_id = :uid")
                .setParameter("uid", ownerUserId).getSingleResult()).longValue();
    }

    /** 区画の割当と、その割当による OPEN のサブリース募集を作る。 */
    protected Long insertOpenSublease(Long spaceId, Long offeredBy) {
        em.createNativeQuery(
                        "INSERT INTO parking_assignments (space_id, user_id, assigned_by, assigned_at, created_at, updated_at) "
                                + "VALUES (:spaceId, :userId, :assignedBy, NOW(), NOW(), NOW())")
                .setParameter("spaceId", spaceId)
                .setParameter("userId", offeredBy)
                .setParameter("assignedBy", adminAId)
                .executeUpdate();
        Long assignmentId = ((Number) em.createNativeQuery("SELECT MAX(id) FROM parking_assignments")
                .getSingleResult()).longValue();
        em.createNativeQuery(
                        "INSERT INTO parking_subleases (space_id, assignment_id, offered_by, title, price_per_month, "
                                + "payment_method, available_from, status, created_at, updated_at) "
                                + "VALUES (:spaceId, :assignmentId, :offeredBy, '貸します', 10000, 'DIRECT', "
                                + "CURDATE(), 'OPEN', NOW(), NOW())")
                .setParameter("spaceId", spaceId)
                .setParameter("assignmentId", assignmentId)
                .setParameter("offeredBy", offeredBy)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT MAX(id) FROM parking_subleases").getSingleResult()).longValue();
    }

    /** 承認済み・有効期間内の代理入力同意書を、指定の機能スコープ 1 つだけで作る（有効範囲は scopeA に及ぶ組織）。 */
    private Long insertProxyConsent(Long subjectUserId, Long proxyUserId, String featureScope) {
        return insertProxyConsent(subjectUserId, proxyUserId, featureScope, consentOrgAId);
    }

    /** 承認済み・有効期間内の代理入力同意書を、指定の機能スコープ 1 つ・指定の組織で作る。 */
    private Long insertProxyConsent(Long subjectUserId, Long proxyUserId, String featureScope, Long organizationId) {
        em.createNativeQuery(
                        "INSERT INTO proxy_input_consents (subject_user_id, proxy_user_id, organization_id, "
                                + "consent_method, effective_from, effective_until, approved_by_user_id, approved_at, "
                                + "created_at, updated_at) "
                                + "VALUES (:subject, :proxy, :org, 'PAPER_SIGNED', DATE_SUB(CURDATE(), INTERVAL 1 DAY), "
                                + "DATE_ADD(CURDATE(), INTERVAL 30 DAY), :approver, NOW(), NOW(), NOW())")
                .setParameter("subject", subjectUserId)
                .setParameter("proxy", proxyUserId)
                .setParameter("org", organizationId)
                .setParameter("approver", adminBId)
                .executeUpdate();
        Long consentId = ((Number) em.createNativeQuery(
                        "SELECT MAX(id) FROM proxy_input_consents WHERE subject_user_id = :s AND proxy_user_id = :p")
                .setParameter("s", subjectUserId).setParameter("p", proxyUserId).getSingleResult()).longValue();
        em.createNativeQuery(
                        "INSERT INTO proxy_input_consent_scopes (proxy_input_consent_id, feature_scope, created_at) "
                                + "VALUES (:cid, :scope, NOW())")
                .setParameter("cid", consentId)
                .setParameter("scope", featureScope)
                .executeUpdate();
        return consentId;
    }

    protected Long insertOrganization(String name) {
        em.createNativeQuery(
                        "INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                                + "supporter_enabled, version, slug, created_at, updated_at) "
                                + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, "
                                + "CONCAT('s-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }

    protected long countSubleaseApplications() {
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM parking_sublease_applications")
                .getSingleResult()).longValue();
    }

    protected long countSubleaseApplicationsOf(Long userId) {
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM parking_sublease_applications WHERE user_id = :uid")
                .setParameter("uid", userId).getSingleResult()).longValue();
    }

    protected long countProxyRecords() {
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM proxy_input_records WHERE target_entity_type = :t")
                .setParameter("t", SUBLEASE_APP_TYPE).getSingleResult()).longValue();
    }
}
