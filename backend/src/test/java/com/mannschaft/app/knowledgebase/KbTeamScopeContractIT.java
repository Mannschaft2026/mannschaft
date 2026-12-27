package com.mannschaft.app.knowledgebase;

import com.mannschaft.app.membership.domain.ScopeType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.http.HttpMethod;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** CMP-261227-1423: チームのナレッジベースの契約と認可。テンプレートと画像 URL はチームだけにある。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261227-1423: チームのナレッジベースの契約と認可（AC-1〜AC-26）")
class KbTeamScopeContractIT extends AbstractKbScopeContractIT {

    @Override
    ScopeType scopeType() {
        return ScopeType.TEAM;
    }

    @Test
    @DisplayName("AC-22: 一般メンバー・サポーター・元管理者のテンプレート操作と画像 URL の発行は 403 で、管理者は操作できる")
    void テンプレートと画像URLは管理者だけ() throws Exception {
        Map<String, Object> body = Map.of("name", "雛形", "body", "本文");
        long id = call(Actor.ADMIN, HttpMethod.POST, "/templates", body).data().path("id").asLong();
        Map<String, Object> change = Map.of("name", "変更", "body", "本文", "version", 0);
        for (Actor actor : List.of(Actor.MEMBER, Actor.SUPPORTER, Actor.FORMER_ADMIN, Actor.OUTSIDER, Actor.SYSTEM_ADMIN)) {
            List<Res> results = List.of(
                    call(actor, HttpMethod.POST, "/templates", body),
                    call(actor, HttpMethod.PATCH, "/templates/" + id, change),
                    call(actor, HttpMethod.DELETE, "/templates/" + id, null),
                    call(actor, HttpMethod.POST, "/upload-url", Map.of("contentType", "image/png", "fileSize", 10)));
            assertThat(results).as(actor.name()).allSatisfy(res -> {
                assertThat(res.status()).isEqualTo(403);
                assertThat(res.code()).isEqualTo("COMMON_002");
            });
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM kb_templates WHERE scope_id = ? AND name = '雛形' AND deleted_at IS NULL",
                Integer.class, scopeId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM kb_image_uploads WHERE uploader_id = ?", Integer.class,
                users.get(Actor.MEMBER))).isZero();
        assertThat(call(Actor.DEPUTY_ADMIN, HttpMethod.PATCH, "/templates/" + id, change).status()).isEqualTo(200);
        assertThat(call(Actor.ADMIN, HttpMethod.DELETE, "/templates/" + id, null).status()).isEqualTo(204);
    }
}
