package com.mannschaft.app.member.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.member.MemberErrorCode;
import com.mannschaft.app.member.entity.TeamPageEntity;
import com.mannschaft.app.member.repository.TeamPageRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** 別ドメインの管理権限を確認した後で、チーム紹介ページの許可だけを保存する。 */
@Component
@RequiredArgsConstructor
class TeamPageSelfEditWriter {
    private final TeamPageRepository repository;

    @Transactional
    public TeamPageEntity update(Long id, boolean allowed) {
        TeamPageEntity page = repository.findById(id)
                .orElseThrow(() -> new BusinessException(MemberErrorCode.PAGE_NOT_FOUND));
        page.changeSelfEdit(allowed);
        return page;
    }
}
