package com.drawingbuddy.core.navigation

object AppRoute {
    const val ARG_SESSION_ID = "sessionId"
    const val HOME = "home"
    const val EYE = "eye"
    const val VIEWER_PATTERN = "viewer?$ARG_SESSION_ID={$ARG_SESSION_ID}"
    const val SOLO_PATTERN = "solo?$ARG_SESSION_ID={$ARG_SESSION_ID}"

    fun viewer(sessionId: Long? = null): String =
        if (sessionId != null && sessionId > 0L) "viewer?$ARG_SESSION_ID=$sessionId" else "viewer"

    fun solo(sessionId: Long? = null): String =
        if (sessionId != null && sessionId > 0L) "solo?$ARG_SESSION_ID=$sessionId" else "solo"
}
