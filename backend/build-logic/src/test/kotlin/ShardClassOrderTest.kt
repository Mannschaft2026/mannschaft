import org.gradle.api.tasks.testing.Test as GradleTest
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertSame

class ShardClassOrderTest {
    @Test
    fun `大きな共有構成を先に送りGradleの対象パスは重複も欠落もなく維持する`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val task = project.tasks.register("sharded", GradleTest::class.java).get()
        val roots = project.files(File(dir, "java"), File(dir, "kotlin"))
        val common = listOf("x.Z", "y.Y", "z.X")
        val repeated = listOf("a.A", "a.B", "a.C")
        val other = listOf("a.Solo", "b.Helper", "b.Small")
        val classes = common + repeated + other + "x.Z\$Nested"
        classes.forEachIndexed { index, name ->
            val file = File(roots.files.elementAt(index % 2), name.replace('.', '/') + ".class")
            file.parentFile.mkdirs()
            file.writeText("")
        }
        val groups = ShardAssignment.ContextGroups(
            common.associateWith { "common" } + repeated.associateWith { "repeated" } + ("b.Small" to "small"),
            repeated.associateWith { 15.0 }, mapOf("common" to 10.0, "repeated" to 15.0, "small" to 5.0),
            singleRun = true
        )
        task.exclude("a/B.class")
        task.testClassesDirs = ShardAssignment.orderForForks(roots, groups, 3L)
        val visited = mutableListOf<String>()
        task.candidateClassFiles.visit { if (!isDirectory) visited.add(path) }
        assertEquals((classes - "a.B").map { it.replace('.', '/') + ".class" }.sorted(), visited.sorted())
        assertEquals(4, visited.takeWhile { ShardAssignment.fqcnTopLevelFromClassPath(it) in common }.size)
        assertSame(roots, ShardAssignment.orderForForks(roots, groups, 0L))
        assertSame(roots, ShardAssignment.orderForForks(roots, groups, 4L))
        assertSame(roots, ShardAssignment.orderForForks(roots, ShardAssignment.ContextGroups.EMPTY, 3L))
    }
}
