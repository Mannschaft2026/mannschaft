package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.admin.entity.FeatureFlagEntity;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import com.mannschaft.app.support.test.scopecontent.ScopeContentMatrixTable.Route;
import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/**
 * CMP-261124-0159 PR-W9（大会・募集・イベント・マッチング）の Matrix IT 共通部品。
 *
 * <p>基底の Matrix ハーネスに、W9 の 4 パッケージが共通で要る次の 3 つを足す。</p>
 * <ul>
 *   <li><b>機能フラグの一時有効化と復元</b>: 経路に固有の {@code @RequireFeature}（例: マッチング・募集）を通すため、
 *       フラグを有効にし、テスト後に元の値（行が無ければ削除）へ戻してキャッシュを落とす（共有のフラグを汚さない）。</li>
 *   <li><b>在籍を失いロールだけが残った管理者</b>: {@code user_roles} の ADMIN だけを持ち {@code memberships} を持たない利用者。
 *       ロールだけで通る経路にも親チーム上限が AND されていることを確かめる。作ったユーザーだけを後始末で消す。</li>
 *   <li><b>任意ユーザーでの実行</b>: 基底の {@code perform} は {@link Actor} 限定のため、上記ユーザー用の実行口を足す。</li>
 * </ul>
 */
abstract class AbstractW9ScopeContentMatrixIT extends AbstractScopeContentAccessMatrixIT {

    @Autowired private FeatureFlagRepository featureFlagRepository;
    @Autowired private CacheManager cacheManager;
    @Autowired private PlatformTransactionManager w9TransactionManager;

    /** フラグキー → 変更前の値（null は変更前に行が無かった）。 */
    private final Map<String, Boolean> previousFlags = new LinkedHashMap<>();
    private final List<Long> roleOnlyUserIds = new ArrayList<>();

    /** 指定のフラグを有効にする。変更前の値は {@link #restoreFlagsAndUsers()} で戻す。 */
    protected void enableFeatures(String... flagKeys) {
        new TransactionTemplate(w9TransactionManager).executeWithoutResult(t -> {
            for (String key : flagKeys) {
                if (!previousFlags.containsKey(key)) {
                    previousFlags.put(key, featureFlagRepository.findByFlagKey(key)
                            .map(FeatureFlagEntity::getIsEnabled).orElse(null));
                }
            }
            FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, flagKeys);
        });
    }

    /** 在籍を失いロールだけが残った、指定チームの ADMIN（user_roles のみ・memberships なし）を作る。 */
    protected Long createRoleOnlyTeamAdmin(Long teamId) {
        Long id = 9_580_000_000L + ThreadLocalRandom.current().nextLong(0, 9_000_000L);
        new TransactionTemplate(w9TransactionManager).executeWithoutResult(t -> {
            MembershipTestHelper.insertActiveUser(em, id);
            MembershipTestHelper.insertUserRole(em, id, "ADMIN", teamId, null);
        });
        roleOnlyUserIds.add(id);
        return id;
    }

    @AfterEach
    void restoreFlagsAndUsers() {
        new TransactionTemplate(w9TransactionManager).executeWithoutResult(t -> {
            previousFlags.forEach((key, previous) -> featureFlagRepository.findByFlagKey(key).ifPresent(entity -> {
                if (previous == null) {
                    featureFlagRepository.delete(entity);
                } else {
                    entity.updateFlag(previous, null);
                    featureFlagRepository.save(entity);
                }
            }));
            if (!roleOnlyUserIds.isEmpty()) {
                em.createNativeQuery("DELETE FROM user_roles WHERE user_id IN (:ids)")
                        .setParameter("ids", roleOnlyUserIds).executeUpdate();
                em.createNativeQuery("DELETE FROM users WHERE id IN (:ids)")
                        .setParameter("ids", roleOnlyUserIds).executeUpdate();
            }
        });
        previousFlags.clear();
        roleOnlyUserIds.clear();
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
    }

    /** 経路を任意のユーザー ID で実行する（基底の perform と同じ置換規則）。 */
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
        MvcResult result = mvc.perform(request(HttpMethod.valueOf(route.method()), path)
                .with(user(String.valueOf(userId)))).andReturn();
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        String code = null;
        String message = null;
        if (!body.isBlank() && body.trim().startsWith("{")) {
            com.fasterxml.jackson.databind.JsonNode error = objectMapper.readTree(body).path("error");
            code = error.path("code").isMissingNode() ? null : error.path("code").asText();
            message = error.path("message").isMissingNode() ? null : error.path("message").asText();
        }
        return new Response(result.getResponse().getStatus(), code, message, body);
    }

    /** 経路のアドホック指定（表に載せない確認用）。 */
    protected static Route adhoc(String path) {
        return new Route("adhoc", "GET", path, Map.of(), Map.of());
    }

    /**
     * 権限なし側の閲覧者全員（SUPPORTER・GUEST・部外者・他チーム・他組織）が、部外者と同一応答であることの確認に使う一覧。
     */
    protected static List<Actor> cappedActors() {
        return List.of(Actor.SUPPORTER, Actor.GUEST, Actor.OUTSIDER, Actor.OTHER_TEAM_MEMBER, Actor.OTHER_ORG_MEMBER);
    }
}
