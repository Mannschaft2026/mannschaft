package com.mannschaft.app.admin.service;

import com.mannschaft.app.common.AccessControlService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 運営宛て（GENERAL）のフィードバック専用の、宛先である運営（SYSTEM_ADMIN）かの判定（CMP-261225-1452）。
 *
 * <p>SYSTEM_ADMIN の判定をテナント宛ての判定と同じクラスに置くと、チーム・組織宛てへ素通しが混ざっても
 * 番人 {@code SysAdminBypassGuardTest} の許可リスト（クラス単位）に隠れるため、この 1 メソッドだけを切り離している。
 * <b>チーム・組織宛ての判定に使ってはならない</b>（docs/security/03_role_authority_model.md §3.6）。
 * 他のパッケージから使えないよう package-private にしている。</p>
 */
@Component
@RequiredArgsConstructor
class GeneralFeedbackOperatorAccess {

    private final AccessControlService accessControlService;

    /** 運営宛てのフィードバックを受け取る運営の利用者か。 */
    boolean isOperator(Long userId) {
        return accessControlService.isSystemAdmin(userId);
    }
}
