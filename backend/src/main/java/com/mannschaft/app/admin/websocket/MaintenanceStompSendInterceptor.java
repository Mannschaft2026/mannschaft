package com.mannschaft.app.admin.websocket;

import com.mannschaft.app.admin.service.MaintenanceModeStateHolder;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.stereotype.Component;

/**
 * メンテナンス中（閲覧のみ・全面停止とも）、接続済みの利用者からの SEND を業務の処理へ渡さないインターセプタ（F10.1）。
 *
 * <p>送信者へはエラーを届けるが、再接続の連発を避けるため接続は切らない。例外を投げると
 * STOMP の ERROR フレームになり接続が閉じるので、投げずに {@code null} を返して止める。</p>
 *
 * <p>TODO: 骨格のみ（CMP-261224-2207 第1陣で実装する）。現状は常に素通しする。</p>
 */
@Component
@RequiredArgsConstructor
public class MaintenanceStompSendInterceptor implements ChannelInterceptor {

    private final ObjectProvider<MaintenanceModeStateHolder> stateHolderProvider;

    @Override
    public Message<?> preSend(Message<?> message, MessageChannel channel) {
        return message;
    }
}
