package com.mannschaft.app.auth.service;

import org.springframework.stereotype.Component;

/** DUAL の切替要件が実装・検証されるまでは常に拒否する。 */
@Component
final class UserEmailDualWriteAuthorization {
    boolean allowed() {
        return false;
    }
}
