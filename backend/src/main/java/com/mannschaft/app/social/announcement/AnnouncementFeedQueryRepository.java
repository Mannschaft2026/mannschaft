package com.mannschaft.app.social.announcement;

import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import jakarta.persistence.Tuple;
import jakarta.persistence.TypedQuery;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.ArrayList;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

/**
 * お知らせフィードのカーソルページングクエリリポジトリ（F02.6）。
 *
 * <p>
 * ウィジェット一覧取得専用の複合クエリを実装する。
 * {@link FriendFeedQueryRepository} のパターンを踏襲し、
 * {@link EntityManager} + JPQL でカーソルページングを実現する。
 * </p>
 *
 * <p>
 * <b>並び順</b>: ピン留め優先（{@code is_pinned DESC}）→ 新着順（{@code created_at DESC}）。
 * 優先度（URGENT → IMPORTANT → NORMAL）による並び替えは Service 層またはフロントエンドで実装する。
 * </p>
 *
 * <p>
 * <b>フィルタリング</b>:
 * <ul>
 *   <li>スコープ（{@code scope_type + scope_id}）で絞り込む</li>
 *   <li>期限切れ（{@code expires_at IS NULL OR expires_at > NOW()}）を除外する</li>
 *   <li>元コンテンツ削除済み（{@code source_deleted_at IS NULL}）を除外する</li>
 *   <li>閲覧者が閲覧できる visibility 集合での絞り込み（{@code visibility IN (許可集合)}・WHERE 句に組み込み、Service 層の if 文に依存しない）</li>
 *   <li>カーソル（{@code id < cursor}）でページング</li>
 * </ul>
 * </p>
 *
 * <p>
 * <b>戻り値件数</b>: {@code limit + 1} 件取得して次ページの有無を判定するのは呼び出し元（Service 層）の責務。
 * </p>
 */
@Repository
@RequiredArgsConstructor
public class AnnouncementFeedQueryRepository {

    /** 個人横断フィード取得時のスコープと閲覧可能範囲。 */
    public record PersonalScopeAccess(
            AnnouncementScopeType scopeType,
            Long scopeId,
            Set<String> allowedVisibilities) {
    }

    /**
     * 元コンテンツが公開済みのお知らせだけを残す条件（N9）。ブログ・タイムライン投稿・アンケート・回覧板の状態に追従する。
     *
     * <p>{@code BLOG_POST}・{@code TIMELINE_POST} の行は「公開済み（{@code status = PUBLISHED}）で論理削除されていない元が
     * <b>存在する</b>」ときだけ出す（fail-closed）。下書きのまま作られた既存行・公開後に下書きへ戻された記事・
     * 論理削除された元（ブログの論理削除、タイムラインの {@code softDelete}）・元が存在しない孤児行のお知らせは、
     * タイトル・抜粋のキャッシュごと一覧に出さない。両エンティティは {@code @SQLRestriction("deleted_at IS NULL")} を持ち、
     * 「非公開の元が存在しない」で判定すると論理削除済みの元が見えずに素通りするため、存在を正として判定する
     * （{@code deletedAt IS NULL} も明示する）。元コンテンツの削除は {@code ContentDeletedEvent}（現状どこからも発行されない）
     * に頼らない。アンケートは PUBLISHED / CLOSED、回覧板は ACTIVE / COMPLETED の未削除の元が存在する行だけ出す（CMP-261122-1300）。状態が復帰（再公開）すれば条件を満たして一覧に戻る。
     * 掲示板スレッドは、<b>論理削除されていないスレッドが存在する</b>行だけ出す（CMP-261231-1138。正式な削除は
     * {@code softDelete} のみで告知に印が立たないため、読む側で判定する。スレッド行の無い孤児も出さない）。
     * アンケートの専用スレッド（{@code sourceType = 'SURVEY'}）はさらに、親アンケートが同じ基準
     * （PUBLISHED / CLOSED の未削除）で存在する行だけ出す（ALIC-1。下書きアンケートの題名を漏らさない）。</p>
     *
     * <p>元コンテンツのドメインへは FK を張らず、ID 参照の相関サブクエリで読む
     * （{@code FriendFeedQueryRepository} がタイムライン投稿を読むのと同じ作法）。ID 指定の経路は同じ定義を
     * {@link AnnouncementSourcePublicationGuard} で判定する。他のソース種別は対象外。</p>
     */
    private static final String SOURCE_PUBLISHED_CONDITION = """
              AND (a.sourceType NOT IN (com.mannschaft.app.social.announcement.AnnouncementSourceType.BLOG_POST,
                                        com.mannschaft.app.social.announcement.AnnouncementSourceType.TIMELINE_POST,
                                        com.mannschaft.app.social.announcement.AnnouncementSourceType.SURVEY,
                                        com.mannschaft.app.social.announcement.AnnouncementSourceType.CIRCULATION_DOCUMENT,
                                        com.mannschaft.app.social.announcement.AnnouncementSourceType.BULLETIN_THREAD)
                   OR (a.sourceType = com.mannschaft.app.social.announcement.AnnouncementSourceType.BLOG_POST
                       AND EXISTS (SELECT 1 FROM BlogPostEntity sb
                                   WHERE sb.id = a.sourceId
                                     AND sb.status = com.mannschaft.app.cms.PostStatus.PUBLISHED
                                     AND sb.deletedAt IS NULL))
                   OR (a.sourceType = com.mannschaft.app.social.announcement.AnnouncementSourceType.TIMELINE_POST
                       AND EXISTS (SELECT 1 FROM TimelinePostEntity st
                                   WHERE st.id = a.sourceId
                                     AND st.status = com.mannschaft.app.timeline.PostStatus.PUBLISHED
                                     AND st.deletedAt IS NULL))
                   OR (a.sourceType = com.mannschaft.app.social.announcement.AnnouncementSourceType.SURVEY
                       AND EXISTS (SELECT 1 FROM SurveyEntity ss
                                   WHERE ss.id = a.sourceId
                                     AND ss.status IN (com.mannschaft.app.survey.SurveyStatus.PUBLISHED,
                                                       com.mannschaft.app.survey.SurveyStatus.CLOSED)
                                     AND ss.deletedAt IS NULL))
                   OR (a.sourceType = com.mannschaft.app.social.announcement.AnnouncementSourceType.CIRCULATION_DOCUMENT
                       AND EXISTS (SELECT 1 FROM CirculationDocumentEntity sc
                                   WHERE sc.id = a.sourceId
                                     AND sc.status IN (com.mannschaft.app.circulation.CirculationStatus.ACTIVE,
                                                       com.mannschaft.app.circulation.CirculationStatus.COMPLETED)
                                     AND sc.deletedAt IS NULL))
                   OR (a.sourceType = com.mannschaft.app.social.announcement.AnnouncementSourceType.BULLETIN_THREAD
                       AND EXISTS (SELECT 1 FROM BulletinThreadEntity sbt
                                   WHERE sbt.id = a.sourceId
                                     AND sbt.deletedAt IS NULL
                                     AND (sbt.sourceType IS NULL
                                          OR sbt.sourceType <> 'SURVEY'
                                          OR EXISTS (SELECT 1 FROM SurveyEntity sbs
                                                     WHERE sbs.id = sbt.sourceId
                                                       AND sbs.status IN (com.mannschaft.app.survey.SurveyStatus.PUBLISHED,
                                                                          com.mannschaft.app.survey.SurveyStatus.CLOSED)
                                                       AND sbs.deletedAt IS NULL)))))
            """;

    /**
     * スコープ帰属を除いた可視性の条件（期限切れ・元の削除・visibility・元の公開状態）。{@link #VISIBLE_IN_SCOPE_WHERE} の
     * 説明のとおり、条件を変えるときは必ずここ（と {@link #SOURCE_PUBLISHED_CONDITION}）を変える。
     */
    private static final String VISIBLE_CONDITION = """
              AND (a.expiresAt IS NULL OR a.expiresAt > CURRENT_TIMESTAMP)
              AND a.sourceDeletedAt IS NULL
              AND a.visibility IN :allowedVisibilities
            """ + SOURCE_PUBLISHED_CONDITION;

    /**
     * 「そのスコープでその閲覧者に<b>可視な</b>お知らせ」を表す正準 WHERE 句（#2494）。
     *
     * <p><b>この定数が可視性判定の単一の真実源である。</b>
     * 一覧（{@link #findByScope}）と一括既読の対象抽出（{@link #findUnreadIdsByScope}）は
     * どちらもこの同一文字列を連結して JPQL を組み立てる。
     * 「一覧に出る集合＝既読にできる集合」という不変条件（裏目付第二陣 C-social / PR #2478）を
     * <b>規約ではなく構造で</b>担保するための措置であり、片方だけ条件を足す/落とすことが
     * 物理的にできない形にしてある。条件を変更する場合は必ずこの定数を変更すること
     * （個々のメソッド側に条件を書き足してはならない）。</p>
     *
     * <p>含まれる条件（順序も含めて 4 条件で全部）:</p>
     * <ul>
     *   <li>{@code scopeType + scopeId} — スコープ帰属</li>
     *   <li>{@code expiresAt IS NULL OR expiresAt > CURRENT_TIMESTAMP} — 期限切れ除外（<b>厳密な {@code >}</b>）</li>
     *   <li>{@code sourceDeletedAt IS NULL} — 元コンテンツ削除済み除外</li>
     *   <li>{@code visibility IN :allowedVisibilities} — 可視性</li>
     *   <li>{@link #SOURCE_PUBLISHED_CONDITION} — 元が公開済みで存在する行だけ（N9。掲示板は生きているスレッド。孤児・論理削除も除外）</li>
     * </ul>
     */
    private static final String VISIBLE_IN_SCOPE_WHERE = """
            WHERE a.scopeType = :scopeType
              AND a.scopeId = :scopeId
            """ + VISIBLE_CONDITION;

    /**
     * {@link #VISIBLE_IN_SCOPE_WHERE} の、同じ種別・同じ可視性集合のスコープをまとめて読む版（受信箱用。CMP-270101-0901）。
     * 可視性の条件は同じ定数 {@link #VISIBLE_CONDITION} を使う。
     */
    private static final String VISIBLE_IN_SCOPES_WHERE = """
            WHERE a.scopeType = :scopeType
              AND a.scopeId IN :scopeIds
            """ + VISIBLE_CONDITION;

    private final EntityManager em;

    /**
     * 受信箱の 1 段目: 同じ種別・同じ可視性集合のスコープ群で可視なお知らせの判定用の列（題名・抜粋は読まない）を、
     * 優先度の高い順 → 新しい順に最大 {@code limit} 件返す（CMP-270101-0901）。
     *
     * @return 列は id, scopeType, scopeId, sourceType, sourceId, priority, createdAt
     */
    public List<Tuple> findInboxRows(AnnouncementScopeType scopeType, Collection<Long> scopeIds,
            Set<String> allowedVisibilities, int limit) {
        return inScopes("""
                SELECT a.id AS id, a.scopeType AS scopeType, a.scopeId AS scopeId, a.sourceType AS sourceType,
                       a.sourceId AS sourceId, a.priority AS priority, a.createdAt AS createdAt
                FROM AnnouncementFeedEntity a
                """ + VISIBLE_IN_SCOPES_WHERE + """
                ORDER BY CASE a.priority WHEN 'URGENT' THEN 0 WHEN 'IMPORTANT' THEN 1 ELSE 2 END,
                         a.createdAt DESC, a.id DESC
                """, scopeType, scopeIds, allowedVisibilities).setMaxResults(limit).getResultList();
    }

    /**
     * 受信箱の 2 段目: 指定したお知らせのうち、いまも可視なものの題名・抜粋（CMP-270101-0901）。
     *
     * @return 列は id, scopeType, scopeId, title, excerpt
     */
    public List<Tuple> findInboxContents(AnnouncementScopeType scopeType, Collection<Long> scopeIds,
            Set<String> allowedVisibilities, Collection<Long> ids) {
        return inScopes("""
                SELECT a.id AS id, a.scopeType AS scopeType, a.scopeId AS scopeId, a.titleCache AS title,
                       a.excerptCache AS excerpt
                FROM AnnouncementFeedEntity a
                """ + VISIBLE_IN_SCOPES_WHERE + " AND a.id IN :ids", scopeType, scopeIds, allowedVisibilities)
                .setParameter("ids", ids).getResultList();
    }

    private TypedQuery<Tuple> inScopes(String jpql, AnnouncementScopeType scopeType, Collection<Long> scopeIds,
            Set<String> allowedVisibilities) {
        return em.createQuery(jpql, Tuple.class).setParameter("scopeType", scopeType)
                .setParameter("scopeIds", scopeIds).setParameter("allowedVisibilities", allowedVisibilities);
    }

    /**
     * スコープ内の<b>有効なピン</b>の件数（ピン留めの上限の判定に使う。F02.6 §3 {@code is_pinned}）。
     *
     * <p>有効なピン = ピン留め中で、{@code source_deleted_at} が立っておらず、{@link #SOURCE_PUBLISHED_CONDITION} を
     * 満たす告知。元が削除・非公開の告知は画面から外せないため、枠を占めさせない（CMP-261231-1138）。期限切れのピンは
     * 数える（期限切れバッチが行を消すまで）ので、{@link #VISIBLE_IN_SCOPE_WHERE} 全体ではなく公開条件だけを使う。
     * 相関サブクエリだけで読むので、書き込み取引の内側からも呼べる。</p>
     */
    public long countEffectivePinned(AnnouncementScopeType scopeType, Long scopeId) {
        return em.createQuery("""
                        SELECT COUNT(a) FROM AnnouncementFeedEntity a
                        WHERE a.scopeType = :scopeType
                          AND a.scopeId = :scopeId
                          AND a.isPinned = true
                          AND a.sourceDeletedAt IS NULL
                        """ + SOURCE_PUBLISHED_CONDITION, Long.class)
                .setParameter("scopeType", scopeType)
                .setParameter("scopeId", scopeId)
                .getSingleResult();
    }

    /**
     * 現役所属スコープを横断してフィードを有界取得する。
     * スコープ条件は最大20個であり、各条件に可視性集合を結び付けて別テナント露出を防ぐ。
     */
    public List<AnnouncementFeedEntity> findPersonalFeed(
            List<PersonalScopeAccess> scopes,
            Long userId,
            boolean includeRead,
            int offset,
            int limit) {
        if (scopes == null || scopes.isEmpty()) {
            return List.of();
        }

        StringBuilder jpql = new StringBuilder("SELECT a FROM AnnouncementFeedEntity a WHERE (");
        List<PersonalScopeAccess> usableScopes = new ArrayList<>();
        for (PersonalScopeAccess scope : scopes) {
            if (scope == null || scope.scopeType() == null || scope.scopeId() == null
                    || scope.allowedVisibilities() == null || scope.allowedVisibilities().isEmpty()) {
                continue;
            }
            int index = usableScopes.size();
            if (index > 0) {
                jpql.append(" OR ");
            }
            jpql.append("(a.scopeType = :scopeType").append(index)
                    .append(" AND a.scopeId = :scopeId").append(index)
                    .append(" AND a.visibility IN :visibilities").append(index).append(")");
            usableScopes.add(scope);
        }
        if (usableScopes.isEmpty()) {
            return List.of();
        }
        jpql.append(") AND (a.expiresAt IS NULL OR a.expiresAt > :now)")
                .append(" AND a.sourceDeletedAt IS NULL")
                .append(SOURCE_PUBLISHED_CONDITION);
        if (!includeRead) {
            jpql.append(" AND NOT EXISTS (SELECT r.id FROM AnnouncementReadStatusEntity r")
                    .append(" WHERE r.announcementFeedId = a.id AND r.userId = :userId)");
        }
        jpql.append(" ORDER BY a.isPinned DESC, a.createdAt DESC, a.id DESC");

        TypedQuery<AnnouncementFeedEntity> query = em.createQuery(jpql.toString(), AnnouncementFeedEntity.class);
        query.setParameter("now", LocalDateTime.now(ZoneOffset.UTC));
        for (int i = 0; i < usableScopes.size(); i++) {
            PersonalScopeAccess scope = usableScopes.get(i);
            query.setParameter("scopeType" + i, scope.scopeType());
            query.setParameter("scopeId" + i, scope.scopeId());
            query.setParameter("visibilities" + i, scope.allowedVisibilities());
        }
        if (!includeRead) {
            query.setParameter("userId", userId);
        }
        query.setFirstResult(offset);
        query.setMaxResults(limit);
        return query.getResultList();
    }

    /**
     * スコープ内のお知らせフィードをカーソルページングで取得する。
     *
     * <p>
     * <b>可視性フィルタ（F02.6 §6.2 漏洩根治）</b>:
     * 「閲覧者が閲覧できる visibility 集合」を {@code allowedVisibilities} で受け取り、
     * {@code visibility IN (許可集合)} で正しく絞り込む。集合は
     * {@link AnnouncementVisibility#allowedFor(String)} が算出する:
     * <ul>
     *   <li>SUPPORTER — {@code {PUBLIC, SUPPORTERS_AND_ABOVE}}（MEMBERS_AND_ABOVE は<b>含めない</b>）</li>
     *   <li>MEMBER 以上 — {@code {PUBLIC, SUPPORTERS_AND_ABOVE, MEMBERS_AND_ABOVE}}（3 種全部）</li>
     *   <li>未ログイン / ロールなし — {@code {PUBLIC}}</li>
     * </ul>
     * 従来の「単一 visibility 文字列」方式は SUPPORTER に MEMBERS_AND_ABOVE を露出させ、かつ
     * MEMBER 以上が PUBLIC/SUPPORTERS_AND_ABOVE を取りこぼす二重の欠陥があったため、
     * 「許可集合を渡す」方式へ再設計した。Service 層の if 文に依存せず WHERE 句で完結させる。
     * </p>
     *
     * @param scopeType           スコープ種別（TEAM または ORGANIZATION）
     * @param scopeId             スコープ ID
     * @param allowedVisibilities 閲覧者が閲覧できる visibility 値の集合（空集合・null は「該当なし＝空結果」）
     * @param cursor              カーソル（この ID 未満のレコードを取得。null の場合は先頭から）
     * @param limit               取得件数（次ページ有無の判定のため limit + 1 件を取得すること）
     * @return お知らせフィードリスト（ピン留め優先 → 新着順）
     */
    public List<AnnouncementFeedEntity> findByScope(
            AnnouncementScopeType scopeType,
            Long scopeId,
            Set<String> allowedVisibilities,
            Long cursor,
            int limit) {

        // 許可集合が空（=閲覧可能な visibility が一つもない）なら、症状を隠さず空結果を返す。
        if (allowedVisibilities == null || allowedVisibilities.isEmpty()) {
            return List.of();
        }

        StringBuilder jpql = new StringBuilder("SELECT a FROM AnnouncementFeedEntity a\n")
                .append(VISIBLE_IN_SCOPE_WHERE);

        // カーソルページング: 指定 ID 未満のレコードを取得
        if (cursor != null) {
            jpql.append("  AND a.id < :cursor\n");
        }

        // ピン留め優先 → 新着順
        jpql.append("ORDER BY a.isPinned DESC, a.createdAt DESC");

        TypedQuery<AnnouncementFeedEntity> query =
                em.createQuery(jpql.toString(), AnnouncementFeedEntity.class);
        bindVisibleInScopeParameters(query, scopeType, scopeId, allowedVisibilities);

        if (cursor != null) {
            query.setParameter("cursor", cursor);
        }

        query.setMaxResults(limit);
        return query.getResultList();
    }

    /**
     * スコープ内で「その閲覧者に可視」かつ「そのユーザーが<b>未読</b>」のお知らせ ID を
     * 件数上限つきで取得する（#2494 一括既読の対象抽出）。
     *
     * <p><b>なぜこのメソッドが要るのか</b>: 旧実装の一括既読は
     * {@code AnnouncementFeedRepository#findByScopeTypeAndScopeIdAndSourceDeletedAtIsNull} で
     * <b>スコープ内の feed を limit 無しで全件</b>取り、Java 側で可視性を絞ったうえ、
     * 既読済み ID の引き当てに全件を {@code IN} 句へ渡していた。長く運用されたスコープほど
     * プレースホルダ数・{@code INSERT} 件数が伸び、{@code max_allowed_packet} や
     * プリペアドステートメントのパラメータ上限に触れうるうえ、
     * <b>1 リクエストの実行時間がスコープの歴史の長さに比例</b>していた。
     * 「未読だけを DB 側で絞る」ことで、<b>クエリ回数と {@code INSERT} 件数がスコープの
     * feed 総数に依らず未読件数だけで決まる</b>ようになり、feed ID の {@code IN} 句そのものが消える
     * （残るパラメータは可視性集合の最大 3 個のみ）。</p>
     *
     * <p><b>カーソル {@code lastSeenId}（#2530 ②）</b>: 呼び出し元がチャンクを繰り返すとき、
     * 直前チャンクの最大 ID を渡すことで {@code AND a.id > :lastSeenId} が付き、
     * <b>既に処理した範囲を再スキャンしない</b>。これが無いと k 周目は既読化済みの
     * {@code k × チャンクサイズ} 行を {@code NOT EXISTS} で潰しながら進むため、
     * 総インデックスプローブ数が未読件数に対して<b>二次的</b>になっていた（最悪 20 周で約 10 万回）。
     * 本メソッドは ID 昇順で最小の {@code limit} 件を返すので、カーソルより小さい未読が
     * 後から現れることはない（{@code announcement_feeds.id} は単調増加の AUTO_INCREMENT）。
     * {@code NOT EXISTS} は撤去しない — カーソルは「もう見た範囲」を飛ばすだけで、
     * <b>カーソルより先にある既読済み行</b>（過去に単件既読した／他リクエストが先に既読化した）は
     * {@code NOT EXISTS} でしか除外できない。両者は役割が異なり、併用が必須である。</p>
     *
     * <p><b>可視性の 1 対 1</b>: WHERE 句は一覧クエリ {@link #findByScope} と<b>同一の定数</b>
     * {@code VISIBLE_IN_SCOPE_WHERE} を連結して組み立てる。差分は
     * 「未読のみ（{@code NOT EXISTS}）」「カーソル」「射影が ID のみ」「並び順が ID 昇順」だけであり、
     * <b>可視性の条件は 1 文字も増減しない</b>（期限切れ境界が厳密な {@code >} であることを含む）。</p>
     *
     * @param scopeType           スコープ種別（TEAM / ORGANIZATION）
     * @param scopeId             スコープ ID
     * @param allowedVisibilities 閲覧者が閲覧できる visibility 値の集合（空集合・null は「該当なし＝空結果」）
     * @param userId              既読判定の対象ユーザー ID
     * @param lastSeenId          直前チャンクの最大 ID（この ID より大きいものだけを返す。null で先頭から）
     * @param limit               1 回で取得する最大件数（チャンクサイズ）
     * @return 未読かつ可視なお知らせフィード ID のリスト（ID 昇順・最大 {@code limit} 件）
     */
    public List<Long> findUnreadIdsByScope(
            AnnouncementScopeType scopeType,
            Long scopeId,
            Set<String> allowedVisibilities,
            Long userId,
            Long lastSeenId,
            int limit) {

        // 許可集合が空（=閲覧可能な visibility が一つもない）なら空結果。findByScope と同じ fail-closed。
        if (allowedVisibilities == null || allowedVisibilities.isEmpty()) {
            return List.of();
        }

        StringBuilder jpql = new StringBuilder("SELECT a.id FROM AnnouncementFeedEntity a\n")
                .append(VISIBLE_IN_SCOPE_WHERE)
                .append("""
                          AND NOT EXISTS (
                              SELECT r.id FROM AnnouncementReadStatusEntity r
                              WHERE r.announcementFeedId = a.id
                                AND r.userId = :userId
                          )
                        """);

        // カーソル: 直前チャンクまでの範囲を再スキャンしない（#2530 ②）
        if (lastSeenId != null) {
            jpql.append("  AND a.id > :lastSeenId\n");
        }
        jpql.append("ORDER BY a.id ASC");

        TypedQuery<Long> query = em.createQuery(jpql.toString(), Long.class);
        bindVisibleInScopeParameters(query, scopeType, scopeId, allowedVisibilities);
        query.setParameter("userId", userId);
        if (lastSeenId != null) {
            query.setParameter("lastSeenId", lastSeenId);
        }
        query.setMaxResults(limit);
        return query.getResultList();
    }

    /**
     * {@code VISIBLE_IN_SCOPE_WHERE} が要求するバインドパラメータをまとめて設定する。
     * WHERE 句の定数と一体で保守すること（定数に条件を足したらここも足す）。
     */
    private void bindVisibleInScopeParameters(
            Query query,
            AnnouncementScopeType scopeType,
            Long scopeId,
            Set<String> allowedVisibilities) {
        query.setParameter("scopeType", scopeType);
        query.setParameter("scopeId", scopeId);
        query.setParameter("allowedVisibilities", allowedVisibilities);
    }

    /**
     * チームダッシュボードの組織告知を読み進める位置（直前のページの最後の行）。時刻は持たない。
     *
     * @param pinned その行を取得したときの {@code is_pinned}
     * @param feedId その行の ID
     */
    public record OrgFeedCursor(boolean pinned, Long feedId) {

        /** 取得した行から位置を作る。 */
        public static OrgFeedCursor of(AnnouncementFeedEntity feed) {
            return new OrgFeedCursor(Boolean.TRUE.equals(feed.getIsPinned()), feed.getId());
        }
    }

    /**
     * 組織告知一覧の読み進める位置（サーバが発行した継続トークンに結び付けて保存する値。{@code OrgAnnouncementFeedCursorStore}）。
     * ページ取得時点の {@code (is_pinned, created_at, id)} をそのまま持つので、位置の行がその後に削除・ピン留め解除されても
     * 同じ位置から再開できる。
     *
     * @param pinned    その行を取得したときの {@code is_pinned}
     * @param createdAt その行の {@code created_at}（ISO-8601 文字列。時刻型のフィールドを持たないため文字列で保存し、束縛時に解釈する）
     * @param feedId    その行の ID
     */
    public record OrgFeedPosition(boolean pinned, String createdAt, Long feedId) {

        /** 取得した行から位置を作る。 */
        public static OrgFeedPosition of(AnnouncementFeedEntity feed) {
            return new OrgFeedPosition(Boolean.TRUE.equals(feed.getIsPinned()),
                    String.valueOf(feed.getCreatedAt()), feed.getId());
        }
    }

    /**
     * 組織告知一覧を、並び（{@code is_pinned DESC, created_at DESC, id DESC}）と一致するキーセットで 1 ページ取得する。
     * 一覧の補充取得と外部のページ送りで、ピン留めの先頭群と通常群の境目で行を飛ばさないための取得（{@link #findByScope} は
     * 並びが {@code is_pinned, created_at} なのにカーソル条件が {@code id} だけで、ピン留めがあると行を飛ばす）。
     * 可視性・期限・元削除の条件は {@link #findByScope} と同じ定数に、<b>開始日時</b>
     * （{@code starts_at} が未来の告知は、プレビューが 404 にするので一覧にも出さない）を足す。
     *
     * @param after 直前に読んだ最後の行の位置（先頭からは null）
     */
    public List<AnnouncementFeedEntity> findOrgScopePage(
            Long orgId, Set<String> allowedVisibilities, OrgFeedPosition after, int limit) {
        if (allowedVisibilities == null || allowedVisibilities.isEmpty() || limit <= 0) {
            return List.of();
        }
        StringBuilder jpql = new StringBuilder("SELECT a FROM AnnouncementFeedEntity a\n")
                .append(VISIBLE_IN_SCOPE_WHERE)
                .append("  AND (a.startsAt IS NULL OR a.startsAt <= function('UTC_TIMESTAMP'))\n");
        if (after != null) {
            if (after.pinned()) {
                jpql.append("""
                          AND (a.isPinned = false
                               OR (a.isPinned = true
                                   AND (a.createdAt < :afterCreatedAt
                                        OR (a.createdAt = :afterCreatedAt AND a.id < :afterFeedId))))
                        """);
            } else {
                jpql.append("""
                          AND a.isPinned = false
                          AND (a.createdAt < :afterCreatedAt
                               OR (a.createdAt = :afterCreatedAt AND a.id < :afterFeedId))
                        """);
            }
        }
        jpql.append("ORDER BY a.isPinned DESC, a.createdAt DESC, a.id DESC");
        TypedQuery<AnnouncementFeedEntity> query = em.createQuery(jpql.toString(), AnnouncementFeedEntity.class);
        bindVisibleInScopeParameters(query, AnnouncementScopeType.ORGANIZATION, orgId, allowedVisibilities);
        if (after != null) {
            query.setParameter("afterCreatedAt", java.time.LocalDateTime.parse(after.createdAt()));
            query.setParameter("afterFeedId", after.feedId());
        }
        query.setMaxResults(limit);
        return query.getResultList();
    }

    /**
     * チームダッシュボード向けに、組織スコープのお知らせフィードを 1 ページ分、キーセットで取得する（F01.2.1 §8.2・§15）。
     *
     * <p><b>宛先の判定はしない</b>。表示するかどうかの正は {@code AnnouncementAudienceMatcher}（Java）であり、
     * 呼び出し側は本メソッドの結果を必ず Matcher に通してから件数を数える（件数の上限は判定の後に掛ける）。</p>
     *
     * <p><b>宛先の前絞り（必要条件だけ）</b>: 読み進める行数を減らすため、Matcher が<b>必ず落とす</b>行だけを
     * DB 側で除く。除くのは次の全部を満たす行に限る。</p>
     * <ul>
     *   <li>{@code target_team_ids} が SQL の NULL（＝「チームを選ぶ」ではない）</li>
     *   <li>{@code target_group_ids} が JSON 配列（＝グループ宛て。SQL の NULL や JSON の null は除かない）</li>
     *   <li>{@code include_unassigned} が偽</li>
     *   <li>チームの今の所属グループ {@code currentGroupId} を {@code target_group_ids} に含まない
     *       （{@code currentGroupId} が null なら、この条件は常に満たす）</li>
     *   <li>このチームのスナップショット行が 1 行も無い</li>
     * </ul>
     * <p>これらを満たす行は、Matcher でも「動的（所属が宛先に含まれる）」「未分類」「スナップショット」の
     * どれにも当たらないため表示されない。逆に、この条件で残る行が表示されるとは限らない（生死の判定・
     * 「チームを選ぶ」の照合・スナップショットのグループの生死は Matcher が行う）。つまり DB 側は
     * Matcher の<b>上位集合</b>を返すだけで、判定の意味は Matcher だけが持つ。両者が食い違わないことは
     * {@code AnnouncementAudiencePagingConsistencyIT} が固定する。</p>
     *
     * <p>並びは {@code is_pinned DESC, created_at DESC, id DESC}（{@link #findByScope} の並びに、
     * 同時刻の行を一意に並べるための {@code id} を足したもの）。{@code after} の位置より後ろの行だけを返す。</p>
     *
     * <p><b>位置（カーソル）</b>は直前のページの最後の行の「取得したときの {@code is_pinned}」と「ID」で持つ
     * （{@link OrgFeedCursor}）。{@code created_at} は SQL の中でその行（{@code k}）から読み、同じ列どうしで比べる。
     * 時刻を Java の値として取り出して束縛し直さないため、型の変換・ゾーン・精度で比較の意味がずれない
     * （日時方針 {@code docs/architecture/datetime_policy_utc_instant_vs_wallclock.md}。アプリ層に新しく
     * {@code LocalDateTime} の値を持たせない）。{@code created_at} と {@code id} は行の生涯で変わらない。</p>
     *
     * <p><b>ピン留めが読み進める間に変わる場合</b>: {@code is_pinned} は位置の行の今の値ではなく取得時の値で
     * 比べるので、位置の行がピン留め・解除されても位置は動かない（同じ範囲を読み直さない・飛ばさない）。
     * 他の行がページの間にピン留め・解除されると、その行が既読の範囲と未読の範囲の間を移ることはある。
     * 既読側から未読側へ移った行は呼び出し側（Matcher）が ID で重複を除き、未読側から既読側へ移った行は
     * その回の表示から漏れる（次回の表示で正しい位置に出る）。位置は並びの上で単調に進むので、
     * 読み進めが終わらないことは無い。</p>
     *
     * <p>位置の行が読み進める間に物理削除された場合は空結果になる（呼び出し側が検知して WARN を残す）。</p>
     *
     * @param orgId               組織 ID
     * @param allowedVisibilities 閲覧者が閲覧できる visibility 値の集合（空・null は空結果）
     * @param teamId              閲覧中のチーム ID（スナップショットの前絞りに使う）
     * @param currentGroupId      そのチームのこの組織での所属グループ ID（未分類なら null。削除済みでもよい）
     * @param after               直前のページの最後の行の位置（先頭から読むときは null）
     * @param pageSize            1 ページの行数
     * @return 組織スコープのお知らせフィード（宛先の判定前）
     */
    public List<AnnouncementFeedEntity> findOrgScopePageForTeamDashboard(
            Long orgId,
            Set<String> allowedVisibilities,
            Long teamId,
            java.util.UUID currentGroupId,
            OrgFeedCursor after,
            int pageSize) {
        if (allowedVisibilities == null || allowedVisibilities.isEmpty() || teamId == null || pageSize <= 0) {
            return List.of();
        }
        Long afterFeedId = after == null ? null : after.feedId();

        StringBuilder jpql = new StringBuilder(afterFeedId == null
                        ? "SELECT a FROM AnnouncementFeedEntity a\n"
                        : "SELECT a FROM AnnouncementFeedEntity a, AnnouncementFeedEntity k\n")
                .append(VISIBLE_IN_SCOPE_WHERE)
                .append("""
                          AND (a.targetGroupIds IS NULL
                               OR a.targetTeamIds IS NOT NULL
                               OR a.includeUnassigned = true
                               OR function('JSON_TYPE', a.targetGroupIds) <> 'ARRAY'
                        """);
        if (currentGroupId != null) {
            jpql.append("       OR function('JSON_CONTAINS', a.targetGroupIds, :currentGroupJson) = 1\n");
        }
        jpql.append("""
                               OR EXISTS (SELECT s.id FROM AnnouncementFeedGroupSnapshotEntity s
                                          WHERE s.feedId = a.id AND s.teamId = :teamId))
                        """);
        if (afterFeedId != null) {
            // 並び (is_pinned DESC, created_at DESC, id DESC) で位置より後ろ。is_pinned は取得時の値（after.pinned）
            if (after.pinned()) {
                jpql.append("""
                          AND k.id = :afterFeedId
                          AND (a.isPinned = false
                               OR (a.isPinned = true
                                   AND (a.createdAt < k.createdAt
                                        OR (a.createdAt = k.createdAt AND a.id < k.id))))
                        """);
            } else {
                jpql.append("""
                          AND k.id = :afterFeedId
                          AND a.isPinned = false
                          AND (a.createdAt < k.createdAt
                               OR (a.createdAt = k.createdAt AND a.id < k.id))
                        """);
            }
        }
        jpql.append("ORDER BY a.isPinned DESC, a.createdAt DESC, a.id DESC");

        TypedQuery<AnnouncementFeedEntity> query =
                em.createQuery(jpql.toString(), AnnouncementFeedEntity.class);
        bindVisibleInScopeParameters(query, AnnouncementScopeType.ORGANIZATION, orgId, allowedVisibilities);
        query.setParameter("teamId", teamId);
        if (currentGroupId != null) {
            // JSON_CONTAINS の候補は JSON 文書。UUID 文字列を JSON の文字列として渡す
            query.setParameter("currentGroupJson", "\"" + currentGroupId + "\"");
        }
        if (afterFeedId != null) {
            query.setParameter("afterFeedId", afterFeedId);
        }
        query.setMaxResults(pageSize);
        return query.getResultList();
    }
}
