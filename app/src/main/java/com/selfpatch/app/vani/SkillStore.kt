package com.selfpatch.app.vani

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

private object JsonFile {
    fun read(f: File): JSONArray = runCatching { JSONArray(f.readText()) }.getOrDefault(JSONArray())

    fun write(f: File, a: JSONArray) {
        runCatching {
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(a.toString())
            if (!tmp.renameTo(f)) {
                f.writeText(a.toString())
                tmp.delete()
            }
        }
    }

    fun objects(a: JSONArray): List<JSONObject> = (0 until a.length()).mapNotNull { a.optJSONObject(it) }
}

data class SkillDef(
    val id: Long,
    val name: String,
    val pkg: String,
    val steps: List<Step>,
    val phrases: List<String> = emptyList(),
    val learnedAt: Long = 0,
    val version: Int = 1,
    val runs: Int = 0,
    val ok: Int = 0,
    val lastRun: Long = 0,
    val avgMs: Long = 0,
    val lastError: String = "",
) {
    val isDefined get() = steps.isNotEmpty()
    val inputs: List<String> get() = InputTemplate.variablesIn(steps)
    val risky: Boolean get() = Safety.isRisky(name, steps)

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("pkg", pkg)
        put("steps", StepJson.listToJson(steps))
        put("phrases", JSONArray(phrases))
        put("learnedAt", learnedAt)
        put("version", version)
        put("runs", runs)
        put("ok", ok)
        put("lastRun", lastRun)
        put("avgMs", avgMs)
        put("lastError", lastError)
    }

    companion object {
        fun fromJson(o: JSONObject): SkillDef? {
            val name = o.optString("name")
            if (name.isBlank()) return null
            val ph = o.optJSONArray("phrases")
            return SkillDef(
                id = o.optLong("id"),
                name = name,
                pkg = o.optString("pkg", "android"),
                steps = StepJson.listFromJson(o.optJSONArray("steps")),
                phrases = if (ph == null) emptyList() else (0 until ph.length()).map { ph.optString(it) }.filter { it.isNotBlank() },
                learnedAt = o.optLong("learnedAt"),
                version = o.optInt("version", 1),
                runs = o.optInt("runs"),
                ok = o.optInt("ok"),
                lastRun = o.optLong("lastRun"),
                avgMs = o.optLong("avgMs"),
                lastError = o.optString("lastError"),
            )
        }
    }
}

data class TaskRecord(
    val id: Long,
    val goal: String = "",
    val pkg: String? = null,
    val contact: String = "",
    val startedAt: Long = 0,
    val endedAt: Long = 0,
    val steps: List<Step> = emptyList(),
    val savedAs: String = "",
    val actionId: Long = 0,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("goal", goal)
        pkg?.let { put("pkg", it) }
        put("contact", contact)
        put("startedAt", startedAt)
        put("endedAt", endedAt)
        put("steps", StepJson.listToJson(steps))
        put("savedAs", savedAs)
        put("actionId", actionId)
    }

    companion object {
        fun fromJson(o: JSONObject): TaskRecord = TaskRecord(
            id = o.optLong("id"),
            goal = o.optString("goal"),
            pkg = if (o.has("pkg") && !o.isNull("pkg")) o.optString("pkg").ifBlank { null } else null,
            contact = o.optString("contact"),
            startedAt = o.optLong("startedAt"),
            endedAt = o.optLong("endedAt"),
            steps = StepJson.listFromJson(o.optJSONArray("steps")),
            savedAs = o.optString("savedAs"),
            actionId = o.optLong("actionId"),
        )
    }
}

object SkillStore {
    private val lock = Any()
    private fun file(c: Context) = File(c.filesDir, "skills.json")

    fun load(c: Context): List<SkillDef> = synchronized(lock) {
        JsonFile.objects(JsonFile.read(file(c))).mapNotNull { SkillDef.fromJson(it) }
    }

    private fun writeAll(c: Context, list: List<SkillDef>) {
        JsonFile.write(file(c), JSONArray().apply { list.forEach { put(it.toJson()) } })
    }

    fun upsert(c: Context, skill: SkillDef): SkillDef = synchronized(lock) {
        val all = load(c)
        val id = if (skill.id != 0L) skill.id else System.currentTimeMillis()
        val old = all.firstOrNull { it.id == id }
        val saved = skill.copy(
            id = id,
            learnedAt = old?.learnedAt?.takeIf { it > 0 } ?: System.currentTimeMillis(),
            version = (old?.version ?: 0) + 1,
            runs = old?.runs ?: skill.runs,
            ok = old?.ok ?: skill.ok,
            lastRun = old?.lastRun ?: skill.lastRun,
            avgMs = old?.avgMs ?: skill.avgMs,
            lastError = "",
        )
        writeAll(c, all.filter { it.id != id } + saved)
        saved
    }

    fun ran(c: Context, id: Long, ok: Boolean, ms: Long, err: String) = synchronized(lock) {
        val all = load(c)
        val m = all.firstOrNull { it.id == id } ?: return@synchronized
        val nextOk = m.ok + if (ok) 1 else 0
        val nextAvg = if (ok) (m.avgMs * m.ok + ms) / nextOk else m.avgMs
        val updated = m.copy(
            runs = m.runs + 1,
            ok = nextOk,
            lastRun = System.currentTimeMillis(),
            avgMs = nextAvg,
            lastError = if (ok) "" else err.take(160),
        )
        writeAll(c, all.filter { it.id != id } + updated)
    }

    fun forget(c: Context, id: Long): Boolean = synchronized(lock) {
        val all = load(c)
        val kept = all.filter { it.id != id }
        if (kept.size == all.size) return@synchronized false
        writeAll(c, kept)
        true
    }
}

object TaskJournal {
    private const val MAX = 40
    private val lock = Any()
    private fun file(c: Context) = File(c.filesDir, "live_tasks.json")

    private fun read(c: Context): List<TaskRecord> =
        JsonFile.objects(JsonFile.read(file(c))).map { TaskRecord.fromJson(it) }

    private fun write(c: Context, list: List<TaskRecord>) {
        JsonFile.write(file(c), JSONArray().apply { list.forEach { put(it.toJson()) } })
    }

    fun load(c: Context): List<TaskRecord> = synchronized(lock) { read(c) }

    fun upsert(c: Context, r: TaskRecord) = synchronized(lock) {
        write(c, (listOf(r) + read(c).filter { it.id != r.id }).sortedByDescending { it.startedAt }.take(MAX))
    }

    fun latestUnsaved(c: Context): TaskRecord? = load(c).firstOrNull { it.steps.isNotEmpty() && it.savedAs.isBlank() }

    fun find(c: Context, q: String): TaskRecord? {
        val n = q.trim().lowercase()
        return load(c).firstOrNull {
            it.steps.isNotEmpty() && (
                it.goal.lowercase().contains(n) ||
                    it.contact.lowercase().contains(n) ||
                    it.savedAs.lowercase().contains(n)
                )
        }
    }

    fun markSaved(c: Context, id: Long, name: String, actionId: Long, contact: String) = synchronized(lock) {
        val all = read(c)
        val r = all.firstOrNull { it.id == id } ?: return@synchronized
        write(c, all.map { if (it.id == id) r.copy(savedAs = name, actionId = actionId, contact = contact.ifBlank { r.contact }) else it })
    }

    fun rename(c: Context, actionId: Long, name: String) = synchronized(lock) {
        write(c, read(c).map { if (it.actionId == actionId) it.copy(savedAs = name) else it })
    }

    fun clear(c: Context) = synchronized(lock) { runCatching { file(c).delete() } }

    fun summary(l: List<TaskRecord>, limit: Int = 8): String {
        val fmt = SimpleDateFormat("d MMM HH:mm", Locale.getDefault())
        return l.filter { it.steps.isNotEmpty() }.take(limit).joinToString("\n") { r ->
            "- ${fmt.format(Date(r.startedAt))} | ${r.goal.ifBlank { "(untitled)" }.take(80)}" +
                (r.pkg?.let { " | app $it" } ?: "") +
                (if (r.contact.isNotBlank()) " | for ${r.contact}" else "") +
                " | ${r.steps.size} steps" +
                (if (r.savedAs.isNotBlank()) " | saved as \"${r.savedAs}\"" else " | not saved yet")
        }
    }
}

class SkillTrace(private val ctx: Context) {
    private var cur: TaskRecord? = null
    private val io = Executors.newSingleThreadExecutor()
    @Volatile var hint: String = ""
    val goal: String get() = cur?.goal.orEmpty()
    val startPkg: String? get() = cur?.pkg

    private fun persist(r: TaskRecord) {
        if (r.steps.isNotEmpty()) io.execute { TaskJournal.upsert(ctx, r) }
    }

    @Synchronized fun begin(goal: String, pkg: String?, contact: String = "") {
        close()
        val now = System.currentTimeMillis()
        cur = TaskRecord(id = now, goal = goal.take(120), pkg = pkg, contact = contact.trim(), startedAt = now)
    }

    @Synchronized fun add(s: Step, pkg: String?) {
        val now = System.currentTimeMillis()
        val c = cur ?: TaskRecord(id = now, goal = hint.take(120), pkg = pkg, startedAt = now)
        val next = c.copy(
            pkg = if (c.steps.isEmpty() && c.pkg == null) pkg else c.pkg,
            goal = c.goal.ifBlank { hint.take(120) },
            steps = c.steps + s,
        )
        cur = next
        persist(next)
    }

    @Synchronized fun snapshot(): List<Step> = cur?.steps.orEmpty()
    @Synchronized fun size(): Int = cur?.steps?.size ?: 0
    @Synchronized fun recall(): TaskRecord? = cur?.takeIf { it.steps.isNotEmpty() } ?: TaskJournal.latestUnsaved(ctx)

    @Synchronized fun markSaved(r: TaskRecord, name: String, actionId: Long, contact: String) {
        val done = r.copy(savedAs = name, actionId = actionId, contact = contact.ifBlank { r.contact })
        if (cur?.id == r.id) {
            cur = done
            persist(done)
        } else {
            io.execute { TaskJournal.markSaved(ctx, r.id, name, actionId, contact) }
        }
    }

    @Synchronized fun close() {
        cur?.let { if (it.steps.isNotEmpty()) persist(it.copy(endedAt = System.currentTimeMillis())) }
        cur = null
    }

    @Synchronized fun clear() = close()
}

object SkillCompiler {
    private val launcherLike = Regex("launcher|systemui|home", RegexOption.IGNORE_CASE)

    fun compact(raw: List<Step>, startPkg: String?): List<Step> {
        val out = ArrayList<Step>()
        for (s in raw) {
            val last = out.lastOrNull()
            if (s.type == StepType.LAUNCH && last?.type == StepType.LAUNCH && last.value == s.value) continue
            if (s.type == StepType.SET_TEXT && last?.type == StepType.SET_TEXT && last.target == s.target && !s.mode.equals("append", true)) {
                out[out.lastIndex] = s
                continue
            }
            out += s
        }
        if (out.firstOrNull()?.type != StepType.LAUNCH && !startPkg.isNullOrBlank() && !launcherLike.containsMatchIn(startPkg)) {
            out.add(0, Step(StepType.LAUNCH, value = startPkg, timeoutMs = 8000, retries = 0))
        }
        return out
    }

    fun templatize(steps: List<Step>, vars: Map<String, String>): List<Step> {
        val pairs = vars.filter { it.key.isNotBlank() && it.value.isNotBlank() }.entries.sortedByDescending { it.value.length }
        fun sub(s: String?): String? {
            var t = s ?: return null
            for ((k, v) in pairs) t = t.replace(v, "{${k.trim()}}", ignoreCase = true)
            return t
        }
        return steps.map { st ->
            st.copy(
                value = if (st.type == StepType.LAUNCH) st.value else sub(st.value),
                target = st.target?.copy(text = sub(st.target.text), contentDesc = sub(st.target.contentDesc)),
            )
        }
    }
}

class SkillRun(val ok: Boolean, val note: String, val failedStep: Int = -1, val ms: Long = 0)

class SkillEngine(private val ctx: Context) {
    private fun norm(s: String) =
        s.lowercase().replace(Regex("[^\\p{L}\\p{N}{} ]"), " ").replace(Regex("\\s+"), " ").trim()

    @Volatile private var lastSavedId = 0L

    private fun draftName(r: TaskRecord): String {
        val time = SimpleDateFormat("d MMM HH:mm", Locale.getDefault()).format(Date(r.startedAt.takeIf { it > 0 } ?: System.currentTimeMillis()))
        return (r.goal.trim().take(32).ifBlank { "Task" }) + " ($time)"
    }

    fun save(name: String, phrases: List<String>, vars: Map<String, String>, trace: SkillTrace): String {
        val rec = trace.recall() ?: return "Nothing to save: no successful screen actions have been recorded yet."
        val draft = name.isBlank()
        val clean = if (draft) draftName(rec) else name.trim()
        val steps = SkillCompiler.templatize(SkillCompiler.compact(rec.steps, rec.pkg), vars)
        if (steps.isEmpty()) return "Nothing to save: no successful screen actions were recorded."
        val pkg = steps.firstOrNull { it.type == StepType.LAUNCH }?.value ?: rec.pkg ?: "android"
        val existing = SkillStore.load(ctx).firstOrNull { norm(it.name) == norm(clean) }
        val ph = (phrases + if (draft) emptyList() else listOf(clean)).map { it.trim() }.filter { it.isNotEmpty() }
        val saved = SkillStore.upsert(
            ctx,
            SkillDef(
                id = existing?.id ?: 0L,
                name = clean,
                pkg = existing?.pkg ?: pkg,
                steps = steps,
                phrases = ((existing?.phrases.orEmpty()) + ph).distinctBy { norm(it) },
            ),
        )
        lastSavedId = saved.id
        val contact = rec.contact.ifBlank {
            vars.entries.firstOrNull { k -> listOf("contact", "name", "person", "to").any { k.key.contains(it, true) } }?.value.orEmpty()
        }
        trace.markSaved(rec, clean, saved.id, contact)
        trace.clear()
        val vs = InputTemplate.variablesIn(steps)
        val info = "${steps.size} steps" + (if (vs.isNotEmpty()) "; inputs: ${vs.joinToString()}" else "")
        return if (draft) "Saved right away as \"$clean\" ($info). Ask what to call it, then call rename_skill."
        else (if (existing != null) "Updated" else "Saved") + " skill \"$clean\" ($info)."
    }

    fun rename(oldName: String, newName: String): String {
        val n = newName.trim()
        if (n.isEmpty()) return "rename_skill needs the new name."
        val all = SkillStore.load(ctx)
        val target = (if (oldName.isBlank()) {
            val id = lastSavedId.takeIf { it != 0L }
                ?: TaskJournal.load(ctx).filter { it.actionId != 0L }.maxByOrNull { maxOf(it.endedAt, it.startedAt) }?.actionId
            all.firstOrNull { it.id == id }
        } else find(oldName)) ?: return "No saved skill to rename."
        if (all.any { it.id != target.id && norm(it.name) == norm(n) }) return "A skill named \"$n\" already exists."
        val phrases = (target.phrases.filter { norm(it) != norm(target.name) } + n).distinctBy { norm(it) }
        SkillStore.upsert(ctx, target.copy(name = n, phrases = phrases))
        TaskJournal.rename(ctx, target.id, n)
        lastSavedId = target.id
        return "Saved as \"$n\"."
    }

    fun forget(name: String): String {
        val s = find(name) ?: return "No saved skill matches \"$name\"."
        SkillStore.forget(ctx, s.id)
        return "Forgot skill \"${s.name}\"."
    }

    fun recentTask(q: String): TaskRecord? =
        if (q.isBlank()) TaskJournal.load(ctx).firstOrNull { it.steps.isNotEmpty() } else TaskJournal.find(ctx, q)

    fun catalog(): String {
        val usable = SkillStore.load(ctx).filter { it.isDefined }.sortedByDescending { it.lastRun }.take(60)
        if (usable.isEmpty()) return ""
        return usable.joinToString("\n") { a ->
            "- ${a.name}" +
                (if (a.inputs.isNotEmpty()) " (inputs: ${a.inputs.joinToString()})" else "") +
                (a.phrases.filter { norm(it) != norm(a.name) }.take(3).takeIf { it.isNotEmpty() }?.let { " | also: " + it.joinToString(" / ") } ?: "") +
                (if (a.risky) " [asks confirmation]" else "") +
                (if (a.runs > 0) " [${a.ok}/${a.runs} ok]" else "")
        }
    }

    fun find(q: String): SkillDef? {
        val all = SkillStore.load(ctx)
        val n = norm(q)
        if (n.isBlank()) return null
        all.firstOrNull { norm(it.name) == n }?.let { return it }
        all.firstOrNull { a -> a.phrases.any { norm(it) == n } }?.let { return it }
        return all.firstOrNull {
            val nm = norm(it.name)
            nm.length > 3 && (nm.contains(n) || n.contains(nm))
        }
    }

    suspend fun run(a: SkillDef, inputs: Map<String, String>, driver: ScreenDriver, onStep: (String) -> Unit = {}): SkillRun {
        val t0 = System.currentTimeMillis()
        var failed = -1
        val total = a.steps.size
        val ex = StepExecutor(driver, pollMs = 100, settleStableMs = 250, failOnNoEffect = false)
        val err = ex.run(a.steps, inputs) { e ->
            when (e) {
                is StepEvent.Started -> onStep("${a.name} ${e.index + 1}/$total")
                is StepEvent.Failed -> failed = e.index
                else -> {}
            }
        }
        val ms = System.currentTimeMillis() - t0
        SkillStore.ran(ctx, a.id, err == null, ms, err ?: "")
        return if (err == null) SkillRun(true, "Skill \"${a.name}\" finished in ${ms} ms.", ms = ms)
        else SkillRun(false, err, failed, ms)
    }
}
