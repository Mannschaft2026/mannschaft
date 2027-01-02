package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.event.EventScopeType;
import com.mannschaft.app.event.EventStatus;
import com.mannschaft.app.event.entity.EventEntity;
import com.mannschaft.app.event.repository.EventRepository;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-W9: イベント（詳細・一覧・出欠集計・出欠一覧・解散状態・点呼候補・点呼履歴・事前通知一覧）の
 * 親チーム上限 Matrix IT（F00 §20.9 AC-0159-25 への寄与）。
 *
 * <p>非公開チーム（{@code MEMBERS_AND_ABOVE}）では ADMIN / DEPUTY_ADMIN / MEMBER だけが読める。在籍サポーター（是正前データ）・
 * ゲスト・部外者・他チーム・他組織は部外者と同一応答。管理者専用の経路は、在籍を失いロールだけが残った ADMIN にも上限を AND する。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-W9 event の親チーム上限 Matrix IT（AC-0159-25）")
class EventScopeContentAccessMatrixIT extends AbstractW9ScopeContentMatrixIT {

    @Autowired private EventRepository eventRepository;
    @Autowired private PlatformTransactionManager tm;

    private Long eventId;
    /** 別チームのイベント（URL のチームで引く越境の確認用）。 */
    private Long otherTeamEventId;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "event.yaml");
    }

    @Override
    protected String resolveParam(String name, String value) {
        return switch (value) {
            case "@event" -> String.valueOf(eventId);
            default -> super.resolveParam(name, value);
        };
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        eventId = eventRepository.save(event(fx.teamId, fx.user(Actor.ADMIN))).getId();
        otherTeamEventId = eventRepository.save(event(fx.otherTeamId, fx.user(Actor.OTHER_TEAM_MEMBER))).getId();
    }

    private static EventEntity event(Long teamId, Long createdBy) {
        return EventEntity.builder().scopeType(EventScopeType.TEAM).scopeId(teamId)
                .slug("w9-" + UUID.randomUUID().toString().substring(0, 12))
                .status(EventStatus.PUBLISHED).createdBy(createdBy).build();
    }

    /** 作成したテストデータだけを消す（フィクスチャ本体の後始末は基底クラス）。 */
    @AfterEach
    void deleteSeededRows() {
        if (fixture == null) {
            return;
        }
        new TransactionTemplate(tm).executeWithoutResult(t -> em.createNativeQuery(
                        "DELETE FROM events WHERE scope_type = 'TEAM' AND scope_id IN (:ids)")
                .setParameter("ids", List.of(fixture.teamId, fixture.otherTeamId)).executeUpdate());
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }

    @Test
    @DisplayName("AC-0159-25: 在籍を失いロールだけが残った ADMIN は、非公開チームの管理者専用の閲覧（点呼候補・点呼履歴・事前通知）を部外者と同一応答で拒否される")
    void 在籍なしロール残存の管理者は管理者専用の閲覧もできない() throws Exception {
        Long roleOnly = createRoleOnlyTeamAdmin(fixture.teamId);
        for (String path : List.of("/api/v1/teams/{teamId}/events/{eventId}/roll-call/candidates",
                "/api/v1/teams/{teamId}/events/{eventId}/roll-call/sessions",
                "/api/v1/teams/{teamId}/events/{eventId}/advance-notices")) {
            ScopeContentMatrixTable.Route route = new ScopeContentMatrixTable.Route("adhoc", "GET", path,
                    java.util.Map.of("eventId", "@event"), java.util.Map.of());
            Response outsider = perform(route, Actor.OUTSIDER);
            Response roleOnlyAdmin = performAsUser(route, roleOnly);
            assertThat(isRejection(outsider)).as("%s 部外者は拒否: %s", path, outsider).isTrue();
            assertThat(sameAsOutsider(roleOnlyAdmin, outsider))
                    .as("%s ロールだけ残った ADMIN は部外者と同一応答: actual=%s outsider=%s", path, roleOnlyAdmin, outsider)
                    .isTrue();
            // 対照: 在籍のある ADMIN は従来どおり読める
            assertThat(perform(route, Actor.ADMIN).status()).as("%s 対照（在籍のある ADMIN）", path).isEqualTo(200);
        }
        // 対照: 公開チームならロールだけの ADMIN は従来どおり通る（公開チームの結果は本戦役前と同一）
        setTeamVisibility("SUPPORTERS_AND_ABOVE");
        ScopeContentMatrixTable.Route candidates = new ScopeContentMatrixTable.Route("adhoc", "GET",
                "/api/v1/teams/{teamId}/events/{eventId}/roll-call/candidates", java.util.Map.of("eventId", "@event"),
                java.util.Map.of());
        assertThat(performAsUser(candidates, roleOnly).status()).as("公開チームでは従来どおり 200").isEqualTo(200);
    }

    @Test
    @DisplayName("AC-0159-25: 別チームのイベント ID を URL のチームで引くと、非公開チームの ADMIN にも不在 ID と同一の 404（越境の確認）")
    void 別チームのイベントIDは不在と同一の404() throws Exception {
        for (String tail : List.of("", "/rsvp-responses", "/rsvp-responses/summary", "/dismissal/status")) {
            ScopeContentMatrixTable.Route other = adhoc("/api/v1/teams/{teamId}/events/" + otherTeamEventId + tail);
            ScopeContentMatrixTable.Route absent = adhoc("/api/v1/teams/{teamId}/events/" + 987_654_321L + tail);
            Response crossScope = perform(other, Actor.ADMIN);
            Response notFound = perform(absent, Actor.ADMIN);
            assertThat(crossScope.status()).as("%s 別チームのイベントは 404: %s", tail, crossScope).isEqualTo(404);
            assertThat(sameAsOutsider(crossScope, notFound)).as("%s 不在 ID と同一応答", tail).isTrue();
        }
    }

    @Test
    @DisplayName("AC-0159-25: 上限越えの在籍サポーターには、存在するイベントでも不在のイベントでも同一の拒否（イベント ID の実在を判別させない）")
    void 上限越えは実在と不在を判別させない() throws Exception {
        for (Actor actor : List.of(Actor.SUPPORTER, Actor.OUTSIDER)) {
            Response existing = perform(adhoc("/api/v1/teams/{teamId}/events/" + eventId), actor);
            Response absent = perform(adhoc("/api/v1/teams/{teamId}/events/" + 987_654_321L), actor);
            assertThat(isRejection(existing)).as("%s 実在 ID は拒否: %s", actor, existing).isTrue();
            assertThat(sameAsOutsider(existing, absent)).as("%s 実在と不在で応答が同一: existing=%s absent=%s", actor,
                    existing, absent).isTrue();
        }
    }

    @Test
    @DisplayName("§3.6（戦役 Z-A PR3）: 非所属の SYSTEM_ADMIN はイベント一覧を部外者と同一応答で拒否される（状態・エラーコード・本文まで一致）")
    void 非所属のシステム管理者のイベント一覧は部外者と同一() throws Exception {
        // main #5590 の canAccessScopeContentOrSystemAdmin（SYSTEM_ADMIN の無条件通過）を Z-A PR3 で撤去し、
        // canAccessScopeContent へ一本化した。SYSTEM_ADMIN はチーム・組織に入らない運用管理専用（マスター決定 2026-12-11）。
        ScopeContentMatrixTable.Route route = new ScopeContentMatrixTable.Route("adhoc", "GET",
                "/api/v1/teams/{teamId}/events", java.util.Map.of(), java.util.Map.of());
        Response outsider = perform(route, Actor.OUTSIDER);
        Response sysAdmin = perform(route, Actor.SYSTEM_ADMIN);
        assertThat(isRejection(outsider)).as("部外者は拒否: %s", outsider).isTrue();
        assertThat(sameAsOutsider(sysAdmin, outsider))
                .as("非所属の SYSTEM_ADMIN は部外者と同一応答: actual=%s outsider=%s", sysAdmin, outsider).isTrue();
        assertThat(objectMapper.readTree(sysAdmin.body())).as("本文も部外者と完全一致")
                .isEqualTo(objectMapper.readTree(outsider.body()));
    }

    @Test
    @DisplayName("§3.6（Z-C1）: 非所属の SYSTEM_ADMIN は点呼履歴（管理者向けの閲覧）を部外者と同一応答で拒否される（状態・エラーコード・本文まで一致）")
    void 非所属のシステム管理者の点呼履歴は部外者と同一() throws Exception {
        // main #5590 が EventRollCallController に足した SYSTEM_ADMIN の上限免除を Z-C1 で撤去した。
        ScopeContentMatrixTable.Route route = new ScopeContentMatrixTable.Route("adhoc", "GET",
                "/api/v1/teams/{teamId}/events/{eventId}/roll-call/sessions", java.util.Map.of("eventId", "@event"),
                java.util.Map.of());
        Response outsider = perform(route, Actor.OUTSIDER);
        Response sysAdmin = perform(route, Actor.SYSTEM_ADMIN);
        assertThat(isRejection(outsider)).as("部外者は拒否: %s", outsider).isTrue();
        assertThat(sameAsOutsider(sysAdmin, outsider))
                .as("非所属の SYSTEM_ADMIN は部外者と同一応答: actual=%s outsider=%s", sysAdmin, outsider).isTrue();
        assertThat(objectMapper.readTree(sysAdmin.body())).as("本文も部外者と完全一致")
                .isEqualTo(objectMapper.readTree(outsider.body()));
    }

    @Test
    @DisplayName("CMP-261229-2359 AC-13: 非所属の SYSTEM_ADMIN はイベント詳細を部外者と同一応答で拒否される（状態・エラーコード・本文まで一致）")
    void 非所属のシステム管理者のイベント詳細は部外者と同一() throws Exception {
        // EventScopeAccessGuard#assertMember に残っていた SYSTEM_ADMIN の素通しを CMP-261229-2359 で撤去する
        // （docs/security/03_role_authority_model.md §3.6）。
        ScopeContentMatrixTable.Route route = new ScopeContentMatrixTable.Route("adhoc", "GET",
                "/api/v1/teams/{teamId}/events/{eventId}", java.util.Map.of("eventId", "@event"), java.util.Map.of());
        Response outsider = perform(route, Actor.OUTSIDER);
        Response sysAdmin = perform(route, Actor.SYSTEM_ADMIN);
        assertThat(isRejection(outsider)).as("部外者は拒否: %s", outsider).isTrue();
        assertThat(sameAsOutsider(sysAdmin, outsider))
                .as("非所属の SYSTEM_ADMIN は部外者と同一応答: actual=%s outsider=%s", sysAdmin, outsider).isTrue();
        assertThat(objectMapper.readTree(sysAdmin.body())).as("本文も部外者と完全一致")
                .isEqualTo(objectMapper.readTree(outsider.body()));
    }
}
