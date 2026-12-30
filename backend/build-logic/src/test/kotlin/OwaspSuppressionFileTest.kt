import org.junit.jupiter.api.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * CMP-261225-2113: OWASP Dependency-Check の抑制ファイル（backend/owasp-suppression.xml）の番人。
 *
 * 抑制は「このアプリでは到達しない」と確かめた CVE に限って、理由付きで 1 件ずつ名指しする。
 * 理由のない抑制・ライブラリ丸ごとの抑制（cpe や packageUrl だけ）・版を固定しない抑制・到達しうる CVE の抑制を CI で止める。
 * あわせて、抑制ファイルが dependencyCheck 設定に配線されていること（実在するファイル名を指していること）を確かめる。
 *
 * 検査は [OwaspSuppressionRules] の関数にまとめ、本物のファイルと悪い例のフィクスチャ（src/test/resources/owasp/）の
 * 両方へかける。フィクスチャで赤になることが、検査が実際に違反を拾える証拠になる。
 */
class OwaspSuppressionFileTest {

    private val suppressionFile = File("../owasp-suppression.xml")
    private val buildScript = File("../build.gradle.kts")

    private fun fixture(name: String): List<Element> {
        val resource = javaClass.getResource("/owasp/$name") ?: fail("フィクスチャ owasp/$name が無い")
        return OwaspSuppressionRules.suppressElements(File(resource.toURI()))
    }

    // ===== 本物の抑制ファイル =====

    @Test
    fun `抑制ファイルは実在し XML として読める`() {
        assertTrue(suppressionFile.isFile, "backend/owasp-suppression.xml が無い")
        assertTrue(OwaspSuppressionRules.suppressElements(suppressionFile).isNotEmpty(), "suppress が 1 件も無い")
    }

    @Test
    fun `すべての suppress に空でない notes がある`() {
        val missing = OwaspSuppressionRules.withoutNotes(OwaspSuppressionRules.suppressElements(suppressionFile))
        assertTrue(missing.isEmpty(), "notes（理由）の無い抑制がある: $missing")
    }

    @Test
    fun `すべての suppress が cve か vulnerabilityName で対象を名指しする`() {
        val blanket = OwaspSuppressionRules.withoutTarget(OwaspSuppressionRules.suppressElements(suppressionFile))
        assertTrue(
            blanket.isEmpty(),
            "cpe や packageUrl だけでライブラリを丸ごと抑制している suppress がある（${blanket.size} 件）。CVE を 1 件ずつ名指しすること",
        )
    }

    @Test
    fun `すべての suppress が packageUrl で対象のライブラリと版を絞る`() {
        val unpinned = OwaspSuppressionRules.withoutPinnedPackageUrl(OwaspSuppressionRules.suppressElements(suppressionFile))
        assertTrue(unpinned.isEmpty(), "packageUrl で対象のライブラリと版（@<版>）を固定していない抑制がある: $unpinned")
    }

    @Test
    fun `到達しうる CVE を抑制しない`() {
        val suppressed = OwaspSuppressionRules.suppressedForbidden(OwaspSuppressionRules.suppressElements(suppressionFile))
        assertTrue(suppressed.isEmpty(), "到達しうるため抑制してはならない CVE が抑制されている: $suppressed")
    }

    @Test
    fun `同じ CVE を同じ packageUrl で二重に抑制しない`() {
        val duplicated = OwaspSuppressionRules.duplicated(OwaspSuppressionRules.suppressElements(suppressionFile))
        assertTrue(duplicated.isEmpty(), "重複した抑制がある: $duplicated")
    }

    @Test
    fun `抑制ファイルが dependencyCheck の suppressionFile に配線されている`() {
        val active = buildScript.readLines().map { it.trim() }.filterNot { it.startsWith("//") }
        val line = active.firstOrNull { it.startsWith("suppressionFile") }
            ?: fail("backend/build.gradle.kts の dependencyCheck に有効な suppressionFile の設定が無い")
        assertTrue(
            line.contains("\"owasp-suppression.xml\""),
            "suppressionFile が実在の owasp-suppression.xml（単数形）を指していない: $line",
        )
    }

    // ===== 悪い例のフィクスチャで検査が赤になること =====

    @Test
    fun `フィクスチャ notes の無い抑制を拾う`() {
        assertEquals(listOf("CVE-2026-00001"), OwaspSuppressionRules.withoutNotes(fixture("missing-notes.xml")))
    }

    @Test
    fun `フィクスチャ 名指しの無い丸ごとの抑制を拾う`() {
        assertEquals(1, OwaspSuppressionRules.withoutTarget(fixture("blanket.xml")).size)
    }

    @Test
    fun `フィクスチャ 版を固定しない packageUrl を拾う`() {
        assertEquals(
            listOf("CVE-2026-00002", "CVE-2026-00003", "CVE-2026-00004"),
            OwaspSuppressionRules.withoutPinnedPackageUrl(fixture("unpinned.xml")),
        )
    }

    @Test
    fun `フィクスチャ 抑制禁止の CVE を cve と vulnerabilityName と正規表現のいずれでも拾う`() {
        assertEquals(
            listOf(
                "CVE-2026-59282（cve）",
                "CVE-2026-65637（vulnerabilityName）",
                "CVE-2026-59282（vulnerabilityName 正規表現）",
                "CVE-2026-65637（vulnerabilityName 正規表現）",
            ),
            OwaspSuppressionRules.suppressedForbidden(fixture("forbidden.xml")),
        )
    }

    @Test
    fun `フィクスチャ 正しい抑制は検査を通る`() {
        val good = fixture("good.xml")
        assertTrue(OwaspSuppressionRules.withoutNotes(good).isEmpty())
        assertTrue(OwaspSuppressionRules.withoutTarget(good).isEmpty())
        assertTrue(OwaspSuppressionRules.withoutPinnedPackageUrl(good).isEmpty())
        assertTrue(OwaspSuppressionRules.suppressedForbidden(good).isEmpty())
        assertTrue(OwaspSuppressionRules.duplicated(good).isEmpty())
    }
}

/** 抑制ファイルの検査。各関数は違反した suppress の名札（CVE 等）を返す。空なら合格。 */
object OwaspSuppressionRules {

    /** 到達しうる（抑制してはならない）CVE。版上げで直すまで報告に残す。 */
    val mustNotSuppress = listOf(
        // Spring Framework のデータバインディングの DoS。@ModelAttribute 等の束縛でユーザー入力のプロパティパスを受けるため到達しうる
        "CVE-2026-59282",
        // Tomcat の入力検証の不完全な修正。到達しない根拠が無い
        "CVE-2026-65637",
    )

    /** packageUrl の末尾の版: `@` の後が数字で始まり、英数字・点・ハイフン（正規表現ではエスケープ済み）だけで終わる。 */
    private val pinnedVersion = Regex("""@[0-9][0-9A-Za-z.\-]*$""")

    fun suppressElements(file: File): List<Element> {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }
        val doc = factory.newDocumentBuilder().parse(file)
        val nodes = doc.documentElement.getElementsByTagNameNS("*", "suppress")
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun Element.children(name: String): List<Element> {
        val nodes = getElementsByTagNameNS("*", name)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun Element.childTexts(name: String): List<String> = children(name).map { it.textContent.trim() }

    private fun Element.isRegex(): Boolean = getAttribute("regex").equals("true", ignoreCase = true)

    private fun Element.label(): String =
        (childTexts("cve") + childTexts("vulnerabilityName")).filter { it.isNotBlank() }.joinToString(",")
            .ifEmpty { "(名指しなし)" }

    fun withoutNotes(suppresses: List<Element>): List<String> =
        suppresses.filter { s -> s.childTexts("notes").none { it.isNotBlank() } }.map { it.label() }

    fun withoutTarget(suppresses: List<Element>): List<String> =
        suppresses.filter { s -> (s.childTexts("cve") + s.childTexts("vulnerabilityName")).none { it.isNotBlank() } }
            .map { it.label() }

    /** packageUrl が無い、または版（`@<版>`）を固定していない suppress。 */
    fun withoutPinnedPackageUrl(suppresses: List<Element>): List<String> =
        suppresses.filter { s ->
            val purls = s.children("packageUrl").filter { it.textContent.isNotBlank() }
            purls.isEmpty() || purls.any { !isPinned(it) }
        }.map { it.label() }

    private fun isPinned(packageUrl: Element): Boolean {
        var text = packageUrl.textContent.trim()
        if (packageUrl.isRegex()) {
            text = text.removeSuffix("$").replace("""\.""", ".").replace("""\-""", "-")
        }
        return pinnedVersion.containsMatchIn(text)
    }

    /** 抑制禁止の CVE を、cve の一致・vulnerabilityName の一致・vulnerabilityName の正規表現のいずれかで抑制している箇所。 */
    fun suppressedForbidden(suppresses: List<Element>): List<String> {
        val found = mutableListOf<String>()
        for (s in suppresses) {
            for (cve in mustNotSuppress) {
                if (s.childTexts("cve").any { it.equals(cve, ignoreCase = true) }) found += "$cve（cve）"
                for (name in s.children("vulnerabilityName")) {
                    val text = name.textContent.trim()
                    if (text.isEmpty()) continue
                    if (name.isRegex()) {
                        if (Regex(text, RegexOption.IGNORE_CASE).containsMatchIn(cve)) {
                            found += "$cve（vulnerabilityName 正規表現）"
                        }
                    } else if (text.equals(cve, ignoreCase = true)) {
                        found += "$cve（vulnerabilityName）"
                    }
                }
            }
        }
        return found
    }

    fun duplicated(suppresses: List<Element>): List<String> {
        val keys = suppresses.flatMap { s ->
            val purls = s.childTexts("packageUrl")
            s.childTexts("cve").flatMap { cve -> purls.map { "$cve@$it" } }
        }
        return keys.groupBy { it }.filterValues { it.size > 1 }.keys.toList()
    }
}
