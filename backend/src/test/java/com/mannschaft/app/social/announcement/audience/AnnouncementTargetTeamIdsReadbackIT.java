package com.mannschaft.app.social.announcement.audience;

import com.mannschaft.app.social.announcement.AnnouncementFeedEntity;
import com.mannschaft.app.social.announcement.AnnouncementFeedRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261231-1134 AC-B0（前提の実測）: 「チームを選ぶ」の保存値を、素の SQL と {@code flush}・{@code clear} 後の
 * Entity で読み戻したときの文字列を記録する。
 *
 * <p>保存側（{@code AnnouncementBroadcastService}）は空白の無い {@code [1,3]} を書くが、MySQL の JSON 列は
 * 正規化して {@code [1, 3]}（カンマの後に空白）で返す。Hibernate は列を String で受けるので、
 * 読み戻した Entity の {@code getTargetTeamIds()} も空白入りになる。これが旧 Matcher の正規表現
 * {@code [\[,]3[,\]]} が2番目以降のチームを取りこぼす前提であることを、実 MySQL で固定する。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261231-1134 AC-B0 target_team_ids の読み戻しの実測")
class AnnouncementTargetTeamIdsReadbackIT extends AbstractAudienceDisplayIT {

    @Autowired
    private AnnouncementFeedRepository feedRepository;

    @BeforeEach
    void setUp() {
        setUpOrgX();
    }

    @Test
    @DisplayName("AC-B0: [t1,t3] 宛ての告知は、素の SQL でも flush・clear 後の Entity でも「[t1, t3]」（空白入り）で読み戻る")
    void b0_readbackOfTargetTeamIdsIsNormalizedWithSpace() throws Exception {
        long feedId = send(Map.of("targetTeamIds", List.of(t1.getSlug(), t3.getSlug())));
        flushAndClear();

        Object raw = em.createNativeQuery("SELECT target_team_ids FROM announcement_feeds WHERE id = :id")
                .setParameter("id", feedId).getSingleResult();
        Object rawAsChar = em.createNativeQuery(
                        "SELECT CAST(target_team_ids AS CHAR) FROM announcement_feeds WHERE id = :id")
                .setParameter("id", feedId).getSingleResult();
        Object columnType = em.createNativeQuery(
                        "SELECT DATA_TYPE FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() "
                                + "AND TABLE_NAME = 'announcement_feeds' AND COLUMN_NAME = 'target_team_ids'")
                .getSingleResult();
        Object version = em.createNativeQuery("SELECT VERSION()").getSingleResult();
        flushAndClear();
        AnnouncementFeedEntity reloaded = feedRepository.findById(feedId).orElseThrow();
        String entityValue = reloaded.getTargetTeamIds();

        String expected = "[" + t1.getId() + ", " + t3.getId() + "]";
        System.out.println("AC-B0 MEASURE mysql=" + version + " dataType=" + columnType
                + " t1=" + t1.getId() + " t3=" + t3.getId()
                + " raw=<" + raw + "> rawClass=" + (raw == null ? null : raw.getClass().getName())
                + " castChar=<" + rawAsChar + "> entity=<" + entityValue + ">");

        assertThat(String.valueOf(columnType)).as("列は JSON 型").isEqualToIgnoringCase("json");
        assertThat(String.valueOf(raw)).as("素の SQL の値").isEqualTo(expected);
        assertThat(String.valueOf(rawAsChar)).as("CAST AS CHAR の値").isEqualTo(expected);
        assertThat(entityValue).as("flush・clear 後の getTargetTeamIds()").isEqualTo(expected);
    }
}
