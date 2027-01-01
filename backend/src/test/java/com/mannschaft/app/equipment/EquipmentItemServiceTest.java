package com.mannschaft.app.equipment;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.DomainEventPublisher;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.ScopeClosureState;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.storage.StorageService;
import com.mannschaft.app.equipment.dto.CreateEquipmentItemRequest;
import com.mannschaft.app.equipment.dto.EquipmentItemResponse;
import com.mannschaft.app.equipment.dto.PresignedUrlRequest;
import com.mannschaft.app.equipment.entity.EquipmentItemEntity;
import com.mannschaft.app.equipment.repository.EquipmentAssignmentRepository;
import com.mannschaft.app.equipment.repository.EquipmentItemRepository;
import com.mannschaft.app.equipment.util.QrCodeGenerator;
import com.mannschaft.app.equipment.service.EquipmentItemService;
import com.mannschaft.app.equipment.service.EquipmentItemWriteAccessGuard;
import com.mannschaft.app.equipment.service.EquipmentWriteLifecycle;
import com.mannschaft.app.organization.service.OrganizationWaiverScopeLifecycleQuery;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
@DisplayName("EquipmentItemService 単体テスト")
class EquipmentItemServiceTest {

    @Mock private EquipmentItemRepository itemRepository;
    @Mock private EquipmentAssignmentRepository assignmentRepository;
    @Mock private EquipmentMapper equipmentMapper;
    @Mock private QrCodeGenerator qrCodeGenerator;
    @Mock private StorageService storageService;
    @Mock private DomainEventPublisher eventPublisher;
    @Mock private AccessControlService accessControlService;
    @Mock private ScopeContentAccessGate scopeContentAccessGate;
    @Mock private ScopeLifecycleLockService locks;
    @Mock private TeamWaiverScopeLifecycleQuery teams;
    @Mock private OrganizationWaiverScopeLifecycleQuery organizations;

    private EquipmentItemService service;

    private static final Long TEAM_ID = 1L;
    private static final Long ITEM_ID = 10L;
    private static final Long ACTOR_USER_ID = 999L;

    @BeforeEach
    void setUp() {
        EquipmentWriteLifecycle lifecycle = new EquipmentWriteLifecycle(locks, teams, organizations);
        lenient().when(teams.readCommittedState(TEAM_ID)).thenReturn(Optional.of(new ScopeClosureState(false, 0)));
        service = new EquipmentItemService(itemRepository, assignmentRepository, equipmentMapper,
                qrCodeGenerator, storageService, eventPublisher, accessControlService, scopeContentAccessGate, lifecycle,
                new EquipmentItemWriteAccessGuard(itemRepository, accessControlService, lifecycle));
    }

    @Nested
    @DisplayName("createForTeam")
    class CreateForTeam {
        @Test
        @DisplayName("正常系: チーム備品が作成される")
        void 作成_正常_保存() {
            given(qrCodeGenerator.generate(EquipmentScopeType.TEAM, TEAM_ID)).willReturn("QR-001");
            CreateEquipmentItemRequest request = new CreateEquipmentItemRequest(
                    "ボール", null, "スポーツ用品", null, null, null, null, null);
            EquipmentItemEntity saved = EquipmentItemEntity.builder()
                    .teamId(TEAM_ID).name("ボール").qrCode("QR-001").build();
            given(itemRepository.save(any())).willReturn(saved);
            given(equipmentMapper.toItemResponse(saved)).willReturn(new EquipmentItemResponse(
                    null, TEAM_ID, null, "ボール", null, null, null, null, null, null, null, null, null, null, null, "QR-001", null, null));

            EquipmentItemResponse result = service.createForTeam(TEAM_ID, ACTOR_USER_ID, request);
            assertThat(result).isNotNull();
        }
    }

    @Nested
    @DisplayName("getByTeam")
    class GetByTeam {
        @Test
        @DisplayName("異常系: 備品不在でEQUIPMENT_001例外")
        void 取得_不在_例外() {
            given(scopeContentAccessGate.canAccessScopeContent(ACTOR_USER_ID, TEAM_ID, "TEAM")).willReturn(true);
            given(itemRepository.findByIdAndTeamId(ITEM_ID, TEAM_ID)).willReturn(Optional.empty());
            assertThatThrownBy(() -> service.getByTeam(TEAM_ID, ITEM_ID, ACTOR_USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("EQUIPMENT_001"));
        }
        @Test
        @DisplayName("非所属は子lookupとmapperを呼ばずEQUIPMENT_001")
        void 取得_非所属_子未参照() {
            given(scopeContentAccessGate.canAccessScopeContent(ACTOR_USER_ID, TEAM_ID, "TEAM")).willReturn(false);
            assertThatThrownBy(() -> service.getByTeam(TEAM_ID, ITEM_ID, ACTOR_USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("EQUIPMENT_001"));
            org.mockito.Mockito.verifyNoInteractions(itemRepository, equipmentMapper);
        }

        @Test
        @DisplayName("F10.9 第2回検分: サポート閲覧（代理）中は QR コード識別子だけを外し、他の項目は返す。通常は QR も返す")
        void 取得_代理中はQRコードを外す() {
            EquipmentMapper realMapper = org.mapstruct.factory.Mappers.getMapper(EquipmentMapper.class);
            EquipmentItemEntity entity = EquipmentItemEntity.builder()
                    .teamId(TEAM_ID).name("ボール").qrCode("QR-001").quantity(1)
                    .status(com.mannschaft.app.equipment.EquipmentStatus.AVAILABLE).build();
            given(scopeContentAccessGate.canAccessScopeContent(ACTOR_USER_ID, TEAM_ID, "TEAM")).willReturn(true);
            given(itemRepository.findByIdAndTeamId(ITEM_ID, TEAM_ID)).willReturn(Optional.of(entity));
            given(equipmentMapper.toItemResponse(entity)).willAnswer(inv -> realMapper.toItemResponse(entity));
            given(equipmentMapper.toItemResponseWithoutQrCode(entity))
                    .willAnswer(inv -> realMapper.toItemResponseWithoutQrCode(entity));

            assertThat(service.getByTeam(TEAM_ID, ITEM_ID, ACTOR_USER_ID).getQrCode()).isEqualTo("QR-001");

            com.mannschaft.app.supportaccess.context.SupportAccessContextHolder.set(
                    new com.mannschaft.app.supportaccess.context.SupportAccessContext(
                            java.util.UUID.randomUUID(), 9001L, ACTOR_USER_ID, java.time.Instant.now()));
            try {
                EquipmentItemResponse masked = service.getByTeam(TEAM_ID, ITEM_ID, ACTOR_USER_ID);
                assertThat(masked.getQrCode()).isNull();
                assertThat(masked.getName()).isEqualTo("ボール");
            } finally {
                com.mannschaft.app.supportaccess.context.SupportAccessContextHolder.clear();
            }
        }
    }

    @Nested
    @DisplayName("deleteForTeam")
    class DeleteForTeam {
        @Test
        @DisplayName("異常系: 貸出中の備品削除でEQUIPMENT_008例外")
        void 削除_貸出中_例外() {
            EquipmentItemEntity entity = EquipmentItemEntity.builder()
                    .teamId(TEAM_ID).name("ボール").build();
            given(itemRepository.findByIdAndTeamId(ITEM_ID, TEAM_ID)).willReturn(Optional.of(entity));
            given(itemRepository.findForUpdateByIdAndTeamId(ITEM_ID, TEAM_ID)).willReturn(Optional.of(entity));
            given(assignmentRepository.existsByEquipmentItemIdAndReturnedAtIsNull(any())).willReturn(true);

            assertThatThrownBy(() -> service.deleteForTeam(TEAM_ID, ITEM_ID, ACTOR_USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("EQUIPMENT_008"));
        }
    }

    @Nested
    @DisplayName("deleteImageForTeam")
    class DeleteImageForTeam {
        @Test
        @DisplayName("正常系: 画像が削除されS3イベントが発行される")
        void 画像削除_正常_イベント発行() {
            EquipmentItemEntity entity = EquipmentItemEntity.builder()
                    .teamId(TEAM_ID).name("ボール").s3Key("old-key").build();
            given(itemRepository.findByIdAndTeamId(ITEM_ID, TEAM_ID)).willReturn(Optional.of(entity));
            given(itemRepository.findForUpdateByIdAndTeamId(ITEM_ID, TEAM_ID)).willReturn(Optional.of(entity));
            given(itemRepository.save(entity)).willReturn(entity);

            service.deleteImageForTeam(TEAM_ID, ITEM_ID, ACTOR_USER_ID);

            verify(eventPublisher).publish(any(com.mannschaft.app.common.event.DomainEvent.class));
        }
    }

    @Nested
    @DisplayName("getPresignedUrlForTeam")
    class GetPresignedUrlForTeam {
        @Test
        @DisplayName("異常系: 不正なコンテンツタイプでEQUIPMENT_010例外")
        void プレサイン_不正タイプ_例外() {
            EquipmentItemEntity entity = EquipmentItemEntity.builder()
                    .teamId(TEAM_ID).name("ボール").build();
            given(itemRepository.findByIdAndTeamId(ITEM_ID, TEAM_ID)).willReturn(Optional.of(entity));
            given(itemRepository.findForUpdateByIdAndTeamId(ITEM_ID, TEAM_ID)).willReturn(Optional.of(entity));
            PresignedUrlRequest request = new PresignedUrlRequest("text/plain", 1000L);

            assertThatThrownBy(() -> service.getPresignedUrlForTeam(TEAM_ID, ITEM_ID, ACTOR_USER_ID, request))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("EQUIPMENT_010"));
        }

        @Test
        @DisplayName("異常系: ファイルサイズ超過でEQUIPMENT_011例外")
        void プレサイン_サイズ超過_例外() {
            EquipmentItemEntity entity = EquipmentItemEntity.builder()
                    .teamId(TEAM_ID).name("ボール").build();
            given(itemRepository.findByIdAndTeamId(ITEM_ID, TEAM_ID)).willReturn(Optional.of(entity));
            given(itemRepository.findForUpdateByIdAndTeamId(ITEM_ID, TEAM_ID)).willReturn(Optional.of(entity));
            PresignedUrlRequest request = new PresignedUrlRequest("image/jpeg", 6 * 1024 * 1024L);

            assertThatThrownBy(() -> service.getPresignedUrlForTeam(TEAM_ID, ITEM_ID, ACTOR_USER_ID, request))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("EQUIPMENT_011"));
        }
    }

    @Nested
    @DisplayName("非公開チームの閲覧上限（CMP-261124-0159 PR-W2）: 門が拒否したら備品の中身を読まない")
    class ScopeContentGateDenied {
        private void gateDenies() {
            org.mockito.Mockito.doThrow(new BusinessException(com.mannschaft.app.common.CommonErrorCode.COMMON_002))
                    .when(scopeContentAccessGate).checkScopeContentAccess(ACTOR_USER_ID, TEAM_ID, "TEAM");
        }

        @Test
        @DisplayName("listByTeam: 門が拒否したら一覧を引かない")
        void 一覧_門拒否_リポジトリ未参照() {
            gateDenies();
            assertThatThrownBy(() -> service.listByTeam(TEAM_ID, ACTOR_USER_ID, null, null, null,
                    org.springframework.data.domain.PageRequest.of(0, 20)))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("COMMON_002"));
            org.mockito.Mockito.verifyNoInteractions(itemRepository, equipmentMapper);
        }

        @Test
        @DisplayName("getCategoriesByTeam: 門が拒否したらカテゴリを引かない")
        void カテゴリ_門拒否_リポジトリ未参照() {
            gateDenies();
            assertThatThrownBy(() -> service.getCategoriesByTeam(TEAM_ID, ACTOR_USER_ID))
                    .isInstanceOf(BusinessException.class);
            org.mockito.Mockito.verifyNoInteractions(itemRepository);
        }

        @Test
        @DisplayName("getQrCodesByTeam: 門が拒否したら QR 一覧を引かない")
        void QR_門拒否_リポジトリ未参照() {
            gateDenies();
            assertThatThrownBy(() -> service.getQrCodesByTeam(TEAM_ID, ACTOR_USER_ID, null, null, null, null))
                    .isInstanceOf(BusinessException.class);
            org.mockito.Mockito.verifyNoInteractions(itemRepository);
        }
    }
}
