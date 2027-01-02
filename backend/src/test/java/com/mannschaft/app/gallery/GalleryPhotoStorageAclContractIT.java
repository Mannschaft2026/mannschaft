package com.mannschaft.app.gallery;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.DomainEventPublisher;
import com.mannschaft.app.common.event.DomainEvent;
import com.mannschaft.app.common.storage.PresignedUploadResult;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.common.storage.StorageErrorCode;
import com.mannschaft.app.common.storage.acl.StorageAclEntity;
import com.mannschaft.app.common.storage.acl.StorageAclMode;
import com.mannschaft.app.common.storage.acl.StorageAclRepository;
import com.mannschaft.app.common.storage.acl.StorageAclScopeType;
import com.mannschaft.app.common.storage.acl.StorageAclStatus;
import com.mannschaft.app.gallery.entity.PhotoAlbumEntity;
import com.mannschaft.app.gallery.entity.PhotoEntity;
import com.mannschaft.app.gallery.event.PhotoUploadEvent;
import com.mannschaft.app.gallery.event.ThumbnailRegenerateEvent;
import com.mannschaft.app.gallery.repository.PhotoAlbumRepository;
import com.mannschaft.app.gallery.repository.PhotoRepository;
import com.mannschaft.app.gallery.service.GalleryThumbnailService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.BoundSqlCapture;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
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
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.PessimisticLockingFailureException;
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

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261227-2202 試練: 写真ギャラリーのオブジェクトキーを共通の保存先台帳（storage_acls）で守る契約（AC-1〜AC-12）。
 *
 * <p>実 Security フィルタ・実認可・実 MySQL・実コミットで観測する。差し替えるのは外部のオブジェクトストレージだけで、
 * {@link InMemoryStorage}（キーごとのバイト列を持ち、署名・取得・書込・削除・存在確認されたキーを記録する）に繋ぐ。
 * サムネイル生成と実体の削除は AFTER_COMMIT の非同期なので、クラスに {@code @Transactional} を付けず、
 * 非同期プールが空になったこと、または結果の行が現れたことを条件に待つ。</p>
 *
 * <p>{@code @MockitoBean R2StorageService} は既存 IT と同じ構成キーに揃える（コンテキストを増やさない）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261227-2202 写真ギャラリーのオブジェクトキーの保護（AC-1〜12）")
class GalleryPhotoStorageAclContractIT extends AbstractMySqlIntegrationTest {

    private static final String PARENT_PHOTO = "GALLERY_ALBUM_PHOTO";
    private static final String PARENT_VIDEO = "GALLERY_ALBUM_VIDEO";
    private static final String PARENT_THUMBNAIL = "GALLERY_ALBUM_THUMBNAIL";
    private static final String BIND_PHOTO = "GALLERY_PHOTO";
    private static final String BIND_THUMBNAIL = "GALLERY_PHOTO_THUMBNAIL";
    private static final String ACL_NOT_FOUND = "STORAGE_005";
    private static final String ACL_CLAIM_CONFLICT = "STORAGE_007";
    private static final String MEDIA_NOT_FOUND = "GALLERY_013";
    private static final long SIZE = 1000L;
    private static final String URL_PREFIX = "https://storage.test.invalid/get/";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PhotoAlbumRepository albums;
    @Autowired private PhotoRepository photos;
    @Autowired private StorageAclRepository acls;
    @Autowired private DomainEventPublisher events;
    @Autowired private GalleryThumbnailService thumbnailService;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired @Qualifier("event-pool") private Executor eventPool;
    @PersistenceContext private EntityManager em;

    /** 外部ストレージ（R2）だけを差し替える。 */
    @MockitoBean private R2StorageService r2StorageService;

    private final InMemoryStorage storage = new InMemoryStorage();
    private final List<Long> users = new ArrayList<>();
    private final List<String> jobIds = new ArrayList<>();

    private TransactionTemplate tx;
    private String suffix;
    private Long planId;
    private Long teamA;
    private Long teamB;
    private Long org;
    /** チームA・チームB・組織の管理者。 */
    private Long admin;
    /** チームA だけのもう一人の管理者。 */
    private Long secondAdmin;
    /** チームA の一般メンバー。 */
    private Long member;
    /** チームB だけの管理者（他テナント）。 */
    private Long tenantAdmin;
    private Long outsider;
    private Long systemAdmin;
    /** チームA・一般メンバーも投稿できるアルバム。 */
    private Long album;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        storage.connect(r2StorageService);
        tx.executeWithoutResult(status -> {
            teamA = TeamOrgFixtureHelper.insertTeam(em, "写真台帳A-" + suffix, "gpa-a-" + suffix);
            teamB = TeamOrgFixtureHelper.insertTeam(em, "写真台帳B-" + suffix, "gpa-b-" + suffix);
            org = TeamOrgFixtureHelper.insertOrganization(em, "写真台帳組織-" + suffix, "gpa-o-" + suffix);
            admin = insertUser("admin");
            secondAdmin = insertUser("second");
            member = insertUser("member");
            tenantAdmin = insertUser("tenant");
            outsider = insertUser("outsider");
            systemAdmin = insertUser("sysadmin");
            for (Long team : List.of(teamA, teamB)) {
                join(admin, ScopeType.TEAM, team);
                MembershipTestHelper.insertUserRole(em, admin, "ADMIN", team, null);
            }
            join(admin, ScopeType.ORGANIZATION, org);
            MembershipTestHelper.insertUserRole(em, admin, "ADMIN", null, org);
            join(secondAdmin, ScopeType.TEAM, teamA);
            MembershipTestHelper.insertUserRole(em, secondAdmin, "ADMIN", teamA, null);
            join(member, ScopeType.TEAM, teamA);
            join(tenantAdmin, ScopeType.TEAM, teamB);
            MembershipTestHelper.insertUserRole(em, tenantAdmin, "ADMIN", teamB, null);
            MembershipTestHelper.insertUserRole(em, systemAdmin, "SYSTEM_ADMIN", null, null);
        });
        // 既定プランの有無に左右されないよう、このテスト専用のプラン（既定ではない）と契約行を置く。
        jdbc.update("INSERT INTO storage_plans (name, scope_level, included_bytes, max_bytes, price_monthly, is_default, "
                + "sort_order, created_at, updated_at) VALUES (?, 'TEAM', 5368709120, 5368709120, 0, FALSE, 99, NOW(), NOW())",
                "写真台帳-" + suffix);
        planId = jdbc.queryForObject("SELECT id FROM storage_plans WHERE name = ?", Long.class, "写真台帳-" + suffix);
        subscribe("TEAM", teamA);
        subscribe("TEAM", teamB);
        subscribe("ORGANIZATION", org);
        album = album(teamA, null, true);
    }

    @AfterEach
    void cleanUp() {
        awaitAsyncIdle();
        List<Long> albumIds = jdbc.queryForList(
                "SELECT id FROM photo_albums WHERE team_id IN (?, ?) OR organization_id = ?", Long.class, teamA, teamB, org);
        for (Long id : albumIds) {
            jdbc.update("DELETE FROM photos WHERE album_id = ?", id);
            jdbc.update("DELETE FROM photo_albums WHERE id = ?", id);
        }
        jdbc.update("DELETE l FROM storage_usage_logs l JOIN storage_subscriptions s ON s.id = l.subscription_id "
                + "WHERE s.plan_id = ?", planId);
        jdbc.update("DELETE FROM storage_subscriptions WHERE plan_id = ?", planId);
        jdbc.update("DELETE FROM storage_plans WHERE id = ?", planId);
        for (String jobId : jobIds) {
            jdbc.update("DELETE FROM batch_job_logs WHERE job_name = ?", "regenerate-thumbnails:" + jobId);
        }
        for (Long id : users) {
            jdbc.update("DELETE FROM storage_acls WHERE owner_id = ?", id);
            jdbc.update("DELETE FROM audit_logs WHERE user_id = ?", id);
            jdbc.update("DELETE FROM user_roles WHERE user_id = ?", id);
            jdbc.update("DELETE FROM memberships WHERE user_id = ?", id);
            jdbc.update("DELETE FROM users WHERE id = ?", id);
        }
        jdbc.update("DELETE FROM teams WHERE id IN (?, ?)", teamA, teamB);
        jdbc.update("DELETE FROM organizations WHERE id = ?", org);
    }

    // ═══════════════════════════ AC-1 正規の発行〜登録 ═══════════════════════════

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"TEAM", "ORGANIZATION"})
    @DisplayName("AC-1: 発行すると本人・スコープ・アルバムの期限付き台帳ができ、登録すると写真・動画の行へ束縛される")
    void AC01_写真と動画は発行から登録まで通り台帳が写真へ束縛される(String scope) throws Exception {
        boolean team = "TEAM".equals(scope);
        Long scopeId = team ? teamA : org;
        Long target = team ? album : album(null, org, false);

        String photoKey = issueAndPut(target, admin, "PHOTO", "image/jpeg");
        String videoKey = issueAndPut(target, admin, "VIDEO", "video/mp4");

        assertPending(photoKey, admin, scope, scopeId, PARENT_PHOTO, target, "image/jpeg");
        assertPending(videoKey, admin, scope, scopeId, PARENT_VIDEO, target, "video/mp4");

        JsonNode data = data(register(target, admin, item(photoKey, "PHOTO", null), item(videoKey, "VIDEO", null)), 201);

        assertThat(data.path("uploadedCount").asInt()).isEqualTo(2);
        assertClaimed(photoKey, BIND_PHOTO, data.path("photos").get(0).path("id").asLong());
        assertClaimed(videoKey, BIND_PHOTO, data.path("photos").get(1).path("id").asLong());
        assertThat(photoCountOf(target)).isEqualTo(2);
        assertThat(usedBytes(scope, scopeId)).isEqualTo(2 * SIZE);
    }

    @Test
    @DisplayName("AC-1: 動画用サムネイルを発行でき（キーは thumbnails/ の下）、動画と一緒に登録すると動画の行へ束縛される")
    void AC01_動画サムネイルは発行から登録まで通る() throws Exception {
        String thumbnailKey = issueAndPut(album, admin, "THUMBNAIL", "image/jpeg");
        String videoKey = issueAndPut(album, admin, "VIDEO", "video/mp4");

        assertThat(thumbnailKey).matches("gallery/TEAM/" + teamA + "/album-" + album + "/thumbnails/[^/]+\\.jpg");
        assertPending(thumbnailKey, admin, "TEAM", teamA, PARENT_THUMBNAIL, album, "image/jpeg");

        JsonNode data = data(register(album, admin, item(videoKey, "VIDEO", thumbnailKey)), 201);

        long photoId = data.path("photos").get(0).path("id").asLong();
        assertClaimed(videoKey, BIND_PHOTO, photoId);
        assertClaimed(thumbnailKey, BIND_THUMBNAIL, photoId);
        assertThat(thumbnailKeyOf(photoId)).isEqualTo(thumbnailKey);
    }

    // ═══════════════════════════ AC-2 他人・他スコープのキー ═══════════════════════════

    /** 登録者（admin）が使ってはならないキーの出どころ。 */
    enum ForeignKey { OTHER_OWNER, OTHER_ALBUM, OTHER_TEAM, OTHER_ORGANIZATION, OTHER_FEATURE, UNISSUED, CASE_DIFFERENT }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ForeignKey.class)
    @DisplayName("AC-2: 他人・他アルバム・他チーム/組織・他機能・未発行・大小文字違いのキーは 404 で、DB に何も残らない")
    void AC02_自分のアルバム用に発行されていないキーは404(ForeignKey kind) throws Exception {
        String issued = foreignKey(kind);
        String requested = kind == ForeignKey.CASE_DIFFERENT ? issued.toUpperCase(Locale.ROOT) : issued;
        storage.put(issued, image());
        storage.put(requested, image());

        MvcResult result = register(album, admin, item(requested, "PHOTO", null));

        assertError(result, 404, ACL_NOT_FOUND);
        assertNothingRegistered();
        if (kind != ForeignKey.UNISSUED) {
            assertStatus(issued, StorageAclStatus.PENDING);
        }
        assertThat(storage.existsChecks).as("使えないキーの実体の有無を調べない").doesNotContain(requested);
    }

    @ParameterizedTest(name = "実体あり={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("AC-2: 他人の動画キーは、実体の有無によらず同じ 404（存在を答えない）")
    void AC02_他人の動画キーは実体の有無によらず同じ404(boolean exists) throws Exception {
        String key = key("video", "mp4");
        pending(key, member, StorageAclScopeType.TEAM, teamA, PARENT_VIDEO, album, "video/mp4");
        if (exists) {
            storage.put(key, image());
        }

        assertError(register(album, admin, item(key, "VIDEO", null)), 404, ACL_NOT_FOUND);
        assertNothingRegistered();
        assertThat(storage.existsChecks).doesNotContain(key);
    }

    @Test
    @DisplayName("AC-2: 自分の動画に他人のサムネイルを付けると 404 で、動画の台帳も未使用のまま")
    void AC02_他人のサムネイルを付けた動画は404で動画の台帳も未使用に戻る() throws Exception {
        String video = seedPending(admin, "VIDEO");
        String foreignThumbnail = seedPending(member, "THUMBNAIL");

        assertError(register(album, admin, item(video, "VIDEO", foreignThumbnail)), 404, ACL_NOT_FOUND);
        assertNothingRegistered();
        assertStatus(video, StorageAclStatus.PENDING);
        assertStatus(foreignThumbnail, StorageAclStatus.PENDING);
    }

    /** 写真の行の content_type（50文字）に入らない、他機能が台帳へ記録し得る型。 */
    private static final String LONG_CONTENT_TYPE =
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document";

    @ParameterizedTest(name = "{0} のキーを {1} に使う")
    @CsvSource({
            "OTHER_OWNER,本体", "OTHER_ALBUM,本体", "OTHER_USAGE,本体", "OTHER_FEATURE,本体",
            "OTHER_OWNER,サムネイル", "OTHER_ALBUM,サムネイル", "OTHER_USAGE,サムネイル", "OTHER_FEATURE,サムネイル"})
    @DisplayName("AC-2: 使えないキーの台帳の型が写真の行に入らない長さでも、未発行のキーと同じ 404 で区別できない")
    void AC02_長い型の台帳のキーも未発行と区別できない(String kind, String position) throws Exception {
        boolean body = "本体".equals(position);
        String usage = body ? PARENT_VIDEO : PARENT_THUMBNAIL;
        String foreign = key("video", "mp4");
        switch (kind) {
            case "OTHER_OWNER" -> pending(foreign, member, StorageAclScopeType.TEAM, teamA, usage, album, LONG_CONTENT_TYPE);
            case "OTHER_ALBUM" -> pending(foreign, admin, StorageAclScopeType.TEAM, teamA, usage,
                    album(teamA, null, true), LONG_CONTENT_TYPE);
            case "OTHER_USAGE" -> pending(foreign, admin, StorageAclScopeType.TEAM, teamA, PARENT_PHOTO, album, LONG_CONTENT_TYPE);
            default -> pending(foreign, admin, StorageAclScopeType.TEAM, teamA, "BULLETIN_THREAD", album, LONG_CONTENT_TYPE);
        }
        String own = seedPending(admin, "VIDEO");

        MvcResult issued = register(album, admin, body ? item(foreign, "VIDEO", null) : item(own, "VIDEO", foreign));
        MvcResult unissued = register(album, admin,
                body ? item(key("video", "mp4"), "VIDEO", null) : item(own, "VIDEO", key("video", "mp4")));

        assertError(issued, 404, ACL_NOT_FOUND);
        assertSameResponse(issued, unissued);
        assertNothingRegistered();
        assertStatus(foreign, StorageAclStatus.PENDING);
        assertStatus(own, StorageAclStatus.PENDING);
        assertThat(storage.existsChecks).doesNotContain(foreign);
    }

    @ParameterizedTest(name = "{0}={1}")
    @CsvSource({"originalFilename,256", "caption,301", "fileSize,0", "fileSize,-1"})
    @DisplayName("AC-2・AC-7: 範囲外の入力は、キーが自分のものでも他人のものでも未発行でも同じ 400 で、何も残らない")
    void AC02_範囲外の入力はキーによらず同じ400(String field, int value) throws Exception {
        String own = seedPending(admin, "VIDEO");
        String foreign = seedPending(member, "VIDEO");
        String ownThumbnail = seedPending(admin, "THUMBNAIL");
        String foreignThumbnail = seedPending(member, "THUMBNAIL");

        List<MvcResult> results = new ArrayList<>();
        for (Map<String, Object> item : List.of(
                item(own, "VIDEO", ownThumbnail), item(foreign, "VIDEO", null), item(key("video", "mp4"), "VIDEO", null),
                item(own, "VIDEO", foreignThumbnail), item(own, "VIDEO", key("thumbnails/t", "jpg")))) {
            results.add(register(album, admin, with(item, field, value)));
        }

        assertThat(results).extracting(result -> result.getResponse().getStatus()).as("応答の一覧").containsOnly(400);
        for (MvcResult result : results) {
            assertSameResponse(result, results.get(0));
        }
        assertNothingRegistered();
        for (String key : List.of(own, foreign, ownThumbnail, foreignThumbnail)) {
            assertStatus(key, StorageAclStatus.PENDING);
        }
    }

    @ParameterizedTest(name = "{0}={1}")
    @CsvSource({"originalFilename,255", "caption,300", "fileSize,1"})
    @DisplayName("AC-7（回帰の守り）: 上限・下限ちょうどの入力は登録できる")
    void AC07_境界ちょうどの入力は登録できる(String field, int value) throws Exception {
        String key = seedPending(admin, "PHOTO");

        data(register(album, admin, with(item(key, "PHOTO", null), field, value)), 201);

        assertStatus(key, StorageAclStatus.CLAIMED);
    }

    /** 文字列の項目は value 文字、fileSize は value そのものにする。 */
    private static Map<String, Object> with(Map<String, Object> item, String field, int value) {
        item.put(field, "fileSize".equals(field) ? (Object) value : "あ".repeat(value));
        return item;
    }

    // ═══════════════════════════ AC-3 用途違い ═══════════════════════════

    @ParameterizedTest(name = "{0} 用のキーを {1} の {2} に使う")
    @CsvSource({
            "PHOTO,VIDEO,本体", "VIDEO,PHOTO,本体", "THUMBNAIL,PHOTO,本体", "THUMBNAIL,VIDEO,本体", "PHOTO,VIDEO,サムネイル",
            "VIDEO,VIDEO,サムネイル"})
    @DisplayName("AC-3: 発行時と違う用途では登録できない（404）")
    void AC03_用途違いのキーは404(String issuedAs, String mediaType, String position) throws Exception {
        String key = seedPending(admin, issuedAs);
        Map<String, Object> item = "本体".equals(position)
                ? item(key, mediaType, null) : item(seedPending(admin, "VIDEO"), mediaType, key);

        assertError(register(album, admin, item), 404, ACL_NOT_FOUND);
        assertNothingRegistered();
        assertStatus(key, StorageAclStatus.PENDING);
    }

    // ═══════════════════════════ AC-4 再送・重複・期限切れ ═══════════════════════════

    @Test
    @DisplayName("AC-4: 登録済みのキーの再送は 409 で、枚数・容量・元の束縛は変わらない")
    void AC04_登録済みキーの再送は409() throws Exception {
        String key = seedPending(admin, "PHOTO");
        long photoId = data(register(album, admin, item(key, "PHOTO", null)), 201).path("photos").get(0).path("id").asLong();

        assertError(register(album, admin, item(key, "PHOTO", null)), 409, ACL_CLAIM_CONFLICT);

        assertThat(photoRows(album)).isEqualTo(1);
        assertThat(photoCountOf(album)).isEqualTo(1);
        assertThat(usedBytes("TEAM", teamA)).isEqualTo(SIZE);
        assertClaimed(key, BIND_PHOTO, photoId);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"本体", "サムネイル"})
    @DisplayName("AC-4: 同じ要求の中で同じキーを2回使うと 409 で、1件も登録されない")
    void AC04_同一要求内の重複は409(String position) throws Exception {
        String key = seedPending(admin, "本体".equals(position) ? "PHOTO" : "THUMBNAIL");
        List<Map<String, Object>> items = "本体".equals(position)
                ? List.of(item(key, "PHOTO", null), item(key, "PHOTO", null))
                : List.of(item(seedPending(admin, "VIDEO"), "VIDEO", key), item(seedPending(admin, "VIDEO"), "VIDEO", key));

        assertError(register(album, admin, items), 409, ACL_CLAIM_CONFLICT);
        assertNothingRegistered();
        assertStatus(key, StorageAclStatus.PENDING);
    }

    @Test
    @DisplayName("AC-4: 期限切れのキーは 409")
    void AC04_期限切れのキーは409() throws Exception {
        String key = key("photo", "jpg");
        acl(key, admin, StorageAclScopeType.TEAM, teamA, PARENT_PHOTO, album, null, null,
                StorageAclStatus.PENDING, "image/jpeg", Instant.now().minus(Duration.ofDays(2)));
        storage.put(key, image());

        assertError(register(album, admin, item(key, "PHOTO", null)), 409, ACL_CLAIM_CONFLICT);
        assertNothingRegistered();
    }

    // ═══════════════════════════ AC-5 全件巻き戻り ═══════════════════════════

    @Test
    @DisplayName("AC-5: 20件中の最後の1件が不正なら全件が巻き戻り、残り19件はそのまま登録し直せる")
    void AC05_20件中1件が不正なら全件巻き戻る() throws Exception {
        List<String> valid = new ArrayList<>();
        List<Map<String, Object>> items = new ArrayList<>();
        for (int i = 0; i < 19; i++) {
            String key = seedPending(admin, "PHOTO");
            valid.add(key);
            items.add(item(key, "PHOTO", null));
        }
        String unissued = key("photo", "jpg");
        storage.put(unissued, image());
        List<Map<String, Object>> withBad = new ArrayList<>(items);
        withBad.add(item(unissued, "PHOTO", null));

        assertError(register(album, admin, withBad), 404, ACL_NOT_FOUND);

        assertNothingRegistered();
        for (String key : valid) {
            assertStatus(key, StorageAclStatus.PENDING);
        }
        awaitAsyncIdle();
        assertThat(storage.uploads).as("巻き戻った写真のサムネイルを作らない").isEmpty();

        assertThat(data(register(album, admin, items), 201).path("uploadedCount").asInt()).isEqualTo(19);
    }

    // ═══════════════════════════ AC-6 実体の存在確認 ═══════════════════════════

    @ParameterizedTest(name = "{0} の実体が無い")
    @ValueSource(strings = {"PHOTO", "VIDEO", "THUMBNAIL"})
    @DisplayName("AC-6: 実体が無ければ断って台帳は未使用のまま、アップロード後に同じキーで登録できる")
    void AC06_実体が無ければ断りアップロード後に再試行できる(String missing) throws Exception {
        String target = seedPending(admin, missing);
        storage.objects.remove(target);
        Map<String, Object> item = "THUMBNAIL".equals(missing)
                ? item(seedPending(admin, "VIDEO"), "VIDEO", target) : item(target, missing, null);

        assertError(register(album, admin, item), 400, MEDIA_NOT_FOUND);
        assertNothingRegistered();
        assertStatus(target, StorageAclStatus.PENDING);

        storage.put(target, image());
        data(register(album, admin, item), 201);
        assertStatus(target, StorageAclStatus.CLAIMED);
    }

    // ═══════════════════════════ AC-7 入力検証と contentType ═══════════════════════════

    @ParameterizedTest(name = "mediaType={0}")
    @ValueSource(strings = {"AUDIO", "THUMBNAIL", "photo", ""})
    @DisplayName("AC-7: 登録時の不正な種別は 400（500 にしない）で何も残らない")
    void AC07_登録時の不正な種別は400(String mediaType) throws Exception {
        String key = seedPending(admin, "PHOTO");

        assertThat(register(album, admin, item(key, mediaType, null)).getResponse().getStatus()).isEqualTo(400);
        assertNothingRegistered();
        assertStatus(key, StorageAclStatus.PENDING);
    }

    @ParameterizedTest(name = "種別の省略={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("AC-7: 写真に thumbnailR2Key を付けると 400（種別を省略した写真も同じ）")
    void AC07_写真へのサムネイル指定は400(boolean omitMediaType) throws Exception {
        String key = seedPending(admin, "PHOTO");
        String thumbnail = seedPending(admin, "THUMBNAIL");

        MvcResult result = register(album, admin, item(key, omitMediaType ? null : "PHOTO", thumbnail));

        assertThat(result.getResponse().getStatus()).isEqualTo(400);
        assertNothingRegistered();
        assertStatus(key, StorageAclStatus.PENDING);
        assertStatus(thumbnail, StorageAclStatus.PENDING);
    }

    @Test
    @DisplayName("AC-7: 保存する contentType は要求の値ではなく発行時に台帳へ記録した値")
    void AC07_contentTypeは台帳の値を保存する() throws Exception {
        String key = seedPending(admin, "PHOTO");
        Map<String, Object> item = item(key, "PHOTO", null);
        item.put("contentType", "text/html");

        long photoId = data(register(album, admin, item), 201).path("photos").get(0).path("id").asLong();

        assertThat(jdbc.queryForObject("SELECT content_type FROM photos WHERE id = ?", String.class, photoId))
                .isEqualTo("image/jpeg");
    }

    @ParameterizedTest(name = "{0} に {1}")
    @CsvSource({
            "AUDIO,audio/mpeg", "THUMBNAIL,video/mp4", "THUMBNAIL,text/html", "PHOTO,video/mp4", "VIDEO,image/jpeg"})
    @DisplayName("AC-7（回帰の守り）: 発行時の不正な種別・種別に合わない型は 400 で台帳を作らない")
    void AC07_発行時の不正な種別と型は400(String mediaType, String contentType) throws Exception {
        assertThat(issue(album, admin, mediaType, contentType).getResponse().getStatus()).isEqualTo(400);
        assertThat(aclRowsOwnedBy(admin)).isZero();
        assertThat(storage.signedUploads).isEmpty();
    }

    // ═══════════════════════════ AC-8 ダウンロードと ZIP ═══════════════════════════

    /** 写真の行が指すキーと台帳が食い違う状態。 */
    enum BrokenLedger { NO_ACL, PENDING, REVOKED, OTHER_PHOTO, OTHER_ALBUM, OTHER_SCOPE, OTHER_USAGE, CASE_DIFFERENT }

    @ParameterizedTest(name = "{0}")
    @EnumSource(BrokenLedger.class)
    @DisplayName("AC-8: 登録済みの写真でも、台帳と一致しないキーは署名せず 404")
    void AC08_台帳と一致しないキーは署名せず404(BrokenLedger kind) throws Exception {
        PhotoEntity broken = brokenPhoto(kind);

        MvcResult result = perform(get("/api/v1/gallery/photos/{id}/download", broken.getId()), member);

        assertError(result, 404, ACL_NOT_FOUND);
        assertThat(storage.signedDownloads).isEmpty();
    }

    @Test
    @DisplayName("AC-8（回帰の守り）: 台帳と一致する写真は、投稿者以外のメンバーにも署名 URL を返す")
    void AC08_台帳と一致する写真は投稿者以外にも署名する() throws Exception {
        PhotoEntity photo = validPhoto(album, admin, "jpg");

        JsonNode data = data(perform(get("/api/v1/gallery/photos/{id}/download", photo.getId()), member), 200);

        assertThat(data.path("downloadUrl").asText()).isEqualTo(URL_PREFIX + photo.getR2Key());
    }

    @ParameterizedTest(name = "写真を指定={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("AC-8: ZIP は一致しないキーの写真を読まずに除き、件数は実際に入れた数（動画も数えない）")
    void AC08_ZIPは不正なキーを除き実際に入れた数を返す(boolean selected) throws Exception {
        PhotoEntity first = validPhoto(album, admin, "jpg");
        PhotoEntity noAcl = brokenPhoto(BrokenLedger.NO_ACL);
        PhotoEntity otherPhoto = brokenPhoto(BrokenLedger.OTHER_ALBUM);
        PhotoEntity video = validVideo(album, admin);
        PhotoEntity last = validPhoto(album, member, "jpg");
        MockHttpServletRequestBuilder request = get("/api/v1/gallery/albums/{id}/download", album);
        if (selected) {
            for (PhotoEntity photo : List.of(first, noAcl, otherPhoto, video, last)) {
                request.param("photoIds", photo.getId().toString());
            }
        }

        JsonNode data = data(perform(request, member), 200);

        assertThat(storage.downloads).containsExactlyInAnyOrder(first.getR2Key(), last.getR2Key());
        assertThat(zipEntryContents(data)).hasSize(2)
                .allSatisfy(content -> assertThat(content).isIn(storage.objects.get(first.getR2Key()),
                        storage.objects.get(last.getR2Key())));
        assertThat(data.path("photoCount").asInt()).isEqualTo(2);
        assertThat(storage.signedDownloads).noneMatch(key -> key.startsWith("gallery/"));
    }

    @Test
    @DisplayName("AC-8: ZIP の台帳照合は写真数に比例しない（2枚でも12枚でも同じクエリ数で、必ず台帳を引く）")
    void AC08_ZIPの照合クエリ数は写真数に比例しない() throws Exception {
        Long small = album(teamA, null, false);
        Long large = album(teamA, null, false);
        for (int i = 0; i < 2; i++) {
            validPhoto(small, admin, "jpg");
        }
        for (int i = 0; i < 12; i++) {
            validPhoto(large, admin, "jpg");
        }
        // 初回だけの読み込み（キャッシュ等）を差から除く
        data(perform(get("/api/v1/gallery/albums/{id}/download", small), admin), 200);

        List<String> smallSql = statementsOf(small, 2);
        List<String> largeSql = statementsOf(large, 12);

        assertThat(aclQueries(smallSql)).as("台帳を照合している").isPositive();
        assertThat(aclQueries(largeSql)).as("台帳の照会数").isEqualTo(aclQueries(smallSql));
        assertThat(largeSql).as("全クエリ数").hasSameSizeAs(smallSql);
    }

    // ═══════════════════════════ AC-9・AC-10 削除 ═══════════════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = BrokenLedger.class, names = {"NO_ACL", "OTHER_PHOTO", "OTHER_ALBUM", "OTHER_SCOPE", "CASE_DIFFERENT"})
    @DisplayName("AC-9: 台帳と一致しないキーの写真を消すと DB の行だけ消え、実体・サムネイル・台帳は触らない")
    void AC09_不正なキーの写真の削除は行だけ消える(BrokenLedger kind) throws Exception {
        PhotoEntity broken = brokenPhoto(kind);
        String foreignThumbnail = key("thumbnails/x", "jpg");
        storage.put(foreignThumbnail, image());
        jdbc.update("UPDATE photos SET thumbnail_r2_key = ? WHERE id = ?", foreignThumbnail, broken.getId());
        int photosBefore = photoCountOf(album);
        List<String> claimedBefore = claimedKeys();

        assertThat(perform(delete("/api/v1/gallery/photos/{id}", broken.getId()), admin).getResponse().getStatus())
                .isEqualTo(204);

        awaitAsyncIdle();
        assertThat(photos.existsById(broken.getId())).isFalse();
        assertThat(photoCountOf(album)).isEqualTo(photosBefore - 1);
        assertThat(storage.deletes).as("実体の削除が起きない").isEmpty();
        assertThat(storage.objects).containsKeys(broken.getR2Key(), foreignThumbnail);
        assertThat(claimedKeys()).as("他の写真の台帳を失効させない").isEqualTo(claimedBefore);
    }

    @Test
    @DisplayName("AC-9: 本体が正規でもサムネイルのキーが不正なら、サムネイルの実体は消さない")
    void AC09_本体だけ正規なら不正なサムネイルの実体は消さない() throws Exception {
        PhotoEntity victim = validVideo(album, member);
        PhotoEntity photo = validPhoto(album, admin, "jpg");
        jdbc.update("UPDATE photos SET thumbnail_r2_key = ? WHERE id = ?", victim.getThumbnailR2Key(), photo.getId());

        assertThat(perform(delete("/api/v1/gallery/photos/{id}", photo.getId()), admin).getResponse().getStatus())
                .isEqualTo(204);

        awaitAsyncIdle();
        assertThat(storage.deletes).containsExactly(photo.getR2Key());
        assertStatus(photo.getR2Key(), StorageAclStatus.REVOKED);
        assertStatus(victim.getThumbnailR2Key(), StorageAclStatus.CLAIMED);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"PHOTO", "VIDEO"})
    @DisplayName("AC-10: 正規の写真・動画を投稿者以外の管理者が消すと、本体とサムネイルの両方の実体が消え、台帳が失効する")
    void AC10_投稿者以外の管理者の削除で本体とサムネイルが消える(String type) throws Exception {
        PhotoEntity photo = "VIDEO".equals(type) ? validVideo(album, member) : validPhoto(album, member, "jpg");
        String thumbnail = photo.getThumbnailR2Key() != null ? photo.getThumbnailR2Key() : attachThumbnail(photo, member);

        assertThat(perform(delete("/api/v1/gallery/photos/{id}", photo.getId()), secondAdmin).getResponse().getStatus())
                .isEqualTo(204);

        awaitAsyncIdle();
        assertThat(photos.existsById(photo.getId())).isFalse();
        assertThat(storage.deletes).containsExactlyInAnyOrder(photo.getR2Key(), thumbnail);
        assertThat(storage.objects).doesNotContainKeys(photo.getR2Key(), thumbnail);
        assertStatus(photo.getR2Key(), StorageAclStatus.REVOKED);
        assertStatus(thumbnail, StorageAclStatus.REVOKED);
    }

    // ═══════════════════════════ AC-11 サムネイルの生成・再生成 ═══════════════════════════

    @ParameterizedTest(name = "原本 .{0}")
    @ValueSource(strings = {"jpg", "webp"})
    @DisplayName("AC-11: 登録後の自動生成で原本のバイト列は変わらず、サムネイルは thumbnails/ の下の別キーで写真へ束縛される")
    void AC11_自動生成は原本を変えず別キーへ書く(String extension) throws Exception {
        // 中身は JPEG。生成側が読める画像にして「原本と同じキーへ書かないか」だけを観測する（.webp の読み取り可否に依らない）。
        String key = key("photo", extension);
        pending(key, admin, StorageAclScopeType.TEAM, teamA, PARENT_PHOTO, album, "webp".equals(extension) ? "image/webp" : "image/jpeg");
        byte[] original = image();
        storage.put(key, original);

        long photoId = data(register(album, admin, item(key, "PHOTO", null)), 201).path("photos").get(0).path("id").asLong();
        await().atMost(Duration.ofSeconds(20)).until(() -> thumbnailKeyOf(photoId) != null);
        awaitAsyncIdle();

        assertThat(storage.uploads).as("原本へ書き込まない").doesNotContain(key);
        assertThat(storage.objects.get(key)).as("原本のバイト列").isEqualTo(original);
        assertGeneratedThumbnail(photoId, admin);
    }

    @ParameterizedTest(name = "原本 .{0}")
    @ValueSource(strings = {"jpg", "webp"})
    @DisplayName("AC-11: 再生成は新しい別キーへ書いて旧サムネイルを失効・削除し、原本は変えない（投稿者が NULL でも台帳の所有者を引き継ぐ）")
    void AC11_再生成は原本を変えず旧サムネイルだけを片付ける(String extension) throws Exception {
        PhotoEntity photo = validPhoto(album, admin, extension);
        String oldThumbnail = attachThumbnail(photo, admin);
        jdbc.update("UPDATE photos SET uploaded_by = NULL WHERE id = ?", photo.getId());
        byte[] original = storage.objects.get(photo.getR2Key());

        regenerate();

        assertThat(storage.uploads).hasSize(1).doesNotContain(photo.getR2Key(), oldThumbnail);
        assertThat(storage.objects.get(photo.getR2Key())).as("原本のバイト列").isEqualTo(original);
        assertThat(thumbnailKeyOf(photo.getId())).isNotEqualTo(oldThumbnail);
        assertGeneratedThumbnail(photo.getId(), admin);
        assertThat(storage.deletes).as("旧サムネイルの実体だけを消す").containsExactly(oldThumbnail);
        assertStatus(oldThumbnail, StorageAclStatus.REVOKED);
        assertStatus(photo.getR2Key(), StorageAclStatus.CLAIMED);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = BrokenLedger.class, names = {"NO_ACL", "OTHER_PHOTO", "OTHER_ALBUM", "OTHER_SCOPE", "CASE_DIFFERENT"})
    @DisplayName("AC-11: 台帳と一致しないキーは、自動生成でも再生成でも読まず・書かず・消さない")
    void AC11_不正なキーは読まず書かない(BrokenLedger kind) {
        PhotoEntity broken = brokenPhoto(kind);
        jdbc.update("DELETE FROM photos WHERE album_id = ? AND id <> ?", album, broken.getId());

        publishInTransaction(new PhotoUploadEvent(List.of(broken.getId())));
        awaitAsyncIdle();
        assertThat(storage.downloads).as("自動生成で読まない").isEmpty();
        assertThat(storage.uploads).as("自動生成で書かない").isEmpty();

        regenerate();
        assertThat(storage.downloads).as("再生成で読まない").isEmpty();
        assertThat(storage.uploads).as("再生成で書かない").isEmpty();
        assertThat(storage.deletes).isEmpty();
        assertThat(thumbnailKeyOf(broken.getId())).isNull();
    }

    @ParameterizedTest(name = "再生成={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("AC-11: サムネイルを書いた後に DB の確定が失敗したら、新しい実体を消して原本と旧サムネイルを残す")
    void AC11_DBの確定に失敗したら新しい実体を消す(boolean regenerate) {
        PhotoEntity photo = validPhoto(album, admin, "jpg");
        String oldThumbnail = regenerate ? attachThumbnail(photo, admin) : null;
        // 書き込み直後に同じキーの台帳を別人名義で先に入れ、台帳の登録（一意キー）を失敗させる。
        storage.afterUpload = key -> pending(key, member, StorageAclScopeType.TEAM, teamA, "OTHER_FEATURE", album, "image/jpeg");

        if (regenerate) {
            regenerate();
        } else {
            publishInTransaction(new PhotoUploadEvent(List.of(photo.getId())));
            awaitAsyncIdle();
        }

        assertThat(storage.uploads).as("前提: 新しい実体を書いた").hasSize(1);
        assertThat(storage.objects).doesNotContainKey(storage.uploads.get(0)).containsKey(photo.getR2Key());
        assertThat(thumbnailKeyOf(photo.getId())).isEqualTo(oldThumbnail);
        if (regenerate) {
            assertThat(storage.objects).containsKey(oldThumbnail);
            assertStatus(oldThumbnail, StorageAclStatus.CLAIMED);
        }
    }

    @Test
    @DisplayName("AC-11: 再生成ジョブの処理件数は実際に作った件数だけ（動画・台帳と一致しない写真・画像でないものは数えない）")
    void AC11_再生成の処理件数は作った件数だけ() {
        PhotoEntity made = validPhoto(album, admin, "jpg");
        validVideo(album, admin);
        brokenPhoto(BrokenLedger.NO_ACL);
        PhotoEntity notImage = validPhoto(album, admin, "jpg");
        storage.put(notImage.getR2Key(), new byte[] {1, 2, 3});

        regenerate();

        assertThat(storage.uploads).hasSize(1);
        assertThat(thumbnailKeyOf(made.getId())).isEqualTo(storage.uploads.get(0));
        assertThat(jdbc.queryForObject("SELECT processed_count FROM batch_job_logs WHERE job_name = ?", Integer.class,
                "regenerate-thumbnails:" + jobIds.get(0))).isEqualTo(1);
    }

    // ═══════════════════════════ 削除・生成・編集の重なり（AC-10・AC-11） ═══════════════════════════
    // 順序は時間でなく行ロックで作る。検体の行を別の取引で押さえ、各処理がその行（または直列化のための写真の行）を
    // 待っていることを performance_schema で確かめてから放す。

    @Test
    @DisplayName("AC-10: 削除が写真を読んだ後にサムネイルの生成が重なっても、実体も有効な台帳も残らない")
    void AC10_削除の途中に生成が重なっても何も残らない() throws Exception {
        PhotoEntity photo = validPhoto(album, admin, "jpg");
        String oldThumbnail = attachThumbnail(photo, admin);

        whileLocked("SELECT id FROM storage_acls WHERE file_key = ? FOR UPDATE", photo.getR2Key(), pool -> {
            Future<Integer> deletion = pool.submit(() -> deleteStatus(photo.getId()));
            awaitRowLockWaiters(1);
            Future<?> generation = pool.submit(() -> generateQuietly(photo.getId()));
            awaitRowLockWaitersOrDone(2, generation);
            return List.of(deletion, generation);
        });

        assertNothingLeftOf(photo, oldThumbnail);
    }

    @Test
    @DisplayName("AC-10: 生成の確定中に削除が重なっても、確定した新しいサムネイルまで消える")
    void AC10_生成の確定中に削除が重なっても何も残らない() throws Exception {
        PhotoEntity photo = validPhoto(album, admin, "jpg");
        String oldThumbnail = attachThumbnail(photo, admin);

        whileLocked("SELECT id FROM storage_acls WHERE file_key = ? FOR UPDATE", oldThumbnail, pool -> {
            Future<?> generation = pool.submit(() -> generateQuietly(photo.getId()));
            awaitRowLockWaiters(1);
            Future<Integer> deletion = pool.submit(() -> deleteStatus(photo.getId()));
            awaitRowLockWaiters(2);
            return List.of(generation, deletion);
        });

        assertNothingLeftOf(photo, oldThumbnail);
    }

    @ParameterizedTest(name = "旧サムネイルあり={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("AC-11: 同じ写真の生成が2つ重なっても、残るサムネイルの実体と有効な台帳は1つだけ")
    void AC11_同じ写真の生成が重なっても残るサムネイルは1つ(boolean hasOld) throws Exception {
        PhotoEntity photo = validPhoto(album, admin, "jpg");
        if (hasOld) {
            attachThumbnail(photo, admin);
        }

        whileLocked("SELECT id FROM photos WHERE id = ? FOR UPDATE", photo.getId(), pool -> {
            Future<?> first = pool.submit(() -> generateQuietly(photo.getId()));
            awaitRowLockWaiters(1);
            Future<?> second = pool.submit(() -> generateQuietly(photo.getId()));
            awaitRowLockWaiters(2);
            return List.of(first, second);
        });

        assertThat(storage.uploads).as("前提: 2つとも書いた").hasSize(2);
        assertOnlyCurrentThumbnailRemains(photo);
    }

    @Test
    @DisplayName("AC-11: 生成と写真の編集が重なっても、編集は新しいサムネイルを古いキーへ戻さず、生成は編集を消さない")
    void AC11_生成と編集が重なっても互いの変更を消さない() throws Exception {
        PhotoEntity photo = validPhoto(album, admin, "jpg");
        attachThumbnail(photo, admin);

        whileLocked("SELECT id FROM photos WHERE id = ? FOR UPDATE", photo.getId(), pool -> {
            Future<?> generation = pool.submit(() -> generateQuietly(photo.getId()));
            awaitRowLockWaiters(1);
            Future<Integer> edit = pool.submit(() -> perform(
                    put("/api/v1/gallery/photos/{id}", photo.getId()).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"caption\":\"編集後\"}"), admin).getResponse().getStatus());
            awaitRowLockWaiters(2);
            return List.of(generation, edit);
        });

        assertOnlyCurrentThumbnailRemains(photo);
        assertThat(jdbc.queryForObject("SELECT caption FROM photos WHERE id = ?", String.class, photo.getId()))
                .isEqualTo("編集後");
    }

    // ═══════════════════════════ 同じアルバムへの同時の操作（AC-4・AC-5・AC-10） ═══════════════════════════
    // どの処理もアルバムの行を待つところまで進めてから放すので、必ず重なる。

    private static final String LOCK_ALBUM = "SELECT id FROM photo_albums WHERE id = ? FOR UPDATE";

    @Test
    @DisplayName("AC-4: 同じキーを同時に2本登録すると 201 と 409 になり、写真・枚数・容量は1件分")
    void AC04_同じキーの同時登録は片方だけ通り負けた側は409() throws Exception {
        String key = seedPending(admin, "PHOTO");

        List<MvcResult> results = registerConcurrently(key, key);

        assertThat(results).extracting(result -> result.getResponse().getStatus()).containsExactlyInAnyOrder(201, 409);
        for (MvcResult result : results) {
            if (result.getResponse().getStatus() == 409) {
                assertError(result, 409, ACL_CLAIM_CONFLICT);
            }
        }
        assertRegistered(1);
        assertStatus(key, StorageAclStatus.CLAIMED);
    }

    @Test
    @DisplayName("AC-1: 別々のキーを同じアルバムへ同時に登録すると両方 201 で、枚数・容量は2件分")
    void AC01_別々のキーの同時登録は両方通る() throws Exception {
        List<MvcResult> results = registerConcurrently(seedPending(admin, "PHOTO"), seedPending(admin, "PHOTO"));

        assertThat(results).extracting(result -> result.getResponse().getStatus()).containsExactly(201, 201);
        assertRegistered(2);
    }

    @Test
    @DisplayName("AC-10: 同じアルバムの別々の写真を同時に消しても、枚数の減算が失われない")
    void AC10_別々の写真の同時削除で枚数の減算が失われない() throws Exception {
        PhotoEntity first = validPhoto(album, admin, "jpg");
        PhotoEntity second = validPhoto(album, admin, "jpg");

        whileLocked(LOCK_ALBUM, album, pool -> {
            Future<Integer> one = pool.submit(() -> deleteStatus(first.getId()));
            awaitRowLockWaiters(1);
            Future<Integer> two = pool.submit(() -> deleteStatus(second.getId()));
            awaitRowLockWaiters(2);
            return List.of(one, two);
        });

        assertThat(photoRows(album)).isZero();
        assertThat(photoCountOf(album)).isZero();
    }

    @ParameterizedTest(name = "削除が先={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("AC-10: 登録と削除が同じアルバムで重なっても、両方通り枚数が合う")
    void AC10_登録と削除が重なっても枚数が合う(boolean deleteFirst) throws Exception {
        PhotoEntity existing = validPhoto(album, admin, "jpg");
        String key = seedPending(admin, "PHOTO");
        Callable<Integer> deletion = () -> deleteStatus(existing.getId());
        Callable<Integer> registration = () -> register(album, admin, item(key, "PHOTO", null)).getResponse().getStatus();

        whileLocked(LOCK_ALBUM, album, pool -> {
            Future<Integer> one = pool.submit(deleteFirst ? deletion : registration);
            awaitRowLockWaiters(1);
            Future<Integer> two = pool.submit(deleteFirst ? registration : deletion);
            awaitRowLockWaiters(2);
            return List.of(one, two);
        });

        assertThat(photoRows(album)).isEqualTo(1);
        assertThat(photoCountOf(album)).isEqualTo(1);
    }

    @ParameterizedTest(name = "編集が先={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("AC-5: アルバムの編集と登録が重なっても、編集が枚数を古い値へ戻さない")
    void AC05_アルバムの編集は枚数を戻さない(boolean editFirst) throws Exception {
        String key = seedPending(admin, "PHOTO");
        Callable<Integer> edit = () -> editAlbum(null).getResponse().getStatus();
        Callable<Integer> registration = () -> register(album, admin, item(key, "PHOTO", null)).getResponse().getStatus();

        whileLocked(LOCK_ALBUM, album, pool -> {
            Future<Integer> one = pool.submit(editFirst ? edit : registration);
            awaitRowLockWaiters(1);
            Future<Integer> two = pool.submit(editFirst ? registration : edit);
            awaitRowLockWaiters(2);
            return List.of(one, two);
        });

        assertRegistered(1);
        assertThat(jdbc.queryForObject("SELECT title FROM photo_albums WHERE id = ?", String.class, album)).isEqualTo("編集後");
    }

    @Test
    @DisplayName("AC-10: 表紙への設定と、その写真の削除が重なっても、デッドロックにならない")
    void AC10_表紙の設定と写真の削除が重なってもデッドロックにならない() throws Exception {
        PhotoEntity photo = validPhoto(album, admin, "jpg");
        PhotoEntity other = validPhoto(album, admin, "jpg");
        List<Future<MvcResult>> edits = new ArrayList<>();

        whileLocked("SELECT id FROM storage_acls WHERE file_key = ? FOR UPDATE", photo.getR2Key(), pool -> {
            Future<Integer> deletion = pool.submit(() -> deleteStatus(photo.getId()));
            awaitRowLockWaiters(1);
            edits.add(pool.submit(() -> editAlbum(photo.getId())));
            awaitRowLockWaiters(2);
            return List.of(deletion, edits.get(0));
        });

        assertThat(photos.existsById(photo.getId())).isFalse();
        assertThat(photos.existsById(other.getId())).isTrue();
        assertThat(photoCountOf(album)).isEqualTo(1);
        assertThat(edits.get(0).get().getResolvedException())
                .isNotInstanceOf(PessimisticLockingFailureException.class);
    }

    @Test
    @DisplayName("AC-1: 同じチームの別々のアルバムへ複数枚を同時に登録しても、両方 201 で容量は全件分")
    void AC01_同じチームの別アルバムへの同時登録は両方通る() throws Exception {
        List<Callable<Integer>> registrations = new ArrayList<>();
        for (int a = 0; a < 2; a++) {
            Long target = album(teamA, null, true);
            List<Map<String, Object>> items = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                String key = key("photo", "jpg");
                pending(key, admin, StorageAclScopeType.TEAM, teamA, PARENT_PHOTO, target, "image/jpeg");
                storage.put(key, image());
                items.add(item(key, "PHOTO", null));
            }
            registrations.add(() -> register(target, admin, items).getResponse().getStatus());
        }

        whileLocked("SELECT id FROM storage_subscriptions WHERE scope_type = 'TEAM' AND scope_id = ? FOR UPDATE", teamA, pool -> {
            Future<Integer> one = pool.submit(registrations.get(0));
            awaitRowLockWaiters(1);
            Future<Integer> two = pool.submit(registrations.get(1));
            awaitRowLockWaiters(2);
            return List.of(one, two);
        });

        assertThat(usedBytes("TEAM", teamA)).isEqualTo(6 * SIZE);
    }

    private MvcResult editAlbum(Long coverPhotoId) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("title", "編集後");
        body.put("coverPhotoId", coverPhotoId);
        return perform(put("/api/v1/gallery/albums/{id}", album).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)), admin);
    }

    private List<MvcResult> registerConcurrently(String firstKey, String secondKey) throws Exception {
        List<Future<MvcResult>> started = new ArrayList<>();
        whileLocked(LOCK_ALBUM, album, pool -> {
            started.add(pool.submit(() -> register(album, admin, item(firstKey, "PHOTO", null))));
            started.add(pool.submit(() -> register(album, admin, item(secondKey, "PHOTO", null))));
            awaitRowLockWaiters(2);
            return List.copyOf(started);
        });
        return List.of(started.get(0).get(), started.get(1).get());
    }

    private void assertRegistered(int count) {
        assertThat(photoRows(album)).as("写真の行").isEqualTo(count);
        assertThat(photoCountOf(album)).as("アルバムの枚数").isEqualTo(count);
        assertThat(usedBytes("TEAM", teamA)).as("使用容量").isEqualTo(count * SIZE);
    }

    /** 行を1つ押さえた取引の中で処理を始め、取引を終えて行を放してから、始めた処理がすべて終わるのを待つ。 */
    private void whileLocked(String lockSql, Object key, OverlapStarter starter) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        addProductionForeignKeys();
        try {
            List<Future<?>> started = tx.execute(status -> {
                jdbc.queryForList(lockSql, key);
                try {
                    return starter.start(pool);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            for (Future<?> future : started) {
                Object result = future.get(30, TimeUnit.SECONDS);
                if (result instanceof Integer status) {
                    assertThat(status).as("HTTP 応答").isBetween(200, 299);
                }
            }
            awaitAsyncIdle();
        } finally {
            pool.shutdownNow();
            jdbc.execute("ALTER TABLE photo_albums DROP FOREIGN KEY fk_pa_cover_photo");
            jdbc.execute("ALTER TABLE photos DROP FOREIGN KEY fk_ph_album");
        }
    }

    /**
     * 本番の migration（V6.021・V6.022）が張る外部キーを、重なりの試験の間だけ足す。試験用のスキーマはエンティティから作るため
     * 外部キーが無く、外部キーの確認が取る共有ロック（写真の INSERT がアルバムの行に、表紙の設定が写真の行に取る）が再現されない。
     * 他の試験が残した行には関わらないよう、既存の行の検査は省く。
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

    private interface OverlapStarter {
        List<Future<?>> start(ExecutorService pool) throws Exception;
    }

    private int deleteStatus(Long photoId) throws Exception {
        return perform(delete("/api/v1/gallery/photos/{id}", photoId), admin).getResponse().getStatus();
    }

    /** リスナーと同じく、1枚の失敗（生成中に写真が消えた等）は外へ出さない。 */
    private void generateQuietly(Long photoId) {
        try {
            thumbnailService.generate(photoId);
        } catch (RuntimeException expected) {
            // 結果は残った実体・台帳・写真の行で確かめる
        }
    }

    private void awaitRowLockWaiters(int expected) {
        awaitRowLockWaitersOrDone(expected, null);
    }

    private void awaitRowLockWaitersOrDone(int expected, Future<?> orDone) {
        await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(20)).until(() ->
                (orDone != null && orDone.isDone()) || jdbc.queryForObject("""
                        SELECT COUNT(DISTINCT w.REQUESTING_ENGINE_TRANSACTION_ID)
                          FROM performance_schema.data_lock_waits w
                          JOIN performance_schema.data_locks l ON l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID
                         WHERE l.OBJECT_SCHEMA = DATABASE() AND l.OBJECT_NAME IN ('photo_albums', 'photos', 'storage_acls', 'storage_subscriptions')
                        """, Integer.class) >= expected);
    }

    private void assertNothingLeftOf(PhotoEntity photo, String oldThumbnail) {
        assertThat(storage.uploads).as("前提: 新しいサムネイルを書いた").hasSize(1);
        assertThat(photos.existsById(photo.getId())).isFalse();
        assertThat(storage.objects).as("残った実体").isEmpty();
        assertThat(claimedKeys()).as("有効なまま残った台帳").isEmpty();
        assertStatus(photo.getR2Key(), StorageAclStatus.REVOKED);
        assertStatus(oldThumbnail, StorageAclStatus.REVOKED);
    }

    private void assertOnlyCurrentThumbnailRemains(PhotoEntity photo) {
        String current = thumbnailKeyOf(photo.getId());
        assertThat(storage.objects.keySet()).as("残った実体").containsExactlyInAnyOrder(photo.getR2Key(), current);
        assertThat(claimedKeys()).as("有効な台帳").containsExactlyInAnyOrder(photo.getR2Key(), current);
        assertClaimed(current, BIND_THUMBNAIL, photo.getId());
    }

    // ═══════════════════════════ AC-12 認可（回帰の守り） ═══════════════════════════

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"OUTSIDER", "TENANT_ADMIN", "SYSTEM_ADMIN"})
    @DisplayName("AC-12: 部外者・他テナントの管理者・SYSTEM_ADMIN は発行・登録・取得・ZIP・削除のすべてで、無いときと同じ 404（CMP-261230-0622）")
    void AC12_権限の無い利用者は全操作で404(String actor) throws Exception {
        Long viewer = switch (actor) {
            case "OUTSIDER" -> outsider;
            case "TENANT_ADMIN" -> tenantAdmin;
            default -> systemAdmin;
        };
        PhotoEntity photo = validPhoto(album, admin, "jpg");
        String own = seedPending(viewer, "PHOTO");

        assertError(issue(album, viewer, "PHOTO", "image/jpeg"), 404, "GALLERY_001");
        assertError(register(album, viewer, item(own, "PHOTO", null)), 404, "GALLERY_001");
        assertError(perform(get("/api/v1/gallery/photos/{id}/download", photo.getId()), viewer), 404, "GALLERY_002");
        assertError(perform(get("/api/v1/gallery/albums/{id}/download", album), viewer), 404, "GALLERY_001");
        assertError(perform(delete("/api/v1/gallery/photos/{id}", photo.getId()), viewer), 404, "GALLERY_002");

        awaitAsyncIdle();
        assertThat(photoRows(album)).isEqualTo(1);
        assertThat(aclRowsOwnedBy(viewer)).as("発行を断ったら台帳を作らない").isEqualTo(1);
        assertStatus(own, StorageAclStatus.PENDING);
        storage.assertUntouched();
    }

    @Test
    @DisplayName("AC-12（回帰の守り）: 投稿を許さないアルバムでは一般メンバーは発行・登録できず、削除は常にできない")
    void AC12_一般メンバーは許可が無ければ発行も登録も削除もできない() throws Exception {
        Long closed = album(teamA, null, false);
        PhotoEntity photo = validPhoto(album, member, "jpg");
        String own = seedPending(member, "PHOTO");

        assertError(issue(closed, member, "PHOTO", "image/jpeg"), 403, "GALLERY_007");
        assertError(register(closed, member, item(own, "PHOTO", null)), 403, "GALLERY_007");
        assertError(perform(delete("/api/v1/gallery/photos/{id}", photo.getId()), member), 403, "COMMON_002");
        assertThat(aclRowsOwnedBy(member)).isEqualTo(2);
        storage.assertUntouched();
    }

    @Test
    @DisplayName("AC-12（回帰の守り）: ダウンロードを許さないアルバムでは管理者も署名 URL を受け取れない")
    void AC12_ダウンロード不許可のアルバムは署名しない() throws Exception {
        PhotoEntity photo = validPhoto(album, admin, "jpg");
        jdbc.update("UPDATE photo_albums SET allow_download = FALSE WHERE id = ?", album);

        assertError(perform(get("/api/v1/gallery/photos/{id}/download", photo.getId()), admin), 403, "GALLERY_004");
        assertError(perform(get("/api/v1/gallery/albums/{id}/download", album), admin), 403, "GALLERY_004");
        storage.assertUntouched();
    }

    @Test
    @DisplayName("AC-12（回帰の守り）: 未認証は全操作で 401")
    void AC12_未認証は401() throws Exception {
        PhotoEntity photo = validPhoto(album, admin, "jpg");
        String body = json.writeValueAsString(Map.of("mediaType", "PHOTO", "contentType", "image/jpeg", "fileSize", SIZE));
        for (MockHttpServletRequestBuilder request : List.of(
                post("/api/v1/gallery/albums/{id}/media/upload-url", album).contentType(MediaType.APPLICATION_JSON).content(body),
                post("/api/v1/gallery/albums/{id}/photos", album).contentType(MediaType.APPLICATION_JSON).content("{\"photos\":[]}"),
                get("/api/v1/gallery/photos/{id}/download", photo.getId()),
                get("/api/v1/gallery/albums/{id}/download", album),
                delete("/api/v1/gallery/photos/{id}", photo.getId()))) {
            MvcResult result = mvc.perform(request).andReturn();
            assertThat(result.getResponse().getStatus()).as(result.getRequest().getRequestURI()).isEqualTo(401);
        }
        storage.assertUntouched();
    }

    // ═══════════════════════════ 操作 ═══════════════════════════

    private MvcResult perform(MockHttpServletRequestBuilder request, Long userId) throws Exception {
        return mvc.perform(request.with(userId.equals(systemAdmin)
                ? user(userId.toString()).roles("SYSTEM_ADMIN") : user(userId.toString()))).andReturn();
    }

    private MvcResult issue(Long albumId, Long userId, String mediaType, String contentType) throws Exception {
        return perform(post("/api/v1/gallery/albums/{id}/media/upload-url", albumId).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("mediaType", mediaType, "contentType", contentType, "fileSize", SIZE))),
                userId);
    }

    /** 発行 API でキーを受け取り、そのキーへアップロードした状態にする。 */
    private String issueAndPut(Long albumId, Long userId, String mediaType, String contentType) throws Exception {
        String key = data(issue(albumId, userId, mediaType, contentType), 200).path("fileKey").asText();
        storage.put(key, image());
        return key;
    }

    @SafeVarargs
    private MvcResult register(Long albumId, Long userId, Map<String, Object>... items) throws Exception {
        return register(albumId, userId, Arrays.asList(items));
    }

    private MvcResult register(Long albumId, Long userId, List<Map<String, Object>> items) throws Exception {
        return perform(post("/api/v1/gallery/albums/{id}/photos", albumId).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("photos", items))), userId);
    }

    private Map<String, Object> item(String key, String mediaType, String thumbnailKey) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("r2Key", key);
        item.put("originalFilename", "検体.jpg");
        item.put("fileSize", SIZE);
        item.put("contentType", "VIDEO".equals(mediaType) ? "video/mp4" : "image/jpeg");
        if (mediaType != null) {
            item.put("mediaType", mediaType);
        }
        if (thumbnailKey != null) {
            item.put("thumbnailR2Key", thumbnailKey);
        }
        return item;
    }

    /**
     * チームAの再生成を走らせて終わるまで待つ。管理 API はトランザクションの外でイベントを発行しており、
     * AFTER_COMMIT のリスナーが発火しないため、ここではイベントをトランザクション内で発行してリスナーの振る舞いを観測する。
     */
    private void regenerate() {
        String jobId = "gpa-" + UUID.randomUUID();
        jobIds.add(jobId);
        publishInTransaction(new ThumbnailRegenerateEvent(jobId, teamA, null));
        await().atMost(Duration.ofSeconds(20)).until(() -> jdbc.queryForObject(
                "SELECT COUNT(*) FROM batch_job_logs WHERE job_name = ? AND finished_at IS NOT NULL", Integer.class,
                "regenerate-thumbnails:" + jobId) == 1);
        awaitAsyncIdle();
    }

    private void publishInTransaction(DomainEvent event) {
        tx.executeWithoutResult(status -> events.publish(event));
    }

    /** 非同期プールが空になり、続けて何も投入されない状態を待つ（「何も起きない」ことの観測にも使う）。 */
    private void awaitAsyncIdle() {
        ThreadPoolTaskExecutor pool = (ThreadPoolTaskExecutor) eventPool;
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(20)).during(Duration.ofMillis(120))
                .until(() -> pool.getActiveCount() == 0 && pool.getThreadPoolExecutor().getQueue().isEmpty());
    }

    // ═══════════════════════════ 検体 ═══════════════════════════

    private String key(String prefix, String extension) {
        return "gallery/TEAM/" + teamA + "/album-" + album + "/" + prefix + "-" + UUID.randomUUID() + "." + extension;
    }

    /** チームAの {@link #album} 用に発行済み・アップロード済みのキーを置く。 */
    private String seedPending(Long owner, String usage) {
        String key = switch (usage) {
            case "VIDEO" -> key("video", "mp4");
            case "THUMBNAIL" -> key("thumbnails/t", "jpg");
            default -> key("photo", "jpg");
        };
        pending(key, owner, StorageAclScopeType.TEAM, teamA, parentType(usage), album,
                "VIDEO".equals(usage) ? "video/mp4" : "image/jpeg");
        storage.put(key, image());
        return key;
    }

    private static String parentType(String usage) {
        return switch (usage) {
            case "VIDEO" -> PARENT_VIDEO;
            case "THUMBNAIL" -> PARENT_THUMBNAIL;
            default -> PARENT_PHOTO;
        };
    }

    private String foreignKey(ForeignKey kind) {
        String key = key("photo", "jpg");
        switch (kind) {
            case OTHER_OWNER -> pending(key, member, StorageAclScopeType.TEAM, teamA, PARENT_PHOTO, album, "image/jpeg");
            case OTHER_ALBUM -> pending(key, admin, StorageAclScopeType.TEAM, teamA, PARENT_PHOTO, album(teamA, null, true), "image/jpeg");
            case OTHER_TEAM -> pending(key, admin, StorageAclScopeType.TEAM, teamB, PARENT_PHOTO, album, "image/jpeg");
            // 組織IDではなくチームAと同じ数値の組織にして、種別まで見ているかを確かめる
            case OTHER_ORGANIZATION -> pending(key, admin, StorageAclScopeType.ORGANIZATION, teamA, PARENT_PHOTO, album, "image/jpeg");
            case OTHER_FEATURE -> pending(key, admin, StorageAclScopeType.TEAM, teamA, "BULLETIN_THREAD", album, "image/jpeg");
            case CASE_DIFFERENT -> pending(key, admin, StorageAclScopeType.TEAM, teamA, PARENT_PHOTO, album, "image/jpeg");
            case UNISSUED -> { }
        }
        return key;
    }

    /** 台帳・写真の行・実体が一致した写真。 */
    private PhotoEntity validPhoto(Long albumId, Long owner, String extension) {
        String key = "gallery/TEAM/" + teamA + "/album-" + albumId + "/photo-" + UUID.randomUUID() + "." + extension;
        PhotoEntity photo = photoRow(albumId, key, null, GalleryMediaType.PHOTO, owner);
        claimed(key, owner, teamA, PARENT_PHOTO, albumId, BIND_PHOTO, photo.getId(), StorageAclStatus.CLAIMED);
        return photo;
    }

    private PhotoEntity validVideo(Long albumId, Long owner) {
        String key = key("video", "mp4");
        String thumbnail = key("thumbnails/t", "jpg");
        PhotoEntity video = photoRow(albumId, key, thumbnail, GalleryMediaType.VIDEO, owner);
        claimed(key, owner, teamA, PARENT_VIDEO, albumId, BIND_PHOTO, video.getId(), StorageAclStatus.CLAIMED);
        claimed(thumbnail, owner, teamA, PARENT_THUMBNAIL, albumId, BIND_THUMBNAIL, video.getId(), StorageAclStatus.CLAIMED);
        return video;
    }

    private String attachThumbnail(PhotoEntity photo, Long owner) {
        String key = key("thumbnails/t", "jpg");
        storage.put(key, image());
        claimed(key, owner, teamA, PARENT_THUMBNAIL, photo.getAlbumId(), BIND_THUMBNAIL, photo.getId(), StorageAclStatus.CLAIMED);
        jdbc.update("UPDATE photos SET thumbnail_r2_key = ? WHERE id = ?", key, photo.getId());
        return key;
    }

    /** 写真の行はあるが、そのキーの台帳がこの写真のものではない状態。実体は必ず置く。 */
    private PhotoEntity brokenPhoto(BrokenLedger kind) {
        if (kind == BrokenLedger.OTHER_PHOTO) {
            // 他の写真の正規のキーをそのまま指す（乗っ取り）
            PhotoEntity victim = validPhoto(album, member, "jpg");
            return photoRow(album, victim.getR2Key(), null, GalleryMediaType.PHOTO, admin);
        }
        if (kind == BrokenLedger.CASE_DIFFERENT) {
            String key = key("photo", "jpg");
            PhotoEntity photo = photoRow(album, key.toUpperCase(Locale.ROOT), null, GalleryMediaType.PHOTO, admin);
            claimed(key, admin, teamA, PARENT_PHOTO, album, BIND_PHOTO, photo.getId(), StorageAclStatus.CLAIMED);
            return photo;
        }
        PhotoEntity photo = photoRow(album, key("photo", "jpg"), null, GalleryMediaType.PHOTO, admin);
        String key = photo.getR2Key();
        Long id = photo.getId();
        switch (kind) {
            case PENDING -> pending(key, admin, StorageAclScopeType.TEAM, teamA, PARENT_PHOTO, album, "image/jpeg");
            case REVOKED -> claimed(key, admin, teamA, PARENT_PHOTO, album, BIND_PHOTO, id, StorageAclStatus.REVOKED);
            case OTHER_ALBUM -> claimed(key, admin, teamA, PARENT_PHOTO, album + 1, BIND_PHOTO, id, StorageAclStatus.CLAIMED);
            case OTHER_SCOPE -> claimed(key, admin, teamB, PARENT_PHOTO, album, BIND_PHOTO, id, StorageAclStatus.CLAIMED);
            case OTHER_USAGE -> claimed(key, admin, teamA, PARENT_PHOTO, album, "BULLETIN_ATTACHMENT", id, StorageAclStatus.CLAIMED);
            default -> { }
        }
        return photo;
    }

    /** 写真の行・アルバムの枚数・実体を、登録済みと同じ形で置く。 */
    private PhotoEntity photoRow(Long albumId, String key, String thumbnail, GalleryMediaType type, Long owner) {
        storage.put(key, image());
        if (thumbnail != null) {
            storage.put(thumbnail, image());
        }
        PhotoEntity saved = photos.save(PhotoEntity.builder().albumId(albumId).r2Key(key).thumbnailR2Key(thumbnail)
                .originalFilename("検体.jpg").contentType(type == GalleryMediaType.VIDEO ? "video/mp4" : "image/jpeg")
                .fileSize(SIZE).uploadedBy(owner).mediaType(type)
                .processingStatus(GalleryProcessingStatus.READY).build());
        jdbc.update("UPDATE photo_albums SET photo_count = photo_count + 1 WHERE id = ?", albumId);
        return saved;
    }

    private void pending(String key, Long owner, StorageAclScopeType scopeType, Long scopeId, String parentType,
                         Long parentId, String contentType) {
        acl(key, owner, scopeType, scopeId, parentType, parentId, null, null, StorageAclStatus.PENDING, contentType,
                Instant.now().plus(Duration.ofDays(1)));
    }

    private void claimed(String key, Long owner, Long teamId, String parentType, Long parentId, String bindingType,
                         Long bindingId, StorageAclStatus status) {
        acl(key, owner, StorageAclScopeType.TEAM, teamId, parentType, parentId, bindingType, bindingId, status,
                "image/jpeg", Instant.now().plus(Duration.ofDays(1)));
    }

    private void acl(String key, Long owner, StorageAclScopeType scopeType, Long scopeId, String parentType, Long parentId,
                     String bindingType, Long bindingId, StorageAclStatus status, String contentType, Instant expiresAt) {
        TransactionTemplate separate = new TransactionTemplate(transactionManager);
        separate.setPropagationBehavior(TransactionTemplate.PROPAGATION_REQUIRES_NEW);
        separate.executeWithoutResult(s -> acls.save(StorageAclEntity.builder().fileKey(key).ownerId(owner)
                .scopeType(scopeType).scopeKey(String.valueOf(scopeId)).aclMode(StorageAclMode.CONTENT_BOUND)
                .contentType(contentType).parentContentReferenceType(parentType)
                .parentContentReferenceKey(String.valueOf(parentId)).attachmentBindingType(bindingType)
                .attachmentBindingKey(bindingId == null ? null : String.valueOf(bindingId)).status(status)
                .expiresAt(expiresAt).build()));
    }

    private Long album(Long teamId, Long organizationId, boolean allowMemberUpload) {
        return albums.save(PhotoAlbumEntity.builder().teamId(teamId).organizationId(organizationId)
                .title("写真台帳の検体").allowMemberUpload(allowMemberUpload).allowDownload(true).createdBy(admin).build()).getId();
    }

    private void subscribe(String scopeType, Long scopeId) {
        jdbc.update("INSERT INTO storage_subscriptions (scope_type, scope_id, plan_id, used_bytes, file_count, created_at, "
                + "updated_at) VALUES (?, ?, ?, 0, 0, NOW(), NOW())", scopeType, scopeId, planId);
    }

    private void join(Long userId, ScopeType type, Long scopeId) {
        MembershipTestHelper.insertMembership(em, userId, type, scopeId, RoleKind.MEMBER);
    }

    private Long insertUser(String label) {
        String email = "gpa-" + label + "-" + suffix + "@example.com";
        var columns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery("INSERT INTO users (email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                        + "is_searchable, handle_searchable, contact_approval_required, online_visibility, dm_receive_from, "
                        + "encryption_key_version, locale, timezone, reporting_restricted, follow_list_visibility, "
                        + "care_notification_enabled, offline_only, created_at, updated_at) "
                        + "VALUES (:email, :lookup, '写真', '台帳', '写真台帳', 'ACTIVE', 1, 1, 1, 'NOBODY', 'ANYONE', 1, "
                        + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())")
                .setParameter("email", columns.ciphertext()).setParameter("lookup", columns.lookup()).executeUpdate();
        Long id = MembershipTestHelper.findUserIdByEmail(em, email);
        users.add(id);
        return id;
    }

    /** 400px を超える JPEG（縮小版と原本のバイト列が必ず異なる）。呼ぶたびに模様を変える。 */
    private static byte[] image() {
        BufferedImage image = new BufferedImage(480, 360, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setColor(new Color(UUID.randomUUID().hashCode() & 0xFFFFFF));
        g.fillRect(40, 40, 400, 200);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            ImageIO.write(image, "jpg", out);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return out.toByteArray();
    }

    // ═══════════════════════════ 観測 ═══════════════════════════

    private JsonNode data(MvcResult result, int status) throws Exception {
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(result.getResponse().getStatus()).as(body).isEqualTo(status);
        return json.readTree(body).path("data");
    }

    private void assertError(MvcResult result, int status, String code) throws Exception {
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(result.getResponse().getStatus()).as(body).isEqualTo(status);
        assertThat(json.readTree(body).path("error").path("code").asText()).isEqualTo(code);
    }

    /** 利用者から見て区別できない（状態コードと本文が同じ）。 */
    private void assertSameResponse(MvcResult actual, MvcResult expected) throws Exception {
        assertThat(actual.getResponse().getStatus()).isEqualTo(expected.getResponse().getStatus());
        assertThat(json.readTree(actual.getResponse().getContentAsString(StandardCharsets.UTF_8)))
                .isEqualTo(json.readTree(expected.getResponse().getContentAsString(StandardCharsets.UTF_8)));
    }

    /** チームAのアルバムに、写真・枚数・容量のどれも残っていない。 */
    private void assertNothingRegistered() {
        assertThat(photoRows(album)).as("写真の行").isZero();
        assertThat(photoCountOf(album)).as("アルバムの枚数").isZero();
        assertThat(usedBytes("TEAM", teamA)).as("使用容量").isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM storage_usage_logs l JOIN storage_subscriptions s "
                + "ON s.id = l.subscription_id WHERE s.plan_id = ?", Integer.class, planId)).as("使用量の履歴").isZero();
    }

    private void assertPending(String key, Long owner, String scopeType, Long scopeId, String parentType, Long albumId,
                               String contentType) {
        StorageAclEntity acl = ledger(key);
        assertThat(acl.getOwnerId()).isEqualTo(owner);
        assertThat(acl.getScopeType().name()).isEqualTo(scopeType);
        assertThat(acl.getScopeKey()).isEqualTo(String.valueOf(scopeId));
        assertThat(acl.getParentContentReferenceType()).isEqualTo(parentType);
        assertThat(acl.getParentContentReferenceKey()).isEqualTo(String.valueOf(albumId));
        assertThat(acl.getContentType()).isEqualTo(contentType);
        assertThat(acl.getStatus()).isEqualTo(StorageAclStatus.PENDING);
        assertThat(acl.getExpiresAt()).as("期限は1時間")
                .isBetween(Instant.now().plus(Duration.ofMinutes(55)), Instant.now().plus(Duration.ofMinutes(61)));
    }

    private void assertClaimed(String key, String bindingType, long photoId) {
        StorageAclEntity acl = ledger(key);
        assertThat(acl.getStatus()).as(key).isEqualTo(StorageAclStatus.CLAIMED);
        assertThat(acl.getAttachmentBindingType()).isEqualTo(bindingType);
        assertThat(acl.getAttachmentBindingKey()).isEqualTo(String.valueOf(photoId));
    }

    private void assertStatus(String key, StorageAclStatus expected) {
        assertThat(ledger(key).getStatus()).as("台帳の状態: %s", key).isEqualTo(expected);
    }

    private StorageAclEntity ledger(String key) {
        return acls.findByFileKey(key).orElseThrow(() -> new AssertionError("保存先台帳に行が無い: " + key));
    }

    private void assertGeneratedThumbnail(Long photoId, Long expectedOwner) {
        String key = thumbnailKeyOf(photoId);
        assertThat(key).matches("gallery/TEAM/" + teamA + "/album-" + album + "/thumbnails/[^/]+\\.(jpg|webp)");
        assertThat(storage.objects).containsKey(key);
        assertClaimed(key, BIND_THUMBNAIL, photoId);
        StorageAclEntity acl = ledger(key);
        assertThat(acl.getOwnerId()).as("原本の台帳の所有者を引き継ぐ").isEqualTo(expectedOwner);
        assertThat(acl.getScopeKey()).isEqualTo(String.valueOf(teamA));
        assertThat(acl.getParentContentReferenceKey()).isEqualTo(String.valueOf(album));
    }

    private List<String> statementsOf(Long albumId, int expectedPhotos) throws Exception {
        try (BoundSqlCapture.Window window = BoundSqlCapture.open()) {
            JsonNode data = data(perform(get("/api/v1/gallery/albums/{id}/download", albumId), admin), 200);
            assertThat(data.path("photoCount").asInt()).isEqualTo(expectedPhotos);
            return window.statements();
        }
    }

    private static long aclQueries(List<String> statements) {
        return statements.stream().filter(sql -> sql.toLowerCase(Locale.ROOT).contains("storage_acls")).count();
    }

    private List<byte[]> zipEntryContents(JsonNode data) throws IOException {
        String zipKey = data.path("downloadUrl").asText().substring(URL_PREFIX.length());
        List<byte[]> contents = new ArrayList<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(storage.objects.get(zipKey)))) {
            for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                contents.add(zip.readAllBytes());
            }
        }
        return contents;
    }

    private int photoRows(Long albumId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM photos WHERE album_id = ?", Integer.class, albumId);
    }

    private int photoCountOf(Long albumId) {
        return jdbc.queryForObject("SELECT photo_count FROM photo_albums WHERE id = ?", Integer.class, albumId);
    }

    private long usedBytes(String scopeType, Long scopeId) {
        return jdbc.queryForObject("SELECT used_bytes FROM storage_subscriptions WHERE scope_type = ? AND scope_id = ?",
                Long.class, scopeType, scopeId);
    }

    private String thumbnailKeyOf(Long photoId) {
        return jdbc.queryForObject("SELECT thumbnail_r2_key FROM photos WHERE id = ?", String.class, photoId);
    }

    private int aclRowsOwnedBy(Long owner) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM storage_acls WHERE owner_id = ?", Integer.class, owner);
    }

    private List<String> claimedKeys() {
        return jdbc.queryForList("SELECT file_key FROM storage_acls WHERE status = 'CLAIMED' AND owner_id IN (?, ?) "
                + "ORDER BY file_key", String.class, admin, member);
    }

    /** メモリ上のオブジェクトストレージ。{@link R2StorageService} の差し替え先で、どのキーに何が起きたかを記録する。 */
    private static final class InMemoryStorage {
        final Map<String, byte[]> objects = new ConcurrentHashMap<>();
        final List<String> signedUploads = new CopyOnWriteArrayList<>();
        final List<String> signedDownloads = new CopyOnWriteArrayList<>();
        final List<String> existsChecks = new CopyOnWriteArrayList<>();
        final List<String> downloads = new CopyOnWriteArrayList<>();
        final List<String> uploads = new CopyOnWriteArrayList<>();
        final List<String> deletes = new CopyOnWriteArrayList<>();
        volatile Consumer<String> afterUpload = key -> { };

        void put(String key, byte[] bytes) {
            objects.put(key, bytes);
        }

        void assertUntouched() {
            assertThat(signedUploads).as("アップロードの署名").isEmpty();
            assertThat(signedDownloads).as("ダウンロードの署名").isEmpty();
            assertThat(existsChecks).as("存在確認").isEmpty();
            assertThat(downloads).as("取得").isEmpty();
            assertThat(uploads).as("書き込み").isEmpty();
            assertThat(deletes).as("削除").isEmpty();
        }

        void connect(R2StorageService r2) {
            given(r2.generateUploadUrl(anyString(), anyString(), any(Duration.class))).willAnswer(call -> {
                String key = call.getArgument(0);
                signedUploads.add(key);
                Duration ttl = call.getArgument(2);
                return new PresignedUploadResult("https://storage.test.invalid/put/" + key, key, ttl.toSeconds());
            });
            given(r2.generateDownloadUrl(anyString(), any(Duration.class))).willAnswer(call -> sign(call.getArgument(0)));
            given(r2.generateDownloadUrl(anyString(), any(Duration.class), anyString()))
                    .willAnswer(call -> sign(call.getArgument(0)));
            given(r2.objectExists(anyString())).willAnswer(call -> {
                existsChecks.add(call.getArgument(0));
                return objects.containsKey(call.<String>getArgument(0));
            });
            given(r2.getObjectSize(anyString())).willAnswer(call -> (long) read(call.getArgument(0)).length);
            given(r2.readFirstBytes(anyString(), anyInt()))
                    .willAnswer(call -> Arrays.copyOf(read(call.getArgument(0)), call.<Integer>getArgument(1)));
            given(r2.download(anyString())).willAnswer(call -> read(call.getArgument(0)).clone());
            willAnswer(call -> {
                String key = call.getArgument(0);
                objects.put(key, call.<byte[]>getArgument(1).clone());
                uploads.add(key);
                afterUpload.accept(key);
                return null;
            }).given(r2).upload(anyString(), any(byte[].class), anyString());
            willAnswer(call -> {
                remove(call.getArgument(0));
                return null;
            }).given(r2).delete(anyString());
            willAnswer(call -> {
                call.<List<String>>getArgument(0).forEach(this::remove);
                return null;
            }).given(r2).deleteAll(anyList());
        }

        private String sign(String key) {
            signedDownloads.add(key);
            return URL_PREFIX + key;
        }

        private byte[] read(String key) {
            downloads.add(key);
            byte[] bytes = objects.get(key);
            if (bytes == null) {
                throw new BusinessException(StorageErrorCode.DOWNLOAD_FAILED);
            }
            return bytes;
        }

        private void remove(String key) {
            deletes.add(key);
            objects.remove(key);
        }
    }
}
