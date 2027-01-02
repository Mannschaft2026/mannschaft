import org.gradle.api.file.FileCollection
import java.io.File

// =============================================================================
// ShardAssignment: CI テストシャード振り分けの単一実装（実行フィルタと検証タスクで共用）
// -----------------------------------------------------------------------------
// 【なぜ object に一本化するか（改訂履歴あり）】
//   第1版: 「実際にテストを除外するロジック」と「検証タスク（verifyShardCoverage）の
//   割当計算ロジック」が別実装で存在し、sum==総数 が構造的に自明な偽 green だった。
//
//   第2版（本版）: 第1版の是正で isIncluded() を共用関数化したが、実行側は
//   「path 正規化 → isIncluded 呼び出し → 結果を外側で ! 反転」という組み立てを
//   Test.exclude { } 側にまだ残していたため、正規化のバグや ! の反転そのものは
//   検証タスク側の別実装（自前で FQCN を復元）では検出できなかった。
//   本版では **shouldExcludeForShard() / shouldExcludeMigrationReplay() が
//   「パス正規化 → bucket 判定 → 否定」を丸ごと1つの関数に含み、
//   Test.exclude { } はこの関数の戻り値をそのまま返すだけ**にする。
//   verifyShardCoverage もこの同じ関数を、実際にコンパイルされた .class ファイルの
//   生パス文字列に対して直接呼ぶ。これにより正規化・反転のどちらが壊れても
//   実行側・検証側が同じ壊れ方を共有し、検証が確実に fail する。
// =============================================================================
object ShardAssignment {
    /** 安定ハッシュ関数（重み表に無いクラスのフォールバック用） */
    fun hashBucket(fqcnTopLevel: String, shardTotal: Int): Int =
        ((fqcnTopLevel.hashCode().toLong() and 0xFFFFFFFFL) % shardTotal).toInt()

    /** shard-weights.properties を読み込む（存在しなければ空 map） */
    fun loadWeights(weightsFile: File): Map<String, Double> {
        if (!weightsFile.exists()) return emptyMap()
        return weightsFile.readLines()
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .mapNotNull { line ->
                val idx = line.indexOf('=')
                if (idx < 0) return@mapNotNull null
                val key = line.substring(0, idx).trim()
                val value = line.substring(idx + 1).trim().toDoubleOrNull() ?: return@mapNotNull null
                // 負値・NaN・Infinity は LPT を壊す（偏り・不定動作）ので、黙って通さずクラス名付きで拒否する
                require(value.isFinite() && value >= 0.0) {
                    "shard-weights の値が不正です（0 以上の有限値のみ許可）: $key=$value (${weightsFile.name})"
                }
                key to value
            }
            .toMap()
    }

    /**
     * 貪欲法（Longest Processing Time first）で重み表のクラスを shard へ割り付ける。
     * 重い順にソートし、その時点で合計時間が最小の shard へ割り当てる
     * （理論上界は最適解の 4/3 倍）。weights が空なら空 map を返す
     * （＝呼び出し側は shouldExcludeForShard() で自動的に安定ハッシュへフォールバックする）。
     *
     * 【呼び出し側の責務】渡す weights は「実際にその CI 実行で走るクラス集合」に
     * 限定すること（-PexcludeMigrationTests=true の場合は migration+Flyway クラスを
     * 事前に除いた weights を渡す）。除外予定のクラスまで貪欲法の対象に含めると、
     * それらが消費する「重み予算」が実行対象クラスの均等化を妨げ、実際に走る
     * プロファイルの偏りが悪化する（migration 込みの重みだけで最適化すると、
     * migration 除外時＝大多数の通常 PR で逆に不均等化する回帰を招く）。
     */
    fun buildGreedyAssignment(weights: Map<String, Double>, shardTotal: Int): Map<String, Int> {
        if (weights.isEmpty()) return emptyMap()
        val shardTotals = DoubleArray(shardTotal)
        val assignment = LinkedHashMap<String, Int>()
        weights.entries
            .sortedByDescending { it.value }
            .forEach { (fqcn, seconds) ->
                var minIdx = 0
                for (i in 1 until shardTotal) {
                    if (shardTotals[i] < shardTotals[minIdx]) minIdx = i
                }
                assignment[fqcn] = minIdx
                shardTotals[minIdx] += seconds
            }
        return assignment
    }

    /** 与えられたトップレベル FQCN が属する shard index（0..shardTotal-1）を決定する。 */
    private fun bucketOf(fqcnTopLevel: String, shardTotal: Int, weightedBucketOf: Map<String, Int>): Int =
        weightedBucketOf[fqcnTopLevel] ?: hashBucket(fqcnTopLevel, shardTotal)

    /** .class ファイルの相対 path（"/" 区切り）からトップレベル FQCN を復元する。 */
    fun fqcnTopLevelFromClassPath(path: String): String =
        path.removeSuffix(".class").replace('/', '.').substringBefore('$')

    /**
     * 【単一の述語関数・その1】CI テストシャード分割の exclude 判定。
     * パス正規化 → bucket 判定 → 否定までを丸ごと含む。build.gradle.kts の
     * Test.exclude { } はこの関数の戻り値をそのまま返すだけにし、外側で
     * 追加の "!" 等を書かない（別実装・反転漏れの温床を断つ）。
     * verifyShardCoverage も実クラスファイルの生パスに対して直接この関数を呼ぶ。
     */
    fun shouldExcludeForShard(
        path: String,
        isDirectory: Boolean,
        shardIndex: Int,
        shardTotal: Int,
        weightedBucketOf: Map<String, Int>
    ): Boolean {
        if (isDirectory) return false
        if (!path.endsWith(".class")) return false
        val fqcnTopLevel = fqcnTopLevelFromClassPath(path)
        return bucketOf(fqcnTopLevel, shardTotal, weightedBucketOf) != shardIndex
    }

    /** Flyway マイグレーション再生テストか（"migration" パッケージ配下 かつ クラス名に Flyway を含む）。 */
    fun isMigrationReplayClass(fqcnTopLevel: String): Boolean {
        val simpleName = fqcnTopLevel.substringAfterLast('.')
        return fqcnTopLevel.contains(".migration.") && simpleName.contains("Flyway")
    }

    /**
     * 【単一の述語関数・その2】Flyway マイグレーション再生テストの exclude 判定。
     * -PexcludeMigrationTests=true のときに使う。こちらもパス正規化を関数内に含み、
     * Test.exclude { } と verifyShardCoverage の両方が直接呼ぶ。
     */
    fun shouldExcludeMigrationReplay(path: String, isDirectory: Boolean): Boolean {
        if (isDirectory) return false
        if (!path.endsWith(".class")) return false
        return isMigrationReplayClass(fqcnTopLevelFromClassPath(path))
    }

    // -------------------------------------------------------------------------
    // CMP-261111-0508: 実行集合ベースの割り当て（試練で置いたシグネチャ。本体は出陣で実装）
    // 呼び出し側（Test.exclude 側と verifyShardCoverage）は「実行対象のトップレベルクラス集合」を
    // executableTopLevelClasses() で同じ方法で作り、assignShards() に重み表と共に渡す。
    // 重み表に無いクラスはハッシュではなく既定重み（defaultWeight）付きで LPT に参加させる。
    // -------------------------------------------------------------------------

    /** 重み表が空、または全重みが 0 のときに使う既定重み（秒）。 */
    const val FALLBACK_DEFAULT_WEIGHT: Double = 1.0

    /**
     * 未掲載クラスの既定重み = 重み表の値の中央値（件数が偶数なら中央2値の平均）。
     * 重み表が空・全重み 0 のときは [FALLBACK_DEFAULT_WEIGHT]。
     */
    fun defaultWeight(weights: Map<String, Double>): Double {
        val sorted = weights.values.sorted()
        if (sorted.isEmpty()) return FALLBACK_DEFAULT_WEIGHT
        val n = sorted.size
        val median = if (n % 2 == 1) sorted[n / 2] else (sorted[n / 2 - 1] + sorted[n / 2]) / 2.0
        return if (median > 0.0) median else FALLBACK_DEFAULT_WEIGHT
    }

    /**
     * 実行対象のトップレベルクラス集合を LPT で shardTotal 個へ割り付ける。
     * 重みは weights[fqcn]、未掲載なら [defaultWeight]。
     * 結果は集合の列挙順に依存しない（同重みは FQCN 昇順、合計が同じ shard は index の小さい方を選ぶ）。
     * 戻り値のキーは executableTopLevelClasses と一致し、値は 0..shardTotal-1。
     * 集合が空なら空 map。shardTotal がクラス数より大きければ空 shard が生じてよい。
     */
    fun assignShards(
        executableTopLevelClasses: Collection<String>,
        weights: Map<String, Double>,
        shardTotal: Int,
        contextGroups: ContextGroups = ContextGroups.EMPTY
    ): Map<String, Int> {
        val classes = executableTopLevelClasses.toSet()
        if (classes.isEmpty()) return emptyMap()
        if (!contextGroups.isEmpty()) return assignShardsByContextGroups(classes, weights, shardTotal, contextGroups)
        val fallback = defaultWeight(weights)
        val shardTotals = DoubleArray(shardTotal)
        val assignment = LinkedHashMap<String, Int>()
        // 重い順、同重みは FQCN 昇順（列挙順に依存させない）
        classes
            .map { it to (weights[it] ?: fallback) }
            .sortedWith(compareByDescending<Pair<String, Double>> { it.second }.thenBy { it.first })
            .forEach { (fqcn, seconds) ->
                var minIdx = 0
                for (i in 1 until shardTotal) {
                    if (shardTotals[i] < shardTotals[minIdx]) minIdx = i
                }
                assignment[fqcn] = minIdx
                shardTotals[minIdx] += seconds
            }
        return assignment
    }

    // -------------------------------------------------------------------------
    // CMP-261108-1103: Spring テストコンテキスト構成を考慮した割り当て
    // -------------------------------------------------------------------------
    // 【なぜ】shard の :test 時間の約 7 割は Spring テストコンテキストの読み込み（1 回 約 1 分）で、
    //   クラス単位の LPT は同じ構成のクラスを複数 shard へ散らすため、同じ構成を shard ごとに読み直していた
    //   （2026-12-08 nightly: 構成 331 種に対し (shard, 構成) の組 443、読み込み延べ 655 回）。
    //   また重み表の値（クラスの実時間）は「その run でたまたま最初にその構成を使ったクラス」に読み込み時間が
    //   乗っており、割り当てが変わると読み込みの乗る位置も変わるため、重み合計を均しても実時間は均されなかった。
    // 【どうするか】同じ構成キーのクラスを 1 つの塊にまとめて LPT する。塊の重さ =
    //   Σ（クラスの重み − そのクラスで観測した読み込み秒）＋ 構成の読み込み 1 回分（cost）。
    //   単一 run で全クラスに読み込みが観測された、CI の並列ワーカー2個より大きい構成は、各クラスを単独で配る。
    //   1 shard の目安（全体 / shardTotal）の [GROUP_CHUNK_FRACTION] を超える大きな構成（全 IT 共通の基底など）は、
    //   塊を複数に分けて複数 shard へ配る（各塊が読み込みを 1 回ずつ払う）。構成キーの無いクラス（Spring 非使用・
    //   複数構成・未計測）は 1 クラス 1 塊で従来どおり参加する。
    // 【決定性】塊の分割・LPT とも重い順、同じ重みは FQCN 昇順、合計が同じ shard は index の小さい方。列挙順に依存しない。

    /** 大きな構成を分割する閾値（1 shard の目安に対する割合）。 */
    const val GROUP_CHUNK_FRACTION: Double = 0.5

    /**
     * 1 クラスあたりの固定費（秒）。shard のクラス数が多いほど JVM の作り直し（forkEvery＝ワーカーあたり 180 クラス）が
     * 増え、そのたびにコンテナ起動・共通構成の読み直しが起きる。実測「JVM 1 個増あたり約 1.28 分」
     * （mannschaft.backend-conventions.gradle.kts の forkEvery の表）÷ 180 クラス ≈ 0.43 秒。
     * これが無いと、読み込みを差し引いて正味 0 秒になったクラス（多数）が合計の増えない同じ shard に積み上がる
     * （初版の verifyShardCoverage で full プロファイルの shard 0 が 1008 クラス、他は 420 前後になった）。
     */
    const val PER_CLASS_OVERHEAD_SECONDS: Double = 0.43

    /**
     * shard-context-groups.properties の内容（backend/scripts/regen-shard-context-groups.py が生成）。
     * classKey: トップレベル FQCN → 構成キー、classLoadSeconds: そのクラスで観測した読み込み秒（重みから差し引く）、
     * keyCost: 構成キー → 読み込み 1 回の秒、singleRun: 来歴が単一 run と確認できるか。
     */
    data class ContextGroups(
        val classKey: Map<String, String>,
        val classLoadSeconds: Map<String, Double>,
        val keyCost: Map<String, Double>,
        val singleRun: Boolean = false
    ) {
        fun isEmpty(): Boolean = classKey.isEmpty()

        companion object {
            val EMPTY = ContextGroups(emptyMap(), emptyMap(), emptyMap())
        }
    }

    private val CONTEXT_KEY = Regex("[0-9a-f]{12}")

    /** shard-context-groups.properties を読み込む（存在しなければ [ContextGroups.EMPTY]＝従来のクラス単位の割り当て）。 */
    fun loadContextGroups(file: File): ContextGroups {
        if (!file.exists()) return ContextGroups.EMPTY
        val classKey = LinkedHashMap<String, String>()
        val load = LinkedHashMap<String, Double>()
        val cost = LinkedHashMap<String, Double>()
        val lines = file.readLines().map { it.trim() }
        val singleRun = lines.count { it.startsWith("# run=") } == 1
        lines.filter { it.isNotEmpty() && !it.startsWith("#") }.forEach { line ->
            val idx = line.indexOf('=')
            require(idx > 0) { "shard-context-groups の行が不正です: $line (${file.name})" }
            val name = line.substring(0, idx).trim()
            val value = line.substring(idx + 1).trim()
            fun seconds(): Double {
                val v = value.toDoubleOrNull()
                require(v != null && v.isFinite() && v >= 0.0) {
                    "shard-context-groups の秒数が不正です（0 以上の有限値のみ許可）: $line (${file.name})"
                }
                return v
            }
            when {
                name.startsWith("class.") -> {
                    require(CONTEXT_KEY.matches(value)) { "shard-context-groups の構成キーが不正です: $line (${file.name})" }
                    classKey[name.removePrefix("class.")] = value
                }
                name.startsWith("load.") -> load[name.removePrefix("load.")] = seconds()
                name.startsWith("cost.") -> {
                    require(CONTEXT_KEY.matches(name.removePrefix("cost."))) { "shard-context-groups の構成キーが不正です: $line (${file.name})" }
                    cost[name.removePrefix("cost.")] = seconds()
                }
                else -> throw IllegalArgumentException("shard-context-groups の行の種類が不明です: $line (${file.name})")
            }
        }
        val missing = classKey.values.toSortedSet().filter { it !in cost }
        require(missing.isEmpty()) { "shard-context-groups に cost の無い構成キーがあります: ${missing.take(5)} (${file.name})" }
        return ContextGroups(classKey, load, cost, singleRun)
    }

    /**
     * 読み込みを除いたクラスの正味秒（重み − 観測した読み込み秒、0 未満は 0）＋ 1 クラスあたりの固定費
     * [PER_CLASS_OVERHEAD_SECONDS]。未掲載クラスは既定重み。
     */
    fun netSeconds(fqcn: String, weights: Map<String, Double>, fallback: Double, contextGroups: ContextGroups): Double =
        maxOf(0.0, (weights[fqcn] ?: fallback) - (contextGroups.classLoadSeconds[fqcn] ?: 0.0)) + PER_CLASS_OVERHEAD_SECONDS

    /** 割り当ての単位。seconds は正味の合計（読み込み cost は含めない）。key が null なら構成なし。 */
    private class Chunk(val members: List<String>, val netSeconds: Double, val key: String?, val cost: Double) {
        val firstFqcn: String = members.min()
        val standaloneSeconds: Double get() = netSeconds + cost
    }

    // CI の並列ワーカー2個を超え、全クラスで読み込みが観測された構成はクラスごとに費用を持たせる。
    // 実行プロファイルによる誤判定を避けるため、実行対象ではなく対応表全体で判定する。
    private fun repeatedlyLoadedKeys(contextGroups: ContextGroups): Set<String> =
        if (!contextGroups.singleRun) emptySet() else contextGroups.classKey.entries.groupBy({ it.value }, { it.key })
            .filter { (_, members) -> members.size > 2 && members.all { (contextGroups.classLoadSeconds[it] ?: 0.0) > 0.0 } }
            .keys

    /**
     * JUnit の並べ替えはワーカーへの配布後なので、再起動をまたいだ共有には効かない。
     * 1 ワーカーの処理上限以上の大きな共有構成を Gradle の走査の先頭へ寄せる。
     * 未掲載、ネスト、ヘルパーを含む全ファイルを相補的な 2 つのツリーに分けるだけで、
     * shard・migration の対象判定は結合後に従来どおり Test.exclude が行う。
     */
    fun orderForForks(roots: FileCollection, groups: ContextGroups, forkEvery: Long): FileCollection {
        if (forkEvery <= 0L || groups.isEmpty()) return roots
        val repeated = repeatedlyLoadedKeys(groups)
        val large = groups.classKey.values.groupingBy { it }.eachCount()
            .filter { (key, count) -> count >= forkEvery && key !in repeated }.keys
        if (large.isEmpty()) return roots

        fun first(path: String) = path.endsWith(".class") && groups.classKey[fqcnTopLevelFromClassPath(path)] in large
        val classes = roots.asFileTree
        return classes.matching { include { file -> file.isDirectory || first(file.path) } } +
            classes.matching { exclude { file -> !file.isDirectory && first(file.path) } }
    }

    private fun estimatedNetSeconds(fqcn: String, weights: Map<String, Double>, fallback: Double,
                                    contextGroups: ContextGroups, repeatedKeys: Set<String>): Double =
        netSeconds(fqcn, weights, fallback, contextGroups) +
            if (contextGroups.classKey[fqcn] in repeatedKeys) contextGroups.classLoadSeconds.getValue(fqcn) else 0.0

    private fun assignShardsByContextGroups(
        classes: Set<String>,
        weights: Map<String, Double>,
        shardTotal: Int,
        contextGroups: ContextGroups
    ): Map<String, Int> {
        val fallback = defaultWeight(weights)
        val repeatedKeys = repeatedlyLoadedKeys(contextGroups)
        val net = classes.associateWith { estimatedNetSeconds(it, weights, fallback, contextGroups, repeatedKeys) }
        // 構成キーごとの塊（キーの無いクラスは自分だけの塊）。キーは "ctx:" / "solo:" で衝突させない。
        val groups = classes.groupBy { fqcn ->
            contextGroups.classKey[fqcn]?.takeUnless { it in repeatedKeys }?.let { "ctx:$it" } ?: "solo:$fqcn"
        }
        fun costOf(groupId: String): Double =
            if (groupId.startsWith("ctx:")) contextGroups.keyCost.getValue(groupId.removePrefix("ctx:")) else 0.0
        val total = net.values.sum() + groups.keys.sumOf { costOf(it) }
        val chunkLimit = total / shardTotal * GROUP_CHUNK_FRACTION

        val chunks = mutableListOf<Chunk>()
        groups.toSortedMap().forEach { (groupId, members) ->
            val cost = costOf(groupId)
            val groupNet = members.sumOf { net.getValue(it) }
            val pieces = if (chunkLimit > 0.0) maxOf(1, Math.ceil(groupNet / chunkLimit).toInt()) else 1
            val key = if (groupId.startsWith("ctx:")) groupId.removePrefix("ctx:") else null
            if (pieces == 1) {
                chunks += Chunk(members, groupNet, key, cost)
                return@forEach
            }
            // 塊の中も LPT で均等に分ける（重い順・同じ重みは FQCN 昇順・合計が同じなら index の小さい方）
            val pieceTotals = DoubleArray(pieces)
            val pieceMembers = List(pieces) { mutableListOf<String>() }
            members.sortedWith(compareByDescending<String> { net.getValue(it) }.thenBy { it }).forEach { fqcn ->
                var minIdx = 0
                for (i in 1 until pieces) if (pieceTotals[i] < pieceTotals[minIdx]) minIdx = i
                pieceTotals[minIdx] += net.getValue(fqcn)
                pieceMembers[minIdx] += fqcn
            }
            pieceMembers.forEachIndexed { i, m -> if (m.isNotEmpty()) chunks += Chunk(m, pieceTotals[i], key, cost) }
        }

        // LPT。shard の合計は predictedShardSeconds と同じ数え方（同じ shard に同じ構成が既にあれば読み込みは足さない）。
        val shardTotals = DoubleArray(shardTotal)
        val keysPerShard = List(shardTotal) { HashSet<String>() }
        val assignment = LinkedHashMap<String, Int>()
        chunks.sortedWith(compareByDescending<Chunk> { it.standaloneSeconds }.thenBy { it.firstFqcn }).forEach { chunk ->
            var minIdx = 0
            for (i in 1 until shardTotal) if (shardTotals[i] < shardTotals[minIdx]) minIdx = i
            chunk.members.forEach { assignment[it] = minIdx }
            shardTotals[minIdx] += chunk.netSeconds
            if (chunk.key != null && keysPerShard[minIdx].add(chunk.key)) shardTotals[minIdx] += chunk.cost
        }
        return assignment
    }

    /**
     * 割り当て結果の shard 別予測秒。構成対応なし（[ContextGroups.EMPTY]）なら従来どおり重みの合計。
     * 構成対応ありなら Σ 正味秒 ＋ 共有構成の shard ごとの読み込み 1 回分、または個別扱い構成のクラス別読み込み。
     * verifyShardCoverage のログと [ShardBalanceGuard] の偏り比はこの関数で求める（二重実装の禁止）。
     */
    fun predictedShardSeconds(
        assignment: Map<String, Int>,
        weights: Map<String, Double>,
        shardTotal: Int,
        contextGroups: ContextGroups = ContextGroups.EMPTY
    ): DoubleArray {
        val fallback = defaultWeight(weights)
        val totals = DoubleArray(shardTotal)
        if (contextGroups.isEmpty()) {
            assignment.forEach { (fqcn, idx) -> totals[idx] += weights[fqcn] ?: fallback }
            return totals
        }
        val keysPerShard = List(shardTotal) { HashSet<String>() }
        val repeatedKeys = repeatedlyLoadedKeys(contextGroups)
        assignment.forEach { (fqcn, idx) ->
            totals[idx] += estimatedNetSeconds(fqcn, weights, fallback, contextGroups, repeatedKeys)
            contextGroups.classKey[fqcn]?.let {
                if (it !in repeatedKeys) keysPerShard[idx] += it
            }
        }
        keysPerShard.forEachIndexed { idx, keys -> keys.forEach { totals[idx] += contextGroups.keyCost.getValue(it) } }
        return totals
    }

    /**
     * [assignShards] の結果を使う exclude 述語（Test.exclude と verifyShardCoverage が共用する）。
     * パス正規化（ネストクラスはトップレベルへ寄せる）→ 割り当て参照 → 否定 までを含む。
     *
     * 【どのクラスも必ずただ 1 つの shard】実行対象集合に入らなかったクラス（走査の取りこぼし・抽象・ヘルパー・
     * 別タスクが実行するクラス）は、割り当て表に無い。以前はこれを「どの shard でも除外しない」としていたため、
     * 走査が取りこぼした本物のテストが全 shard で重複実行されて、番人にも検出されなかった（検分P1）。
     * 今は割り当て表に無いクラスも従来の FQCN ハッシュ（[hashBucket]）でちょうど 1 つの shard へ決定的に入れる。
     */
    fun shouldExcludeForAssignedShard(
        path: String,
        isDirectory: Boolean,
        shardIndex: Int,
        shardTotal: Int,
        assignment: Map<String, Int>
    ): Boolean {
        if (isDirectory) return false
        if (!path.endsWith(".class")) return false
        val fqcnTopLevel = fqcnTopLevelFromClassPath(path)
        return bucketOf(fqcnTopLevel, shardTotal, assignment) != shardIndex
    }

    /**
     * コンパイル済みテストクラスファイル群から「実行対象のトップレベルクラス集合」を作る。
     * 数え方: トップレベルクラス自身が抽象でなく、かつ自身またはそのネストクラスのうち**抽象でない**ものが
     * テストメソッドを持つもの（抽象 static ネストクラスだけにテストがある外側は JUnit が検出しないので数えない。
     * 具象のサブクラスが継承したテストは、そのサブクラスの hasTestMethods として数える）。
     * ネストクラスは個別に数えない。抽象クラス・ヘルパー（テストメソッドなし）は含めない。
     * [jupiterOnly] が true なら、ArchUnit の @AnalyzeClasses だけで「テストあり」になるクラスを数えない
     * （通常の `:test` は junit-jupiter エンジンのみで、@AnalyzeClasses は `archUnitTest` が実行するため）。
     */
    fun executableTopLevelClasses(
        classFiles: Collection<CompiledTestClassFile>,
        jupiterOnly: Boolean = false
    ): Set<String> {
        val byTop = classFiles.groupBy { fqcnTopLevelFromClassPath(it.path) }
        return byTop.filter { (top, files) ->
            val topFile = files.firstOrNull { fqcnTopLevelFromClassPath(it.path) == top && !it.path.contains('$') }
            topFile != null && !topFile.isAbstract &&
                files.any { !it.isAbstract && (if (jupiterOnly) it.hasJupiterTests else it.hasTestMethods) }
        }.keys.toSortedSet()
    }

    /** 全 runner 必須の専用 stage（archUnitFreezeStoreIntegrityTest）として別走するため、通常の shard 割り当てから外すクラス。 */
    const val FREEZE_INTEGRITY_CLASS: String = "com.mannschaft.app.common.architecture.ArchUnitFreezeStoreIntegrityTest"

    /**
     * 「この実行で実際に走るトップレベルクラス集合」。Test.exclude 側と verifyShardCoverage が必ずこの関数で作る。
     * [executableTopLevelClasses] から専用 stage のクラスを外し、-PexcludeMigrationTests=true なら
     * migration+Flyway クラスも外す（従来の「除外予定のクラスを貪欲法の対象に含めない」意味を保つ）。
     */
    fun runnableTopLevelClasses(
        classFiles: Collection<CompiledTestClassFile>,
        excludeMigrationTests: Boolean,
        archUnitTask: Boolean = false
    ): Set<String> =
        // 通常 :test（archUnitTask=false）は @AnalyzeClasses だけのクラスを数えない（archUnitTest が実行する）。
        // archUnitTest 側の集合は従来どおり（@AnalyzeClasses も数える）。
        executableTopLevelClasses(classFiles, jupiterOnly = !archUnitTask)
            .filter { it != FREEZE_INTEGRITY_CLASS }
            .filter { !excludeMigrationTests || !isMigrationReplayClass(it) }
            .toSortedSet()
}

/**
 * 実行集合の算出に使う「コンパイル済みテストクラスファイル1件」の情報（CMP-261111-0508）。
 * path は Gradle FileTreeElement.path と同じ "/" 区切りの相対パス（".class" 付き）。
 * hasTestMethods は継承したテストメソッドも含めて判定した値（@AnalyzeClasses 付きも true）。
 * hasJupiterTests は JUnit Jupiter 系のテストメソッドだけを数えた値（既定は hasTestMethods と同じ）。
 */
data class CompiledTestClassFile(
    val path: String,
    val isAbstract: Boolean,
    val hasTestMethods: Boolean,
    val hasJupiterTests: Boolean = hasTestMethods
)

/** verifyShardCoverage が扱う「コンパイル済み .class ファイル1件」の生パスとトップレベルFQCN。 */
class ShardCoverageClassFile(val path: String, val topLevelFqcn: String)

