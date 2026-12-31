package com.mannschaft.app.social.announcement;

import com.mannschaft.app.bulletin.service.BulletinThreadSurveySourceService;
import com.mannschaft.app.bulletin.service.BulletinThreadSurveySourceService.LiveThreads;
import com.mannschaft.app.circulation.service.CirculationPublicationStatusService;
import com.mannschaft.app.cms.service.BlogPostPublicationStatusService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.survey.service.SurveyPublicationStatusService;
import com.mannschaft.app.timeline.service.TimelinePostPublicationStatusService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * お知らせの元コンテンツ（ブログ記事・タイムライン投稿・アンケート・回覧板・掲示板スレッド）が公開済みかを判定する<b>唯一の窓口</b>
 * （F02.6 §5.3「元コンテンツの公開状態」・N9）。
 *
 * <h2>定義（一覧クエリと同じ）</h2>
 * <p>{@link AnnouncementSourceType#BLOG_POST} と {@link AnnouncementSourceType#TIMELINE_POST} は、
 * <b>公開済み（{@code status = PUBLISHED}）で論理削除されていない元が存在する</b>ときだけ「公開済み」とする。
 * 下書き・予約公開（{@code DRAFT}＋未来の公開日時）・承認待ち・差し戻し・アーカイブ・非表示・論理削除済み・
 * 元が存在しない（孤児）はすべて公開済みではない（fail-closed）。ソース種別が {@code null} も公開済みではない。
 * {@link AnnouncementSourceType#SURVEY} は PUBLISHED / CLOSED、{@link AnnouncementSourceType#CIRCULATION_DOCUMENT} は
 * ACTIVE / COMPLETED の未削除の元が存在するときだけ公開済みとする（CMP-261122-1300。下書き・アーカイブ・取消・論理削除・孤児・
 * ソース ID が {@code null} は非公開。許す状態は各ドメインの Service が持つ）。
 * {@link AnnouncementSourceType#BULLETIN_THREAD} は、<b>論理削除されていないスレッドが存在する</b>ときだけ公開済みとする
 * （CMP-261231-1138。削除済み・孤児・ソース ID が {@code null} は非公開）。アンケートの専用スレッド
 * （{@code source_type = 'SURVEY'}）はさらに、親アンケートが {@code SURVEY} と同じ基準（PUBLISHED / CLOSED の未削除）で
 * 公開済みであること（ALIC-1。下書きアンケートの題名をお知らせ経由で漏らさない）。
 * 他のソース種別は判定しない（常に公開済み扱い）。一覧の正準 WHERE 句
 * （{@code AnnouncementFeedQueryRepository#SOURCE_PUBLISHED_CONDITION}）と同じ定義である。</p>
 *
 * <h2>使う場所</h2>
 * <ul>
 *   <li>お知らせ化の入口（{@link #assertPublished}。Controller で Resolver のスコープ・個人ブログ判定より<b>前</b>に呼び、
 *       不在と同じ {@code ANNOUNCE_006} にする。他人の下書きの存在を応答差で悟らせない）</li>
 *   <li>お知らせ ID 指定の経路（ピン留め・削除の入口 Guard、単件既読・read-batch の判定部品、インボックスの可視判定、
 *       F00 Resolver の投影読込）。公開済みでなければ<b>お知らせが不在</b>と同じ扱いにする（タイトル・抜粋のキャッシュを返さない）</li>
 *   <li>本文プレビュー（{@link AnnouncementPreviewService}）の掲示板の告知（ブログはプレビュー側の F00 に従う）</li>
 * </ul>
 *
 * <p>元コンテンツのドメインへは、リポジトリ・エンティティではなく各ドメインの Service 経由で問う。
 * 本部品は {@code @Transactional} を持たず、{@code @Transactional} の内側からは呼ばない（D-3T。問い合わせは各 Service の
 * 読み取り専用 tx で閉じる）。</p>
 */
@Component
@RequiredArgsConstructor
public class AnnouncementSourcePublicationGuard {

    private final BlogPostPublicationStatusService blogStatus;
    private final TimelinePostPublicationStatusService timelineStatus;
    private final SurveyPublicationStatusService surveyStatus;
    private final CirculationPublicationStatusService circulationStatus;
    private final BulletinThreadSurveySourceService bulletinThreadSurveySource;

    /**
     * 元コンテンツが公開済みでなければ {@code ANNOUNCE_006}（不在と同じ）を投げる。
     */
    public void assertPublished(AnnouncementSourceType sourceType, Long sourceId) {
        if (!isPublished(sourceType, sourceId)) {
            throw new BusinessException(AnnouncementErrorCode.ANNOUNCE_006);
        }
    }

    /**
     * 元コンテンツが公開済みか（定義はクラス Javadoc）。
     */
    public boolean isPublished(AnnouncementSourceType sourceType, Long sourceId) {
        if (sourceType == null) {
            return false;
        }
        return switch (sourceType) {
            case BLOG_POST -> blogStatus.isPublished(sourceId);
            case TIMELINE_POST -> timelineStatus.isPublished(sourceId);
            case SURVEY -> surveyStatus.isPublished(sourceId);
            case CIRCULATION_DOCUMENT -> circulationStatus.isPublished(sourceId);
            case BULLETIN_THREAD -> isBulletinThreadPublished(sourceId);
            default -> true;
        };
    }

    /** 生きているスレッドで、アンケートの専用スレッドなら親アンケートも公開済みか。 */
    private boolean isBulletinThreadPublished(Long threadId) {
        if (threadId == null) {
            return false;
        }
        LiveThreads live = bulletinThreadSurveySource.findLiveThreads(List.of(threadId));
        if (live.plainThreadIds().contains(threadId)) {
            return true;
        }
        Long parentSurveyId = live.surveyParents().get(threadId);
        return parentSurveyId != null && surveyStatus.isPublished(parentSurveyId);
    }

    /**
     * 元コンテンツが公開済みの要素だけを、元の順序のまま返す（一括判定。種別ごとに 1 回ずつ問い合わせる）。
     *
     * @param items      判定対象（お知らせ等）
     * @param sourceType 要素からソース種別を取り出す関数
     * @param sourceId   要素からソース ID を取り出す関数
     */
    public <T> List<T> retainPublished(Collection<T> items, Function<T, AnnouncementSourceType> sourceType,
                                       Function<T, Long> sourceId) {
        List<Long> blogIds = idsOf(items, AnnouncementSourceType.BLOG_POST, sourceType, sourceId);
        List<Long> timelineIds = idsOf(items, AnnouncementSourceType.TIMELINE_POST, sourceType, sourceId);
        List<Long> surveyIds = idsOf(items, AnnouncementSourceType.SURVEY, sourceType, sourceId);
        List<Long> circulationIds = idsOf(items, AnnouncementSourceType.CIRCULATION_DOCUMENT, sourceType, sourceId);
        List<Long> threadIds = idsOf(items, AnnouncementSourceType.BULLETIN_THREAD, sourceType, sourceId);
        LiveThreads liveThreads = threadIds.isEmpty()
                ? new LiveThreads(Set.of(), Map.of()) : bulletinThreadSurveySource.findLiveThreads(threadIds);
        Map<Long, Long> threadParentSurveys = liveThreads.surveyParents();
        // 専用スレッドの親アンケートは、SURVEY 種別と合わせて 1 回で照会する
        List<Long> surveyQueryIds = threadParentSurveys.isEmpty() ? surveyIds
                : Stream.concat(surveyIds.stream(), threadParentSurveys.values().stream())
                        .distinct().toList();
        Set<Long> publishedBlogs = blogIds.isEmpty() ? Set.of() : blogStatus.findPublishedIds(blogIds);
        Set<Long> publishedTimelines = timelineIds.isEmpty() ? Set.of() : timelineStatus.findPublishedIds(timelineIds);
        Set<Long> publishedSurveys = surveyQueryIds.isEmpty() ? Set.of() : surveyStatus.findPublishedIds(surveyQueryIds);
        Set<Long> publishedCirculations =
                circulationIds.isEmpty() ? Set.of() : circulationStatus.findPublishedIds(circulationIds);
        List<T> result = new ArrayList<>(items.size());
        for (T item : items) {
            AnnouncementSourceType type = sourceType.apply(item);
            if (type == null) {
                continue;
            }
            boolean published = switch (type) {
                case BLOG_POST -> containsId(publishedBlogs, sourceId.apply(item));
                case TIMELINE_POST -> containsId(publishedTimelines, sourceId.apply(item));
                case SURVEY -> containsId(publishedSurveys, sourceId.apply(item));
                case CIRCULATION_DOCUMENT -> containsId(publishedCirculations, sourceId.apply(item));
                case BULLETIN_THREAD -> {
                    Long threadId = sourceId.apply(item);
                    Long parentSurveyId = threadId == null ? null : threadParentSurveys.get(threadId);
                    yield containsId(liveThreads.plainThreadIds(), threadId)
                            || containsId(publishedSurveys, parentSurveyId);
                }
                default -> true;
            };
            if (published) {
                result.add(item);
            }
        }
        return result;
    }

    /** ID が {@code null} なら非公開（{@code Set.of()} は null を渡すと例外になるため明示的に弾く）。 */
    private static boolean containsId(Set<Long> published, Long id) {
        return id != null && published.contains(id);
    }

    private static <T> List<Long> idsOf(Collection<T> items, AnnouncementSourceType type,
                                        Function<T, AnnouncementSourceType> sourceType, Function<T, Long> sourceId) {
        return items.stream().filter(item -> sourceType.apply(item) == type).map(sourceId)
                .filter(Objects::nonNull).distinct().toList();
    }
}
