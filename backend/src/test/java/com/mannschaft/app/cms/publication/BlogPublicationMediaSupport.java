package com.mannschaft.app.cms.publication;

import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.entity.BlogPostPublicationRequestMediaEntity;
import com.mannschaft.app.common.storage.PresignedUploadResult;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.common.storage.quota.entity.StoragePlanEntity;
import com.mannschaft.app.common.storage.quota.entity.StorageSubscriptionEntity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 掲載申請の画像（固定・複製・容量）の試練の土台。
 *
 * <p>R2 は外部境界なのでモックにする（実 SDK 接続を避ける）。画像は本番と同じく
 * {@code POST /api/v1/blog/media/upload-url} → {@code POST /{mediaId}/complete} で台帳・ACL・使用量を作り、
 * 個人記事は {@code POST /api/v1/users/me/blog/posts} で作る（本文の画像は作成時に記事へ紐付く）。
 * テストのトランザクションは持たない（孤立掃除・コミット失敗・補償削除を本物の境界で見るため）。</p>
 */
abstract class BlogPublicationMediaSupport extends BlogPublicationItSupport {

    protected static final long SIZE = 1024L;

    /**
     * フィールド名は既存の多数派（{@code r2StorageService}）に揃える。型指定の override はフィールド名も構成キーに入るので、
     * 名前を変えると構成キーが 1 つ増える（規約 31 のラチェット）。
     */
    @MockitoBean
    protected R2StorageService r2StorageService;

    /** R2 上に「ある」ことにしたキー。copyObject・delete で増減する。 */
    protected final Map<String, Long> objects = new HashMap<>();

    @BeforeEach
    void stubR2() {
        given(r2StorageService.generateUploadUrl(anyString(), anyString(), any(Duration.class))).willAnswer(inv -> {
            String key = inv.getArgument(0);
            objects.put(key, SIZE);
            return new PresignedUploadResult("https://upload.invalid/" + key, key, 600);
        });
        given(r2StorageService.objectExists(anyString())).willAnswer(inv -> objects.containsKey((String) inv.getArgument(0)));
        given(r2StorageService.getObjectSize(anyString())).willAnswer(inv -> objects.getOrDefault((String) inv.getArgument(0), 0L));
        given(r2StorageService.generateDownloadUrl(anyString(), any(Duration.class)))
                .willAnswer(inv -> "https://signed.invalid/" + inv.getArgument(0));
        org.mockito.BDDMockito.willAnswer(inv -> {
            String src = inv.getArgument(0);
            if (!objects.containsKey(src)) {
                throw new IllegalStateException("R2 に無いキーの複製: " + src);
            }
            objects.put(inv.getArgument(1), objects.get(src));
            return null;
        }).given(r2StorageService).copyObject(anyString(), anyString());
        org.mockito.BDDMockito.willAnswer(inv -> objects.remove((String) inv.getArgument(0)))
                .given(r2StorageService).delete(anyString());
    }

    @AfterEach
    void removeMediaFixtures() {
        if (c == null) {
            return;
        }
        // 孤立掃除は全件を走査するので、このテストの利用者が上げた行を残さない
        jdbc.update("DELETE FROM blog_media_uploads WHERE uploader_id IN (?, ?, ?)", c.yamada, c.bucho, c.sato);
    }

    // ── 画像と記事 ──────────────────────────────────────────────────────────

    /** 画像を本番の経路で上げて確定し、r2Key を返す。 */
    protected String upload(long ownerId, String scopeType, long scopeId) throws Exception {
        MvcResult issued = send(post("/api/v1/blog/media/upload-url"), ownerId, Map.of(
                "media_type", "IMAGE", "content_type", "image/png", "file_size", SIZE,
                "scope_type", scopeType, "scope_id", scopeId));
        assertThat(outcome(issued)).as("upload-url").isEqualTo("200");
        long mediaId = data(issued).path("media_id").asLong();
        String key = data(issued).path("file_key").asText();
        assertThat(outcome(send(post("/api/v1/blog/media/{id}/complete", mediaId), ownerId, null)))
                .as("complete").isEqualTo("204");
        return key;
    }

    protected String uploadPersonal(long ownerId) throws Exception {
        return upload(ownerId, "PERSONAL", ownerId);
    }

    /** アップロードを確定しないまま（UPLOADING・ACL PENDING）のキー。 */
    protected String uploadIncomplete(long ownerId) throws Exception {
        MvcResult issued = send(post("/api/v1/blog/media/upload-url"), ownerId, Map.of(
                "media_type", "IMAGE", "content_type", "image/png", "file_size", SIZE,
                "scope_type", "PERSONAL", "scope_id", ownerId));
        assertThat(outcome(issued)).isEqualTo("200");
        return data(issued).path("file_key").asText();
    }

    protected static String img(String key) {
        return "![画像](" + key + ")";
    }

    /** 個人記事を API で作って公開状態にする（本文の画像は作成時に記事へ紐付く）。 */
    protected long createPersonal(long ownerId, String body, String cover) throws Exception {
        Map<String, Object> req = new HashMap<>();
        req.put("title", "画像つきの記事 " + UUID.randomUUID());
        req.put("body", body);
        req.put("visibility", "PUBLIC");
        if (cover != null) {
            req.put("coverImageUrl", cover);
        }
        MvcResult created = send(post(MY_POSTS), ownerId, req);
        assertThat(outcome(created)).as("個人記事の作成").isEqualTo("201");
        long id = data(created).path("id").asLong();
        jdbc.update("UPDATE blog_posts SET status = 'PUBLISHED', published_at = NOW() - INTERVAL 1 HOUR WHERE id = ?",
                id);
        return id;
    }

    /** 申請 API でサッカー部へ申請し、申請 ID を返す。 */
    protected UUID applyToSoccer(long postId) throws Exception {
        MvcResult r = apply(c.yamada, postId, toTeam(c.soccer, "MEMBERS_ONLY"));
        assertThat(outcome(r)).as("申請").isEqualTo("201");
        return requestIdOf(r);
    }

    /** 申請の固定行を直接置いた PENDING（承認だけを見たいテスト用）。 */
    protected UUID pendingWithPins(long postId, Long teamId, Long orgId, String... keys) {
        UUID id = pendingRequest(postId, c.yamada, teamId, orgId, Visibility.MEMBERS_ONLY);
        inTx(() -> {
            for (String key : keys) {
                em.persist(BlogPostPublicationRequestMediaEntity.builder().publicationRequestId(id).s3Key(key).build());
            }
            em.flush();
        });
        return id;
    }

    // ── 読み取り ────────────────────────────────────────────────────────────

    protected List<String> pinnedKeys(UUID requestId) {
        return jdbc.queryForList("SELECT s3_key FROM blog_post_publication_request_media "
                + "WHERE publication_request_id = ? ORDER BY s3_key", String.class, bin(requestId));
    }

    protected List<Map<String, Object>> mediaOf(long postId) {
        return jdbc.queryForList("SELECT * FROM blog_media_uploads WHERE blog_post_id = ? ORDER BY id", postId);
    }

    protected boolean mediaRowExists(String key) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM blog_media_uploads WHERE s3_key = ?", Long.class, key) > 0;
    }

    protected long teamUsed(long teamId) {
        List<Long> used = jdbc.queryForList("SELECT used_bytes FROM storage_subscriptions WHERE scope_type = 'TEAM' "
                + "AND scope_id = ?", Long.class, teamId);
        return used.isEmpty() ? 0L : used.get(0);
    }

    /** 孤立掃除の対象になるよう、行を 100 時間前の未紐付けにする。 */
    protected void ageAsOrphan(String key) {
        jdbc.update("UPDATE blog_media_uploads SET blog_post_id = NULL, created_at = NOW() - INTERVAL 100 HOUR "
                + "WHERE s3_key = ?", key);
    }

    // ── 容量 ────────────────────────────────────────────────────────────────

    /**
     * 既定プランの無い試験 DB で容量の判定が通るよう、登場人物の個人・掲載先の契約を十分な容量で置く
     * （容量の境界を見るテストは {@link #teamPlan} で置き直す）。
     */
    @BeforeEach
    void provisionStorage() {
        for (Long user : new Long[]{c.yamada, c.sato, c.bucho}) {
            scopePlan("PERSONAL", user, 1_000_000_000L, null, null, 0);
        }
        scopePlan("TEAM", c.soccer, 1_000_000_000L, null, null, 0);
        scopePlan("ORGANIZATION", c.association, 1_000_000_000L, null, null, 0);
    }

    /** 掲載先チームの契約を、指定のプランと使用量で置き直す。 */
    protected void teamPlan(long teamId, long includedBytes, Long maxBytes, BigDecimal pricePerExtraGb, long used) {
        scopePlan("TEAM", teamId, includedBytes, maxBytes, pricePerExtraGb, used);
    }

    protected void scopePlan(String scopeType, long scopeId, long includedBytes, Long maxBytes,
                             BigDecimal pricePerExtraGb, long used) {
        inTx(() -> {
            em.createNativeQuery("DELETE FROM storage_subscriptions WHERE scope_type = :t AND scope_id = :id")
                    .setParameter("t", scopeType).setParameter("id", scopeId).executeUpdate();
            StoragePlanEntity plan = StoragePlanEntity.builder().name("試練 " + UUID.randomUUID())
                    .scopeLevel(scopeType).includedBytes(includedBytes).maxBytes(maxBytes)
                    .priceMonthly(BigDecimal.ZERO).pricePerExtraGb(pricePerExtraGb).isDefault(false)
                    .sortOrder((short) 99).build();
            em.persist(plan);
            em.flush();
            em.persist(StorageSubscriptionEntity.builder().scopeType(scopeType).scopeId(scopeId).planId(plan.getId())
                    .usedBytes(used).fileCount(0).build());
            em.flush();
        });
    }
}
