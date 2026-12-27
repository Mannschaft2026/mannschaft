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
 * 理由のない抑制・ライブラリ丸ごとの抑制（cpe や packageUrl だけ）・到達しうる CVE の抑制を CI で止める。
 * あわせて、抑制ファイルが dependencyCheck 設定に配線されていること（実在するファイル名を指していること）を確かめる。
 */
class OwaspSuppressionFileTest {

    private val suppressionFile = File("../owasp-suppression.xml")
    private val buildScript = File("../build.gradle.kts")

    /** 到達しうる（抑制してはならない）CVE。版上げで直すまで報告に残す。 */
    private val mustNotSuppress = listOf(
        // Spring Framework のデータバインディングの DoS。@ModelAttribute 等の束縛でユーザー入力のプロパティパスを受けるため到達しうる
        "CVE-2026-59282",
        // Tomcat の入力検証の不完全な修正。到達しない根拠が無い
        "CVE-2026-65637",
    )

    private fun suppressElements(): List<Element> {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }
        val doc = factory.newDocumentBuilder().parse(suppressionFile)
        val nodes = doc.documentElement.getElementsByTagNameNS("*", "suppress")
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun Element.childTexts(name: String): List<String> {
        val nodes = getElementsByTagNameNS("*", name)
        return (0 until nodes.length).map { nodes.item(it).textContent.trim() }
    }

    private fun Element.label(): String =
        (childTexts("cve") + childTexts("vulnerabilityName")).joinToString(",").ifEmpty { "(名指しなし)" }

    @Test
    fun `抑制ファイルは実在し XML として読める`() {
        assertTrue(suppressionFile.isFile, "backend/owasp-suppression.xml が無い")
        suppressElements()
    }

    @Test
    fun `すべての suppress に空でない notes がある`() {
        val missing = suppressElements().filter { s -> s.childTexts("notes").none { it.isNotBlank() } }
        assertTrue(missing.isEmpty(), "notes（理由）の無い抑制がある: ${missing.map { it.label() }}")
    }

    @Test
    fun `すべての suppress が cve か vulnerabilityName で対象を名指しする`() {
        val blanket = suppressElements().filter { s ->
            (s.childTexts("cve") + s.childTexts("vulnerabilityName")).none { it.isNotBlank() }
        }
        assertTrue(
            blanket.isEmpty(),
            "cpe や packageUrl だけでライブラリを丸ごと抑制している suppress がある（${blanket.size} 件）。CVE を 1 件ずつ名指しすること",
        )
    }

    @Test
    fun `すべての suppress が packageUrl で対象のライブラリを絞る`() {
        val unscoped = suppressElements().filter { s -> s.childTexts("packageUrl").none { it.isNotBlank() } }
        assertTrue(unscoped.isEmpty(), "packageUrl で対象を絞っていない抑制がある: ${unscoped.map { it.label() }}")
    }

    @Test
    fun `到達しうる CVE を抑制しない`() {
        val suppressed = suppressElements().flatMap { it.childTexts("cve") + it.childTexts("vulnerabilityName") }.toSet()
        for (cve in mustNotSuppress) {
            if (cve in suppressed) fail("$cve は到達しうるため抑制してはならない")
        }
    }

    @Test
    fun `同じ CVE を同じ packageUrl で二重に抑制しない`() {
        val keys = suppressElements().flatMap { s ->
            val purls = s.childTexts("packageUrl")
            s.childTexts("cve").flatMap { cve -> purls.map { "$cve@$it" } }
        }
        assertEquals(keys.size, keys.toSet().size, "重複した抑制がある: ${keys.groupBy { it }.filterValues { it.size > 1 }.keys}")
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
}
