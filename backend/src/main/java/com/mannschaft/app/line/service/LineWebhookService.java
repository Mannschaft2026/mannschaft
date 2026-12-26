package com.mannschaft.app.line.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.EncryptionService;
import com.mannschaft.app.line.LineErrorCode;
import com.mannschaft.app.line.LineMessageType;
import com.mannschaft.app.line.MessageDirection;
import com.mannschaft.app.line.entity.LineBotConfigEntity;
import com.mannschaft.app.line.entity.LineMessageLogEntity;
import com.mannschaft.app.line.repository.LineBotConfigRepository;
import com.mannschaft.app.line.repository.LineMessageLogRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;

/**
 * LINE Webhookイベント処理サービス。
 */
@Slf4j
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
public class LineWebhookService {

    /** HMAC アルゴリズム（LINE Messaging API 仕様）。 */
    private static final String HMAC_ALGORITHM = "HmacSHA256";

    private final LineBotConfigRepository lineBotConfigRepository;
    private final LineMessageLogRepository lineMessageLogRepository;
    private final LineMessagingApiClient lineMessagingApiClient;
    private final EncryptionService encryptionService;
    private final ObjectMapper objectMapper;

    /**
     * Webhookイベントを処理する。
     *
     * <p>署名の不一致・欠落・計算失敗と、該当する設定が無い場合（論理削除済みを含む）は、どれも同じ
     * {@link LineErrorCode#LINE_003} で拒否し、DB への記録も返信もしない。URL の合言葉が当たっているか、
     * 設定が無効かどうかを外から見分けられないよう、無効（is_active = false）の判定は署名検証の後に行う。</p>
     *
     * @param webhookSecret Webhook URL に含まれる合言葉
     * @param signature     {@code X-Line-Signature} ヘッダの値（無ければ null）
     * @param requestBody   受け取ったままの本文。署名は文字列へ直す前のバイト列に対して計算する
     */
    @Transactional
    public void handleWebhook(String webhookSecret, String signature, byte[] requestBody) {
        LineBotConfigEntity config = lineBotConfigRepository.findByWebhookSecret(webhookSecret)
                .orElseThrow(() -> rejected(null, "該当する設定がない"));

        verifySignature(config, signature, requestBody);

        if (!config.getIsActive()) {
            return;
        }

        String body = new String(requestBody, StandardCharsets.UTF_8);

        // Webhookイベントをログに記録
        LineMessageLogEntity log = LineMessageLogEntity.builder()
                .lineBotConfigId(config.getId())
                .direction(MessageDirection.INBOUND)
                .messageType(LineMessageType.WEBHOOK_EVENT)
                .contentSummary(truncate(body, 500))
                .build();
        log.updateStatus(com.mannschaft.app.line.MessageStatus.DELIVERED);

        lineMessageLogRepository.save(log);

        // イベント種別に応じた処理
        processEvents(config, body);
    }

    /**
     * X-Line-Signature を channel secret の HMAC-SHA256 で検証し、正しくなければ拒否の例外を投げる。
     */
    private void verifySignature(LineBotConfigEntity config, String signature, byte[] requestBody) {
        if (signature == null || signature.isBlank()) {
            throw rejected(config.getId(), "署名ヘッダがない");
        }

        byte[] expected;
        try {
            byte[] channelSecret = encryptionService.decryptBytes(config.getChannelSecretEnc());
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(channelSecret, HMAC_ALGORITHM));
            expected = Base64.getEncoder().encode(mac.doFinal(requestBody));
        } catch (Exception e) {
            throw rejected(config.getId(), "署名を計算できない(" + e.getClass().getSimpleName() + ")");
        }

        // タイミング攻撃を避けるため定数時間比較を行う
        if (!MessageDigest.isEqual(expected, signature.getBytes(StandardCharsets.UTF_8))) {
            throw rejected(config.getId(), "署名が一致しない");
        }
    }

    /**
     * 拒否の例外を作り、WARN に残す。URL の合言葉・署名・本文・例外の文面はログに出さない。
     *
     * @param botConfigId 設定が分かる場合だけ渡す
     */
    private BusinessException rejected(Long botConfigId, String reason) {
        log.warn("LINE Webhook を拒否しました: botConfigId={}, reason={}", botConfigId, reason);
        return new BusinessException(LineErrorCode.LINE_003);
    }

    private void processEvents(LineBotConfigEntity config, String requestBody) {
        try {
            JsonNode root = objectMapper.readTree(requestBody);
            JsonNode events = root.get("events");
            if (events == null || !events.isArray()) {
                return;
            }

            String channelAccessToken = new String(
                    encryptionService.decryptBytes(config.getChannelAccessTokenEnc()), StandardCharsets.UTF_8);

            for (JsonNode event : events) {
                String type = event.has("type") ? event.get("type").asText() : "";
                String userId = event.has("source") && event.get("source").has("userId")
                        ? event.get("source").get("userId").asText() : null;

                switch (type) {
                    case "message" -> handleMessageEvent(config, channelAccessToken, event, userId);
                    case "follow" -> log.info("LINEフォローイベント: botConfigId={}, userId={}",
                            config.getId(), userId);
                    case "unfollow" -> log.info("LINEアンフォローイベント: botConfigId={}, userId={}",
                            config.getId(), userId);
                    case "postback" -> log.info("LINEポストバックイベント: botConfigId={}", config.getId());
                    default -> log.debug("未対応のLINEイベント種別: type={}", type);
                }
            }
        } catch (Exception e) {
            // JSON 解析例外の文面は本文の断片を含むため、例外は種別だけを残す
            log.warn("Webhookイベントの処理中にエラー: botConfigId={}, exception={}",
                    config.getId(), e.getClass().getSimpleName());
        }
    }

    private void handleMessageEvent(LineBotConfigEntity config, String channelAccessToken,
                                     JsonNode event, String userId) {
        String replyToken = event.has("replyToken") ? event.get("replyToken").asText() : null;
        JsonNode message = event.get("message");
        String messageText = message != null && message.has("text") ? message.get("text").asText() : "";

        // メッセージ受信ログ
        LineMessageLogEntity inboundLog = LineMessageLogEntity.builder()
                .lineBotConfigId(config.getId())
                .direction(MessageDirection.INBOUND)
                .messageType(LineMessageType.TEXT)
                .lineUserId(userId)
                .contentSummary(truncate(messageText, 500))
                .build();
        inboundLog.updateStatus(com.mannschaft.app.line.MessageStatus.DELIVERED);
        lineMessageLogRepository.save(inboundLog);

        // 自動応答（有効な場合）
        if (replyToken != null && config.getNotificationEnabled()) {
            lineMessagingApiClient.replyMessage(channelAccessToken, replyToken,
                    "メッセージを受け付けました。");
        }
    }

    private String truncate(String text, int maxLength) {
        if (text == null) {
            return null;
        }
        return text.length() > maxLength ? text.substring(0, maxLength) : text;
    }
}
