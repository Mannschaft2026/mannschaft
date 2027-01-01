package com.mannschaft.app.gallery;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.storage.PresignedUploadResult;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 認可根治戦役 Wave3-B5: gallery ドメイン（{@code PhotoAlbumController} /
 * {@code PhotoController}）の書込CRUD・DL 系 API 契約テスト（試練）。
 *
 * <p>正本: 依頼文（Wave3-B5 gallery節）・{@code AccessControlService}
 * （{@code checkMembership}/{@code checkAdminOrAbove}）・{@code PhotoAlbumEntity.allowMemberUpload}
 * （member アップロード許可トグルの実効化）。金型: {@code DigestScopeContractIT}
 * （ID-only エンドポイントは entity 由来 scope で認可判定）。見られないアルバム・写真への越境は、無いときと同じ 404
 * （CMP-261230-0622。それ以前は 403 だった）。見られる人の権限不足は 403 のまま。</p>
 *
 * <p>対象（読取専用の一覧/詳細/写真一覧は {@code PhotoAlbumVisibilityResolver} 等
 * 既存の可視性層でカバー済みのため対象外。本 IT は「書込CRUD/ダウンロード」に限定）:</p>
 * <ul>
 *   <li>PhotoAlbumController: createAlbum/updateAlbum/deleteAlbum（管理）・
 *       uploadPhotos（メンバー必須 + ADMIN or allowMemberUpload=true）・
 *       downloadAlbum（メンバー必須のDL）</li>
 *   <li>PhotoController: updatePhoto/deletePhoto（管理）・downloadPhoto（メンバー必須のDL）</li>
 * </ul>
 *
 * <p>{@code GalleryMediaUploadService#generateUploadUrl}（presigned URL 発行）は
 * uploadPhotos と同一の認可ポリシーを共有するため、本 IT では直接の対象に含めない
 * （実装は同一ヘルパー {@code PhotoAlbumService.resolveScopeId/resolveScopeType} を使用）。</p>
 *
 * <p>R2StorageService は外部依存のため {@code @MockitoBean} でモックする
 * （DL URL発行・アルバム一括DLのZIPアップロードで使用）。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("gallery ドメイン 書込CRUD/DL API 契約テスト（認可根治 Wave3-B5）")
class GalleryScopeContractIT extends AbstractMySqlIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @PersistenceContext
    private EntityManager em;

    /** R2 は外部依存のため mock（DL URL発行・ZIP アップロードで使用）。 */
    @MockitoBean
    private R2StorageService r2StorageService;

    private Long teamAId;
    private Long teamBId;
    private Long adminAId;
    private Long adminBId;
    private Long memberAId;
    private Long outsiderId;

    @BeforeEach
    void setUp() {
        insertRoleIfAbsent("ADMIN", "管理者", 2);

        teamAId = insertTeam("GL認可契約チームA");
        teamBId = insertTeam("GL認可契約チームB");

        // 認可根治Wave3-B5 根治（真因確定・第2版）: 当初 insertDefaultStoragePlanIfAbsent で
        // storage_plans をシードしただけでは 500（STORAGE_QUOTA_002 = SUBSCRIPTION_NOT_FOUND）が
        // 消えなかった。真因は「シードした行が本テストTXから見えないこと」ではなく、
        // uploadPhotos → StorageQuotaService.recordUpload → ensureSubscription が未存在時に
        // 委譲する StorageSubscriptionProvisioningService#getOrCreateDefault が
        // @Transactional(REQUIRES_NEW) で【別コネクション】を張ることにある。
        // 本 IT はクラスレベル @Transactional（テストTX・本メソッド終了までコミットされない）で
        // 動くため、setUp() で storage_plans に INSERT した行は「同一テストTX内では見えるが、
        // REQUIRES_NEW 側の別コネクションからは（MySQL の分離レベルに関わらず他コネクションの
        // 未コミット変更は不可視のため）絶対に見えない」。結果、別コネクション側の
        // findFirstByScopeLevelAndIsDefaultTrueAndDeletedAtIsNull が常に空を返し、
        // 何度 storage_plans をシードしても SUBSCRIPTION_NOT_FOUND が再現し続けていた。
        // 根治として、write 経路が実際に参照する storage_subscriptions 行そのものを
        // ここで直接補完し、ensureSubscription が REQUIRES_NEW（getOrCreateDefault）に
        // 到達すること自体を回避する。findByScopeTypeAndScopeId はテストTXと同一コネクション上で
        // 実行されるため、ここで補完した行は確実に参照できる。
        Long teamStoragePlanId = insertDefaultStoragePlanIfAbsent(
                "TEAM", "フリー（チーム）GL契約テスト", 5_368_709_120L, 5_368_709_120L);
        insertStorageSubscriptionIfAbsent("TEAM", teamAId, teamStoragePlanId);

        adminAId = insertUser("gl-authz-admin-a@example.com");
        adminBId = insertUser("gl-authz-admin-b@example.com");
        memberAId = insertUser("gl-authz-member-a@example.com");
        outsiderId = insertUser("gl-authz-outsider@example.com");

        MembershipTestHelper.insertUserRole(em, adminAId, "ADMIN", teamAId, null);
        MembershipTestHelper.insertMembership(em, adminAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminBId, "ADMIN", teamBId, null);
        MembershipTestHelper.insertMembership(em, adminBId, ScopeType.TEAM, teamBId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, memberAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);

        em.flush();
        em.clear();

        given(r2StorageService.generateDownloadUrl(anyString(), any(Duration.class)))
                .willReturn("https://r2.example.com/download-dummy");
        given(r2StorageService.generateUploadUrl(anyString(), anyString(), any(Duration.class)))
                .willAnswer(call -> new PresignedUploadResult(
                        "https://r2.example.com/upload-dummy", call.getArgument(0), 600L));
        given(r2StorageService.objectExists(anyString())).willReturn(true);
    }

    // ═════════════════════════════════════════════════════════════════════
    // アルバム作成(createAlbum)・更新(updateAlbum)・削除(deleteAlbum)
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("アルバム作成(createAlbum)")
    class CreateAlbum {

        @Test
        @DisplayName("非ADMINメンバーの作成は403（変更系はcheckAdminOrAbove）")
        void 非ADMINメンバーの作成は403() throws Exception {
            setAuthentication(memberAId);
            mockMvc.perform(post("/api/v1/gallery/albums")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(createAlbumBody(teamAId))))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }

        @Test
        @DisplayName("非メンバーの作成は403")
        void 非メンバーの作成は403() throws Exception {
            setAuthentication(outsiderId);
            mockMvc.perform(post("/api/v1/gallery/albums")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(createAlbumBody(teamAId))))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("正当ADMINの作成は201")
        void 正当ADMINの作成は201() throws Exception {
            setAuthentication(adminAId);
            mockMvc.perform(post("/api/v1/gallery/albums")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(createAlbumBody(teamAId))))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.data.id").exists());
        }
    }

    @Nested
    @DisplayName("アルバム更新(updateAlbum)・削除(deleteAlbum)")
    class UpdateAndDelete {

        @Test
        @DisplayName("非ADMINメンバーの更新は403")
        void 非ADMINメンバーの更新は403() throws Exception {
            Long albumId = createAlbumAsAdminA();

            setAuthentication(memberAId);
            mockMvc.perform(put("/api/v1/gallery/albums/{id}", albumId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(updateAlbumBody("改題"))))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }

        @Test
        @DisplayName("他チームADMINの更新は、アルバムが無いときと同じ404（GALLERY_001・CMP-261230-0622）")
        void 他チームADMINの更新は404() throws Exception {
            Long albumId = createAlbumAsAdminA();

            setAuthentication(adminBId);
            mockMvc.perform(put("/api/v1/gallery/albums/{id}", albumId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(updateAlbumBody("乗っ取り"))))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("GALLERY_001"));
        }

        @Test
        @DisplayName("正当ADMINの更新は200")
        void 正当ADMINの更新は200() throws Exception {
            Long albumId = createAlbumAsAdminA();

            setAuthentication(adminAId);
            mockMvc.perform(put("/api/v1/gallery/albums/{id}", albumId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(updateAlbumBody("改題済"))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.title").value("改題済"));
        }

        @Test
        @DisplayName("不在アルバムの更新は404（GALLERY_001）")
        void 不在アルバムの更新は404() throws Exception {
            setAuthentication(adminAId);
            mockMvc.perform(put("/api/v1/gallery/albums/{id}", 999_999_999L)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(updateAlbumBody("改題"))))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("GALLERY_001"));
        }

        @Test
        @DisplayName("非ADMINメンバーの削除は403")
        void 非ADMINメンバーの削除は403() throws Exception {
            Long albumId = createAlbumAsAdminA();

            setAuthentication(memberAId);
            mockMvc.perform(delete("/api/v1/gallery/albums/{id}", albumId))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }

        @Test
        @DisplayName("正当ADMINの削除は204")
        void 正当ADMINの削除は204() throws Exception {
            Long albumId = createAlbumAsAdminA();

            setAuthentication(adminAId);
            mockMvc.perform(delete("/api/v1/gallery/albums/{id}", albumId))
                    .andExpect(status().isNoContent());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 写真アップロード(uploadPhotos) — allowMemberUpload トグルの実効化
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("写真アップロード(uploadPhotos)")
    class UploadPhotos {

        @Test
        @DisplayName("非メンバーのアップロードは、アルバムが無いときと同じ404（GALLERY_001・CMP-261230-0622）")
        void 非メンバーのアップロードは404() throws Exception {
            Long albumId = createAlbumAsAdminA();

            setAuthentication(outsiderId);
            mockMvc.perform(post("/api/v1/gallery/albums/{id}/photos", albumId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(uploadPhotosBody())))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("GALLERY_001"));
        }

        @Test
        @DisplayName("一般メンバー(allowMemberUpload=false)のアップロードは403（GALLERY_007: 業務ルール拒否）")
        void 一般メンバーのアップロードはallowMemberUploadFalseで403() throws Exception {
            Long albumId = createAlbumAsAdminA(); // デフォルト allowMemberUpload=false

            setAuthentication(memberAId);
            mockMvc.perform(post("/api/v1/gallery/albums/{id}/photos", albumId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(uploadPhotosBody())))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("GALLERY_007"));
        }

        @Test
        @DisplayName("一般メンバー(allowMemberUpload=true)のアップロードは201")
        void 一般メンバーのアップロードはallowMemberUploadTrueで201() throws Exception {
            Long albumId = createAlbumAsAdminA(true);

            setAuthentication(memberAId);
            mockMvc.perform(post("/api/v1/gallery/albums/{id}/photos", albumId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(issuedPhotosBody(albumId))))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.data.uploadedCount").value(1));
        }

        @Test
        @DisplayName("ADMINは allowMemberUpload=false でもアップロード可（201）")
        void ADMINはallowMemberUploadFalseでもアップロード可() throws Exception {
            Long albumId = createAlbumAsAdminA();

            setAuthentication(adminAId);
            mockMvc.perform(post("/api/v1/gallery/albums/{id}/photos", albumId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(issuedPhotosBody(albumId))))
                    .andExpect(status().isCreated());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // アルバム一括DL(downloadAlbum)・写真個別DL(downloadPhoto)
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("アルバム一括DL(downloadAlbum)・写真個別DL(downloadPhoto)")
    class Downloads {

        @Test
        @DisplayName("非メンバーのアルバム一括DLは、アルバムが無いときと同じ404（GALLERY_001・CMP-261230-0622）")
        void 非メンバーのアルバム一括DLは404() throws Exception {
            Long albumId = createAlbumAsAdminA();

            setAuthentication(outsiderId);
            mockMvc.perform(get("/api/v1/gallery/albums/{id}/download", albumId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("GALLERY_001"));
        }

        @Test
        @DisplayName("正当メンバー(非ADMIN)のアルバム一括DLは200（DLはADMIN限定ではない）")
        void 正当メンバーのアルバム一括DLは200() throws Exception {
            Long albumId = createAlbumAsAdminA();

            setAuthentication(memberAId);
            mockMvc.perform(get("/api/v1/gallery/albums/{id}/download", albumId))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("非メンバーの写真個別DLは、写真が無いときと同じ404（GALLERY_002・CMP-261230-0622）")
        void 非メンバーの写真個別DLは404() throws Exception {
            Long albumId = createAlbumAsAdminA(true);
            Long photoId = uploadPhotoAsAdminA(albumId);

            setAuthentication(outsiderId);
            mockMvc.perform(get("/api/v1/gallery/photos/{id}/download", photoId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("GALLERY_002"));
        }

        @Test
        @DisplayName("正当メンバー(非ADMIN)の写真個別DLは200")
        void 正当メンバーの写真個別DLは200() throws Exception {
            Long albumId = createAlbumAsAdminA(true);
            Long photoId = uploadPhotoAsAdminA(albumId);

            setAuthentication(memberAId);
            mockMvc.perform(get("/api/v1/gallery/photos/{id}/download", photoId))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 写真更新(updatePhoto)・削除(deletePhoto)
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("写真更新(updatePhoto)・削除(deletePhoto)")
    class PhotoMutations {

        @Test
        @DisplayName("非ADMINメンバーの写真更新は403")
        void 非ADMINメンバーの写真更新は403() throws Exception {
            Long albumId = createAlbumAsAdminA(true);
            Long photoId = uploadPhotoAsAdminA(albumId);

            setAuthentication(memberAId);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("caption", "乗っ取りキャプション");
            mockMvc.perform(put("/api/v1/gallery/photos/{id}", photoId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(body)))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }

        @Test
        @DisplayName("正当ADMINの写真更新は200")
        void 正当ADMINの写真更新は200() throws Exception {
            Long albumId = createAlbumAsAdminA();
            Long photoId = uploadPhotoAsAdminA(albumId);

            setAuthentication(adminAId);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("caption", "更新後キャプション");
            mockMvc.perform(put("/api/v1/gallery/photos/{id}", photoId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(body)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.caption").value("更新後キャプション"));
        }

        @Test
        @DisplayName("非ADMINメンバーの写真削除は403")
        void 非ADMINメンバーの写真削除は403() throws Exception {
            Long albumId = createAlbumAsAdminA(true);
            Long photoId = uploadPhotoAsAdminA(albumId);

            setAuthentication(memberAId);
            mockMvc.perform(delete("/api/v1/gallery/photos/{id}", photoId))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }

        @Test
        @DisplayName("正当ADMINの写真削除は204")
        void 正当ADMINの写真削除は204() throws Exception {
            Long albumId = createAlbumAsAdminA();
            Long photoId = uploadPhotoAsAdminA(albumId);

            setAuthentication(adminAId);
            mockMvc.perform(delete("/api/v1/gallery/photos/{id}", photoId))
                    .andExpect(status().isNoContent());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private void setAuthentication(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private Long createAlbumAsAdminA() throws Exception {
        return createAlbumAsAdminA(false);
    }

    /** ADMIN-A の認証コンテキストで正規のアルバムを 1 件作成し、その ID を返す。 */
    private Long createAlbumAsAdminA(boolean allowMemberUpload) throws Exception {
        setAuthentication(adminAId);
        Map<String, Object> body = createAlbumBody(teamAId);
        body.put("allowMemberUpload", allowMemberUpload);
        String resp = mockMvc.perform(post("/api/v1/gallery/albums")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(resp).path("data").path("id").asLong();
    }

    /** ADMIN-A の認証コンテキストで指定アルバムへ写真を 1 枚アップロードし、その photoId を返す。 */
    private Long uploadPhotoAsAdminA(Long albumId) throws Exception {
        setAuthentication(adminAId);
        String resp = mockMvc.perform(post("/api/v1/gallery/albums/{id}/photos", albumId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(issuedPhotosBody(albumId))))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        // 本 IT は1つのテストTXを複数の要求で共有する。台帳の束縛はネイティブ更新なので、
        // 実運用の「次の要求は DB の値を読む」状態にするため永続化コンテキストを空にする。
        em.flush();
        em.clear();
        return objectMapper.readTree(resp).path("data").path("photos").get(0).path("id").asLong();
    }

    private Map<String, Object> createAlbumBody(Long teamId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("teamId", teamId);
        body.put("title", "認可契約テストアルバム " + System.nanoTime());
        return body;
    }

    private Map<String, Object> updateAlbumBody(String title) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("title", title);
        return body;
    }

    /** 認可で断る経路用の本文（キーは未発行。認可はキーの照合より前に判定される）。 */
    private Map<String, Object> uploadPhotosBody() {
        return photosBody("gallery/TEAM/authz/photo-" + System.nanoTime() + ".jpg");
    }

    /** 認証中の利用者がアップロード URL の発行口で受け取ったキーを登録する本文。 */
    private Map<String, Object> issuedPhotosBody(Long albumId) throws Exception {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("mediaType", "PHOTO");
        request.put("contentType", "image/jpeg");
        request.put("fileSize", 1024);
        String resp = mockMvc.perform(post("/api/v1/gallery/albums/{id}/media/upload-url", albumId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return photosBody(objectMapper.readTree(resp).path("data").path("fileKey").asText());
    }

    private Map<String, Object> photosBody(String r2Key) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("r2Key", r2Key);
        item.put("originalFilename", "test.jpg");
        item.put("fileSize", 1024);
        item.put("contentType", "image/jpeg");

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("photos", List.of(item));
        return body;
    }

    /** roles を name で引く idempotent seed（グローバル参照テーブルのため deleteAll しない）。 */
    private void insertRoleIfAbsent(String name, String displayName, int priority) {
        Number count = (Number) em.createNativeQuery("SELECT COUNT(*) FROM roles WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult();
        if (count.longValue() > 0) {
            return;
        }
        em.createNativeQuery(
                        "INSERT INTO roles (name, display_name, priority, is_system, created_at, updated_at) "
                                + "VALUES (:name, :dn, :priority, 0, NOW(), NOW())")
                .setParameter("name", name)
                .setParameter("dn", displayName)
                .setParameter("priority", priority)
                .executeUpdate();
    }

    /**
     * storage_plans を scope_level で引く idempotent seed（グローバル参照テーブルのため deleteAll しない）。
     * 既存または新規作成したプランの id を返す（{@link #insertStorageSubscriptionIfAbsent} が
     * FK {@code storage_subscriptions.plan_id} として直接参照するために必要）。
     *
     * <p>test profile（{@code spring.flyway.enabled=false} + {@code ddl-auto=create}）では
     * V9.069 の初期シード INSERT が実行されないため、{@code insertRoleIfAbsent} と同様に
     * 本テストで既定プランを自前補完する。ただし本メソッド単体のシードだけでは
     * {@code getOrCreateDefault}（REQUIRES_NEW・別コネクション）から不可視のため 500 は消えない
     * （詳細は {@link #setUp()} のコメント）。本メソッドは {@link #insertStorageSubscriptionIfAbsent}
     * と組み合わせて、REQUIRES_NEW 経路そのものを回避するために使う。</p>
     */
    private Long insertDefaultStoragePlanIfAbsent(String scopeLevel, String name, long includedBytes, long maxBytes) {
        Number count = (Number) em.createNativeQuery(
                        "SELECT COUNT(*) FROM storage_plans "
                                + "WHERE scope_level = :scopeLevel AND is_default = TRUE AND deleted_at IS NULL")
                .setParameter("scopeLevel", scopeLevel)
                .getSingleResult();
        if (count.longValue() == 0) {
            em.createNativeQuery(
                            "INSERT INTO storage_plans ("
                                    + "name, scope_level, included_bytes, max_bytes, price_monthly, "
                                    + "is_default, sort_order, created_at, updated_at) "
                                    + "VALUES (:name, :scopeLevel, :includedBytes, :maxBytes, 0.00, "
                                    + "TRUE, 1, NOW(), NOW())")
                    .setParameter("name", name)
                    .setParameter("scopeLevel", scopeLevel)
                    .setParameter("includedBytes", includedBytes)
                    .setParameter("maxBytes", maxBytes)
                    .executeUpdate();
        }
        return ((Number) em.createNativeQuery(
                        "SELECT id FROM storage_plans WHERE scope_level = :scopeLevel "
                                + "AND is_default = TRUE AND deleted_at IS NULL ORDER BY id LIMIT 1")
                .setParameter("scopeLevel", scopeLevel)
                .getSingleResult()).longValue();
    }

    /**
     * storage_subscriptions を scope_type + scope_id で直接補完する（根治の核心）。
     *
     * <p>{@link com.mannschaft.app.common.storage.quota.StorageQuotaService#recordUpload}
     * 内部の {@code ensureSubscription} は {@code subscriptionRepository.findByScopeTypeAndScopeId}
     * を<b>テストTXと同一コネクション</b>で実行する（{@code recordUpload} 自体は既定の
     * {@code REQUIRED} 伝播のため、外側のテストTXにそのまま参加する）。
     * そのため、ここで直接 INSERT した行は setUp() と同一トランザクション内にあり確実に見える
     * （REQUIRES_NEW を経由する {@code getOrCreateDefault} には到達しなくなる）。</p>
     *
     * <p>scope_id は本 IT が毎回新規作成するチーム ID のため、他テストの既存データと
     * 衝突する余地がない（{@code UNIQUE KEY uq_ss_scope(scope_type, scope_id)}）。</p>
     */
    private void insertStorageSubscriptionIfAbsent(String scopeType, Long scopeId, Long planId) {
        Number count = (Number) em.createNativeQuery(
                        "SELECT COUNT(*) FROM storage_subscriptions "
                                + "WHERE scope_type = :scopeType AND scope_id = :scopeId")
                .setParameter("scopeType", scopeType)
                .setParameter("scopeId", scopeId)
                .getSingleResult();
        if (count.longValue() > 0) {
            return;
        }
        em.createNativeQuery(
                        "INSERT INTO storage_subscriptions ("
                                + "scope_type, scope_id, plan_id, used_bytes, file_count, created_at, updated_at) "
                                + "VALUES (:scopeType, :scopeId, :planId, 0, 0, NOW(), NOW())")
                .setParameter("scopeType", scopeType)
                .setParameter("scopeId", scopeId)
                .setParameter("planId", planId)
                .executeUpdate();
    }

    private Long insertUser(String email) {
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, 'GL契約', 'テスト', 'GL契約テスト', 'ACTIVE', "
                                + "1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, "
                                + "NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

    private Long insertTeam(String name) {
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) "
                                + "VALUES (:name, 'PUBLIC', 1, 0, 0, "
                                + "CONCAT('gl-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }
}
