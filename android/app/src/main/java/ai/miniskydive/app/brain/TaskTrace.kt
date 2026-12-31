package ai.miniskydive.app.brain

import org.json.JSONArray
import org.json.JSONObject

/** In-memory timing record of the latest task. Never written to disk or logcat because it can hold typed text. */
class TaskTrace(private val clock: () -> Long = System::currentTimeMillis) {
    private var goal = ""
    private var model = ""
    private var startedMs = 0L
    private var finishedMs = 0L
    private var taskId = 0
    private var events = JSONArray()

    /** Start recording a new task and drop the previous one. */
    @Synchronized
    fun begin(goal: String, model: String) {
        this.goal = goal
        this.model = model
        startedMs = clock()
        finishedMs = 0L
        taskId++
        events = JSONArray()
    }

    /** Record one event with its offset from the task start. */
    @Synchronized
    fun add(kind: String, detail: String = "", ok: Boolean = true) {
        if (startedMs == 0L || finishedMs != 0L) return
        events.put(JSONObject().put("ms", clock() - startedMs).put("kind", kind).put("detail", detail).put("ok", ok))
    }

    /** Mark the current task as finished. */
    @Synchronized
    fun finish() {
        if (startedMs != 0L && finishedMs == 0L) finishedMs = clock()
    }

    /** Return the task as JSON. `total_ms` is -1 while it is still running. */
    @Synchronized
    fun toJson(): String = JSONObject()
        .put("id", taskId)
        .put("goal", goal)
        .put("model", model)
        .put("total_ms", if (finishedMs == 0L) -1L else finishedMs - startedMs)
        .put("events", events)
        .toString()
}
