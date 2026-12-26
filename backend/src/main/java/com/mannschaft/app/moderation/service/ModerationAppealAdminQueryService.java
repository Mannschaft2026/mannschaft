package com.mannschaft.app.moderation.service;

import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.moderation.AppealStatus;
import com.mannschaft.app.moderation.ModerationExtMapper;
import com.mannschaft.app.moderation.dto.AdminAppealResponse;
import com.mannschaft.app.moderation.entity.ModerationAppealEntity;
import com.mannschaft.app.moderation.repository.ModerationAppealRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 異議申立ての管理者向け読み取りサービス。自ドメインの一覧に、他ドメイン（auth）の表示名を添えて返す。
 *
 * <p>{@code @Transactional} は意図して付けない。表示名の解決は auth の Repository に届くため、
 * ドメインをまたぐトランザクションにしない（D-3T）。読み取り2回だけなので一貫した断面は要らない。</p>
 */
@Service
@RequiredArgsConstructor
public class ModerationAppealAdminQueryService {

    private final ModerationAppealRepository appealRepository;
    private final ModerationExtMapper mapper;
    private final NameResolverService nameResolverService;

    /**
     * 異議申立て一覧を新しい順に取得する（SYSTEM_ADMIN 用・ページング付き）。
     *
     * <p>申請者の表示名はページ単位で一括解決する。退会・削除済みで解決できない申請者は null のまま返し、
     * 代わりの文言は画面側の表示言語に任せる。</p>
     *
     * @param status   ステータス（null なら INVITED を含む全件）
     * @param pageable ページング情報
     * @return ページング済み異議申立て一覧
     */
    public Page<AdminAppealResponse> getAppeals(@Nullable AppealStatus status, Pageable pageable) {
        Page<ModerationAppealEntity> appeals = status == null
                ? appealRepository.findAllByOrderByCreatedAtDescIdDesc(pageable)
                : appealRepository.findByStatusOrderByCreatedAtDescIdDesc(status, pageable);
        Set<Long> userIds = appeals.stream().map(ModerationAppealEntity::getUserId).collect(Collectors.toSet());
        Map<Long, String> displayNames = nameResolverService.resolveUserDisplayNames(userIds);
        return appeals.map(appeal ->
                mapper.toAdminAppealResponse(appeal, displayNames.get(appeal.getUserId())));
    }
}
