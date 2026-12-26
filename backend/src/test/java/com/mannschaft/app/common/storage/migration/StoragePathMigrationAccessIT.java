package com.mannschaft.app.common.storage.migration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.chat.ChannelMemberRole;
import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatChannelMemberEntity;
import com.mannschaft.app.chat.entity.ChatMessageAttachmentEntity;
import com.mannschaft.app.chat.entity.ChatMessageEntity;
import com.mannschaft.app.chat.repository.ChatChannelMemberRepository;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.chat.repository.ChatMessageAttachmentRepository;
import com.mannschaft.app.chat.repository.ChatMessageRepository;
import com.mannschaft.app.chat.service.ChatMessageService;
import com.mannschaft.app.circulation.entity.CirculationAttachmentEntity;
import com.mannschaft.app.circulation.entity.CirculationDocumentEntity;
import com.mannschaft.app.circulation.repository.CirculationAttachmentRepository;
import com.mannschaft.app.circulation.repository.CirculationDocumentRepository;
import com.mannschaft.app.circulation.service.CirculationService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.common.storage.StorageErrorCode;
import com.mannschaft.app.common.storage.acl.StorageAclAttachmentBinding;
import com.mannschaft.app.common.storage.acl.StorageAclContentReference;
import com.mannschaft.app.common.storage.acl.StorageAclEntity;
import com.mannschaft.app.common.storage.acl.StorageAclMode;
import com.mannschaft.app.common.storage.acl.StorageAclRepository;
import com.mannschaft.app.common.storage.acl.StorageAclScope;
import com.mannschaft.app.common.storage.acl.StorageAclScopeType;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.common.storage.acl.StorageAclStatus;
import com.mannschaft.app.common.storage.quota.entity.StoragePlanEntity;
import com.mannschaft.app.common.storage.quota.entity.StorageSubscriptionEntity;
import com.mannschaft.app.common.storage.quota.repository.StoragePlanRepository;
import com.mannschaft.app.common.storage.quota.repository.StorageSubscriptionRepository;
import com.mannschaft.app.filesharing.FileScopeType;
import com.mannschaft.app.filesharing.entity.SharedFileEntity;
import com.mannschaft.app.filesharing.entity.SharedFileVersionEntity;
import com.mannschaft.app.filesharing.entity.SharedFolderEntity;
import com.mannschaft.app.filesharing.repository.SharedFileRepository;
import com.mannschaft.app.filesharing.repository.SharedFileVersionRepository;
import com.mannschaft.app.filesharing.repository.SharedFolderRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.schedule.EventType;
import com.mannschaft.app.schedule.MinViewRole;
import com.mannschaft.app.schedule.ScheduleStatus;
import com.mannschaft.app.schedule.ScheduleVisibility;
import com.mannschaft.app.schedule.dto.ScheduleMediaPatchRequest;
import com.mannschaft.app.schedule.entity.ScheduleEntity;
import com.mannschaft.app.schedule.entity.ScheduleMediaUploadEntity;
import com.mannschaft.app.schedule.repository.ScheduleMediaUploadRepository;
import com.mannschaft.app.schedule.repository.ScheduleRepository;
import com.mannschaft.app.schedule.service.ScheduleMediaQueryService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.BoundSqlCapture;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.RoleSeedSupport;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.timetable.notes.entity.TimetableSlotUserNoteAttachmentEntity;
import com.mannschaft.app.timetable.notes.repository.TimetableSlotUserNoteAttachmentRepository;
import com.mannschaft.app.timetable.notes.service.TimetableSlotUserNoteAttachmentService;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261224-1301: ストレージパスの移行後も、添付を開く・一覧する・消す操作が移行前と同じ結果になることの受け入れテスト。
 *
 * <p>閲覧・一覧・削除・共有リンクは本番の API（実 JWT・実認可・実 MySQL）を呼び、ACL の照合を自前の SQL で真似ない。
 * チャット添付の URL 発行だけは、キーの「/」をパス変数で渡す HTTP の口を通さず {@link ChatMessageService} を直接呼ぶ。
 * mock は外部依存の {@link R2StorageService} だけで、{@code generateDownloadUrl} は渡されたキーを含む URL を返す
 * （どのキーの URL が発行されたかを観測するため）。</p>
 *
 * <p>移行バッチは表全体を走査するため、他のテストが残した行も一緒に処理されうる。検査は自分が作った行だけを対象にし、
 * 後始末でも自分が作ったデータだけを消す。</p>
 */
@DisplayName("ストレージパス移行後の閲覧・削除 IT (CMP-261224-1301)")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class StoragePathMigrationAccessIT extends AbstractMySqlIntegrationTest {

    private static final String URL_PREFIX = "https://r2.invalid/";
    private static final String INJECTED = "CMP-261224-1301: 注入した失敗";
    private static final long FILE_SIZE = 40L;
    private static final int KEY_COLUMN_LENGTH = 500;

    @Autowired
    private StoragePathMigrationBatchService service;
    @Autowired
    private ChatMessageService chatMessageService;
    @Autowired
    private CirculationService circulationService;
    @Autowired
    private StorageAclService storageAclService;
    @Autowired
    private StorageAclRepository aclRepository;
    @Autowired
    private ChatChannelRepository channelRepository;
    @Autowired
    private ChatChannelMemberRepository channelMemberRepository;
    @Autowired
    private ChatMessageRepository messageRepository;
    @Autowired
    private ChatMessageAttachmentRepository chatAttachmentRepository;
    @Autowired
    private SharedFolderRepository folderRepository;
    @Autowired
    private SharedFileRepository fileRepository;
    @Autowired
    private SharedFileVersionRepository versionRepository;
    @Autowired
    private CirculationDocumentRepository documentRepository;
    @Autowired
    private CirculationAttachmentRepository circulationAttachmentRepository;
    @Autowired
    private ScheduleRepository scheduleRepository;
    @Autowired
    private ScheduleMediaUploadRepository mediaRepository;
    @Autowired
    private ScheduleMediaQueryService mediaQueryService;
    @Autowired
    private TimetableSlotUserNoteAttachmentService noteAttachmentService;
    @Autowired
    private TimetableSlotUserNoteAttachmentRepository noteAttachmentRepository;
    @Autowired
    private StoragePlanRepository planRepository;
    @Autowired
    private StorageSubscriptionRepository subscriptionRepository;
    @Autowired
    private AuthTokenService tokens;
    @Autowired
    private MockMvc mvc;
    @Autowired
    private ObjectMapper mapper;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private EntityManager em;
    @Autowired
    private PlatformTransactionManager transactionManager;

    @MockitoBean
    private R2StorageService r2StorageService;

    /** 後始末。登録と逆の順に実行する。 */
    private final List<Runnable> cleanups = new ArrayList<>();

    /** サッカー部。検体の添付はすべてこのチーム（時間割メモは owner 個人）に属する。 */
    private Long teamId;
    /** サッカー部の管理者で、添付の持ち主。 */
    private Long owner;
    /** サッカー部の部員。チャットのチャンネルにも参加している。 */
    private Long member;
    /** サッカー部の部員だが、チャットのチャンネルには参加していない。 */
    private Long notInChannel;
    /** 野球部の管理者（サッカー部には所属しない）。 */
    private Long outsider;

    /** 移行対象の5機能。bindingType が null の時間割メモは storage_acls を使わない。 */
    private enum Feature {
        CHAT("chat_message_attachments", "file_key", "CHAT_CHANNEL", "CHAT_MESSAGE_ATTACHMENT"),
        FILES("shared_files", "file_key", "SHARED_FOLDER", "SHARED_FILE_VERSION"),
        CIRCULATION("circulation_attachments", "file_key", "CIRCULATION_DOCUMENT", "CIRCULATION_ATTACHMENT"),
        SCHEDULE("schedule_media_uploads", "r2_key", "SCHEDULE", "SCHEDULE_MEDIA_UPLOAD"),
        NOTES("timetable_slot_user_note_attachments", "r2_object_key", null, null);

        private final String table;
        private final String keyColumn;
        private final String parentType;
        private final String bindingType;

        Feature(String table, String keyColumn, String parentType, String bindingType) {
            this.table = table;
            this.keyColumn = keyColumn;
            this.parentType = parentType;
            this.bindingType = bindingType;
        }

        private boolean usesAcl() {
            return bindingType != null;
        }
    }

    /**
     * 旧パスの添付1件。
     *
     * @param id        移行対象の行の ID（Long か UUID）
     * @param versionId 共有ファイルの現行版の ID（ほかの機能は null）
     * @param parentId  フォルダ・チャンネル・文書・予定の ID
     * @param messageId チャットのメッセージの ID（ほかの機能は null）
     */
    private record Item(Feature feature, Object id, Long versionId, Long parentId, Long messageId,
                        String oldKey, String newKey) {
        private String bindingKey() {
            return String.valueOf(feature == Feature.FILES ? versionId : id);
        }
    }

    @BeforeEach
    void prepare() {
        long lastErrorId = jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM storage_migration_errors", Long.class);
        cleanups.add(() -> jdbc.update("DELETE FROM storage_migration_errors WHERE id > ?", lastErrorId));

        List<Long> teams = new ArrayList<>();
        List<Long> users = new ArrayList<>();
        cleanups.add(() -> {
            for (Long id : users) {
                jdbc.update("DELETE FROM storage_acls WHERE owner_id = ?", id);
                jdbc.update("DELETE FROM audit_logs WHERE user_id = ?", id);
                jdbc.update("DELETE FROM user_roles WHERE user_id = ?", id);
                jdbc.update("DELETE FROM memberships WHERE user_id = ?", id);
                jdbc.update("DELETE FROM users WHERE id = ?", id);
            }
            teams.forEach(id -> jdbc.update("DELETE FROM teams WHERE id = ?", id));
        });
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            RoleSeedSupport.ensureCanonical(em, "ADMIN");
            RoleSeedSupport.ensureCanonical(em, "MEMBER");
            teamId = team("1301 サッカー部");
            Long baseball = team("1301 野球部");
            teams.addAll(List.of(teamId, baseball));
            owner = user(teamId, true);
            member = user(teamId, false);
            notInChannel = user(teamId, false);
            outsider = user(baseball, true);
            users.addAll(List.of(owner, member, notInChannel, outsider));
        });
        subscribe();

        given(r2StorageService.generateDownloadUrl(anyString(), any(Duration.class)))
                .willAnswer(invocation -> URL_PREFIX + invocation.getArgument(0));
    }

    @AfterEach
    void cleanUp() {
        for (int i = cleanups.size() - 1; i >= 0; i--) {
            cleanups.get(i).run();
        }
        cleanups.clear();
    }

    // ═══════════════════════════════════════════════════════════════
    // 移行後も開ける・一覧に出る (AC-1, 4〜7)
    // ═══════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-1 共有ファイルは移行後も同じ部員が download-url を取得でき、URL は新キーを指し、フォルダの一覧にも出る")
    void AC1_共有ファイルは移行後も開けて一覧に出る() {
        Item file = seed(Feature.FILES);
        assertThat(open(file, member)).as("前提: 移行前は開ける").isEqualTo(opened(file.oldKey()));
        assertThat(listedFileIds(file.parentId(), member)).as("前提: 移行前は一覧に出る").containsExactly(file.id());

        migrated(file);

        assertSoftly(s -> {
            s.assertThat(open(file, member)).as("移行後の download-url").isEqualTo(opened(file.newKey()));
            s.assertThat(listedFileIds(file.parentId(), member)).as("移行後のフォルダの一覧").containsExactly(file.id());
        });
    }

    @Test
    @DisplayName("AC-4 チャット添付は移行後、チャンネルの参加者が新キーでダウンロード URL を取得できる")
    void AC4_チャット添付は移行後も開ける() {
        assertOpenableAfterMigration(Feature.CHAT);
    }

    @Test
    @DisplayName("AC-5 回覧添付は移行後も添付一覧に出る")
    void AC5_回覧添付は移行後も一覧に出る() {
        assertOpenableAfterMigration(Feature.CIRCULATION);
    }

    @Test
    @DisplayName("AC-6 予定メディアは移行後も一覧に出て、一覧と更新応答の URL が新キーを指す")
    void AC6_予定メディアは移行後も一覧に出る() {
        Item media = assertOpenableAfterMigration(Feature.SCHEDULE);

        MvcResult updated = http(json(patch("/api/v1/schedules/{s}/media/{m}", media.parentId(), media.id()),
                Map.of("caption", "1301 試合前")), owner);
        assertThat(outcome(updated, data -> keyIn(data.path("url")))).as("更新応答の URL")
                .isEqualTo(opened(media.newKey()));
    }

    @Test
    @DisplayName("AC-7 時間割メモの添付は移行後に本人がダウンロード URL を取得できる")
    void AC7_時間割メモの添付は移行後に開ける() {
        Item note = seed(Feature.NOTES);

        migrated(note);

        assertThat(open(note, owner)).isEqualTo(opened(note.newKey()));
    }

    private Item assertOpenableAfterMigration(Feature feature) {
        Item item = seed(feature);
        assertThat(open(item, readerOf(feature))).as("前提: 移行前は開ける").isEqualTo(opened(item.oldKey()));

        migrated(item);

        assertThat(open(item, readerOf(feature))).as("移行後の閲覧").isEqualTo(opened(item.newKey()));
        return item;
    }

    // ═══════════════════════════════════════════════════════════════
    // 共有ファイルの版 (AC-2, 3)
    // ═══════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-2 現行版のキーだけが新キーになり、別のキーの過去の版・大文字小文字だけ違うキーの版・別ファイルの版は変わらない")
    void AC2_現行版のキーだけが変わる() {
        Item file = seedRow(Feature.FILES);
        Long fileId = (Long) file.id();
        String pastKey = "files/" + UUID.randomUUID() + ".pdf";
        Long past = version(fileId, 2, pastKey);
        Long caseOnly = version(fileId, 3, file.oldKey().toUpperCase(Locale.ROOT));
        // 別ファイルの過去の版が同じ旧キーを持っていても、このファイルの移行では触らない（本体は移行済みのキー）
        Long otherFile = file(file.parentId(), "files/TEAM/" + teamId + "/" + UUID.randomUUID() + ".pdf");
        Long otherVersion = version(otherFile, 1, file.oldKey());

        migrated(file);

        assertSoftly(s -> {
            s.assertThat(versionKey(file.versionId())).as("現行版").isEqualTo(file.newKey());
            s.assertThat(versionKey(past)).as("別のキーの過去の版").isEqualTo(pastKey);
            s.assertThat(versionKey(caseOnly)).as("大文字小文字だけ違うキーの版")
                    .isEqualTo(file.oldKey().toUpperCase(Locale.ROOT));
            s.assertThat(versionKey(otherVersion)).as("別ファイルの版").isEqualTo(file.oldKey());
        });
    }

    @Test
    @DisplayName("AC-3 過去の版が複数あるファイルでも、移行後に新しい版の追加とファイル削除（全版の ACL 解放）ができる")
    void AC3_移行後に版の追加と削除ができる() {
        Item file = seedRow(Feature.FILES);
        Long fileId = (Long) file.id();
        // 現行版は 3。過去の版 1・2 は別のキーを持ち、それぞれ自分の ACL を持つ
        jdbc.update("UPDATE shared_file_versions SET version_number = 3 WHERE id = ?", file.versionId());
        jdbc.update("UPDATE shared_files SET current_version = 3 WHERE id = ?", fileId);
        claim(file);
        List<UUID> acls = new ArrayList<>(List.of(aclIdOf(file)));
        List<String> pastKeys = List.of("files/" + UUID.randomUUID() + ".pdf", "files/" + UUID.randomUUID() + ".pdf");
        for (int i = 0; i < pastKeys.size(); i++) {
            Long versionId = version(fileId, i + 1, pastKeys.get(i));
            acls.add(claim(pastKeys.get(i), Feature.FILES, file.parentId(), String.valueOf(versionId)));
        }

        migrated(file);

        String fourthKey = "files/TEAM/" + teamId + "/" + UUID.randomUUID() + ".pdf";
        storageAclService.registerPending(fourthKey, owner, StorageAclScope.team(teamId), "application/pdf",
                Duration.ofMinutes(15), new StorageAclContentReference("SHARED_FOLDER", file.parentId().toString()));
        acls.add(aclRepository.findByFileKey(fourthKey).orElseThrow().getId());
        assertThat(status(http(json(post("/api/v1/files/{id}/versions", fileId), Map.of("fileKey", fourthKey,
                "fileSize", FILE_SIZE, "contentType", "application/pdf")), owner))).as("版の追加").isEqualTo("201");
        assertThat(open(file, member)).as("追加した版が開ける").isEqualTo(opened(fourthKey));

        assertThat(status(http(delete("/api/v1/files/{id}", fileId), owner))).as("ファイルの削除").isEqualTo("204");

        assertThat(acls.stream().map(id -> aclKey(id) + " " + aclStatus(id)).toList()).as("全版の ACL が解放される")
                .containsExactlyInAnyOrder(file.newKey() + " REVOKED", pastKeys.get(0) + " REVOKED",
                        pastKeys.get(1) + " REVOKED", fourthKey + " REVOKED");
    }

    // ═══════════════════════════════════════════════════════════════
    // 動かす ACL・動かさない ACL (AC-8〜10)
    // ═══════════════════════════════════════════════════════════════

    private static Stream<Arguments> featuresWithStatuses() {
        return aclFeatures().flatMap(feature -> Stream.of(StorageAclStatus.CLAIMED, StorageAclStatus.REVOKED)
                .map(status -> Arguments.of(feature, status)));
    }

    @ParameterizedTest(name = "AC-8 {0} {1}")
    @MethodSource("featuresWithStatuses")
    @DisplayName("AC-8 移した ACL は file_key 以外（持ち主・scope・親・binding・status・期限）が変わらず、解放済みの添付は復活しない")
    void AC8_ACLはキー以外が変わらない(Feature feature, StorageAclStatus status) {
        Item item = seed(feature);
        if (status == StorageAclStatus.REVOKED) {
            storageAclService.releaseClaimed(item.oldKey(), bindingOf(item));
        }
        UUID aclId = aclIdOf(item);
        String openedBefore = open(item, readerOf(feature));
        Map<String, Object> before = aclRow(aclId, "file_key", "updated_at");
        assertThat(before.get("status")).as("前提: ACL の状態").isEqualTo(status.name());

        migrated(item);

        assertSoftly(s -> {
            s.assertThat(aclKey(aclId)).as("ACL の file_key").isEqualTo(item.newKey());
            s.assertThat(aclRow(aclId, "file_key", "updated_at")).as("file_key・updated_at 以外の列").isEqualTo(before);
            s.assertThat(open(item, readerOf(feature))).as("移行後の閲覧")
                    .isEqualTo(status == StorageAclStatus.CLAIMED ? opened(item.newKey()) : openedBefore);
        });
        if (status == StorageAclStatus.REVOKED) {
            assertThat(openedBefore).as("前提: 解放済みは移行前から開けない").isNotEqualTo(opened(item.oldKey()));
        }
    }

    /** この行に束縛されていない（＝動かしてはいけない）ACL の種類。 */
    private enum ForeignAcl {
        /** binding の type だけが違う。 */
        BINDING_TYPE,
        /** binding の type の大文字小文字だけが違う。 */
        BINDING_TYPE_CASE,
        /** binding の key だけが違う（別の行に束縛されている）。 */
        BINDING_KEY,
        /** 束縛の無い PENDING（アップロード途中）。 */
        PENDING,
        /** file_key の大文字小文字だけが違う。 */
        FILE_KEY_CASE,
        /** acl_mode が CONTENT_BOUND でない。 */
        ACL_MODE
    }

    private static Stream<Arguments> foreignAcls() {
        return aclFeatures().flatMap(feature -> Arrays.stream(ForeignAcl.values())
                .map(foreign -> Arguments.of(feature, foreign)));
    }

    @ParameterizedTest(name = "AC-9 {0} {1}")
    @MethodSource("foreignAcls")
    @DisplayName("AC-9 この行に束縛されていない ACL・束縛の無い PENDING・大文字小文字だけ違うキーの ACL は動かさず、本体は移行する")
    void AC9_束縛されていないACLは動かさない(Feature feature, ForeignAcl foreign) {
        Item item = seedRow(feature);
        String type = switch (foreign) {
            case BINDING_TYPE -> "CHAT_CHANNEL_ICON";
            case BINDING_TYPE_CASE -> feature.bindingType.toLowerCase(Locale.ROOT);
            default -> feature.bindingType;
        };
        String key = foreign == ForeignAcl.BINDING_KEY ? "9" + item.bindingKey().substring(1) + "0" : item.bindingKey();
        boolean pending = foreign == ForeignAcl.PENDING;
        UUID aclId = saveAcl(foreign == ForeignAcl.FILE_KEY_CASE
                        ? item.oldKey().toUpperCase(Locale.ROOT) : item.oldKey(),
                item, foreign == ForeignAcl.ACL_MODE ? StorageAclMode.PERSONAL : StorageAclMode.CONTENT_BOUND,
                pending ? StorageAclStatus.PENDING : StorageAclStatus.CLAIMED, pending ? null : type, pending ? null : key);
        Map<String, Object> before = aclRow(aclId);

        migrated(item);

        assertThat(aclRow(aclId)).as("ACL は1列も変わらない").isEqualTo(before);
    }

    @Test
    @DisplayName("AC-9 予定メディアの binding の key（UUID）が大文字小文字だけ違う ACL も動かさない")
    void AC9_bindingのkeyの大文字小文字も区別する() {
        Item item = seedRow(Feature.SCHEDULE);
        UUID aclId = saveAcl(item.oldKey(), item, StorageAclMode.CONTENT_BOUND, StorageAclStatus.CLAIMED,
                Feature.SCHEDULE.bindingType, item.bindingKey().toUpperCase(Locale.ROOT));
        Map<String, Object> before = aclRow(aclId);

        migrated(item);

        assertThat(aclRow(aclId)).isEqualTo(before);
    }

    @Test
    @DisplayName("AC-9 同じ旧キーを持つ別の行が先に移行されても ACL は持ち主に残って持ち主が開け、持ち主の移行で新キーへ動く")
    void AC9_旧キーを共有する別の行に持ち主のACLを奪われない() {
        Item first = seedRow(Feature.CHAT);
        Item holder = claim(chat(first.oldKey(), first.newKey()));
        UUID aclId = aclIdOf(holder);
        // 先頭の行だけを移行した時点では、ACL は持ち主の旧キーのまま
        service.migrateOneChatAttachment((Long) first.id(), first.oldKey(), first.newKey(), new AtomicBoolean());
        assertThat(aclKey(aclId)).as("別の行の移行では動かない").isEqualTo(holder.oldKey());
        assertThat(open(holder, member)).as("持ち主は旧キーで開ける").isEqualTo(opened(holder.oldKey()));

        run(Feature.CHAT);

        assertThat(keyOf(holder)).as("前提: 持ち主の本体も移行された").isEqualTo(holder.newKey());
        assertThat(aclKey(aclId)).as("持ち主の移行で新キーへ動く").isEqualTo(holder.newKey());
    }

    @ParameterizedTest(name = "AC-10 {0}")
    @MethodSource("aclFeatures")
    @DisplayName("AC-10 ACL が無い行でも本体（共有ファイルは版も）の移行は成功し、エラーを残さない")
    void AC10_ACLが無くても移行は成功する(Feature feature) {
        Item item = seedRow(feature);

        migrated(item);

        assertThat(errorCount(item)).isZero();
        if (feature == Feature.FILES) {
            assertThat(versionKey(item.versionId())).as("版のキー").isEqualTo(item.newKey());
        }
    }

    @Test
    @DisplayName("AC-10 版が無い共有ファイル・現行版のキーが本体と食い違う共有ファイルも本体の移行は成功し、食い違う版は変えない")
    void AC10_版が無いか食い違っても移行は成功する() {
        Item noVersion = seedRow(Feature.FILES);
        jdbc.update("DELETE FROM shared_file_versions WHERE id = ?", noVersion.versionId());
        Item mismatched = seedRow(Feature.FILES);
        String versionKey = "files/" + UUID.randomUUID() + ".pdf";
        jdbc.update("UPDATE shared_file_versions SET file_key = ? WHERE id = ?", versionKey, mismatched.versionId());

        run(Feature.FILES);

        assertSoftly(s -> {
            s.assertThat(keyOf(noVersion)).as("版が無いファイル").isEqualTo(noVersion.newKey());
            s.assertThat(keyOf(mismatched)).as("版が食い違うファイル").isEqualTo(mismatched.newKey());
            s.assertThat(versionKey(mismatched.versionId())).as("食い違う版のキー").isEqualTo(versionKey);
            s.assertThat(errorCount(noVersion) + errorCount(mismatched)).as("エラーの件数").isZero();
        });
    }

    // ═══════════════════════════════════════════════════════════════
    // 失敗 (AC-11, 12)
    // ═══════════════════════════════════════════════════════════════

    /** コミット前に失敗させる場所。 */
    private enum FailurePoint {
        VERSION_UPDATE, ACL_UPDATE, COMMIT
    }

    private static Stream<Arguments> failurePoints() {
        return Stream.concat(Stream.of(Arguments.of(Feature.FILES, FailurePoint.VERSION_UPDATE)),
                aclFeatures().flatMap(feature -> Stream.of(FailurePoint.ACL_UPDATE, FailurePoint.COMMIT)
                        .map(point -> Arguments.of(feature, point))));
    }

    @ParameterizedTest(name = "AC-11a {0} {1}")
    @MethodSource("failurePoints")
    @DisplayName("AC-11a 版・ACL の更新かコミットに失敗すると全部が旧キーのままで、コピー先は掃除・エラーは記録され、再実行で移行できる")
    void AC11a_コミット前の失敗は全部旧キーのまま(Feature feature, FailurePoint point) {
        Item item = seed(feature);
        UUID aclId = aclIdOf(item);
        Runnable recover = switch (point) {
            case VERSION_UPDATE -> rejectKeyUpdate("shared_file_versions", item.oldKey());
            case ACL_UPDATE -> rejectKeyUpdate("storage_acls", item.oldKey());
            case COMMIT -> {
                stubCopy(src -> {
                    if (src.equals(item.oldKey())) {
                        throwBeforeCommit();
                    }
                });
                yield () -> stubCopy(src -> { });
            }
        };

        run(feature);

        assertSoftly(s -> {
            s.assertThat(committedKeys(item, aclId)).as("別接続で見た 本体・版・ACL のキー")
                    .isEqualTo(allKeys(item, item.oldKey()));
            s.check(() -> verify(r2StorageService, times(1)).delete(item.newKey()));
            s.check(() -> verify(r2StorageService, never()).delete(item.oldKey()));
            s.assertThat(unresolvedErrorCount(item)).as("未解決エラー").isEqualTo(1);
            s.assertThat(open(item, readerOf(feature))).as("失敗後も旧キーで開ける").isEqualTo(opened(item.oldKey()));
        });

        recover.run();
        run(feature);

        assertSoftly(s -> {
            s.assertThat(committedKeys(item, aclId)).as("再実行後の 本体・版・ACL のキー")
                    .isEqualTo(allKeys(item, item.newKey()));
            s.assertThat(unresolvedErrorCount(item)).as("再実行後の未解決エラー").isZero();
            s.assertThat(open(item, readerOf(feature))).as("再実行後の閲覧").isEqualTo(opened(item.newKey()));
        });
    }

    @ParameterizedTest(name = "AC-11b {0}")
    @MethodSource("aclFeatures")
    @DisplayName("AC-11b コミット後の例外では 本体・版・ACL がすべて新キーで、成功に数え、エラーを残さず、コピー先を消さない")
    void AC11b_コミット後の例外は成功として扱う(Feature feature) {
        Item item = seed(feature);
        UUID aclId = aclIdOf(item);
        AtomicBoolean thrown = new AtomicBoolean();
        stubCopy(src -> {
            if (src.equals(item.oldKey())) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        thrown.set(true);
                        throw new IllegalStateException(INJECTED);
                    }
                });
            }
        });
        long before = migratedTotal(feature);

        long counted = run(feature);

        assertThat(thrown).as("前提: コミット後の例外が起きた").isTrue();
        assertSoftly(s -> {
            s.assertThat(committedKeys(item, aclId)).as("別接続で見た 本体・版・ACL のキー")
                    .isEqualTo(allKeys(item, item.newKey()));
            s.assertThat(counted).as("移行できた行（この行を含む）をすべて成功に数える")
                    .isEqualTo(migratedTotal(feature) - before).isPositive();
            s.assertThat(errorCount(item)).as("エラーの件数").isZero();
            s.check(() -> verify(r2StorageService, never()).delete(item.newKey()));
        });
    }

    @ParameterizedTest(name = "AC-12 {0}")
    @MethodSource("aclFeatures")
    @DisplayName("AC-12 新キーに別の ACL がすでにあれば全部旧キーのままで、その ACL もコピー先も残り、エラーを記録して次の行へ進む")
    void AC12_新キーのACLと衝突したら旧キーのまま次へ進む(Feature feature) {
        Item item = seed(feature);
        UUID aclId = aclIdOf(item);
        UUID existing = saveAcl(item.newKey(), item, StorageAclMode.CONTENT_BOUND, StorageAclStatus.CLAIMED,
                feature.bindingType, "0");
        Map<String, Object> existingBefore = aclRow(existing);
        Item next = seed(feature);

        run(feature);

        assertSoftly(s -> {
            s.assertThat(committedKeys(item, aclId)).as("本体・版・ACL のキー").isEqualTo(allKeys(item, item.oldKey()));
            s.assertThat(open(item, readerOf(feature))).as("旧キーで開ける").isEqualTo(opened(item.oldKey()));
            s.assertThat(aclRow(existing)).as("新キーにあった ACL").isEqualTo(existingBefore);
            s.check(() -> verify(r2StorageService, never()).delete(item.newKey()));
            s.assertThat(unresolvedErrorCount(item)).as("未解決エラー").isEqualTo(1);
            s.assertThat(open(next, readerOf(feature))).as("次の行は移行されて開ける").isEqualTo(opened(next.newKey()));
        });
    }

    // ═══════════════════════════════════════════════════════════════
    // 共有リンク・権限 (AC-13)
    // ═══════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-13 ダウンロードを許可した共有リンクは、移行後も未ログインで開けて新キーの URL を返す")
    void AC13_共有リンクは移行後も開ける() {
        Item file = seed(Feature.FILES);
        String token = issueLink(file);
        assertThat(openLink(token)).as("前提: 移行前のダウンロード").isEqualTo(opened(file.oldKey()));
        assertThat(accessLink(token)).as("前提: 移行前のメタ取得").isEqualTo("200");

        migrated(file);

        assertSoftly(s -> {
            s.assertThat(openLink(token)).as("移行後のダウンロード").isEqualTo(opened(file.newKey()));
            s.assertThat(accessLink(token)).as("移行後のメタ取得").isEqualTo("200");
        });
    }

    @Test
    @DisplayName("AC-13 ダウンロード禁止のファイルは、移行後も部員・共有リンクのどちらからも 403 で拒否される")
    void AC13_ダウンロード禁止は移行後も拒否される() {
        Item file = seed(Feature.FILES);
        jdbc.update("UPDATE shared_files SET download_disabled = TRUE WHERE id = ?", file.id());
        String token = issueLink(file);
        assertThat(open(file, member)).as("前提: 移行前の部員").isEqualTo("403 FILE_SHARING_017");
        assertThat(openLink(token)).as("前提: 移行前の共有リンク").isEqualTo("403 FILE_SHARING_017");

        migrated(file);

        assertThat(open(file, member)).as("移行後の部員").isEqualTo("403 FILE_SHARING_017");
        assertThat(openLink(token)).as("移行後の共有リンク").isEqualTo("403 FILE_SHARING_017");
    }

    @ParameterizedTest(name = "AC-13 {0}")
    @EnumSource(Feature.class)
    @DisplayName("AC-13 権限の無い利用者（他チーム・未参加チャンネル・他人の時間割メモ）は、移行後も移行前と同じ応答で拒否される")
    void AC13_権限の無い利用者は移行後も拒否される(Feature feature) {
        Item item = seed(feature);
        Map<String, Long> strangers = new LinkedHashMap<>();
        strangers.put("他チームの管理者", outsider);
        if (feature == Feature.CHAT) {
            strangers.put("チャンネル未参加の部員", notInChannel);
        }
        if (feature == Feature.NOTES) {
            strangers.put("同じチームの部員", member);
        }
        Map<String, String> before = new LinkedHashMap<>();
        strangers.forEach((name, actor) -> before.put(name, open(item, actor)));
        assertThat(before.values()).as("前提: 移行前は拒否").allSatisfy(result -> assertThat(result).startsWith("40"));

        migrated(item);

        Map<String, String> after = new LinkedHashMap<>();
        strangers.forEach((name, actor) -> after.put(name, open(item, actor)));
        assertThat(after).as("移行後の応答").isEqualTo(before);
    }

    // ═══════════════════════════════════════════════════════════════
    // 性能・境界 (AC-14, 14b)
    // ═══════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-14 1行の移行で発行する SQL の数は版の数に比例せず、ACL は一意索引で引く")
    void AC14_SQLの数は版の数に比例しない() {
        Item single = seed(Feature.FILES);
        Item manyKeys = seed(Feature.FILES);
        Item sameKey = seed(Feature.FILES);
        List<Long> sameKeyVersions = new ArrayList<>();
        for (int i = 2; i <= 31; i++) {
            String key = "files/" + UUID.randomUUID() + ".pdf";
            claim(key, Feature.FILES, manyKeys.parentId(), String.valueOf(version((Long) manyKeys.id(), i, key)));
            sameKeyVersions.add(version((Long) sameKey.id(), i, sameKey.oldKey()));
        }

        List<String> statements = migrateSharedFileCapturing(single);
        int manyKeysCount = migrateSharedFileCapturing(manyKeys).size();
        int sameKeyCount = migrateSharedFileCapturing(sameKey).size();

        for (Item item : List.of(single, manyKeys, sameKey)) {
            assertThat(open(item, member)).as("前提: 版も ACL も移っていて開ける").isEqualTo(opened(item.newKey()));
        }
        assertThat(sameKeyVersions.stream().map(this::versionKey)).as("前提: 旧キーと一致する版はすべて移る")
                .containsOnly(sameKey.newKey());
        assertThat(manyKeysCount).as("版が31件（キーは別々）の SQL 数。1件のとき: %s", statements)
                .isEqualTo(statements.size());
        assertThat(sameKeyCount).as("版が31件（キーは同じ）の SQL 数").isEqualTo(statements.size());
        assertThat(statements.stream().filter(sql -> sql.contains("storage_acls")).toList())
                .as("storage_acls に触る文").isNotEmpty()
                .allSatisfy(sql -> assertThat(explainAccessTypes(sql)).as("EXPLAIN %s", sql)
                        .doesNotContain("ALL", "index"));
    }

    private List<String> migrateSharedFileCapturing(Item file) {
        try (BoundSqlCapture.Window window = BoundSqlCapture.open()) {
            assertThat(service.migrateOneSharedFile((Long) file.id(), file.oldKey(), file.newKey(), new AtomicBoolean()))
                    .as("前提: 移行した").isTrue();
            return window.statements();
        }
    }

    private List<String> explainAccessTypes(String sql) {
        return jdbc.query("EXPLAIN " + sql, (rs, rowNum) -> String.valueOf(rs.getString("type")));
    }

    @ParameterizedTest(name = "AC-14b {0}")
    @EnumSource(Feature.class)
    @DisplayName("AC-14b 新キーがちょうど 500 文字でも、本体・版・ACL がそろって移行されて開ける")
    void AC14b_新キーがちょうど500文字でも移行できる(Feature feature) {
        Item item = seedRow(feature, KEY_COLUMN_LENGTH);
        if (feature.usesAcl()) {
            claim(item);
        }
        assertThat(item.newKey()).as("前提: 新キーの長さ").hasSize(KEY_COLUMN_LENGTH);

        migrated(item);

        assertThat(open(item, readerOf(feature))).isEqualTo(opened(item.newKey()));
    }

    // ═══════════════════════════════════════════════════════════════
    // 移行後・移行と同時の削除 (AC-16, 17)
    // ═══════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "AC-16 {0}")
    @EnumSource(value = Feature.class, names = {"CHAT", "CIRCULATION"})
    @DisplayName("AC-16 移行後にチャットのメッセージ削除・回覧の添付削除が成功し、ACL が REVOKED になる")
    void AC16_移行後に削除できる(Feature feature) {
        Item item = seed(feature);
        UUID aclId = aclIdOf(item);
        migrated(item);

        assertThat(status(http(deleteRequest(item), owner))).as("削除の応答").isEqualTo("204");

        assertThat(aclKey(aclId) + " " + aclStatus(aclId)).isEqualTo(item.newKey() + " REVOKED");
    }

    @ParameterizedTest(name = "AC-17 {0}")
    @EnumSource(value = Feature.class, names = {"CHAT", "CIRCULATION"})
    @DisplayName("AC-17 削除が旧キーを読んだ後に移行がコミットすると、削除は ACL_NOT_FOUND で全体が巻き戻り、もう一度削除すると成功する")
    void AC17_旧キーを読んだ削除は巻き戻り再操作で成功する(Feature feature) {
        Item item = seed(feature);
        UUID aclId = aclIdOf(item);

        // 削除と同じトランザクションで先に添付を読み、旧キーを掴んだ状態を作ってから、別スレッドで移行をコミットする
        Throwable failure = catchThrowable(() -> new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            if (feature == Feature.CHAT) {
                assertThat(chatAttachmentRepository.findById((Long) item.id()).orElseThrow().getFileKey())
                        .isEqualTo(item.oldKey());
            } else {
                assertThat(circulationAttachmentRepository.findById((Long) item.id()).orElseThrow().getFileKey())
                        .isEqualTo(item.oldKey());
            }
            inAnotherThread(() -> migrated(item));
            if (feature == Feature.CHAT) {
                chatMessageService.deleteMessage(item.messageId(), owner);
            } else {
                circulationService.removeAttachment("TEAM", teamId, item.parentId(), (Long) item.id(), owner);
            }
        }));

        assertThat(failure).as("旧キーを掴んだままの削除").isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(StorageErrorCode.ACL_NOT_FOUND));
        assertThat(committedKeys(item, aclId)).as("添付も ACL も移行後のまま").isEqualTo(allKeys(item, item.newKey()));
        assertThat(aclStatus(aclId)).as("ACL の状態").isEqualTo("CLAIMED");
        assertThat(open(item, readerOf(feature))).as("巻き戻った後も開ける").isEqualTo(opened(item.newKey()));

        assertThat(status(http(deleteRequest(item), owner))).as("もう一度削除").isEqualTo("204");
        assertThat(aclStatus(aclId)).isEqualTo("REVOKED");
    }

    @Test
    @DisplayName("AC-17 移行のコピー中に始まった回覧の添付削除は、行ロックを待ってから ACL_NOT_FOUND で巻き戻り、もう一度削除すると成功する")
    void AC17_移行と同時の回覧の添付削除はデッドロックしない() {
        Item item = seed(Feature.CIRCULATION);
        UUID aclId = aclIdOf(item);

        String deletion = deleteDuringCopy(item, true);

        assertThat(deletion).as("移行と競合した削除").isEqualTo("404 STORAGE_005");
        assertThat(errorCount(item)).as("移行側のエラー").isZero();
        assertThat(open(item, owner)).as("移行後の添付は開ける").isEqualTo(opened(item.newKey()));
        assertThat(status(http(deleteRequest(item), owner))).as("もう一度削除").isEqualTo("204");
        assertThat(aclStatus(aclId)).isEqualTo("REVOKED");
    }

    @Test
    @DisplayName("AC-17 移行のコピー中に始まった共有ファイルの削除は、行ロックを待って新キーで成功する")
    void AC17_移行と同時の共有ファイルの削除はデッドロックしない() {
        Item item = seed(Feature.FILES);
        UUID aclId = aclIdOf(item);

        String deletion = deleteDuringCopy(item, true);

        assertThat(deletion).as("移行と競合した削除").isEqualTo("204");
        assertThat(errorCount(item)).as("移行側のエラー").isZero();
        assertThat(aclKey(aclId) + " " + aclStatus(aclId)).isEqualTo(item.newKey() + " REVOKED");
    }

    @Test
    @DisplayName("AC-17 移行のコピー中にチャットのメッセージ削除が先に終わっても、移行は成功し、ACL は REVOKED のまま新キーへ移る")
    void AC17_移行と同時のメッセージ削除はデッドロックしない() {
        Item item = seed(Feature.CHAT);
        UUID aclId = aclIdOf(item);

        // メッセージの削除は添付の行を更新しないので、移行の行ロックを待たずに終わる
        String deletion = deleteDuringCopy(item, false);

        assertThat(deletion).as("移行と競合した削除").isEqualTo("204");
        assertThat(errorCount(item)).as("移行側のエラー").isZero();
        assertThat(aclKey(aclId) + " " + aclStatus(aclId)).isEqualTo(item.newKey() + " REVOKED");
    }

    // ═══════════════════════════════════════════════════════════════
    // 移行と同時の予定メディアの編集 (AC-18)
    // ═══════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "AC-18 カバー切り替え={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("AC-18 編集が予定メディアを読んだ後に移行がコミットしても、編集は旧キーを書き戻さず、両方の結果が残る")
    void AC18_旧キーを読んだ編集はキーを戻さない(boolean switchCover) {
        Item media = seed(Feature.SCHEDULE);
        // カバー切り替えは、現在のカバー（別の行）の保存も伴う
        Item cover = switchCover ? claim(scheduleMedia(media.parentId(), null)) : null;
        if (switchCover) {
            jdbc.update("UPDATE schedule_media_uploads SET is_cover = TRUE WHERE id = ?", dbId(cover.id()));
        }
        ScheduleMediaPatchRequest request = mapper.convertValue(switchCover
                ? Map.of("caption", "1301 試合後", "isCover", true)
                : Map.of("caption", "1301 試合後"), ScheduleMediaPatchRequest.class);

        // 編集と同じトランザクションで先に行を読み、旧キーを掴んだ状態を作ってから、別スレッドで移行をコミットする
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            assertThat(mediaRepository.findById((UUID) media.id()).orElseThrow().getR2Key()).isEqualTo(media.oldKey());
            inAnotherThread(() -> migrated(media));
            mediaQueryService.updateMedia(media.parentId(), (UUID) media.id(), owner, request);
        });

        assertSoftly(s -> {
            s.assertThat(committedKeys(media, aclIdByKey(media.newKey()))).as("編集した行の 本体・ACL のキー")
                    .isEqualTo(allKeys(media, media.newKey()));
            s.assertThat(mediaColumn(media, "caption")).as("キャプション").isEqualTo("1301 試合後");
            s.assertThat(open(media, member)).as("編集した行は一覧に出る").isEqualTo(opened(media.newKey()));
            if (switchCover) {
                s.assertThat(mediaColumn(media, "is_cover")).as("新しいカバー").isEqualTo("1");
                s.assertThat(mediaColumn(cover, "is_cover")).as("元のカバー").isEqualTo("0");
                s.assertThat(keyOf(cover)).as("元のカバーの本体のキー").isEqualTo(cover.newKey());
                s.assertThat(open(cover, member)).as("元のカバーは一覧に出る").isEqualTo(opened(cover.newKey()));
            }
        });
    }

    @Test
    @DisplayName("AC-18 移行のコピー中に始まった予定メディアの編集は、行ロックを待ってから成功し、新キーと新しいキャプションが残る")
    void AC18_移行と同時の編集は両方の結果が残る() {
        Item media = seed(Feature.SCHEDULE);
        UUID aclId = aclIdOf(media);

        String update = requestDuringCopy(media, () -> status(http(json(
                patch("/api/v1/schedules/{s}/media/{m}", media.parentId(), media.id()),
                Map.of("caption", "1301 移行中")), owner)), true);

        assertThat(update).as("移行と競合した編集").isEqualTo("200");
        assertSoftly(s -> {
            s.assertThat(errorCount(media)).as("移行側のエラー").isZero();
            s.assertThat(committedKeys(media, aclId)).as("本体・ACL のキー").isEqualTo(allKeys(media, media.newKey()));
            s.assertThat(mediaColumn(media, "caption")).as("キャプション").isEqualTo("1301 移行中");
            s.assertThat(open(media, member)).as("一覧に出る").isEqualTo(opened(media.newKey()));
        });
    }

    @Test
    @DisplayName("AC-18 時間割メモの削除が添付を読んだ後に移行がコミットしても、論理削除は旧キーを書き戻さない")
    void AC18_旧キーを読んだメモ添付の削除はキーを戻さない() {
        Item note = seed(Feature.NOTES);
        // 削除は本人の容量の契約を減算する
        subscribe("PERSONAL", owner);

        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            assertThat(noteAttachmentRepository.findById((Long) note.id()).orElseThrow().getR2ObjectKey())
                    .isEqualTo(note.oldKey());
            inAnotherThread(() -> migrated(note));
            noteAttachmentService.delete((Long) note.id(), owner);
        });

        assertSoftly(s -> {
            s.assertThat(committedValue("SELECT deleted_at IS NOT NULL FROM " + Feature.NOTES.table + " WHERE id = ?",
                    note.id())).as("論理削除済み").isEqualTo("1");
            s.assertThat(keyOf(note)).as("本体のキー").isEqualTo(note.newKey());
            s.assertThat(errorCount(note)).as("エラーの件数").isZero();
        });
    }

    private UUID aclIdByKey(String key) {
        return aclRepository.findByFileKey(key).orElseThrow().getId();
    }

    private static String mediaColumn(Item media, String column) {
        return committedValue("SELECT " + column + " FROM schedule_media_uploads WHERE id = ?", media.id());
    }

    /**
     * 移行のコピー中（移行が対象行をロックしている間）に、別スレッドで削除の API を呼ぶ。
     *
     * @param waitsForRow true なら削除が対象行のロック待ちに入ったことを観測してからコピーを終え、false なら削除の完了を待つ
     * @return 削除の応答
     */
    private String deleteDuringCopy(Item item, boolean waitsForRow) {
        return requestDuringCopy(item, () -> status(http(deleteRequest(item), owner)), waitsForRow);
    }

    /** {@link #deleteDuringCopy} と同じ重ね方で、任意の操作を呼ぶ。 */
    private String requestDuringCopy(Item item, Supplier<String> request, boolean waitsForRow) {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        AtomicReference<Future<String>> response = new AtomicReference<>();
        AtomicReference<String> precondition = new AtomicReference<>("コピーが呼ばれていない");
        try {
            stubCopy(src -> {
                if (!src.equals(item.oldKey())) {
                    return;
                }
                Future<String> running = pool.submit(request::get);
                response.set(running);
                if (waitsForRow) {
                    await("操作が行ロック待ちに入る").atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(50))
                            .until(() -> running.isDone() || rowLockWaits(item.feature().table) > 0);
                    precondition.set(running.isDone() ? "ロックを待たずに終わった" : "成立");
                } else {
                    getWithin60Seconds(running);
                    precondition.set("成立");
                }
            });
            run(item.feature());
            assertThat(precondition.get()).as("前提: 操作と移行が重なった").isEqualTo("成立");
            assertThat(keyOf(item)).as("前提: 本体は移行された").isIn(item.newKey(), null);
            return getWithin60Seconds(response.get());
        } finally {
            pool.shutdownNow();
        }
    }

    private static int rowLockWaits(String table) {
        String sql = "SELECT COUNT(*) FROM performance_schema.data_lock_waits w JOIN performance_schema.data_locks l "
                + "ON l.ENGINE = w.ENGINE AND l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID "
                + "WHERE l.OBJECT_SCHEMA = DATABASE() AND l.LOCK_TYPE = 'RECORD' AND l.OBJECT_NAME = ?";
        return Integer.parseInt(committedValue(sql, table));
    }

    private void inAnotherThread(Runnable action) {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            getWithin60Seconds(pool.submit(action, "完了"));
        } finally {
            pool.shutdownNow();
        }
    }

    private static String getWithin60Seconds(Future<String> future) {
        try {
            return future.get(60, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        } catch (Exception e) {
            throw new AssertionError("別スレッドの処理に失敗: " + e, e);
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 検体の作成
    // ═══════════════════════════════════════════════════════════════

    private static Stream<Feature> aclFeatures() {
        return Arrays.stream(Feature.values()).filter(Feature::usesAcl);
    }

    private Long team(String name) {
        return TeamOrgFixtureHelper.insertTeam(em, name, "w1301-" + UUID.randomUUID().toString().substring(0, 8));
    }

    private Long user(Long belongsTo, boolean admin) {
        Long id = 9_261_224_100_000L + ThreadLocalRandom.current().nextLong(100_000_000L);
        MembershipTestHelper.insertActiveUser(em, id);
        MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, belongsTo, RoleKind.MEMBER);
        if (admin) {
            MembershipTestHelper.insertUserRole(em, id, "ADMIN", belongsTo, null);
        }
        return id;
    }

    /** 版の追加・削除の計上先になる、チームの容量の契約。 */
    private void subscribe() {
        subscribe("TEAM", teamId);
    }

    /** 容量の契約を1件作る。 */
    private void subscribe(String scopeType, Long scopeId) {
        Long planId = planRepository.save(StoragePlanEntity.builder().name("1301 試練").scopeLevel(scopeType)
                .includedBytes(1_000_000L).priceMonthly(BigDecimal.ZERO).isDefault(false).sortOrder((short) 99)
                .build()).getId();
        cleanups.add(() -> jdbc.update("DELETE FROM storage_plans WHERE id = ?", planId));
        Long subscriptionId = subscriptionRepository.save(StorageSubscriptionEntity.builder().scopeType(scopeType)
                .scopeId(scopeId).planId(planId).usedBytes(10 * FILE_SIZE).fileCount(10).build()).getId();
        cleanups.add(() -> {
            jdbc.update("DELETE FROM storage_usage_logs WHERE subscription_id = ?", subscriptionId);
            jdbc.update("DELETE FROM storage_subscriptions WHERE id = ?", subscriptionId);
        });
    }

    /** 利用者が開ける状態の添付（本体・版・束縛済みの ACL）を旧パスで作る。 */
    private Item seed(Feature feature) {
        Item item = seedRow(feature);
        return feature.usesAcl() ? claim(item) : item;
    }

    private Item seedRow(Feature feature) {
        return seedRow(feature, null);
    }

    /** ACL の無い添付を旧パスで作る。newKeyLength を指定すると、新キーがその長さになるよう名前を伸ばす。 */
    private Item seedRow(Feature feature, Integer newKeyLength) {
        String scope = "TEAM/" + teamId + "/";
        return switch (feature) {
            case CHAT -> {
                String rest = padded("chat/" + scope, "/file.png", newKeyLength);
                yield chat("chat/" + rest, "chat/" + scope + rest);
            }
            case FILES -> {
                String rest = padded("files/" + scope, ".pdf", newKeyLength);
                Long folderId = folderRepository.save(SharedFolderEntity.builder().scopeType(FileScopeType.TEAM)
                        .teamId(teamId).name("1301 " + UUID.randomUUID()).createdBy(owner).build()).getId();
                cleanups.add(() -> jdbc.update("DELETE FROM shared_folders WHERE id = ?", folderId));
                Long fileId = file(folderId, "files/" + rest);
                Long versionId = version(fileId, 1, "files/" + rest);
                yield new Item(feature, fileId, versionId, folderId, null, "files/" + rest, "files/" + scope + rest);
            }
            case CIRCULATION -> {
                Long documentId = documentRepository.save(CirculationDocumentEntity.builder().scopeType("TEAM")
                        .scopeId(teamId).createdBy(owner).title("1301 回覧").body("本文").attachmentCount(1)
                        .build()).getId();
                cleanups.add(() -> jdbc.update("DELETE FROM circulation_documents WHERE id = ?", documentId));
                String rest = documentId + "/" + padded("circulation/" + scope + documentId + "/", "", newKeyLength);
                Long id = circulationAttachmentRepository.save(CirculationAttachmentEntity.builder()
                        .documentId(documentId).fileKey("circulation/" + rest).originalFilename("doc.pdf")
                        .fileSize(FILE_SIZE).mimeType("application/pdf").build()).getId();
                deleteRowAfterwards(feature, id);
                yield new Item(feature, id, null, documentId, null, "circulation/" + rest, "circulation/" + scope + rest);
            }
            case SCHEDULE -> {
                Long scheduleId = scheduleRepository.save(ScheduleEntity.builder().teamId(teamId).title("1301 練習試合")
                        .startAt(LocalDateTime.of(2027, 6, 1, 9, 0)).eventType(EventType.PRACTICE)
                        .visibility(ScheduleVisibility.MEMBERS_ONLY).minViewRole(MinViewRole.MEMBER_PLUS)
                        .status(ScheduleStatus.SCHEDULED).createdBy(owner).build()).getId();
                cleanups.add(() -> jdbc.update("DELETE FROM schedules WHERE id = ?", scheduleId));
                yield scheduleMedia(scheduleId, newKeyLength);
            }
            case NOTES -> {
                String base = owner + "/timetable-notes/";
                String rest = base + padded("user/PERSONAL/" + base, ".png", newKeyLength);
                Long id = noteAttachmentRepository.save(TimetableSlotUserNoteAttachmentEntity.builder()
                        .noteId(ThreadLocalRandom.current().nextLong(1, 1_000_000_000L)).userId(owner)
                        .r2ObjectKey("user/" + rest).originalFilename("note.png").mimeType("image/png")
                        .sizeBytes(FILE_SIZE).build()).getId();
                deleteRowAfterwards(feature, id);
                yield new Item(feature, id, null, null, null, "user/" + rest, "user/PERSONAL/" + rest);
            }
        };
    }

    /** 予定にメディアを1件、旧パスで作る。 */
    private Item scheduleMedia(Long scheduleId, Integer newKeyLength) {
        String scope = "TEAM/" + teamId + "/";
        String rest = scheduleId + "/" + padded("schedules/" + scope + scheduleId + "/", ".png", newKeyLength);
        UUID id = mediaRepository.save(ScheduleMediaUploadEntity.builder().scheduleId(scheduleId)
                .uploaderId(owner).r2Key("schedules/" + rest).fileName("a.png").fileSize(FILE_SIZE)
                .contentType("image/png").build()).getId();
        deleteRowAfterwards(Feature.SCHEDULE, id);
        return new Item(Feature.SCHEDULE, id, null, scheduleId, null, "schedules/" + rest, "schedules/" + scope + rest);
    }

    /** 一意な名前＋接尾辞。newKeyLength があれば prefix を含めた長さがそれになるまで伸ばす。 */
    private static String padded(String prefix, String suffix, Integer newKeyLength) {
        String name = UUID.randomUUID().toString();
        int padding = newKeyLength == null ? 0 : newKeyLength - prefix.length() - name.length() - suffix.length();
        // チャットは「uuid/ファイル名」の2段なので、伸ばす分は最後の段（拡張子の直前）に入れる
        int dot = suffix.lastIndexOf('.');
        return dot < 0 ? name + "a".repeat(padding)
                : name + suffix.substring(0, dot) + "a".repeat(padding) + suffix.substring(dot);
    }

    /** owner と member が参加するチャンネルに、owner の投稿とその添付を作る。 */
    private Item chat(String oldKey, String newKey) {
        Long channelId = channelRepository.save(ChatChannelEntity.builder().channelType(ChannelType.TEAM_PUBLIC)
                .teamId(teamId).name("1301").createdBy(owner).build()).getId();
        cleanups.add(() -> {
            jdbc.update("DELETE FROM chat_channel_members WHERE channel_id = ?", channelId);
            jdbc.update("DELETE FROM chat_messages WHERE channel_id = ?", channelId);
            jdbc.update("DELETE FROM chat_channels WHERE id = ?", channelId);
        });
        channelMemberRepository.save(ChatChannelMemberEntity.builder().channelId(channelId).userId(owner)
                .role(ChannelMemberRole.OWNER).build());
        channelMemberRepository.save(ChatChannelMemberEntity.builder().channelId(channelId).userId(member).build());
        Long messageId = messageRepository.save(ChatMessageEntity.builder().channelId(channelId).senderId(owner)
                .body("1301").build()).getId();
        Long id = chatAttachmentRepository.save(ChatMessageAttachmentEntity.builder().messageId(messageId)
                .fileKey(oldKey).fileName("file.png").fileSize(FILE_SIZE).contentType("image/png").build()).getId();
        deleteRowAfterwards(Feature.CHAT, id);
        return new Item(Feature.CHAT, id, null, channelId, messageId, oldKey, newKey);
    }

    private Long file(Long folderId, String key) {
        Long id = fileRepository.save(SharedFileEntity.builder().folderId(folderId).name("doc-" + UUID.randomUUID() + ".pdf")
                .fileKey(key).fileSize(FILE_SIZE).contentType("application/pdf").createdBy(owner).build()).getId();
        cleanups.add(() -> {
            jdbc.update("DELETE FROM shared_file_links WHERE file_id = ?", id);
            jdbc.update("DELETE FROM shared_file_versions WHERE file_id = ?", id);
            jdbc.update("DELETE FROM shared_files WHERE id = ?", id);
        });
        return id;
    }

    private Long version(Long fileId, int number, String key) {
        return versionRepository.save(SharedFileVersionEntity.builder().fileId(fileId).versionNumber(number)
                .fileKey(key).fileSize(FILE_SIZE).contentType("application/pdf").uploadedBy(owner).build()).getId();
    }

    private void deleteRowAfterwards(Feature feature, Object id) {
        cleanups.add(() -> jdbc.update("DELETE FROM " + feature.table + " WHERE id = ?", dbId(id)));
    }

    /** 本番のアップロードと同じ手順（登録 → 束縛）で、添付に ACL を付ける。ACL は持ち主の ID で後始末する。 */
    private Item claim(Item item) {
        claim(item.oldKey(), item.feature(), item.parentId(), item.bindingKey());
        return item;
    }

    private UUID claim(String key, Feature feature, Long parentId, String bindingKey) {
        StorageAclScope scope = StorageAclScope.team(teamId);
        StorageAclContentReference parent = new StorageAclContentReference(feature.parentType, parentId.toString());
        storageAclService.registerPending(key, owner, scope, "image/png", Duration.ofMinutes(15), parent);
        storageAclService.claimPending(key, owner, scope, parent,
                new StorageAclAttachmentBinding(feature.bindingType, bindingKey));
        return aclRepository.findByFileKey(key).orElseThrow().getId();
    }

    /** 本番の手順では作れない組み合わせの ACL を直接置く。 */
    private UUID saveAcl(String key, Item item, StorageAclMode mode, StorageAclStatus status,
                         String bindingType, String bindingKey) {
        return aclRepository.save(StorageAclEntity.builder().fileKey(key).ownerId(owner)
                .scopeType(StorageAclScopeType.TEAM).scopeKey(teamId.toString()).aclMode(mode).contentType("image/png")
                .parentContentReferenceType(item.feature().parentType).parentContentReferenceKey(item.parentId().toString())
                .attachmentBindingType(bindingType).attachmentBindingKey(bindingKey)
                .status(status).expiresAt(Instant.now().plusSeconds(3600)).build()).getId();
    }

    private static StorageAclAttachmentBinding bindingOf(Item item) {
        return new StorageAclAttachmentBinding(item.feature().bindingType, item.bindingKey());
    }

    // ═══════════════════════════════════════════════════════════════
    // 移行の実行・失敗の注入
    // ═══════════════════════════════════════════════════════════════

    private long run(Feature feature) {
        return switch (feature) {
            case CHAT -> service.migrateChatAttachments();
            case FILES -> service.migrateSharedFiles();
            case CIRCULATION -> service.migrateCirculationAttachments();
            case SCHEDULE -> service.migrateScheduleMedia();
            case NOTES -> service.migrateTimetableNoteAttachments();
        };
    }

    /** 移行を実行し、本体の行が新キーになったことを前提として確かめる。 */
    private void migrated(Item item) {
        run(item.feature());
        assertThat(keyOf(item)).as("前提: 本体の行は移行された").isEqualTo(item.newKey());
    }

    /** 新パスになっている行の総数（他のテストが残した行を含む）。 */
    private long migratedTotal(Feature feature) {
        String label = switch (feature) {
            case CHAT -> "CHAT";
            case FILES -> "FILE_SHARING";
            case CIRCULATION -> "CIRCULATION";
            case SCHEDULE -> "SCHEDULE_MEDIA";
            case NOTES -> "PERSONAL_TIMETABLE_NOTES";
        };
        return service.getStatus().migratedByFeature().get(label);
    }

    private void stubCopy(Consumer<String> onCopy) {
        doAnswer(invocation -> {
            onCopy.accept(invocation.getArgument(0));
            return null;
        }).when(r2StorageService).copyObject(any(), any());
    }

    private static void throwBeforeCommit() {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void beforeCommit(boolean readOnly) {
                throw new IllegalStateException(INJECTED);
            }
        });
    }

    /**
     * 指定したキーの行の更新を DB のトリガーで失敗させる（どんな SQL で更新しても失敗する）。
     *
     * @return トリガーを外す処理（後始末にも登録済み）
     */
    private Runnable rejectKeyUpdate(String table, String key) {
        String trigger = "trg_1301_" + UUID.randomUUID().toString().replace("-", "");
        executeCommitted("CREATE TRIGGER " + trigger + " BEFORE UPDATE ON " + table + " FOR EACH ROW BEGIN "
                + "IF OLD.file_key = '" + key + "' THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = '1301 injected'; "
                + "END IF; END");
        Runnable drop = () -> executeCommitted("DROP TRIGGER IF EXISTS " + trigger);
        cleanups.add(drop);
        return drop;
    }

    // ═══════════════════════════════════════════════════════════════
    // 利用者の操作（本番の API）
    // ═══════════════════════════════════════════════════════════════

    /** 移行の前後を比べる、正規の閲覧者。下書きの回覧と時間割メモは本人だけが開ける。 */
    private Long readerOf(Feature feature) {
        return feature == Feature.CIRCULATION || feature == Feature.NOTES ? owner : member;
    }

    /** 開けたときの {@link #open} の結果。 */
    private static String opened(String key) {
        return "200 " + key;
    }

    /** 利用者として添付を開く（または一覧から探す）。開けたら「200 キー」、開けなければ状態とエラーコードか「200 一覧に無い」。 */
    private String open(Item item, Long actor) {
        return switch (item.feature()) {
            case FILES -> outcome(http(get("/api/v1/files/{id}/download-url", item.id()), actor),
                    data -> keyIn(data.path("downloadUrl")));
            case CHAT -> {
                try {
                    yield "200 " + chatMessageService.generateAttachmentDownloadUrl(keyOf(item), actor,
                            Duration.ofMinutes(5)).substring(URL_PREFIX.length());
                } catch (BusinessException e) {
                    yield "40x " + e.getErrorCode().getCode();
                }
            }
            case CIRCULATION -> outcome(http(get("/api/v1/circulations/{d}/attachments", item.parentId()), actor),
                    data -> listed(data, item, "fileKey"));
            case SCHEDULE -> outcome(http(get("/api/v1/schedules/{s}/media", item.parentId()), actor),
                    data -> listed(data.path("items"), item, "url"));
            case NOTES -> outcome(http(get("/api/v1/me/timetable-slot-notes/attachments/{id}/download-url", item.id()),
                    actor), data -> keyIn(data.path("download_url")));
        };
    }

    private static String listed(JsonNode items, Item item, String keyField) {
        for (JsonNode node : items) {
            if (node.path("id").asText().equals(item.id().toString())) {
                return keyIn(node.path(keyField));
            }
        }
        return "一覧に無い";
    }

    private static String keyIn(JsonNode urlOrKey) {
        String text = urlOrKey.asText();
        return text.startsWith(URL_PREFIX) ? text.substring(URL_PREFIX.length()) : text;
    }

    private List<Object> listedFileIds(Long folderId, Long actor) {
        MvcResult result = http(get("/api/v1/files").param("folderId", folderId.toString()), actor);
        assertThat(status(result)).as("一覧の応答").isEqualTo("200");
        List<Object> ids = new ArrayList<>();
        body(result).path("data").forEach(node -> ids.add(node.path("id").asLong()));
        return ids;
    }

    private MockHttpServletRequestBuilder deleteRequest(Item item) {
        return switch (item.feature()) {
            case CHAT -> delete("/api/v1/chat/messages/{id}", item.messageId());
            case CIRCULATION -> delete("/api/v1/circulations/{d}/attachments/{a}", item.parentId(), item.id());
            case FILES -> delete("/api/v1/files/{id}", item.id());
            default -> throw new IllegalArgumentException(item.feature().name());
        };
    }

    /** チームの管理者として、ダウンロードを許可した共有リンクを発行する。 */
    private String issueLink(Item file) {
        MvcResult issued = http(json(post("/api/v1/files/{id}/links", file.id()), Map.of(
                "expiresAt", LocalDateTime.now().plusDays(3).withNano(0).toString(), "downloadAllowed", true)), owner);
        assertThat(status(issued)).as("前提: 共有リンクの発行").isEqualTo("201");
        return body(issued).path("data").path("token").asText();
    }

    private String openLink(String token) {
        return outcome(http(post("/api/v1/public/file-links/{t}/download-url", token), null),
                data -> keyIn(data.path("downloadUrl")));
    }

    private String accessLink(String token) {
        return status(http(post("/api/v1/public/file-links/{t}/access", token), null));
    }

    private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, Object body) {
        try {
            return request.contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** actor が null なら未ログイン。 */
    private MvcResult http(MockHttpServletRequestBuilder request, Long actor) {
        try {
            if (actor != null) {
                request.header("Authorization", "Bearer " + tokens.issueAccessToken(actor, List.of("MEMBER")));
            }
            return mvc.perform(request).andReturn();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private JsonNode body(MvcResult result) {
        try {
            return mapper.readTree(result.getResponse().getContentAsByteArray());
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private String outcome(MvcResult result, java.util.function.Function<JsonNode, String> onSuccess) {
        return result.getResponse().getStatus() == 200
                ? "200 " + onSuccess.apply(body(result).path("data")) : status(result);
    }

    /** 状態。失敗ならエラーコードを付ける。 */
    private String status(MvcResult result) {
        int status = result.getResponse().getStatus();
        return status < 400 ? String.valueOf(status)
                : status + " " + body(result).path("error").path("code").asText("(コードなし)");
    }

    // ═══════════════════════════════════════════════════════════════
    // DB の観測
    // ═══════════════════════════════════════════════════════════════

    private static Object dbId(Object id) {
        if (id instanceof UUID uuid) {
            return ByteBuffer.allocate(16).putLong(uuid.getMostSignificantBits())
                    .putLong(uuid.getLeastSignificantBits()).array();
        }
        return id;
    }

    private String keyOf(Item item) {
        return committedValue(keySql(item.feature()), item.id());
    }

    private static String keySql(Feature feature) {
        return "SELECT " + feature.keyColumn + " FROM " + feature.table + " WHERE id = ?";
    }

    private String versionKey(Long versionId) {
        return committedValue("SELECT file_key FROM shared_file_versions WHERE id = ?", versionId);
    }

    private String aclKey(UUID aclId) {
        return committedValue("SELECT file_key FROM storage_acls WHERE id = ?", aclId);
    }

    private String aclStatus(UUID aclId) {
        return committedValue("SELECT status FROM storage_acls WHERE id = ?", aclId);
    }

    /** 添付に束縛された ACL の ID（移行前に、旧キーで引く）。 */
    private UUID aclIdOf(Item item) {
        return aclRepository.findByFileKey(item.oldKey()).orElseThrow().getId();
    }

    private Map<String, Object> aclRow(UUID aclId, String... ignoredColumns) {
        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM storage_acls WHERE id = ?", dbId(aclId));
        row.remove("id");
        List.of(ignoredColumns).forEach(row::remove);
        return row;
    }

    private static Map<String, String> allKeys(Item item, String key) {
        Map<String, String> keys = new LinkedHashMap<>();
        keys.put("本体", key);
        if (item.feature() == Feature.FILES) {
            keys.put("版", key);
        }
        keys.put("ACL", key);
        return keys;
    }

    private Map<String, String> committedKeys(Item item, UUID aclId) {
        Map<String, String> keys = new LinkedHashMap<>();
        keys.put("本体", keyOf(item));
        if (item.feature() == Feature.FILES) {
            keys.put("版", versionKey(item.versionId()));
        }
        keys.put("ACL", aclKey(aclId));
        return keys;
    }

    private long errorCount(Item item) {
        return errorCount(item, "");
    }

    private long unresolvedErrorCount(Item item) {
        return errorCount(item, " AND resolved_at IS NULL");
    }

    private long errorCount(Item item, String condition) {
        String column = item.id() instanceof UUID ? "reference_uuid" : "reference_id";
        return Long.parseLong(committedValue("SELECT COUNT(*) FROM storage_migration_errors WHERE reference_type = '"
                + item.feature().table + "' AND " + column + " = ?" + condition, item.id()));
    }

    /** アプリの接続プールとは別の接続で、コミット済みの値を1つ読む。行が無ければ null。 */
    private static String committedValue(String sql, Object parameter) {
        try (Connection connection = newConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, dbId(parameter));
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getString(1) : null;
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void executeCommitted(String sql) {
        try (Connection connection = newConnection(); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 行ロックの待ちを performance_schema で観測するため root で接続する。 */
    private static Connection newConnection() throws SQLException {
        return DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
    }
}
