package com.mannschaft.app.line;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.EncryptionService;
import com.mannschaft.app.common.EncryptionService.EncryptionException;
import com.mannschaft.app.line.entity.LineBotConfigEntity;
import com.mannschaft.app.line.entity.LineMessageLogEntity;
import com.mannschaft.app.line.repository.LineBotConfigRepository;
import com.mannschaft.app.line.repository.LineMessageLogRepository;
import com.mannschaft.app.line.service.LineMessagingApiClient;
import com.mannschaft.app.line.service.LineWebhookService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@link LineWebhookService} の単体テスト。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("LineWebhookService 単体テスト")
class LineWebhookServiceTest {

    /** テスト用の固定 channel secret（HMAC 鍵）。 */
    private static final String CHANNEL_SECRET = "test-channel-secret-0123456789";
    private static final byte[] CHANNEL_SECRET_ENC = {9, 9};
    private static final byte[] ACCESS_TOKEN_ENC = {8, 8};
    private static final long BOT_CONFIG_ID = 777L;

    private static final String EMPTY_EVENTS = "{\"destination\":\"U123\",\"events\":[]}";
    private static final String MESSAGE_EVENT = """
            {
              "destination": "U123",
              "events": [
                {
                  "type": "message",
                  "replyToken": "reply123",
                  "source": {"userId": "line-user-001"},
                  "message": {"type": "text", "text": "こんにちは😀"}
                }
              ]
            }""";

    @Mock
    private LineBotConfigRepository lineBotConfigRepository;
    @Mock
    private LineMessageLogRepository lineMessageLogRepository;
    @Mock
    private LineMessagingApiClient lineMessagingApiClient;
    @Mock
    private EncryptionService encryptionService;
    @Spy
    private ObjectMapper objectMapper = new ObjectMapper();

    @InjectMocks
    private LineWebhookService service;

    private final Logger serviceLogger = (Logger) LoggerFactory.getLogger(LineWebhookService.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private Level originalLevel;

    @BeforeEach
    void captureLogs() {
        originalLevel = serviceLogger.getLevel();
        serviceLogger.setLevel(Level.TRACE);
        appender.start();
        serviceLogger.addAppender(appender);
    }

    @AfterEach
    void releaseLogs() {
        serviceLogger.detachAppender(appender);
        serviceLogger.setLevel(originalLevel);
    }

    /** channel secret と本文のバイト列から LINE 互換の Base64(HMAC-SHA256) 署名を生成する。 */
    private static String sign(byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(CHANNEL_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return Base64.getEncoder().encodeToString(mac.doFinal(body));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] utf8(String body) {
        return body.getBytes(StandardCharsets.UTF_8);
    }

    private static LineBotConfigEntity config(String webhookSecret, boolean active, boolean notificationEnabled) {
        return LineBotConfigEntity.builder()
                .id(BOT_CONFIG_ID)
                .scopeType(ScopeType.TEAM).scopeId(1L)
                .channelId("ch1")
                .channelSecretEnc(CHANNEL_SECRET_ENC)
                .channelAccessTokenEnc(ACCESS_TOKEN_ENC)
                .webhookSecret(webhookSecret)
                .notificationEnabled(notificationEnabled).isActive(active).configuredBy(1L).build();
    }

    /** 設定を登録し、channel secret と access token をそれぞれの値へ復号できるようにする。 */
    private void registerConfig(LineBotConfigEntity config) {
        given(lineBotConfigRepository.findByWebhookSecret(config.getWebhookSecret()))
                .willReturn(Optional.of(config));
        lenient().when(encryptionService.decryptBytes(eq(CHANNEL_SECRET_ENC))).thenReturn(utf8(CHANNEL_SECRET));
        lenient().when(encryptionService.decryptBytes(eq(ACCESS_TOKEN_ENC))).thenReturn(utf8("access_token"));
    }

    private void assertRejected(String webhookSecret, String signature, byte[] body) {
        assertThatThrownBy(() -> service.handleWebhook(webhookSecret, signature, body))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo(LineErrorCode.LINE_003));
        verifyNoInteractions(lineMessageLogRepository, lineMessagingApiClient);
    }

    /** 記録された全ログ。例外が付いていれば、その文面も含める。 */
    private List<String> logLines() {
        return appender.list.stream()
                .map(e -> e.getLevel() + " " + e.getFormattedMessage()
                        + (e.getThrowableProxy() == null ? "" : " " + e.getThrowableProxy().getMessage()))
                .toList();
    }

    @Nested
    @DisplayName("handleWebhook")
    class HandleWebhook {

        @Test
        @DisplayName("異常系: webhookSecret不一致でLINE_003例外")
        void 処理_シークレット不一致_例外() {
            given(lineBotConfigRepository.findByWebhookSecret("invalid"))
                    .willReturn(Optional.empty());

            assertRejected("invalid", sign(utf8(MESSAGE_EVENT)), utf8(MESSAGE_EVENT));
        }

        @Test
        @DisplayName("正常系: isActiveがfalseの設定は、正しい署名なら例外なく処理をスキップ")
        void 処理_無効設定_スキップ() {
            registerConfig(config("ws1", false, true));

            service.handleWebhook("ws1", sign(utf8(MESSAGE_EVENT)), utf8(MESSAGE_EVENT));

            verifyNoInteractions(lineMessageLogRepository, lineMessagingApiClient);
        }

        @Test
        @DisplayName("異常系: isActiveがfalseの設定でも、署名が不正ならLINE_003例外（無効かどうかを教えない）")
        void 処理_無効設定_不正署名は拒否() {
            registerConfig(config("ws1", false, true));

            assertRejected("ws1", "INVALID_SIGNATURE", utf8(MESSAGE_EVENT));
        }

        @Test
        @DisplayName("正常系: eventsが空のボディでもクラッシュせずログを1件保存する")
        void 処理_eventsなし_ログのみ保存() {
            registerConfig(config("ws1", true, true));

            service.handleWebhook("ws1", sign(utf8(EMPTY_EVENTS)), utf8(EMPTY_EVENTS));

            verify(lineMessageLogRepository, times(1)).save(any(LineMessageLogEntity.class));
        }

        @Test
        @DisplayName("正常系: messageイベントが含まれている場合は自動返信する")
        void 処理_messageイベント_自動返信される() {
            registerConfig(config("ws2", true, true));

            service.handleWebhook("ws2", sign(utf8(MESSAGE_EVENT)), utf8(MESSAGE_EVENT));

            verify(lineMessagingApiClient).replyMessage(eq("access_token"), eq("reply123"), any());
            ArgumentCaptor<LineMessageLogEntity> saved = ArgumentCaptor.forClass(LineMessageLogEntity.class);
            verify(lineMessageLogRepository, times(2)).save(saved.capture());
            assertThat(saved.getAllValues()).extracting(LineMessageLogEntity::getContentSummary)
                    .containsExactly(MESSAGE_EVENT, "こんにちは😀");
        }

        @Test
        @DisplayName("正常系: followイベントは例外なく処理される")
        void 処理_followイベント_例外なし() {
            registerConfig(config("ws3", true, false));
            byte[] body = utf8("""
                    {
                      "destination": "U123",
                      "events": [
                        {
                          "type": "follow",
                          "source": {"userId": "line-user-002"}
                        }
                      ]
                    }""");

            service.handleWebhook("ws3", sign(body), body);

            verify(lineMessageLogRepository).save(any(LineMessageLogEntity.class));
            verify(lineMessagingApiClient, never()).replyMessage(any(), any(), any());
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"{\"events\":[", "BROKEN-BODY", "null", "[]", "{}", "{\"events\":[null]}",
                "{\"events\":[{\"type\":\"postback\",\"postback\":{}}]}"})
        @DisplayName("正しい署名なら、本文のJSONが壊れていても例外にせず、受信ログを1件残す")
        void 処理_壊れたJSON_例外なし(String broken) {
            registerConfig(config("ws4", true, true));

            service.handleWebhook("ws4", sign(utf8(broken)), utf8(broken));

            verify(lineMessageLogRepository, times(1)).save(any(LineMessageLogEntity.class));
            verifyNoInteractions(lineMessagingApiClient);
        }
    }

    @Nested
    @DisplayName("X-Line-Signature 署名検証")
    class SignatureVerification {

        @Test
        @DisplayName("有効署名なら処理を続行しログを保存する")
        void 有効署名_処理続行() {
            registerConfig(config("ws-valid", true, true));

            service.handleWebhook("ws-valid", sign(utf8(EMPTY_EVENTS)), utf8(EMPTY_EVENTS));

            verify(lineMessageLogRepository).save(any(LineMessageLogEntity.class));
        }

        @Test
        @DisplayName("UTF-8として読めないバイト列でも、受け取ったバイト列そのものの署名で通る")
        void 生バイトの署名_処理続行() {
            registerConfig(config("ws-raw", true, true));
            byte[] body = "{\"events\":[],\"note\":\"日本語\"}".getBytes(Charset.forName("Shift_JIS"));
            byte[] reencoded = utf8(new String(body, StandardCharsets.UTF_8));
            assertThat(reencoded).as("文字列へ直して戻すと別のバイト列になる本文である").isNotEqualTo(body);

            assertRejected("ws-raw", sign(reencoded), body);
            service.handleWebhook("ws-raw", sign(body), body);

            verify(lineMessageLogRepository).save(any(LineMessageLogEntity.class));
        }

        @Test
        @DisplayName("無効署名ならLINE_003例外で、ログも返信も残さない")
        void 無効署名_拒否() {
            registerConfig(config("ws-bad", true, true));

            assertRejected("ws-bad", "INVALID_SIGNATURE", utf8(MESSAGE_EVENT));
        }

        @ParameterizedTest(name = "[{0}]")
        @NullSource
        @ValueSource(strings = {"", "   "})
        @DisplayName("ヘッダの欠落・空はLINE_003例外で、ログも返信も残さない")
        void ヘッダ欠落_拒否(String signature) {
            registerConfig(config("ws-noheader", true, true));

            assertRejected("ws-noheader", signature, utf8(MESSAGE_EVENT));
        }

        @Test
        @DisplayName("channel secretの復号に失敗したらLINE_003例外で、ログも返信も残さない")
        void 復号失敗_拒否() {
            registerConfig(config("ws-decrypt", true, true));
            given(encryptionService.decryptBytes(eq(CHANNEL_SECRET_ENC)))
                    .willThrow(new EncryptionException("Byte decryption failed: DETAIL"));

            assertRejected("ws-decrypt", sign(utf8(MESSAGE_EVENT)), utf8(MESSAGE_EVENT));

            assertThat(logLines()).anyMatch(l -> l.startsWith("WARN") && l.contains("EncryptionException"))
                    .noneMatch(l -> l.contains("DETAIL"));
        }

        @Test
        @DisplayName("復号したchannel secretが空で署名を計算できないときもLINE_003例外")
        void 計算失敗_拒否() {
            registerConfig(config("ws-empty-key", true, true));
            given(encryptionService.decryptBytes(eq(CHANNEL_SECRET_ENC))).willReturn(new byte[0]);

            assertRejected("ws-empty-key", sign(utf8(MESSAGE_EVENT)), utf8(MESSAGE_EVENT));
        }
    }

    @Nested
    @DisplayName("ログに秘密・本文を出さない")
    class LogHygiene {

        private static final String URL_SECRET = "URL-SECRET-SENTINEL";

        @Test
        @DisplayName("拒否のWARNは設定IDと理由の種別だけで、URLの合言葉・署名・本文を含まない")
        void 拒否ログ() {
            registerConfig(config(URL_SECRET, true, true));
            byte[] body = utf8("{\"events\":[],\"x\":\"BODY-SENTINEL\"}");

            assertRejected(URL_SECRET, "SIGNATURE-SENTINEL", body);
            assertRejected(URL_SECRET, null, body);

            assertThat(logLines()).hasSize(2)
                    .allMatch(l -> l.startsWith("WARN") && l.contains("botConfigId=" + BOT_CONFIG_ID))
                    .noneMatch(l -> l.contains("SENTINEL"));
            assertThat(logLines().get(0)).as("不一致と欠落は理由で見分けられる").isNotEqualTo(logLines().get(1));
        }

        @Test
        @DisplayName("存在しないURLの拒否もWARNに残り、URLの合言葉を含まない")
        void 存在しないURLのログ() {
            given(lineBotConfigRepository.findByWebhookSecret(URL_SECRET)).willReturn(Optional.empty());

            assertRejected(URL_SECRET, "SIGNATURE-SENTINEL", utf8("BODY-SENTINEL"));

            assertThat(logLines()).hasSize(1)
                    .allMatch(l -> l.startsWith("WARN"))
                    .noneMatch(l -> l.contains("SENTINEL"));
        }

        @Test
        @DisplayName("postbackのdataと、壊れたJSONの解析例外の文面を含まない")
        void 受理後のログ() {
            registerConfig(config(URL_SECRET, true, true));
            byte[] postback = utf8("{\"events\":[{\"type\":\"postback\",\"postback\":{\"data\":\"DATA-SENTINEL\"}}]}");
            byte[] broken = utf8("{\"events\":[BODY_SENTINEL");

            service.handleWebhook(URL_SECRET, sign(postback), postback);
            service.handleWebhook(URL_SECRET, sign(broken), broken);

            assertThat(logLines()).as("postback と解析失敗がそれぞれ記録される").hasSize(2)
                    .noneMatch(l -> l.contains("SENTINEL"));
        }
    }
}
