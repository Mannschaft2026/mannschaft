package com.mannschaft.app.support.test.scopecontent;

import com.fasterxml.jackson.databind.JsonNode;
import com.mannschaft.app.advertising.AdvertiserAccountStatus;
import com.mannschaft.app.advertising.AdvertisingErrorCode;
import com.mannschaft.app.advertising.PricingModel;
import com.mannschaft.app.advertising.campaign.entity.AdMessagingCampaign;
import com.mannschaft.app.advertising.campaign.entity.AdMessagingCampaignChannel;
import com.mannschaft.app.advertising.campaign.enums.AdChannelType;
import com.mannschaft.app.advertising.campaign.repository.AdMessagingCampaignChannelRepository;
import com.mannschaft.app.advertising.campaign.repository.AdMessagingCampaignRepository;
import com.mannschaft.app.advertising.entity.AdCampaignEntity;
import com.mannschaft.app.advertising.entity.AdEntity;
import com.mannschaft.app.advertising.entity.AdInvoiceEntity;
import com.mannschaft.app.advertising.entity.AdvertiserAccountEntity;
import com.mannschaft.app.advertising.repository.AdCampaignRepository;
import com.mannschaft.app.advertising.repository.AdEntityRepository;
import com.mannschaft.app.advertising.repository.AdInvoiceRepository;
import com.mannschaft.app.advertising.repository.AdvertiserAccountRepository;
import com.mannschaft.app.equipment.entity.EquipmentItemEntity;
import com.mannschaft.app.equipment.repository.EquipmentItemRepository;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import com.mannschaft.app.support.test.scopecontent.ScopeContentMatrixTable.Route;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/**
 * CMP-261124-0159 PR-Z2: チームの広告主ダッシュボード・備品ランキング・補充リンク（advertising）の親チーム上限 Matrix IT
 * （AC-0159-25 への寄与）。
 *
 * <p>表（{@code advertising.yaml}）は管理者専用の読み取り 18 経路。従来は {@code checkAdminOrAbove}
 * （{@code user_roles} のロールだけで判定）だけで守られており、在籍を失ってロールだけ残った元管理者が非公開チームの
 * 広告主アカウント・請求書・キャンペーン実績を読めた。本クラスは 8 区分に加え、その元管理者・SYSTEM_ADMIN の既存挙動・
 * 補充リンクの他チーム／他組織の備品 ID（URL のスコープに属さない ID）を固定する。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-Z2 advertising の親チーム上限 Matrix IT")
class AdvertisingScopeContentAccessMatrixIT extends AbstractScopeContentStaleAdminMatrixIT {

    private static final String REPLENISH_TEAM = "/api/v1/teams/{teamId}/equipment/{equipmentItemId}/replenish-link";
    private static final String REPLENISH_ORG = "/api/v1/organizations/{orgId}/equipment/{equipmentItemId}/replenish-link";

    @Autowired private AdvertiserAccountRepository advertiserAccountRepository;
    @Autowired private AdCampaignRepository adCampaignRepository;
    @Autowired private AdEntityRepository adEntityRepository;
    @Autowired private AdInvoiceRepository adInvoiceRepository;
    @Autowired private AdMessagingCampaignRepository messagingCampaignRepository;
    @Autowired private AdMessagingCampaignChannelRepository channelRepository;
    @Autowired private EquipmentItemRepository equipmentItemRepository;
    @Autowired private PlatformTransactionManager tm;

    private Long accountId;
    private Long campaignId;
    /** 状態遷移・編集を業務エラーで止めるための ACTIVE のキャンペーン（副作用の監査ログを出さない）。 */
    private Long activeCampaignId;
    private Long adId;
    private UUID channelId;
    private Long invoiceId;
    private UUID messagingCampaignId;
    private Long itemId;
    private Long otherTeamItemId;
    private Long parentOrgItemId;
    private Long otherOrgItemId;
    private final List<Long> itemIds = new ArrayList<>();

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "advertising.yaml");
    }

    @Override
    protected String resolveParam(String name, String value) {
        return switch (value) {
            case "@messaging" -> String.valueOf(messagingCampaignId);
            case "@campaign" -> String.valueOf(campaignId);
            case "@invoice" -> String.valueOf(invoiceId);
            case "@item" -> String.valueOf(itemId);
            default -> super.resolveParam(name, value);
        };
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        Long admin = fx.user(Actor.ADMIN);
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        accountId = advertiserAccountRepository.save(AdvertiserAccountEntity.builder()
                .scopeType(ScopeType.TEAM).scopeId(fx.teamId).status(AdvertiserAccountStatus.ACTIVE)
                .companyName("上限試練の広告主").contactEmail("c59-adv-" + suffix + "@example.com").build()).getId();
        campaignId = adCampaignRepository.save(AdCampaignEntity.builder()
                .advertiserAccountId(accountId).name("上限試練のキャンペーン").pricingModel(PricingModel.CPM).build())
                .getId();
        adId = adEntityRepository.save(AdEntity.builder().campaignId(campaignId).title("上限試練のクリエイティブ")
                .destinationUrl("https://example.com/c59").build()).getId();
        activeCampaignId = adCampaignRepository.save(AdCampaignEntity.builder()
                .advertiserAccountId(accountId).name("上限試練の配信中キャンペーン").pricingModel(PricingModel.CPM)
                .status(AdCampaignEntity.CampaignStatus.ACTIVE).build()).getId();
        invoiceId = adInvoiceRepository.save(AdInvoiceEntity.builder().advertiserAccountId(accountId)
                .invoiceNumber("C59-" + suffix).invoiceMonth(LocalDate.of(2026, 1, 1)).build()).getId();
        messagingCampaignId = messagingCampaignRepository.save(AdMessagingCampaign.builder()
                .advertiserAccountId(accountId).scopeType(ScopeType.TEAM).scopeId(fx.teamId)
                .name("上限試練のメッセージ型").startsAt(LocalDateTime.of(2026, 7, 1, 0, 0))
                .endsAt(LocalDateTime.of(2026, 7, 31, 23, 59)).createdByUserId(admin).build()).getId();
        channelId = channelRepository.save(AdMessagingCampaignChannel.builder().campaignId(messagingCampaignId)
                .channelType(AdChannelType.ANNOUNCEMENT).locale("ja").subject("上限試練の件名")
                .bodyMarkdown("上限試練の本文").build()).getId();
        itemId = saveItem(fx.teamId, null, "B0C59OWN01", suffix + "a");
        otherTeamItemId = saveItem(fx.otherTeamId, null, "B0C59OTH01", suffix + "b");
        parentOrgItemId = saveItem(null, fx.parentOrgId, "B0C59ORG01", suffix + "c");
        otherOrgItemId = saveItem(null, fx.otherOrgId, "B0C59OOR01", suffix + "d");
        seedStaleAdmin(fx);
    }

    private Long saveItem(Long teamId, Long organizationId, String asin, String qrSuffix) {
        Long id = equipmentItemRepository.save(EquipmentItemEntity.builder().teamId(teamId)
                .organizationId(organizationId).name("上限試練の備品").qrCode("c59-qr-" + qrSuffix)
                .amazonAsin(asin).build()).getId();
        itemIds.add(id);
        return id;
    }

    /** 作成したテストデータだけを消す（フィクスチャ本体の削除より前に走る）。 */
    @AfterEach
    void deleteSeededRows() {
        if (fixture == null || accountId == null) {
            return;
        }
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            em.createNativeQuery("DELETE FROM ads WHERE campaign_id IN (:ids)")
                    .setParameter("ids", List.of(campaignId, activeCampaignId)).executeUpdate();
            channelRepository.findById(channelId).ifPresent(channelRepository::delete);
            em.flush();
            em.createNativeQuery("DELETE FROM ad_credit_limit_requests WHERE advertiser_account_id = :id")
                    .setParameter("id", accountId).executeUpdate();
            em.createNativeQuery("DELETE FROM ad_campaigns WHERE advertiser_account_id = :id")
                    .setParameter("id", accountId).executeUpdate();
            em.createNativeQuery("DELETE FROM ad_invoices WHERE advertiser_account_id = :id")
                    .setParameter("id", accountId).executeUpdate();
            em.createNativeQuery("DELETE FROM ad_messaging_campaigns WHERE advertiser_account_id = :id")
                    .setParameter("id", accountId).executeUpdate();
            em.createNativeQuery("DELETE FROM advertiser_accounts WHERE id = :id").setParameter("id", accountId)
                    .executeUpdate();
            if (!itemIds.isEmpty()) {
                em.createNativeQuery("DELETE FROM equipment_items WHERE id IN (:ids)").setParameter("ids", itemIds)
                        .executeUpdate();
            }
        });
        itemIds.clear();
    }

    private static Route route(String id, String path, Map<String, String> params) {
        return new Route(id, "GET", path, params, Map.of());
    }

    @Test
    @DisplayName("advertising の全読み取り経路（経路台帳 R-advertising-1〜18）が Matrix 表に載っている")
    void 表に全読み取り経路が載っている() {
        Set<String> expected = new java.util.TreeSet<>();
        IntStream.rangeClosed(1, 18).forEach(n -> expected.add("R-advertising-" + n));
        assertThat(ScopeContentMatrixTable.load(matrixFile()).ids()).containsExactlyInAnyOrderElementsOf(expected);
    }

    @Test
    @DisplayName("在籍なし・ロール残存の元管理者（user_roles の ADMIN だけ）は、非公開チームの全 18 経路で部外者と同一応答")
    void 在籍なしロール残存の管理者() throws Exception {
        for (Route route : ScopeContentMatrixTable.load(matrixFile()).routes()) {
            Response outsider = perform(route, Actor.OUTSIDER);
            Response stale = performAsUser(route, staleAdminId);
            assertThat(isRejection(outsider)).as("%s 部外者は拒否: %s", route.id(), outsider).isTrue();
            assertThat(sameAsOutsider(stale, outsider))
                    .as("%s 在籍なし・ロール残存の ADMIN は部外者と同一応答: stale=%s outsider=%s", route.id(), stale, outsider)
                    .isTrue();
            assertThat(stale.body()).as("%s 元管理者に中身を返さない", route.id())
                    .doesNotContain("上限試練の").doesNotContain("B0C59OWN01");
        }
    }

    @Test
    @DisplayName("SYSTEM_ADMIN（閲覧者本人の読み取り・区分 (a)）の結果は、非公開チームでも公開チームのときと同一（本戦役前どおり）")
    void SYSTEM_ADMINの既存挙動は変えない() throws Exception {
        List<Route> routes = ScopeContentMatrixTable.load(matrixFile()).routes();
        List<Response> capped = new ArrayList<>();
        for (Route route : routes) {
            capped.add(perform(route, Actor.SYSTEM_ADMIN));
        }
        setTeamVisibility("SUPPORTERS_AND_ABOVE");
        try {
            for (int i = 0; i < routes.size(); i++) {
                Response open = perform(routes.get(i), Actor.SYSTEM_ADMIN);
                assertThat(sameAsOutsider(capped.get(i), open))
                        .as("%s SYSTEM_ADMIN は非公開でも公開中と同一応答: private=%s public=%s", routes.get(i).id(),
                                capped.get(i), open)
                        .isTrue();
            }
        } finally {
            setTeamVisibility("MEMBERS_AND_ABOVE");
        }
    }

    @Test
    @DisplayName("補充リンク（チーム）: 自チームの URL で別チームの備品 ID を引いても、不在の ID と同一の拒否（ASIN を返さない）")
    void 補充リンクの別チーム備品ID() throws Exception {
        for (Actor actor : List.of(Actor.ADMIN, Actor.DEPUTY_ADMIN)) {
            assertOtherScopeIdIsConcealed(REPLENISH_TEAM, "equipmentItemId", String.valueOf(otherTeamItemId), actor);
            Response other = perform(route("replenish-other-team", REPLENISH_TEAM,
                    Map.of("equipmentItemId", String.valueOf(otherTeamItemId))), actor);
            assertThat(other.body()).as("%s 別チームの備品の ASIN を返さない", actor).doesNotContain("B0C59OTH01");
        }
        Response own = perform(route("replenish-own", REPLENISH_TEAM, Map.of("equipmentItemId", String.valueOf(itemId))),
                Actor.ADMIN);
        assertThat(own.status()).as("自チームの備品は従来どおり 2xx（対照）: %s", own).isBetween(200, 299);
        assertThat(own.body()).as("自チームの備品は ASIN を含むリンクが返る（対照）").contains("B0C59OWN01");
    }

    @Test
    @DisplayName("補充リンク（組織）: 自組織の URL で別組織の備品 ID・チームの備品 ID を引いても、不在の ID と同一の拒否")
    void 補充リンクの別組織備品ID() throws Exception {
        assertOtherScopeIdIsConcealed(REPLENISH_ORG, "equipmentItemId", String.valueOf(otherOrgItemId),
                Actor.PARENT_ORG_ADMIN);
        assertOtherScopeIdIsConcealed(REPLENISH_ORG, "equipmentItemId", String.valueOf(itemId), Actor.PARENT_ORG_ADMIN);
        Response own = perform(route("replenish-own-org", REPLENISH_ORG,
                Map.of("equipmentItemId", String.valueOf(parentOrgItemId))), Actor.PARENT_ORG_ADMIN);
        assertThat(own.status()).as("自組織の備品は従来どおり 2xx（対照）: %s", own).isBetween(200, 299);
        assertThat(own.body()).as("自組織の備品は ASIN を含むリンクが返る（対照）").contains("B0C59ORG01");
    }

    @Test
    @DisplayName("在籍なし・ロール残存の元管理者は、公開チームでは全 18 経路を従来どおり読め（2xx）、非公開チームでは部外者と同一応答（上限は非公開チームだけ）")
    void 元管理者は公開チームでは読め非公開チームでは拒否される() throws Exception {
        List<Route> routes = ScopeContentMatrixTable.load(matrixFile()).routes();
        for (Route route : routes) {
            Response outsider = perform(route, Actor.OUTSIDER);
            Response stale = performAsUser(route, staleAdminId);
            assertThat(isRejection(outsider)).as("%s 部外者は拒否: %s", route.id(), outsider).isTrue();
            assertThat(sameAsOutsider(stale, outsider))
                    .as("%s 非公開チームの元管理者は部外者と同一応答: stale=%s outsider=%s", route.id(), stale, outsider)
                    .isTrue();
        }
        setTeamVisibility("SUPPORTERS_AND_ABOVE");
        try {
            for (Route route : routes) {
                Response stale = performAsUser(route, staleAdminId);
                assertThat(stale.status()).as("%s 公開チームの元管理者は従来どおり 2xx: %s", route.id(), stale)
                        .isBetween(200, 299);
            }
        } finally {
            setTeamVisibility("MEMBERS_AND_ABOVE");
        }
    }

    /**
     * 既存データを応答で返す書き込み（中身を返す書き込み。F00 §20.5.1）。{@code expectedCode} が null のものは成功（2xx）、
     * 値があるものは認可を通過した後の業務エラー（状態が合わない対象を選び、状態遷移・監査ログの副作用を出さない）。
     */
    private record ContentWrite(String name, String method, String path, String body, String expectedCode) { }

    private List<ContentWrite> contentReturningWrites() {
        String messaging = "/api/v1/teams/{teamId}/advertiser/campaigns/messaging/" + messagingCampaignId;
        String operational = "/api/v1/teams/{teamId}/advertiser/ad-campaigns/";
        String notEditable = AdvertisingErrorCode.AD_027.getCode();
        return List.of(
                new ContentWrite("メッセージ型の更新", "PUT", messaging,
                        "{\"name\":\"上限試練の更新\",\"totalBudgetYen\":300000,\"startsAt\":\"2027-07-01T00:00:00\","
                                + "\"endsAt\":\"2027-07-31T23:59:00\",\"scheduledTimezone\":\"Asia/Tokyo\"}", null),
                new ContentWrite("メッセージ型のチャネル更新", "PUT", messaging + "/channels/" + channelId,
                        "{\"channelType\":\"ANNOUNCEMENT\",\"locale\":\"ja\",\"subject\":\"上限試練の件名\","
                                + "\"bodyMarkdown\":\"上限試練の本文\"}", null),
                new ContentWrite("メッセージ型の推定リーチ", "POST", messaging + "/preview", null, null),
                new ContentWrite("クリエイティブの更新", "PUT",
                        operational + campaignId + "/creatives/" + adId, "{\"title\":\"上限試練のクリエイティブ\"}", null),
                new ContentWrite("運用型の編集", "PUT", operational + activeCampaignId,
                        "{\"name\":\"上限試練\",\"pricingModel\":\"CPM\",\"dailyBudget\":1000,"
                                + "\"startDate\":\"2027-01-01\",\"rateCardId\":1}", notEditable),
                new ContentWrite("運用型の申請", "POST", operational + activeCampaignId + "/submit", null, notEditable),
                new ContentWrite("運用型の一時停止", "POST", operational + campaignId + "/pause", null, notEditable),
                new ContentWrite("運用型の再開", "POST", operational + campaignId + "/resume", null, notEditable),
                new ContentWrite("運用型の終了", "POST", operational + campaignId + "/end", null, notEditable),
                new ContentWrite("広告主アカウントの更新", "PATCH", "/api/v1/teams/{teamId}/advertiser/account",
                        "{\"companyName\":\"上限試練の広告主\"}", null),
                new ContentWrite("増額申請", "POST", "/api/v1/teams/{teamId}/advertiser/credit-limit-requests",
                        "{\"requestedLimit\":50,\"reason\":\"上限試練\"}", AdvertisingErrorCode.AD_020.getCode()));
    }

    private void assertPassedAuthorization(ContentWrite w, Response actual, String who) {
        if (w.expectedCode() == null) {
            assertThat(actual.status()).as("%s %s は認可を通過して 2xx: %s", w.name(), who, actual).isBetween(200, 299);
        } else {
            assertThat(actual.code()).as("%s %s は認可を通過して業務エラー: %s", w.name(), who, actual)
                    .isEqualTo(w.expectedCode());
        }
    }

    @Test
    @DisplayName("中身を返す書き込み（既存データを応答で返す PUT・PATCH・POST）: 非公開チームの元管理者は部外者と同一応答、"
            + "在籍する ADMIN と公開チームの元管理者は従来どおり認可を通過する")
    void 中身を返す書き込みも上限で拒否される() throws Exception {
        List<ContentWrite> writes = contentReturningWrites();
        for (ContentWrite w : writes) {
            Response outsider = send(w, fixture.user(Actor.OUTSIDER));
            Response stale = send(w, staleAdminId);
            assertThat(isRejection(outsider)).as("%s 部外者は拒否: %s", w.name(), outsider).isTrue();
            assertThat(sameAsOutsider(stale, outsider))
                    .as("%s 非公開チームの元管理者は部外者と同一応答: stale=%s outsider=%s", w.name(), stale, outsider).isTrue();
            assertThat(stale.body()).as("%s 元管理者に中身を返さない", w.name()).doesNotContain("上限試練の");
            assertPassedAuthorization(w, send(w, fixture.user(Actor.ADMIN)), "在籍する ADMIN");
        }
        setTeamVisibility("SUPPORTERS_AND_ABOVE");
        try {
            for (ContentWrite w : writes) {
                assertPassedAuthorization(w, send(w, staleAdminId), "公開チームの元管理者");
            }
        } finally {
            setTeamVisibility("MEMBERS_AND_ABOVE");
        }
    }

    private Response send(ContentWrite w, Long userId) throws Exception {
        MockHttpServletRequestBuilder builder = request(HttpMethod.valueOf(w.method()),
                w.path().replace("{teamId}", String.valueOf(fixture.teamId))).with(user(String.valueOf(userId)));
        if (w.body() != null) {
            builder = builder.contentType(MediaType.APPLICATION_JSON).content(w.body());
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
