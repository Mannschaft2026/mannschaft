package com.mannschaft.app.auth.service;

import org.springframework.stereotype.Component;

/** 未対応 writer の排除を証明できる管理経路が実装されるまで拒否する。 */
@Component
final class UserEmailRotationQuiescence {
    void requireStopped() {
        throw new IllegalStateException("メール writer の停止を証明できません");
    }
}
