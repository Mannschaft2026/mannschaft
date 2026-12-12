package com.mannschaft.app.membership.event;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.membership.entity.MemberPositionEntity;
import com.mannschaft.app.membership.repository.MemberPositionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 区分の付け替えで終えた在籍の現役の役職を離任させるリスナー（CMP-261124-0159 PR-RC）。
 *
 * <p>退出（{@code MembershipService#leave}）は在籍を終えるときに紐づく現役の役職を自動離任させる。ロール変更による区分の
 * 付け替え（{@code MembershipService#endForRoleKindChange}）も同じ扱いにする。発行元と同じトランザクションで行う
 * （{@link Propagation#MANDATORY}。ロール変更が後で失敗すれば離任も巻き戻る）。例外は捕捉しない。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MembershipRoleKindTransferredPositionListener {

    private final MemberPositionRepository memberPositionRepository;

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "ロール変更で終えた在籍の現役役職を同じトランザクションで離任させ、退出と同じ整合を保つため停止不可")
    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    public void onTransferred(MembershipRoleKindTransferredEvent event) {
        List<MemberPositionEntity> positions = memberPositionRepository.findCurrentByMembership(event.membershipId());
        // 役職の ended_at はサーバの壁時計（退出 MembershipService#leave の自動離任と同じ値の意味）
        LocalDateTime endedAt = LocalDateTime.ofInstant(event.endedAt(), UserZoneLocalDateTimeParser.SERVER_ZONE);
        for (MemberPositionEntity position : positions) {
            position.setEndedAt(endedAt);
        }
        if (!positions.isEmpty()) {
            memberPositionRepository.saveAll(positions);
            log.info("区分の付け替えに伴う役職の離任: membershipId={}, count={}", event.membershipId(), positions.size());
        }
    }
}
