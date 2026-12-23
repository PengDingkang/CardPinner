package org.hdhmc.cardpinner.hook

/**
 * Describes [error] by exception class names only. Messages thrown by tsmclient code may contain
 * card data, so they never reach the log.
 */
internal fun describeError(error: Throwable?): String {
    if (error == null) return "none"
    val root = generateSequence(error) { it.cause }.take(8).last()
    return if (root === error) error.javaClass.name else "${error.javaClass.name} <- ${root.javaClass.name}"
}
