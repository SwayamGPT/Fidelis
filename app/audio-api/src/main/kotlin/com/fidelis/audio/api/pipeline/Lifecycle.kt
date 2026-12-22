package com.fidelis.audio.api.pipeline

/**
 * One device lifecycle for every output (Android USB, AAudio, Android mixer, WASAPI, Cast).
 * Platform adapters only translate their events into [Event]s; transitions live here, once.
 */
class DeviceLifecycle(initial: State = State.DISCONNECTED) {
    enum class State { DISCONNECTED, DISCOVERING, CAPABILITY_PROBING, AVAILABLE, OPENING, ACTIVE, PAUSED, RECOVERING, CLOSED }
    enum class Event { ATTACHED, PROBE_STARTED, PROBED, OPEN_REQUESTED, OPENED, OPEN_FAILED, PAUSE, RESUME, FAULT, RECOVERED, RECOVERY_FAILED, DETACHED, CLOSE }

    var state: State = initial; private set
    /** Every transition, for diagnostics. */
    val history = ArrayDeque<Pair<State, Event>>()

    /** Applies [e]; returns false (state unchanged) when it is not allowed in the current state. */
    fun on(e: Event): Boolean {
        val next = next(state, e) ?: return false
        history.addLast(state to e)
        while (history.size > 64) history.removeFirst()
        state = next
        return true
    }

    companion object {
        fun next(s: State, e: Event): State? = when (e) {
            // A device can disappear in any state; closing is always allowed.
            Event.DETACHED -> State.DISCONNECTED
            Event.CLOSE -> State.CLOSED
            else -> when (s) {
                State.DISCONNECTED, State.CLOSED -> if (e == Event.ATTACHED) State.DISCOVERING else null
                State.DISCOVERING -> if (e == Event.PROBE_STARTED) State.CAPABILITY_PROBING else null
                State.CAPABILITY_PROBING -> if (e == Event.PROBED) State.AVAILABLE else null
                State.AVAILABLE -> if (e == Event.OPEN_REQUESTED) State.OPENING else null
                State.OPENING -> when (e) { Event.OPENED -> State.ACTIVE; Event.OPEN_FAILED -> State.AVAILABLE; else -> null }
                State.ACTIVE -> when (e) { Event.PAUSE -> State.PAUSED; Event.FAULT -> State.RECOVERING; else -> null }
                State.PAUSED -> when (e) { Event.RESUME -> State.ACTIVE; Event.FAULT -> State.RECOVERING; else -> null }
                // A failed recovery pauses: playback never moves to another route on its own.
                State.RECOVERING -> when (e) { Event.RECOVERED -> State.ACTIVE; Event.RECOVERY_FAILED -> State.PAUSED; else -> null }
            }
        }
    }
}

/**
 * Focus and session behaviour, shared by every platform. Platforms map their callbacks to
 * [Event]s and carry out the [Action].
 */
object PlaybackPolicy {
    enum class Event { CALL_STARTED, CALL_ENDED, NAVIGATION_PROMPT, FOCUS_LOST, FOCUS_LOST_TRANSIENT, FOCUS_REGAINED, OUTPUT_REMOVED, BLUETOOTH_CONNECTED, APP_SUSPENDED, SECOND_INSTANCE,
        /** Another output appeared or disappeared while an exclusive stream (AAudio, WASAPI) plays. */
        ROUTE_CHANGED }
    enum class Action {
        /** Pause, and remember to resume if this was transient and we were playing. */
        PAUSE_TRANSIENT,
        PAUSE,
        RESUME_IF_PAUSED_BY_POLICY,
        /** Pause and never move to another output by itself. */
        PAUSE_NEVER_REROUTE,
        /** Hand exclusive outputs back and continue on the new route through the OS. */
        REOPEN_ON_NEW_ROUTE,
        CONTINUE_IN_BACKGROUND,
        FOCUS_EXISTING_INSTANCE,
    }

    /** Never ducks: lowering the level would change the samples. */
    fun decide(e: Event): Action = when (e) {
        Event.CALL_STARTED, Event.NAVIGATION_PROMPT, Event.FOCUS_LOST_TRANSIENT -> Action.PAUSE_TRANSIENT
        Event.CALL_ENDED, Event.FOCUS_REGAINED -> Action.RESUME_IF_PAUSED_BY_POLICY
        Event.FOCUS_LOST -> Action.PAUSE
        Event.OUTPUT_REMOVED, Event.ROUTE_CHANGED -> Action.PAUSE_NEVER_REROUTE
        Event.BLUETOOTH_CONNECTED -> Action.REOPEN_ON_NEW_ROUTE
        Event.APP_SUSPENDED -> Action.CONTINUE_IN_BACKGROUND
        Event.SECOND_INSTANCE -> Action.FOCUS_EXISTING_INSTANCE
    }
}
