package com.mannschaft.app.gallery;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.storage.PresignedUploadResult;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.common.storage.acl.StorageAclEntity;
import com.mannschaft.app.common.storage.acl.StorageAclMode;
import com.mannschaft.app.common.storage.acl.StorageAclRepository;
import com.mannschaft.app.common.storage.acl.StorageAclScopeType;
import com.mannschaft.app.common.storage.acl.StorageAclStatus;
import com.mannschaft.app.gallery.entity.PhotoAlbumEntity;
import com.mannschaft.app.gallery.entity.PhotoEntity;
import com.mannschaft.app.gallery.repository.PhotoAlbumRepository;
import com.mannschaft.app.gallery.repository.PhotoRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.BoundSqlCapture;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261230-0622 試練: アルバムの公開範囲を、ID を直接受ける10入口すべてに効かせる契約（AC-1〜AC-11）。
 *
 * <p>判定の順は、公開範囲（見られなければ、無いときと同じ 404）→ 在籍・権限（403）→ DL可否・投稿可否（403）→ 入力の検証。
 * 見られないアルバムは、アルバム ID の入口で GALLERY_001、写真 ID の入口で GALLERY_002 とする。</p>
 *
 * <p>実 Security フィルタ・実認可・実 MySQL・実コミットで観測し、差し替えるのは外部のオブジェクトストレージだけ。
 * 競合の試験があるので、クラスに {@code @Transactional} を付けず、作った行を後始末で消す。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261230-0622 アルバムの公開範囲（AC-1〜11）")
class GalleryAlbumVisibilityContractIT extends AbstractMySqlIntegrationTest {

    /** 閲覧者。チーム（公開・非公開）と組織のそれぞれで同じ立場を持つ。 */
    private enum Viewer {
        ADMIN, DEPUTY_ADMIN, MEMBER, SUPPORTER, GUEST,
        /** 在籍を失い、管理者のロールだけが残った人。 */
        ROLE_ONLY_ADMIN,
        OUTSIDER,
        /** 別のチーム・別の組織だけの管理者。 */
        OTHER_TENANT_ADMIN,
        SYSTEM_ADMIN,
        /** サポーターとして在籍する SYSTEM_ADMIN。 */
        SUPPORTER_SYSTEM_ADMIN
    }

    /** 置き場所。{@code CLOSED_TEAM} は公開範囲がメンバー以上のチーム（親チーム上限が効く）。 */
    private enum Scope { TEAM, ORGANIZATION, CLOSED_TEAM }

    private static final long ABSENT_ID = 999_999_999L;
    private static final long SIZE = 1000L;
    private static final String ALBUM_NOT_FOUND = "GALLERY_001";
    private static final String PHOTO_NOT_FOUND = "GALLERY_002";
    private static final String DOWNLOAD_NOT_ALLOWED = "GALLERY_004";
    private static final String UPLOAD_NOT_ALLOWED = "GALLERY_007";
    private static final String FORBIDDEN = "COMMON_002";
    private static final String TITLE = "公開範囲の検体";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PhotoAlbumRepository albums;
    @Autowired private PhotoRepository photos;
    @Autowired private StorageAclRepository acls;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private Map<String, ThreadPoolTaskExecutor> asyncPools;
    @PersistenceContext private EntityManager em;

    /** 外部ストレージ（R2）だけを差し替える。 */
    @MockitoBean private R2StorageService r2StorageService;

    /** ストレージに起きたこと（署名・存在確認・取得・書き込み・削除）。 */
    private final List<String> storageCalls = new CopyOnWriteArrayList<>();
    private final Map<Viewer, Long> users = new EnumMap<>(Viewer.class);
    private final Map<Scope, Long> scopes = new EnumMap<>(Scope.class);

    private TransactionTemplate tx;
    private String suffix;
    private Long planId;
    private Long otherTeam;
    private Long otherOrg;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        connectStorage();
        tx.executeWithoutResult(status -> {
            scopes.put(Scope.TEAM, TeamOrgFixtureHelper.insertTeam(em, "公開範囲-" + suffix, "gav-t-" + suffix));
            scopes.put(Scope.CLOSED_TEAM, TeamOrgFixtureHelper.insertTeam(em, "公開範囲非公開-" + suffix, "gav-c-" + suffix));
            scopes.put(Scope.ORGANIZATION,
                    TeamOrgFixtureHelper.insertOrganization(em, "公開範囲組織-" + suffix, "gav-o-" + suffix));
            otherTeam = TeamOrgFixtureHelper.insertTeam(em, "公開範囲他-" + suffix, "gav-x-" + suffix);
            otherOrg = TeamOrgFixtureHelper.insertOrganization(em, "公開範囲他組織-" + suffix, "gav-p-" + suffix);
            em.createNativeQuery("UPDATE teams SET visibility = 'MEMBERS_AND_ABOVE' WHERE id = :id")
                    .setParameter("id", scopes.get(Scope.CLOSED_TEAM)).executeUpdate();
            long base = 9_750_000_000L + ThreadLocalRandom.current().nextLong(0, 9_000_000L) * 20;
            for (Viewer viewer : Viewer.values()) {
                users.put(viewer, base + viewer.ordinal());
                MembershipTestHelper.insertActiveUser(em, base + viewer.ordinal());
            }
            for (Scope scope : Scope.values()) {
                join(Viewer.ADMIN, scope, RoleKind.MEMBER);
                grant(Viewer.ADMIN, scope, "ADMIN");
                join(Viewer.DEPUTY_ADMIN, scope, RoleKind.MEMBER);
                grant(Viewer.DEPUTY_ADMIN, scope, "DEPUTY_ADMIN");
                join(Viewer.MEMBER, scope, RoleKind.MEMBER);
                join(Viewer.SUPPORTER, scope, RoleKind.SUPPORTER);
                grant(Viewer.GUEST, scope, "GUEST");
                grant(Viewer.ROLE_ONLY_ADMIN, scope, "ADMIN");
                join(Viewer.SUPPORTER_SYSTEM_ADMIN, scope, RoleKind.SUPPORTER);
            }
            Long tenantAdmin = users.get(Viewer.OTHER_TENANT_ADMIN);
            MembershipTestHelper.insertMembership(em, tenantAdmin, ScopeType.TEAM, otherTeam, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, tenantAdmin, "ADMIN", otherTeam, null);
            MembershipTestHelper.insertMembership(em, tenantAdmin, ScopeType.ORGANIZATION, otherOrg, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, tenantAdmin, "ADMIN", null, otherOrg);
            MembershipTestHelper.insertUserRole(em, users.get(Viewer.SYSTEM_ADMIN), "SYSTEM_ADMIN", null, null);
            MembershipTestHelper.insertUserRole(em, users.get(Viewer.SUPPORTER_SYSTEM_ADMIN), "SYSTEM_ADMIN", null, null);
        });
        // 既定プランの有無に左右されないよう、このテスト専用のプラン（既定ではない）と契約行を置く。
        jdbc.update("INSERT INTO storage_plans (name, scope_level, included_bytes, max_bytes, price_monthly, is_default, "
                + "sort_order, created_at, updated_at) VALUES (?, 'TEAM', 5368709120, 5368709120, 0, FALSE, 99, NOW(), NOW())",
                "公開範囲-" + suffix);
        planId = jdbc.queryForObject("SELECT id FROM storage_plans WHERE name = ?", Long.class, "公開範囲-" + suffix);
        for (Scope scope : Scope.values()) {
            jdbc.update("INSERT INTO storage_subscriptions (scope_type, scope_id, plan_id, used_bytes, file_count, created_at, "
                    + "updated_at) VALUES (?, ?, ?, 0, 0, NOW(), NOW())", scopeType(scope), scopes.get(scope), planId);
        }
    }

    @AfterEach
    void cleanUp() {
        awaitAsyncIdle();
        List<Long> albumIds = jdbc.queryForList(
                "SELECT id FROM photo_albums WHERE team_id IN (?, ?, ?) OR organization_id IN (?, ?)", Long.class,
                scopes.get(Scope.TEAM), scopes.get(Scope.CLOSED_TEAM), otherTeam, scopes.get(Scope.ORGANIZATION), otherOrg);
        for (Long id : albumIds) {
            jdbc.update("DELETE FROM photos WHERE album_id = ?", id);
            jdbc.update("DELETE FROM photo_albums WHERE id = ?", id);
        }
        jdbc.update("DELETE l FROM storage_usage_logs l JOIN storage_subscriptions s ON s.id = l.subscription_id "
                + "WHERE s.plan_id = ?", planId);
        jdbc.update("DELETE FROM storage_subscriptions WHERE plan_id = ?", planId);
        jdbc.update("DELETE FROM storage_plans WHERE id = ?", planId);
        for (Long id : users.values()) {
            jdbc.update("DELETE FROM storage_acls WHERE owner_id = ?", id);
            jdbc.update("DELETE FROM audit_logs WHERE user_id = ?", id);
            jdbc.update("DELETE FROM user_roles WHERE user_id = ?", id);
            jdbc.update("DELETE FROM memberships WHERE user_id = ?", id);
            jdbc.update("DELETE FROM users WHERE id = ?", id);
        }
        jdbc.update("DELETE FROM teams WHERE id IN (?, ?, ?)", scopes.get(Scope.TEAM), scopes.get(Scope.CLOSED_TEAM), otherTeam);
        jdbc.update("DELETE FROM organizations WHERE id IN (?, ?)", scopes.get(Scope.ORGANIZATION), otherOrg);
    }

    // ═══════════════════════════ 入口 ═══════════════════════════

    /**
     * ID を直接受ける10入口と、その入口で応答が分かれ得る入力の変種。
     * 変種は、公開範囲の判定より先に入力や参照先を調べると、アルバムの有無が応答に出る。
     */
    private enum Entry {
        DETAIL, UPDATE, DELETE, PHOTO_LIST, ALBUM_DOWNLOAD, ISSUE, REGISTER, PHOTO_DOWNLOAD, PHOTO_UPDATE, PHOTO_DELETE,
        ALBUM_DOWNLOAD_SELECTED, UPDATE_BAD_VISIBILITY, UPDATE_ABSENT_COVER, ISSUE_BAD_TYPE, REGISTER_OVERSIZE,
        REGISTER_BAD_KIND, REGISTER_PHOTO_WITH_THUMBNAIL;

        boolean byPhotoId() {
            return this == PHOTO_DOWNLOAD || this == PHOTO_UPDATE || this == PHOTO_DELETE;
        }
    }

    private static final List<Entry> READS = List.of(Entry.DETAIL, Entry.PHOTO_LIST, Entry.PHOTO_DOWNLOAD, Entry.ALBUM_DOWNLOAD);

    private MvcResult call(Entry entry, Specimen target, Viewer viewer) throws Exception {
        return perform(request(entry, target.albumId(), target.photoId()), viewer);
    }

    private MockHttpServletRequestBuilder request(Entry entry, Long albumId, Long photoId) throws Exception {
        String key = "gallery/unissued/photo-" + suffix + ".jpg";
        return switch (entry) {
            case DETAIL -> get("/api/v1/gallery/albums/{id}", albumId);
            case UPDATE -> updateAlbum(albumId, Map.of("title", "書き換え"));
            case UPDATE_BAD_VISIBILITY -> updateAlbum(albumId, Map.of("title", "書き換え", "visibility", "NO_SUCH_LEVEL"));
            case UPDATE_ABSENT_COVER -> updateAlbum(albumId, Map.of("title", "書き換え", "coverPhotoId", ABSENT_ID));
            case DELETE -> delete("/api/v1/gallery/albums/{id}", albumId);
            case PHOTO_LIST -> get("/api/v1/gallery/albums/{id}/photos", albumId);
            case ALBUM_DOWNLOAD -> get("/api/v1/gallery/albums/{id}/download", albumId);
            case ALBUM_DOWNLOAD_SELECTED -> get("/api/v1/gallery/albums/{id}/download", albumId)
                    .param("photoIds", String.valueOf(photoId));
            case ISSUE -> issue(albumId, "image/jpeg");
            case ISSUE_BAD_TYPE -> issue(albumId, "application/x-msdownload");
            case REGISTER -> register(albumId, item(key, SIZE, "PHOTO", null));
            case REGISTER_OVERSIZE -> register(albumId, item(key, 200L * 1024 * 1024, "PHOTO", null));
            case REGISTER_BAD_KIND -> register(albumId, item(key, SIZE, "NO_SUCH_KIND", null));
            case REGISTER_PHOTO_WITH_THUMBNAIL -> register(albumId, item(key, SIZE, "PHOTO", key));
            case PHOTO_DOWNLOAD -> get("/api/v1/gallery/photos/{id}/download", photoId);
            case PHOTO_UPDATE -> body(put("/api/v1/gallery/photos/{id}", photoId), Map.of("caption", "書き換え"));
            case PHOTO_DELETE -> delete("/api/v1/gallery/photos/{id}", photoId);
        };
    }

    // ═══════════════════════════ AC-1 管理者のみの写真 ═══════════════════════════

    @ParameterizedTest(name = "AC-1 {0}")
    @EnumSource(value = Viewer.class, names = {"MEMBER", "SUPPORTER", "GUEST"})
    @DisplayName("AC-1: 管理者のみのアルバムは、メンバー・サポーター・ゲストに詳細・写真一覧・個別DL・一括DLを返さず 404。署名も ZIP の作成もしない")
    void AC01_管理者のみの写真は一般の閲覧者に404(Viewer viewer) throws Exception {
        SoftAssertions softly = new SoftAssertions();
        for (Scope scope : List.of(Scope.TEAM, Scope.ORGANIZATION)) {
            Specimen target = specimen(scope, AlbumVisibility.ADMIN_ONLY);
            for (Entry entry : List.of(Entry.DETAIL, Entry.PHOTO_LIST, Entry.PHOTO_DOWNLOAD, Entry.ALBUM_DOWNLOAD,
                    Entry.ALBUM_DOWNLOAD_SELECTED)) {
                softlyNotFound(softly, scope + " " + entry, entry, call(entry, target, viewer));
            }
        }
        softly.assertThat(storageCalls).as("署名・原本の取得・ZIP の書き込み").isEmpty();
        softly.assertAll();
    }

    // ═══════════════════════════ AC-2 公開範囲 × 閲覧者 ═══════════════════════════

    /**
     * 期待する可否（手で固定した表。一覧 API から計算しない）。左から 全メンバー / サポーター以上 / 管理者のみ。
     * 「可」= 詳細・写真一覧・個別DL・一括DL とも 200。「詳細だけ」= 詳細は 200、写真の3入口は在籍が無いので 403。「不可」= すべて 404。
     */
    @ParameterizedTest(name = "AC-2 {0}: {1} / {2} / {3}")
    @CsvSource({
            "ADMIN,                  可,       可,       可",
            "DEPUTY_ADMIN,           可,       可,       可",
            "MEMBER,                 可,       可,       不可",
            "SUPPORTER,              可,       可,       不可",
            "GUEST,                  詳細だけ, 不可,     不可",
            "ROLE_ONLY_ADMIN,        詳細だけ, 詳細だけ, 詳細だけ",
            "OUTSIDER,               不可,     不可,     不可",
            "OTHER_TENANT_ADMIN,     不可,     不可,     不可",
            "SYSTEM_ADMIN,           不可,     不可,     不可",
            "SUPPORTER_SYSTEM_ADMIN, 可,       可,       不可"})
    @DisplayName("AC-2: 公開範囲×閲覧者の表どおりに、チームでも組織でも4つの読み取りの可否が決まり、一覧に出るかどうかとも一致する")
    void AC02_読み取りの可否は表どおり(Viewer viewer, String all, String supporters, String admins) throws Exception {
        Map<AlbumVisibility, String> table = new EnumMap<>(Map.of(AlbumVisibility.ALL_MEMBERS, all,
                AlbumVisibility.SUPPORTERS_AND_ABOVE, supporters, AlbumVisibility.ADMIN_ONLY, admins));
        SoftAssertions softly = new SoftAssertions();
        for (Scope scope : List.of(Scope.TEAM, Scope.ORGANIZATION)) {
            Map<AlbumVisibility, Specimen> targets = new EnumMap<>(AlbumVisibility.class);
            for (AlbumVisibility visibility : table.keySet()) {
                targets.put(visibility, specimen(scope, visibility));
            }
            List<Long> listed = ids(data(list(scope, viewer), 200));
            for (AlbumVisibility visibility : table.keySet()) {
                String expected = table.get(visibility);
                for (Entry entry : READS) {
                    String label = scope + " " + visibility + " " + entry;
                    MvcResult result = call(entry, targets.get(visibility), viewer);
                    switch (expected) {
                        case "可" -> softly.assertThat(result.getResponse().getStatus()).as(label).isEqualTo(200);
                        case "詳細だけ" -> {
                            if (entry == Entry.DETAIL) {
                                softly.assertThat(result.getResponse().getStatus()).as(label).isEqualTo(200);
                            } else {
                                softlyError(softly, label, result, 403, FORBIDDEN);
                            }
                        }
                        case "不可" -> softlyNotFound(softly, label, entry, result);
                        default -> throw new IllegalArgumentException(expected);
                    }
                }
                softly.assertThat(listed.contains(targets.get(visibility).albumId()))
                        .as("%s %s 一覧に出るか", scope, visibility).isEqualTo(!"不可".equals(expected));
            }
        }
        softly.assertAll();
    }

    // ═══════════════════════════ AC-3 副管理者 ═══════════════════════════

    @ParameterizedTest(name = "AC-3 {0}")
    @EnumSource(value = Scope.class)
    @DisplayName("AC-3: 副管理者は管理者のみのアルバムを一覧・詳細・写真一覧・DL で見られ、検索・ページングの総件数にも入る")
    void AC03_副管理者は管理者のみのアルバムを見られる(Scope scope) throws Exception {
        Specimen target = specimen(scope, AlbumVisibility.ADMIN_ONLY);
        Long second = specimen(scope, AlbumVisibility.ADMIN_ONLY).albumId();
        Long open = specimen(scope, AlbumVisibility.ALL_MEMBERS).albumId();
        String word = "検索" + suffix;
        jdbc.update("UPDATE photo_albums SET title = ? WHERE id IN (?, ?, ?)", word, target.albumId(), second, open);
        specimen(scope, AlbumVisibility.ADMIN_ONLY); // 検索語に当たらないアルバム

        for (Entry entry : READS) {
            data(call(entry, target, Viewer.DEPUTY_ADMIN), 200);
        }
        JsonNode photoList = data(call(Entry.PHOTO_LIST, target, Viewer.DEPUTY_ADMIN), 200);
        assertThat(ids(photoList)).containsExactly(target.photoId());

        List<Long> collected = new ArrayList<>();
        for (int page = 0; page < 2; page++) {
            MvcResult result = list(scope, Viewer.DEPUTY_ADMIN, "q", word, "size", "2", "page", String.valueOf(page));
            collected.addAll(ids(data(result, 200)));
            assertThat(tree(result).path("meta").path("total").asInt()).as("総件数（%d ページ目）", page).isEqualTo(3);
        }
        assertThat(collected).as("検索・ページングで重複も欠けも無い").containsExactlyInAnyOrder(target.albumId(), second, open);
    }

    // ═══════════════════════════ AC-4 有無を区別させない ═══════════════════════════

    /** 見られないアルバムと、その閲覧者。 */
    private enum Hidden {
        ADMIN_ONLY_TO_MEMBER(Viewer.MEMBER, Scope.TEAM, AlbumVisibility.ADMIN_ONLY),
        ADMIN_ONLY_TO_ORGANIZATION_MEMBER(Viewer.MEMBER, Scope.ORGANIZATION, AlbumVisibility.ADMIN_ONLY),
        ADMIN_ONLY_TO_SUPPORTER(Viewer.SUPPORTER, Scope.TEAM, AlbumVisibility.ADMIN_ONLY),
        SUPPORTERS_TO_GUEST(Viewer.GUEST, Scope.TEAM, AlbumVisibility.SUPPORTERS_AND_ABOVE),
        ALL_MEMBERS_TO_OUTSIDER(Viewer.OUTSIDER, Scope.TEAM, AlbumVisibility.ALL_MEMBERS),
        ALL_MEMBERS_TO_OTHER_TENANT(Viewer.OTHER_TENANT_ADMIN, Scope.ORGANIZATION, AlbumVisibility.ALL_MEMBERS),
        ALL_MEMBERS_TO_SYSTEM_ADMIN(Viewer.SYSTEM_ADMIN, Scope.TEAM, AlbumVisibility.ALL_MEMBERS),
        CLOSED_TEAM_TO_SUPPORTER(Viewer.SUPPORTER, Scope.CLOSED_TEAM, AlbumVisibility.ALL_MEMBERS),
        CLOSED_TEAM_TO_ROLE_ONLY_ADMIN(Viewer.ROLE_ONLY_ADMIN, Scope.CLOSED_TEAM, AlbumVisibility.ALL_MEMBERS),
        /** アルバムだけが論理削除済みで、写真の行は残っている。 */
        DELETED_TO_ADMIN(Viewer.ADMIN, Scope.TEAM, AlbumVisibility.ALL_MEMBERS),
        DELETED_TO_MEMBER(Viewer.MEMBER, Scope.TEAM, AlbumVisibility.ALL_MEMBERS);

        final Viewer viewer;
        final Scope scope;
        final AlbumVisibility visibility;

        Hidden(Viewer viewer, Scope scope, AlbumVisibility visibility) {
            this.viewer = viewer;
            this.scope = scope;
            this.visibility = visibility;
        }
    }

    @ParameterizedTest(name = "AC-4 {0}")
    @EnumSource(Hidden.class)
    @DisplayName("AC-4: 見られない・論理削除済みのアルバムと写真への10入口の応答（状態・コード・文面）は、存在しない ID と同じで、何も変えない")
    void AC04_見られないアルバムは存在しないIDと区別できない(Hidden hidden) throws Exception {
        SoftAssertions softly = new SoftAssertions();
        for (Entry entry : Entry.values()) {
            // 先の入口が通ってしまっても次の入口の観測に響かないよう、入口ごとに新しい検体を置く
            Specimen target = specimen(hidden.scope, hidden.visibility);
            if (hidden.name().startsWith("DELETED_")) {
                jdbc.update("UPDATE photo_albums SET deleted_at = NOW() WHERE id = ?", target.albumId());
            }
            Map<String, Object> albumBefore = albumRow(target.albumId());
            Map<String, Object> photoBefore = photoRow(target.photoId());

            MvcResult absent = perform(request(entry, ABSENT_ID, ABSENT_ID), hidden.viewer);
            MvcResult actual = call(entry, target, hidden.viewer);

            softlyNotFound(softly, entry + " 存在しない ID", entry, absent);
            softly.assertThat(summary(actual)).as("%s 存在しない ID との一致", entry).isEqualTo(summary(absent));
            softly.assertThat(albumRow(target.albumId())).as("%s アルバムの行", entry).isEqualTo(albumBefore);
            softly.assertThat(photoRow(target.photoId())).as("%s 写真の行", entry).isEqualTo(photoBefore);
        }
        softly.assertThat(aclRowsOwnedBy(hidden.viewer)).as("発行の台帳").isEqualTo(
                hidden.viewer == Viewer.ADMIN ? Entry.values().length : 0);
        softly.assertThat(storageCalls).as("ストレージへの操作").isEmpty();
        softly.assertAll();
    }

    // ═══════════════════════════ AC-5 見られる人の 403 と正規の操作 ═══════════════════════════

    @ParameterizedTest(name = "AC-5 {0}")
    @EnumSource(value = Scope.class)
    @DisplayName("AC-5（回帰の守り）: 見られるが権限の無いメンバーの更新・削除は、投稿者本人でも 403（COMMON_002）のまま")
    void AC05_見られる人の権限不足は403のまま(Scope scope) throws Exception {
        Specimen target = specimen(scope, AlbumVisibility.ALL_MEMBERS, Viewer.MEMBER);
        for (Entry entry : List.of(Entry.UPDATE, Entry.DELETE, Entry.PHOTO_UPDATE, Entry.PHOTO_DELETE)) {
            assertError(entry.name(), call(entry, target, Viewer.MEMBER), 403, FORBIDDEN);
        }
        assertThat(photos.existsById(target.photoId())).isTrue();
        assertThat(albumRow(target.albumId())).containsEntry("title", TITLE).containsEntry("deleted_at", null);
    }

    @Test
    @DisplayName("AC-5: 投稿できないアルバムは、見られる人には 403（GALLERY_007）、見られない人には 404")
    void AC05_投稿不可は見られる人にだけ403() throws Exception {
        Specimen visible = specimen(Scope.TEAM, AlbumVisibility.ALL_MEMBERS);
        Specimen hidden = specimen(Scope.TEAM, AlbumVisibility.ADMIN_ONLY);
        jdbc.update("UPDATE photo_albums SET allow_member_upload = FALSE WHERE id IN (?, ?)", visible.albumId(), hidden.albumId());

        assertError("発行", call(Entry.ISSUE, visible, Viewer.MEMBER), 403, UPLOAD_NOT_ALLOWED);
        assertError("登録", call(Entry.REGISTER, visible, Viewer.MEMBER), 403, UPLOAD_NOT_ALLOWED);
        assertError("発行", call(Entry.ISSUE, hidden, Viewer.MEMBER), 404, ALBUM_NOT_FOUND);
        assertError("登録", call(Entry.REGISTER, hidden, Viewer.MEMBER), 404, ALBUM_NOT_FOUND);
    }

    @Test
    @DisplayName("AC-5: ダウンロードできないアルバムは、見られる人には 403（GALLERY_004）、見られない人には 404")
    void AC05_ダウンロード不可は見られる人にだけ403() throws Exception {
        Specimen visible = specimen(Scope.TEAM, AlbumVisibility.ALL_MEMBERS);
        Specimen hidden = specimen(Scope.TEAM, AlbumVisibility.ADMIN_ONLY);
        jdbc.update("UPDATE photo_albums SET allow_download = FALSE WHERE id IN (?, ?)", visible.albumId(), hidden.albumId());

        assertError("個別DL", call(Entry.PHOTO_DOWNLOAD, visible, Viewer.MEMBER), 403, DOWNLOAD_NOT_ALLOWED);
        assertError("一括DL", call(Entry.ALBUM_DOWNLOAD, visible, Viewer.MEMBER), 403, DOWNLOAD_NOT_ALLOWED);
        assertError("管理者", call(Entry.PHOTO_DOWNLOAD, hidden, Viewer.ADMIN), 403, DOWNLOAD_NOT_ALLOWED);
        assertError("副管理者", call(Entry.ALBUM_DOWNLOAD, hidden, Viewer.DEPUTY_ADMIN), 403, DOWNLOAD_NOT_ALLOWED);
        assertError("個別DL", call(Entry.PHOTO_DOWNLOAD, hidden, Viewer.MEMBER), 404, PHOTO_NOT_FOUND);
        assertError("一括DL", call(Entry.ALBUM_DOWNLOAD, hidden, Viewer.MEMBER), 404, ALBUM_NOT_FOUND);
        assertThat(storageCalls).isEmpty();
    }

    @Test
    @DisplayName("AC-5: 発行は入力の検証より先に権限を見る（権限の無い人には不正な型でも 403、権限のある人には 400）")
    void AC05_発行は型の検証より先に権限を見る() throws Exception {
        Specimen target = specimen(Scope.TEAM, AlbumVisibility.ALL_MEMBERS);
        jdbc.update("UPDATE photo_albums SET allow_member_upload = FALSE WHERE id = ?", target.albumId());

        assertError("管理者", call(Entry.ISSUE_BAD_TYPE, target, Viewer.ADMIN), 400, "GALLERY_012");
        assertError("投稿できないメンバー", call(Entry.ISSUE_BAD_TYPE, target, Viewer.MEMBER), 403, UPLOAD_NOT_ALLOWED);
        assertError("在籍の無いゲスト", call(Entry.ISSUE_BAD_TYPE, target, Viewer.GUEST), 403, FORBIDDEN);
    }

    @ParameterizedTest(name = "AC-5 {0} {1}")
    @CsvSource({"ADMIN,TEAM", "ADMIN,ORGANIZATION", "ADMIN,CLOSED_TEAM",
            "DEPUTY_ADMIN,TEAM", "DEPUTY_ADMIN,ORGANIZATION", "DEPUTY_ADMIN,CLOSED_TEAM"})
    @DisplayName("AC-5（回帰の守り）: 管理者・副管理者は、管理者のみのアルバムの発行・登録・写真の更新と削除・アルバムの更新と削除ができる")
    void AC05_管理者と副管理者の正規の操作は通る(Viewer viewer, Scope scope) throws Exception {
        Specimen target = specimen(scope, AlbumVisibility.ADMIN_ONLY);

        String key = data(call(Entry.ISSUE, target, viewer), 200).path("fileKey").asText();
        data(perform(register(target.albumId(), item(key, SIZE, "PHOTO", null)), viewer), 201);
        assertThat(data(call(Entry.PHOTO_UPDATE, target, viewer), 200).path("caption").asText()).isEqualTo("書き換え");
        assertThat(status(call(Entry.PHOTO_DELETE, target, viewer))).isEqualTo(204);
        assertThat(data(call(Entry.UPDATE, target, viewer), 200).path("title").asText()).isEqualTo("書き換え");
        assertThat(status(call(Entry.DELETE, target, viewer))).isEqualTo(204);
        assertThat(albumRow(target.albumId()).get("deleted_at")).isNotNull();
    }

    @Test
    @DisplayName("AC-5: 在籍の無い元管理者の更新・削除は、非公開チームでは 404、公開チームでは従来どおり通る")
    void AC05_在籍の無い元管理者の書き込み() throws Exception {
        SoftAssertions softly = new SoftAssertions();
        for (Entry entry : List.of(Entry.UPDATE, Entry.PHOTO_UPDATE, Entry.PHOTO_DELETE, Entry.DELETE)) {
            Specimen closed = specimen(Scope.CLOSED_TEAM, AlbumVisibility.ALL_MEMBERS);
            softlyNotFound(softly, "非公開 " + entry, entry, call(entry, closed, Viewer.ROLE_ONLY_ADMIN));
            Specimen open = specimen(Scope.TEAM, AlbumVisibility.ADMIN_ONLY);
            softly.assertThat(status(call(entry, open, Viewer.ROLE_ONLY_ADMIN))).as("公開 %s", entry).isBetween(200, 299);
        }
        softly.assertAll();
    }

    // ═══════════════════════════ AC-6 管理者のみ × 投稿可 ═══════════════════════════

    @ParameterizedTest(name = "AC-6a {0}")
    @EnumSource(value = Scope.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("AC-6a: 管理者のみで投稿可のアルバムへ、メンバーは URL を発行できず、署名も台帳も作らない")
    void AC06a_発行を断ったら台帳を作らない(Scope scope) throws Exception {
        Specimen target = specimen(scope, AlbumVisibility.ADMIN_ONLY);

        assertError("発行", call(Entry.ISSUE, target, Viewer.MEMBER), 404, ALBUM_NOT_FOUND);

        assertThat(aclRowsOwnedBy(Viewer.MEMBER)).as("保存先台帳").isZero();
        assertThat(storageCalls).isEmpty();
    }

    @ParameterizedTest(name = "AC-6b・6c {0}")
    @EnumSource(value = Scope.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("AC-6b・6c: 発行した後に管理者のみへ狭められたら登録は 404 で、台帳は未使用のまま、写真・枚数・容量・イベントに変化が無い")
    void AC06b_発行後に狭められたら登録できず何も残らない(Scope scope) throws Exception {
        Specimen target = specimen(scope, AlbumVisibility.ALL_MEMBERS);
        String key = data(call(Entry.ISSUE, target, Viewer.MEMBER), 200).path("fileKey").asText();
        data(perform(narrow(target.albumId()), Viewer.ADMIN), 200);
        storageCalls.clear();

        MvcResult result = perform(register(target.albumId(), item(key, SIZE, "PHOTO", null)), Viewer.MEMBER);

        assertError("登録", result, 404, ALBUM_NOT_FOUND);
        assertNothingRegistered(target, scope, key);
    }

    // ═══════════════════════════ AC-7 公開範囲の変更 ═══════════════════════════

    @Test
    @DisplayName("AC-7: 管理者のみへ変えた直後から、メンバーは4つの読み取りのどれでも取れない")
    void AC07_変更した直後から取れない() throws Exception {
        Specimen target = specimen(Scope.TEAM, AlbumVisibility.ALL_MEMBERS);
        for (Entry entry : READS) {
            data(call(entry, target, Viewer.MEMBER), 200);
        }
        data(perform(narrow(target.albumId()), Viewer.ADMIN), 200);
        storageCalls.clear();

        SoftAssertions softly = new SoftAssertions();
        for (Entry entry : READS) {
            softlyNotFound(softly, entry.name(), entry, call(entry, target, Viewer.MEMBER));
        }
        softly.assertThat(storageCalls).isEmpty();
        softly.assertAll();
    }

    /**
     * 変更の取引が確定する直前に登録を始める。登録は変更の取引が持つアルバムの行を待ち、確定の後に進む。
     * ロックの前に公開範囲を判定する実装や、ロックの前に作った読み取り時点で判定する実装は、変更前の値を見て登録を通してしまう。
     */
    @Test
    @DisplayName("AC-7: 管理者のみへの変更と登録が重なり、変更が先に確定したら、待っていた登録は 404 で何も残らない")
    void AC07_変更が先に確定したら待っていた登録は通らない() throws Exception {
        Specimen target = specimen(Scope.TEAM, AlbumVisibility.ALL_MEMBERS);
        String key = data(call(Entry.ISSUE, target, Viewer.MEMBER), 200).path("fileKey").asText();
        storageCalls.clear();

        MvcResult registration = whileHolding(
                () -> data(perform(narrow(target.albumId()), Viewer.ADMIN), 200),
                () -> perform(register(target.albumId(), item(key, SIZE, "PHOTO", null)), Viewer.MEMBER));

        assertThat(albumRow(target.albumId())).as("前提: 変更は確定した").containsEntry("visibility", "ADMIN_ONLY");
        assertError("登録", registration, 404, ALBUM_NOT_FOUND);
        assertNothingRegistered(target, Scope.TEAM, key);
        awaitAsyncIdle();
        assertThat(denials(target.albumId())).as("取引の中で断った拒否も監査に残る").isPositive();
    }

    @Test
    @DisplayName("AC-7（回帰の守り）: 登録が先に確定したら、待っていた変更も通り、登録した写真も残る")
    void AC07_登録が先に確定したら両方通る() throws Exception {
        Specimen target = specimen(Scope.TEAM, AlbumVisibility.ALL_MEMBERS);
        String key = data(call(Entry.ISSUE, target, Viewer.MEMBER), 200).path("fileKey").asText();

        MvcResult change = whileHolding(
                () -> data(perform(register(target.albumId(), item(key, SIZE, "PHOTO", null)), Viewer.MEMBER), 201),
                () -> perform(narrow(target.albumId()), Viewer.ADMIN));

        data(change, 200);
        assertThat(albumRow(target.albumId())).containsEntry("visibility", "ADMIN_ONLY").containsEntry("photo_count", 2);
        assertThat(photoRows(target.albumId())).isEqualTo(2);
    }

    // ═══════════════════════════ AC-8 非公開チーム ═══════════════════════════

    /** 期待する可否（手で固定した表）。左から 全メンバー / サポーター以上 / 管理者のみ。 */
    @ParameterizedTest(name = "AC-8 {0}: {1} / {2} / {3}")
    @CsvSource({
            "ADMIN,                  200, 200, 200",
            "DEPUTY_ADMIN,           200, 200, 200",
            "MEMBER,                 200, 200, 404",
            "SUPPORTER,              404, 404, 404",
            "GUEST,                  404, 404, 404",
            "ROLE_ONLY_ADMIN,        404, 404, 404",
            "OUTSIDER,               404, 404, 404",
            "OTHER_TENANT_ADMIN,     404, 404, 404",
            "SYSTEM_ADMIN,           404, 404, 404",
            "SUPPORTER_SYSTEM_ADMIN, 404, 404, 404"})
    @DisplayName("AC-8: 非公開チームでは、サポーター・ゲスト・在籍の無い元管理者は、どの公開範囲でも取れない（SYSTEM_ADMIN を兼ねていても）")
    void AC08_非公開チームの読み取りは表どおり(Viewer viewer, int all, int supporters, int admins) throws Exception {
        Map<AlbumVisibility, Integer> table = new EnumMap<>(Map.of(AlbumVisibility.ALL_MEMBERS, all,
                AlbumVisibility.SUPPORTERS_AND_ABOVE, supporters, AlbumVisibility.ADMIN_ONLY, admins));
        SoftAssertions softly = new SoftAssertions();
        for (AlbumVisibility visibility : table.keySet()) {
            Specimen target = specimen(Scope.CLOSED_TEAM, visibility);
            for (Entry entry : READS) {
                MvcResult result = call(entry, target, viewer);
                if (table.get(visibility) == 200) {
                    softly.assertThat(status(result)).as("%s %s", visibility, entry).isEqualTo(200);
                } else {
                    softlyNotFound(softly, visibility + " " + entry, entry, result);
                }
            }
            softly.assertThat(ids(data(list(Scope.CLOSED_TEAM, viewer), 200)).contains(target.albumId()))
                    .as("%s 一覧に出るか", visibility).isEqualTo(table.get(visibility) == 200);
        }
        softly.assertAll();
    }

    // ═══════════════════════════ AC-9 性能・空 ═══════════════════════════

    @Test
    @DisplayName("AC-9a（回帰の守り）: 写真一覧の全 SQL 数は、写真が2枚でも12枚でも同じ")
    void AC09a_写真一覧のクエリ数は写真数に比例しない() throws Exception {
        Specimen few = specimen(Scope.TEAM, AlbumVisibility.ADMIN_ONLY);
        addPhotos(few, 1);
        Specimen many = specimen(Scope.TEAM, AlbumVisibility.ADMIN_ONLY);
        addPhotos(many, 11);
        call(Entry.PHOTO_LIST, few, Viewer.ADMIN); // 初回だけの読み込みを測定から外す

        List<String> two = photoListStatements(few, 2);
        List<String> twelve = photoListStatements(many, 12);

        assertThat(two).as("前提: SQL を観測できている").isNotEmpty();
        assertThat(twelve).as("12枚の SQL").hasSameSizeAs(two);
    }

    @Test
    @DisplayName("AC-9c（回帰の守り）: 写真が0枚でも、見られるアルバムの写真一覧は 200・空・総件数0")
    void AC09c_写真が無い見られるアルバムは空の200() throws Exception {
        Long empty = album(Scope.TEAM, AlbumVisibility.ALL_MEMBERS);

        MvcResult result = perform(get("/api/v1/gallery/albums/{id}/photos", empty), Viewer.MEMBER);

        assertThat(data(result, 200)).isEmpty();
        assertThat(tree(result).path("meta").path("total").asInt(-1)).isZero();
    }

    @Test
    @DisplayName("AC-9c: 写真が0枚の見られないアルバムは、空ではなく 404")
    void AC09c_写真が無い見られないアルバムは404() throws Exception {
        Long empty = album(Scope.TEAM, AlbumVisibility.ADMIN_ONLY);

        assertError("写真一覧", perform(get("/api/v1/gallery/albums/{id}/photos", empty), Viewer.MEMBER), 404, ALBUM_NOT_FOUND);
    }

    // ═══════════════════════════ AC-10 監査・未認証 ═══════════════════════════

    @Test
    @DisplayName("AC-10: 管理者のみのアルバムへの拒否は、10入口のどれでも監査（VISIBILITY_DENIED）に残る")
    void AC10_拒否は監査に残る() throws Exception {
        Map<Entry, Long> targets = new EnumMap<>(Entry.class);
        for (Entry entry : Entry.values()) {
            Specimen target = specimen(Scope.TEAM, AlbumVisibility.ADMIN_ONLY);
            targets.put(entry, target.albumId());
            call(entry, target, Viewer.MEMBER);
        }
        awaitAsyncIdle();

        SoftAssertions softly = new SoftAssertions();
        targets.forEach((entry, albumId) -> softly.assertThat(denials(albumId)).as("%s の監査の件数", entry).isPositive());
        softly.assertAll();
    }

    @Test
    @DisplayName("AC-10（回帰の守り）: 未認証は10入口とも 401")
    void AC10_未認証は401() throws Exception {
        Specimen target = specimen(Scope.TEAM, AlbumVisibility.ALL_MEMBERS);
        SoftAssertions softly = new SoftAssertions();
        for (Entry entry : Entry.values()) {
            softly.assertThat(status(mvc.perform(request(entry, target.albumId(), target.photoId())).andReturn()))
                    .as(entry.name()).isEqualTo(401);
        }
        softly.assertThat(storageCalls).isEmpty();
        softly.assertAll();
    }

    // ═══════════════════════════ AC-11 表紙 ═══════════════════════════

    @ParameterizedTest(name = "AC-11a・11b {0}")
    @EnumSource(value = Viewer.class, names = {"ADMIN", "DEPUTY_ADMIN"})
    @DisplayName("AC-11a・11b（回帰の守り）: 同じアルバムの写真は表紙にでき、null を送ると外れる")
    void AC11ab_同じアルバムの写真は表紙にできnullで外れる(Viewer viewer) throws Exception {
        Specimen target = specimen(Scope.TEAM, AlbumVisibility.ALL_MEMBERS);

        JsonNode set = data(perform(cover(target.albumId(), target.photoId()), viewer), 200);
        assertThat(set.path("coverPhotoId").asLong()).isEqualTo(target.photoId());
        assertThat(albumRow(target.albumId())).containsEntry("cover_photo_id", target.photoId());

        assertThat(data(perform(cover(target.albumId(), null), viewer), 200).path("coverPhotoId").isNull()).isTrue();
        assertThat(albumRow(target.albumId())).containsEntry("cover_photo_id", null);
    }

    @ParameterizedTest(name = "AC-11・11d {0}")
    @ValueSource(strings = {"他のアルバム", "他テナント", "論理削除済みのアルバム", "存在しない"})
    @DisplayName("AC-11・11d: このアルバムに属さない写真を表紙にすると、どれも同じ 4xx で、同時に送った題名・公開範囲も変わらない")
    void AC11d_属さない写真は表紙にできず何も変わらない(String kind) throws Exception {
        Specimen target = specimen(Scope.TEAM, AlbumVisibility.ALL_MEMBERS);
        data(perform(cover(target.albumId(), target.photoId()), Viewer.ADMIN), 200);
        Map<String, Object> before = albumRow(target.albumId());
        Long foreign = switch (kind) {
            case "他のアルバム" -> specimen(Scope.TEAM, AlbumVisibility.ALL_MEMBERS).photoId();
            case "他テナント" -> otherTenantPhoto();
            case "論理削除済みのアルバム" -> {
                Specimen deleted = specimen(Scope.TEAM, AlbumVisibility.ALL_MEMBERS);
                jdbc.update("UPDATE photo_albums SET deleted_at = NOW() WHERE id = ?", deleted.albumId());
                yield deleted.photoId();
            }
            default -> ABSENT_ID + 1;
        };

        MvcResult actual = perform(coverAndMore(target.albumId(), foreign), Viewer.ADMIN);
        MvcResult absent = perform(coverAndMore(target.albumId(), ABSENT_ID), Viewer.ADMIN);

        SoftAssertions softly = new SoftAssertions();
        softly.assertThat(status(actual)).as("状態: %s", summary(actual)).isBetween(400, 499);
        softly.assertThat(summary(actual)).as("存在しない写真との一致").isEqualTo(summary(absent));
        softly.assertThat(albumRow(target.albumId())).as("アルバムの行").isEqualTo(before);
        softly.assertAll();
        assertError("表紙の変更", actual, 404, PHOTO_NOT_FOUND);
    }

    @ParameterizedTest(name = "AC-11c 削除が先={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("AC-11c: 表紙の変更と写真の削除が重なってもデッドロックせず、消えた写真を指さない（削除が先なら存在しない写真と同じ 4xx）")
    void AC11c_表紙の変更と写真の削除が重なっても消えた写真を指さない(boolean deleteFirst) throws Exception {
        Specimen target = specimen(Scope.TEAM, AlbumVisibility.ALL_MEMBERS);
        MvcResult absent = perform(coverAndMore(target.albumId(), ABSENT_ID), Viewer.ADMIN);
        jdbc.update("UPDATE photo_albums SET title = ?, visibility = 'ALL_MEMBERS', cover_photo_id = NULL WHERE id = ?",
                TITLE, target.albumId());
        Callable<MvcResult> deletion = () -> call(Entry.PHOTO_DELETE, target, Viewer.ADMIN);
        Callable<MvcResult> edit = () -> perform(coverAndMore(target.albumId(), target.photoId()), Viewer.ADMIN);

        addProductionForeignKeys();
        try {
            if (deleteFirst) {
                MvcResult waited = whileHolding(() -> assertThat(status(deletion.call())).isEqualTo(204), edit);
                assertError("表紙の変更", waited, 404, PHOTO_NOT_FOUND);
                assertThat(summary(waited)).as("存在しない写真との一致").isEqualTo(summary(absent));
                assertThat(albumRow(target.albumId())).containsEntry("title", TITLE).containsEntry("visibility", "ALL_MEMBERS");
            } else {
                MvcResult waited = whileHolding(() -> data(edit.call(), 200), deletion);
                assertThat(status(waited)).as("写真の削除: %s", summary(waited)).isEqualTo(204);
            }
        } finally {
            dropProductionForeignKeys();
        }

        assertThat(photos.existsById(target.photoId())).isFalse();
        assertThat(albumRow(target.albumId())).containsEntry("cover_photo_id", null).containsEntry("photo_count", 0);
    }

    // ═══════════════════════════ 重なり ═══════════════════════════

    private interface Step {
        void run() throws Exception;
    }

    /**
     * 先の操作を取引の中で済ませ（アルバムの行を持ったまま）、後の操作がその行を待っていることを確かめてから確定する。
     * 順序は時間でなく行ロックで作る。2つの操作は別々の接続で、どちらも実際に commit する。
     */
    private MvcResult whileHolding(Step first, Callable<MvcResult> second) throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<MvcResult> waiting = tx.execute(status -> {
                try {
                    first.run();
                    Future<MvcResult> started = pool.submit(second);
                    awaitAlbumLockWaiter();
                    return started;
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            MvcResult result = waiting.get(30, TimeUnit.SECONDS);
            awaitAsyncIdle();
            return result;
        } finally {
            pool.shutdownNow();
        }
    }

    private void awaitAlbumLockWaiter() {
        await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(20)).until(() -> jdbc.queryForObject("""
                SELECT COUNT(DISTINCT w.REQUESTING_ENGINE_TRANSACTION_ID)
                  FROM performance_schema.data_lock_waits w
                  JOIN performance_schema.data_locks l ON l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID
                 WHERE l.OBJECT_SCHEMA = DATABASE() AND l.OBJECT_NAME = 'photo_albums'
                """, Integer.class) >= 1);
    }

    /**
     * 本番の migration（V6.021・V6.022）が張る外部キーを、重なりの試験の間だけ足す。試験用のスキーマはエンティティから作るため
     * 外部キーが無く、写真の削除で表紙が外れることも、外部キーの確認が取る共有ロックも再現されない。
     */
    private void addProductionForeignKeys() {
        jdbc.execute((ConnectionCallback<Void>) connection -> {
            try (Statement statement = connection.createStatement()) {
                statement.execute("SET SESSION foreign_key_checks = 0");
                try {
                    statement.execute("ALTER TABLE photos ADD CONSTRAINT fk_ph_album FOREIGN KEY (album_id) "
                            + "REFERENCES photo_albums (id) ON DELETE CASCADE");
                    statement.execute("ALTER TABLE photo_albums ADD CONSTRAINT fk_pa_cover_photo FOREIGN KEY (cover_photo_id) "
                            + "REFERENCES photos (id) ON DELETE SET NULL");
                } finally {
                    statement.execute("SET SESSION foreign_key_checks = 1");
                }
            }
            return null;
        });
    }

    private void dropProductionForeignKeys() {
        jdbc.execute("ALTER TABLE photo_albums DROP FOREIGN KEY fk_pa_cover_photo");
        jdbc.execute("ALTER TABLE photos DROP FOREIGN KEY fk_ph_album");
    }

    /** 非同期の処理（監査・サムネイル生成・実体の削除）が空になり、続けて何も投入されない状態を待つ。 */
    private void awaitAsyncIdle() {
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(20)).during(Duration.ofMillis(120))
                .until(() -> asyncPools.values().stream().allMatch(pool ->
                        pool.getActiveCount() == 0 && pool.getThreadPoolExecutor().getQueue().isEmpty()));
    }

    // ═══════════════════════════ 操作 ═══════════════════════════

    private MvcResult perform(MockHttpServletRequestBuilder request, Viewer viewer) throws Exception {
        String id = String.valueOf(users.get(viewer));
        boolean system = viewer == Viewer.SYSTEM_ADMIN || viewer == Viewer.SUPPORTER_SYSTEM_ADMIN;
        return mvc.perform(request.with(system ? user(id).roles("SYSTEM_ADMIN") : user(id))).andReturn();
    }

    private MvcResult list(Scope scope, Viewer viewer, String... params) throws Exception {
        MockHttpServletRequestBuilder request = get("/api/v1/gallery/albums")
                .param(scope == Scope.ORGANIZATION ? "organizationId" : "teamId", String.valueOf(scopes.get(scope)));
        for (int i = 0; i < params.length; i += 2) {
            request.param(params[i], params[i + 1]);
        }
        return perform(request, viewer);
    }

    private MockHttpServletRequestBuilder body(MockHttpServletRequestBuilder request, Map<String, ?> body) throws Exception {
        return request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
    }

    private MockHttpServletRequestBuilder updateAlbum(Long albumId, Map<String, ?> body) throws Exception {
        return body(put("/api/v1/gallery/albums/{id}", albumId), body);
    }

    private MockHttpServletRequestBuilder narrow(Long albumId) throws Exception {
        return updateAlbum(albumId, Map.of("title", TITLE, "visibility", "ADMIN_ONLY"));
    }

    private MockHttpServletRequestBuilder cover(Long albumId, Long photoId) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("title", TITLE);
        body.put("coverPhotoId", photoId);
        return updateAlbum(albumId, body);
    }

    private MockHttpServletRequestBuilder coverAndMore(Long albumId, Long photoId) throws Exception {
        return updateAlbum(albumId, Map.of("title", "書き換え", "visibility", "ADMIN_ONLY", "coverPhotoId", photoId));
    }

    private MockHttpServletRequestBuilder issue(Long albumId, String contentType) throws Exception {
        return body(post("/api/v1/gallery/albums/{id}/media/upload-url", albumId),
                Map.of("mediaType", "PHOTO", "contentType", contentType, "fileSize", SIZE));
    }

    private MockHttpServletRequestBuilder register(Long albumId, Map<String, Object> item) throws Exception {
        return body(post("/api/v1/gallery/albums/{id}/photos", albumId), Map.of("photos", List.of(item)));
    }

    private static Map<String, Object> item(String key, long size, String mediaType, String thumbnailKey) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("r2Key", key);
        item.put("originalFilename", "検体.jpg");
        item.put("fileSize", size);
        item.put("contentType", "image/jpeg");
        item.put("mediaType", mediaType);
        item.put("thumbnailR2Key", thumbnailKey);
        return item;
    }

    // ═══════════════════════════ 検体 ═══════════════════════════

    /** 投稿もダウンロードも許すアルバムと、登録済みの写真1枚。 */
    private record Specimen(Long albumId, Long photoId, String scopeType, Long scopeId) { }

    private Specimen specimen(Scope scope, AlbumVisibility visibility) {
        return specimen(scope, visibility, Viewer.ADMIN);
    }

    private Specimen specimen(Scope scope, AlbumVisibility visibility, Viewer uploader) {
        Long albumId = album(scope, visibility);
        return new Specimen(albumId, photo(albumId, scopeType(scope), scopes.get(scope), uploader), scopeType(scope), scopes.get(scope));
    }

    private Long otherTenantPhoto() {
        Long albumId = saveAlbum(otherTeam, null, AlbumVisibility.ALL_MEMBERS);
        return photo(albumId, "TEAM", otherTeam, Viewer.OTHER_TENANT_ADMIN);
    }

    private void addPhotos(Specimen target, int count) {
        for (int i = 0; i < count; i++) {
            photo(target.albumId(), target.scopeType(), target.scopeId(), Viewer.ADMIN);
        }
    }

    private Long album(Scope scope, AlbumVisibility visibility) {
        Long id = scopes.get(scope);
        return scope == Scope.ORGANIZATION ? saveAlbum(null, id, visibility) : saveAlbum(id, null, visibility);
    }

    private Long saveAlbum(Long teamId, Long organizationId, AlbumVisibility visibility) {
        return albums.save(PhotoAlbumEntity.builder().teamId(teamId).organizationId(organizationId).title(TITLE)
                .visibility(visibility).allowMemberUpload(true).allowDownload(true).createdBy(users.get(Viewer.ADMIN))
                .build()).getId();
    }

    /** 写真の行・枚数・保存先台帳を、登録済みと同じ形で置く。 */
    private Long photo(Long albumId, String scopeType, Long scopeId, Viewer uploader) {
        String key = "gallery/" + scopeType + "/" + scopeId + "/album-" + albumId + "/photo-" + UUID.randomUUID() + ".jpg";
        Long owner = users.get(uploader);
        Long id = photos.save(PhotoEntity.builder().albumId(albumId).r2Key(key).originalFilename("検体.jpg")
                .contentType("image/jpeg").fileSize(SIZE).uploadedBy(owner).mediaType(GalleryMediaType.PHOTO)
                .processingStatus(GalleryProcessingStatus.READY).build()).getId();
        jdbc.update("UPDATE photo_albums SET photo_count = photo_count + 1 WHERE id = ?", albumId);
        acls.save(StorageAclEntity.builder().fileKey(key).ownerId(owner).scopeType(StorageAclScopeType.valueOf(scopeType))
                .scopeKey(String.valueOf(scopeId)).aclMode(StorageAclMode.CONTENT_BOUND).contentType("image/jpeg")
                .parentContentReferenceType("GALLERY_ALBUM_PHOTO").parentContentReferenceKey(String.valueOf(albumId))
                .attachmentBindingType("GALLERY_PHOTO").attachmentBindingKey(String.valueOf(id))
                .status(StorageAclStatus.CLAIMED).expiresAt(Instant.now().plus(Duration.ofDays(1))).build());
        return id;
    }

    private void join(Viewer viewer, Scope scope, RoleKind kind) {
        MembershipTestHelper.insertMembership(em, users.get(viewer), ScopeType.valueOf(scopeType(scope)), scopes.get(scope), kind);
    }

    private void grant(Viewer viewer, Scope scope, String role) {
        Long id = scopes.get(scope);
        MembershipTestHelper.insertUserRole(em, users.get(viewer), role,
                scope == Scope.ORGANIZATION ? null : id, scope == Scope.ORGANIZATION ? id : null);
    }

    private static String scopeType(Scope scope) {
        return scope == Scope.ORGANIZATION ? "ORGANIZATION" : "TEAM";
    }

    /** どのキーにも実体がある外部ストレージ。呼ばれたことをすべて記録する。 */
    private void connectStorage() {
        given(r2StorageService.generateUploadUrl(anyString(), anyString(), any(Duration.class))).willAnswer(call -> {
            String key = record("PUT署名", call.getArgument(0));
            return new PresignedUploadResult("https://storage.test.invalid/put/" + key, key, 600L);
        });
        given(r2StorageService.generateDownloadUrl(anyString(), any(Duration.class)))
                .willAnswer(call -> "https://storage.test.invalid/get/" + record("GET署名", call.getArgument(0)));
        given(r2StorageService.generateDownloadUrl(anyString(), any(Duration.class), anyString()))
                .willAnswer(call -> "https://storage.test.invalid/get/" + record("GET署名", call.getArgument(0)));
        given(r2StorageService.objectExists(anyString())).willAnswer(call -> record("存在確認", call.getArgument(0)) != null);
        given(r2StorageService.getObjectSize(anyString())).willAnswer(call -> {
            record("大きさ", call.getArgument(0));
            return 3L;
        });
        given(r2StorageService.readFirstBytes(anyString(), anyInt())).willAnswer(call -> {
            record("取得", call.getArgument(0));
            return Arrays.copyOf(new byte[] {1, 2, 3}, call.<Integer>getArgument(1));
        });
        given(r2StorageService.download(anyString())).willAnswer(call -> {
            record("取得", call.getArgument(0));
            return new byte[] {1, 2, 3};
        });
        willAnswer(call -> record("書き込み", call.getArgument(0)))
                .given(r2StorageService).upload(anyString(), any(byte[].class), anyString());
    }

    private String record(String operation, String key) {
        storageCalls.add(operation + " " + key);
        return key;
    }

    // ═══════════════════════════ 観測 ═══════════════════════════

    private JsonNode tree(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private JsonNode data(MvcResult result, int status) throws Exception {
        assertThat(status(result)).as(summary(result)).isEqualTo(status);
        return tree(result).path("data");
    }

    private static int status(MvcResult result) {
        return result.getResponse().getStatus();
    }

    /** 利用者に届く応答（状態コードと本文の全体）。 */
    private static String summary(MvcResult result) throws Exception {
        return status(result) + " " + result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private static List<Long> ids(JsonNode data) {
        List<Long> ids = new ArrayList<>();
        data.forEach(row -> ids.add(row.path("id").asLong()));
        return ids;
    }

    private void assertError(String label, MvcResult result, int status, String code) throws Exception {
        SoftAssertions softly = new SoftAssertions();
        softlyError(softly, label, result, status, code);
        softly.assertAll();
    }

    private void softlyError(SoftAssertions softly, String label, MvcResult result, int status, String code) throws Exception {
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        String actual = body.isBlank() ? "" : json.readTree(body).path("error").path("code").asText();
        softly.assertThat(status(result) + " " + actual).as(label).isEqualTo(status + " " + code);
    }

    private void softlyNotFound(SoftAssertions softly, String label, Entry entry, MvcResult result) throws Exception {
        softlyError(softly, label, result, 404, entry.byPhotoId() ? PHOTO_NOT_FOUND : ALBUM_NOT_FOUND);
    }

    private Map<String, Object> albumRow(Long albumId) {
        return jdbc.queryForMap("SELECT title, visibility, cover_photo_id, photo_count, deleted_at, updated_at "
                + "FROM photo_albums WHERE id = ?", albumId);
    }

    /** 消えていれば空。 */
    private Map<String, Object> photoRow(Long photoId) {
        return jdbc.queryForList("SELECT caption, sort_order, updated_at FROM photos WHERE id = ?", photoId).stream()
                .findFirst().orElse(Map.of());
    }

    private int photoRows(Long albumId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM photos WHERE album_id = ?", Integer.class, albumId);
    }

    private int aclRowsOwnedBy(Viewer viewer) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM storage_acls WHERE owner_id = ?", Integer.class, users.get(viewer));
    }

    /** 断った登録のあと、台帳は未使用のまま、写真・枚数・容量・使用量の履歴・投稿後の処理のどれも起きていない。 */
    private void assertNothingRegistered(Specimen target, Scope scope, String key) {
        awaitAsyncIdle();
        assertThat(acls.findByFileKey(key).orElseThrow().getStatus()).as("台帳").isEqualTo(StorageAclStatus.PENDING);
        assertThat(photoRows(target.albumId())).as("写真の行（検体の1枚だけ）").isEqualTo(1);
        assertThat(albumRow(target.albumId())).as("枚数").containsEntry("photo_count", 1);
        assertThat(jdbc.queryForObject("SELECT used_bytes FROM storage_subscriptions WHERE scope_type = ? AND scope_id = ?",
                Long.class, scopeType(scope), scopes.get(scope))).as("使用容量").isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM storage_usage_logs l JOIN storage_subscriptions s "
                + "ON s.id = l.subscription_id WHERE s.plan_id = ?", Integer.class, planId)).as("使用量の履歴").isZero();
        assertThat(storageCalls).as("投稿後のサムネイル生成を含むストレージへの操作").isEmpty();
    }

    private List<String> photoListStatements(Specimen target, int expectedPhotos) throws Exception {
        try (BoundSqlCapture.Window window = BoundSqlCapture.open()) {
            assertThat(data(call(Entry.PHOTO_LIST, target, Viewer.ADMIN), 200)).hasSize(expectedPhotos);
            return window.statements();
        }
    }

    private int denials(Long albumId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE user_id = ? AND event_type = 'VISIBILITY_DENIED' "
                + "AND JSON_UNQUOTE(JSON_EXTRACT(metadata, '$.referenceType')) = 'PHOTO_ALBUM' "
                + "AND JSON_EXTRACT(metadata, '$.contentId') = ?", Integer.class, users.get(Viewer.MEMBER), albumId);
    }
}
