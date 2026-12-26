package com.mannschaft.app.support.test.scopecontent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.scopecontent.AbstractScopeContentAccessMatrixIT.Response;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import jakarta.persistence.EntityManager;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/**
 * CMP-261124-0159: 「在籍を失い user_roles に ADMIN だけが残った利用者」の試験用部品（陣立て書の検分指摘 1）。
 *
 * <p>管理者専用の読み取りは、ロール判定だけで通る高速パスに親チーム上限を重ねる必要がある。
 * フィクスチャの 8 区分には「在籍なし・ロール残存の ADMIN」が無いので、ここで 1 人だけ追加する。
 * 利用者 ID は同一フィクスチャの ID ブロック（20 件ごと）の未使用枠（ADMIN の ID + 10）を使い、他の試験と衝突しない。</p>
 */
public final class ScopeContentRoleOnlyAdmin {

    private ScopeContentRoleOnlyAdmin() {
    }

    /** 利用者と ADMIN ロール（チーム）だけを作る（所属行は作らない）。呼び出し側のトランザクション内で使う。 */
    public static Long create(EntityManager em, ScopeContentFixture fixture) {
        Long id = fixture.user(Actor.ADMIN) + 10;
        MembershipTestHelper.insertActiveUser(em, id);
        MembershipTestHelper.insertUserRole(em, id, "ADMIN", fixture.teamId, null);
        em.flush();
        return id;
    }

    /** 作成した行だけを消す。 */
    public static void delete(EntityManager em, Long userId) {
        em.createNativeQuery("DELETE FROM user_roles WHERE user_id = :id").setParameter("id", userId).executeUpdate();
        em.createNativeQuery("DELETE FROM users WHERE id = :id").setParameter("id", userId).executeUpdate();
    }

    /** 指定した利用者として GET する。 */
    public static Response get(MockMvc mvc, ObjectMapper objectMapper, String path, Long userId) throws Exception {
        return send(mvc, objectMapper, HttpMethod.GET, path, null, userId);
    }

    /** 指定した利用者として JSON 本文付きで POST する（データを返す読み取り用の POST の検証に使う）。 */
    public static Response post(MockMvc mvc, ObjectMapper objectMapper, String path, String json, Long userId)
            throws Exception {
        return send(mvc, objectMapper, HttpMethod.POST, path, json, userId);
    }

    /** 指定した利用者として JSON 本文付きで PUT する（保存済みの値を応答に返す更新の検証に使う）。 */
    public static Response put(MockMvc mvc, ObjectMapper objectMapper, String path, String json, Long userId)
            throws Exception {
        return send(mvc, objectMapper, HttpMethod.PUT, path, json, userId);
    }

    private static Response send(MockMvc mvc, ObjectMapper objectMapper, HttpMethod method, String path, String json,
                                 Long userId) throws Exception {
        var builder = request(method, path).with(user(String.valueOf(userId)));
        if (json != null) {
            builder = builder.contentType(MediaType.APPLICATION_JSON).content(json);
        }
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
