package com.mannschaft.app.chat.controller;

import com.mannschaft.app.chat.dto.EditMessageRequest;
import com.mannschaft.app.chat.dto.ForwardMessageRequest;
import com.mannschaft.app.chat.dto.MessageResponse;
import com.mannschaft.app.chat.dto.SendMessageRequest;
import com.mannschaft.app.chat.dto.ThreadResponse;
import com.mannschaft.app.chat.service.ChatMessageFacade;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.CursorPagedResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import com.mannschaft.app.common.SecurityUtils;

/**
 * チャットメッセージコントローラー。メッセージの送受信・編集・削除・検索APIを提供する。
 */
@RestController
@RequestMapping("/api/v1/chat")
@Tag(name = "チャットメッセージ", description = "F04.2 チャットメッセージ管理")
@RequiredArgsConstructor
public class ChatMessageController {

    private final ChatMessageFacade messageFacade;


    /**
     * チャンネルのメッセージ一覧を取得する（カーソルベースページネーション）。
     * <p>
     * direction=after を指定すると cursor より新しいメッセージを昇順で返す。
     * WebSocket切断後の再接続キャッチアップ用途に使用する。
     * direction=before（省略時デフォルト）は従来通り cursor より古いメッセージを降順で返す。
     * </p>
     */
    @GetMapping("/channels/{channelId}/messages")
    @Operation(summary = "メッセージ一覧",
            description = "カーソルベースページネーションでメッセージを取得する。" +
                    "direction=after でWebSocket再接続後のキャッチアップが可能。")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<CursorPagedResponse<MessageResponse>> listMessages(
            @PathVariable Long channelId,
            @RequestParam(required = false) Long cursor,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false, defaultValue = "before") String direction) {
        // 閲覧認可（存在秘匿つき）は ChatMessageFacade がトランザクションの外で強制する（CMP-261105-1507）。
        CursorPagedResponse<MessageResponse> response = messageFacade.listMessages(
                channelId, SecurityUtils.getCurrentUserId(), cursor, limit, direction);
        return ResponseEntity.ok(response);
    }

    /**
     * チャンネル内のメッセージを 1 件取得する（名無しさん第1弾 CMP-261222-2300）。
     * <p>
     * WebSocket の新規・更新の通知（閲覧者別の印を載せない全員同一の配信）を受けた画面が、閲覧者別の
     * isMine / canEdit / canDelete を得るために取り直す。応答の組立ては一覧と同じ。
     * </p>
     */
    @GetMapping("/channels/{channelId}/messages/{messageId}")
    @Operation(summary = "メッセージ単件取得",
            description = "一覧と同じ組立てで 1 件返す。閲覧権限が無ければ一覧と同じ拒否。"
                    + "別チャンネルのメッセージ・不在・送信前の予約（作成者本人以外）は 404（CHAT_002）。")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<MessageResponse>> getMessage(
            @PathVariable Long channelId,
            @PathVariable Long messageId) {
        // 閲覧認可（存在秘匿つき）は ChatMessageFacade がトランザクションの外で強制する。
        MessageResponse response = messageFacade.getMessage(channelId, messageId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * メッセージを送信する。
     */
    @PostMapping("/channels/{channelId}/messages")
    @Operation(summary = "メッセージ送信")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "送信成功")
    public ResponseEntity<ApiResponse<MessageResponse>> sendMessage(
            @PathVariable Long channelId,
            @Valid @RequestBody SendMessageRequest request) {
        MessageResponse response = messageFacade.sendMessage(channelId, request, SecurityUtils.getCurrentUserId());
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }

    /**
     * メッセージを編集する。
     */
    @PatchMapping("/messages/{messageId}")
    @Operation(summary = "メッセージ編集")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "編集成功")
    public ResponseEntity<ApiResponse<MessageResponse>> editMessage(
            @PathVariable Long messageId,
            @Valid @RequestBody EditMessageRequest request) {
        MessageResponse response = messageFacade.editMessage(messageId, request, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * メッセージを削除する。
     */
    @DeleteMapping("/messages/{messageId}")
    @Operation(summary = "メッセージ削除")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "削除成功")
    public ResponseEntity<Void> deleteMessage(@PathVariable Long messageId) {
        messageFacade.deleteMessage(messageId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.noContent().build();
    }

    /**
     * スレッドの全返信をフラット取得する（無制限ネスト対応）。
     */
    @GetMapping("/messages/{messageId}/thread")
    @Operation(summary = "スレッド取得（無制限ネスト対応）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<ThreadResponse>> getThread(
            @PathVariable Long messageId,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit) {
        ThreadResponse response = messageFacade.getThread(
                messageId, cursor, limit, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * メッセージをピン留め/解除する。
     */
    @PostMapping("/messages/{messageId}/pin")
    @Operation(summary = "ピン留めトグル")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    public ResponseEntity<ApiResponse<MessageResponse>> togglePin(
            @PathVariable Long messageId,
            @RequestParam boolean pinned) {
        MessageResponse response = messageFacade.togglePin(
                messageId, pinned, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * メッセージを転送する。
     */
    @PostMapping("/messages/{messageId}/forward")
    @Operation(summary = "メッセージ転送")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "転送成功")
    public ResponseEntity<ApiResponse<MessageResponse>> forwardMessage(
            @PathVariable Long messageId,
            @Valid @RequestBody ForwardMessageRequest request) {
        MessageResponse response = messageFacade.forwardMessage(messageId, request, SecurityUtils.getCurrentUserId());
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }

    /**
     * メッセージを検索する。
     */
    @GetMapping("/channels/{channelId}/messages/search")
    @Operation(summary = "メッセージ検索")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "検索成功")
    public ResponseEntity<ApiResponse<List<MessageResponse>>> searchMessages(
            @PathVariable Long channelId,
            @RequestParam String keyword,
            @RequestParam(required = false) Integer limit) {
        List<MessageResponse> responses = messageFacade.searchMessages(
                channelId, keyword, limit, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(responses));
    }
}
