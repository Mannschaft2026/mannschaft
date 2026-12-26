package com.mannschaft.app.line;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.support.test.ScopeContentAccessGateDelegation;
import org.junit.jupiter.api.BeforeEach;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.EncryptionService;
import com.mannschaft.app.common.token.SecretTokenVault;
import com.mannschaft.app.line.dto.CreateLineBotConfigRequest;
import com.mannschaft.app.line.dto.LineBotConfigResponse;
import com.mannschaft.app.line.dto.TestMessageRequest;
import com.mannschaft.app.line.dto.UpdateLineBotConfigRequest;
import com.mannschaft.app.line.entity.LineBotConfigEntity;
import com.mannschaft.app.line.entity.LineMessageLogEntity;
import com.mannschaft.app.line.repository.LineBotConfigRepository;
import com.mannschaft.app.line.repository.LineMessageLogRepository;
import com.mannschaft.app.line.service.LineBotConfigService;
import com.mannschaft.app.line.service.LineMessagingApiClient;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * {@link LineBotConfigService} の単体テスト。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("LineBotConfigService 単体テスト")
class LineBotConfigServiceTest {

    @Mock
    private LineBotConfigRepository lineBotConfigRepository;
    @Mock
    private LineMessageLogRepository lineMessageLogRepository;
    @Mock
    private LineMapper lineMapper;
    @Mock
    private EncryptionService encryptionService;
    @Mock
    private LineMessagingApiClient lineMessagingApiClient;
    @Mock
    private AccessControlService accessControlService;

    @Mock
    private ScopeContentAccessGate scopeContentAccessGate;

    /** 親チーム上限（CMP-261124-0159 PR-W7）の門は、公開側のチームの挙動（従来の所属判定）へ委譲する。 */
    @BeforeEach
    void delegateScopeContentGate() {
        ScopeContentAccessGateDelegation.delegateTo(scopeContentAccessGate, accessControlService);
    }

    @BeforeEach
    void setBaseUrl() {
        ReflectionTestUtils.setField(service, "baseUrl", BASE_URL);
    }

    /** 乱数を作る本物の金庫（生成値の形と、毎回違うことを確かめるため）。 */
    @Spy
    private SecretTokenVault secretTokenVault;

    @InjectMocks
    private LineBotConfigService service;

    private static final String BASE_URL = "https://app.example.com";
    private static final String WEBHOOK_PATH = "/api/v1/line/webhook/";

    private static final ScopeType SCOPE_TYPE = ScopeType.TEAM;
    private static final Long SCOPE_ID = 1L;
    private static final Long USER_ID = 100L;

    private LineBotConfigEntity createConfigEntity() {
        return LineBotConfigEntity.builder()
                .scopeType(SCOPE_TYPE)
                .scopeId(SCOPE_ID)
                .channelId("ch123")
                .channelSecretEnc(new byte[]{1, 2, 3})
                .channelAccessTokenEnc(new byte[]{4, 5, 6})
                .webhookSecret("ws123")
                .botUserId("bot123")
                .notificationEnabled(true)
                .configuredBy(USER_ID)
                .build();
    }

    @Nested
    @DisplayName("getConfig")
    class GetConfig {

        @Test
        @DisplayName("正常系: BOT設定が返却される")
        void 取得_正常_設定返却() {
            // Given
            LineBotConfigEntity entity = createConfigEntity();
            LineBotConfigResponse response = new LineBotConfigResponse(1L, SCOPE_TYPE.name(), SCOPE_ID,
                    "ch123", BASE_URL + WEBHOOK_PATH + "ws123", "bot123", true, true, USER_ID, null, null);
            given(lineBotConfigRepository.findByScopeTypeAndScopeId(SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(entity));
            given(lineMapper.toLineBotConfigResponse(entity, BASE_URL + WEBHOOK_PATH + "ws123")).willReturn(response);

            // When
            LineBotConfigResponse result = service.getConfig(SCOPE_TYPE, SCOPE_ID, USER_ID);

            // Then
            assertThat(result.getChannelId()).isEqualTo("ch123");
            verify(accessControlService).checkAdminOrAbove(USER_ID, SCOPE_ID, SCOPE_TYPE.name());
        }

        @Test
        @DisplayName("正常系: 起点の末尾スラッシュは重ねず、手入力された古いシークレットはパスとして安全に符号化する")
        void 取得_URLの組み立て() {
            ReflectionTestUtils.setField(service, "baseUrl", BASE_URL + "/");
            LineBotConfigEntity entity = createConfigEntity().toBuilder().webhookSecret("a b/c?d#e;f%あ").build();
            given(lineBotConfigRepository.findByScopeTypeAndScopeId(SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(entity));

            service.getConfig(SCOPE_TYPE, SCOPE_ID, USER_ID);

            verify(lineMapper).toLineBotConfigResponse(entity,
                    BASE_URL + WEBHOOK_PATH + "a%20b%2Fc%3Fd%23e%3Bf%25%E3%81%82");
        }

        @Test
        @DisplayName("異常系: 非ADMINはCOMMON_002（403）が伝播しrepositoryへ到達しない")
        void 取得_非ADMIN_403伝播() {
            // Given
            doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                    .when(accessControlService).checkAdminOrAbove(anyLong(), anyLong(), anyString());

            // When / Then
            assertThatThrownBy(() -> service.getConfig(SCOPE_TYPE, SCOPE_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("COMMON_002"));
        }

        @Test
        @DisplayName("異常系: 設定不在でLINE_001例外")
        void 取得_不在_例外() {
            // Given
            given(lineBotConfigRepository.findByScopeTypeAndScopeId(SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.empty());

            // When / Then
            assertThatThrownBy(() -> service.getConfig(SCOPE_TYPE, SCOPE_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("LINE_001"));
        }
    }

    @Nested
    @DisplayName("create")
    class Create {

        @Test
        @DisplayName("正常系: BOT設定が作成される")
        void 作成_正常_保存() {
            // Given
            CreateLineBotConfigRequest req = new CreateLineBotConfigRequest(
                    "ch123", "secret", "token", "bot123", true);
            given(lineBotConfigRepository.existsByScopeTypeAndScopeId(SCOPE_TYPE, SCOPE_ID)).willReturn(false);
            given(encryptionService.encryptBytes(any(byte[].class))).willReturn(new byte[]{1});
            given(lineBotConfigRepository.save(any(LineBotConfigEntity.class)))
                    .willAnswer(inv -> inv.getArgument(0));
            // When
            service.create(SCOPE_TYPE, SCOPE_ID, USER_ID, req);
            service.create(SCOPE_TYPE, SCOPE_ID, USER_ID, req);

            // Then — シークレットは BE が毎回作り、応答の URL はその値で組み立てる
            ArgumentCaptor<LineBotConfigEntity> saved = ArgumentCaptor.forClass(LineBotConfigEntity.class);
            verify(lineBotConfigRepository, times(2)).save(saved.capture());
            List<String> secrets = saved.getAllValues().stream().map(LineBotConfigEntity::getWebhookSecret).toList();
            assertThat(secrets).allMatch(secret -> secret.matches("[0-9a-f]{64}")).doesNotHaveDuplicates();
            for (LineBotConfigEntity entity : saved.getAllValues()) {
                verify(lineMapper).toLineBotConfigResponse(entity, BASE_URL + WEBHOOK_PATH + entity.getWebhookSecret());
            }
        }

        @Test
        @DisplayName("異常系: 設定が既に存在する場合LINE_002例外")
        void 作成_重複_例外() {
            // Given
            CreateLineBotConfigRequest req = new CreateLineBotConfigRequest(
                    "ch123", "secret", "token", "bot123", true);
            given(lineBotConfigRepository.existsByScopeTypeAndScopeId(SCOPE_TYPE, SCOPE_ID)).willReturn(true);

            // When / Then
            assertThatThrownBy(() -> service.create(SCOPE_TYPE, SCOPE_ID, USER_ID, req))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("LINE_002"));
        }
    }

    @Nested
    @DisplayName("update")
    class Update {

        private LineBotConfigEntity givenExisting() {
            LineBotConfigEntity entity = createConfigEntity();
            given(lineBotConfigRepository.findByScopeTypeAndScopeId(SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(entity));
            return entity;
        }

        private void assertSecretsKept(LineBotConfigEntity entity) {
            assertThat(entity.getChannelId()).isEqualTo("ch999");
            assertThat(entity.getChannelSecretEnc()).containsExactly(1, 2, 3);
            assertThat(entity.getChannelAccessTokenEnc()).containsExactly(4, 5, 6);
            assertThat(entity.getWebhookSecret()).isEqualTo("ws123");
            verify(encryptionService, never()).encryptBytes(any(byte[].class));
        }

        @Test
        @DisplayName("正常系: 秘密情報とbotUserIdを省略すると保存済みの値を保つ")
        void 更新_省略_保存済みの値を保つ() {
            LineBotConfigEntity entity = givenExisting();

            service.update(SCOPE_TYPE, SCOPE_ID, USER_ID,
                    new UpdateLineBotConfigRequest("ch999", null, null, null, null));

            assertSecretsKept(entity);
            assertThat(entity.getBotUserId()).isEqualTo("bot123");
            assertThat(entity.getNotificationEnabled()).isTrue();
        }

        @Test
        @DisplayName("正常系: 秘密情報が空文字・空白だけなら保存済みの値を保つ")
        void 更新_空白_保存済みの値を保つ() {
            LineBotConfigEntity entity = givenExisting();

            service.update(SCOPE_TYPE, SCOPE_ID, USER_ID,
                    new UpdateLineBotConfigRequest("ch999", "", "   ", null, null));

            assertSecretsKept(entity);
        }

        @Test
        @DisplayName("正常系: 指定した値は上書きする")
        void 更新_指定_上書きする() {
            LineBotConfigEntity entity = givenExisting();
            given(encryptionService.encryptBytes(any(byte[].class)))
                    .willAnswer(inv -> inv.getArgument(0));

            service.update(SCOPE_TYPE, SCOPE_ID, USER_ID,
                    new UpdateLineBotConfigRequest("ch999", "new-secret", "new-token", "new-bot", false));

            assertThat(entity.getChannelSecretEnc()).isEqualTo("new-secret".getBytes());
            assertThat(entity.getChannelAccessTokenEnc()).isEqualTo("new-token".getBytes());
            assertThat(entity.getWebhookSecret()).as("更新では変えない").isEqualTo("ws123");
            assertThat(entity.getBotUserId()).isEqualTo("new-bot");
            assertThat(entity.getNotificationEnabled()).isFalse();
        }
    }

    @Nested
    @DisplayName("delete")
    class Delete {

        @Test
        @DisplayName("正常系: BOT設定が論理削除される")
        void 削除_正常_論理削除() {
            // Given
            LineBotConfigEntity entity = createConfigEntity();
            assertThat(entity.getDeletedAt()).isNull();
            given(lineBotConfigRepository.findByScopeTypeAndScopeId(SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(entity));

            // When
            service.delete(SCOPE_TYPE, SCOPE_ID, USER_ID);

            // Then
            assertThat(entity.getDeletedAt()).isNotNull();
        }
    }

    @Nested
    @DisplayName("sendTestMessage")
    class SendTestMessage {

        @Test
        @DisplayName("正常系: テストメッセージが送信されログが保存される")
        void 送信_正常_ログ保存() {
            // Given
            LineBotConfigEntity config = createConfigEntity();
            given(lineBotConfigRepository.findByScopeTypeAndScopeId(SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(config));
            given(encryptionService.decryptBytes(any(byte[].class))).willReturn("token".getBytes());
            given(lineMessagingApiClient.pushMessage(anyString(), anyString(), anyString()))
                    .willReturn("req-id-123");

            TestMessageRequest req = new TestMessageRequest("user123", "テスト");

            // When
            service.sendTestMessage(SCOPE_TYPE, SCOPE_ID, USER_ID, req);

            // Then
            verify(lineMessageLogRepository).save(any(LineMessageLogEntity.class));
        }
    }
}
