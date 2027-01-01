// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

internal data class DisplayTaskExtent(val count: Int, val base: String, val top: String)

/** Bind the available Android getTasks overloads once per service.
 * The single-result limit is safe only when Android filters by display first.
 * Older releases need the full cross-display query before selecting the top. */
internal class DisplayTaskReader(private val manager: Any, taskClass: Class<*>) {
    private val display = runCatching { taskClass.getField("displayId") }.getOrNull()
    private val rootTasksOnDisplay = runCatching {
        manager.javaClass.getMethod("getAllRootTaskInfosOnDisplay", Integer.TYPE)
    }.getOrNull()
    private val allRootTasks = runCatching { manager.javaClass.getMethod("getAllRootTaskInfos") }.getOrNull()
    private val scoped: java.lang.reflect.Method?
    private val legacy: java.lang.reflect.Method?
    private val arity: Int

    init {
        val methods = manager.javaClass.methods.filter { it.name == "getTasks" }
        val int = Integer.TYPE
        val bool = java.lang.Boolean.TYPE
        scoped = methods.firstOrNull { it.parameterTypes.contentEquals(arrayOf(int, bool, bool, int)) }
        legacy = methods.filter { method ->
            val args = method.parameterTypes
            args.size in 1..3 && args[0] == int && args.drop(1).all { it == bool }
        }.minByOrNull { it.parameterCount }
        arity = legacy?.parameterCount ?: 0
    }

    fun top(displayId: Int): Any? {
        val result = scoped(displayId, 1)
        if (result != null) {
            val first = result.firstOrNull() ?: return null
            if (display == null || matches(first, displayId)) return first
            // A vendor implementation may ignore the display argument.
            // Never substitute another display's foreground.
            return scoped(displayId, 32)?.firstOrNull { matches(it, displayId) }
        }
        return legacy().firstOrNull { matches(it, displayId) }
    }

    fun all(displayId: Int): List<Any> =
        scoped(displayId, 32) ?: legacy().filter { matches(it, displayId) }

    /** Only a complete, display-scoped page with no hidden middle activities
     * can rule out a package. Empty getTasks results require independent
     * confirmation from the system's root task hierarchy. */
    internal fun provesPackageAbsent(
        displayId: Int, pkg: String, inspect: (Any) -> DisplayTaskExtent?,
    ): Boolean {
        fun valid(name: String) = name.isNotEmpty() && name.none { it.isWhitespace() }
        if (displayId <= 0 || display == null || !valid(pkg)) return false
        val limit = 32
        val tasks = scoped(displayId, limit) ?: return false
        return runCatching {
            if (tasks.isEmpty()) return@runCatching confirmedEmpty(displayId)
            tasks.size < limit && tasks.all { task ->
                if (!matches(task, displayId)) return@all false
                val (count, base, top) = inspect(task) ?: return@all false
                (count == 2 || count == 1 && base == top) &&
                    valid(base) && valid(top) && !base.equals(pkg, true) && !top.equals(pkg, true)
            }
        }.getOrDefault(false)
    }

    // Only reached on a stale hint for an idle, app-owned display. Require both
    // root-task views to work, including a positive control on the main display.
    // Do not treat an exception, redacted page or a single empty result as proof.
    private fun confirmedEmpty(id: Int): Boolean {
        val field = display ?: return false
        val perDisplay = rootTasksOnDisplay ?: return false
        val global = allRootTasks ?: return false
        fun roots(which: Int) = perDisplay.invoke(manager, which) as? List<*>
        if (roots(id)?.isEmpty() != true) return false
        val all = global.invoke(manager) as? List<*> ?: return false
        var mainCount = 0
        for (root in all) {
            val owner = field.getInt(root ?: return false)
            if (owner < 0 || owner == id) return false
            if (owner == 0) mainCount++
        }
        if (mainCount == 0) return false
        val main = roots(0) ?: return false
        if (main.size != mainCount || main.any { it == null || !matches(it, 0) }) return false
        // A task could have appeared while querying the other displays.
        return scoped(id, 1)?.isEmpty() == true && roots(id)?.isEmpty() == true
    }

    private fun matches(task: Any, id: Int): Boolean =
        runCatching { display?.getInt(task) == id }.getOrDefault(false)

    @Suppress("UNCHECKED_CAST")
    private fun scoped(displayId: Int, limit: Int): List<Any>? = runCatching {
        scoped?.invoke(manager, limit, false, false, displayId) as? List<Any>
    }.getOrNull()

    @Suppress("UNCHECKED_CAST")
    private fun legacy(): List<Any> = runCatching {
        when (arity) {
            1 -> legacy?.invoke(manager, 50)
            2 -> legacy?.invoke(manager, 50, false)
            3 -> legacy?.invoke(manager, 50, false, false)
            else -> null
        } as? List<Any>
    }.getOrNull().orEmpty()
}
