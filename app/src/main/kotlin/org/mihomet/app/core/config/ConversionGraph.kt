package org.mihomet.app.core.config

/** Iterative DFS keeps long subscription-generated chains off the call stack. */
internal object ConversionGraph {
    fun cycles(edges: Map<String, List<String>>): Set<String> {
        val done = mutableSetOf<String>()
        val cycles = mutableSetOf<String>()
        edges.keys.forEach { start ->
            if (start in done) return@forEach
            val stack = ArrayDeque<Pair<String, Boolean>>()
            val active = linkedSetOf<String>()
            stack.addLast(start to false)
            while (stack.isNotEmpty()) {
                val (name, exit) = stack.removeLast()
                if (exit) { active.remove(name); done.add(name); continue }
                if (name in active) { cycles.addAll(active.dropWhile { it != name }); continue }
                if (name in done) continue
                active.add(name); stack.addLast(name to true)
                edges[name].orEmpty().asReversed().forEach { if (it in edges) stack.addLast(it to false) }
            }
        }
        return cycles
    }
}
