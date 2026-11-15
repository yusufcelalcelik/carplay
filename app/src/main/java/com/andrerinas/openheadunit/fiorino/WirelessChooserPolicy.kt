package com.andrerinas.openheadunit.fiorino

/**
 * Whether the "which phone?" chooser may be put in front of the driver, and what happens instead.
 *
 * Pure so the table is testable. Two annoyances fed it: a unit with exactly one phone still asked
 * which phone to use, and a unit on a cable asked about wireless at all.
 */
object WirelessChooserPolicy {
    enum class Decision {
        /** Show the chooser. */
        SHOW,
        /** Exactly one candidate: connect to it without asking. */
        AUTO_SINGLE,
        /** Several candidates, the remembered one is among them: connect to it without asking. */
        AUTO_REMEMBERED,
        /** A cable session is active or possible: no wireless chooser and no wireless prompt. */
        SUPPRESS_USB,
    }

    /**
     * @param candidateCount phones the chooser would list
     * @param rememberedInList a previously chosen phone is remembered and is one of those phones
     * @param usbActive a USB session or connect attempt is in progress, or a USB device usable for
     *   Android Auto is attached
     * @param explicitRequest the user asked for the chooser (settings entry, long press, automation
     *   command); it always shows, so the choice can be changed even with one phone or on a cable
     */
    fun decide(
        candidateCount: Int,
        rememberedInList: Boolean,
        usbActive: Boolean,
        explicitRequest: Boolean,
    ): Decision = when {
        explicitRequest -> Decision.SHOW
        usbActive -> Decision.SUPPRESS_USB
        candidateCount <= 0 -> Decision.SHOW
        candidateCount == 1 -> Decision.AUTO_SINGLE
        rememberedInList -> Decision.AUTO_REMEMBERED
        else -> Decision.SHOW
    }

    /** The remembered phone, if one of [candidates] matches [remembered] (case-insensitive), in the order given. */
    fun rememberedAmong(candidates: List<String>, vararg remembered: String): String? {
        for (r in remembered) {
            if (r.isBlank()) continue
            candidates.firstOrNull { it.equals(r, ignoreCase = true) }?.let { return it }
        }
        return null
    }
}
