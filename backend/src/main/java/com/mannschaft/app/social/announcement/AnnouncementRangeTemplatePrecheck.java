package com.mannschaft.app.social.announcement;

import com.mannschaft.app.common.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 告知範囲テンプレートの作成・更新の拒否判定を、書き込み取引の<b>前</b>に行う読み取り専用の事前判定（CMP-261218-1643）。
 *
 * <p>応答の作成者照会は取引の外で書き込みより前に行う。拒否される要求は照会せず従来の応答を返すため、
 * {@link AnnouncementRangeTemplateService} と同じ順序・同じコードで先に判定する（書き込み側の判定は残す）。
 * {@code @Transactional} を持たない（D-3T）。</p>
 */
@Component
@RequiredArgsConstructor
public class AnnouncementRangeTemplatePrecheck {

    /** 1スコープあたりのテンプレート上限件数（{@code AnnouncementRangeTemplateService} と同じ値）。 */
    private static final int TEMPLATE_LIMIT = 20;

    private final AnnouncementRangeTemplateRepository templateRepository;
    private final AnnouncementRangeTemplateAuthorizer authorizer;

    /** 作成できること（権限・上限）を確かめる。 */
    public void assertCreatable(String scopeType, Long scopeId, Long callerUserId, boolean hasGroupItems) {
        authorizer.checkWritable(scopeType, scopeId, callerUserId, hasGroupItems);
        if (templateRepository.countByScopeTypeAndScopeId(AnnouncementScopeType.valueOf(scopeType), scopeId)
                >= TEMPLATE_LIMIT) {
            throw new BusinessException(AnnouncementErrorCode.ANNOUNCE_010);
        }
    }

    /**
     * 更新できること（権限・帰属）を確かめ、応答に載る既存の作成者 ID を返す。
     *
     * @return 対象テンプレートの作成者 ID（null あり。更新では作成者を置き換えない）
     */
    public Long assertUpdatable(String scopeType, Long scopeId, Long id, Long callerUserId, boolean hasGroupItems) {
        authorizer.checkWritable(scopeType, scopeId, callerUserId, hasGroupItems);
        AnnouncementScopeType type = AnnouncementScopeType.valueOf(scopeType);
        AnnouncementRangeTemplateEntity entity = templateRepository.findById(id)
                .filter(t -> t.getScopeType() == type && t.getScopeId().equals(scopeId))
                .orElseThrow(() -> new BusinessException(AnnouncementErrorCode.ANNOUNCE_008));
        if (entity.hasGroupItems()) {
            authorizer.checkWritable(scopeType, scopeId, callerUserId, true);
        }
        return entity.getCreatedBy();
    }
}
