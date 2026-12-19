package com.mannschaft.app.member.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.member.MemberErrorCode;
import com.mannschaft.app.member.MemberMapper;
import com.mannschaft.app.member.dto.TeamPageResponse;
import com.mannschaft.app.member.PageStatus;
import com.mannschaft.app.member.dto.CopyMembersResponse;
import com.mannschaft.app.member.entity.MemberProfileEntity;
import com.mannschaft.app.member.entity.TeamPageEntity;
import com.mannschaft.app.member.repository.MemberProfileRepository;
import com.mannschaft.app.member.repository.TeamPageRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 認可済みのページ状態変更・メンバーコピーを member 内の単一 TX で保存する。
 *
 * <p>認可は TX 外の段取り役で済ませる。保存直前に親をロックして再読し、認可時の scope と
 * 実状態を照合する。コピーの二親は ID 昇順でロックし、途中失敗では複製全体を取り消す。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MemberPageWriter {
    private final EntityManager entityManager;
    private final TeamPageRepository pageRepository;
    private final MemberProfileRepository profileRepository;
    private final MemberMapper memberMapper;

    @Transactional
    public TeamPageResponse changeStatus(Long pageId, Long teamId, Long organizationId, boolean draftAllowed, PageStatus status) {
        TeamPageEntity page = lockPage(pageId);
        assertScopeAndDraft(page, teamId, organizationId, draftAllowed);
        page.changeStatus(status);
        TeamPageEntity saved = pageRepository.save(page);
        log.info("ページステータス変更: id={}, status={}", pageId, status);
        return memberMapper.toTeamPageResponse(saved);
    }

    @Transactional
    public CopyMembersResponse copyMembers(Long sourcePageId, Long targetPageId, Long teamId, Long organizationId,
                                           boolean sourceDraftAllowed) {
        TeamPageEntity first = lockPage(Math.min(sourcePageId, targetPageId));
        TeamPageEntity second = lockPage(Math.max(sourcePageId, targetPageId));
        TeamPageEntity sourcePage = sourcePageId < targetPageId ? first : second;
        TeamPageEntity targetPage = targetPageId < sourcePageId ? first : second;
        assertScopeAndDraft(sourcePage, teamId, organizationId, sourceDraftAllowed);
        assertScopeAndDraft(targetPage, teamId, organizationId, true);
        List<MemberProfileEntity> sourceMembers =
                profileRepository.findByTeamPageIdAndIsVisibleTrueOrderBySortOrder(sourcePageId);

        // コピー先の登録済みユーザーを1回の問い合わせでまとめて取得する（件数ぶんの exists 発行を避ける）
        List<Long> sourceUserIds = sourceMembers.stream()
                .map(MemberProfileEntity::getUserId)
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();
        Set<Long> existingUserIds = sourceUserIds.isEmpty()
                ? Set.of()
                : new java.util.HashSet<>(profileRepository.findUserIdsByTeamPageIdAndUserIdIn(targetPageId, sourceUserIds));

        List<MemberProfileEntity> copies = new ArrayList<>();
        List<Long> skippedUserIds = new ArrayList<>();

        for (MemberProfileEntity source : sourceMembers) {
            if (source.getUserId() != null && existingUserIds.contains(source.getUserId())) {
                skippedUserIds.add(source.getUserId());
                continue;
            }

            MemberProfileEntity copy = MemberProfileEntity.builder()
                    .teamPageId(targetPageId)
                    .userId(source.getUserId())
                    .displayName(source.getDisplayName())
                    .memberNumber(source.getMemberNumber())
                    .photoS3Key(source.getPhotoS3Key())
                    .bio(source.getBio())
                    .position(source.getPosition())
                    .customFieldValues(source.getCustomFieldValues())
                    .sortOrder(source.getSortOrder())
                    .build();

            copies.add(copy);
        }
        profileRepository.saveAll(copies);
        int copiedCount = copies.size();

        log.info("メンバーコピー: sourcePageId={}, targetPageId={}, copied={}, skipped={}",
                sourcePageId, targetPageId, copiedCount, skippedUserIds.size());

        return new CopyMembersResponse(copiedCount, skippedUserIds.size(), skippedUserIds);
    }

    private TeamPageEntity lockPage(Long id) {
        TeamPageEntity page = entityManager.find(TeamPageEntity.class, id, LockModeType.PESSIMISTIC_WRITE);
        if (page == null) throw new BusinessException(MemberErrorCode.PAGE_NOT_FOUND);
        entityManager.refresh(page, LockModeType.PESSIMISTIC_WRITE);
        return page;
    }

    private void assertScopeAndDraft(TeamPageEntity page, Long teamId, Long organizationId, boolean draftAllowed) {
        if (page.getDeletedAt() != null || !Objects.equals(teamId, page.getTeamId())
                || !Objects.equals(organizationId, page.getOrganizationId())
                || (page.getTeamId() == null && page.getStatus() == PageStatus.DRAFT && !draftAllowed)) {
            throw new BusinessException(MemberErrorCode.PAGE_NOT_FOUND);
        }
    }
}
