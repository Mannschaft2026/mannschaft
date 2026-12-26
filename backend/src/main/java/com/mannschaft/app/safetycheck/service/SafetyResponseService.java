package com.mannschaft.app.safetycheck.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.safetycheck.FollowupStatus;
import com.mannschaft.app.safetycheck.MessageSource;
import com.mannschaft.app.safetycheck.SafetyCheckErrorCode;
import com.mannschaft.app.safetycheck.SafetyCheckMapper;
import com.mannschaft.app.safetycheck.SafetyCheckStatus;
import com.mannschaft.app.safetycheck.SafetyResponseStatus;
import com.mannschaft.app.safetycheck.dto.BulkRespondRequest;
import com.mannschaft.app.safetycheck.dto.RespondRequest;
import com.mannschaft.app.safetycheck.dto.SafetyResponseResponse;
import com.mannschaft.app.safetycheck.entity.SafetyCheckEntity;
import com.mannschaft.app.safetycheck.entity.SafetyResponseEntity;
import com.mannschaft.app.safetycheck.entity.SafetyResponseFollowupEntity;
import com.mannschaft.app.safetycheck.repository.SafetyCheckRepository;
import com.mannschaft.app.safetycheck.repository.SafetyResponseFollowupRepository;
import com.mannschaft.app.safetycheck.repository.SafetyResponseRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 安否確認回答サービス。回答の登録・一括回答を担当する。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class SafetyResponseService {

    private static final int BULK_RESPOND_LIMIT = 100;

    private final SafetyCheckRepository safetyCheckRepository;
    private final SafetyResponseRepository responseRepository;
    private final SafetyResponseFollowupRepository followupRepository;
    private final SafetyCheckMapper mapper;
    private final AccessControlService accessControlService;
    /** 在籍確認の入口（非公開チームの上限を含む共通の門。F00 §20）。 */
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final SafetyCheckAudienceResolver audienceResolver;

    /**
     * 安否確認に回答する。
     *
     * @param safetyCheckId 安否確認ID
     * @param req           回答リクエスト
     * @param userId        回答者ID
     * @return 回答レスポンス
     */
    @Transactional
    public SafetyResponseResponse respond(Long safetyCheckId, RespondRequest req, Long userId) {
        SafetyCheckEntity check = findCheckOrThrow(safetyCheckId);
        // 認可根治戦役 Wave6 ロットC: 呼び出し元が対象安否確認のスコープ（チーム/組織）に
        // 所属していることを検証する。未検証だと非所属者が他組織の安否確認へ回答を書き込め、
        // 集計結果（安否確認結果集計・未回答ユーザー一覧）が汚染される。
        // 回答は本人が入力した自分の安否だけを保存・返却する中身を返さない書き込みなので、書き込み用の在籍判定
        // （isMemberForWrite。親チーム上限は掛けない）を使い、非在籍者には従来どおり 404 を返す（F00 §20.5.1）。
        if (!scopeContentAccessGate.isMemberForWrite(userId, check.getScopeId(), check.getScopeType().name())) {
            throw new BusinessException(SafetyCheckErrorCode.SAFETY_CHECK_NOT_FOUND);
        }
        validateActive(check);

        // 重複回答チェック
        responseRepository.findBySafetyCheckIdAndUserId(safetyCheckId, userId)
                .ifPresent(existing -> {
                    throw new BusinessException(SafetyCheckErrorCode.ALREADY_RESPONDED);
                });

        SafetyResponseStatus status = parseResponseStatus(req.getStatus());
        MessageSource messageSource = req.getMessageSource() != null
                ? EnumInputParser.parse(MessageSource.class, req.getMessageSource(), "messageSource") : null;

        SafetyResponseEntity entity = SafetyResponseEntity.builder()
                .safetyCheckId(safetyCheckId)
                .userId(userId)
                .status(status)
                .message(req.getMessage())
                .messageSource(messageSource)
                .gpsShared(req.getGpsShared() != null ? req.getGpsShared() : false)
                .gpsLatitude(req.getGpsLatitude())
                .gpsLongitude(req.getGpsLongitude())
                .respondedAt(LocalDateTime.now())
                .build();

        try {
            entity = responseRepository.save(entity);
        } catch (DataIntegrityViolationException e) {
            // 二重送信が上の重複チェックを同時に通り抜けた場合。(safety_check_id, user_id) の一意制約が止める。
            throw new BusinessException(SafetyCheckErrorCode.ALREADY_RESPONDED, e);
        }

        // NEED_SUPPORT の場合はフォローアップレコードを自動作成
        if (status == SafetyResponseStatus.NEED_SUPPORT) {
            createFollowup(entity.getId());
        }

        log.info("安否確認回答: safetyCheckId={}, userId={}, status={}", safetyCheckId, userId, status);
        return mapper.toSafetyResponseResponse(entity);
    }

    /**
     * 安否確認に一括回答する（管理者用）。
     *
     * <p>生命安全に直結するため、操作者（{@code operatorUserId}）がスコープの
     * ADMIN/DEPUTY_ADMIN であることを要求する（束3 AC-1-4）。非ADMINが他人の安否を
     * 「安全」と偽装登録できてしまう欠陥の根治。</p>
     *
     * @param safetyCheckId  安否確認ID
     * @param req            一括回答リクエスト
     * @param operatorUserId 操作者（管理者）のユーザーID
     * @return 回答レスポンス一覧
     */
    @Transactional
    public List<SafetyResponseResponse> bulkRespond(Long safetyCheckId, BulkRespondRequest req,
                                                      Long operatorUserId) {
        SafetyCheckEntity check = findCheckOrThrow(safetyCheckId);
        accessControlService.checkAdminOrAbove(operatorUserId, check.getScopeId(), check.getScopeType().name());
        validateActive(check);

        if (req.getItems().size() > BULK_RESPOND_LIMIT) {
            throw new BusinessException(SafetyCheckErrorCode.BULK_RESPOND_LIMIT_EXCEEDED);
        }

        List<SafetyResponseResponse> results = new ArrayList<>();

        // 対象者以外の回答は登録しない。登録すると回答率が 100% を超え、結果に無関係な利用者の氏名が載る。
        Set<Long> targetUserIds = Set.copyOf(
                audienceResolver.resolveTargetUserIds(check.getScopeType(), check.getScopeId()));

        for (BulkRespondRequest.BulkRespondItem item : req.getItems()) {
            if (!targetUserIds.contains(item.getUserId())) {
                log.warn("安否確認一括回答: 対象者でないため登録しません: safetyCheckId={}, userId={}",
                        safetyCheckId, item.getUserId());
                continue;
            }
            // 既存回答がある場合はスキップ
            if (responseRepository.findBySafetyCheckIdAndUserId(safetyCheckId, item.getUserId()).isPresent()) {
                continue;
            }

            SafetyResponseStatus status = parseResponseStatus(item.getStatus());

            SafetyResponseEntity entity = SafetyResponseEntity.builder()
                    .safetyCheckId(safetyCheckId)
                    .userId(item.getUserId())
                    .status(status)
                    .message(item.getMessage())
                    .respondedAt(LocalDateTime.now())
                    .build();

            entity = responseRepository.save(entity);

            if (status == SafetyResponseStatus.NEED_SUPPORT) {
                createFollowup(entity.getId());
            }

            results.add(mapper.toSafetyResponseResponse(entity));
        }

        log.info("安否確認一括回答: safetyCheckId={}, 登録数={}", safetyCheckId, results.size());
        return results;
    }

    // --- プライベートメソッド ---

    /**
     * 安否確認を共有ロックで取得する（受付中かの検査から保存までのあいだに終了が確定しないようにする）。
     * 存在しない場合は例外をスローする。
     */
    private SafetyCheckEntity findCheckOrThrow(Long id) {
        return safetyCheckRepository.findByIdForShare(id)
                .orElseThrow(() -> new BusinessException(SafetyCheckErrorCode.SAFETY_CHECK_NOT_FOUND));
    }

    /**
     * アクティブ状態を検証する。
     */
    private void validateActive(SafetyCheckEntity entity) {
        if (entity.getStatus() == SafetyCheckStatus.CLOSED) {
            throw new BusinessException(SafetyCheckErrorCode.SAFETY_CHECK_ALREADY_CLOSED);
        }
    }

    /**
     * 回答ステータス文字列をEnumに変換する。
     */
    private SafetyResponseStatus parseResponseStatus(String status) {
        try {
            return SafetyResponseStatus.valueOf(status);
        } catch (IllegalArgumentException e) {
            throw new BusinessException(SafetyCheckErrorCode.INVALID_RESPONSE_STATUS);
        }
    }

    /**
     * フォローアップレコードを作成する。
     */
    private void createFollowup(Long responseId) {
        SafetyResponseFollowupEntity followup = SafetyResponseFollowupEntity.builder()
                .safetyResponseId(responseId)
                .followupStatus(FollowupStatus.PENDING)
                .build();
        followupRepository.save(followup);
    }
}
