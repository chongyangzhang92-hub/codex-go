// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import ai.sol.next.auth.ManagedMediaModel

/** The exact set shown in the confirmation dialog, in a stable order. */
internal class ManagedMediaPreview(
    defaults: Map<String, ManagedMediaModel>,
    val manual: Set<String>,
    private val configured: Map<String, ManagedMediaModel>,
    catalog: Collection<ManagedMediaModel> = defaults.values,
    draft: Map<String, String> = emptyMap(),
    replaceManual: Set<String> = emptySet(),
) {
    val options = listOf("image", "video", "transcription", "speech").mapNotNull { slot ->
        val entries = catalog.filter { it.capability == slot }
            .distinctBy { it.id }.sortedByDescending { it.available }
        if (entries.isEmpty()) null else slot to entries
    }.toMap()
    // Keep a paused choice visible instead of proposing a paid substitute during chat setup.
    val paused = options.mapNotNull { (slot, entries) ->
        val saved = configured[slot]?.takeIf { slot !in manual } ?: return@mapNotNull null
        entries.firstOrNull { !it.available && it.id == saved.id }?.let { slot to it }
    }.toMap()
    val offered = options.mapNotNull { (slot, entries) ->
        val default = defaults[slot]?.takeIf { it.capability == slot } ?: return@mapNotNull null
        val valid = entries.filter { it.available && it.unit in setOf("image", "second", "minute", "character") &&
            it.priceUsd.toBigDecimalOrNull()?.signum() in 0..1 }
        val model = valid.firstOrNull { it.id == draft[slot] } ?: run {
            if (slot in paused) return@mapNotNull null
            valid.firstOrNull { it.id == configured[slot]?.id }
                ?: valid.firstOrNull { it.id == default.id } ?: return@mapNotNull null
        }
        slot to model
    }.toMap()
    val replacing = replaceManual.filterTo(linkedSetOf()) { slot ->
        (slot == "image" || slot == "video") && slot in manual && slot in offered && draft[slot] == offered[slot]?.id
    }
    val automatic = offered.filterKeys { it !in manual || it in replacing }
    val canDisable = configured.isNotEmpty()
    val activeCount = automatic.count { (slot, model) -> configured[slot]?.copy(recommended = model.recommended) == model }
    val needsConsent = replacing.isNotEmpty() || activeCount < automatic.size

    // Keep already-authorized choices (and running jobs) unchanged when switching chat.
    fun forChat(included: Boolean): ManagedMediaPreview? = takeIf { included && needsConsent && replacing.isEmpty() }

    fun revalidatedForChat(fresh: ManagedMediaPreview): Map<String, ManagedMediaModel>? =
        automatic.takeIf { needsConsent && replacing.isEmpty() && sameSelectionAs(fresh) }

    fun sameSelectionAs(other: ManagedMediaPreview): Boolean =
        automatic.isNotEmpty() && automatic == other.automatic && configured == other.configured &&
            manual == other.manual && replacing == other.replacing
}
