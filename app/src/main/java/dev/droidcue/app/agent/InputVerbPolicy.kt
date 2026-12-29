package dev.droidcue.app.agent

/**
 * M-03/M-04/N-M03: one shared input/fill verb vocabulary for FastCommands and TextPlanner.
 * `输入框/输入栏/输入区/输入法` are control nouns, not input actions.
 */
internal object InputVerbPolicy {
    private const val BARE_INPUT_VERB =
        "输入(?!框|栏|区|法)|填入|填写|填到|填进|键入|打字|填"

    val COMPOUND_INPUT_ACTION: Regex = Regex("(?:$BARE_INPUT_VERB)")
    val INPUT_VERB_BEFORE: Regex = Regex("(?:$BARE_INPUT_VERB)\\s*$")
    val INPUT_VERB_AFTER: Regex = Regex("^\\s*(?:$BARE_INPUT_VERB)")
}
