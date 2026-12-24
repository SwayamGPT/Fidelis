package com.fidelis.dj

/** C11 feedback weights. */
object Feedback {
    /**
     * The feedback weight of one listen, or null when it is not feedback (INTERRUPTED, ERROR, unknown).
     * A skip in the first 30 s or 25 % is a strong dislike; a skip after 75 % is a weak one; between, the
     * spec gives no weight, so it is −0.5 (half way).
     */
    fun weight(l: Listen): Double? = when (l.ended) {
        Ended.COMPLETED_NATURAL -> if (l.replay) 1.5 else 1.0
        Ended.SOUGHT_AWAY -> 0.5          // sought, then completed
        Ended.SKIPPED -> when {
            l.seeks > 0 -> -0.5           // sought, then skipped
            l.msPlayed < 30_000 || (l.fraction ?: 1.0) < 0.25 -> -1.0
            (l.fraction ?: 0.0) > 0.75 -> -0.2
            else -> -0.5
        }
        Ended.STOPPED_BY_USER -> 0.0
        Ended.INTERRUPTED, Ended.ERROR, null -> null
    }

    /** A user's own choice adds interest by itself (decaying like the recent layer). */
    const val USER_CHOICE = 0.5
    const val FAVOURITE_TRACK = 2.0
    const val FAVOURITE_ARTIST_ALBUM = 0.5
}
