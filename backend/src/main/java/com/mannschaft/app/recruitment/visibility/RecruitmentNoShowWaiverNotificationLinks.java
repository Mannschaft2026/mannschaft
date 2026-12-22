package com.mannschaft.app.recruitment.visibility;

import java.util.UUID;

/** 募集免除の確定操作UUIDから、対象本人・運営向けの詳細画面への導線を組み立てる。 */
public final class RecruitmentNoShowWaiverNotificationLinks {

    private RecruitmentNoShowWaiverNotificationLinks() {
    }

    public static String target(UUID operationId) {
        return "/notifications/recruitment-waivers/" + operationId;
    }

    public static String system(UUID operationId) {
        return "/system-admin/waiver-audit/" + operationId;
    }
}
