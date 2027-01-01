package com.mannschaft.app.recruitment.service;

import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.recruitment.RecruitmentErrorCode;
import com.mannschaft.app.recruitment.RecruitmentParticipationType;
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import com.mannschaft.app.recruitment.RecruitmentVisibility;
import com.mannschaft.app.recruitment.dto.RecruitmentTemplateCreateRequest;
import com.mannschaft.app.recruitment.dto.RecruitmentTemplateResponse;
import com.mannschaft.app.recruitment.dto.RecruitmentTemplateUpdateRequest;
import com.mannschaft.app.recruitment.entity.RecruitmentTemplateEntity;
import com.mannschaft.app.recruitment.repository.RecruitmentTemplateRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import java.util.Optional;
import java.lang.reflect.Field;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@link RecruitmentTemplateService} の単体テスト。
 * F03.11 Phase 3 §5.1.2 テンプレート CRUD を検証する。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("RecruitmentTemplateService 単体テスト")
class RecruitmentTemplateServiceTest {

    @Mock private ScopeLifecycleLockService scopeLifecycleLockService;

    @Mock
    private RecruitmentTemplateRepository templateRepository;

    @Mock
    private RecruitmentCancellationPolicyService policyService;

    /** 閲覧の在籍確認（親チーム上限つき）の共通の門。 */
    @Mock
    private com.mannschaft.app.common.ScopeContentAccessGate scopeContentAccessGate;

    @InjectMocks
    private RecruitmentTemplateService service;

    private static final Long SCOPE_ID = 1L;
    private static final Long USER_ID = 99L;
    private static final Long TEMPLATE_ID = 10L;
    private static final RecruitmentScopeType SCOPE_TYPE = RecruitmentScopeType.TEAM;

    // ========================================
    // listByScope
    // ========================================

    @Nested
    @DisplayName("listByScope - テンプレート一覧取得")
    class ListByScope {

        @Test
        @DisplayName("共通の門 checkScopeContentAccess 通過後、activeByScopeTypeAndScopeId のページを返す")
        void listByScope_success() {
            // given
            Pageable pageable = PageRequest.of(0, 10);
            RecruitmentTemplateEntity template = buildTemplate();
            Page<RecruitmentTemplateEntity> page = new PageImpl<>(List.of(template), pageable, 1);
            given(templateRepository.findActiveByScopeTypeAndScopeId(SCOPE_TYPE, SCOPE_ID, pageable))
                    .willReturn(page);

            // when
            Page<RecruitmentTemplateResponse> result = service.listByScope(SCOPE_TYPE, SCOPE_ID, USER_ID, pageable);

            // then
            assertThat(result.getTotalElements()).isEqualTo(1);
            verify(scopeContentAccessGate).checkScopeContentAccess(USER_ID, SCOPE_ID, SCOPE_TYPE.name());
        }

        @Test
        @DisplayName("共通の門が BusinessException をスローしたら上位に伝播し、テンプレートを読まない")
        void listByScope_noPermission_throws() {
            // given
            doThrow(new BusinessException(com.mannschaft.app.common.CommonErrorCode.COMMON_002))
                    .when(scopeContentAccessGate).checkScopeContentAccess(USER_ID, SCOPE_ID, SCOPE_TYPE.name());

            // when / then
            assertThatThrownBy(() ->
                    service.listByScope(SCOPE_TYPE, SCOPE_ID, USER_ID, PageRequest.of(0, 10)))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(com.mannschaft.app.common.CommonErrorCode.COMMON_002);
            verifyNoInteractions(templateRepository);
        }
    }

    // ========================================
    // getTemplate
    // ========================================

    @Nested
    @DisplayName("getTemplate - テンプレート単件取得")
    class GetTemplate {

        @Test
        @DisplayName("findActiveById で取得し DTO を返す（認可は Facade が tx の外で済ませる。service は認可クラスを呼ばない）")
        void getTemplate_success() throws Exception {
            // given
            RecruitmentTemplateEntity template = buildTemplate();
            setField(template, "id", TEMPLATE_ID);
            given(templateRepository.findActiveById(TEMPLATE_ID)).willReturn(Optional.of(template));

            // when
            RecruitmentTemplateResponse result = service.getTemplate(TEMPLATE_ID);

            // then
            assertThat(result.getScope().scopeType()).isEqualTo(SCOPE_TYPE.name());
        }

        @Test
        @DisplayName("findActiveById が empty → TEMPLATE_NOT_FOUND")
        void getTemplate_notFound_throws() {
            // given
            given(templateRepository.findActiveById(TEMPLATE_ID)).willReturn(Optional.empty());

            // when / then
            assertThatThrownBy(() -> service.getTemplate(TEMPLATE_ID))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(RecruitmentErrorCode.TEMPLATE_NOT_FOUND);
        }
    }

    // ========================================
    // create
    // ========================================

    @Nested
    @DisplayName("create - テンプレート作成")
    class Create {

        @Test
        @DisplayName("entity が保存され DTO を返す（認可は Facade の募集管理の門。CMP-261217-1436）")
        void create_success() {
            // given
            RecruitmentTemplateCreateRequest request = buildCreateRequest(20, 5, false, null);
            RecruitmentTemplateEntity saved = buildTemplate();
            given(templateRepository.save(any())).willReturn(saved);

            // when
            RecruitmentTemplateResponse result = service.create(SCOPE_TYPE, SCOPE_ID, USER_ID, request);

            // then
            assertThat(result).isNotNull();
            verify(templateRepository).save(any(RecruitmentTemplateEntity.class));
        }

        /**
         * CMP-261217-1436: テンプレートの作成・編集・アーカイブの認可は、tx の外の {@code RecruitmentListingFacade} が
         * 募集管理の門で行う。tx 本体（このサービス）は認可クラスを持たない（旧来の checkAdminOrAbove を外した）。
         */
        @Test
        @DisplayName("tx 本体は AccessControlService を持たない（認可は Facade の門）")
        void service_hasNoAccessControlService() {
            assertThat(java.util.Arrays.stream(RecruitmentTemplateService.class.getDeclaredFields())
                    .noneMatch(f -> f.getType() == com.mannschaft.app.common.AccessControlService.class))
                    .isTrue();
        }

        @Test
        @DisplayName("minCapacity > capacity → INVALID_CAPACITY")
        void create_minCapacityExceedsCapacity_throws() {
            // given: capacity=5, minCapacity=10 は不正
            RecruitmentTemplateCreateRequest request = buildCreateRequest(5, 10, false, null);

            // when / then
            assertThatThrownBy(() -> service.create(SCOPE_TYPE, SCOPE_ID, USER_ID, request))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(RecruitmentErrorCode.INVALID_CAPACITY);
        }

        @Test
        @DisplayName("paymentEnabled=true で price=null → PRICE_REQUIRED")
        void create_paymentEnabledWithoutPrice_throws() {
            // given: 決済有効化するが価格未設定
            RecruitmentTemplateCreateRequest request = buildCreateRequest(20, 5, true, null);

            // when / then
            assertThatThrownBy(() -> service.create(SCOPE_TYPE, SCOPE_ID, USER_ID, request))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(RecruitmentErrorCode.PRICE_REQUIRED);
        }
    }

    // ========================================
    // update
    // ========================================

    @Nested
    @DisplayName("update - テンプレート更新")
    class Update {

        @Test
        @DisplayName("findActiveByIdForUpdate で読み直し、entity.update() が呼ばれ DTO を返す（認可は Facade が tx の外で済ませる）")
        void update_success() throws Exception {
            // given
            RecruitmentTemplateEntity template = buildTemplate();
            setField(template, "id", TEMPLATE_ID);
            given(templateRepository.findActiveByIdForUpdate(TEMPLATE_ID)).willReturn(Optional.of(template));
            given(templateRepository.save(any())).willReturn(template);

            // 部分更新リクエスト（タイトルのみ変更）
            RecruitmentTemplateUpdateRequest request = new RecruitmentTemplateUpdateRequest(
                    "更新テンプレート名", null, null, "更新タイトル", null, null,
                    null, null, null, null, null, null, null, null, null, null, null, null, null);

            // when
            RecruitmentTemplateResponse result = service.update(TEMPLATE_ID, request,
                    new RecruitmentMutationScope(RecruitmentScopeType.TEAM, SCOPE_ID, 0L));

            // then
            assertThat(result).isNotNull();
            verify(templateRepository).save(template);
        }

        @Test
        @DisplayName("findActiveByIdForUpdate が empty → TEMPLATE_NOT_FOUND")
        void update_notFound_throws() {
            // given
            given(templateRepository.findActiveByIdForUpdate(TEMPLATE_ID)).willReturn(Optional.empty());

            RecruitmentTemplateUpdateRequest request = new RecruitmentTemplateUpdateRequest(
                    null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null, null, null, null, null, null);

            // when / then
            assertThatThrownBy(() -> service.update(TEMPLATE_ID, request,
                    new RecruitmentMutationScope(RecruitmentScopeType.TEAM, SCOPE_ID, 0L)))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(RecruitmentErrorCode.TEMPLATE_NOT_FOUND);
        }
    }

    // ========================================
    // archive
    // ========================================

    @Nested
    @DisplayName("archive - テンプレート論理削除")
    class Archive {

        @Test
        @DisplayName("findActiveByIdForUpdate で読み直し、entity.archive() が呼ばれ保存（認可は Facade が tx の外で済ませる）")
        void archive_success() throws Exception {
            // given
            RecruitmentTemplateEntity template = buildTemplate();
            setField(template, "id", TEMPLATE_ID);
            given(templateRepository.findActiveByIdForUpdate(TEMPLATE_ID)).willReturn(Optional.of(template));
            given(templateRepository.save(any())).willReturn(template);

            // when
            service.archive(TEMPLATE_ID, new RecruitmentMutationScope(RecruitmentScopeType.TEAM, SCOPE_ID, 0L));

            // then
            // archive() が呼ばれると deletedAt が設定される
            assertThat(template.getDeletedAt()).isNotNull();
            verify(templateRepository).save(template);
        }
    }

    // ========================================
    // ヘルパー
    // ========================================

    private RecruitmentTemplateEntity buildTemplate() {
        return RecruitmentTemplateEntity.builder()
                .scopeType(SCOPE_TYPE)
                .scopeId(SCOPE_ID)
                .categoryId(10L)
                .templateName("テスト")
                .title("テスト募集")
                .participationType(RecruitmentParticipationType.INDIVIDUAL)
                .defaultCapacity(20)
                .defaultMinCapacity(5)
                .defaultDurationMinutes(90)
                .defaultPaymentEnabled(false)
                .defaultVisibility(RecruitmentVisibility.SCOPE_ONLY)
                .createdBy(USER_ID)
                .build();
    }

    /**
     * テンプレート作成リクエストを組み立てる。
     *
     * @param capacity    最大定員
     * @param minCapacity 最小定員
     * @param paymentEnabled 決済有効フラグ
     * @param price       料金（null の場合は未設定）
     */
    private RecruitmentTemplateCreateRequest buildCreateRequest(
            int capacity, int minCapacity, boolean paymentEnabled, Integer price) {
        return new RecruitmentTemplateCreateRequest(
                "テンプレート名",
                10L,
                null,
                "テスト募集タイトル",
                null,
                RecruitmentParticipationType.INDIVIDUAL,
                capacity,
                minCapacity,
                90,
                24,
                24,
                paymentEnabled,
                price,
                RecruitmentVisibility.SCOPE_ONLY,
                null,
                null,
                null,
                null
        );
    }

    private void setField(Object entity, String name, Object value) throws Exception {
        Class<?> clazz = entity.getClass();
        while (clazz != null) {
            try {
                Field f = clazz.getDeclaredField(name);
                f.setAccessible(true);
                f.set(entity, value);
                return;
            } catch (NoSuchFieldException e) {
                clazz = clazz.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }
}
