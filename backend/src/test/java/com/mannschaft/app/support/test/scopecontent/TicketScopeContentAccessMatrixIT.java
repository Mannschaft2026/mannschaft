package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-W2: 回数券（ticket）の親チーム上限 Matrix IT（F00 §20.5.2 ticket 行）。
 *
 * <p>非公開チーム（{@code MEMBERS_AND_ABOVE}）で、権限あり（ADMIN / DEPUTY_ADMIN / MEMBER）は本戦役前どおり、
 * 権限なし（SUPPORTER・GUEST・部外者・他チーム・他組織）は部外者と同一応答であること。
 * 顧客面の自己スコープ read（マイチケット）は、本人のデータだけを返す経路だが、親チーム上限を越える所有者
 * （在籍サポーター等）には、データを持たない部外者と同一の応答（一覧・ウィジェットは空、単票は 404 TICKET_002）を返す。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-W2 ticket の親チーム上限 Matrix IT")
class TicketScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    private static final String PRODUCT_NAME = "上限試練回数券";
    private static final long ABSENT_BOOK_ID = 2_000_000_000L;

    @Autowired private PlatformTransactionManager tm;

    private Long productId;
    private final Map<Actor, Long> booksByOwner = new EnumMap<>(Actor.class);

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "ticket.yaml");
    }

    @Override
    protected String resolveParam(String name, String value) {
        return switch (value) {
            case "@memberBook" -> String.valueOf(booksByOwner.get(Actor.MEMBER));
            case "@member" -> String.valueOf(fixture != null ? fixture.user(Actor.MEMBER) : null);
            default -> super.resolveParam(name, value);
        };
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        booksByOwner.clear();
        productId = insertProduct(fx.teamId, PRODUCT_NAME, fx.user(Actor.ADMIN));
        // 所有者ごとに回数券を 1 件ずつ（上限を越える所有者＝SUPPORTER・GUEST・部外者にも本人の券がある状態を作る）
        for (Actor owner : List.of(Actor.MEMBER, Actor.SUPPORTER, Actor.GUEST, Actor.OUTSIDER)) {
            Long paymentId = insertPayment(fx.teamId, fx.user(owner), productId);
            booksByOwner.put(owner, insertBook(fx.teamId, productId, fx.user(owner), paymentId));
        }
    }

    /** 作成したテストデータだけを消す（フィクスチャ本体の後始末は基底クラス）。 */
    @AfterEach
    void deleteSeededRows() {
        if (fixture == null) {
            return;
        }
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            List<Long> ids = List.of(fixture.teamId, fixture.otherTeamId);
            em.createNativeQuery("DELETE FROM ticket_books WHERE team_id IN (:ids)").setParameter("ids", ids)
                    .executeUpdate();
            em.createNativeQuery("DELETE FROM ticket_payments WHERE team_id IN (:ids)").setParameter("ids", ids)
                    .executeUpdate();
            em.createNativeQuery("DELETE FROM ticket_products WHERE team_id IN (:ids)").setParameter("ids", ids)
                    .executeUpdate();
        });
    }

    @Test
    @DisplayName("本人資産のため上限対象外（殿裁定 2026-12-08）: 非公開チームの元サポーターも、自分の有効券を一覧・詳細・QR で利用できる")
    void 本人の回数券は上限対象外で元サポーターも利用できる() throws Exception {
        for (Actor owner : List.of(Actor.MEMBER, Actor.SUPPORTER)) {
            Response list = perform(route("/api/v1/teams/{teamId}/my-tickets"), owner);
            assertThat(list.status()).as("%s 一覧は 200", owner).isEqualTo(200);
            assertThat(list.body()).as("%s 本人の有効券は一覧に出る（従来どおり）", owner).contains(PRODUCT_NAME);
            Response widget = perform(route("/api/v1/teams/{teamId}/my-tickets/widget"), owner);
            assertThat(widget.body()).as("%s ウィジェットにも出る", owner).contains(PRODUCT_NAME);
            for (String suffix : List.of("", "/qr")) {
                Response own = perform(route("/api/v1/teams/{teamId}/my-tickets/" + booksByOwner.get(owner) + suffix),
                        owner);
                assertThat(own.status()).as("%s 本人の券 %s は 2xx（利用できる）: %s", owner, suffix, own)
                        .isBetween(200, 299);
            }
        }
        // 他人の券は従来どおり引けない（本人資産以外は対象のまま）
        Response others = perform(route("/api/v1/teams/{teamId}/my-tickets/" + booksByOwner.get(Actor.MEMBER)), Actor.SUPPORTER);
        assertThat(others.status()).as("他人の券は 404: %s", others).isEqualTo(404);
    }

    @Test
    @DisplayName("在籍を失ってロールだけ残った ADMIN は、スタッフ面の読み取りでも部外者と同一応答")
    void 在籍なしロール残存のADMINは拒否される() throws Exception {
        String[] staff = {
                "/api/v1/teams/{teamId}/ticket-books",
                "/api/v1/teams/{teamId}/ticket-books/stats?period=30d",
                "/api/v1/teams/{teamId}/ticket-products?includeInactive=true"};
        for (String path : staff) {
            assertThat(perform(route(path), Actor.DEPUTY_ADMIN).status()).as("在籍あり %s", path).isEqualTo(200);
        }
        new TransactionTemplate(tm).executeWithoutResult(t -> em.createNativeQuery(
                        "DELETE FROM memberships WHERE scope_type = 'TEAM' AND scope_id = :team AND user_id = :user")
                .setParameter("team", fixture.teamId).setParameter("user", fixture.user(Actor.DEPUTY_ADMIN))
                .executeUpdate());
        for (String path : staff) {
            Response actual = perform(route(path), Actor.DEPUTY_ADMIN);
            Response outsider = perform(route(path), Actor.OUTSIDER);
            assertThat(isRejection(outsider)).as("部外者は拒否 %s: %s", path, outsider).isTrue();
            assertThat(sameAsOutsider(actual, outsider)).as("ロール残存の ADMIN は部外者と同一応答 %s: actual=%s outsider=%s",
                    path, actual, outsider).isTrue();
        }
    }

    private ScopeContentMatrixTable.Route route(String path) {
        return new ScopeContentMatrixTable.Route("adhoc", "GET", path, Map.of(), Map.of());
    }

    private Long insertProduct(Long teamId, String name, Long createdBy) {
        em.createNativeQuery("INSERT INTO ticket_products (team_id, name, total_tickets, price, tax_rate, "
                        + "is_online_purchasable, is_active, sort_order, created_by, created_at, updated_at) "
                        + "VALUES (:teamId, :name, 10, 10000, 10.00, 1, 1, 0, :createdBy, NOW(), NOW())")
                .setParameter("teamId", teamId).setParameter("name", name).setParameter("createdBy", createdBy)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM ticket_products WHERE team_id = :teamId AND name = :name")
                .setParameter("teamId", teamId).setParameter("name", name).getSingleResult()).longValue();
    }

    private Long insertPayment(Long teamId, Long userId, Long product) {
        em.createNativeQuery("INSERT INTO ticket_payments (team_id, user_id, product_id, payment_method, amount, "
                        + "status, paid_at, created_at, updated_at) "
                        + "VALUES (:teamId, :userId, :productId, 'CASH', 10000, 'PAID', NOW(), NOW(), NOW())")
                .setParameter("teamId", teamId).setParameter("userId", userId).setParameter("productId", product)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT LAST_INSERT_ID()").getSingleResult()).longValue();
    }

    private Long insertBook(Long teamId, Long product, Long userId, Long paymentId) {
        em.createNativeQuery("INSERT INTO ticket_books (team_id, product_id, user_id, total_tickets, used_tickets, "
                        + "status, purchased_at, payment_id, created_at, updated_at) "
                        + "VALUES (:teamId, :productId, :userId, 10, 0, 'ACTIVE', NOW(), :paymentId, NOW(), NOW())")
                .setParameter("teamId", teamId).setParameter("productId", product).setParameter("userId", userId)
                .setParameter("paymentId", paymentId).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT LAST_INSERT_ID()").getSingleResult()).longValue();
    }
}
