package com.mannschaft.app.common.authzpatrol;

/**
 * 巡回が実在の資源を作る種別（戦役 CMP-261216-0851 第2段、資源隊）。順位と親子の根拠は
 * {@code docs/security/authz_matrix_patrol_stage2_contracts.md} §5。
 *
 * <p>{@link Shape} は値の形（数値 ID・UUID・slug・トークン）で、テナント B・不在側の「存在しない値」を作るときに使う。</p>
 */
enum PatrolResourceKind {

    BULLETIN_CATEGORY("掲示板カテゴリ", Shape.LONG),
    BULLETIN_THREAD("掲示板スレッド", Shape.LONG),
    BULLETIN_REPLY("掲示板返信", Shape.LONG),
    BULLETIN_FOLDER("掲示板アーカイブフォルダ", Shape.UUID),
    SCHEDULE("スケジュール", Shape.LONG),
    SCHEDULE_COMMENT("スケジュールコメント", Shape.UUID),
    BLOG_POST("ブログ記事", Shape.LONG),
    SURVEY("アンケート", Shape.LONG),
    TEAM_PAGE("チームページ", Shape.LONG),
    MEMBER_PROFILE("メンバープロフィール", Shape.LONG),
    TODO("TODO", Shape.LONG),
    PROJECT("プロジェクト", Shape.LONG),
    TIMELINE_POST("タイムライン投稿", Shape.LONG),
    QUICK_MEMO("クイックメモ", Shape.LONG),
    ACTIVITY_RESULT("活動記録", Shape.LONG),
    BLOG_POST_PREVIEW("ブログ記事（プレビュー用の下書き）", Shape.LONG),
    CONFIRMABLE_NOTIFICATION("確認通知", Shape.LONG),
    MEMBER_CARD("会員証", Shape.LONG),
    CHAT_CHANNEL("チャットチャンネル", Shape.LONG),
    CHAT_MESSAGE("チャットメッセージ", Shape.LONG),
    /** 統合隊で追加（委譲 DEPUTY の正常対照 AC-16 の資源 ID）。 */
    CONFIRMABLE_TEMPLATE("確認通知テンプレート", Shape.LONG),
    CONFIRMABLE_RECIPIENT_GROUP("確認通知の受信者グループ", Shape.UUID),
    /** 下書きの記事（自動保存・プレビュー用トークンの発行は下書きだけ。公開中は 409 CMS_030・CMS_010）。 */
    BLOG_POST_DRAFT("ブログ記事（下書き）", Shape.LONG),
    /** 下書きのアンケート（公開は下書きだけ。公開中は 409 SURVEY_004）。 */
    SURVEY_DRAFT("アンケート（下書き）", Shape.LONG);

    /** 値の形。 */
    enum Shape {LONG, UUID, TOKEN}

    private final String label;
    private final Shape shape;

    PatrolResourceKind(String label, Shape shape) {
        this.label = label;
        this.shape = shape;
    }

    String label() {
        return label;
    }

    Shape shape() {
        return shape;
    }
}
