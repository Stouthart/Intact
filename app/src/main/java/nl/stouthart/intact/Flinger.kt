package nl.stouthart.intact

import java.io.BufferedReader

// ---- The mixer side: media.audio_flinger ----

/**
 * A track as an app hands it to Android: its app ([uid], absent from Android 14's table), whether it plays now, its
 * rate and usage (1: media). A [clip] is loaded whole beforehand (Android's static track), as a click or the moment of
 * silence a player keeps beside its music: never the music itself. [pid]: the process that plays it, by which Relay's
 * own track is told apart, on every Android.
 */
class Track(
    val uid: Int?, val active: Boolean, val hz: Int, val usage: Int, val clip: Boolean = false, val pid: Int? = null,
)

/**
 * An output thread: what Android calls it ([type]: MIXER, DIRECT, OFFLOAD, SPATIALIZER, BIT_PERFECT…), the devices it
 * plays to, and its tracks.
 */
class OutputThread(val type: String, val devices: List<String>, val tracks: List<Track>) {
    /** Mixed with whatever else plays, at its own rate: anything but a thread that passes one stream straight on. */
    val mixed get() = type == "MIXER" || type == "SPATIALIZER" || type == "DUPLICATING"
}

/** The output threads of the mixer's dump, as Relay reads them: which app plays where, at what rate. */
class Flinger(val outputs: List<OutputThread>)

// "  Id Active Client(pid/uid) Session Port Id S Flags Format Chn mask SRate ST Usg CT": a track's row, after the
// type column, which is empty for a normal track, one mark for another kind and two for a fast track of one sound
// ("F3 S"). The pid and uid may stand apart: "5190/  10255"; Android 14 prints only the pid. S is the track's state.
private val TRACK = Regex("""^\s+(?:[A-Z?][A-Z0-9?]*\s+){0,2}(\d+)\s+(yes|no)\s+(\d+)(?:/\s*(\d+))?\s+(\d+)\s+\d+\s+(\S+)\s+0x[0-9a-fA-F]+\s+([0-9a-fA-F]{8})\s+([0-9a-fA-F]{8})\s+(\d+)\s+\d+\s+([0-9a-fA-F]+)""")

private val DEVICE = Regex("""AUDIO_DEVICE_OUT_[A-Z0-9_]+""")
private val TRACKS = Regex("""^  (\d+) Tracks\b""")
private val SPACES = Regex("""\s+""")

/**
 * The output threads and their tracks in an audio_flinger dump: of each, only what Relay reads. Up to the first input
 * thread, as Android lists its output threads first: an input thread's tracks are what's recorded.
 */
fun parseFlinger(r: BufferedReader): Flinger? {
    val outputs = ArrayList<OutputThread>()
    var type: String? = null
    var devices = emptyList<String>()
    var tracks = ArrayList<Track>()
    var trackRows = 0
    fun close() {
        type?.let { outputs += OutputThread(it, devices, tracks) }
        type = null
    }
    while (true) {
        val l = r.readLine() ?: break
        // dumpsys's own line, "*** SERVICE '…' DUMP TIMEOUT (2000ms) EXPIRED ***": not every line searched for it.
        if (l.startsWith("*** ") && "DUMP TIMEOUT" in l) return null
        // The pattern only where a count can stand: about 25 to 150 of the 1,000 and more lines it was tried on.
        val count = if (type != null && l.length > 2 && l[2] in '0'..'9' && l.startsWith("  "))
            TRACKS.find(l)?.groupValues?.get(1)?.toIntOrNull() else null
        when {
            l.startsWith("Output thread ") -> {
                close()
                type = l.substringAfterLast('(').substringBefore(')')
                devices = emptyList()
                tracks = ArrayList()
                trackRows = 0
            }
            l.startsWith("Input thread ") || l.startsWith("Record thread ") -> break
            type != null && l.startsWith("  Output devices:") -> devices = ArrayList<String>().also { d ->
                val m = DEVICE.toPattern().matcher(l)
                while (m.find()) d += m.group()
            }
            count != null -> trackRows = count
            type != null && trackRows > 0 && l.startsWith("    ") -> {
                // The table has as many rows as its first line tells, its heading aside: a row that can't be read is
                // one of them, and is passed over, the music after it not; and what follows the table, as the
                // thread's log of earlier tracks, isn't taken for its rows.
                if (l.trimStart().startsWith("Type ")) continue
                trackRows--
                TRACK.find(l)?.let { m ->
                    val (_, active, pid, uid, _, state, _, _, rate, usage) = m.destructured
                    val owner = uid.toIntOrNull()
                    if (uid.isNotEmpty() && owner == null) return@let
                    val hz = rate.toIntOrNull() ?: return@let
                    val kind = usage.toIntOrNull(16) ?: return@let
                    // A track that is paused ("P"), or about to be ("p"), may be listed as playing for a moment more.
                    val plays = active == "yes" && state != "P" && state != "p"
                    // The table's Type, before the id: "S" for a static track, after "F1" and the like on a fast one.
                    val clip = "S" in l.substring(0, m.groups[1]!!.range.first).trim().split(SPACES)
                    tracks += Track(owner, plays, hz, kind, clip, pid.toIntOrNull())
                }
            }
            trackRows > 0 -> trackRows = 0
        }
    }
    close()
    return Flinger(outputs)
}
