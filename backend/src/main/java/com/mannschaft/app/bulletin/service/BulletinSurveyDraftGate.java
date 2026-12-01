package com.mannschaft.app.bulletin.service;

import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.bulletin.repository.BulletinThreadRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ErrorCode;
import com.mannschaft.app.common.SecurityUtils;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * アンケートの専用スレッドを、親アンケートが下書きの間だけ隠すゲート（CMP-261126-2258 / MC-261201-1917 論点3）。
 *
 * <p>アンケートが下書きの間に生成された専用スレッド（{@code source_type = 'SURVEY'}）は削除せず残す。ただし
 * 親が下書きの間は、<b>作成者本人以外</b>（ADMIN / DEPUTY_ADMIN を含む）に対して一覧・検索・詳細・返信から隠し、
 * 詳細・返信は<b>不在と同一応答</b>にする。親が公開されれば隠す条件が偽になり、自動的に見えるようになる。</p>
 *
 * <p>一覧・検索は Repository の WHERE 句側（{@code BulletinThreadRepository#NOT_HIDDEN_SURVEY_DRAFT_JPQL}）で
 * 除外する。本クラスは単件（詳細・返信・リアクション・既読・添付）の入口用。</p>
 */
@Component
@RequiredArgsConstructor
public class BulletinSurveyDraftGate {

    private static final String SURVEY_SOURCE_TYPE = "SURVEY";

    /** 未認証の閲覧者を表す ID（実在しない。{@code created_by <> -1} が真になり下書きは隠れる）。 */
    private static final long NO_VIEWER = -1L;

    private final BulletinThreadRepository threadRepository;

    /** Repository の {@code :viewerId} に渡す値。未認証は実在しない ID にして fail-closed にする。 */
    public static Long viewerParam(Long userId) {
        return userId == null ? NO_VIEWER : userId;
    }

    /** 現在の認証ユーザーから見て、親が下書きで隠れるスレッドか。 */
    public boolean isHidden(BulletinThreadEntity thread) {
        return isHidden(thread, SecurityUtils.getCurrentUserIdOrNull());
    }

    /** 指定の閲覧者から見て、親が下書きで隠れるスレッドか。 */
    public boolean isHidden(BulletinThreadEntity thread, Long viewerUserId) {
        if (thread == null || !SURVEY_SOURCE_TYPE.equals(thread.getSourceType()) || thread.getSourceId() == null) {
            return false;
        }
        return threadRepository.countHiddenSurveyDraft(thread.getSourceId(), viewerParam(viewerUserId)) > 0;
    }

    /** 現在の認証ユーザーから隠れるなら、各入口の不在応答（{@code notFound}）を投げる。 */
    public void requireVisible(BulletinThreadEntity thread, ErrorCode notFound) {
        if (isHidden(thread)) {
            throw new BusinessException(notFound);
        }
    }

    /** 指定の閲覧者から隠れるなら、各入口の不在応答（{@code notFound}）を投げる。 */
    public void requireVisible(BulletinThreadEntity thread, Long viewerUserId, ErrorCode notFound) {
        if (isHidden(thread, viewerUserId)) {
            throw new BusinessException(notFound);
        }
    }

    /** 指定アンケート自体が、閲覧者から見て隠れる下書きか（アンケート専用スレッド取得用）。 */
    public boolean isSurveyDraftHidden(Long surveyId, Long viewerUserId) {
        return surveyId != null && threadRepository.countHiddenSurveyDraft(surveyId, viewerParam(viewerUserId)) > 0;
    }
}
