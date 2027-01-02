package com.mannschaft.app.dashboard;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mannschaft.app.common.storage.MediaUrlResolver;
import com.mannschaft.app.common.storage.StorageService;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.contact.entity.ContactRequestBlockEntity;
import com.mannschaft.app.contact.entity.ContactRequestEntity;
import com.mannschaft.app.contact.repository.ContactRequestBlockRepository;
import com.mannschaft.app.contact.repository.ContactRequestRepository;
import com.mannschaft.app.dashboard.entity.ChatContactFolderEntity;
import com.mannschaft.app.dashboard.entity.ChatContactFolderItemEntity;
import com.mannschaft.app.dashboard.repository.ChatContactFolderItemRepository;
import com.mannschaft.app.dashboard.repository.ChatContactFolderRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.N1SeedSupport;
import com.mannschaft.app.user.entity.UserBlockEntity;
import com.mannschaft.app.user.repository.UserBlockRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261231-2005: 連絡先の関係が無い相手の姓名・ハンドル・アイコンを、連絡先フォルダへの登録を通じて
 * 見られないようにする契約テスト（試練・受け入れ条件 AC-1〜AC-22）。
 *
 * <p>成立・招待・ブロック・解除は、実際の API を通して作る。DB へ直接入れるのは、API では作れなくなる
 * 「既存の不正な行」と「記録の無い既存の双方向の行」、および性能の比較用データだけ。</p>
 *
 * <p>関係の無い相手への応答は、不在の利用者 ID への応答と status・本文（時刻等の可変項目を除く）まで一致させる。</p>
 *
 * <p>試験スキーマはエンティティから作られ、本番の一意制約（V13.002・V12.010）が無い。一意制約に当たって 500 になる
 * 実装を見逃さないため、同じ制約をこのクラスの間だけ張る。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("連絡先の関係が無い相手の秘匿（CMP-261231-2005）")
class ContactRelationConcealmentContractIT extends AbstractMySqlIntegrationTest {

    private static final long MISSING_USER_ID = 987_654_321L;
    private static final String NOT_FOUND_CODE = "DASHBOARD_016";
    private static final Map<String, String> PRODUCTION_UNIQUE_KEYS = Map.of(
            "contact_requests", "uq_cr_pair_pending (requester_id, target_id, status)",
            "chat_contact_folder_items", "uq_ccfi_folder_item (folder_id, item_type, item_id)");
    private static final List<String> CREATED_KEYS = new ArrayList<>();

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private ChatContactFolderRepository folderRepository;
    @Autowired private ChatContactFolderItemRepository itemRepository;
    @Autowired private ContactRequestRepository requestRepository;
    @Autowired private UserBlockRepository blockRepository;
    @Autowired private ContactRequestBlockRepository requestBlockRepository;
    @Autowired private MediaUrlResolver mediaUrlResolver;
    @PersistenceContext private EntityManager em;

    private Person me;
    private Person friend;
    private Person stranger;
    private Long folder1;
    private Long folder2;
    private Object originalStorageService;

    /** 応答本文に漏れていないかを探す目印（姓・名・ハンドル・アイコンのキー）を持つ利用者。 */
    private record Person(Long id, String lastName, String firstName, String handle, String avatarKey) {
        List<String> markers() {
            return List.of(lastName, firstName, handle, avatarKey);
        }
    }

    @BeforeAll
    static void addProductionUniqueKeys(@Autowired JdbcTemplate jdbc) {
        PRODUCTION_UNIQUE_KEYS.forEach((table, definition) -> {
            String key = definition.substring(0, definition.indexOf(' '));
            Integer existing = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.statistics "
                    + "WHERE table_schema = DATABASE() AND table_name = ? AND index_name = ?", Integer.class, table, key);
            if (existing != null && existing == 0) {
                jdbc.execute("ALTER TABLE " + table + " ADD UNIQUE KEY " + definition);
                CREATED_KEYS.add("ALTER TABLE " + table + " DROP INDEX " + key);
            }
        });
    }

    @AfterAll
    static void dropCreatedUniqueKeys(@Autowired JdbcTemplate jdbc) {
        CREATED_KEYS.forEach(jdbc::execute);
        CREATED_KEYS.clear();
    }

    /**
     * アイコンの URL の署名元を、キーを含む決め打ちの URL を返す代役にする。実物は資格情報の無い環境（CI）で署名に失敗し、
     * URL が null に縮退して、アイコンが「出る」「出ない」の検査が成り立たなくなる。
     */
    @BeforeEach
    void stubAvatarUrlSigner() {
        StorageService signer = mock(StorageService.class);
        when(signer.generateDownloadUrl(anyString(), any(Duration.class)))
                .thenAnswer(call -> "https://media.example.invalid/" + call.getArgument(0, String.class));
        Object resolver = AopTestUtils.getUltimateTargetObject(mediaUrlResolver);
        originalStorageService = ReflectionTestUtils.getField(resolver, "storageService");
        ReflectionTestUtils.setField(resolver, "storageService", signer);
    }

    /** 共有コンテキストの Bean なので、必ず元に戻す。 */
    @AfterEach
    void restoreAvatarUrlSigner() {
        Object resolver = AopTestUtils.getUltimateTargetObject(mediaUrlResolver);
        ReflectionTestUtils.setField(resolver, "storageService", originalStorageService);
    }

    @BeforeEach
    void setUp() {
        me = insertPerson();
        friend = insertPerson();
        stranger = insertPerson();
        folder1 = saveFolder(me.id(), "仕事", 0);
        folder2 = saveFolder(me.id(), "友人", 1);
        N1SeedSupport seed = new N1SeedSupport(em);
        // 所属の異なる相手（別テナント）。連絡先の関係は所属では生まれない
        MembershipTestHelper.insertMembership(em, me.id(), ScopeType.TEAM, seed.team("連絡先秘匿A", null), RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, stranger.id(), ScopeType.TEAM, seed.team("連絡先秘匿B", null),
                RoleKind.MEMBER);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 正常系
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-1: 申請が承認済みの相手は、双方とも登録・移動でき、姓名・ハンドル・アイコンが従来どおり出る")
    void ac1_承認済みの相手は従来どおり() throws Exception {
        establishByRequest(me, friend);
        assertShown(me, friend);
        assertShown(friend, me);

        assertOk(assign(me, folder2, "CONTACT", friend.id()));
        assertThat(contactFolderIds(me, friend.id())).containsExactly(folder2);
        assertShown(me, friend);

        assertBulk(bulk(me, folder1, friend.id()), 1, 0);
        assertThat(contactFolderIds(me, friend.id())).containsExactly(folder1);
        assertShown(me, friend);

        // 申請された側も自分のフォルダ間で移動できる
        Long friendFolder = saveFolder(friend.id(), "移動先", 9);
        assertOk(assign(friend, friendFolder, "CONTACT", me.id()));
        assertThat(contactFolderIds(friend, me.id())).containsExactly(friendFolder);
        assertShown(friend, me);
    }

    @Test
    @DisplayName("AC-1: 自分側だけ削除した承認済みの相手は、もう一度登録できる")
    void ac1_削除後も登録し直せる() throws Exception {
        establishByRequest(me, friend);
        assertThat(status(perform(me, delete("/api/v1/contacts/{id}", friend.id())))).isEqualTo(204);
        assertThat(contactFolderIds(me, friend.id())).isEmpty();

        assertOk(assign(me, folder2, "CONTACT", friend.id()));
        assertShown(me, friend);
    }

    @Test
    @DisplayName("AC-2: 招待リンクで成立した相手は、使った側・発行側とも登録・移動でき、ACCEPTED/INVITE_URL の記録が1件残る")
    void ac2_招待リンクで成立した相手も同じ() throws Exception {
        long tokenId = establishByInvite(friend, me);

        assertShown(me, friend);
        assertShown(friend, me);
        assertOk(assign(me, folder2, "CONTACT", friend.id()));
        assertBulk(bulk(me, folder1, friend.id()), 1, 0);
        Long friendFolder = saveFolder(friend.id(), "移動先", 9);
        assertOk(assign(friend, friendFolder, "CONTACT", me.id()));
        assertBulk(bulk(friend, friendFolder, me.id()), 1, 0);
        assertShown(me, friend);
        assertShown(friend, me);

        assertInviteRecord(me, friend, tokenId);
    }

    @ParameterizedTest(name = "AC-2: 発行側が削除={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("AC-2: 招待リンクで成立した相手が自分側だけ削除しても、残った側では表示・移動できる")
    void ac2_相手が削除しても残った側に出る(boolean issuerDeletes) throws Exception {
        establishByInvite(friend, me);
        Person deleter = issuerDeletes ? friend : me;
        Person remaining = issuerDeletes ? me : friend;
        assertThat(status(perform(deleter, delete("/api/v1/contacts/{id}", remaining.id())))).isEqualTo(204);

        assertShown(remaining, deleter);
        Long destination = saveFolder(remaining.id(), "移動先", 9);
        assertOk(assign(remaining, destination, "CONTACT", deleter.id()));
        assertThat(contactFolderIds(remaining, deleter.id())).containsExactly(destination);
        assertShown(remaining, deleter);
        // 記録が残っているので、削除した側も登録し直せる
        assertOk(assign(deleter, saveFolder(deleter.id(), "再登録", 8), "CONTACT", remaining.id()));
        assertShown(deleter, remaining);
    }

    @Test
    @DisplayName("AC-2: 同じ向きに PENDING があるとき招待リンクで成立すると、その行が ACCEPTED になり重複しない")
    void ac2_同じ向きのPENDINGは承認済みになる() throws Exception {
        sendRequest(me, friend);
        Long requestId = requestsBetween(me, friend).get(0).getId();
        assertThat(requestStatuses(me, friend)).containsExactly("PENDING");

        establishByInvite(friend, me);

        List<ContactRequestEntity> rows = requestsBetween(me, friend);
        assertThat(rows).extracting(ContactRequestEntity::getStatus).containsExactly("ACCEPTED");
        assertThat(rows.get(0).getId()).isEqualTo(requestId);
        assertThat(rows.get(0).getRespondedAt()).isNotNull();
        assertShown(me, friend);
        assertShown(friend, me);
    }

    @ParameterizedTest(name = "AC-2: 既存の申請は招待を使う側から={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("AC-2: どちら向きかに ACCEPTED があれば、招待リンクを使っても記録は増えない")
    void ac2_承認済みがあれば記録は増えない(boolean sameDirection) throws Exception {
        if (sameDirection) {
            establishByRequest(me, friend);
        } else {
            establishByRequest(friend, me);
        }
        Long recordId = requestsBetween(me, friend).get(0).getId();

        establishByInvite(friend, me);

        assertThat(requestsBetween(me, friend)).extracting(ContactRequestEntity::getId).containsExactly(recordId);
        assertShown(me, friend);
        assertShown(friend, me);
    }

    @Test
    @DisplayName("AC-3: 申請の記録が無い既存の双方向の行だけでも、表示・移動できる")
    void ac3_記録の無い双方向の行でも使える() throws Exception {
        saveContact(folder1, friend.id(), null);
        saveContact(saveFolder(friend.id(), "相手", 0), me.id(), null);
        assertThat(requestsBetween(me, friend)).isEmpty();

        assertShown(me, friend);
        assertShown(friend, me);
        assertOk(assign(me, folder2, "CONTACT", friend.id()));
        assertThat(contactFolderIds(me, friend.id())).containsExactly(folder2);
        assertBulk(bulk(me, folder1, friend.id()), 1, 0);
        assertThat(contactFolderIds(me, friend.id())).containsExactly(folder1);
        assertShown(me, friend);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 登録の拒否
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-4: 関係の無い利用者（別テナント・同じチーム）の登録は、不在の利用者と同一の404で行ができない")
    void ac4_無関係の相手は登録できない() throws Exception {
        assertAssignConcealed(me, stranger);

        // 同じチームに所属しているだけの相手も、連絡先の関係ではない
        Person teammate = insertPerson();
        Long teamId = new N1SeedSupport(em).team("連絡先秘匿C", null);
        MembershipTestHelper.insertMembership(em, me.id(), ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, teammate.id(), ScopeType.TEAM, teamId, RoleKind.MEMBER);
        assertAssignConcealed(me, teammate);
    }

    @Test
    @DisplayName("AC-5: 自分自身の登録は、不在の利用者と同一の404")
    void ac5_自分自身は登録できない() throws Exception {
        assertAssignConcealed(me, me);
    }

    @ParameterizedTest(name = "AC-5: 自分がブロックした側={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("AC-5: 成立後にブロック中の相手の登録は、どちら向きのブロックでも、双方とも不在と同一の404")
    void ac5_ブロック中の相手は登録できない(boolean blockedByMe) throws Exception {
        establishByRequest(me, friend);
        if (blockedByMe) {
            block(me, friend);
        } else {
            block(friend, me);
        }
        assertAssignConcealed(me, friend);
        assertAssignConcealed(friend, me);
    }

    @ParameterizedTest(name = "AC-5: 自分がブロックした側={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("AC-5: 承認済みの記録と双方の行が残っていても、ブロックがあれば登録できず表示もされない")
    void ac5_記録が残っていてもブロックが優先(boolean blockedByMe) throws Exception {
        // 修正前にブロックした利用者に残っている状態（承認済みの記録は消えていない）
        establishByRequest(me, friend);
        blockRepository.save(UserBlockEntity.builder()
                .blockerId(blockedByMe ? me.id() : friend.id())
                .blockedId(blockedByMe ? friend.id() : me.id()).build());

        assertConcealedEverywhere(me, friend, 0);
        assertConcealedEverywhere(friend, me, 0);
        List<Long> before = contactFolderIds(me, friend.id());
        JsonNode hidden = assign(me, folder2, "CONTACT", friend.id());
        assertThat(hidden).isEqualTo(assign(me, folder2, "CONTACT", MISSING_USER_ID));
        assertNotFound(hidden);
        assertThat(contactFolderIds(me, friend.id())).isEqualTo(before);
    }

    @ParameterizedTest(name = "AC-5: 自分から申請={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("AC-5: 申請中（PENDING）だけの相手の登録は、どちら向きでも不在と同一の404")
    void ac5_申請中だけの相手は登録できない(boolean requestedByMe) throws Exception {
        if (requestedByMe) {
            sendRequest(me, friend);
        } else {
            sendRequest(friend, me);
        }
        assertThat(requestStatuses(me, friend)).containsExactly("PENDING");
        assertAssignConcealed(me, friend);
    }

    @ParameterizedTest(name = "AC-6: itemType={0}")
    @ValueSource(strings = {"contact", "Contact"})
    @DisplayName("AC-6: itemType の大文字・小文字を変えても拒否される")
    void ac6_小文字でも拒否される(String itemType) throws Exception {
        JsonNode hidden = assign(me, folder1, itemType, stranger.id());
        JsonNode missing = assign(me, folder1, itemType, MISSING_USER_ID);
        assertThat(contactFolderIds(me, stranger.id())).isEmpty();
        assertThat(contactFolderIds(me, MISSING_USER_ID)).isEmpty();
        assertThat(hidden).isEqualTo(missing);
        assertNotFound(hidden);

        assertBulk(performBulk(me, folder1, List.of(bulkItem(itemType, stranger.id()))), 0, 1);
        assertThat(contactFolderIds(me, stranger.id())).isEmpty();
        assertConcealedEverywhere(me, stranger, 0);
    }

    @Test
    @DisplayName("AC-6: 関係のある相手は小文字の itemType でも従来どおり登録できる")
    void ac6_関係があれば小文字でも登録できる() throws Exception {
        establishByRequest(me, friend);
        assertOk(assign(me, folder2, "contact", friend.id()));
        assertThat(contactFolderIds(me, friend.id())).containsExactly(folder2);
    }

    @Test
    @DisplayName("AC-7: 一括登録に正当・無関係・不在・自分自身を混ぜると、正当だけ登録され残りは skipped")
    void ac7_一括は正当だけ登録される() throws Exception {
        establishByRequest(me, friend);

        assertBulk(bulk(me, folder2, stranger.id(), friend.id(), MISSING_USER_ID, me.id()), 1, 3);

        assertThat(contactItemIds(me)).containsExactly(friend.id());
        assertThat(contactFolderIds(me, friend.id())).containsExactly(folder2);
        assertThat(hubContactCount(me)).isEqualTo(1);
    }

    @Test
    @DisplayName("AC-7: 一括登録の応答は、無関係だけと不在だけとで同一。上限の20件すべて無関係でも同じ")
    void ac7_一括の応答は不在と同一() throws Exception {
        JsonNode hidden = bulk(me, folder1, stranger.id());
        JsonNode missing = bulk(me, folder1, MISSING_USER_ID);
        assertThat(hidden).isEqualTo(missing);
        assertBulk(hidden, 0, 1);

        List<Map<String, Object>> strangers = new ArrayList<>();
        List<Map<String, Object>> absents = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            strangers.add(bulkItem("CONTACT", insertPerson().id()));
            absents.add(bulkItem("CONTACT", MISSING_USER_ID + i));
        }
        JsonNode hidden20 = performBulk(me, folder1, strangers);
        assertThat(hidden20).isEqualTo(performBulk(me, folder1, absents));
        assertBulk(hidden20, 0, 20);
        assertThat(contactItemIds(me)).isEmpty();
    }

    @Test
    @DisplayName("AC-8: 登録が拒否されたとき、元からある自分の行は消えず、変わらない")
    void ac8_拒否されても元の行は残る() throws Exception {
        saveContact(folder1, stranger.id(), "元の名前");
        saveContact(folder1, MISSING_USER_ID, "不在の名前");
        String before = contactRows(me);

        assertNotFound(assign(me, folder2, "CONTACT", stranger.id()));
        assertThat(contactRows(me)).isEqualTo(before);
        assertNotFound(assign(me, folder2, "CONTACT", MISSING_USER_ID));
        assertBulk(bulk(me, folder2, stranger.id(), MISSING_USER_ID), 0, 2);
        assertThat(contactRows(me)).isEqualTo(before);
    }

    @Test
    @DisplayName("AC-4: フォルダの所有者確認（006/007）と不正な itemType（010）は、関係の判定より先に従来どおり返る")
    void ac4_既存の検査が先に効く() throws Exception {
        Long othersFolder = saveFolder(stranger.id(), "他人", 0);
        for (Long target : List.of(stranger.id(), MISSING_USER_ID)) {
            assertThat(errorCode(assign(me, MISSING_USER_ID, "CONTACT", target))).isEqualTo("DASHBOARD_006");
            assertThat(errorCode(assign(me, othersFolder, "CONTACT", target))).isEqualTo("DASHBOARD_007");
            assertThat(errorCode(assign(me, folder1, "UNKNOWN", target))).isEqualTo("DASHBOARD_010");
            assertThat(errorCode(bulk(me, MISSING_USER_ID, target))).isEqualTo("DASHBOARD_006");
            assertThat(errorCode(bulk(me, othersFolder, target))).isEqualTo("DASHBOARD_007");
        }
        assertBulk(performBulk(me, folder1, List.of(bulkItem("UNKNOWN", stranger.id()))), 0, 1);
    }

    @Test
    @DisplayName("AC-4: DM_CHANNEL の登録は従来どおり通る")
    void ac4_DMの登録は変わらない() throws Exception {
        assertOk(assign(me, folder1, "DM_CHANNEL", 12_345L));
        assertBulk(performBulk(me, folder2, List.of(bulkItem("DM_CHANNEL", 12_345L), bulkItem("DM_CHANNEL", 12_346L))),
                2, 0);
        assertThat(itemRepository.findByFolderId(folder2)).extracting(ChatContactFolderItemEntity::getItemId)
                .containsExactlyInAnyOrder(12_345L, 12_346L);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 既存の不正な行
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "AC-9: customName={0}")
    @ValueSource(strings = {"", "あだ名cmp2005"})
    @DisplayName("AC-9: 無関係の相手の既存の行は、ハブの連絡先・件数、連絡先一覧、検索のどれにも出ず、不在の行と区別できない")
    void ac9_不正な行は表示されない(String customName) throws Exception {
        establishByRequest(me, friend);
        String name = customName.isEmpty() ? null : customName;

        ChatContactFolderItemEntity row = saveContact(folder1, stranger.id(), name);
        List<JsonNode> hidden = readAll(me, stranger, name);
        assertConcealedEverywhere(me, stranger, 1);
        assertShown(me, friend);
        deleteRow(row);

        ChatContactFolderItemEntity absent = saveContact(folder1, MISSING_USER_ID, name);
        List<JsonNode> missing = readAll(me, stranger, name);
        deleteRow(absent);
        List<JsonNode> none = readAll(me, stranger, name);

        assertThat(hidden).isEqualTo(missing);
        assertThat(hidden).isEqualTo(none);
        if (name != null) {
            assertThat(hidden.toString()).doesNotContain(name);
        }
    }

    @Test
    @DisplayName("AC-9: 自分自身の行・申請中だけの相手の行も表示されない")
    void ac9_自分自身と申請中の行も表示されない() throws Exception {
        saveContact(folder1, me.id(), null);
        assertConcealedEverywhere(me, me, 0);

        sendRequest(me, stranger);
        saveContact(folder1, stranger.id(), null);
        assertConcealedEverywhere(me, stranger, 0);
    }

    @ParameterizedTest(name = "AC-10: 連絡先の削除 API で消す={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("AC-10: 無関係の相手の既存の行は、本人が解除できる")
    void ac10_不正な行は本人が消せる(boolean viaContacts) throws Exception {
        saveContact(folder1, stranger.id(), null);
        JsonNode removed = viaContacts
                ? perform(me, delete("/api/v1/contacts/{id}", stranger.id()))
                : remove(me, stranger.id());
        assertThat(status(removed)).isEqualTo(204);
        assertThat(contactItemIds(me)).isEmpty();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 解除・属性更新
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-11: 他人だけがその相手を登録しているとき、属性更新と解除の応答は誰も登録していないときと同一で、他人の行は残る")
    void ac11_他人の登録の有無が分からない() throws Exception {
        establishByRequest(friend, stranger);
        String before = contactRows(friend);

        JsonNode updated = updateAttributes(me, stranger.id(), "乗っ取り");
        JsonNode updatedNobody = updateAttributes(me, MISSING_USER_ID, "乗っ取り");
        JsonNode removed = remove(me, stranger.id());
        JsonNode removedNobody = remove(me, MISSING_USER_ID);

        assertThat(contactRows(friend)).isEqualTo(before);
        assertThat(removed).isEqualTo(removedNobody);
        assertThat(status(removed)).isEqualTo(204);
        assertThat(updated).isEqualTo(updatedNobody);
        assertNotFound(updated);
    }

    @Test
    @DisplayName("AC-12: 2人が同じ相手を登録していても、それぞれ属性更新・解除でき、もう一方の行は変わらない")
    void ac12_二人が同じ相手を登録していても使える() throws Exception {
        establishByRequest(me, friend);
        establishByRequest(stranger, friend);
        String strangerBefore = contactRows(stranger);

        JsonNode updated = updateAttributes(me, friend.id(), "私の呼び名");
        assertOk(updated);
        assertThat(updated.path("body").path("data").path("customName").asText()).isEqualTo("私の呼び名");
        assertThat(contactRows(me)).contains("私の呼び名");
        assertThat(contactRows(stranger)).isEqualTo(strangerBefore);

        assertOk(updateAttributes(stranger, friend.id(), "別の呼び名"));
        assertThat(contactRows(stranger)).contains("別の呼び名");
        assertThat(contactRows(me)).contains("私の呼び名");

        String meBefore = contactRows(me);
        assertThat(status(remove(stranger, friend.id()))).isEqualTo(204);
        assertThat(contactItemIds(stranger)).isEmpty();
        assertThat(contactRows(me)).isEqualTo(meBefore);
        assertThat(status(remove(me, friend.id()))).isEqualTo(204);
        assertThat(contactItemIds(me)).isEmpty();
    }

    // ═════════════════════════════════════════════════════════════════════
    // ブロックと再申請
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-13: ブロックで両向きの ACCEPTED が消え、解除後も双方登録できず、改めて申請・承認すれば戻る")
    void ac13_ブロックすると関係は戻らない() throws Exception {
        // 双方から申請し、双方が承認した状態（両向きに ACCEPTED がある）
        sendRequest(me, friend);
        sendRequest(friend, me);
        acceptPending(me, friend);
        acceptPending(friend, me);
        assertThat(requestStatuses(me, friend)).containsExactly("ACCEPTED", "ACCEPTED");
        establishByRequest(me, stranger);

        block(me, friend);
        assertThat(requestStatuses(me, friend)).doesNotContain("ACCEPTED");
        // 無関係な相手との関係は巻き込まない
        assertThat(requestStatuses(me, stranger)).containsExactly("ACCEPTED");
        unblock(me, friend);
        assertThat(requestStatuses(me, friend)).doesNotContain("ACCEPTED");
        assertAssignConcealed(me, friend);
        assertAssignConcealed(friend, me);

        establishByRequest(friend, me);
        assertShown(me, friend);
        assertShown(friend, me);
        assertOk(assign(me, folder2, "CONTACT", friend.id()));
        assertThat(contactFolderIds(me, friend.id())).containsExactly(folder2);
    }

    @ParameterizedTest(name = "AC-14: 招待リンクで成立={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("AC-14: 成立→ブロック→解除→再成立→再ブロックが成功する")
    void ac14_繰り返しても失敗しない(boolean byInvite) throws Exception {
        for (int round = 0; round < 2; round++) {
            if (byInvite) {
                establishByInvite(friend, me);
            } else {
                establishByRequest(me, friend);
            }
            assertThat(requestStatuses(me, friend)).as("round %d", round).containsExactly("ACCEPTED");
            assertShown(me, friend);
            block(me, friend);
            assertThat(requestStatuses(me, friend)).as("round %d", round).doesNotContain("ACCEPTED");
            assertThat(contactItemIds(me)).isEmpty();
            assertThat(contactItemIds(friend)).isEmpty();
            unblock(me, friend);
        }
    }

    @ParameterizedTest(name = "AC-15: 元の申請者が削除して再申請={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("AC-15: 自分側だけ削除した相手へ再申請すると自分側にだけ戻り、相手側の行・申請の件数は変わらない")
    void ac15_再申請で自分側だけ戻る(boolean requesterReturns) throws Exception {
        establishByRequest(me, friend);
        Person returning = requesterReturns ? me : friend;
        Person other = requesterReturns ? friend : me;
        assertThat(status(perform(returning, delete("/api/v1/contacts/{id}", other.id())))).isEqualTo(204);
        String otherBefore = contactRows(other);
        List<Long> requestsBefore = requestsBetween(me, friend).stream().map(ContactRequestEntity::getId).toList();

        JsonNode sent = sendRequest(returning, other);

        assertThat(sent.path("body").path("data").path("status").asText()).isEqualTo("ACCEPTED");
        assertThat(contactItemIds(returning)).containsExactly(other.id());
        assertThat(contactRows(other)).isEqualTo(otherBefore);
        assertThat(requestsBetween(me, friend)).extracting(ContactRequestEntity::getId).isEqualTo(requestsBefore);
        assertShown(returning, other);
    }

    @Test
    @DisplayName("AC-15: 双方が自分側を削除した後の再申請でも、相手側の行は作らない")
    void ac15_相手側の行は作らない() throws Exception {
        establishByRequest(me, friend);
        assertThat(status(perform(me, delete("/api/v1/contacts/{id}", friend.id())))).isEqualTo(204);
        assertThat(status(perform(friend, delete("/api/v1/contacts/{id}", me.id())))).isEqualTo(204);

        JsonNode sent = sendRequest(me, friend);

        assertThat(sent.path("body").path("data").path("status").asText()).isEqualTo("ACCEPTED");
        assertThat(contactItemIds(me)).containsExactly(friend.id());
        assertThat(contactItemIds(friend)).isEmpty();
        assertThat(requestsBetween(me, friend)).hasSize(1);
    }

    @Test
    @DisplayName("AC-15: 自分の行があるときの再申請は従来どおり409 CONTACT_005 で、行も申請も変わらない")
    void ac15_自分の行があれば従来どおり() throws Exception {
        establishByRequest(me, friend);
        String before = contactRows(me) + contactRows(friend);

        JsonNode sent = postRequest(me, friend);

        assertThat(status(sent)).isEqualTo(409);
        assertThat(errorCode(sent)).isEqualTo("CONTACT_005");
        assertThat(contactRows(me) + contactRows(friend)).isEqualTo(before);
        assertThat(requestsBetween(me, friend)).hasSize(1);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 境界・性能・運用管理者
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-16: 連絡先0件・フォルダ0件でも、ハブと連絡先一覧は200で空")
    void ac16_空でも成功する() throws Exception {
        for (Person person : List.of(me, friend)) { // me はフォルダだけ、friend はフォルダも無い
            JsonNode hub = perform(person, get("/api/v1/dashboard/chat-hub"));
            assertOk(hub);
            hub.path("body").path("data").path("contacts")
                    .forEach(folder -> assertThat(folder.path("items")).isEmpty());
            assertThat(hub.path("body").path("data").path("contacts")).hasSize(person == me ? 2 : 0);
            assertThat(hubContactCount(person)).isZero();
            JsonNode list = perform(person, get("/api/v1/contacts"));
            assertOk(list);
            assertThat(list.path("body").path("data").isArray()).isTrue();
            assertThat(list.path("body").path("data")).isEmpty();
        }
    }

    @Test
    @DisplayName("AC-17: 連絡先が2件でも20件でも、ハブと連絡先一覧の SQL 数は変わらない")
    void ac17_表示のSQL数は件数に比例しない() throws Exception {
        Person few = insertPerson();
        Person many = insertPerson();
        seedRelatedContacts(few, 2);
        seedRelatedContacts(many, 20);

        for (String path : List.of("/api/v1/dashboard/chat-hub", "/api/v1/contacts")) {
            List<String> fewSql = captureSql(few, path);
            List<String> manySql = captureSql(many, path);
            assertThat(manySql).as(path).hasSameSizeAs(fewSql);
            assertThat(countRelationSql(fewSql)).as("関係判定の SQL が発行される: %s", path).isPositive();
            assertThat(countRelationSql(manySql)).as(path).isEqualTo(countRelationSql(fewSql));
        }
        assertThat(hubContactCount(few)).isEqualTo(2);
        assertThat(hubContactCount(many)).isEqualTo(20);
        assertThat(perform(many, get("/api/v1/contacts")).path("body").path("data")).hasSize(20);
    }

    @Test
    @DisplayName("AC-17: 一括登録が2件でも20件でも、関係判定の SQL 数は変わらない")
    void ac17_一括登録の判定も件数に比例しない() throws Exception {
        List<Map<String, Object>> two = new ArrayList<>();
        List<Map<String, Object>> twenty = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            Map<String, Object> item = bulkItem("CONTACT", insertPerson().id());
            twenty.add(item);
            if (i < 2) {
                two.add(item);
            }
        }
        List<String> fewSql;
        em.flush();
        em.clear();
        try (var capture = SqlIntentCounter.captureCurrentThread()) {
            performBulk(me, folder1, two);
            fewSql = List.copyOf(capture.capturedSqls());
        }
        List<String> manySql;
        try (var capture = SqlIntentCounter.captureCurrentThread()) {
            performBulk(me, folder1, twenty);
            manySql = List.copyOf(capture.capturedSqls());
        }
        assertThat(countRelationSql(fewSql)).isPositive();
        assertThat(countRelationSql(manySql)).isEqualTo(countRelationSql(fewSql));
        // すべて無関係で書き込みが無いので、判定以外を含めた SQL 数も変わらない
        assertThat(manySql).hasSameSizeAs(fewSql);
    }

    @Test
    @DisplayName("AC-18: SYSTEM_ADMIN も、関係の無い相手は登録できず、既存の行も表示されない")
    void ac18_SYSTEM_ADMINも素通ししない() throws Exception {
        Person admin = insertPerson();
        MembershipTestHelper.insertUserRole(em, admin.id(), "SYSTEM_ADMIN", null, null);
        Long folder = saveFolder(admin.id(), "管理者", 0);
        assertAssignConcealed(admin, stranger);

        ChatContactFolderItemEntity row = saveContact(folder, stranger.id(), null);
        List<JsonNode> hidden = readAll(admin, stranger, null);
        assertConcealedEverywhere(admin, stranger, 0);
        deleteRow(row);
        saveContact(folder, MISSING_USER_ID, null);
        assertThat(hidden).isEqualTo(readAll(admin, stranger, null));
    }

    // ═════════════════════════════════════════════════════════════════════
    // 検分後の追加（AC-19〜22）
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "AC-19: 相手の申請事前拒否={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("AC-19: 自分側だけ削除した相手への再申請は、相手の申請事前拒否の有無で応答が変わらない")
    void ac19_事前拒否の有無で応答が変わらない(boolean rejectedInAdvance) throws Exception {
        establishByRequest(me, friend);
        assertThat(status(perform(me, delete("/api/v1/contacts/{id}", friend.id())))).isEqualTo(204);
        if (rejectedInAdvance) {
            requestBlockRepository.save(ContactRequestBlockEntity.builder()
                    .userId(friend.id()).blockedId(me.id()).build());
        }

        JsonNode sent = sendRequest(me, friend);

        assertThat(sent.path("body").path("data").path("status").asText()).isEqualTo("ACCEPTED");
        assertThat(contactItemIds(me)).containsExactly(friend.id());
    }

    @ParameterizedTest(name = "AC-19: 自分がブロックした側={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("AC-19: ブロック中は、承認済みの記録が残っていてもサイレントな PENDING で行は戻らない")
    void ac19_ブロック中はサイレント(boolean blockedByMe) throws Exception {
        establishByRequest(me, friend);
        assertThat(status(perform(me, delete("/api/v1/contacts/{id}", friend.id())))).isEqualTo(204);
        // API のブロックは記録を消すので、修正前のブロックで記録が残っている状態を直接作る
        saveUserBlock(blockedByMe ? me : friend, blockedByMe ? friend : me);

        JsonNode sent = sendRequest(me, friend);

        assertThat(sent.path("body").path("data").path("status").asText()).isEqualTo("PENDING");
        assertThat(contactItemIds(me)).isEmpty();
        assertThat(requestStatuses(me, friend)).containsExactly("ACCEPTED");
    }

    @Test
    @DisplayName("AC-19: 相手が論理削除済みなら、不在の利用者と同一の CONTACT_015")
    void ac19_削除済みの相手は不在と同じ() throws Exception {
        establishByRequest(me, friend);
        assertThat(status(perform(me, delete("/api/v1/contacts/{id}", friend.id())))).isEqualTo(204);
        em.createNativeQuery("UPDATE users SET deleted_at = NOW() WHERE id = :id")
                .setParameter("id", friend.id()).executeUpdate();

        JsonNode deleted = postRequest(me, friend);
        JsonNode missing = perform(me, json(post("/api/v1/contact-requests"),
                Map.of("targetUserId", MISSING_USER_ID, "sourceType", "HANDLE_SEARCH")));

        assertThat(errorCode(deleted)).as("%s", deleted).isEqualTo("CONTACT_015");
        assertThat(deleted).isEqualTo(missing);
        assertThat(contactItemIds(me)).isEmpty();
    }

    @ParameterizedTest(name = "AC-20: 招待で成立={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("AC-20: 検索とメンバー一覧の isContact は、自分側だけ削除すると false になり、申請で戻せる")
    void ac20_isContactは自分側の行も見る(boolean byInvite) throws Exception {
        if (byInvite) {
            establishByInvite(friend, me);
        } else {
            establishByRequest(me, friend);
        }
        N1SeedSupport seed = new N1SeedSupport(em);
        Long teamId = seed.team("連絡先秘匿T", null);
        Long orgId = seed.organization("連絡先秘匿O", null);
        for (Person person : List.of(me, friend)) {
            seed.joinTeam(person.id(), teamId, "MEMBER");
            seed.joinOrganization(person.id(), orgId, "MEMBER");
        }
        assertIsContact(me, friend, teamId, orgId, true);

        assertThat(status(perform(me, delete("/api/v1/contacts/{id}", friend.id())))).isEqualTo(204);
        assertIsContact(me, friend, teamId, orgId, false);
        // 相手側の表示は変わらない
        assertIsContact(friend, me, teamId, orgId, true);

        assertThat(sendRequest(me, friend).path("body").path("data").path("status").asText()).isEqualTo("ACCEPTED");
        assertIsContact(me, friend, teamId, orgId, true);
    }

    @Test
    @DisplayName("AC-20: メンバー一覧の行の有無の照会は、人数に比例しない")
    void ac20_メンバー一覧の行の照会はまとめて引く() throws Exception {
        List<Long> counts = new ArrayList<>();
        for (int size : List.of(2, 20)) {
            Person viewer = insertPerson();
            N1SeedSupport seed = new N1SeedSupport(em);
            Long teamId = seed.team("連絡先秘匿N" + size, null);
            seed.joinTeam(viewer.id(), teamId, "MEMBER");
            Long folderId = saveFolder(viewer.id(), "性能", 0);
            for (int i = 0; i < size; i++) {
                Person member = insertPerson();
                seed.joinTeam(member.id(), teamId, "MEMBER");
                requestRepository.save(ContactRequestEntity.builder()
                        .requesterId(viewer.id()).targetId(member.id()).status("ACCEPTED").build());
                saveContact(folderId, member.id(), null);
            }
            em.flush();
            em.clear();
            try (var capture = SqlIntentCounter.captureCurrentThread()) {
                JsonNode list = perform(viewer,
                        get("/api/v1/teams/{id}/members/contactable", teamId).param("size", "50"));
                assertOk(list);
                assertThat(list.path("body").path("data")).hasSize(size)
                        .allSatisfy(member -> assertThat(member.path("isContact").asBoolean()).isTrue());
                counts.add(capture.capturedSqls().stream()
                        .filter(sql -> sql.contains("chat_contact_folder_items")).count());
            }
        }
        assertThat(counts.get(0)).isPositive();
        assertThat(counts.get(1)).isEqualTo(counts.get(0));
    }

    @ParameterizedTest(name = "AC-21: 自分がブロックした側={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("AC-21: ブロックの行だけがあるとき、どちら向きでも申請・招待は何も作らず、検索と一覧にも出ない")
    void ac21_ブロック判定は双方向(boolean blockedByMe) throws Exception {
        Long teamId = new N1SeedSupport(em).team("連絡先秘匿B2", null);
        new N1SeedSupport(em).joinTeam(me.id(), teamId, "MEMBER");
        new N1SeedSupport(em).joinTeam(friend.id(), teamId, "MEMBER");
        JsonNode issued = perform(friend, json(post("/api/v1/contact-invite-tokens"), Map.of("expiresIn", "7d")));
        assertThat(status(issued)).as("%s", issued).isEqualTo(201);
        em.createNativeQuery("UPDATE users SET contact_approval_required = 0 WHERE id = :id")
                .setParameter("id", friend.id()).executeUpdate();
        saveUserBlock(blockedByMe ? me : friend, blockedByMe ? friend : me);

        assertThat(sendRequest(me, friend).path("body").path("data").path("status").asText()).isEqualTo("PENDING");
        JsonNode used = perform(me, post("/api/v1/contact-invite/{token}/accept",
                issued.path("body").path("data").path("token").asText()));
        assertOk(used);
        assertThat(used.path("body").path("data").path("status").asText()).isEqualTo("PENDING");
        assertThat(requestsBetween(me, friend)).isEmpty();
        assertThat(contactItemIds(me)).isEmpty();
        assertThat(contactItemIds(friend)).isEmpty();

        JsonNode found = perform(me, get("/api/v1/users/contact-handle/{handle}", friend.handle()));
        assertOk(found);
        assertThat(found.path("body").path("data").path("found").asBoolean(true)).as("%s", found).isFalse();
        JsonNode members = perform(me, get("/api/v1/teams/{id}/members/contactable", teamId));
        assertOk(members);
        assertThat(members.toString()).doesNotContain(friend.markers());
    }

    @Test
    @DisplayName("AC-22: 招待リンクを使うと、発行者から使った人への PENDING も承認済みになり重複しない")
    void ac22_逆向きのPENDINGも承認済みになる() throws Exception {
        sendRequest(friend, me);
        Long requestId = requestsBetween(me, friend).get(0).getId();

        establishByInvite(friend, me);

        assertThat(requestsBetween(me, friend)).singleElement().satisfies(row -> {
            assertThat(row.getId()).isEqualTo(requestId);
            assertThat(row.getRequesterId()).isEqualTo(friend.id());
            assertThat(row.getStatus()).isEqualTo("ACCEPTED");
            assertThat(row.getRespondedAt()).isNotNull();
        });
        assertShown(me, friend);
        assertShown(friend, me);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 判定
    // ═════════════════════════════════════════════════════════════════════

    /** target の登録が、単発・一括とも不在の利用者と同一の応答で拒否され、行ができない。 */
    private void assertAssignConcealed(Person actor, Person target) throws Exception {
        List<Long> folders = folderRepository.findByUserIdOrderBySortOrder(actor.id()).stream()
                .map(ChatContactFolderEntity::getId).toList();
        Long folderId = folders.isEmpty() ? saveFolder(actor.id(), "判定用", 0) : folders.get(0);
        String before = contactRows(actor);

        JsonNode hidden = assign(actor, folderId, "CONTACT", target.id());
        assertThat(contactRows(actor)).as("行ができない: %s", hidden).isEqualTo(before);
        assertNotFound(hidden);
        assertThat(hidden).isEqualTo(assign(actor, folderId, "CONTACT", MISSING_USER_ID));

        JsonNode hiddenBulk = bulk(actor, folderId, target.id());
        assertBulk(hiddenBulk, 0, 1);
        assertThat(hiddenBulk).isEqualTo(bulk(actor, folderId, MISSING_USER_ID));
        assertThat(contactRows(actor)).isEqualTo(before);
        assertConcealedEverywhere(actor, target, hubContactCount(actor));
    }

    /** ハブの連絡先・連絡先一覧（検索を含む）のどこにも target の情報が無く、連絡先の件数が expectedCount である。 */
    private void assertConcealedEverywhere(Person viewer, Person target, int expectedCount) throws Exception {
        JsonNode hub = perform(viewer, get("/api/v1/dashboard/chat-hub"));
        assertOk(hub);
        assertThat(hub.toString()).doesNotContain(target.markers());
        assertThat(hubItemIds(hub)).doesNotContain(target.id()).hasSize(expectedCount);
        assertThat(hub.path("body").path("data").path("summary").path("totalContactCount").asInt(-1))
                .isEqualTo(expectedCount);

        JsonNode list = perform(viewer, get("/api/v1/contacts"));
        assertOk(list);
        assertThat(list.toString()).doesNotContain(target.markers());
        assertThat(list.path("body").path("data")).hasSize(expectedCount);
        for (String keyword : List.of(target.lastName(), target.handle())) {
            JsonNode found = perform(viewer, get("/api/v1/contacts").param("q", keyword));
            assertOk(found);
            assertThat(found.path("body").path("data")).as("q=%s", keyword).isEmpty();
        }
    }

    /** ハブと連絡先一覧（検索を含む）に、target の姓名・ハンドル・アイコンが出る。 */
    private void assertShown(Person viewer, Person target) throws Exception {
        String fullName = target.lastName() + " " + target.firstName();
        JsonNode hub = perform(viewer, get("/api/v1/dashboard/chat-hub"));
        assertThat(hubItemIds(hub)).as("%s", hub).containsOnlyOnce(target.id());
        hub.path("body").path("data").path("contacts").forEach(folder -> folder.path("items").forEach(item -> {
            if (item.path("itemId").asLong() == target.id()) {
                assertThat(item.path("displayName").asText()).isEqualTo(fullName);
                assertThat(item.path("avatarUrl").asText()).contains(target.avatarKey());
            }
        }));
        assertThat(hubContactCount(viewer)).isEqualTo(hubItemIds(hub).size());

        for (MockHttpServletRequestBuilder request : List.of(get("/api/v1/contacts"),
                get("/api/v1/contacts").param("q", target.lastName()),
                get("/api/v1/contacts").param("q", target.handle()))) {
            List<JsonNode> users = new ArrayList<>();
            perform(viewer, request).path("body").path("data").forEach(contact -> users.add(contact.path("user")));
            assertThat(users).filteredOn(user -> user.path("id").asLong() == target.id()).singleElement()
                    .satisfies(user -> {
                        assertThat(user.path("fullName").asText()).isEqualTo(fullName);
                        assertThat(user.path("contactHandle").asText()).isEqualTo(target.handle());
                        assertThat(user.path("avatarUrl").asText()).contains(target.avatarKey());
                    });
        }
    }

    private void assertInviteRecord(Person user, Person issuer, long tokenId) {
        assertThat(requestsBetween(user, issuer)).singleElement().satisfies(record -> {
            assertThat(record.getRequesterId()).isEqualTo(user.id());
            assertThat(record.getTargetId()).isEqualTo(issuer.id());
            assertThat(record.getStatus()).isEqualTo("ACCEPTED");
            assertThat(record.getSourceType()).isEqualTo("INVITE_URL");
            assertThat(record.getSourceId()).isEqualTo(tokenId);
            assertThat(record.getRespondedAt()).isNotNull();
        });
    }

    private void saveUserBlock(Person blocker, Person target) {
        blockRepository.save(UserBlockEntity.builder().blockerId(blocker.id()).blockedId(target.id()).build());
    }

    /** @ハンドル検索・チームと組織のメンバー一覧の isContact がそろって expected。 */
    private void assertIsContact(Person viewer, Person target, Long teamId, Long orgId, boolean expected)
            throws Exception {
        JsonNode found = perform(viewer, get("/api/v1/users/contact-handle/{handle}", target.handle()));
        assertOk(found);
        assertThat(found.path("body").path("data").path("isContact").asBoolean(!expected))
                .as("handle search: %s", found).isEqualTo(expected);
        for (JsonNode list : List.of(perform(viewer, get("/api/v1/teams/{id}/members/contactable", teamId)),
                perform(viewer, get("/api/v1/organizations/{id}/members/contactable", orgId)))) {
            assertOk(list);
            assertThat(list.path("body").path("data")).filteredOn(m -> m.path("userId").asLong() == target.id())
                    .singleElement().satisfies(m -> assertThat(m.path("isContact").asBoolean(!expected))
                            .as("member list: %s", list).isEqualTo(expected));
        }
    }

    private static void assertOk(JsonNode result) {
        assertThat(status(result)).as("%s", result).isEqualTo(200);
    }

    private static void assertNotFound(JsonNode result) {
        assertThat(status(result)).as("%s", result).isEqualTo(404);
        assertThat(errorCode(result)).isEqualTo(NOT_FOUND_CODE);
    }

    private static void assertBulk(JsonNode result, int assigned, int skipped) {
        assertOk(result);
        assertThat(result.path("body").path("data").path("assignedCount").asInt(-1)).as("%s", result)
                .isEqualTo(assigned);
        assertThat(result.path("body").path("data").path("skippedCount").asInt(-1)).as("%s", result)
                .isEqualTo(skipped);
    }

    // ═════════════════════════════════════════════════════════════════════
    // API 操作
    // ═════════════════════════════════════════════════════════════════════

    /** 申請を送り、相手が承認する。 */
    private void establishByRequest(Person requester, Person target) throws Exception {
        sendRequest(requester, target);
        acceptPending(requester, target);
    }

    private void acceptPending(Person requester, Person target) throws Exception {
        Long requestId = requestRepository
                .findByRequesterIdAndTargetIdAndStatus(requester.id(), target.id(), "PENDING").orElseThrow().getId();
        assertThat(status(perform(target, post("/api/v1/contact-requests/{id}/accept", requestId)))).isEqualTo(204);
    }

    private JsonNode sendRequest(Person requester, Person target) throws Exception {
        JsonNode sent = postRequest(requester, target);
        assertOk(sent);
        return sent;
    }

    private JsonNode postRequest(Person requester, Person target) throws Exception {
        return perform(requester, json(post("/api/v1/contact-requests"),
                Map.of("targetUserId", target.id(), "sourceType", "HANDLE_SEARCH")));
    }

    /** 発行者（承認不要の設定）が招待リンクを発行し、相手が使って自動承認で成立する。招待の ID を返す。 */
    private long establishByInvite(Person issuer, Person user) throws Exception {
        em.createNativeQuery("UPDATE users SET contact_approval_required = 0 WHERE id = :id")
                .setParameter("id", issuer.id()).executeUpdate();
        JsonNode issued = perform(issuer, json(post("/api/v1/contact-invite-tokens"), Map.of("expiresIn", "7d")));
        assertThat(status(issued)).as("%s", issued).isEqualTo(201);
        JsonNode accepted = perform(user, post("/api/v1/contact-invite/{token}/accept",
                issued.path("body").path("data").path("token").asText()));
        assertOk(accepted);
        assertThat(accepted.path("body").path("data").path("status").asText()).isEqualTo("ACCEPTED");
        em.createNativeQuery("UPDATE users SET contact_approval_required = 1 WHERE id = :id")
                .setParameter("id", issuer.id()).executeUpdate();
        return issued.path("body").path("data").path("id").asLong();
    }

    private void block(Person blocker, Person target) throws Exception {
        JsonNode blocked = perform(blocker, json(post("/api/v1/users/blocks"), Map.of("blocked_id", target.id())));
        assertThat(status(blocked)).as("%s", blocked).isEqualTo(201);
    }

    private void unblock(Person blocker, Person target) throws Exception {
        assertThat(status(perform(blocker, delete("/api/v1/users/blocks/{id}", target.id())))).isEqualTo(204);
    }

    private JsonNode assign(Person actor, Long folderId, String itemType, Long itemId) throws Exception {
        return perform(actor, json(put("/api/v1/chat-folders/{id}/items", folderId), bulkItem(itemType, itemId)));
    }

    private JsonNode bulk(Person actor, Long folderId, Long... contactIds) throws Exception {
        return performBulk(actor, folderId,
                Arrays.stream(contactIds).map(contactId -> bulkItem("CONTACT", contactId)).toList());
    }

    private JsonNode performBulk(Person actor, Long folderId, List<Map<String, Object>> items) throws Exception {
        return perform(actor, json(put("/api/v1/chat-folders/{id}/items/bulk", folderId), Map.of("items", items)));
    }

    private static Map<String, Object> bulkItem(String itemType, Long itemId) {
        return Map.of("itemType", itemType, "itemId", itemId);
    }

    private JsonNode remove(Person actor, Long contactId) throws Exception {
        return perform(actor, delete("/api/v1/chat-folders/items/CONTACT/{id}", contactId));
    }

    private JsonNode updateAttributes(Person actor, Long contactId, String customName) throws Exception {
        return perform(actor, json(patch("/api/v1/chat-folders/items/CONTACT/{id}", contactId),
                Map.of("customName", customName, "isPinned", true)));
    }

    /** 連絡先を表示する全経路の応答（ハブ・一覧・フォルダ絞り込み・検索）。 */
    private List<JsonNode> readAll(Person viewer, Person target, String customName) throws Exception {
        List<JsonNode> responses = new ArrayList<>();
        responses.add(perform(viewer, get("/api/v1/dashboard/chat-hub")));
        responses.add(perform(viewer, get("/api/v1/contacts")));
        for (ChatContactFolderEntity folder : folderRepository.findByUserIdOrderBySortOrder(viewer.id())) {
            responses.add(perform(viewer, get("/api/v1/contacts").param("folderId", folder.getId().toString())));
        }
        List<String> keywords = new ArrayList<>(List.of(target.lastName(), target.firstName(), target.handle()));
        if (customName != null) {
            keywords.add(customName);
        }
        for (String keyword : keywords) {
            responses.add(perform(viewer, get("/api/v1/contacts").param("q", keyword)));
        }
        responses.forEach(ContactRelationConcealmentContractIT::assertOk);
        return responses;
    }

    private int hubContactCount(Person viewer) throws Exception {
        return perform(viewer, get("/api/v1/dashboard/chat-hub")).path("body").path("data").path("summary")
                .path("totalContactCount").asInt(-1);
    }

    private static List<Long> hubItemIds(JsonNode hub) {
        List<Long> ids = new ArrayList<>();
        hub.path("body").path("data").path("contacts")
                .forEach(folder -> folder.path("items").forEach(item -> ids.add(item.path("itemId").asLong())));
        return ids;
    }

    private List<String> captureSql(Person viewer, String path) throws Exception {
        em.flush();
        em.clear();
        try (var capture = SqlIntentCounter.captureCurrentThread()) {
            assertOk(perform(viewer, get(path)));
            return List.copyOf(capture.capturedSqls());
        }
    }

    /** 関係の判定に使う表（申請・ブロック）を読む SQL の数。 */
    private static long countRelationSql(List<String> sqls) {
        return sqls.stream().filter(sql -> sql.contains("contact_requests") || sql.contains("user_blocks")).count();
    }

    private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, Object body) throws Exception {
        return request.contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body));
    }

    /** status と本文（時刻・追跡 ID 等の可変項目を除く）。前後で flush し、一意制約の違反を見逃さない。 */
    private JsonNode perform(Person actor, MockHttpServletRequestBuilder request) throws Exception {
        em.flush();
        em.clear();
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(actor.id().toString(), null, List.of()));
        var response = mockMvc.perform(request).andReturn().getResponse();
        em.flush();
        em.clear();
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        ObjectNode node = objectMapper.createObjectNode();
        node.put("status", response.getStatus());
        JsonNode json = body.isBlank() ? objectMapper.createObjectNode() : objectMapper.readTree(body);
        removeVolatile(json);
        node.set("body", json);
        return node;
    }

    private static void removeVolatile(JsonNode node) {
        if (node instanceof ObjectNode object) {
            object.remove(List.of("timestamp", "traceId", "requestId", "errorId"));
            // 署名付き URL の署名・発行時刻は呼び出しごとに変わる。キーを含むパスだけを残す
            if (object.path("avatarUrl").isTextual()) {
                object.put("avatarUrl", object.path("avatarUrl").asText().split("\\?")[0]);
            }
        }
        node.forEach(ContactRelationConcealmentContractIT::removeVolatile);
    }

    private static int status(JsonNode result) {
        return result.path("status").asInt();
    }

    private static String errorCode(JsonNode result) {
        return result.path("body").path("error").path("code").asText();
    }

    // ═════════════════════════════════════════════════════════════════════
    // データ
    // ═════════════════════════════════════════════════════════════════════

    private Long saveFolder(Long ownerId, String name, int sortOrder) {
        return folderRepository.save(ChatContactFolderEntity.builder()
                .userId(ownerId).name(name).sortOrder(sortOrder).build()).getId();
    }

    /** API を通さずに連絡先の行を直接入れる（修正前に作られた既存の行の再現）。 */
    private ChatContactFolderItemEntity saveContact(Long folderId, Long contactId, String customName) {
        return itemRepository.save(ChatContactFolderItemEntity.builder()
                .folderId(folderId).itemType(FolderItemType.CONTACT).itemId(contactId).customName(customName).build());
    }

    private void deleteRow(ChatContactFolderItemEntity row) {
        itemRepository.deleteById(row.getId());
    }

    /** 関係のある連絡先を count 件入れる（申請した・申請された・双方向の行だけ、を順に混ぜる）。 */
    private void seedRelatedContacts(Person owner, int count) {
        Long folderId = saveFolder(owner.id(), "性能", 0);
        for (int i = 0; i < count; i++) {
            Long contactId = insertPerson().id();
            saveContact(folderId, contactId, null);
            // 2件の側にも申請あり・記録なしの両方が入るようにする
            if (i % 2 == 0) {
                boolean outgoing = i % 4 == 0;
                requestRepository.save(ContactRequestEntity.builder()
                        .requesterId(outgoing ? owner.id() : contactId)
                        .targetId(outgoing ? contactId : owner.id())
                        .status("ACCEPTED").build());
            } else {
                saveContact(saveFolder(contactId, "相手", 0), owner.id(), null);
            }
        }
    }

    private List<ChatContactFolderItemEntity> contactItems(Person owner) {
        em.flush();
        em.clear();
        return folderRepository.findByUserIdOrderBySortOrder(owner.id()).stream()
                .flatMap(folder -> itemRepository.findByFolderId(folder.getId()).stream())
                .filter(item -> item.getItemType() == FolderItemType.CONTACT)
                .toList();
    }

    private List<Long> contactItemIds(Person owner) {
        return contactItems(owner).stream().map(ChatContactFolderItemEntity::getItemId).toList();
    }

    private List<Long> contactFolderIds(Person owner, Long contactId) {
        return contactItems(owner).stream().filter(item -> contactId.equals(item.getItemId()))
                .map(ChatContactFolderItemEntity::getFolderId).toList();
    }

    /** 連絡先の行の全内容（作り直し・書き換えも検出できるよう行 ID と属性を含める）。 */
    private String contactRows(Person owner) {
        return contactItems(owner).stream()
                .map(item -> String.join("|", item.getId().toString(), item.getFolderId().toString(),
                        item.getItemId().toString(), String.valueOf(item.getCustomName()),
                        String.valueOf(item.getIsPinned()), String.valueOf(item.getPrivateNote())))
                .sorted().collect(Collectors.joining("\n"));
    }

    private List<ContactRequestEntity> requestsBetween(Person a, Person b) {
        em.flush();
        em.clear();
        return em.createQuery("SELECT r FROM ContactRequestEntity r WHERE (r.requesterId = :a AND r.targetId = :b) "
                        + "OR (r.requesterId = :b AND r.targetId = :a) ORDER BY r.id", ContactRequestEntity.class)
                .setParameter("a", a.id()).setParameter("b", b.id()).getResultList();
    }

    private List<String> requestStatuses(Person a, Person b) {
        return requestsBetween(a, b).stream().map(ContactRequestEntity::getStatus).toList();
    }

    private Person insertPerson() {
        String uniq = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String email = "cmp2005-" + uniq + "@example.com";
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "contact_handle, avatar_url, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, :last, :first, :display, 'ACTIVE', "
                                + ":handle, :avatar, "
                                + "1, 1, 1, 'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, "
                                + "NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .setParameter("last", "姓" + uniq)
                .setParameter("first", "名" + uniq)
                .setParameter("display", "表示" + uniq)
                .setParameter("handle", "hd" + uniq)
                .setParameter("avatar", "avatars/av" + uniq + ".png")
                .executeUpdate();
        return new Person(MembershipTestHelper.findUserIdByEmail(em, email),
                "姓" + uniq, "名" + uniq, "hd" + uniq, "av" + uniq);
    }
}
