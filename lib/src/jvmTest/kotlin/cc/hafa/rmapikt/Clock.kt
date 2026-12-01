package cc.hafa.rmapikt

/** returns once the wall clock, which the core times edits by, has passed the current millisecond */
internal fun passMillisecond() {
    val start = System.currentTimeMillis()
    while (System.currentTimeMillis() <= start) Thread.onSpinWait()
}
