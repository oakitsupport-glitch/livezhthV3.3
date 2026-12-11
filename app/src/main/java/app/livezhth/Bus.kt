package app.livezhth

import kotlinx.coroutines.flow.MutableStateFlow

data class Line(val id: Long, val zh: String, val th: String, val low: Boolean, val done: Boolean)

/** Everything the screen and the notification show. The service writes, the UI reads. */
object Bus {
    val lines = MutableStateFlow<List<Line>>(emptyList())
    val status = MutableStateFlow("หยุดอยู่")
    val running = MutableStateFlow(false)
    val paused = MutableStateFlow(false)
    val error = MutableStateFlow("")
    val level = MutableStateFlow(0f)
    val route = MutableStateFlow("")
    /** why the last piece of sound was skipped / what is happening (shown in small grey text) */
    val hint = MutableStateFlow("")
}
