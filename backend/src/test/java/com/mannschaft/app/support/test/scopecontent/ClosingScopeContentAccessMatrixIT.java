package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.cms.PostPriority;
import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.PostType;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.common.token.IssuedToken;
import com.mannschaft.app.common.token.SecretTokenVault;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261124-0159 PR-Z（締め）: チームタグ一覧と下書きのプレビュートークンの親チーム上限 Matrix IT（AC-0159-25・F00 §20.5.3）。
 *
 * <p>表: {@code scope_content_matrix/closing.yaml}。</p>
 * <ul>
 *   <li>チームタグ一覧（R-quickmemo-1）: 中身の読み取り（区分 (a)）。非公開チームでは正式メンバー以上だけが読め、在籍サポーター・
 *       ゲスト・部外者・他チーム・他組織・ロールだけ残った元管理者・非在籍の親組織 ADMIN は部外者と同一の 403。SYSTEM_ADMIN は従来どおり。</li>
 *   <li>下書きのプレビュー（R-public-41。殿の裁定）: 所属チームが非公開なら、正式メンバー以上でログインしている閲覧者だけに見せる。
 *       未ログイン・権限なし・SYSTEM_ADMIN（トークン経路なので免除しない。区分 (b)）は不在のトークンと同一の 404。
 *       公開チームでは従来どおり誰でもトークンで読める。</li>
 * </ul>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-Z チームタグ一覧・下書きプレビューの親チーム上限 Matrix IT")
class ClosingScopeContentAccessMatrixIT extends AbstractW10ScopeContentMatrixIT {

    private static final String PREVIEW = "/api/v1/public/blog-posts/preview/";
    private static final String ABSENT_TOKEN = "A".repeat(43);

    @Autowired private BlogPostRepository postRepository;
    @Autowired private SecretTokenVault secretTokenVault;
    @Autowired private PlatformTransactionManager tm;

    private Long postId;
    private String token;
    private String title;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "closing.yaml");
    }

    @Override
    protected String resolveParam(String name, String value) {
        if ("@token".equals(value)) {
            return token;
        }
        return super.resolveParam(name, value);
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        title = "c59pz-preview-" + UUID.randomUUID().toString().substring(0, 8);
        IssuedToken issued = secretTokenVault.issueBase64Url();
        token = issued.plaintext();
        BlogPostEntity post = BlogPostEntity.builder()
                .teamId(fx.teamId).authorId(fx.user(Actor.ADMIN)).title(title)
                .slug("c59pz-" + UUID.randomUUID()).body("本文 " + title)
                .postType(PostType.BLOG).visibility(Visibility.PUBLIC).priority(PostPriority.NORMAL)
                .status(PostStatus.DRAFT).readingTimeMinutes((short) 1).build();
        post.issuePreviewToken(issued.hash(), LocalDateTime.now().plusDays(1));
        postId = postRepository.saveAndFlush(post).getId();
        seedRoleOnlyAdmin(fx);
    }

    @AfterEach
    void deleteSeededRows() {
        if (postId != null) {
            new TransactionTemplate(tm).executeWithoutResult(t -> postRepository.deleteById(postId));
        }
    }

    @Test
    @DisplayName("PR-Z の経路（経路台帳 R-quickmemo-1・R-public-41・R-moderation-1・R-moderation-2）が Matrix 表に載っている")
    void 表に経路が載っている() {
        assertThat(ScopeContentMatrixTable.load(matrixFile()).ids())
                .containsExactlyInAnyOrder("R-quickmemo-1", "R-public-41", "R-moderation-1", "R-moderation-2");
    }

    @TestFactory
    @DisplayName("ロールだけ残った元管理者・非在籍の親組織 ADMIN は部外者と同一応答")
    Stream<DynamicTest> ロールだけ残った元管理者と親組織ADMINは部外者と同一() {
        return roleOnlyAdminAndParentOrgAdminAreOutsiders(Set.of("R-quickmemo-1", "R-public-41", "R-moderation-1", "R-moderation-2"));
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }

    @Test
    @DisplayName("プレビュー: 非公開チームでは未ログインも不在のトークンと同一応答で、本文・題名を返さない。公開チームでは従来どおり未ログインでも読める")
    void プレビューの未ログイン() throws Exception {
        Response capped = anonymous(PREVIEW + token);
        Response absent = anonymous(PREVIEW + ABSENT_TOKEN);
        assertThat(isRejection(absent)).as("不在のトークンは拒否: %s", absent).isTrue();
        assertThat(sameAsOutsider(capped, absent)).as("capped=%s absent=%s", capped, absent).isTrue();
        assertThat(capped.body()).doesNotContain(title);

        setTeamVisibility("SUPPORTERS_AND_ABOVE");
        Response open = anonymous(PREVIEW + token);
        assertThat(open.status()).as("公開チームでは従来どおり: %s", open).isEqualTo(200);
        assertThat(open.body()).contains(title);
    }

    @Test
    @DisplayName("プレビュー: 非公開チームでは在籍しない SYSTEM_ADMIN も不在のトークンと同一応答（トークン経路は免除しない）")
    void プレビューのSYSTEM_ADMIN() throws Exception {
        Response sysAdmin = RoleOnlyAdminSupport.getAs(mvc, objectMapper, PREVIEW + token, fixture.user(Actor.SYSTEM_ADMIN));
        Response absent = RoleOnlyAdminSupport.getAs(mvc, objectMapper, PREVIEW + ABSENT_TOKEN,
                fixture.user(Actor.SYSTEM_ADMIN));
        assertThat(sameAsOutsider(sysAdmin, absent)).as("sysAdmin=%s absent=%s", sysAdmin, absent).isTrue();
        assertThat(sysAdmin.body()).doesNotContain(title);
    }

    @Test
    @DisplayName("§3.6 に従い運用管理者は業務データを読めない: チームタグ一覧は在籍の無い SYSTEM_ADMIN に部外者と同一応答（docs/security/03 §3.6・#4965）")
    void タグ一覧の運用管理者は部外者と同一() throws Exception {
        String path = "/api/v1/teams/" + fixture.teamId + "/tags";
        Response sysAdmin = RoleOnlyAdminSupport.getAs(mvc, objectMapper, path, fixture.user(Actor.SYSTEM_ADMIN));
        Response outsider = RoleOnlyAdminSupport.getAs(mvc, objectMapper, path, fixture.user(Actor.OUTSIDER));
        assertThat(isRejection(outsider)).as("部外者は拒否: %s", outsider).isTrue();
        assertThat(sameAsOutsider(sysAdmin, outsider)).as("actual=%s outsider=%s", sysAdmin, outsider).isTrue();
    }

    private Response anonymous(String path) throws Exception {
        MvcResult result = mvc.perform(get(path)).andReturn();
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        String code = null;
        String message = null;
        if (!body.isBlank() && body.trim().startsWith("{")) {
            var error = objectMapper.readTree(body).path("error");
            code = error.path("code").isMissingNode() ? null : error.path("code").asText();
            message = error.path("message").isMissingNode() ? null : error.path("message").asText();
        }
        return new Response(result.getResponse().getStatus(), code, message, body);
    }
}
