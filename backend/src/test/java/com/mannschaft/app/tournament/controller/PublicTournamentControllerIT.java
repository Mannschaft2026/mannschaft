package com.mannschaft.app.tournament.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.tournament.TournamentFormat;
import com.mannschaft.app.tournament.TournamentStatus;
import com.mannschaft.app.tournament.TournamentVisibility;
import com.mannschaft.app.tournament.entity.TournamentDivisionEntity;
import com.mannschaft.app.tournament.entity.TournamentEntity;
import com.mannschaft.app.tournament.repository.TournamentDivisionRepository;
import com.mannschaft.app.tournament.repository.TournamentRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.cache.CacheManager;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261124-0159 PR-Z3: 公開大会 API（{@code PublicTournamentController} の 6 経路）を実際に呼ぶ契約テスト。
 *
 * <p>公開（PUBLIC）の大会は未ログインで見え、非公開（MEMBERS_AND_ABOVE）の大会は不在の大会と同一応答（ステータス・
 * エラーコード・メッセージ）で、本文に大会名が出ない。公開大会の URL に別大会の部門 ID を混ぜても同じ 404。
 * 公開大会の順位表・対戦表に参加チーム名が出るのは許容する（チームの実在と名前は非機密。中身ではない）。
 * 実 Security フィルタ・実 MySQL。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-Z3 公開大会 API の契約（6 経路）")
class PublicTournamentControllerIT extends AbstractMySqlIntegrationTest {

    private static final long ABSENT = Long.MAX_VALUE;

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private TournamentRepository tournamentRepository;
    @Autowired private TournamentDivisionRepository divisionRepository;
    @Autowired private FeatureFlagRepository featureFlagRepository;
    @Autowired private CacheManager cacheManager;
    @PersistenceContext private EntityManager em;

    private Long orgId;
    private Long publicTournamentId;
    private Long privateTournamentId;
    private Long publicDivisionId;
    private Long privateDivisionId;
    private String publicName;
    private String privateName;

    private record Resp(int status, String code, String message, String body) {
        boolean sameAs(Resp o) {
            return status == o.status && java.util.Objects.equals(code, o.code)
                    && java.util.Objects.equals(message, o.message);
        }
    }

    @BeforeEach
    void setUp() {
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, "FEATURE_EXTENDED_SCOPE_ENABLED");
        // ロールバック後にフラグの真値がキャッシュへ残らないようにする
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                FeatureFlagTestSupport.clearFlagCaches(cacheManager);
            }
        });
        String nonce = Long.toUnsignedString(System.nanoTime(), Character.MAX_RADIX);
        orgId = TeamOrgFixtureHelper.insertOrganization(em, "公開大会組織" + nonce, "pt-org-" + nonce);
        long creator = 9_592_000_000L + (System.nanoTime() % 1_000_000L);
        MembershipTestHelper.insertActiveUser(em, creator);
        publicName = "公開大会" + nonce;
        privateName = "非公開大会" + nonce;
        publicTournamentId = saveTournament(publicName, TournamentVisibility.PUBLIC, creator);
        privateTournamentId = saveTournament(privateName, TournamentVisibility.MEMBERS_AND_ABOVE, creator);
        publicDivisionId = saveDivision(publicTournamentId);
        privateDivisionId = saveDivision(privateTournamentId);
        em.flush();
        em.clear();
    }

    @Test
    @DisplayName("一覧: 未ログインで公開大会だけが見え、非公開大会の名前は出ない")
    void 一覧() throws Exception {
        Resp resp = call(base(orgId));
        assertThat(resp.status()).as("%s", resp).isEqualTo(200);
        assertThat(resp.body()).contains(publicName).doesNotContain(privateName);
    }

    @Test
    @DisplayName("詳細: 公開大会は 200、非公開大会は不在の大会と同一応答で名前が出ない。別組織の URL でも同じ 404")
    void 詳細() throws Exception {
        Resp open = call(base(orgId) + "/" + publicTournamentId);
        assertThat(open.status()).as("%s", open).isEqualTo(200);
        assertThat(open.body()).contains(publicName);
        assertConcealed(base(orgId) + "/" + privateTournamentId, base(orgId) + "/" + ABSENT);
        // 公開大会でも、別の組織の URL から引けない（組織の束縛）
        Resp wrongOrg = call(base(orgId + 1) + "/" + publicTournamentId);
        Resp absent = call(base(orgId + 1) + "/" + ABSENT);
        assertThat(wrongOrg.sameAs(absent)).as("wrong=%s absent=%s", wrongOrg, absent).isTrue();
        assertThat(wrongOrg.body()).doesNotContain(publicName);
    }

    @Test
    @DisplayName("順位表・対戦表: 公開大会の部門は 200。非公開大会、または公開大会の URL に別大会の部門を混ぜた場合は不在と同一応答")
    void 順位表と対戦表() throws Exception {
        for (String tail : List.of("standings", "matrix")) {
            Resp open = call(base(orgId) + "/" + publicTournamentId + "/divisions/" + publicDivisionId + "/" + tail);
            assertThat(open.status()).as("%s %s", tail, open).isEqualTo(200);
            assertConcealed(base(orgId) + "/" + privateTournamentId + "/divisions/" + privateDivisionId + "/" + tail,
                    base(orgId) + "/" + ABSENT + "/divisions/" + ABSENT + "/" + tail);
            // 公開大会の tId に、非公開大会の部門 ID を混ぜる
            Resp mixed = call(base(orgId) + "/" + publicTournamentId + "/divisions/" + privateDivisionId + "/" + tail);
            Resp absentDivision = call(base(orgId) + "/" + publicTournamentId + "/divisions/" + ABSENT + "/" + tail);
            assertThat(mixed.sameAs(absentDivision)).as("%s mixed=%s absent=%s", tail, mixed, absentDivision).isTrue();
            assertThat(mixed.status()).isEqualTo(404);
        }
    }

    @Test
    @DisplayName("ランキング・トーナメント表: 公開大会は大会の不在応答にならず、非公開大会は不在の大会と同一応答")
    void ランキングとトーナメント表() throws Exception {
        Resp bracket = call(base(orgId) + "/" + publicTournamentId + "/bracket");
        assertThat(bracket.status()).as("%s", bracket).isEqualTo(200);
        assertConcealed(base(orgId) + "/" + privateTournamentId + "/bracket", base(orgId) + "/" + ABSENT + "/bracket");

        Resp absentRank = call(base(orgId) + "/" + ABSENT + "/rankings/goals");
        Resp openRank = call(base(orgId) + "/" + publicTournamentId + "/rankings/goals");
        assertThat(openRank.sameAs(absentRank)).as("公開大会は大会の不在応答ではない open=%s absent=%s", openRank, absentRank)
                .isFalse();
        assertConcealed(base(orgId) + "/" + privateTournamentId + "/rankings/goals",
                base(orgId) + "/" + ABSENT + "/rankings/goals");
    }

    private void assertConcealed(String concealedPath, String absentPath) throws Exception {
        Resp concealed = call(concealedPath);
        Resp absent = call(absentPath);
        assertThat(absent.status()).as("不在の応答は 404: %s", absent).isEqualTo(404);
        assertThat(concealed.sameAs(absent)).as("%s concealed=%s absent=%s", concealedPath, concealed, absent).isTrue();
        assertThat(concealed.body()).doesNotContain(privateName);
    }

    private static String base(Long org) {
        return "/api/v1/public/organizations/" + org + "/tournaments";
    }

    private Resp call(String path) throws Exception {
        var result = mockMvc.perform(get(path)).andReturn();
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        String code = null;
        String message = null;
        if (!body.isBlank() && body.trim().startsWith("{")) {
            JsonNode error = objectMapper.readTree(body).path("error");
            code = error.path("code").isMissingNode() ? null : error.path("code").asText();
            message = error.path("message").isMissingNode() ? null : error.path("message").asText();
        }
        return new Resp(result.getResponse().getStatus(), code, message, body);
    }

    private Long saveTournament(String name, TournamentVisibility visibility, long creator) {
        return tournamentRepository.save(TournamentEntity.builder()
                .organizationId(orgId).name(name).format(TournamentFormat.LEAGUE)
                .visibility(visibility).status(TournamentStatus.OPEN).createdBy(creator).build()).getId();
    }

    private Long saveDivision(Long tournamentId) {
        return divisionRepository.save(TournamentDivisionEntity.builder()
                .tournamentId(tournamentId).name("部門").build()).getId();
    }
}
