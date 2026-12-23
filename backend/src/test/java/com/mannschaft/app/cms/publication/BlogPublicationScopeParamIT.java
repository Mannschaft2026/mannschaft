package com.mannschaft.app.cms.publication;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.test.web.servlet.MvcResult;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;

/**
 * CMP-261207-0834 {チーム, 組織} の同じ表（試練・AC-62）。
 *
 * <p>申請・取消・承認・却下・取り下げ・即掲載・画像の複製・連動の主要ケースを、掲載先がチーム（サッカー部）でも
 * 組織（協会）でも同じ結果になることで固定する。組織は organization_id 側の写し・CMS_025・
 * {@code blog/ORGANIZATION/{id}/} への複製。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261207-0834 チームと組織の同じ表（試練）")
class BlogPublicationScopeParamIT extends BlogPublicationMediaSupport {

    enum Scope { TEAM, ORGANIZATION }

    private long target(Scope s) {
        return s == Scope.TEAM ? c.soccer : c.association;
    }

    private Long admin(Scope s) {
        return s == Scope.TEAM ? c.bucho : c.kaicho;
    }

    private Map<String, Object> to(Scope s, String visibility) {
        return s == Scope.TEAM ? toTeam(c.soccer, visibility) : toOrg(c.association, visibility);
    }

    private Map<String, Object> toMissing(Scope s) {
        return s == Scope.TEAM ? toTeam(MISSING_ID, "MEMBERS_ONLY") : toOrg(MISSING_ID, "MEMBERS_ONLY");
    }

    private String column(Scope s) {
        return s == Scope.TEAM ? "team_id" : "organization_id";
    }

    private Map<String, Object> liveCopy(Scope s, long postId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM blog_posts WHERE source_post_id = ? AND "
                + column(s) + " = ? AND deleted_at IS NULL", postId, target(s));
        return rows.isEmpty() ? null : rows.get(0);
    }

    private UUID applyTo(Scope s, long postId) throws Exception {
        MvcResult r = apply(c.yamada, postId, to(s, "MEMBERS_ONLY"));
        assertThat(outcome(r)).as("%s 申請", s).isEqualTo("201");
        return requestIdOf(r);
    }

    @ParameterizedTest(name = "AC-62: {0} 申請・取消・不存在の掲載先")
    @EnumSource(Scope.class)
    @DisplayName("AC-62: 申請・取消・不存在の掲載先（チームは CMS_024・組織は CMS_025）")
    void ac62_申請と取消(Scope s) throws Exception {
        long postId = personalPost(c.yamada);
        UUID id = applyTo(s, postId);
        assertThat(requestRow(id).get(column(s))).isNotNull();
        assertThat(outcome(cancel(c.yamada, id))).isEqualTo("204");
        assertThat(requestStatus(id)).isEqualTo("CANCELLED");
        assertThat(outcome(apply(c.yamada, postId, toMissing(s))))
                .isEqualTo(s == Scope.TEAM ? "404 CMS_024" : "404 CMS_025");
    }

    @ParameterizedTest(name = "AC-62: {0} 承認・却下・取り下げ")
    @EnumSource(Scope.class)
    @DisplayName("AC-62: 承認で掲載先の側の写しができ、却下・取り下げも同じ結果")
    void ac62_審査と取り下げ(Scope s) throws Exception {
        long postId = personalPost(c.yamada);
        UUID approved = applyTo(s, postId);
        assertThat(outcome(approve(admin(s), approved, approveBody(1, "MEMBERS_ONLY")))).isEqualTo("200");
        Map<String, Object> copy = liveCopy(s, postId);
        assertThat(copy).isNotNull();
        assertThat(copy.get(s == Scope.TEAM ? "organization_id" : "team_id")).isNull();

        long other = personalPost(c.yamada);
        UUID rejected = applyTo(s, other);
        assertThat(outcome(reject(admin(s), rejected, rejectBody(1, "不可")))).isEqualTo("200");
        assertThat(liveCopy(s, other)).isNull();

        assertThat(outcome(withdraw(admin(s), ((Number) copy.get("id")).longValue()))).isEqualTo("204");
        assertThat(liveCopy(s, postId)).isNull();
        assertThat(requestStatus(approved)).isEqualTo("WITHDRAWN");
    }

    @ParameterizedTest(name = "AC-62: {0} 即掲載")
    @EnumSource(Scope.class)
    @DisplayName("AC-62: 承認不要 ON の即掲載")
    void ac62_即掲載(Scope s) throws Exception {
        if (s == Scope.TEAM) {
            setAutoApprove(c.soccer, null, true);
        } else {
            setAutoApprove(null, c.association, true);
        }
        long postId = personalPost(c.yamada);
        UUID id = applyTo(s, postId);
        assertThat(requestStatus(id)).isEqualTo("APPROVED");
        assertThat(liveCopy(s, postId)).isNotNull();
    }

    @ParameterizedTest(name = "AC-62: {0} 画像の複製")
    @EnumSource(Scope.class)
    @DisplayName("AC-62: 画像は blog/TEAM/{id}/ または blog/ORGANIZATION/{id}/ へ複製される")
    void ac62_画像の複製(Scope s) throws Exception {
        String key = uploadPersonal(c.yamada);
        long postId = createPersonal(c.yamada, img(key), null);
        UUID id = applyTo(s, postId);
        assertThat(outcome(approve(admin(s), id, approveBody(1, "MEMBERS_ONLY")))).isEqualTo("200");
        long copyId = ((Number) liveCopy(s, postId).get("id")).longValue();
        assertThat(mediaOf(copyId)).extracting(m -> String.valueOf(m.get("s3_key")))
                .allMatch(k -> k.startsWith("blog/" + s.name() + "/" + target(s) + "/"));
    }

    @ParameterizedTest(name = "AC-62: {0} 連動")
    @EnumSource(Scope.class)
    @DisplayName("AC-62: 掲載元の削除の連動で掲載先の写しが取り下げられる")
    void ac62_連動(Scope s) throws Exception {
        long postId = personalPost(c.yamada);
        UUID id = applyTo(s, postId);
        assertThat(outcome(approve(admin(s), id, approveBody(1, "MEMBERS_ONLY")))).isEqualTo("200");
        assertThat(outcome(send(delete(MY_POSTS + "/{id}", postId), c.yamada, null))).startsWith("20");
        assertThat(liveCopy(s, postId)).isNull();
        assertThat(requestStatus(id)).isEqualTo("WITHDRAWN");
    }

    @Test
    @DisplayName("AC-62: 協会の写しとサッカー部の写しは別の行になる")
    void ac62_別の行() throws Exception {
        long postId = personalPost(c.yamada);
        UUID soccer = applyTo(Scope.TEAM, postId);
        UUID assoc = applyTo(Scope.ORGANIZATION, postId);
        assertThat(outcome(approve(c.bucho, soccer, approveBody(1, "MEMBERS_ONLY")))).isEqualTo("200");
        assertThat(outcome(approve(c.kaicho, assoc, approveBody(1, "MEMBERS_ONLY")))).isEqualTo("200");
        assertThat(liveCopies(postId)).hasSize(2);
        assertThat(liveCopy(Scope.TEAM, postId).get("id")).isNotEqualTo(liveCopy(Scope.ORGANIZATION, postId).get("id"));
    }
}
