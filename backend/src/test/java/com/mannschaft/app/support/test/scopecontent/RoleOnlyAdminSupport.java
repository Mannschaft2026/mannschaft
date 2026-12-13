package com.mannschaft.app.support.test.scopecontent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.scopecontent.AbstractScopeContentAccessMatrixIT.Response;
import jakarta.persistence.EntityManager;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.ThreadLocalRandom;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;

/**
 * CMP-261124-0159 PR-W3: 「在籍なし・ロール残存」の元管理者（{@code user_roles} に ADMIN だけ残り、{@code memberships} が無い）を
 * 作る試練用の部品。{@code checkAdminOrAbove} は {@code user_roles} だけを見て在籍を見ないため、非公開チームの
 * 管理者専用の読み取りにも親チーム上限を AND していなければ、この利用者が中身を読めてしまう（F00 §20.4・AC-0159-94）。
 *
 * <p>作った行は {@link #delete} で消す（テスト作成データの後始末）。</p>
 */
public final class RoleOnlyAdminSupport {

    private RoleOnlyAdminSupport() {
    }

    /** チームに ADMIN のロールだけを持つ（在籍なしの）利用者を作る。 */
    public static Long create(EntityManager em, Long teamId) {
        long id = 9_598_000_000L + ThreadLocalRandom.current().nextLong(0, 9_000_000L);
        MembershipTestHelper.insertActiveUser(em, id);
        MembershipTestHelper.insertUserRole(em, id, "ADMIN", teamId, null);
        em.flush();
        return id;
    }

    /** {@link #create} で作った利用者を消す。 */
    public static void delete(EntityManager em, Long userId) {
        em.createNativeQuery("DELETE FROM user_roles WHERE user_id = :id").setParameter("id", userId).executeUpdate();
        em.createNativeQuery("DELETE FROM users WHERE id = :id").setParameter("id", userId).executeUpdate();
    }

    /** 利用者 {@code userId} として GET し、status・error.code・error.message・本文を返す。 */
    public static Response getAs(MockMvc mvc, ObjectMapper objectMapper, String path, Long userId) throws Exception {
        MvcResult result = mvc.perform(MockMvcRequestBuilders.get(path).with(user(String.valueOf(userId)))).andReturn();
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
