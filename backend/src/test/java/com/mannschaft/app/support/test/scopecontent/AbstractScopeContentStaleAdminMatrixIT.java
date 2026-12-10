package com.mannschaft.app.support.test.scopecontent;

import com.fasterxml.jackson.databind.JsonNode;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import com.mannschaft.app.support.test.scopecontent.ScopeContentMatrixTable.Route;
import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/**
 * CMP-261124-0159 PR-W4: 表の 8 区分に無い利用者「在籍なし・ロール残存の ADMIN」（在籍を失って {@code user_roles} に
 * ADMIN だけが残った者。是正前データを模したフィクスチャ）で経路を呼べるようにした Matrix IT の基底。
 *
 * <p>管理者専用の読み取り経路は {@code checkAdminOrAbove}（{@code user_roles} だけで判定）で守られており、
 * 在籍の有無を見ない。この利用者が非公開チームの中身を読めないこと（高速パスにも上限を AND する。F00 §20.4 AC-0159-94）を、
 * 派生クラスが経路ごとに検証する。共有ハーネス {@link AbstractScopeContentAccessMatrixIT} は変更しない
 * （並行 PR との衝突を避けるため、必要な部品だけをここに置く）。</p>
 */
public abstract class AbstractScopeContentStaleAdminMatrixIT extends AbstractScopeContentAccessMatrixIT {

    @Autowired private PlatformTransactionManager staleAdminTransactionManager;

    /** 在籍なし・ロール残存の ADMIN の利用者 ID（{@link #seedStaleAdmin} が作る）。 */
    protected Long staleAdminId;

    /** {@code seed} の中で呼ぶ。チームの ADMIN ロールだけを持ち、memberships には在籍しない利用者を作る。 */
    protected void seedStaleAdmin(ScopeContentFixture fx) {
        // フィクスチャの利用者 ID は 20 刻みの区画の先頭から 10 個（Actor の序数）。区画内の +10 は未使用
        staleAdminId = fx.user(Actor.ADMIN) + 10;
        MembershipTestHelper.insertActiveUser(em, staleAdminId);
        MembershipTestHelper.insertUserRole(em, staleAdminId, "ADMIN", fx.teamId, null);
        em.flush();
    }

    /** 作った利用者だけを消す（派生クラスのデータ削除より後、フィクスチャ本体の削除より前に走る）。 */
    @AfterEach
    void deleteStaleAdmin() {
        if (staleAdminId == null) {
            return;
        }
        new TransactionTemplate(staleAdminTransactionManager).executeWithoutResult(t -> {
            em.createNativeQuery("DELETE FROM user_roles WHERE user_id = :id")
                    .setParameter("id", staleAdminId).executeUpdate();
            em.createNativeQuery("DELETE FROM users WHERE id = :id").setParameter("id", staleAdminId).executeUpdate();
        });
    }

    /** 指定の利用者 ID で経路を呼ぶ（{@link #perform} と同じパス解決・応答要約）。 */
    protected Response performAsUser(Route route, Long userId) throws Exception {
        String path = route.path()
                .replace("{teamId}", String.valueOf(fixture.teamId))
                .replace("{id}", String.valueOf(fixture.teamId))
                .replace("{slug}", fixture.teamSlug)
                .replace("{orgId}", String.valueOf(fixture.parentOrgId));
        for (Map.Entry<String, String> p : route.params().entrySet()) {
            String value = p.getValue().startsWith("@") ? resolveParam(p.getKey(), p.getValue()) : p.getValue();
            path = path.replace("{" + p.getKey() + "}", value);
        }
        MockHttpServletRequestBuilder builder =
                request(HttpMethod.valueOf(route.method()), path).with(user(String.valueOf(userId)));
        MvcResult result = mvc.perform(builder).andReturn();
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        String code = null;
        String message = null;
        if (!body.isBlank() && body.trim().startsWith("{")) {
            JsonNode error = objectMapper.readTree(body).path("error");
            code = error.path("code").isMissingNode() ? null : error.path("code").asText();
            message = error.path("message").isMissingNode() ? null : error.path("message").asText();
        }
        return new Response(result.getResponse().getStatus(), code, message, body);
    }
}
