package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.beans.factory.annotation.Autowired;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-W2: 順番待ち（queue）の親チーム上限 Matrix IT（F00 §20.5.2 queue 行）。
 *
 * <p>非公開チーム（{@code MEMBERS_AND_ABOVE}）で、権限あり（ADMIN / DEPUTY_ADMIN / MEMBER）は本戦役前どおり、
 * 権限なし（SUPPORTER・GUEST・部外者・他チーム・他組織）は部外者と同一応答（403 COMMON_002）であること。
 * 管理者限定の経路（全チケット一覧・QR コード一覧）は、在籍を失って user_roles に ADMIN だけ残った利用者も拒否する。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-W2 queue の親チーム上限 Matrix IT")
class QueueScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    private static final String OWN_TICKET_NUMBER = "QOWN-1";
    private static final String OTHER_TEAM_TICKET_NUMBER = "QOTHER-1";

    @Autowired private PlatformTransactionManager tm;

    private Long categoryId;
    private Long counterId;
    private Long ticketId;
    private String qrToken;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "queue.yaml");
    }

    @Override
    protected String resolveParam(String name, String value) {
        return switch (value) {
            case "@category" -> String.valueOf(categoryId);
            case "@counter" -> String.valueOf(counterId);
            case "@ticket" -> String.valueOf(ticketId);
            case "@qrToken" -> qrToken;
            default -> super.resolveParam(name, value);
        };
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        Long member = fx.user(Actor.MEMBER);
        categoryId = insertCategory(fx.teamId, "上限試練受付");
        counterId = insertCounter(categoryId, "上限試練窓口");
        ticketId = insertTicket(categoryId, counterId, OWN_TICKET_NUMBER, member);
        qrToken = "c59-qr-" + fx.teamId;
        insertQrCode(categoryId, qrToken);
        // 同じ利用者が別チームで持つ当日チケット（自分のチケット一覧へ混ざってはならない）
        Long otherCategory = insertCategory(fx.otherTeamId, "上限試練他チーム受付");
        Long otherCounter = insertCounter(otherCategory, "上限試練他チーム窓口");
        insertTicket(otherCategory, otherCounter, OTHER_TEAM_TICKET_NUMBER, member);
    }

    /** 作成したテストデータだけを消す（フィクスチャ本体の後始末は基底クラス）。 */
    @AfterEach
    void deleteSeededRows() {
        if (fixture == null) {
            return;
        }
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            String cats = "SELECT id FROM queue_categories WHERE scope_type = 'TEAM' AND scope_id IN (:ids)";
            List<Long> ids = List.of(fixture.teamId, fixture.otherTeamId);
            em.createNativeQuery("DELETE FROM queue_tickets WHERE category_id IN (" + cats + ")")
                    .setParameter("ids", ids).executeUpdate();
            em.createNativeQuery("DELETE FROM queue_qr_codes WHERE category_id IN (" + cats + ")")
                    .setParameter("ids", ids).executeUpdate();
            em.createNativeQuery("DELETE FROM queue_counters WHERE category_id IN (" + cats + ")")
                    .setParameter("ids", ids).executeUpdate();
            em.createNativeQuery("DELETE FROM queue_categories WHERE scope_type = 'TEAM' AND scope_id IN (:ids)")
                    .setParameter("ids", ids).executeUpdate();
            em.createNativeQuery("DELETE FROM queue_settings WHERE scope_type = 'TEAM' AND scope_id IN (:ids)")
                    .setParameter("ids", ids).executeUpdate();
        });
    }

    @Test
    @DisplayName("自分のチケット一覧は URL パスのチームのチケットだけ（別チームのチケットを混ぜない）")
    void 自分のチケット一覧は別チームのチケットを混ぜない() throws Exception {
        Response own = perform(route("/api/v1/teams/{teamId}/queue/tickets/me"), Actor.MEMBER);
        assertThat(own.status()).isEqualTo(200);
        assertThat(own.body()).contains(OWN_TICKET_NUMBER).doesNotContain(OTHER_TEAM_TICKET_NUMBER);
    }

    @Test
    @DisplayName("在籍を失ってロールだけ残った ADMIN は、管理者限定の読み取りでも部外者と同一応答")
    void 在籍なしロール残存のADMINは拒否される() throws Exception {
        String[] adminOnly = {
                "/api/v1/teams/{teamId}/queue/counters/" + counterId + "/tickets/all",
                "/api/v1/teams/{teamId}/queue/qr-codes?categoryId=" + categoryId};
        for (String path : adminOnly) {
            assertThat(perform(route(path), Actor.DEPUTY_ADMIN).status()).as("在籍あり %s", path).isEqualTo(200);
        }
        // 是正前データを模す: 在籍（memberships）だけを失い、user_roles の DEPUTY_ADMIN が残る
        new TransactionTemplate(tm).executeWithoutResult(t -> em.createNativeQuery(
                        "DELETE FROM memberships WHERE scope_type = 'TEAM' AND scope_id = :team AND user_id = :user")
                .setParameter("team", fixture.teamId).setParameter("user", fixture.user(Actor.DEPUTY_ADMIN))
                .executeUpdate());
        for (String path : adminOnly) {
            Response actual = perform(route(path), Actor.DEPUTY_ADMIN);
            Response outsider = perform(route(path), Actor.OUTSIDER);
            assertThat(isRejection(outsider)).as("部外者は拒否 %s: %s", path, outsider).isTrue();
            assertThat(sameAsOutsider(actual, outsider)).as("ロール残存の ADMIN は部外者と同一応答 %s: actual=%s outsider=%s",
                    path, actual, outsider).isTrue();
        }
    }

    private ScopeContentMatrixTable.Route route(String path) {
        return new ScopeContentMatrixTable.Route("adhoc", "GET", path, java.util.Map.of(), java.util.Map.of());
    }

    private Long insertCategory(Long scopeId, String name) {
        em.createNativeQuery("INSERT INTO queue_categories (scope_type, scope_id, name, queue_mode, "
                        + "max_queue_size, display_order, created_at, updated_at) "
                        + "VALUES ('TEAM', :scopeId, :name, 'INDIVIDUAL', 50, 0, NOW(), NOW())")
                .setParameter("scopeId", scopeId).setParameter("name", name).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT MAX(id) FROM queue_categories").getSingleResult()).longValue();
    }

    private Long insertCounter(Long category, String name) {
        em.createNativeQuery("INSERT INTO queue_counters (category_id, name, accept_mode, avg_service_minutes, "
                        + "avg_service_minutes_manual, max_queue_size, is_active, is_accepting, "
                        + "display_order, created_at, updated_at) "
                        + "VALUES (:categoryId, :name, 'BOTH', 10, 0, 50, 1, 1, 0, NOW(), NOW())")
                .setParameter("categoryId", category).setParameter("name", name).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT MAX(id) FROM queue_counters").getSingleResult()).longValue();
    }

    private Long insertTicket(Long category, Long counter, String ticketNumber, Long userId) {
        em.createNativeQuery("INSERT INTO queue_tickets (category_id, counter_id, ticket_number, user_id, "
                        + "party_size, source, status, position, hold_used, issued_date, created_at, updated_at) "
                        + "VALUES (:categoryId, :counterId, :ticketNumber, :userId, "
                        + "1, 'ONLINE', 'WAITING', 1, 0, :issuedDate, NOW(), NOW())")
                .setParameter("categoryId", category).setParameter("counterId", counter)
                .setParameter("ticketNumber", ticketNumber).setParameter("userId", userId)
                // 発券日はアプリ（サービスの LocalDate.now()）と同じ日付で入れる。DB の CURDATE() は DB セッションの
                // タイムゾーンで、JST の 0〜9 時台にはアプリの「今日」と 1 日ずれて一覧が空になる
                .setParameter("issuedDate", java.time.LocalDate.now()).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT MAX(id) FROM queue_tickets").getSingleResult()).longValue();
    }

    private void insertQrCode(Long category, String token) {
        em.createNativeQuery("INSERT INTO queue_qr_codes (category_id, qr_token, is_active, created_at, updated_at) "
                        + "VALUES (:categoryId, :qrToken, 1, NOW(), NOW())")
                .setParameter("categoryId", category).setParameter("qrToken", token).executeUpdate();
    }
}
