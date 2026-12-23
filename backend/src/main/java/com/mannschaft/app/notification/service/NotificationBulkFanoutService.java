package com.mannschaft.app.notification.service;

import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.notification.NotificationPriority;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.api.ShiftBudgetHourlyRateMissingNoticeApi;
import com.mannschaft.app.notification.api.ShiftBudgetThresholdNoticeApi;
import com.mannschaft.app.notification.entity.NotificationEntity;
import com.mannschaft.app.notification.fanout.NotificationFanoutJob;
import com.mannschaft.app.notification.fanout.NotificationFanoutJobRepository;
import com.mannschaft.app.notification.fanout.NotificationFanoutJobStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 通知 fan-out 抜本改修 P1: 受信者チャンクを<b>バルク INSERT ＋ チャンクコミット</b>で作成し、
 * 専用プールで一括配信する書き込みファサード。
 *
 * <h2>なぜ JdbcTemplate 多値 INSERT か</h2>
 * <p>{@code notifications.id} は {@code IDENTITY}（AUTO_INCREMENT）採番であり、Hibernate は IDENTITY 戦略の
 * エンティティに対して JDBC バッチ INSERT を無効化する（挿入直後に生成キーを得るため 1 行ずつ発行せざるを得ない）。
 * その結果 {@code saveAll} でも受信者数ぶんの INSERT 文が発行され、50 万人配信で INSERT 文数が線形に膨らむ。
 * これを断つため、本サービスは JPA を迂回して {@link JdbcTemplate} で <b>1 文＝複数行</b>の多値 INSERT を発行する。
 * 発行文数は受信者数でなく<b>チャンク数</b>に比例する（AC-9）。多値 INSERT でも auto_increment の採番 id を
 * {@link GeneratedKeyHolder} で取得して配信エンティティへ戻し、リアルタイム配信ペイロードに id を載せる。</p>
 *
 * <h2>チャンクコミット（AC-7 の同期ブロック解消の要）</h2>
 * <p>1 チャンク＝1 トランザクション（{@link TransactionTemplate} の {@code REQUIRES_NEW}）で確定する。
 * 50 万行を単一の長時間トランザクションに束ねると、コミットまでロック・undo ログ・レプリケーション遅延が
 * 積み上がり、村行事作成 API を長時間ブロックする。チャンクごとに独立コミットすることで、呼び出し側の
 * ストリーム（キーセットページング）と噛み合い、メモリもロック保持時間も有界になる。</p>
 *
 * <h2>per-row 意味論の保持（AC-4）</h2>
 * <p>多値 INSERT でも {@code is_read=0} / {@code snoozed_until=NULL} / {@code scope_type} / 受信者ごと一意の
 * {@code user_id} など per-row 既定を現行（JPA {@code save}）と同一に充填する。{@code organization_id} も
 * 列に含めて充填する（シャード布石 4-B・AC-12。現行の {@code createNotificationPreAuthorized} 相当で
 * 未指定時は NULL）。</p>
 */
@Slf4j
@Service
public class NotificationBulkFanoutService {

    /**
     * notifications への多値 INSERT の列並び。{@code id} は AUTO_INCREMENT のため列に含めない
     * （現行挙動と同じく DB 採番）。{@code read_at} / {@code channels_sent} / {@code snoozed_until} は
     * 現行同様 NULL（列に含めない＝既定 NULL）。SQL 文字列に {@code insert into notifications} を含めることで
     * データソース層の計測（AC-9）が JPA/JdbcTemplate を問わず同一物差しで数えられる。
     */
    private static final String INSERT_COLUMNS =
            "user_id, organization_id, notification_type, priority, title, body, "
            + "source_type, source_id, scope_type, scope_id, action_url, actor_id, is_read, created_at";
    /**
     * 1 行ぶんの VALUES タプル。<b>{@code created_at} だけはプレースホルダではなく SQL リテラル
     * {@code UTC_TIMESTAMP()}</b> であり、Java 側から値を束縛しない（末尾の 14 列目に対応する）。
     * 理由は {@link #bulkInsertReturningIds} の Javadoc を参照。したがって束縛する値は 13 個である。
     */
    private static final String ROW_PLACEHOLDERS = "(?,?,?,?,?,?,?,?,?,?,?,?,?,UTC_TIMESTAMP())";
    private static final int COLS_PER_ROW = 13;

    private final JdbcTemplate jdbcTemplate;
    private final NotificationDispatchService dispatchService;
    private final NotificationFanoutJobRepository fanoutJobs;
    private final TransactionTemplate chunkTxTemplate;

    public NotificationBulkFanoutService(JdbcTemplate jdbcTemplate,
                                         NotificationDispatchService dispatchService,
                                         PlatformTransactionManager transactionManager,
                                         NotificationFanoutJobRepository fanoutJobs) {
        this.jdbcTemplate = jdbcTemplate;
        this.dispatchService = dispatchService;
        this.fanoutJobs = fanoutJobs;
        // 1 チャンク＝独立トランザクション。呼び出し側の tx 文脈に依存せず必ず自前でコミットする。
        this.chunkTxTemplate = new TransactionTemplate(transactionManager);
        this.chunkTxTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * 受信者チャンク（呼び出し側でチャンクサイズに刻み済み・null 除去済み）を、
     * 1 トランザクションでバルク INSERT し、専用プールで一括配信する。
     *
     * <p>チャンク全体で同一の title / body を使う版。{@link #insertAndDispatchChunk(List, String,
     * NotificationPriority, String, Long, NotificationScopeType, Long, String, Long, Long)}
     * （受信者ごとに文面が異なる版）へ委譲するだけであり、INSERT 文数・トランザクション数は同じ
     * 「1 チャンクにつき 1」である。</p>
     *
     * @param recipients       受信者 user_id チャンク（非 null・非空・null 要素を含まないこと）
     * @param notificationType 通知種別
     * @param priority         優先度
     * @param title            タイトル（チャンク全体で共通）
     * @param body             本文（チャンク全体で共通）
     * @param sourceType       ソース種別
     * @param sourceId         ソースID（NULL 可）
     * @param scopeType        通知スコープ種別
     * @param scopeId          通知スコープID（NULL 可）
     * @param actionUrl        アクションURL
     * @param actorId          実行者ID（NULL 可）
     * @param organizationId   組織ID（NULL 可・テナント絞り込み布石）
     */
    public void insertAndDispatchChunk(List<Long> recipients,
                                       String notificationType, NotificationPriority priority,
                                       String title, String body,
                                       String sourceType, Long sourceId,
                                       NotificationScopeType scopeType, Long scopeId,
                                       String actionUrl, Long actorId, Long organizationId) {
        if (recipients == null || recipients.isEmpty()) {
            return;
        }
        List<RecipientMessage> rows = new ArrayList<>(recipients.size());
        for (Long userId : recipients) {
            rows.add(new RecipientMessage(userId, title, body));
        }
        insertAndDispatchChunk(rows, notificationType, priority, sourceType, sourceId,
                scopeType, scopeId, actionUrl, actorId, organizationId);
    }

    /**
     * <b>受信者ごとに title / body が異なる</b>チャンクを、1 トランザクションでバルク INSERT し、
     * 専用プールで一括配信する（Issue #2871）。
     *
     * <h2>なぜロケール別に分割しなくてよいのか（AC-3）</h2>
     * <p>{@code notifications} への多値 INSERT は元から 1 行 14 列で title / body を<b>per-row に</b>
     * 持っている（{@link #ROW_PLACEHOLDERS}）。共有引数になっていたのは Java 側の API だけだった。
     * したがって 6 ロケールが混在するチャンクでも、発行する INSERT は<b>1 文</b>・トランザクションも
     * <b>1 個</b>のままである（受信者数にもロケール数にも比例しない）。</p>
     *
     * <p>受信者を locale ごとにグループ分けして 6 回 INSERT する案は却下した。現状 190 件/秒で SLO 未達の
     * 局面で書き込み経路を 1→最大 6 に細分化するのは不適であり、さらに at-least-once の重複上限
     * （クラッシュ時に再送されうる件数）がチャンク単位で崩れる。</p>
     *
     * @param rows             受信者ごとの user_id ＋ title ＋ body（非 null・非空）
     * @param notificationType 通知種別
     * @param priority         優先度
     * @param sourceType       ソース種別
     * @param sourceId         ソースID（NULL 可）
     * @param scopeType        通知スコープ種別
     * @param scopeId          通知スコープID（NULL 可）
     * @param actionUrl        アクションURL
     * @param actorId          実行者ID（NULL 可）
     * @param organizationId   組織ID（NULL 可・テナント絞り込み布石）
     */
    public void insertAndDispatchChunk(List<RecipientMessage> rows,
                                       String notificationType, NotificationPriority priority,
                                       String sourceType, Long sourceId,
                                       NotificationScopeType scopeType, Long scopeId,
                                       String actionUrl, Long actorId, Long organizationId) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        List<NotificationEntity> seeds = notificationSeeds(rows, notificationType, priority, sourceType, sourceId,
                scopeType, scopeId, actionUrl, actorId, organizationId);
        List<Long> generatedIds = chunkTxTemplate.execute(status -> bulkInsertReturningIds(seeds));
        dispatchService.dispatchBatch(attachGeneratedIds(seeds, generatedIds));
    }

    /** 予算通知専用。通知行と再開カーソルを一緒に確定してから、採番済みの通知だけを配信へ渡す。 */
    public BudgetChunkProgress commitAndDispatchBudgetChunk(UUID jobId, long expectedCursor,
                                                           List<RecipientMessage> rows) {
        BudgetChunkCommit result = Objects.requireNonNull(
                chunkTxTemplate.execute(status -> commitBudgetChunk(jobId, expectedCursor, rows)));
        if (!result.notifications().isEmpty()) {
            dispatchService.dispatchBatch(result.notifications());
        }
        return result.progress();
    }

    private BudgetChunkCommit commitBudgetChunk(UUID jobId, long expectedCursor, List<RecipientMessage> rows) {
        var job = fanoutJobs.findByIdForUpdate(jobId).orElseThrow();
        validateBudgetJob(job);
        long storedCursor = job.getCursorSubjectId();
        if (job.getStatus() != NotificationFanoutJobStatus.RUNNING) {
            return new BudgetChunkCommit(new BudgetChunkProgress(storedCursor, true), List.of());
        }
        if (expectedCursor != storedCursor) {
            // 確定結果の喪失・並行実行で古いページが来た場合は、DB上の位置から受信者を引き直す。
            return new BudgetChunkCommit(new BudgetChunkProgress(storedCursor, false), List.of());
        }
        if (rows.isEmpty()) {
            job.setStatus(NotificationFanoutJobStatus.DONE);
            job.setUpdatedAt(LocalDateTime.ofInstant(Instant.now(), UserZoneLocalDateTimeParser.SERVER_ZONE));
            return new BudgetChunkCommit(new BudgetChunkProgress(storedCursor, true), List.of());
        }

        long nextCursor = storedCursor;
        for (RecipientMessage row : rows) {
            if (row.userId() == null || row.userId() <= nextCursor) {
                throw new IllegalArgumentException("予算通知の受信者IDは再開位置以降の昇順で指定してください");
            }
            nextCursor = row.userId();
        }
        List<NotificationEntity> seeds = notificationSeeds(rows, job.getNotificationType(), job.getPriority(),
                job.getSourceType(), job.getSourceId(), NotificationScopeType.ORGANIZATION, job.getOrganizationId(),
                job.getActionUrl(), job.getActorId(), job.getOrganizationId());
        List<Long> ids = bulkInsertReturningIds(seeds);
        if (ids.size() != seeds.size() || ids.stream().anyMatch(id -> id == null || id <= 0)) {
            throw new IllegalStateException("予算通知の行と採番IDが一致しません");
        }
        job.setCursorSubjectId(nextCursor);
        job.setInsertedCount(job.getInsertedCount() + ids.size());
        job.setUpdatedAt(LocalDateTime.ofInstant(Instant.now(), UserZoneLocalDateTimeParser.SERVER_ZONE));
        return new BudgetChunkCommit(new BudgetChunkProgress(nextCursor, false), attachGeneratedIds(seeds, ids));
    }

    private static void validateBudgetJob(NotificationFanoutJob job) {
        boolean validScope = switch (job.getNotificationType()) {
            case ShiftBudgetThresholdNoticeApi.NOTIFICATION_TYPE ->
                    ShiftBudgetThresholdNoticeApi.RECIPIENT_SCOPE.equals(job.getScopeType())
                            && Long.parseLong(job.getScopeRef()) > 0;
            case ShiftBudgetHourlyRateMissingNoticeApi.NOTIFICATION_TYPE ->
                    ShiftBudgetHourlyRateMissingNoticeApi.RECIPIENT_SCOPE.equals(job.getScopeType())
                            && Objects.toString(job.getOrganizationId()).equals(job.getScopeRef());
            default -> false;
        };
        if (!validScope || job.getOrganizationId() == null || job.getOrganizationId() <= 0
                || job.getShardCount() != 1 || job.getShardIndex() != 0) {
            throw new IllegalArgumentException("予算通知の種別・スコープ・シャードが一致しません");
        }
    }

    public record BudgetChunkProgress(long cursor, boolean finished) {}

    private record BudgetChunkCommit(BudgetChunkProgress progress, List<NotificationEntity> notifications) {}

    private List<NotificationEntity> notificationSeeds(List<RecipientMessage> rows, String notificationType,
                                                       NotificationPriority priority, String sourceType, Long sourceId,
                                                       NotificationScopeType scopeType, Long scopeId,
                                                       String actionUrl, Long actorId, Long organizationId) {
        LocalDateTime now = LocalDateTime.now();
        NotificationPriority effectivePriority = priority == null ? NotificationPriority.NORMAL : priority;
        // INSERT 値の素材となる通知（id は未採番＝null）。バルク INSERT 後に DB 採番 id を戻す。
        List<NotificationEntity> seeds = new ArrayList<>(rows.size());
        for (RecipientMessage row : rows) {
            seeds.add(NotificationEntity.builder()
                    .userId(row.userId())
                    .organizationId(organizationId)
                    .notificationType(notificationType)
                    .priority(effectivePriority)
                    .title(row.title())
                    .body(row.body())
                    .sourceType(sourceType)
                    .sourceId(sourceId)
                    .scopeType(scopeType)
                    .scopeId(scopeId)
                    .actionUrl(actionUrl)
                    .actorId(actorId)
                    .isRead(false)
                    .createdAt(now)
                    .build());
        }

        return seeds;
    }

    /**
     * バルク INSERT する 1 行ぶん（受信者 ＋ その受信者に配る文面）。
     *
     * <p>Issue #2871 でロケール別配信に対応するために導入。従来は「受信者 ID のリスト ＋ 共有の
     * title/body」という API だったため、受信者ごとに文面を変える表現力が Java 側に無かった。</p>
     */
    public record RecipientMessage(Long userId, String title, String body) {
    }

    /**
     * 多値 INSERT を 1 文で発行し、auto_increment で採番された id を<b>挿入順</b>で返す（AC-9 のバルク性は不変）。
     *
     * <p>MySQL Connector/J は多値 INSERT でも {@code getGeneratedKeys()} で全行ぶんの採番 id を挿入順に返す。
     * {@link GeneratedKeyHolder#getKeyList()} でそれを受け取り、各行に対応させる。</p>
     *
     * <h2>{@code created_at} を Java から束縛しない理由（CMP-260909-1446）</h2>
     * <p>本アプリの DB 格納基準は {@code spring.jpa.properties.hibernate.jdbc.time_zone: UTC} により
     * <b>UTC 壁時計</b>である。JPA 経路は {@code @PrePersist} の {@code LocalDateTime.now()}（JST 壁時計）を
     * Hibernate が UTC へ変換して格納するが、本メソッドは JPA を迂回するためその変換が掛からない。
     * 以前はここで {@code LocalDateTime}（JST 壁時計）をそのまま束縛しており、bulk 経路の通知だけが
     * <b>正より 9 時間先</b>に格納されていた。その結果、{@code created_at DESC} の通知一覧では bulk 経路の
     * 通知が未来として先頭に居座り、JPA 経路の通知（閾値超過警告など）が下方に埋もれていた。</p>
     *
     * <p>是正として {@code created_at} を<b>プレースホルダから外し、SQL リテラル {@code UTC_TIMESTAMP()}</b>
     * に委ねる。{@code UTC_TIMESTAMP()} は接続セッションのタイムゾーン設定に依らず UTC 壁時計を返すため、
     * JPA 経路と格納基準が一致する。同一ステートメント内では値が一定なので「1 チャンクの全行が同一時刻」
     * という従来の性質もそのまま保たれる。素の {@code NOW()} はセッション TZ 依存なので使ってはならない。
     * 同型の前例は {@code AnnouncementReadStatusRepository#markAllAsReadByFeedIds}（{@code read_at}）。</p>
     *
     * <p><b>Java 側で {@code LocalDateTime.now(ZoneOffset.UTC)} を渡す案は採らない。</b> 値としては正しく
     * なるが、「Java 側で壁時計を作って束縛する」流儀が残るため、誤った実装と機械的に見分けられなくなる
     * （番人 {@code RawSqlTimeColumnGuardTest} が検出できない）。</p>
     *
     * <h2>DB の値と配信ペイロードの値は別物である</h2>
     * <p>DB へ入るのは上記のとおり UTC 壁時計だが、{@code seeds} の in-memory {@code createdAt} は
     * サーバ既定ゾーン（JST）の壁時計のままであり、そのまま WebSocket/Push の配信ペイロードに載る。
     * これは JPA 経路の in-memory 値（{@code @PrePersist} の {@code LocalDateTime.now()}）と同じ意味であり、
     * <b>UTC へ寄せてはならない</b>（寄せると FE が受け取る時刻だけが 9 時間ずれる）。
     * 固定テスト: {@code NotificationBulkFanoutDispatchPayloadTest}。</p>
     */
    private List<Long> bulkInsertReturningIds(List<NotificationEntity> entities) {
        StringBuilder sqlBuilder = new StringBuilder(
                "INSERT INTO notifications (" + INSERT_COLUMNS + ") VALUES ");
        Object[] args = new Object[entities.size() * COLS_PER_ROW];
        int a = 0;
        for (int i = 0; i < entities.size(); i++) {
            if (i > 0) {
                sqlBuilder.append(',');
            }
            sqlBuilder.append(ROW_PLACEHOLDERS);
            NotificationEntity e = entities.get(i);
            args[a++] = e.getUserId();
            args[a++] = e.getOrganizationId();
            args[a++] = e.getNotificationType();
            args[a++] = e.getPriority() == null ? null : e.getPriority().name();
            args[a++] = e.getTitle();
            args[a++] = e.getBody();
            args[a++] = e.getSourceType();
            args[a++] = e.getSourceId();
            args[a++] = e.getScopeType() == null ? null : e.getScopeType().name();
            args[a++] = e.getScopeId();
            args[a++] = e.getActionUrl();
            args[a++] = e.getActorId();
            args[a++] = Boolean.FALSE;          // is_read: per-row 既定（AC-4）
            // created_at はここでは束縛しない。SQL リテラル UTC_TIMESTAMP() が値を作る
            // （ROW_PLACEHOLDERS / 本メソッドの Javadoc「created_at を Java から束縛しない理由」参照）。
        }
        final String sql = sqlBuilder.toString();

        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            return ps;
        }, keyHolder);

        List<Map<String, Object>> keyRows = keyHolder.getKeyList();
        List<Long> ids = new ArrayList<>(keyRows.size());
        for (Map<String, Object> row : keyRows) {
            Object value = row.get("GENERATED_KEY");
            if (value == null && !row.isEmpty()) {
                // ドライバによりキー列名が異なる場合に備え、単一列の値をそのまま採る。
                value = row.values().iterator().next();
            }
            ids.add(value == null ? null : ((Number) value).longValue());
        }
        return ids;
    }

    /**
     * 採番 id を配信エンティティへ戻す。id と行が 1:1 対応する場合は {@code toBuilder().id(...)} で id を載せた
     * 新インスタンスを返す。想定外に採番数が挿入行数と一致しない場合は、配信を止めるより id なしで配信を優先し
     * （欠落より配信）、その旨を警告として可視化する。
     */
    private List<NotificationEntity> attachGeneratedIds(List<NotificationEntity> seeds, List<Long> generatedIds) {
        if (generatedIds == null || generatedIds.size() != seeds.size()) {
            log.warn("バルク INSERT の採番 id 数が挿入行数と一致しない: keys={}, rows={}。id なしで配信する",
                    generatedIds == null ? "null" : generatedIds.size(), seeds.size());
            return seeds;
        }
        List<NotificationEntity> withId = new ArrayList<>(seeds.size());
        for (int i = 0; i < seeds.size(); i++) {
            Long id = generatedIds.get(i);
            withId.add(id == null ? seeds.get(i) : seeds.get(i).toBuilder().id(id).build());
        }
        return withId;
    }
}
