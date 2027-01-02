package com.mannschaft.app.cms.publication;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.PostType;
import com.mannschaft.app.cms.PublicationRequestStatus;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.entity.BlogPostPublicationRequestEntity;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.ByteBuffer;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261207-0834（掲載申請の本体）試練の共通土台。
 *
 * <p>軍議の登場人物をそのまま作る（チーム「サッカー部」・組織「市サッカー協会」・チーム「フットサル部」・別テナント「野球部」）:</p>
 * <ul>
 *   <li>部長 = サッカー部 ADMIN、副部長A = DEPUTY_ADMIN（{@code MANAGE_CONTENT} あり）、副部長B = DEPUTY_ADMIN（なし）</li>
 *   <li>山田さん = MEMBER（サッカー部・協会・フットサル部）、佐藤さん = サッカー部の別の MEMBER、鈴木さん = サッカー部 SUPPORTER のみ</li>
 *   <li>部外者 = 野球部の ADMIN、運営 = SYSTEM_ADMIN 単独</li>
 *   <li>会長 = 協会 ADMIN、副会長A = 協会 DEPUTY_ADMIN（{@code MANAGE_CONTENT} あり）、副会長B = 協会 DEPUTY_ADMIN（なし）</li>
 *   <li>監督 = フットサル部 ADMIN（DEPUTY_ADMIN は 0 人）</li>
 *   <li>名義の開示: サッカー部は REAL_NAME、協会は DISPLAY_NAME</li>
 * </ul>
 *
 * <p>土台は {@link TransactionTemplate} で作る。テスト全体が {@code @Transactional} なら同じトランザクションに参加して
 * 巻き戻り、そうでない（並行・通知・ロールバックを検査する）クラスでは確定する（キーは毎回一意）。</p>
 *
 * <p>API 契約（本試練が固定するもの。出陣はこれに合わせる）:</p>
 * <ul>
 *   <li>申請 {@code POST /api/v1/users/me/blog/posts/{id}/publication-requests} 本文
 *       {@code {teamId|organizationId, requestedVisibility}} → 201、{@code data.id}（申請 ID）・{@code data.status}・
 *       {@code data.teamId}／{@code data.organizationId}・{@code data.canCancel}・即掲載なら {@code data.copyPostId}</li>
 *   <li>取消 {@code DELETE /api/v1/users/me/blog/publication-requests/{requestId}} → 204</li>
 *   <li>承認 {@code PATCH /api/v1/blog/publication-requests/{requestId}/approve} 本文 {@code {version, visibility, scheduledAt?}} → 200</li>
 *   <li>却下 {@code PATCH /api/v1/blog/publication-requests/{requestId}/reject} 本文 {@code {version, rejectionReason}} → 200</li>
 *   <li>取り下げ {@code DELETE /api/v1/blog/publications/{postId}} → 204</li>
 * </ul>
 */
@AutoConfigureMockMvc
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
public abstract class BlogPublicationItSupport extends AbstractMySqlIntegrationTest {

    protected static final String MY_POSTS = "/api/v1/users/me/blog/posts";
    protected static final String MY_REQUESTS = "/api/v1/users/me/blog/publication-requests";
    protected static final String REVIEW = "/api/v1/blog/publication-requests";
    protected static final String PUBLICATIONS = "/api/v1/blog/publications";
    protected static final String MANAGE_CONTENT = "MANAGE_CONTENT";
    protected static final long MISSING_ID = 9_999_999L;

    /** 通知種別（通知部隊はこの名前で {@code notifications.notification_type} を書く）。 */
    protected static final String NOTIF_REQUESTED = "BLOG_PUBLICATION_REQUESTED";
    protected static final String NOTIF_AUTO_PUBLISHED = "BLOG_PUBLICATION_AUTO_PUBLISHED";
    protected static final String NOTIF_APPROVED = "BLOG_PUBLICATION_APPROVED";
    protected static final String NOTIF_REJECTED = "BLOG_PUBLICATION_REJECTED";

    @Autowired
    protected MockMvc mockMvc;

    @Autowired
    protected ObjectMapper objectMapper;

    @Autowired
    protected TransactionTemplate transactionTemplate;

    @Autowired
    protected JdbcTemplate jdbc;

    @PersistenceContext
    protected EntityManager em;

    protected Cast c;
    private TeamOrgFixtureHelper.CommittedScope committedSoccerTeam;

    protected boolean requiresCommittedSoccerTeam() {
        return false;
    }

    @AfterEach
    void removeCommittedSoccerTeam() {
        if (committedSoccerTeam != null) {
            committedSoccerTeam.rollbackAndDelete(transactionTemplate.getTransactionManager(), em);
        }
    }

    /** 登場人物と場所。 */
    protected static final class Cast {
        public String key;
        public Long soccer;
        public Long futsal;
        public Long baseball;
        public Long association;
        public Long bucho;
        public Long deputyA;
        public Long deputyB;
        public Long yamada;
        public Long sato;
        public Long suzuki;
        public Long outsider;
        public Long sysAdmin;
        public Long kaicho;
        public Long fukuA;
        public Long fukuB;
        public Long kantoku;
    }

    @BeforeEach
    void setUpCast() {
        c = inTx(this::buildCast);
    }

    protected <T> T inTx(Supplier<T> work) {
        return transactionTemplate.execute(status -> work.get());
    }

    protected void inTx(Runnable work) {
        transactionTemplate.executeWithoutResult(status -> work.run());
    }

    private Cast buildCast() {
        Cast x = new Cast();
        x.key = UUID.randomUUID().toString().substring(0, 8);
        String soccerSlug = "pr-soc-" + x.key;
        if (requiresCommittedSoccerTeam()) {
            committedSoccerTeam = TeamOrgFixtureHelper.commitScope(
                    transactionTemplate.getTransactionManager(), em, ScopeType.TEAM, "サッカー部", soccerSlug);
            x.soccer = committedSoccerTeam.id();
        } else {
            x.soccer = TeamOrgFixtureHelper.insertTeam(em, "サッカー部", soccerSlug);
        }
        x.futsal = TeamOrgFixtureHelper.insertTeam(em, "フットサル部", "pr-fut-" + x.key);
        x.baseball = TeamOrgFixtureHelper.insertTeam(em, "野球部", "pr-bas-" + x.key);
        x.association = TeamOrgFixtureHelper.insertOrganization(em, "市サッカー協会", "pr-asc-" + x.key);
        em.createNativeQuery("UPDATE teams SET supporter_name_disclosure = 'REAL_NAME' WHERE id = :id")
                .setParameter("id", x.soccer).executeUpdate();
        em.createNativeQuery("UPDATE organizations SET supporter_name_disclosure = 'DISPLAY_NAME' WHERE id = :id")
                .setParameter("id", x.association).executeUpdate();

        x.bucho = saveUser(x.key, "bucho", "部長", "太郎");
        x.deputyA = saveUser(x.key, "deputy-a", "副部長", "A");
        x.deputyB = saveUser(x.key, "deputy-b", "副部長", "B");
        x.yamada = saveUser(x.key, "yamada", "山田", "花子");
        x.sato = saveUser(x.key, "sato", "佐藤", "次郎");
        x.suzuki = saveUser(x.key, "suzuki", "鈴木", "応援");
        x.outsider = saveUser(x.key, "outsider", "野球", "部長");
        x.sysAdmin = saveUser(x.key, "sysadmin", "運営", "担当");
        x.kaicho = saveUser(x.key, "kaicho", "協会", "会長");
        x.fukuA = saveUser(x.key, "fuku-a", "副会長", "A");
        x.fukuB = saveUser(x.key, "fuku-b", "副会長", "B");
        x.kantoku = saveUser(x.key, "kantoku", "フットサル", "監督");

        teamRole(x.bucho, "ADMIN", x.soccer);
        teamRole(x.deputyA, "DEPUTY_ADMIN", x.soccer);
        MembershipTestHelper.grantTeamDeputyPermission(em, x.deputyA, x.soccer, MANAGE_CONTENT);
        teamRole(x.deputyB, "DEPUTY_ADMIN", x.soccer);
        MembershipTestHelper.insertMembership(em, x.yamada, ScopeType.TEAM, x.soccer, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, x.yamada, ScopeType.ORGANIZATION, x.association, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, x.yamada, ScopeType.TEAM, x.futsal, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, x.sato, ScopeType.TEAM, x.soccer, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, x.suzuki, ScopeType.TEAM, x.soccer, RoleKind.SUPPORTER);
        teamRole(x.outsider, "ADMIN", x.baseball);
        MembershipTestHelper.insertUserRole(em, x.sysAdmin, "SYSTEM_ADMIN", null, null);
        orgRole(x.kaicho, "ADMIN", x.association);
        orgRole(x.fukuA, "DEPUTY_ADMIN", x.association);
        MembershipTestHelper.grantOrganizationDeputyPermission(em, x.fukuA, x.association, MANAGE_CONTENT);
        orgRole(x.fukuB, "DEPUTY_ADMIN", x.association);
        teamRole(x.kantoku, "ADMIN", x.futsal);
        em.flush();
        return x;
    }

    protected void teamRole(Long userId, String role, Long teamId) {
        MembershipTestHelper.insertUserRole(em, userId, role, teamId, null);
        MembershipTestHelper.insertMembership(em, userId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
    }

    private void orgRole(Long userId, String role, Long orgId) {
        MembershipTestHelper.insertUserRole(em, userId, role, null, orgId);
        MembershipTestHelper.insertMembership(em, userId, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
    }

    protected Long saveUser(String key, String label, String lastName, String firstName) {
        UserEntity entity = UserEntity.builder().email("pr-" + label + "-" + key + "@example.com")
                .lastName(lastName).firstName(firstName).displayName("掲載申請 " + label).isSearchable(true)
                .locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
        em.persist(entity);
        return entity.getId();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 記事・申請・写しの土台
    // ═════════════════════════════════════════════════════════════════════

    /** 山田さんの実名の個人記事（下書き・MEMBERS_ONLY）。 */
    protected long personalPost(long userId) {
        return personalPost(userId, PostStatus.DRAFT, Visibility.MEMBERS_ONLY, null);
    }

    protected long personalPost(long userId, PostStatus status, Visibility visibility, LocalDateTime publishedAt) {
        String slug = "pp-" + UUID.randomUUID();
        return personalPost(userId, status, visibility, publishedAt, "個人記事 " + slug, "本文 " + slug,
                "要約 " + slug, null);
    }

    protected long personalPost(long userId, PostStatus status, Visibility visibility, LocalDateTime publishedAt,
                                String title, String body, String excerpt, String cover) {
        return inTx(() -> {
            BlogPostEntity entity = BlogPostEntity.builder()
                    .userId(userId).authorId(userId)
                    .title(title).slug("pp-" + UUID.randomUUID()).body(body).excerpt(excerpt).coverImageUrl(cover)
                    .postType(PostType.BLOG).visibility(visibility).status(status).publishedAt(publishedAt)
                    .readingTimeMinutes((short) 1)
                    .build();
            em.persist(entity);
            em.flush();
            return entity.getId();
        });
    }

    /** ソーシャルプロフィール名義の個人記事。 */
    protected long socialProfilePost(long userId, Visibility visibility) {
        return inTx(() -> {
            BlogPostEntity entity = BlogPostEntity.builder()
                    .userId(userId).authorId(userId).socialProfileId(777_000L + userId)
                    .title("匿名名義の記事").slug("sp-" + UUID.randomUUID()).body("匿名名義の本文")
                    .postType(PostType.BLOG).visibility(visibility).status(PostStatus.PUBLISHED)
                    .publishedAt(LocalDateTime.now().minusDays(1))
                    .readingTimeMinutes((short) 1)
                    .build();
            em.persist(entity);
            em.flush();
            return entity.getId();
        });
    }

    /** チーム（teamId 非 NULL）または組織の直接記事。 */
    protected long scopePost(Long teamId, Long orgId, long authorId, PostStatus status, Visibility visibility,
                             LocalDateTime publishedAt) {
        return inTx(() -> {
            String slug = "sc-" + UUID.randomUUID();
            BlogPostEntity entity = BlogPostEntity.builder()
                    .teamId(teamId).organizationId(orgId).authorId(authorId)
                    .title("直接記事 " + slug).slug(slug).body("本文 " + slug)
                    .postType(PostType.BLOG).visibility(visibility).status(status).publishedAt(publishedAt)
                    .readingTimeMinutes((short) 1)
                    .build();
            em.persist(entity);
            em.flush();
            return entity.getId();
        });
    }

    /** 申請 API を通さずに PENDING の申請行を作る（審査・取消の試練を申請の実装から独立させる）。 */
    protected UUID pendingRequest(long sourcePostId, long applicantId, Long teamId, Long orgId, Visibility requested) {
        return inTx(() -> {
            BlogPostEntity src = em.find(BlogPostEntity.class, sourcePostId);
            BlogPostPublicationRequestEntity r = BlogPostPublicationRequestEntity.builder()
                    .sourcePostId(sourcePostId).teamId(teamId).organizationId(orgId).applicantId(applicantId)
                    .status(PublicationRequestStatus.PENDING)
                    .snapshotTitle(src.getTitle()).snapshotBody(src.getBody()).snapshotExcerpt(src.getExcerpt())
                    .snapshotCoverImageUrl(src.getCoverImageUrl()).sourcePostVersion(src.getVersion())
                    .requestedVisibility(requested)
                    .build();
            em.persist(r);
            em.flush();
            return r.getId();
        });
    }

    /** 申請行を任意の状態で作る（状態ごとの 409 を確かめる用）。 */
    protected UUID requestInStatus(long sourcePostId, long applicantId, Long teamId, Long orgId,
                                   PublicationRequestStatus status) {
        return inTx(() -> {
            BlogPostEntity src = em.find(BlogPostEntity.class, sourcePostId);
            BlogPostPublicationRequestEntity r = BlogPostPublicationRequestEntity.builder()
                    .sourcePostId(sourcePostId).teamId(teamId).organizationId(orgId).applicantId(applicantId)
                    .status(status)
                    .snapshotTitle(src.getTitle()).snapshotBody(src.getBody()).snapshotExcerpt(src.getExcerpt())
                    .snapshotCoverImageUrl(src.getCoverImageUrl()).sourcePostVersion(src.getVersion())
                    .requestedVisibility(Visibility.MEMBERS_ONLY)
                    .approvedVisibility(status == PublicationRequestStatus.PENDING ? null : Visibility.MEMBERS_ONLY)
                    .reviewedAt(status == PublicationRequestStatus.PENDING ? null : Instant.now())
                    .build();
            em.persist(r);
            em.flush();
            return r.getId();
        });
    }

    /** 承認済みの申請と写し（申請 API を通さずに作る。封鎖・取り下げの試練用）。 */
    protected record Copy(UUID requestId, long copyId) {
    }

    protected Copy copyOf(long sourcePostId, long applicantId, Long teamId, Long orgId, Visibility visibility,
                          PostStatus status, LocalDateTime publishedAt) {
        return inTx(() -> {
            BlogPostEntity src = em.find(BlogPostEntity.class, sourcePostId);
            BlogPostPublicationRequestEntity r = BlogPostPublicationRequestEntity.builder()
                    .sourcePostId(sourcePostId).teamId(teamId).organizationId(orgId).applicantId(applicantId)
                    .status(PublicationRequestStatus.APPROVED)
                    .snapshotTitle(src.getTitle()).snapshotBody(src.getBody()).snapshotExcerpt(src.getExcerpt())
                    .snapshotCoverImageUrl(src.getCoverImageUrl()).sourcePostVersion(src.getVersion())
                    .requestedVisibility(visibility).approvedVisibility(visibility)
                    .reviewedAt(Instant.now())
                    .build();
            em.persist(r);
            em.flush();
            BlogPostEntity copy = BlogPostEntity.builder()
                    .teamId(teamId).organizationId(orgId).authorId(applicantId)
                    .sourcePostId(sourcePostId).publicationRequestId(r.getId())
                    .title(src.getTitle()).slug("cp-" + UUID.randomUUID()).body(src.getBody())
                    .excerpt(src.getExcerpt()).coverImageUrl(src.getCoverImageUrl())
                    .postType(PostType.BLOG).visibility(visibility).status(status).publishedAt(publishedAt)
                    .ranchPublicationHistorical(true)
                    .readingTimeMinutes((short) 1)
                    .build();
            em.persist(copy);
            em.flush();
            return new Copy(r.getId(), copy.getId());
        });
    }

    protected Copy publishedTeamCopy(long sourcePostId, Visibility visibility) {
        return copyOf(sourcePostId, c.yamada, c.soccer, null, visibility, PostStatus.PUBLISHED,
                LocalDateTime.now().minusHours(1));
    }

    // ═════════════════════════════════════════════════════════════════════
    // HTTP
    // ═════════════════════════════════════════════════════════════════════

    protected static Map<String, Object> toTeam(Long teamId, String visibility) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("teamId", teamId);
        body.put("requestedVisibility", visibility);
        return body;
    }

    protected static Map<String, Object> toOrg(Long orgId, String visibility) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("organizationId", orgId);
        body.put("requestedVisibility", visibility);
        return body;
    }

    protected static Map<String, Object> approveBody(Object version, String visibility) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("version", version);
        body.put("visibility", visibility);
        return body;
    }

    protected static Map<String, Object> rejectBody(Object version, String reason) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("version", version);
        body.put("rejectionReason", reason);
        return body;
    }

    protected MvcResult apply(Long viewer, Object postId, Map<String, ?> body) throws Exception {
        return send(post(MY_POSTS + "/{id}/publication-requests", postId), viewer, body);
    }

    protected MvcResult cancel(Long viewer, Object requestId) throws Exception {
        return send(delete(MY_REQUESTS + "/{requestId}", requestId), viewer, null);
    }

    protected MvcResult approve(Long viewer, Object requestId, Map<String, ?> body) throws Exception {
        return send(patch(REVIEW + "/{requestId}/approve", requestId), viewer, body);
    }

    protected MvcResult reject(Long viewer, Object requestId, Map<String, ?> body) throws Exception {
        return send(patch(REVIEW + "/{requestId}/reject", requestId), viewer, body);
    }

    protected MvcResult withdraw(Long viewer, Object postId) throws Exception {
        return send(delete(PUBLICATIONS + "/{postId}", postId), viewer, null);
    }

    /** viewer が null なら未認証。 */
    protected MvcResult send(MockHttpServletRequestBuilder request, Long viewer, Object body) throws Exception {
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body));
        }
        if (viewer != null) {
            request.with(user(viewer.toString()));
        }
        return mockMvc.perform(request).andReturn();
    }

    /** 「ステータス」または「ステータス エラーコード」の 1 行に畳む（成功はコードなし）。 */
    protected String outcome(MvcResult result) throws Exception {
        int status = result.getResponse().getStatus();
        if (status < 400) {
            return String.valueOf(status);
        }
        String body = result.getResponse().getContentAsString();
        String code = body.isBlank() ? null : objectMapper.readTree(body).path("error").path("code").asText(null);
        return code == null ? String.valueOf(status) : status + " " + code;
    }

    protected String errorMessage(MvcResult result) throws Exception {
        String body = result.getResponse().getContentAsString();
        return body.isBlank() ? null : objectMapper.readTree(body).path("error").path("message").asText(null);
    }

    protected JsonNode data(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
    }

    protected UUID requestIdOf(MvcResult result) throws Exception {
        return UUID.fromString(data(result).path("id").asText());
    }

    // ═════════════════════════════════════════════════════════════════════
    // DB の読み取り
    // ═════════════════════════════════════════════════════════════════════

    protected void flush() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            em.flush();
            em.clear();
        }
    }

    protected static boolean flag(Object value) {
        if (value instanceof Boolean b) {
            return b;
        }
        return value != null && ((Number) value).intValue() != 0;
    }

    protected static byte[] bin(UUID id) {
        ByteBuffer buffer = ByteBuffer.allocate(16);
        buffer.putLong(id.getMostSignificantBits());
        buffer.putLong(id.getLeastSignificantBits());
        return buffer.array();
    }

    protected static UUID uuid(Object binary) {
        if (binary == null) {
            return null;
        }
        if (binary instanceof UUID id) {
            return id;
        }
        ByteBuffer buffer = ByteBuffer.wrap((byte[]) binary);
        return new UUID(buffer.getLong(), buffer.getLong());
    }

    /**
     * 生 SQL で読んだ DATETIME 列の値を、業務の壁時計（{@link UserZoneLocalDateTimeParser#SERVER_ZONE}）の時刻に直す。
     *
     * <p>DB の格納基準は UTC（{@code hibernate.jdbc.time_zone=UTC}、接続は {@code serverTimezone=UTC}）なので、
     * JdbcTemplate で読んだ値は UTC 基準の壁時計になる。Entity から見える {@code published_at}（壁時計）や
     * {@code LocalDateTime.now()} と比べるには SERVER_ZONE の時刻へ直す必要がある（直さないと 9 時間ずれる）。</p>
     */
    protected static LocalDateTime dateTime(Object value) {
        if (value == null) {
            return null;
        }
        java.time.Instant stored = value instanceof java.sql.Timestamp ts
                ? ts.toLocalDateTime().toInstant(java.time.ZoneOffset.UTC)
                : ((LocalDateTime) value).toInstant(java.time.ZoneOffset.UTC);
        return LocalDateTime.ofInstant(stored, UserZoneLocalDateTimeParser.SERVER_ZONE);
    }

    /**
     * 行の BINARY(16) の値（UUID の列）を {@link UUID} に直す。{@code byte[]} のままだと {@link Map#equals} が
     * 配列の同一性で比べてしまい、「行が変わらない」の比較が常に偽になるため。
     */
    protected static Map<String, Object> normalized(Map<String, Object> row) {
        if (row == null) {
            return null;
        }
        row.replaceAll((key, value) -> value instanceof byte[] bytes && bytes.length == 16 ? uuid(bytes) : value);
        return row;
    }

    protected static List<Map<String, Object>> normalized(List<Map<String, Object>> rows) {
        rows.forEach(BlogPublicationItSupport::normalized);
        return rows;
    }

    protected Map<String, Object> requestRow(UUID id) {
        flush();
        return normalized(jdbc.queryForMap("SELECT * FROM blog_post_publication_requests WHERE id = ?",
                (Object) bin(id)));
    }

    protected String requestStatus(UUID id) {
        return String.valueOf(requestRow(id).get("status"));
    }

    protected int requestVersion(UUID id) {
        return ((Number) requestRow(id).get("version")).intValue();
    }

    protected List<Map<String, Object>> requestsOf(long sourcePostId) {
        flush();
        return normalized(jdbc.queryForList(
                "SELECT * FROM blog_post_publication_requests WHERE source_post_id = ? ORDER BY created_at, id",
                sourcePostId));
    }

    protected long countRequests(long sourcePostId, String status) {
        flush();
        return jdbc.queryForObject("SELECT COUNT(*) FROM blog_post_publication_requests "
                + "WHERE source_post_id = ? AND status = ?", Long.class, sourcePostId, status);
    }

    /** 論理削除済みも含めて読む。 */
    protected Map<String, Object> postRow(long id) {
        flush();
        return normalized(jdbc.queryForMap("SELECT * FROM blog_posts WHERE id = ?", id));
    }

    /** 掲載元の生存中の写し。 */
    protected List<Map<String, Object>> liveCopies(long sourcePostId) {
        flush();
        return normalized(jdbc.queryForList(
                "SELECT * FROM blog_posts WHERE source_post_id = ? AND deleted_at IS NULL ORDER BY id", sourcePostId));
    }

    protected Map<String, Object> liveTeamCopy(long sourcePostId, long teamId) {
        flush();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM blog_posts WHERE source_post_id = ? AND team_id = ? AND deleted_at IS NULL",
                sourcePostId, teamId);
        return rows.isEmpty() ? null : normalized(rows.get(0));
    }

    protected long pinCount(UUID requestId) {
        flush();
        return jdbc.queryForObject("SELECT COUNT(*) FROM blog_post_publication_request_media "
                + "WHERE publication_request_id = ?", Long.class, (Object) bin(requestId));
    }

    /** 「何も変えない」の比較用: 申請行・写し・掲載元・固定の行を 1 つの文字列に畳む。 */
    protected String worldOf(long sourcePostId) {
        flush();
        StringBuilder sb = new StringBuilder();
        for (Map<String, Object> r : jdbc.queryForList("SELECT id, status, version, reviewer_id, reviewed_at, "
                + "approved_visibility, applicant_id, rejection_reason FROM blog_post_publication_requests "
                + "WHERE source_post_id = ? ORDER BY id", sourcePostId)) {
            sb.append(uuid(r.get("id"))).append(r.get("status")).append(r.get("version")).append(r.get("reviewer_id"))
                    .append(r.get("reviewed_at")).append(r.get("approved_visibility")).append(r.get("applicant_id"))
                    .append(r.get("rejection_reason")).append('|');
        }
        for (Map<String, Object> p : jdbc.queryForList("SELECT id, title, body, status, visibility, version, "
                + "publication_request_id, deleted_at FROM blog_posts WHERE id = ? OR source_post_id = ? ORDER BY id",
                sourcePostId, sourcePostId)) {
            sb.append(p.get("id")).append(p.get("title")).append(p.get("body")).append(p.get("status"))
                    .append(p.get("visibility")).append(p.get("version")).append(uuid(p.get("publication_request_id")))
                    .append(p.get("deleted_at")).append('|');
        }
        sb.append(jdbc.queryForObject("SELECT COUNT(*) FROM blog_post_publication_request_media m "
                + "JOIN blog_post_publication_requests r ON r.id = m.publication_request_id WHERE r.source_post_id = ?",
                Long.class, sourcePostId));
        return sb.toString();
    }

    protected long notificationCount(long userId, String type) {
        flush();
        return jdbc.queryForObject("SELECT COUNT(*) FROM notifications WHERE user_id = ? AND notification_type = ?",
                Long.class, userId, type);
    }

    protected void leaveTeam(long userId, long teamId) {
        inTx(() -> {
            em.createNativeQuery("UPDATE memberships SET left_at = GREATEST(NOW(), joined_at), "
                            + "leave_reason = 'REMOVED', effort_share_disposition = 'REVOKED', updated_at = NOW() WHERE user_id = :u AND scope_type = 'TEAM' AND scope_id = :t "
                            + "AND left_at IS NULL")
                    .setParameter("u", userId).setParameter("t", teamId).executeUpdate();
            em.flush();
        });
    }

    protected void setAutoApprove(Long teamId, Long orgId, boolean on) {
        inTx(() -> {
            String column = teamId != null ? "team_id" : "organization_id";
            Long scopeId = teamId != null ? teamId : orgId;
            int updated = em.createNativeQuery("UPDATE blog_scope_settings SET publication_auto_approve = :on "
                            + "WHERE " + column + " = :id")
                    .setParameter("on", on).setParameter("id", scopeId).executeUpdate();
            if (updated == 0) {
                em.persist(com.mannschaft.app.cms.entity.BlogScopeSettingsEntity.builder()
                        .teamId(teamId).organizationId(orgId).publicationAutoApprove(on).build());
            }
            em.flush();
        });
    }
}
