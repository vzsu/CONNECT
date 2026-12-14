package dev.connect.ui.desktop

import dev.connect.api.model.MediaPeer
import dev.connect.api.model.NowPlaying

/** What the Island can ask for. The controller implements it against the local API; tests pass no-ops. */
interface IslandActions {
    fun control(session: NowPlaying, action: String)
    fun share(peer: MediaPeer)
    fun startDaemon()
    fun expand(open: Boolean)
}
