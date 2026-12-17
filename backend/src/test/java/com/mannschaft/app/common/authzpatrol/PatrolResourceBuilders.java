package com.mannschaft.app.common.authzpatrol;

import com.mannschaft.app.activity.ActivityScopeType;
import com.mannschaft.app.activity.ActivityStatus;
import com.mannschaft.app.activity.ActivityVisibility;
import com.mannschaft.app.activity.entity.ActivityResultEntity;
import com.mannschaft.app.bulletin.Priority;
import com.mannschaft.app.bulletin.ReadTrackingMode;
import com.mannschaft.app.bulletin.entity.BulletinArchiveFolderEntity;
import com.mannschaft.app.bulletin.entity.BulletinCategoryEntity;
import com.mannschaft.app.bulletin.entity.BulletinReplyEntity;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.chat.ChannelMemberRole;
import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatChannelMemberEntity;
import com.mannschaft.app.chat.entity.ChatMessageEntity;
import com.mannschaft.app.cms.PostPriority;
import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.PostType;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.common.authzpatrol.PatrolResourceIds.Holder;
import com.mannschaft.app.common.authzpatrol.PatrolResources.Context;
import com.mannschaft.app.common.authzpatrol.PatrolResources.Made;
import com.mannschaft.app.common.authzpatrol.PatrolResources.Side;
import com.mannschaft.app.common.authzpatrol.PatrolResources.Spec;
import com.mannschaft.app.member.PageType;
import com.mannschaft.app.member.entity.MemberProfileEntity;
import com.mannschaft.app.member.entity.TeamPageEntity;
import com.mannschaft.app.bulletin.ScopeType;
import com.mannschaft.app.membership.CardStatus;
import com.mannschaft.app.membership.entity.MemberCardEntity;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationEntity;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationPriority;
import com.mannschaft.app.quickmemo.entity.QuickMemoEntity;
import com.mannschaft.app.schedule.EventType;
import com.mannschaft.app.schedule.MinViewRole;
import com.mannschaft.app.schedule.ScheduleStatus;
import com.mannschaft.app.schedule.ScheduleVisibility;
import com.mannschaft.app.schedule.entity.ScheduleCommentEntity;
import com.mannschaft.app.schedule.entity.ScheduleEntity;
import com.mannschaft.app.survey.QuestionType;
import com.mannschaft.app.survey.SurveyStatus;
import com.mannschaft.app.survey.entity.SurveyEntity;
import com.mannschaft.app.survey.entity.SurveyQuestionEntity;
import com.mannschaft.app.timeline.PostScopeType;
import com.mannschaft.app.timeline.PostedAsType;
import com.mannschaft.app.timeline.entity.TimelinePostEntity;
import com.mannschaft.app.todo.TodoPriority;
import com.mannschaft.app.todo.TodoScopeType;
import com.mannschaft.app.todo.TodoStatus;
import com.mannschaft.app.todo.entity.ProjectEntity;
import com.mannschaft.app.todo.entity.TodoEntity;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 資源の作り手（戦役 CMP-261216-0851 第2段、資源隊。{@link PatrolResources} が種別ごと・保持者ごと・テナントごとに別トランザクションで呼ぶ）。
 *
 * <p>作り方は、各ドメインの契約試験（{@code *ScopeContractIT}）の試験補助に合わせてある（根拠は契約表 §5.2）。
 * 作る行は、コミットの後に台帳へ記録する（{@link Context#recordLong}・{@link Context#recordUuid}）。</p>
 */
final class PatrolResourceBuilders {

    private static final Set<Holder> TEAM_ORG = EnumSet.of(Holder.TEAM, Holder.ORG);
    private static final Set<Holder> ALL = EnumSet.of(Holder.TEAM, Holder.ORG, Holder.USER);
    private static final Set<Holder> USER_ONLY = EnumSet.of(Holder.USER);
    /** 公開ページの行が使う公開テナント D にも作る種別。 */
    private static final Set<Side> WITH_PUBLIC = EnumSet.of(Side.A, Side.B, Side.D);
    private static final Set<Side> PUBLIC_ONLY = EnumSet.of(Side.D);

    private PatrolResourceBuilders() {
    }

    /** 作る順（親が先）。 */
    static List<Spec> all() {
        List<Spec> specs = new ArrayList<>();
        specs.add(new Spec(PatrolResourceKind.BULLETIN_CATEGORY, TEAM_ORG, PatrolResourceBuilders::bulletinCategory));
        specs.add(new Spec(PatrolResourceKind.BULLETIN_THREAD, TEAM_ORG, PatrolResourceBuilders::bulletinThread));
        specs.add(new Spec(PatrolResourceKind.BULLETIN_REPLY, TEAM_ORG, PatrolResourceBuilders::bulletinReply));
        specs.add(new Spec(PatrolResourceKind.BULLETIN_FOLDER, TEAM_ORG, PatrolResourceBuilders::bulletinFolder));
        specs.add(new Spec(PatrolResourceKind.SCHEDULE, ALL, PatrolResourceBuilders::schedule));
        specs.add(new Spec(PatrolResourceKind.SCHEDULE_COMMENT, ALL, PatrolResourceBuilders::scheduleComment));
        specs.add(new Spec(PatrolResourceKind.BLOG_POST, ALL, PatrolResourceBuilders::blogPost, WITH_PUBLIC));
        specs.add(new Spec(PatrolResourceKind.BLOG_POST_PREVIEW, TEAM_ORG, PatrolResourceBuilders::blogPostPreview, PUBLIC_ONLY));
        specs.add(new Spec(PatrolResourceKind.SURVEY, TEAM_ORG, PatrolResourceBuilders::survey));
        specs.add(new Spec(PatrolResourceKind.TEAM_PAGE, TEAM_ORG, PatrolResourceBuilders::teamPage));
        specs.add(new Spec(PatrolResourceKind.MEMBER_PROFILE, TEAM_ORG, PatrolResourceBuilders::memberProfile));
        specs.add(new Spec(PatrolResourceKind.TODO, ALL, PatrolResourceBuilders::todo));
        specs.add(new Spec(PatrolResourceKind.PROJECT, ALL, PatrolResourceBuilders::project));
        specs.add(new Spec(PatrolResourceKind.TIMELINE_POST, ALL, PatrolResourceBuilders::timelinePost));
        specs.add(new Spec(PatrolResourceKind.QUICK_MEMO, USER_ONLY, PatrolResourceBuilders::quickMemo));
        specs.add(new Spec(PatrolResourceKind.ACTIVITY_RESULT, TEAM_ORG, PatrolResourceBuilders::activityResult, WITH_PUBLIC));
        specs.add(new Spec(PatrolResourceKind.CONFIRMABLE_NOTIFICATION, TEAM_ORG, PatrolResourceBuilders::confirmableNotification));
        specs.add(new Spec(PatrolResourceKind.MEMBER_CARD, TEAM_ORG, PatrolResourceBuilders::memberCard));
        specs.add(new Spec(PatrolResourceKind.CHAT_CHANNEL, TEAM_ORG, PatrolResourceBuilders::chatChannel));
        specs.add(new Spec(PatrolResourceKind.CHAT_MESSAGE, TEAM_ORG, PatrolResourceBuilders::chatMessage));
        specs.add(new Spec(PatrolResourceKind.CONFIRMABLE_TEMPLATE, TEAM_ORG, PatrolResourceBuilders::confirmableTemplate));
        specs.add(new Spec(PatrolResourceKind.CONFIRMABLE_RECIPIENT_GROUP, TEAM_ORG, PatrolResourceBuilders::confirmableRecipientGroup));
        specs.add(new Spec(PatrolResourceKind.BLOG_POST_DRAFT, TEAM_ORG, PatrolResourceBuilders::blogPostDraft));
        specs.add(new Spec(PatrolResourceKind.SURVEY_DRAFT, TEAM_ORG, PatrolResourceBuilders::surveyDraft));
        return specs;
    }

    private static ScopeType scopeType(Context c) {
        return c.holder == Holder.TEAM ? ScopeType.TEAM : ScopeType.ORGANIZATION;
    }

    // ---- 掲示板 ----------------------------------------------------------

    private static Made bulletinCategory(Context c) {
        BulletinCategoryEntity e = BulletinCategoryEntity.builder()
                .scopeType(scopeType(c)).scopeId(c.scopeId()).name("巡回カテゴリ").description("巡回")
                .displayOrder(0).color("#3B82F6").postMinRole("MEMBER").createdBy(c.admin()).build();
        c.em.persist(e);
        c.em.flush();
        c.recordLong("bulletin_categories", e.getId());
        return Made.ofId(e.getId(), c.admin());
    }

    private static Made bulletinThread(Context c) {
        BulletinThreadEntity e = BulletinThreadEntity.builder()
                .scopeType(scopeType(c)).scopeId(c.scopeId()).authorId(c.admin()).title("巡回スレッド").body("巡回の本文")
                .priority(Priority.INFO).readTrackingMode(ReadTrackingMode.COUNT_ONLY).isArchived(false).build();
        c.em.persist(e);
        c.em.flush();
        c.recordLong("bulletin_threads", e.getId());
        return Made.ofId(e.getId(), c.admin());
    }

    private static Made bulletinReply(Context c) {
        long threadId = Long.parseLong(c.parent(PatrolResourceKind.BULLETIN_THREAD).id());
        BulletinReplyEntity e = BulletinReplyEntity.builder().threadId(threadId).depth(0).authorId(c.admin()).body("巡回の返信").build();
        c.em.persist(e);
        c.em.flush();
        c.recordLong("bulletin_replies", e.getId());
        return Made.ofId(e.getId(), c.admin());
    }

    private static Made bulletinFolder(Context c) {
        BulletinArchiveFolderEntity e = BulletinArchiveFolderEntity.builder()
                .scopeType(scopeType(c)).scopeId(c.scopeId()).name("巡回フォルダ").depth(0).displayOrder(0).createdBy(c.admin()).build();
        c.em.persist(e);
        c.em.flush();
        c.recordUuid("bulletin_archive_folders", e.getId());
        return Made.ofId(e.getId(), c.admin());
    }

    // ---- スケジュール ----------------------------------------------------

    private static Made schedule(Context c) {
        ScheduleEntity.ScheduleEntityBuilder<?, ?> b = ScheduleEntity.builder()
                .title("巡回予定").startAt(LocalDateTime.now().plusDays(1)).endAt(LocalDateTime.now().plusDays(1).plusHours(2))
                .eventType(EventType.OTHER).visibility(ScheduleVisibility.MEMBERS_ONLY).minViewRole(MinViewRole.ADMIN_ONLY)
                .status(ScheduleStatus.SCHEDULED).attendanceRequired(false).allowProxyAttendance(true).isProxyAutoAccept(false)
                .createdBy(c.admin());
        switch (c.holder) {
            case TEAM -> b.teamId(c.teamId());
            case ORG -> b.organizationId(c.orgId()).includeSupporters(false).teamBreakdownEnabled(true);
            case USER -> b.userId(c.admin());
        }
        ScheduleEntity e = b.build();
        c.em.persist(e);
        c.em.flush();
        c.recordLong("schedules", e.getId());
        return Made.ofId(e.getId(), c.admin());
    }

    private static Made scheduleComment(Context c) {
        long scheduleId = Long.parseLong(c.parent(PatrolResourceKind.SCHEDULE).id());
        ScheduleCommentEntity e = ScheduleCommentEntity.builder()
                .scheduleId(scheduleId).userId(c.admin()).body("巡回コメント").depth(0).build();
        c.em.persist(e);
        c.em.flush();
        c.recordUuid("schedule_comments", e.getId());
        return Made.ofId(e.getId(), c.admin());
    }

    // ---- ブログ ----------------------------------------------------------

    private static Made blogPost(Context c) {
        String slug = c.slug("azp-post");
        BlogPostEntity.BlogPostEntityBuilder<?, ?> b = BlogPostEntity.builder()
                .authorId(c.admin()).title("巡回記事").slug(slug).body("巡回の本文").postType(PostType.BLOG)
                .visibility(c.side == Side.D ? Visibility.PUBLIC : Visibility.MEMBERS_ONLY).priority(PostPriority.NORMAL)
                .status(PostStatus.PUBLISHED)
                .publishedAt(LocalDateTime.now().minusHours(1)).readingTimeMinutes((short) 1);
        switch (c.holder) {
            case TEAM -> b.teamId(c.teamId());
            case ORG -> b.organizationId(c.orgId());
            case USER -> b.userId(c.admin());
        }
        BlogPostEntity e = b.build();
        c.em.persist(e);
        c.em.flush();
        c.recordLong("blog_posts", e.getId());
        // version は更新系の本文（PUT・自動保存）の楽観ロックに要る（AC-16 の正常対照）
        return Made.of(Map.of("id", String.valueOf(e.getId()), "slug", slug, "version", String.valueOf(e.getVersion())), c.admin());
    }

    /** プレビュー用の下書き記事（トークンの SHA-256 hex を持つ。未公開の下書きだけがプレビューで読める。契約表 §5.2）。 */
    private static Made blogPostPreview(Context c) throws Exception {
        String slug = c.slug("azp-prev");
        String token = "azp-preview-" + java.util.UUID.randomUUID();
        String hash = java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(token.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        BlogPostEntity.BlogPostEntityBuilder<?, ?> b = BlogPostEntity.builder()
                .authorId(c.admin()).title("巡回プレビュー").slug(slug).body("巡回の本文").postType(PostType.BLOG)
                .visibility(Visibility.PUBLIC).priority(PostPriority.NORMAL).status(PostStatus.DRAFT).readingTimeMinutes((short) 1)
                .previewTokenHash(hash).previewTokenExpiresAt(LocalDateTime.now().plusDays(1));
        if (c.holder == Holder.TEAM) {
            b.teamId(c.teamId());
        } else {
            b.organizationId(c.orgId());
        }
        BlogPostEntity e = b.build();
        c.em.persist(e);
        c.em.flush();
        c.recordLong("blog_posts", e.getId());
        return Made.of(Map.of("id", String.valueOf(e.getId()), "token", token), c.admin());
    }

    // ---- アンケート ------------------------------------------------------

    private static Made survey(Context c) {
        SurveyEntity e = SurveyEntity.builder().scopeType(c.scopeTypeName()).scopeId(c.scopeId()).title("巡回アンケート")
                .status(SurveyStatus.PUBLISHED).createdBy(c.admin()).build();
        c.em.persist(e);
        c.em.flush();
        c.recordLong("surveys", e.getId());
        SurveyQuestionEntity q = SurveyQuestionEntity.builder().surveyId(e.getId()).questionType(QuestionType.FREE_TEXT)
                .questionText("巡回の設問").isRequired(false).displayOrder(0).build();
        c.em.persist(q);
        c.em.flush();
        c.recordLong("survey_questions", q.getId());
        return Made.ofId(e.getId(), c.admin());
    }

    // ---- チームページ・メンバー ------------------------------------------

    private static Made teamPage(Context c) {
        TeamPageEntity.TeamPageEntityBuilder<?, ?> b = TeamPageEntity.builder()
                .title("巡回ページ").slug(c.slug("azp-page")).pageType(PageType.MAIN);
        if (c.holder == Holder.TEAM) {
            b.teamId(c.teamId());
        } else {
            b.organizationId(c.orgId());
        }
        TeamPageEntity e = b.build();
        c.em.persist(e);
        c.em.flush();
        c.recordLong("team_pages", e.getId());
        return Made.ofId(e.getId(), c.admin());
    }

    private static Made memberProfile(Context c) {
        long pageId = Long.parseLong(c.parent(PatrolResourceKind.TEAM_PAGE).id());
        MemberProfileEntity e = MemberProfileEntity.builder().teamPageId(pageId).userId(c.admin()).displayName("巡回メンバー").build();
        c.em.persist(e);
        c.em.flush();
        c.recordLong("member_profiles", e.getId());
        return Made.ofId(e.getId(), c.admin());
    }

    // ---- TODO ------------------------------------------------------------

    private static TodoScopeType todoScope(Context c) {
        return switch (c.holder) {
            case TEAM -> TodoScopeType.TEAM;
            case ORG -> TodoScopeType.ORGANIZATION;
            case USER -> TodoScopeType.PERSONAL;
        };
    }

    private static Made todo(Context c) {
        TodoEntity e = TodoEntity.builder().scopeType(todoScope(c)).scopeId(c.scopeId()).title("巡回 TODO").status(TodoStatus.OPEN)
                .priority(TodoPriority.MEDIUM).sortOrder(0).createdBy(c.admin()).build();
        c.em.persist(e);
        c.em.flush();
        c.recordLong("todos", e.getId());
        return Made.ofId(e.getId(), c.admin());
    }

    private static Made project(Context c) {
        ProjectEntity e = ProjectEntity.builder().scopeType(todoScope(c)).scopeId(c.scopeId()).title("巡回プロジェクト")
                .createdBy(c.admin()).build();
        c.em.persist(e);
        c.em.flush();
        c.recordLong("projects", e.getId());
        return Made.ofId(e.getId(), c.admin());
    }

    // ---- タイムライン ----------------------------------------------------

    private static Made timelinePost(Context c) {
        PostScopeType type = switch (c.holder) {
            case TEAM -> PostScopeType.TEAM;
            case ORG -> PostScopeType.ORGANIZATION;
            case USER -> PostScopeType.PERSONAL;
        };
        TimelinePostEntity e = TimelinePostEntity.builder().scopeType(type).scopeId(c.scopeId()).userId(c.admin())
                .postedAsType(PostedAsType.USER).content("巡回の投稿")
                .status(com.mannschaft.app.timeline.PostStatus.PUBLISHED).build();
        c.em.persist(e);
        c.em.flush();
        c.recordLong("timeline_posts", e.getId());
        return Made.ofId(e.getId(), c.admin());
    }

    // ---- クイックメモ ----------------------------------------------------

    private static Made quickMemo(Context c) {
        QuickMemoEntity e = QuickMemoEntity.builder().userId(c.admin()).title("巡回メモ").body("巡回の本文").build();
        c.em.persist(e);
        c.em.flush();
        c.recordLong("quick_memos", e.getId());
        return Made.ofId(e.getId(), c.admin());
    }

    // ---- 活動記録 --------------------------------------------------------

    private static Made activityResult(Context c) {
        ActivityResultEntity e = ActivityResultEntity.builder()
                .scopeType(c.holder == Holder.TEAM ? ActivityScopeType.TEAM : ActivityScopeType.ORGANIZATION).scopeId(c.scopeId())
                .title("巡回の活動記録").activityDate(LocalDate.now()).visibility(c.side == Side.D ? ActivityVisibility.PUBLIC : ActivityVisibility.MEMBERS_ONLY)
                .status(ActivityStatus.PUBLISHED).createdBy(c.admin()).build();
        c.em.persist(e);
        c.em.flush();
        c.recordLong("activity_results", e.getId());
        return Made.ofId(e.getId(), c.admin());
    }

    // ---- 確認通知・会員証 ------------------------------------------------

    private static Made confirmableNotification(Context c) {
        ConfirmableNotificationEntity e = ConfirmableNotificationEntity.builder()
                .scopeType(c.holder == Holder.TEAM ? com.mannschaft.app.membership.ScopeType.TEAM
                        : com.mannschaft.app.membership.ScopeType.ORGANIZATION)
                .scopeId(c.scopeId()).title("巡回確認通知").priority(ConfirmableNotificationPriority.NORMAL).totalRecipientCount(0).build();
        c.em.persist(e);
        c.em.flush();
        c.recordLong("confirmable_notifications", e.getId());
        return Made.ofId(e.getId(), c.admin());
    }

    private static Made memberCard(Context c) {
        MemberCardEntity e = MemberCardEntity.builder().userId(c.admin())
                .scopeType(c.holder == Holder.TEAM ? com.mannschaft.app.membership.ScopeType.TEAM
                        : com.mannschaft.app.membership.ScopeType.ORGANIZATION)
                .scopeId(c.scopeId()).cardCode(java.util.UUID.randomUUID().toString()).cardNumber("P-" + c.admin() + "-" + c.holder)
                .displayName("巡回会員証").qrSecret("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef")
                .status(CardStatus.ACTIVE).build();
        c.em.persist(e);
        c.em.flush();
        c.recordLong("member_cards", e.getId());
        return Made.ofId(e.getId(), c.admin());
    }

    // ---- チャット --------------------------------------------------------

    /** チャンネルと、閲覧者（管理者）の {@code chat_channel_members} 行（チャットは ADMIN にも要る。契約表 §5.2）。 */
    private static Made chatChannel(Context c) {
        ChatChannelEntity.ChatChannelEntityBuilder<?, ?> b = ChatChannelEntity.builder().name("巡回チャンネル").isPrivate(false)
                .createdBy(c.admin());
        if (c.holder == Holder.TEAM) {
            b.channelType(ChannelType.TEAM_PUBLIC).teamId(c.teamId());
        } else {
            b.channelType(ChannelType.ORG_PUBLIC).organizationId(c.orgId());
        }
        ChatChannelEntity e = b.build();
        c.em.persist(e);
        c.em.flush();
        c.recordLong("chat_channels", e.getId());
        ChatChannelMemberEntity m = ChatChannelMemberEntity.builder().channelId(e.getId()).userId(c.admin())
                .role(ChannelMemberRole.OWNER).unreadCount(0).build();
        c.em.persist(m);
        c.em.flush();
        c.recordLong("chat_channel_members", m.getId());
        return Made.ofId(e.getId(), c.admin());
    }

    private static Made chatMessage(Context c) {
        long channelId = Long.parseLong(c.parent(PatrolResourceKind.CHAT_CHANNEL).id());
        ChatMessageEntity e = ChatMessageEntity.builder().channelId(channelId).senderId(c.admin()).body("巡回のメッセージ").build();
        c.em.persist(e);
        c.em.flush();
        c.recordLong("chat_messages", e.getId());
        return Made.ofId(e.getId(), c.admin());
    }

    // ---- 確認通知のテンプレート・受信者グループ（統合隊。委譲 DEPUTY の正常対照 AC-16 の資源 ID） --------

    private static com.mannschaft.app.membership.ScopeType membershipScope(Context c) {
        return c.holder == Holder.TEAM ? com.mannschaft.app.membership.ScopeType.TEAM
                : com.mannschaft.app.membership.ScopeType.ORGANIZATION;
    }

    private static Made confirmableTemplate(Context c) {
        com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationTemplateEntity e =
                com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationTemplateEntity.builder()
                        .scopeType(membershipScope(c)).scopeId(c.scopeId()).name("巡回テンプレート").title("巡回テンプレートの件名")
                        // created_by は users への外部キー。作成者の行は試験データを作っている外側の（未コミットの）トランザクションに
                        // あり、別トランザクションの INSERT が行ロック待ちになるので null（列は NULL 可）
                        .defaultPriority(ConfirmableNotificationPriority.NORMAL).build();
        c.em.persist(e);
        c.em.flush();
        c.recordLong("confirmable_notification_templates", e.getId());
        return Made.ofId(e.getId(), c.admin());
    }

    /** 受信者グループと、その宛先（自スコープ 1 件）。 */
    private static Made confirmableRecipientGroup(Context c) {
        com.mannschaft.app.notification.confirmable.entity.ConfirmableRecipientGroupEntity g =
                com.mannschaft.app.notification.confirmable.entity.ConfirmableRecipientGroupEntity.builder()
                        .scopeType(membershipScope(c)).scopeId(c.scopeId()).name("巡回グループ").createdBy(c.admin()).build();
        c.em.persist(g);
        c.em.flush();
        c.recordUuid("confirmable_recipient_groups", g.getId());
        com.mannschaft.app.notification.confirmable.entity.ConfirmableRecipientGroupTargetEntity t =
                com.mannschaft.app.notification.confirmable.entity.ConfirmableRecipientGroupTargetEntity.builder()
                        .groupId(g.getId())
                        .targetType(c.holder == Holder.TEAM
                                ? com.mannschaft.app.notification.confirmable.entity.ConfirmableTargetType.TEAM
                                : com.mannschaft.app.notification.confirmable.entity.ConfirmableTargetType.ORGANIZATION)
                        .targetId(c.scopeId()).build();
        c.em.persist(t);
        c.em.flush();
        c.recordUuid("confirmable_recipient_group_targets", t.getId());
        return Made.ofId(g.getId(), c.admin());
    }

    /** 下書きの記事（チーム・組織。自動保存・プレビュー用トークンの正常対照の資源）。 */
    private static Made blogPostDraft(Context c) {
        String slug = c.slug("azp-draft");
        BlogPostEntity.BlogPostEntityBuilder<?, ?> b = BlogPostEntity.builder()
                .authorId(c.admin()).title("巡回の下書き").slug(slug).body("巡回の本文").postType(PostType.BLOG)
                .visibility(Visibility.MEMBERS_ONLY).priority(PostPriority.NORMAL).status(PostStatus.DRAFT).readingTimeMinutes((short) 1);
        if (c.holder == Holder.TEAM) {
            b.teamId(c.teamId());
        } else {
            b.organizationId(c.orgId());
        }
        BlogPostEntity e = b.build();
        c.em.persist(e);
        c.em.flush();
        c.recordLong("blog_posts", e.getId());
        return Made.of(Map.of("id", String.valueOf(e.getId()), "slug", slug, "version", String.valueOf(e.getVersion())), c.admin());
    }

    /** 下書きのアンケート（公開の正常対照の資源）。 */
    private static Made surveyDraft(Context c) {
        SurveyEntity e = SurveyEntity.builder().scopeType(c.scopeTypeName()).scopeId(c.scopeId()).title("巡回の下書きアンケート")
                .status(SurveyStatus.DRAFT).createdBy(c.admin()).build();
        c.em.persist(e);
        c.em.flush();
        c.recordLong("surveys", e.getId());
        SurveyQuestionEntity q = SurveyQuestionEntity.builder().surveyId(e.getId()).questionType(QuestionType.FREE_TEXT)
                .questionText("巡回の設問").isRequired(false).displayOrder(0).build();
        c.em.persist(q);
        c.em.flush();
        c.recordLong("survey_questions", q.getId());
        return Made.ofId(e.getId(), c.admin());
    }
}
