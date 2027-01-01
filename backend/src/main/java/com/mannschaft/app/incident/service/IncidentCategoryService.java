package com.mannschaft.app.incident.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.incident.IncidentErrorCode;
import com.mannschaft.app.incident.IncidentScopeType;
import com.mannschaft.app.incident.entity.IncidentCategoryEntity;
import com.mannschaft.app.incident.repository.IncidentCategoryRepository;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;

/**
 * インシデントカテゴリ管理サービス。
 * カテゴリのCRUD・スコープ別取得を担う。
 */
@Slf4j
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
public class IncidentCategoryService {

    /** スコープあたりの最大カテゴリ数 */
    private static final int MAX_CATEGORIES_PER_SCOPE = 20;

    /** テーマカラー（#RRGGBB）。空文字は「未設定」として受け付ける */
    private static final String COLOR_OR_EMPTY = "^(#[0-9A-Fa-f]{6})?$";

    /** 空白以外の文字を 1 文字以上含む */
    private static final String CONTAINS_NON_BLANK = "[\\s\\S]*\\S[\\s\\S]*";

    private final IncidentCategoryRepository categoryRepository;

    /** 認可根治戦役 Wave3-B3: incident カテゴリ管理への認可敷設で使用する。 */
    private final AccessControlService accessControlService;

    /** 在籍確認の入口。非公開チームの上限（F00 §20）を含む共通の門。 */
    private final ScopeContentAccessGate scopeContentAccessGate;

    // ========================================
    // DTOクラス定義
    // ========================================

    /** カテゴリ作成リクエスト */
    public record CreateIncidentCategoryRequest(
            String scopeType,
            Long scopeId,
            @NotBlank @Size(max = 100) String name,
            @Size(max = 500) String description,
            @Size(max = 30) String icon,
            @Pattern(regexp = COLOR_OR_EMPTY) String color,
            Integer slaHours,
            @PositiveOrZero Integer sortOrder
    ) {}

    /**
     * カテゴリ更新リクエスト。null・未指定の項目は変更しない。
     * description / icon / color は空文字で消去する。
     */
    public record UpdateIncidentCategoryRequest(
            @Pattern(regexp = CONTAINS_NON_BLANK) @Size(max = 100) String name,
            @Size(max = 500) String description,
            @Size(max = 30) String icon,
            @Pattern(regexp = COLOR_OR_EMPTY) String color,
            Integer slaHours,
            Boolean isActive,
            @PositiveOrZero Integer sortOrder
    ) {}

    /** カテゴリレスポンス */
    public record IncidentCategoryResponse(
            Long id,
            String scopeType,
            Long scopeId,
            String name,
            String description,
            String icon,
            String color,
            Integer slaHours,
            Boolean isActive,
            Integer sortOrder,
            LocalDateTime createdAt
    ) {
        public static IncidentCategoryResponse from(IncidentCategoryEntity entity) {
            return new IncidentCategoryResponse(
                    entity.getId(),
                    entity.getScopeType(),
                    entity.getScopeId(),
                    entity.getName(),
                    entity.getDescription(),
                    entity.getIcon(),
                    entity.getColor(),
                    entity.getSlaHours(),
                    entity.getIsActive(),
                    entity.getSortOrder(),
                    entity.getCreatedAt()
            );
        }
    }

    // ========================================
    // 公開メソッド
    // ========================================

    /**
     * カテゴリを作成する。
     * スコープ内最大20カテゴリ制限（論理削除済み除く）を検証する。
     *
     * @param userId 作成者ユーザーID
     * @param req    作成リクエスト
     * @return 作成したカテゴリレスポンス
     */
    @Transactional
    public IncidentCategoryResponse createCategory(Long userId, CreateIncidentCategoryRequest req) {
        IncidentScopeType.requireValid(req.scopeType());
        // 認可: ADMIN相当（scopeId/scopeTypeはリクエスト由来）
        accessControlService.checkAdminOrAbove(userId, req.scopeId(), req.scopeType());

        requireActiveCategorySlot(req.scopeType(), req.scopeId());

        IncidentCategoryEntity entity = IncidentCategoryEntity.builder()
                .scopeType(req.scopeType())
                .scopeId(req.scopeId())
                .name(req.name())
                .description(emptyToNull(req.description()))
                .icon(emptyToNull(req.icon()))
                .color(emptyToNull(req.color()))
                .sortOrder(req.sortOrder() != null ? req.sortOrder() : 0)
                .slaHours(req.slaHours() != null ? req.slaHours() : 72)
                .isActive(true)
                .createdBy(userId)
                .build();

        IncidentCategoryEntity saved = categoryRepository.save(entity);
        log.info("インシデントカテゴリ作成: id={}, scope={}/{}, name={}",
                saved.getId(), req.scopeType(), req.scopeId(), req.name());
        return IncidentCategoryResponse.from(saved);
    }

    /**
     * スコープに紐づくカテゴリ一覧を取得する（表示順の昇順、同順は ID 昇順）。
     *
     * <p>認可: MEMBER以上（scopeId/scopeTypeはクエリパラメータ由来）。無効カテゴリを含める取得は
     * カテゴリ管理のためのものなので ADMIN相当に限る。</p>
     *
     * @param scopeType       スコープ種別
     * @param scopeId         スコープID
     * @param includeInactive 無効カテゴリも含めるか
     * @param userId          呼び出しユーザーID
     * @return カテゴリレスポンス一覧
     */
    public List<IncidentCategoryResponse> listCategories(
            String scopeType, Long scopeId, boolean includeInactive, Long userId) {
        IncidentScopeType.requireValid(scopeType);
        // SYSTEM_ADMIN も親チーム上限を免除しない（docs/security/03 §3.6）。
        if (!scopeContentAccessGate.canAccessScopeContentWithoutExemption(userId, scopeId, scopeType)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        if (includeInactive) {
            scopeContentAccessGate.checkScopeAdminOrAboveContentAccess(userId, scopeId, scopeType);
        }

        List<IncidentCategoryEntity> categories = includeInactive
                ? categoryRepository.findByScopeTypeAndScopeIdAndDeletedAtIsNull(scopeType, scopeId)
                : categoryRepository.findByScopeTypeAndScopeIdAndIsActiveTrueAndDeletedAtIsNull(scopeType, scopeId);
        return categories.stream()
                .sorted(Comparator.comparing(IncidentCategoryEntity::getSortOrder)
                        .thenComparing(IncidentCategoryEntity::getId))
                .map(IncidentCategoryResponse::from)
                .toList();
    }

    /**
     * カテゴリを更新する。
     *
     * <p>認可: ADMIN相当。entity 由来 scope に非所属なら存在秘匿のため 404、
     * 所属しているが ADMIN でない場合は 403。</p>
     *
     * @param id     カテゴリID
     * @param req    更新リクエスト
     * @param userId 呼び出しユーザーID
     * @return 更新後カテゴリレスポンス
     */
    @Transactional
    public IncidentCategoryResponse updateCategory(Long id, UpdateIncidentCategoryRequest req, Long userId) {
        IncidentCategoryEntity category = findCategoryOrThrow(id);
        requireMemberOrConceal(category, userId);
        accessControlService.checkAdminOrAbove(userId, category.getScopeId(), category.getScopeType());

        // 上限の検査は、変更を加える前に行う
        if (Boolean.TRUE.equals(req.isActive()) && !Boolean.TRUE.equals(category.getIsActive())) {
            requireActiveCategorySlot(category.getScopeType(), category.getScopeId());
        }

        if (req.name() != null) {
            category.rename(req.name());
        }
        category.updateAppearance(
                req.description() != null ? emptyToNull(req.description()) : category.getDescription(),
                req.icon() != null ? emptyToNull(req.icon()) : category.getIcon(),
                req.color() != null ? emptyToNull(req.color()) : category.getColor());
        if (req.sortOrder() != null) {
            category.updateSortOrder(req.sortOrder());
        }

        // slaHoursを更新（指定がある場合）
        if (req.slaHours() != null) {
            category.updateSlaHours(req.slaHours());
        }

        // isActiveを更新（指定がある場合）
        if (req.isActive() != null) {
            if (req.isActive()) {
                category.activate();
            } else {
                category.deactivate();
            }
        }

        IncidentCategoryEntity saved = categoryRepository.save(category);
        log.info("インシデントカテゴリ更新: id={}", id);
        return IncidentCategoryResponse.from(saved);
    }

    /**
     * カテゴリを論理削除する。
     *
     * <p>認可: ADMIN相当。entity 由来 scope に非所属なら存在秘匿のため 404、
     * 所属しているが ADMIN でない場合は 403。</p>
     *
     * @param id     カテゴリID
     * @param userId 呼び出しユーザーID
     */
    @Transactional
    public void deleteCategory(Long id, Long userId) {
        IncidentCategoryEntity category = findCategoryOrThrow(id);
        requireMemberOrConceal(category, userId);
        accessControlService.checkAdminOrAbove(userId, category.getScopeId(), category.getScopeType());

        category.softDelete();
        categoryRepository.save(category);
        log.info("インシデントカテゴリ論理削除: id={}", id);
    }

    // ========================================
    // 内部メソッド
    // ========================================

    /** 有効カテゴリをもう 1 件増やせることを要求する（作成と、無効から有効に戻すときに使う）。 */
    private void requireActiveCategorySlot(String scopeType, Long scopeId) {
        int activeCount = categoryRepository
                .findByScopeTypeAndScopeIdAndIsActiveTrueAndDeletedAtIsNull(scopeType, scopeId).size();
        if (activeCount >= MAX_CATEGORIES_PER_SCOPE) {
            throw new BusinessException(IncidentErrorCode.INCIDENT_001);
        }
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    /**
     * IDでカテゴリを取得する。見つからない場合は INCIDENT_001 例外をスロー。
     */
    public IncidentCategoryEntity findCategoryOrThrow(Long id) {
        return categoryRepository.findById(id)
                .orElseThrow(() -> new BusinessException(IncidentErrorCode.INCIDENT_001));
    }

    /**
     * 認可根治戦役 Wave3-B3 BOLA是正: ID 直指定 EP で使う共通ガード。
     * URL に scope が現れないため、entity を先に fetch した上で呼び出しユーザーが
     * entity 由来 scope のメンバーであることを検証する。非メンバーは越境 ID の存在を秘匿するため、
     * 通常の {@code checkMembership}（403）ではなく entity の NOT_FOUND コード（404）を投げる。
     */
    private void requireMemberOrConceal(IncidentCategoryEntity category, Long userId) {
        if (!scopeContentAccessGate.canAccessScopeContent(userId, category.getScopeId(), category.getScopeType())) {
            throw new BusinessException(IncidentErrorCode.INCIDENT_001);
        }
    }
}
