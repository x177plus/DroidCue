package dev.droidcue.app.safety

/**
 * M-08: immutable block attribution (code + message + package actually hit) shared by the Live
 * frame guard, tool executor/bridge, batch tracker and audit sink. Keeping the package inside the
 * same object prevents a code from one block being paired with a package from another context.
 */
data class LiveBlock(
    val code: String,
    val message: String = "",
    val packageName: String = "",
    /** H5-06: actual receiver candidate packages from the chooser Intent (empty when unknown). */
    val receiverCandidates: List<String> = emptyList(),
) {
    companion object {
        const val UNKNOWN_PACKAGE: String = "unknown"
    }
}
