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
    @DisplayName("マイチケット一覧・ウィジェット: 正式メンバーの所有者には本人の券、上限を越える所有者には空（部外者と同一）")
    void マイチケットの一覧とウィジェットは上限を越える所有者に空を返す() throws Exception {
        Response memberList = perform(route("/api/v1/teams/{teamId}/my-tickets"), Actor.MEMBER);
        assertThat(memberList.status()).isEqualTo(200);
        assertThat(memberList.body()).as("正式メンバーには本人の券が見える（本戦役前どおり）").contains(PRODUCT_NAME);
        Response memberWidget = perform(route("/api/v1/teams/{teamId}/my-tickets/widget"), Actor.MEMBER);
        assertThat(memberWidget.body()).contains(PRODUCT_NAME);

        for (Actor owner : List.of(Actor.SUPPORTER, Actor.GUEST, Actor.OUTSIDER)) {
            Response list = perform(route("/api/v1/teams/{teamId}/my-tickets"), owner);
            Response widget = perform(route("/api/v1/teams/{teamId}/my-tickets/widget"), owner);
            assertThat(list.status()).as("%s 一覧は 200 の空", owner).isEqualTo(200);
            assertThat(list.body()).as("%s 本人の券でも親チーム上限を越えるため返さない", owner).doesNotContain(PRODUCT_NAME);
            assertThat(widget.status()).as("%s ウィジェットは 200 の空", owner).isEqualTo(200);
            assertThat(widget.body()).as("%s ウィジェット", owner).doesNotContain(PRODUCT_NAME);
        }
    }

    @Test
    @DisplayName("マイチケットの単票（詳細・QR・領収書）: 上限を越える所有者は「券が存在しない」と同一応答（404 TICKET_002）")
    void マイチケットの単票は上限を越える所有者に不在と同一応答を返す() throws Exception {
        String[] suffixes = {"", "/qr", "/receipt"};
        for (String suffix : suffixes) {
            Response memberOwn = perform(route("/api/v1/teams/{teamId}/my-tickets/" + booksByOwner.get(Actor.MEMBER)
                    + suffix), Actor.MEMBER);
            assertThat(memberOwn.status()).as("正式メンバー本人は 2xx（本戦役前どおり）%s: %s", suffix, memberOwn)
                    .isBetween(200, 299);
            for (Actor owner : List.of(Actor.SUPPORTER, Actor.GUEST, Actor.OUTSIDER)) {
                Response actual = perform(route("/api/v1/teams/{teamId}/my-tickets/" + booksByOwner.get(owner)
                        + suffix), owner);
                Response absent = perform(route("/api/v1/teams/{teamId}/my-tickets/" + ABSENT_BOOK_ID + suffix), owner);
                assertThat(isRejection(absent)).as("不在データは拒否応答 %s: %s", suffix, absent).isTrue();
                assertThat(sameAsOutsider(actual, absent))
                        .as("%s の本人の券 %s は不在データと同一応答: actual=%s absent=%s", owner, suffix, actual, absent)
                        .isTrue();
            }
        }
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
