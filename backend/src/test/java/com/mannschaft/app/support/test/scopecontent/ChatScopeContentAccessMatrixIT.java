package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatChannelMemberEntity;
import com.mannschaft.app.chat.entity.ChatMessageEntity;
import com.mannschaft.app.chat.repository.ChatChannelMemberRepository;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.chat.repository.ChatMessageRepository;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-D4: チャット（REST）の親チーム上限 IT（F00 §20.9 AC-0159-21）。
 *
 * <p>チャンネルメンバー行を残したまま外されたサポーター（是正前データを模したフィクスチャ。チームの memberships は
 * SUPPORTER のまま）について、(a) 自分のチャンネル一覧にそのチームのチャンネルが出ない、(b) チャンネル詳細が部外者と
 * 同一応答、(c) メッセージ本文の取得が部外者と同一応答、を別々に検証する。権限あり（ADMIN・MEMBER）は従来どおり。
 * (b)(c) は表（{@code _chat.yaml}）でも閲覧者 8 区分を表駆動で検証する。WebSocket は別 PR（PR-WS）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-D4 chat（REST）の親チーム上限 IT（AC-0159-21）")
class ChatScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    private static final String MESSAGE_BODY = "上限試練のメッセージ本文";

    @Autowired private ChatChannelRepository channelRepository;
    @Autowired private ChatChannelMemberRepository memberRepository;
    @Autowired private ChatMessageRepository messageRepository;
    @Autowired private PlatformTransactionManager tm;

    private Long channelId;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "_chat.yaml");
    }

    @Override
    protected String resolveParam(String name, String value) {
        if ("@channel".equals(value)) {
            return String.valueOf(channelId);
        }
        return super.resolveParam(name, value);
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        Long admin = fx.user(Actor.ADMIN);
        channelId = channelRepository.save(ChatChannelEntity.builder()
                .channelType(ChannelType.TEAM_PUBLIC).teamId(fx.teamId).name("上限試練のチャンネル")
                .createdBy(admin).build()).getId();
        for (Actor actor : List.of(Actor.ADMIN, Actor.MEMBER, Actor.SUPPORTER)) {
            memberRepository.save(ChatChannelMemberEntity.builder()
                    .channelId(channelId).userId(fx.user(actor)).unreadCount(3).build());
        }
        messageRepository.save(ChatMessageEntity.builder()
                .channelId(channelId).senderId(admin).body(MESSAGE_BODY).build());
    }

    /** 作成したテストデータだけを消す（フィクスチャ本体の後始末は基底クラス）。 */
    @AfterEach
    void deleteSeededRows() {
        if (fixture == null || channelId == null) {
            return;
        }
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            em.createNativeQuery("DELETE FROM chat_messages WHERE channel_id = :id")
                    .setParameter("id", channelId).executeUpdate();
            em.createNativeQuery("DELETE FROM chat_channel_members WHERE channel_id = :id")
                    .setParameter("id", channelId).executeUpdate();
            em.createNativeQuery("DELETE FROM chat_channels WHERE id = :id")
                    .setParameter("id", channelId).executeUpdate();
        });
    }

    @Test
    @DisplayName("AC-0159-21 (a): 自分のチャンネル一覧に、メンバー行を残した非公開チームのチャンネルが出ない（権限ありには出る）")
    void a_自分のチャンネル一覧に出ない() throws Exception {
        ScopeContentMatrixTable.Route mine = route("/api/v1/chat/channels");
        for (Actor actor : List.of(Actor.ADMIN, Actor.MEMBER)) {
            Response allowed = perform(mine, actor);
            assertThat(allowed.status()).as("%s のチャンネル一覧は 200", actor).isEqualTo(200);
            assertThat(allowed.body()).as("権限あり %s の一覧にはチャンネルが出る（本戦役前どおり）", actor)
                    .contains("上限試練のチャンネル");
        }
        Response supporter = perform(mine, Actor.SUPPORTER);
        assertThat(supporter.status()).as("サポーターのチャンネル一覧は 200（一覧は絞り込み）").isEqualTo(200);
        assertThat(supporter.body()).as("メンバー行を残したサポーターの一覧に非公開チームのチャンネルを出さない")
                .doesNotContain("上限試練のチャンネル");
    }

    @Test
    @DisplayName("AC-0159-21 (b): チャンネル詳細はメンバー行を残したサポーターに部外者と同一応答（権限ありは 200）")
    void b_チャンネル詳細は部外者と同一応答() throws Exception {
        assertDeniedLikeOutsider(route("/api/v1/chat/channels/" + channelId), "上限試練のチャンネル");
    }

    @Test
    @DisplayName("AC-0159-21 (c): メッセージ本文の取得はメンバー行を残したサポーターに部外者と同一応答（権限ありは本文が返る）")
    void c_メッセージ本文は部外者と同一応答() throws Exception {
        assertDeniedLikeOutsider(route("/api/v1/chat/channels/" + channelId + "/messages"), MESSAGE_BODY);
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）ではメンバー行を持つサポーターの結果が本戦役前と同一")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }

    private void assertDeniedLikeOutsider(ScopeContentMatrixTable.Route route, String marker) throws Exception {
        for (Actor actor : List.of(Actor.ADMIN, Actor.MEMBER)) {
            Response allowed = perform(route, actor);
            assertThat(allowed.status()).as("権限あり %s は本戦役前どおり 200", actor).isEqualTo(200);
            assertThat(allowed.body()).as("権限あり %s には中身が返る", actor).contains(marker);
        }
        Response outsider = perform(route, Actor.OUTSIDER);
        assertThat(isRejection(outsider)).as("部外者は拒否: %s", outsider).isTrue();
        Response supporter = perform(route, Actor.SUPPORTER);
        assertThat(sameAsOutsider(supporter, outsider))
                .as("メンバー行を残したサポーターは部外者と同一応答: actual=%s outsider=%s", supporter, outsider).isTrue();
        assertThat(supporter.body()).as("サポーターには中身を返さない").doesNotContain(marker);
    }

    private static ScopeContentMatrixTable.Route route(String path) {
        return new ScopeContentMatrixTable.Route("adhoc", "GET", path, Map.of(), Map.of());
    }
}
