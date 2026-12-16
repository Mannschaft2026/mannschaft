package com.mannschaft.app.cms.publication;

import com.mannschaft.app.cms.repository.BlogMediaUploadRepository;
import com.mannschaft.app.cms.service.BlogMediaService;
import com.mannschaft.app.support.test.CommitSaboteurConfig;
import com.mannschaft.app.support.test.CommitSaboteurConfig.CommitSaboteur;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261207-0834 掲載申請の画像（固定・複製・容量・補償）の試練。軍議 AC の H（AC-48a〜55・79〜85・77）と AC-16b。
 *
 * <p>コミット直前の失敗は {@link CommitSaboteurConfig} で注入する。契約するイベント名:
 * 承認は {@code BlogPublicationApprovedEvent}、承認不要 ON の即掲載は {@code BlogPublicationAutoPublishedEvent}
 * （どちらも承認・即掲載のトランザクション内で publish される）。</p>
 */
@Import(CommitSaboteurConfig.class)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261207-0834 掲載申請の画像（試練）")
class BlogPublicationMediaIT extends BlogPublicationMediaSupport {

    private static final String APPROVED_EVENT = "BlogPublicationApprovedEvent";
    private static final String AUTO_PUBLISHED_EVENT = "BlogPublicationAutoPublishedEvent";

    @Autowired
    private CommitSaboteur saboteur;

    @Autowired
    private BlogMediaService blogMediaService;

    @Autowired
    private BlogMediaUploadRepository mediaRepository;

    @AfterEach
    void disarm() {
        saboteur.disarm();
    }

    private MvcResult approveSoccer(UUID id) throws Exception {
        return approve(c.bucho, id, approveBody(requestVersion(id), "MEMBERS_ONLY"));
    }

    private long copyIdOf(long postId) {
        return ((Number) liveTeamCopy(postId, c.soccer).get("id")).longValue();
    }

    /** 2 枚目の複製で R2 が落ちるようにする。 */
    private void failSecondCopy() {
        AtomicInteger calls = new AtomicInteger();
        willAnswer(inv -> {
            if (calls.incrementAndGet() == 2) {
                throw new IllegalStateException("R2 の複製に失敗（2 枚目）");
            }
            objects.put(inv.getArgument(1), SIZE);
            return null;
        }).given(r2StorageService).copyObject(anyString(), anyString());
    }

    private List<String> copiedKeysOnR2() {
        return objects.keySet().stream().filter(k -> k.startsWith("blog/TEAM/" + c.soccer + "/")).toList();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 申請時の固定
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("申請時の固定")
    class Pin {

        @Test
        @DisplayName("AC-48a: 本文とカバーが参照する適格な個人画像だけを固定する。記事に紐づく画像と山田さんの未紐付けのカバー画像が対象で、同じキーを本文とカバーで使っても 1 行")
        void ac48a_適格な画像だけを固定() throws Exception {
            String body1 = uploadPersonal(c.yamada);
            String shared = uploadPersonal(c.yamada);
            long postId = createPersonal(c.yamada, img(body1) + "\n" + img(shared), shared);
            UUID id = applyToSoccer(postId);
            assertThat(pinnedKeys(id)).containsExactlyInAnyOrder(body1, shared);

            String loneCover = uploadPersonal(c.yamada);
            long coverOnly = createPersonal(c.yamada, "画像なし", loneCover);
            UUID coverReq = applyToSoccer(coverOnly);
            assertThat(pinnedKeys(coverReq)).containsExactly(loneCover);
        }

        @Test
        @DisplayName("AC-79: カバー画像だけの記事は固定 1 行で申請でき、承認でカバーが掲載先へ複製され新しいキーで署名 URL になる。カバーが NULL なら固定 0 行で承認できる")
        void ac79_カバーだけ() throws Exception {
            String cover = uploadPersonal(c.yamada);
            long postId = createPersonal(c.yamada, "本文に画像なし", cover);
            UUID id = applyToSoccer(postId);
            assertThat(pinnedKeys(id)).containsExactly(cover);
            assertThat(outcome(approveSoccer(id))).isEqualTo("200");
            String copyCover = String.valueOf(liveTeamCopy(postId, c.soccer).get("cover_image_url"));
            assertThat(copyCover).startsWith("blog/TEAM/" + c.soccer + "/").isNotEqualTo(cover);
            MvcResult view = send(get("/api/v1/blog/posts/{slug}", liveTeamCopy(postId, c.soccer).get("slug"))
                    .param("teamId", c.soccer.toString()), c.sato, null);
            assertThat(view.getResponse().getContentAsString()).contains("https://signed.invalid/" + copyCover);

            long plain = createPersonal(c.yamada, "画像なし", null);
            UUID plainReq = applyToSoccer(plain);
            assertThat(pinnedKeys(plainReq)).isEmpty();
            assertThat(outcome(approveSoccer(plainReq))).isEqualTo("200");
        }

        @Test
        @DisplayName("AC-79: 同じキーを本文とカバーで共用すると、固定・複製・容量加算はどれも 1 回")
        void ac79_共用は1回() throws Exception {
            String shared = uploadPersonal(c.yamada);
            long postId = createPersonal(c.yamada, img(shared), shared);
            UUID id = applyToSoccer(postId);
            assertThat(pinnedKeys(id)).hasSize(1);
            long before = teamUsed(c.soccer);
            assertThat(outcome(approveSoccer(id))).isEqualTo("200");
            assertThat(mediaOf(copyIdOf(postId))).hasSize(1);
            assertThat(teamUsed(c.soccer) - before).isEqualTo(SIZE);
        }

        @Test
        @DisplayName("AC-80: 個人記事の作成・更新で本文に無いカバー画像も記事に紐付く。紐付けられないカバー（他人の画像・他スコープ・台帳に無い）は拒否せず紐付けもしない")
        void ac80_カバーの紐付け() throws Exception {
            String cover = uploadPersonal(c.yamada);
            long postId = createPersonal(c.yamada, "本文", cover);
            assertThat(mediaOf(postId)).extracting(m -> m.get("s3_key")).containsExactly(cover);

            String others = uploadPersonal(c.sato);
            String teamKey = upload(c.bucho, "TEAM", c.soccer);
            for (String bad : List.of(others, teamKey, "blog/PERSONAL/" + c.yamada + "/missing.png")) {
                long p = createPersonal(c.yamada, "本文", bad);
                assertThat(mediaOf(p)).as(bad).isEmpty();
            }
            String updated = uploadPersonal(c.yamada);
            assertThat(outcome(send(put(MY_POSTS + "/{id}", postId), c.yamada, Map.of("title", "更新", "body", "本文",
                    "coverImageUrl", updated, "version", ((Number) postRow(postId).get("version")).intValue()))))
                    .isEqualTo("200");
            assertThat(mediaOf(postId)).extracting(m -> m.get("s3_key")).contains(updated);
        }

        @Test
        @DisplayName("AC-50a: 他人の画像・他スコープの画像・台帳に無いキー・山田さんの別の記事の画像は、本文に手書きされていても固定も複製もしない（写しの本文に残っても署名されない）")
        void ac50a_不適格なキー() throws Exception {
            String others = uploadPersonal(c.sato);
            String teamKey = upload(c.bucho, "TEAM", c.soccer);
            String missing = "blog/PERSONAL/" + c.yamada + "/" + UUID.randomUUID() + ".png";
            String otherPostKey = uploadPersonal(c.yamada);
            createPersonal(c.yamada, img(otherPostKey), null);
            // 作成 API は本文の不適格なキーを拒むので、手書きされた状態は作成後に本文を直接書き換えて作る
            long postId = createPersonal(c.yamada, "本文", null);
            jdbc.update("UPDATE blog_posts SET body = ? WHERE id = ?", String.join("\n", img(others), img(teamKey),
                    img(missing), img(otherPostKey)), postId);
            UUID id = applyToSoccer(postId);
            assertThat(pinnedKeys(id)).isEmpty();
            assertThat(outcome(approveSoccer(id))).isEqualTo("200");
            assertThat(mediaOf(copyIdOf(postId))).isEmpty();
            MvcResult view = send(get("/api/v1/blog/posts/{slug}", liveTeamCopy(postId, c.soccer).get("slug"))
                    .param("teamId", c.soccer.toString()), c.sato, null);
            assertThat(view.getResponse().getContentAsString()).doesNotContain("https://signed.invalid/" + others)
                    .doesNotContain("https://signed.invalid/" + otherPostKey);
        }

        @Test
        @DisplayName("AC-50b: UPLOADING・ACL が PENDING・失効・親不一致・binding 不一致の画像は固定も複製もしない")
        void ac50b_使えない画像() throws Exception {
            String uploading = uploadIncomplete(c.yamada);
            String expired = uploadPersonal(c.yamada);
            String parentMismatch = uploadPersonal(c.yamada);
            String bindingMismatch = uploadPersonal(c.yamada);
            long postId = createPersonal(c.yamada, String.join("\n", img(expired), img(parentMismatch),
                    img(bindingMismatch)), null);
            // UPLOADING のキーは作成 API が拒むので、作成後に本文へ足す
            jdbc.update("UPDATE blog_posts SET body = CONCAT(body, '\n', ?) WHERE id = ?", img(uploading), postId);
            jdbc.update("UPDATE storage_acls SET status = 'EXPIRED' WHERE file_key = ?", expired);
            jdbc.update("UPDATE storage_acls SET parent_content_reference_key = 'other' WHERE file_key = ?",
                    parentMismatch);
            jdbc.update("UPDATE storage_acls SET attachment_binding_key = 'other' WHERE file_key = ?", bindingMismatch);
            UUID id = applyToSoccer(postId);
            assertThat(pinnedKeys(id)).isEmpty();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 孤立掃除と固定
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("孤立掃除と固定")
    class Orphan {

        @Test
        @DisplayName("AC-48b・AC-48c: 申請後に本文から画像を外しても、固定中のキーは孤立掃除で消えない（選定・claim の両方で除外）")
        void ac48b_48c_固定中は消えない() throws Exception {
            String key = uploadPersonal(c.yamada);
            long postId = createPersonal(c.yamada, img(key), null);
            UUID id = applyToSoccer(postId);
            assertThat(pinnedKeys(id)).containsExactly(key);
            ageAsOrphan(key);
            blogMediaService.cleanupOrphanMedia();
            assertThat(mediaRowExists(key)).isTrue();
        }

        @Test
        @DisplayName("AC-48c: 個人記事の削除が確定すると連動で固定行が消え、以後は通常の孤立判定に従う")
        void ac48c_削除後は通常の孤立判定() throws Exception {
            String key = uploadPersonal(c.yamada);
            long postId = createPersonal(c.yamada, img(key), null);
            UUID id = applyToSoccer(postId);
            assertThat(outcome(send(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                    .delete(MY_POSTS + "/{id}", postId), c.yamada, null))).startsWith("20");
            assertThat(pinnedKeys(id)).isEmpty();
            ageAsOrphan(key);
            blogMediaService.cleanupOrphanMedia();
            assertThat(mediaRowExists(key)).isFalse();
        }

        @Test
        @DisplayName("AC-85: 同じキーを参照するサッカー部宛てと協会宛ての PENDING があるとき、一方の取消で他方の固定行は消えず孤立掃除も消さない。最後の固定が外れて初めて孤立判定に戻る")
        void ac85_複数の固定() throws Exception {
            String key = uploadPersonal(c.yamada);
            long postId = createPersonal(c.yamada, img(key), null);
            UUID soccer = applyToSoccer(postId);
            MvcResult r = apply(c.yamada, postId, toOrg(c.association, "MEMBERS_ONLY"));
            assertThat(outcome(r)).isEqualTo("201");
            UUID assoc = requestIdOf(r);
            assertThat(outcome(cancel(c.yamada, soccer))).isEqualTo("204");
            assertThat(pinnedKeys(soccer)).isEmpty();
            assertThat(pinnedKeys(assoc)).containsExactly(key);
            ageAsOrphan(key);
            blogMediaService.cleanupOrphanMedia();
            assertThat(mediaRowExists(key)).isTrue();

            assertThat(outcome(reject(c.kaicho, assoc, rejectBody(1, "不可")))).isEqualTo("200");
            assertThat(pinnedKeys(assoc)).isEmpty();
            ageAsOrphan(key);
            blogMediaService.cleanupOrphanMedia();
            assertThat(mediaRowExists(key)).isFalse();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 承認の複製と容量
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("承認の複製と容量")
    class Copying {

        @Test
        @DisplayName("AC-49・AC-53: 承認で固定中の画像を blog/TEAM/{サッカー部}/ へ複製し、写しの本文は新しいキーに書き換わり台帳に写しの blog_post_id で登録、容量は 1 枚 1 回加算、個人側は不変。複製が済むと固定行は消える")
        void ac49_ac53_複製() throws Exception {
            String key1 = uploadPersonal(c.yamada);
            String key2 = uploadPersonal(c.yamada);
            long postId = createPersonal(c.yamada, img(key1) + "\n" + img(key2), null);
            UUID id = applyToSoccer(postId);
            List<Map<String, Object>> personalBefore = mediaOf(postId);
            long before = teamUsed(c.soccer);

            assertThat(outcome(approveSoccer(id))).isEqualTo("200");

            long copyId = copyIdOf(postId);
            List<Map<String, Object>> copied = mediaOf(copyId);
            assertThat(copied).hasSize(2);
            String copyBody = String.valueOf(postRow(copyId).get("body"));
            for (Map<String, Object> m : copied) {
                String k = String.valueOf(m.get("s3_key"));
                assertThat(k).startsWith("blog/TEAM/" + c.soccer + "/");
                assertThat(copyBody).contains(k);
            }
            assertThat(copyBody).doesNotContain(key1).doesNotContain(key2);
            assertThat(teamUsed(c.soccer) - before).isEqualTo(2 * SIZE);
            assertThat(mediaOf(postId)).isEqualTo(personalBefore);
            assertThat(pinnedKeys(id)).as("AC-53 複製済みで固定は外れる").isEmpty();
            MvcResult view = send(get("/api/v1/blog/posts/{slug}", postRow(copyId).get("slug"))
                    .param("teamId", c.soccer.toString()), c.sato, null);
            assertThat(view.getResponse().getContentAsString())
                    .contains("https://signed.invalid/" + copied.get(0).get("s3_key"));
        }

        @Test
        @DisplayName("AC-50c: 固定した後に複製元の ACL が失効すると承認は失敗し、申請は PENDING・固定行も残り、写し・複製物・容量は残らない")
        void ac50c_固定後に失効() throws Exception {
            String key = uploadPersonal(c.yamada);
            long postId = createPersonal(c.yamada, img(key), null);
            UUID id = applyToSoccer(postId);
            jdbc.update("UPDATE storage_acls SET status = 'EXPIRED' WHERE file_key = ?", key);
            long before = teamUsed(c.soccer);
            assertThat(outcome(approveSoccer(id))).startsWith("4");
            assertThat(requestStatus(id)).isEqualTo("PENDING");
            assertThat(pinnedKeys(id)).containsExactly(key);
            assertThat(liveCopies(postId)).isEmpty();
            assertThat(copiedKeysOnR2()).isEmpty();
            assertThat(teamUsed(c.soccer)).isEqualTo(before);
        }

        @Test
        @DisplayName("AC-51: 掲載先の容量が足りないと承認は 409 STORAGE_QUOTA_001。申請は PENDING・写しなし・複製物は補償削除・容量不変")
        void ac51_容量不足() throws Exception {
            String key = uploadPersonal(c.yamada);
            long postId = createPersonal(c.yamada, img(key), null);
            UUID id = applyToSoccer(postId);
            teamPlan(c.soccer, SIZE - 1, null, null, 0);
            assertThat(outcome(approveSoccer(id))).isEqualTo("409 STORAGE_QUOTA_001");
            assertThat(requestStatus(id)).isEqualTo("PENDING");
            assertThat(liveCopies(postId)).isEmpty();
            assertThat(copiedKeysOnR2()).isEmpty();
            assertThat(teamUsed(c.soccer)).isZero();
        }

        @ParameterizedTest(name = "AC-81: 基本={0} 上限={1} 超過単価={2} 使用量={3} → {4}")
        @CsvSource({
                "4096, , , 3072, 200",
                "4096, , , 3073, 409 STORAGE_QUOTA_001",
                "2048, 8192, 1.00, 4096, 200",
                "2048, 8192, 1.00, 7168, 200",
                "2048, 8192, 1.00, 7169, 409 STORAGE_QUOTA_001"
        })
        @DisplayName("AC-81: 容量の境界（超過課金なしはハード上限ちょうどで成功・1 バイト超で 409、ありは最大容量以内で成功・1 バイト超で 409）")
        void ac81_容量の境界(long included, Long max, BigDecimal extra, long used, String expected) throws Exception {
            String key = uploadPersonal(c.yamada);
            long postId = createPersonal(c.yamada, img(key), null);
            UUID id = applyToSoccer(postId);
            teamPlan(c.soccer, included, max, extra, used);
            assertThat(outcome(approveSoccer(id))).isEqualTo(expected);
        }

        @Test
        @DisplayName("AC-82: 単独なら入るが合計では上限を超える 2 件の承認を並行で送ると 1 件だけ成功し、もう 1 件は 409 STORAGE_QUOTA_001。確定後の used_bytes は上限以下")
        void ac82_容量の並行() throws Exception {
            String k1 = uploadPersonal(c.yamada);
            String k2 = uploadPersonal(c.yamada);
            long p1 = createPersonal(c.yamada, img(k1), null);
            long p2 = createPersonal(c.yamada, img(k2), null);
            UUID r1 = applyToSoccer(p1);
            UUID r2Req = applyToSoccer(p2);
            teamPlan(c.soccer, SIZE + SIZE / 2, null, null, 0);
            CountDownLatch go = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                List<Future<String>> fs = new ArrayList<>();
                for (UUID id : List.of(r1, r2Req)) {
                    fs.add(pool.submit(() -> {
                        go.await();
                        return outcome(approve(c.bucho, id, approveBody(1, "MEMBERS_ONLY")));
                    }));
                }
                go.countDown();
                List<String> results = new ArrayList<>();
                for (Future<String> f : fs) {
                    results.add(f.get(30, TimeUnit.SECONDS));
                }
                assertThat(results).containsExactlyInAnyOrder("200", "409 STORAGE_QUOTA_001");
            } finally {
                pool.shutdownNow();
            }
            assertThat(teamUsed(c.soccer)).isLessThanOrEqualTo(SIZE + SIZE / 2);
        }

        @Test
        @DisplayName("AC-52: R2 の複製が 2 枚目で失敗すると承認全体がロールバックし、申請は PENDING・写しなし・1 枚目の複製物は補償削除される")
        void ac52_複製の途中失敗() throws Exception {
            String k1 = uploadPersonal(c.yamada);
            String k2 = uploadPersonal(c.yamada);
            long postId = createPersonal(c.yamada, img(k1) + "\n" + img(k2), null);
            UUID id = applyToSoccer(postId);
            long before = teamUsed(c.soccer);
            failSecondCopy();
            assertThat(outcome(approveSoccer(id))).isNotEqualTo("200");
            assertThat(requestStatus(id)).isEqualTo("PENDING");
            assertThat(liveCopies(postId)).isEmpty();
            assertThat(teamUsed(c.soccer)).isEqualTo(before);
            assertThat(copiedKeysOnR2()).as("補償削除").isEmpty();
            verify(r2StorageService, atLeastOnce()).delete(anyString());
        }

        @Test
        @DisplayName("AC-83: 複製が済んだ後コミットの直前で失敗させても、複製物は補償削除され、申請・写し・容量は元のまま")
        void ac83_コミット直前の失敗() throws Exception {
            String key = uploadPersonal(c.yamada);
            long postId = createPersonal(c.yamada, img(key), null);
            UUID id = applyToSoccer(postId);
            long before = teamUsed(c.soccer);
            saboteur.arm(APPROVED_EVENT);
            assertThat(outcome(approveSoccer(id))).isNotEqualTo("200");
            assertThat(saboteur.tripped()).as("注入点に到達").isPositive();
            assertThat(requestStatus(id)).isEqualTo("PENDING");
            assertThat(liveCopies(postId)).isEmpty();
            assertThat(teamUsed(c.soccer)).isEqualTo(before);
            assertThat(copiedKeysOnR2()).isEmpty();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 再申請と取り下げの画像
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("再申請と取り下げの画像")
    class Reapply {

        private long publishFirstVersion(String key) throws Exception {
            long postId = createPersonal(c.yamada, img(key), null);
            UUID first = applyToSoccer(postId);
            assertThat(outcome(approveSoccer(first))).isEqualTo("200");
            return postId;
        }

        @Test
        @DisplayName("AC-54: 再申請の承認で、新しい本文に無い旧版の複製キーは写しから紐付けが外れ、孤立掃除で回収されて容量が 1 回だけ戻る")
        void ac54_旧版の画像の回収() throws Exception {
            String oldKey = uploadPersonal(c.yamada);
            long postId = publishFirstVersion(oldKey);
            long copyId = copyIdOf(postId);
            String oldCopied = String.valueOf(mediaOf(copyId).get(0).get("s3_key"));
            String newKey = uploadPersonal(c.yamada);
            jdbc.update("UPDATE blog_posts SET body = ? WHERE id = ?", img(newKey), postId);
            jdbc.update("UPDATE blog_media_uploads SET blog_post_id = ? WHERE s3_key = ?", postId, newKey);
            UUID second = applyToSoccer(postId);
            assertThat(outcome(approveSoccer(second))).isEqualTo("200");
            assertThat(mediaOf(copyId)).extracting(m -> m.get("s3_key")).doesNotContain(oldCopied);
            long before = teamUsed(c.soccer);
            ageAsOrphan(oldCopied);
            blogMediaService.cleanupOrphanMedia();
            blogMediaService.cleanupOrphanMedia();
            assertThat(mediaRowExists(oldCopied)).isFalse();
            assertThat(before - teamUsed(c.soccer)).isEqualTo(SIZE);
        }

        @Test
        @DisplayName("AC-84: 再申請の承認が失敗（容量超過・2 枚目の複製失敗・コミット失敗）しても旧版の写しはすべて不変で画像の紐付けも残り、新版の複製物だけが補償削除される。再申請を却下しても旧版の掲載は続く")
        void ac84_再申請の失敗() throws Exception {
            String oldKey = uploadPersonal(c.yamada);
            long postId = publishFirstVersion(oldKey);
            long copyId = copyIdOf(postId);
            Map<String, Object> copyBefore = postRow(copyId);
            List<Map<String, Object>> mediaBefore = mediaOf(copyId);
            List<String> r2Before = copiedKeysOnR2();

            String k1 = uploadPersonal(c.yamada);
            String k2 = uploadPersonal(c.yamada);
            jdbc.update("UPDATE blog_posts SET body = ? WHERE id = ?", img(k1) + "\n" + img(k2), postId);
            jdbc.update("UPDATE blog_media_uploads SET blog_post_id = ? WHERE s3_key IN (?, ?)", postId, k1, k2);

            UUID quota = applyToSoccer(postId);
            teamPlan(c.soccer, teamUsed(c.soccer) + SIZE, null, null, teamUsed(c.soccer));
            assertThat(outcome(approveSoccer(quota))).isEqualTo("409 STORAGE_QUOTA_001");
            assertThat(outcome(cancel(c.yamada, quota))).isEqualTo("204");
            teamPlan(c.soccer, 1_000_000L, null, null, 0);

            UUID r2Fail = applyToSoccer(postId);
            failSecondCopy();
            assertThat(outcome(approveSoccer(r2Fail))).isNotEqualTo("200");
            stubR2();

            saboteur.arm(APPROVED_EVENT);
            assertThat(outcome(approveSoccer(r2Fail))).isNotEqualTo("200");
            saboteur.disarm();

            assertThat(postRow(copyId)).isEqualTo(copyBefore);
            assertThat(mediaOf(copyId)).isEqualTo(mediaBefore);
            assertThat(copiedKeysOnR2()).containsExactlyInAnyOrderElementsOf(r2Before);

            assertThat(outcome(reject(c.bucho, r2Fail, rejectBody(requestVersion(r2Fail), "不可")))).isEqualTo("200");
            assertThat(postRow(copyId)).isEqualTo(copyBefore);
        }

        @Test
        @DisplayName("AC-77: 手動の取り下げで写しの複製画像の紐付けが外れ、孤立掃除で回収されて掲載先の容量が 1 回だけ減る")
        void ac77_取り下げの回収() throws Exception {
            String key = uploadPersonal(c.yamada);
            long postId = publishFirstVersion(key);
            long copyId = copyIdOf(postId);
            String copied = String.valueOf(mediaOf(copyId).get(0).get("s3_key"));
            assertThat(outcome(withdraw(c.bucho, copyId))).isEqualTo("204");
            assertThat(mediaOf(copyId)).isEmpty();
            long before = teamUsed(c.soccer);
            ageAsOrphan(copied);
            blogMediaService.cleanupOrphanMedia();
            blogMediaService.cleanupOrphanMedia();
            assertThat(mediaRowExists(copied)).isFalse();
            assertThat(before - teamUsed(c.soccer)).isEqualTo(SIZE);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 承認不要 ON の失敗
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("承認不要 ON の失敗")
    class AutoApproveFailure {

        private void assertNothingLeft(long postId) {
            assertThat(requestsOf(postId)).isEmpty();
            assertThat(liveCopies(postId)).isEmpty();
            assertThat(copiedKeysOnR2()).isEmpty();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM blog_post_publication_request_media m "
                    + "JOIN blog_post_publication_requests r ON r.id = m.publication_request_id "
                    + "WHERE r.source_post_id = ?", Long.class, postId)).isZero();
        }

        @Test
        @DisplayName("AC-55: 承認不要 ON の申請で容量不足・R2 の途中失敗・コミット失敗のどれでも申請全体がエラーになり、申請行・写し・複製物・容量・固定行は残らず通知は 0 件")
        void ac55_即掲載の失敗() throws Exception {
            setAutoApprove(c.soccer, null, true);
            String k1 = uploadPersonal(c.yamada);
            String k2 = uploadPersonal(c.yamada);
            long postId = createPersonal(c.yamada, img(k1) + "\n" + img(k2), null);

            teamPlan(c.soccer, SIZE, null, null, 0);
            assertThat(outcome(apply(c.yamada, postId, toTeam(c.soccer, "MEMBERS_ONLY"))))
                    .isEqualTo("409 STORAGE_QUOTA_001");
            assertNothingLeft(postId);
            assertThat(teamUsed(c.soccer)).isZero();

            teamPlan(c.soccer, 1_000_000L, null, null, 0);
            failSecondCopy();
            assertThat(outcome(apply(c.yamada, postId, toTeam(c.soccer, "MEMBERS_ONLY")))).isNotEqualTo("201");
            assertNothingLeft(postId);
            stubR2();

            saboteur.arm(AUTO_PUBLISHED_EVENT);
            assertThat(outcome(apply(c.yamada, postId, toTeam(c.soccer, "MEMBERS_ONLY")))).isNotEqualTo("201");
            assertThat(saboteur.tripped()).isPositive();
            assertNothingLeft(postId);
            assertThat(teamUsed(c.soccer)).isZero();
            Thread.sleep(500);
            assertThat(notificationCount(c.bucho, NOTIF_AUTO_PUBLISHED)).isZero();
        }

        @Test
        @DisplayName("AC-16b: 即掲載で写しの保存を失敗させる（コミット直前に例外を注入）と、申請はエラーで申請行・写し・固定行は残らず通知 0 件")
        void ac16b_写しの保存失敗() throws Exception {
            setAutoApprove(c.soccer, null, true);
            String key = uploadPersonal(c.yamada);
            long postId = createPersonal(c.yamada, img(key), null);
            saboteur.arm(AUTO_PUBLISHED_EVENT);
            assertThat(outcome(apply(c.yamada, postId, toTeam(c.soccer, "MEMBERS_ONLY")))).isNotEqualTo("201");
            assertThat(saboteur.tripped()).isPositive();
            assertNothingLeft(postId);
            Thread.sleep(500);
            assertThat(notificationCount(c.bucho, NOTIF_AUTO_PUBLISHED)).isZero();
            assertThat(notificationCount(c.deputyA, NOTIF_AUTO_PUBLISHED)).isZero();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 検分対応（容量の契約の初回作成・固定と孤立掃除の競合）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("検分対応")
    class ReviewFindings {

        @Test
        @DisplayName("AC-51a: 掲載先にまだ容量の契約が無くても、画像付きの承認は既定プランの契約を作って 200 になり、使用量は 1 枚分（契約の作成が外側のロック待ちで止まらない。検分 P1）")
        void ac51a_契約の無い掲載先への初回の複製() throws Exception {
            Long createdPlan = null;
            Long existingDefault = jdbc.queryForObject("SELECT COUNT(*) FROM storage_plans WHERE scope_level = 'TEAM' "
                    + "AND is_default = TRUE AND deleted_at IS NULL", Long.class);
            if (existingDefault == 0L) {
                // 試験 DB には既定プランが無いので、この試練の間だけ TEAM の既定プランを置く（終わったら消す）
                createdPlan = inTx(() -> {
                    com.mannschaft.app.common.storage.quota.entity.StoragePlanEntity plan =
                            com.mannschaft.app.common.storage.quota.entity.StoragePlanEntity.builder()
                                    .name("試練 既定 " + UUID.randomUUID()).scopeLevel("TEAM")
                                    .includedBytes(1_000_000_000L).maxBytes(null).priceMonthly(BigDecimal.ZERO)
                                    .pricePerExtraGb(null).isDefault(true).sortOrder((short) 99).build();
                    em.persist(plan);
                    em.flush();
                    return plan.getId();
                });
            }
            try {
                jdbc.update("DELETE FROM storage_subscriptions WHERE scope_type = 'TEAM' AND scope_id = ?", c.soccer);
                String key = uploadPersonal(c.yamada);
                long postId = createPersonal(c.yamada, img(key), null);
                UUID id = applyToSoccer(postId);

                assertThat(outcome(approveSoccer(id))).isEqualTo("200");
                assertThat(liveCopies(postId)).hasSize(1);
                assertThat(teamUsed(c.soccer)).isEqualTo(SIZE);
            } finally {
                jdbc.update("DELETE FROM storage_subscriptions WHERE scope_type = 'TEAM' AND scope_id = ?", c.soccer);
                if (createdPlan != null) {
                    jdbc.update("DELETE FROM storage_plans WHERE id = ?", createdPlan);
                }
            }
        }

        @Test
        @DisplayName("AC-48d: 孤立掃除が未紐付けのカバーの行を消している最中（未コミット）に申請が来ても、消えたキーを固定しない（固定は台帳の行をロックしてから判定する。検分 P2）")
        void ac48d_固定と孤立掃除の競合() throws Exception {
            String cover = uploadPersonal(c.yamada);
            long postId = createPersonal(c.yamada, "本文", cover);
            ageAsOrphan(cover);
            long mediaId = jdbc.queryForObject("SELECT id FROM blog_media_uploads WHERE s3_key = ?", Long.class, cover);

            CountDownLatch deleted = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<Integer> cleanup = pool.submit(() -> transactionTemplate.execute(status -> {
                    int n = mediaRepository.deleteOrphanById(mediaId);
                    deleted.countDown();
                    try {
                        release.await(30, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return n;
                }));
                assertThat(deleted.await(10, TimeUnit.SECONDS)).isTrue();
                Future<MvcResult> applied = pool.submit(() -> apply(c.yamada, postId, toTeam(c.soccer, "MEMBERS_ONLY")));
                Thread.sleep(1000);
                release.countDown();
                assertThat(cleanup.get(30, TimeUnit.SECONDS)).as("孤立掃除は先に行を確保している").isEqualTo(1);
                MvcResult result = applied.get(30, TimeUnit.SECONDS);
                assertThat(outcome(result)).isEqualTo("201");
                assertThat(mediaRowExists(cover)).isFalse();
                assertThat(pinnedKeys(requestIdOf(result))).as("消えた画像のキーは固定しない").isEmpty();
            } finally {
                release.countDown();
                pool.shutdownNow();
            }
        }
    }
}
