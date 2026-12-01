package dev.terminal.runtime.rootless

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Test

class Ue2SessionTreeTest {
    private fun proc(vararg children: Pair<String, String>): File {
        val root = Files.createTempDirectory("proc").toFile()
        for ((task, list) in children) File(root, "$task/children").apply { parentFile!!.mkdirs(); writeText(list) }
        return root
    }

    @Test fun findsEveryThreadsChildrenAndTheirDescendants() {
        // 10 has two threads; 11 is a child of one, 12 of the other; 13 is below 12.
        val root = proc("10/task/10" to "11 ", "10/task/15" to "12", "12/task/12" to "13 ", "11/task/11" to "")
        assertEquals(listOf(11, 12, 13), Ue2SessionTree.descendants(10, root))
    }

    @Test fun anUnreadableOrMissingProcessEndsItsBranch() {
        assertEquals(emptyList<Int>(), Ue2SessionTree.descendants(99, proc()))
        assertEquals(listOf(5), Ue2SessionTree.descendants(4, proc("4/task/4" to "5")))
    }

    @Test fun killsUntilNoDescendantIsLeftAndNeverTheSupervisor() {
        val root = proc("1/task/1" to "2 3", "2/task/2" to "4")
        val killed = mutableListOf<Int>()
        Ue2SessionTree.killDescendants(1, { pid ->
            killed += pid
            // A killed process leaves the tree, as it would once reaped.
            File(root, "1/task/1/children").writeText(File(root, "1/task/1/children").readText().split(' ').filter { it != pid.toString() }.joinToString(" "))
            File(root, "$pid").deleteRecursively()
        }, root)
        assertEquals(listOf(2, 3, 4), killed.distinct())
        assertEquals(false, 1 in killed)
    }
}
