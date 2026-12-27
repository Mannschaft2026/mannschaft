import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * CMP-261108-1103: Spring テストコンテキスト構成を考慮した shard 割り当て。
 *
 * AC-1 対応表が無い（EMPTY）ときは従来のクラス単位 LPT と完全に同じ割り当てになる。
 * AC-2 同じ構成キーの小さなグループはちょうど 1 つの shard に載る。
 * AC-3 1 shard の目安の [ShardAssignment.GROUP_CHUNK_FRACTION] を超える大きな構成は複数 shard に分けて配る。
 * AC-4 全クラスがちょうど 1 つの shard に入り、列挙順に依存しない（決定的）。
 * AC-5 予測秒は「正味（重み − 観測した読み込み秒）＋ shard に載った構成ごとの読み込み 1 回」。
 * AC-6 対応表の不正な値（構成キーの形式・負値・NaN・未知の行・cost 欠落）は読み込み時に拒否する。
 * AC-7 実データ（リポジトリの重み表・対応表）で、(shard, 構成) の組が従来より減り、予測 max/avg 比が番人の上限内で、
 *      shard 別クラス数が極端に偏らない（正味 0 秒のクラスが 1 shard に積み上がらない）。
 */
class ShardContextGroupsTest {

    private val keyA = "aaaaaaaaaaaa"
    private val keyB = "bbbbbbbbbbbb"
    private val keyBig = "cccccccccccc"

    private fun groups(classKey: Map<String, String>, load: Map<String, Double> = emptyMap(), cost: Map<String, Double>) =
        ShardAssignment.ContextGroups(classKey, load, cost)

    @Test
    fun `全クラスで読み込みを実測した構成は各読み込みを数えて分散する`() {
        val classes = (1..8).map { "x.A$it" }
        val g = ShardAssignment.ContextGroups(classes.associateWith { keyA }, classes.associateWith { 50.0 }, mapOf(keyA to 50.0), singleRun = true)
        val weights = classes.associateWith { 55.0 }
        val assignment = ShardAssignment.assignShards(classes, weights, 4, g)
        assertEquals(4, assignment.values.toSet().size)
        val totals = ShardAssignment.predictedShardSeconds(assignment, weights, 4, g)
        totals.forEach { assertEquals(110.0 + 2 * ShardAssignment.PER_CLASS_OVERHEAD_SECONDS, it, 1e-9) }
        assertEquals(assignment, ShardAssignment.assignShards(classes.reversed(), weights, 4, g))
    }

    @Test
    fun `一部しか読み込みを実測していない構成は実行集合が減っても共有する`() {
        val all = listOf("x.A", "x.B", "x.C")
        val g = ShardAssignment.ContextGroups(all.associateWith { keyA }, mapOf("x.A" to 50.0, "x.B" to 50.0), mapOf(keyA to 50.0), singleRun = true)
        val assignment = mapOf("x.A" to 0, "x.B" to 0)
        val totals = ShardAssignment.predictedShardSeconds(assignment, all.associateWith { 55.0 }, 2, g)
        assertEquals(60.0 + 2 * ShardAssignment.PER_CLASS_OVERHEAD_SECONDS, totals[0], 1e-9)
    }

    @Test
    fun `複数 run の読み込み記録は同一 run の全件読み込みとみなさない`(@TempDir dir: File) {
        val file = File(dir, "groups.properties")
        val body = "class.x.A=$keyA\nclass.x.B=$keyA\nclass.x.C=$keyA\nload.x.A=50\nload.x.B=50\nload.x.C=50\ncost.$keyA=50\n"
        file.writeText("# run=1\n# run=2\n$body")
        val multi = ShardAssignment.loadContextGroups(file)
        val totals = ShardAssignment.predictedShardSeconds(mapOf("x.A" to 0, "x.B" to 0), mapOf("x.A" to 55.0, "x.B" to 55.0), 2, multi)
        assertEquals(60.0 + 2 * ShardAssignment.PER_CLASS_OVERHEAD_SECONDS, totals[0], 1e-9)
        file.writeText("# run=1\n$body")
        val single = ShardAssignment.loadContextGroups(file)
        assertEquals(110.0 + 2 * ShardAssignment.PER_CLASS_OVERHEAD_SECONDS,
            ShardAssignment.predictedShardSeconds(mapOf("x.A" to 0, "x.B" to 0), mapOf("x.A" to 55.0, "x.B" to 55.0), 2, single)[0], 1e-9)
    }

    @Test
    fun `二並列で初回読み込みし得る二クラス構成は共有する`() {
        val g = ShardAssignment.ContextGroups(mapOf("x.A" to keyA, "x.B" to keyA), mapOf("x.A" to 50.0, "x.B" to 50.0), mapOf(keyA to 50.0), singleRun = true)
        val totals = ShardAssignment.predictedShardSeconds(mapOf("x.A" to 0, "x.B" to 0), mapOf("x.A" to 55.0, "x.B" to 55.0), 2, g)
        assertEquals(60.0 + 2 * ShardAssignment.PER_CLASS_OVERHEAD_SECONDS, totals[0], 1e-9)
    }

    @Test
    fun `AC-1 対応表が空なら従来のクラス単位 LPT と同じ割り当て`() {
        val classes = (1..40).map { "com.example.C%02d".format(it) }
        val weights = classes.mapIndexed { i, c -> c to (i * 7 % 13 + 1).toDouble() }.toMap()
        assertEquals(
            ShardAssignment.assignShards(classes, weights, 4),
            ShardAssignment.assignShards(classes, weights, 4, ShardAssignment.ContextGroups.EMPTY)
        )
    }

    @Test
    fun `AC-2 同じ構成の小さなグループは 1 shard に載る`() {
        val aMembers = (1..4).map { "com.example.a.A$it" }
        val bMembers = (1..4).map { "com.example.b.B$it" }
        val solos = (1..8).map { "com.example.s.S$it" }
        val all = aMembers + bMembers + solos
        // 構成のグループ（各 40 秒）が 1 shard の目安（約 100 秒）の半分以下に収まる重み。
        val weights = aMembers.associateWith { 10.0 } + bMembers.associateWith { 10.0 } + solos.associateWith { 40.0 }
        val g = groups(
            classKey = aMembers.associateWith { keyA } + bMembers.associateWith { keyB },
            cost = mapOf(keyA to 5.0, keyB to 5.0)
        )

        val assignment = ShardAssignment.assignShards(all, weights, 4, g)

        assertEquals(1, aMembers.map { assignment.getValue(it) }.toSet().size, "構成 A は 1 shard: $assignment")
        assertEquals(1, bMembers.map { assignment.getValue(it) }.toSet().size, "構成 B は 1 shard: $assignment")
        // 従来経路では散っていたことも確かめる（この入力が「寄せる」ことを検査できている前提の確認）
        val legacy = ShardAssignment.assignShards(all, weights, 4)
        assertTrue(aMembers.map { legacy.getValue(it) }.toSet().size > 1, "従来経路では A が散る: $legacy")
    }

    @Test
    fun `AC-3 大きな構成は複数 shard に分けて配る`() {
        val big = (1..80).map { "com.example.big.Big%02d".format(it) }
        val solos = (1..8).map { "com.example.s.S$it" }
        val all = big + solos
        val weights = all.associateWith { 10.0 }
        val g = groups(classKey = big.associateWith { keyBig }, cost = mapOf(keyBig to 60.0))

        val assignment = ShardAssignment.assignShards(all, weights, 4, g)

        val shardsOfBig = big.map { assignment.getValue(it) }.toSet()
        assertTrue(shardsOfBig.size >= 2, "大きな構成は複数 shard に分かれる: $shardsOfBig")
        val totals = ShardAssignment.predictedShardSeconds(assignment, weights, 4, g)
        val ratio = totals.max() / (totals.sum() / 4)
        assertTrue(ratio <= ShardBalanceGuard.MAX_IMBALANCE_RATIO, "分けたうえで均等: ratio=$ratio totals=${totals.toList()}")
    }

    @Test
    fun `AC-4 全クラスがちょうど 1 shard に入り列挙順に依存しない`() {
        val classes = (1..120).map { "com.example.p${it % 7}.T%03d".format(it) }
        val weights = classes.mapIndexed { i, c -> c to (i * 31 % 17 + 1).toDouble() }.toMap()
        val keys = listOf(keyA, keyB, keyBig)
        val g = groups(
            classKey = classes.filterIndexed { i, _ -> i % 4 != 0 }.associateWith { keys[it.hashCode().mod(3)] },
            load = classes.filterIndexed { i, _ -> i % 5 == 0 }.associateWith { 3.0 },
            cost = mapOf(keyA to 20.0, keyB to 40.0, keyBig to 90.0)
        )

        val forward = ShardAssignment.assignShards(classes, weights, 8, g)
        val reversed = ShardAssignment.assignShards(classes.reversed(), weights, 8, g)
        val shuffled = ShardAssignment.assignShards(classes.shuffled(kotlin.random.Random(7)), weights, 8, g)

        assertEquals(classes.toSet(), forward.keys)
        assertTrue(forward.values.all { it in 0 until 8 })
        assertEquals(forward, reversed)
        assertEquals(forward, shuffled)
    }

    @Test
    fun `AC-5 予測秒は正味と構成ごとの読み込み 1 回`() {
        val weights = mapOf("x.A1" to 100.0, "x.A2" to 10.0, "x.S" to 7.0)
        val g = groups(
            classKey = mapOf("x.A1" to keyA, "x.A2" to keyA),
            load = mapOf("x.A1" to 60.0, "x.S" to 50.0),
            cost = mapOf(keyA to 55.0)
        )
        val assignment = mapOf("x.A1" to 0, "x.A2" to 0, "x.S" to 1)

        val totals = ShardAssignment.predictedShardSeconds(assignment, weights, 2, g)

        val perClass = ShardAssignment.PER_CLASS_OVERHEAD_SECONDS
        // shard 0: 正味 (100-60)+(10-0) ＋ 固定費 2 クラス分 ＋ 構成 A の読み込み 1 回 55
        assertEquals(105.0 + 2 * perClass, totals[0], 1e-9)
        // shard 1: 正味は 0 未満にしない（7 - 50 → 0）＋ 固定費。構成キーなし
        assertEquals(perClass, totals[1], 1e-9)
        // 対応表なしなら重みの合計
        val legacy = ShardAssignment.predictedShardSeconds(assignment, weights, 2)
        assertEquals(listOf(110.0, 7.0), legacy.toList())
    }

    @Test
    fun `AC-6 対応表の読み込みと不正値の拒否`(@TempDir dir: File) {
        assertTrue(ShardAssignment.loadContextGroups(File(dir, "missing.properties")).isEmpty())

        val ok = File(dir, "ok.properties").apply {
            writeText(
                """
                # header
                class.x.A1=$keyA
                load.x.A1=12.5
                cost.$keyA=60.0
                """.trimIndent()
            )
        }
        val loaded = ShardAssignment.loadContextGroups(ok)
        assertEquals(mapOf("x.A1" to keyA), loaded.classKey)
        assertEquals(mapOf("x.A1" to 12.5), loaded.classLoadSeconds)
        assertEquals(mapOf(keyA to 60.0), loaded.keyCost)

        listOf(
            "class.x.A=NOTHEX12345\ncost.$keyA=1",
            "class.x.A=$keyA\ncost.$keyA=-1",
            "class.x.A=$keyA\ncost.$keyA=NaN",
            "class.x.A=$keyA\nload.x.A=Infinity\ncost.$keyA=1",
            "weird.x=1",
            "class.x.A=$keyA",
            "no-equals-line",
        ).forEachIndexed { i, body ->
            val f = File(dir, "bad$i.properties").apply { writeText(body) }
            assertFailsWith<IllegalArgumentException>("拒否されるべき: $body") { ShardAssignment.loadContextGroups(f) }
        }
    }

    @Test
    fun `AC-7 実データで (shard, 構成) の組が減り偏りが上限内`() {
        // build-logic のテストは backend/build-logic を作業ディレクトリとして走る
        val resources = listOf(File("../src/test/resources"), File("backend/src/test/resources")).first { it.isDirectory }
        val weights = ShardAssignment.loadWeights(File(resources, "shard-weights.properties"))
        val g = ShardAssignment.loadContextGroups(File(resources, "shard-context-groups.properties"))
        assertTrue(weights.isNotEmpty() && !g.isEmpty(), "実データが読める")
        val total = 8
        // 実行対象集合の代わりに重み表のクラス集合を使う（migration 除外の通常 PR 相当も評価する）
        for (classes in listOf(weights.keys, weights.keys.filterNot { ShardAssignment.isMigrationReplayClass(it) }.toSet())) {
            fun pairs(assignment: Map<String, Int>) =
                assignment.mapNotNull { (c, s) -> g.classKey[c]?.let { it to s } }.toSet().size

            val legacy = ShardAssignment.assignShards(classes, weights, total)
            val grouped = ShardAssignment.assignShards(classes, weights, total, g)

            assertEquals(classes, grouped.keys)
            assertTrue(
                pairs(grouped) < pairs(legacy),
                "(shard, 構成) の組が減る: grouped=${pairs(grouped)} legacy=${pairs(legacy)}"
            )
            val ratio = ShardBalanceGuard.predictedImbalanceRatio(classes, weights, total, g)
            assertTrue(ratio <= ShardBalanceGuard.MAX_IMBALANCE_RATIO, "予測 max/avg 比が上限内: $ratio")
            // 正味 0 秒のクラスが 1 shard に積み上がらない。固定費を入れる前は full で最大/平均 2.15 倍（1008 クラス）、
            // 入れた後は 1.49 倍（2026-12-09 の実データ）。残る差は数ミリ秒で終わる単体テストの多寡で、時間の予測は均等。
            val counts = IntArray(total).also { c -> grouped.values.forEach { c[it]++ } }
            val countRatio = counts.max().toDouble() / (counts.sum().toDouble() / total)
            assertTrue(countRatio <= 1.75, "shard 別クラス数が極端に偏らない: ${counts.toList()}")
        }
    }
}
