// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@Suppress("UNUSED_PARAMETER")
class DisplayTaskReaderTest {
    class Task(@JvmField val displayId: Int)

    open class Legacy {
        var tasks = emptyList<Task>()
        val limits = mutableListOf<Int>()
        fun getTasks(limit: Int, keepExtras: Boolean, visible: Boolean): List<Task> {
            limits += limit
            return tasks.take(limit)
        }
    }

    open class Scoped : Legacy() {
        var ignoresDisplay = false
        var unavailable = false
        fun getTasks(limit: Int, keepExtras: Boolean, visible: Boolean, display: Int): List<Task> {
            limits += limit
            if (unavailable) error("unavailable")
            val selected = if (ignoresDisplay) tasks else tasks.filter { it.displayId == display }
            return selected.take(limit)
        }
    }

    class RootAware : Scoped() {
        var targetRoots: List<Any?>? = emptyList()
        var globalRoots: List<Any?>? = listOf(Task(0))
        var mainRoots: List<Any?>? = listOf(Task(0))
        var afterMain = {}
        var denied = false
        var calls = 0
        fun getAllRootTaskInfos(): List<Any?>? {
            if (denied) throw SecurityException()
            return globalRoots
        }
        fun getAllRootTaskInfosOnDisplay(display: Int): List<Any?>? {
            calls++
            if (display != 0) return targetRoots
            afterMain()
            return mainRoots
        }
    }

    @Test fun emptyLeaseNeedsBothRootViewsAndAPositiveControl() {
        val manager = RootAware()
        val reader = DisplayTaskReader(manager, Task::class.java)
        fun absent() = reader.provesPackageAbsent(9, "target.app") { error("no running task") }
        assertTrue(absent())
        assertEquals(listOf(32, 1), manager.limits)
        assertEquals(3, manager.calls)
        manager.globalRoots = listOf(Task(0), Task(6))
        assertTrue(absent())
        for (bad in listOf(null, emptyList(), listOf(Task(9)), listOf(Task(0), Task(9)),
            listOf(Task(0), Task(-1)), listOf(Task(0), Task(0)), listOf(Task(0), Any()), listOf(Task(0), null))) {
            manager.globalRoots = bad
            assertFalse(absent())
        }
        manager.globalRoots = listOf(Task(0))
        manager.denied = true
        assertFalse(absent())
        manager.denied = false
        for (bad in listOf(null, emptyList(), listOf(Task(3)), listOf(null))) {
            manager.mainRoots = bad
            assertFalse(absent())
        }
        manager.mainRoots = listOf(Task(0))
        manager.targetRoots = null
        assertFalse(absent())
        manager.targetRoots = listOf(Task(9))
        assertFalse(absent())
    }

    @Test fun taskAppearingDuringConfirmationPreventsReuseAndRunningTasksNeverNeedRootQueries() {
        val manager = RootAware()
        val reader = DisplayTaskReader(manager, Task::class.java)
        manager.afterMain = { manager.targetRoots = listOf(Task(7)) }
        assertFalse(reader.provesPackageAbsent(7, "target.app") { single })
        manager.targetRoots = emptyList()
        manager.afterMain = { manager.tasks = listOf(Task(7)) }
        assertFalse(reader.provesPackageAbsent(7, "target.app") { single })
        manager.calls = 0
        assertFalse(reader.provesPackageAbsent(7, "target.app") { single.copy(base = "target.app") })
        assertEquals(0, manager.calls)
        manager.tasks = emptyList()
        manager.unavailable = true
        assertFalse(reader.provesPackageAbsent(7, "target.app") { single })
        assertEquals(0, manager.calls)
    }

    @Test fun freshForegroundQueriesOnlyAskForOneItemAndNeverReuseResults() {
        val manager = Scoped()
        val reader = DisplayTaskReader(manager, Task::class.java)
        val first = Task(7)
        val next = Task(7)
        manager.tasks = listOf(Task(0), first, next)
        assertSame(first, reader.top(7))
        manager.tasks = listOf(Task(0), next, first)
        assertSame(next, reader.top(7))
        manager.tasks = listOf(Task(0))
        assertNull(reader.top(7))
        assertEquals(listOf(1, 1, 1), manager.limits)
    }

    @Test fun fullStackForAudioAndMigrationRemainsAvailable() {
        val manager = Scoped()
        val reader = DisplayTaskReader(manager, Task::class.java)
        manager.tasks = List(32) { Task(7) } + listOf(Task(0))
        assertEquals(manager.tasks.take(32), reader.all(7))
        assertEquals(listOf(32), manager.limits)
    }

    @Test fun legacyAndFailedScopedOverloadKeepCompleteSearchBeforeFiltering() {
        for (manager in listOf(Legacy(), Scoped().apply { unavailable = true })) {
            val reader = DisplayTaskReader(manager, Task::class.java)
            val target = Task(7)
            manager.tasks = List(48) { Task(0) } + target
            assertSame(target, reader.top(7))
            assertEquals(50, manager.limits.last())
            assertEquals(listOf(target), reader.all(7))
            assertNull(reader.top(4))
        }
    }

    @Test fun faultyVendorFilterCannotReturnAnUnrelatedDisplay() {
        val manager = Scoped().apply { ignoresDisplay = true }
        val reader = DisplayTaskReader(manager, Task::class.java)
        val target = Task(7)
        manager.tasks = listOf(Task(0), target)
        assertSame(target, reader.top(7))
        assertEquals(listOf(1, 32), manager.limits)
        assertNull(reader.top(9))
    }

    private val single = DisplayTaskExtent(1, "other.app", "other.app")
    private val pair = DisplayTaskExtent(2, "other.app", "another.app")

    @Test fun absenceRequiresEveryActivityOnEveryScopedTaskToBeAccountedFor() {
        val first = Task(7)
        val last = Task(7)
        val manager = Scoped().apply { tasks = listOf(Task(0), first, last) }
        val reader = DisplayTaskReader(manager, Task::class.java)
        val seen = mutableListOf<Any>()
        assertTrue(reader.provesPackageAbsent(7, "target.app") {
            seen += it
            if (it === first) single else pair
        })
        assertEquals(listOf(first, last), seen)
        assertEquals(listOf(32), manager.limits)
        assertTrue(reader.provesPackageAbsent(7, "target.app") { single.copy(count = 2) })
        for (extent in listOf(
            DisplayTaskExtent(1, "target.app", "target.app"),
            pair.copy(base = "target.app"), pair.copy(top = "target.app"),
            pair.copy(base = "TARGET.app"), pair.copy(top = "target.APP"),
            pair.copy(count = 1), single.copy(count = 0), single.copy(count = -1),
            single.copy(count = 3), pair.copy(count = 3), single.copy(base = "", top = ""),
            pair.copy(base = ""), pair.copy(top = "  "), pair.copy(top = "target.app "), null,
        )) {
            assertFalse(reader.provesPackageAbsent(7, "target.app") { if (it === last) extent else single })
        }
        assertFalse(reader.provesPackageAbsent(7, "target.app") { if (it === last) error("unreadable") else single })
    }

    @Test fun invalidDisplayPackageOrTaskMetadataNeverProvesAbsence() {
        val manager = Scoped().apply { tasks = listOf(Task(7)) }
        val reader = DisplayTaskReader(manager, Task::class.java)
        for (display in listOf(-1, 0)) assertFalse(reader.provesPackageAbsent(display, "target.app") { single })
        for (pkg in listOf("", " ", " target.app")) assertFalse(reader.provesPackageAbsent(7, pkg) { single })
        assertFalse(DisplayTaskReader(manager, Any::class.java).provesPackageAbsent(7, "target.app") { single })
        assertTrue(manager.limits.isEmpty())
        manager.ignoresDisplay = true
        manager.tasks = listOf(Task(7), Task(0))
        assertFalse(reader.provesPackageAbsent(7, "target.app") { single })
        assertEquals(listOf(32), manager.limits)
    }

    @Test fun absenceNeverFallsBackToLegacyOrTreatsAnEmptyOrFullPageAsComplete() {
        val legacy = Legacy().apply { tasks = listOf(Task(7)) }
        assertFalse(DisplayTaskReader(legacy, Task::class.java).provesPackageAbsent(7, "target.app") { single })
        assertTrue(legacy.limits.isEmpty())
        val manager = Scoped().apply { unavailable = true; tasks = listOf(Task(7)) }
        val reader = DisplayTaskReader(manager, Task::class.java)
        assertFalse(reader.provesPackageAbsent(7, "target.app") { single })
        assertEquals(listOf(32), manager.limits)
        manager.unavailable = false
        for (count in listOf(0, 1, 31, 32, 33)) {
            manager.tasks = List(count) { Task(7) }
            assertEquals(count in 1..31, reader.provesPackageAbsent(7, "target.app") { single })
        }
    }
}
