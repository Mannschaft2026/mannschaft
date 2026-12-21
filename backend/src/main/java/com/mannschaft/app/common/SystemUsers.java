package com.mannschaft.app.common;

import com.mannschaft.app.common.annotation.TransitionalBridge;

/** 既存の参照を維持するシステムユーザー ID の互換窓口。 */
@TransitionalBridge(reason = "既存のシステムユーザー ID 参照との互換性を維持するため", removalLane = "L5")
public final class SystemUsers {

    /** 自動処理のシステムユーザー ID。 */
    public static final Long SYSTEM_USER_ID = com.mannschaft.app.auth.api.SystemUsers.SYSTEM_USER_ID;

    /** 退会済みユーザー参照用のセンチネル ID。 */
    public static final Long WITHDRAWN_SENTINEL_USER_ID =
            com.mannschaft.app.auth.api.SystemUsers.WITHDRAWN_SENTINEL_USER_ID;

    private SystemUsers() {
    }
}
