package com.mannschaft.app.safetycheck.event;

import java.util.Locale;

/** 安否確認の通知の種類。発動とリマインドは宛先の集合と文面だけが違い、配送は共通。 */
public enum SafetyCheckNotificationKind {

    /** 発動。対象者全員へ送る。 */
    ACTIVATED("SAFETY_CHECK", "notification.safetycheck.activated"),

    /** リマインド。未回答の対象者だけへ送る。 */
    REMINDER("SAFETY_CHECK_REMINDER", "notification.safetycheck.reminder");

    private final String notificationType;
    private final String messageKeyPrefix;

    SafetyCheckNotificationKind(String notificationType, String messageKeyPrefix) {
        this.notificationType = notificationType;
        this.messageKeyPrefix = messageKeyPrefix;
    }

    /** {@code notifications.notification_type} に入る値。 */
    public String notificationType() {
        return notificationType;
    }

    /** 件名のメッセージキー。 */
    public String titleKey() {
        return messageKeyPrefix + ".title";
    }

    /** 名前を引けないときの本文のメッセージキー（{@code {0}} は安否確認のタイトル）。 */
    public String bodyKey() {
        return messageKeyPrefix + ".body";
    }

    /**
     * 種別と名前を先頭に入れた本文のメッセージキー（{@code {0}} はチーム名・組織名、{@code {1}} は安否確認のタイトル）。
     * 同じ名前のチームと組織を見分けられるよう、種別ごとに分ける。
     *
     * @param scopeType {@code TEAM} または {@code ORGANIZATION}
     */
    public String scopedBodyKey(String scopeType) {
        return bodyKey() + "." + scopeType.toLowerCase(Locale.ROOT);
    }
}
