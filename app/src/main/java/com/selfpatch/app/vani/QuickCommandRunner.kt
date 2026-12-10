package com.selfpatch.app.vani

import android.content.Context
import com.selfpatch.app.MyAccessibilityService
import org.json.JSONObject

object QuickCommandRunner {

    suspend fun run(ctx: Context, rawCommand: String): String {
        val t0 = System.currentTimeMillis()
        when (rawCommand.trim().lowercase()) {
            "flash on" -> return try {
                val note = SystemControl.flashFast(ctx, true)
                resultJson(true, "tier0", "flash", note, System.currentTimeMillis() - t0)
            } catch (e: Exception) {
                resultJson(false, "tier0", "flash", e.message ?: "Flash error", System.currentTimeMillis() - t0)
            }
            "flash off" -> return try {
                val note = SystemControl.flashFast(ctx, false)
                resultJson(true, "tier0", "flash", note, System.currentTimeMillis() - t0)
            } catch (e: Exception) {
                resultJson(false, "tier0", "flash", e.message ?: "Flash error", System.currentTimeMillis() - t0)
            }
        }
        val svc = MyAccessibilityService.instance
            ?: return resultJson(false, "error", "", "Accessibility service is not enabled.", 0)
        val driver = svc.driver()
        val norm = LocalControls.normalize(rawCommand)
        if (norm.isBlank()) return resultJson(false, "none", "", "Empty command.", 0)

        LocalControls.match(norm)?.let { ctrl ->
            return try {
                val note = executeControl(ctx, driver, ctrl)
                val out = ctrl.say.ifBlank { note }
                resultJson(true, "fast", ctrl.tool, out, System.currentTimeMillis() - t0)
            } catch (e: StepFailure) {
                resultJson(false, "fast", ctrl.tool, e.message ?: "Command failed", System.currentTimeMillis() - t0)
            } catch (e: Exception) {
                resultJson(false, "fast", ctrl.tool, e.message ?: "Command error", System.currentTimeMillis() - t0)
            }
        }

        val skills = SkillEngine(ctx)
        skills.find(norm)?.let { skill ->
            if (skill.inputs.isEmpty()) {
                val res = skills.run(skill, emptyMap(), driver)
                return resultJson(res.ok, "skill", skill.name, res.note, res.ms)
            }
        }

        return resultJson(
            false,
            "none",
            "",
            "No local fast-path or saved skill matched \"$rawCommand\".",
            System.currentTimeMillis() - t0,
        )
    }

    suspend fun executeControl(ctx: Context, driver: ScreenDriver, ctrl: LocalControls.Control): String {
        val a = ctrl.args
        val ex = StepExecutor(driver, failOnNoEffect = false)
        return when (ctrl.tool) {
            "system_action" -> driver.system(a["key"].orEmpty(), a["value"].orEmpty())
            "global_action" -> {
                val act = a["action"].orEmpty()
                if (!driver.global(act)) throw StepFailure("Global action \"$act\" was rejected")
                "Action: $act"
            }
            "open_settings" -> driver.system("open_settings", a["page"].orEmpty())
            "launch_app" -> {
                val q = a["appName"].orEmpty()
                val pkg = AppResolver.resolve(ctx, q) ?: throw StepFailure("No installed app matches \"$q\"")
                ex.runStep(Step(StepType.LAUNCH, value = pkg, timeoutMs = 8000, retries = 0))
            }
            "close_app" -> {
                val q = a["appName"].orEmpty()
                val pkg = AppResolver.resolve(ctx, q) ?: throw StepFailure("No installed app matches \"$q\"")
                driver.system("close_app", pkg)
            }
            "scroll" -> ex.runStep(
                Step(StepType.SCROLL, value = a["direction"] ?: "down", mode = a["mode"], retries = 0),
            )
            "clipboard" -> ex.runStep(
                Step(StepType.SELECT_TEXT, value = a["action"] ?: "copy", retries = 0),
            )
            "select_text" -> ex.runStep(
                Step(StepType.SELECT_TEXT, value = a["op"] ?: "all", retries = 0),
            )
            "call" -> SystemControl.call(ctx, a["number"].orEmpty())
            else -> throw StepFailure("Unsupported fast-path tool: ${ctrl.tool}")
        }
    }

    suspend fun snapshot(settle: Boolean = false): String {
        val svc = MyAccessibilityService.instance
            ?: return "error: accessibility service is not enabled"
        return ScreenChange.describe(svc.driver(), settle = settle)
    }

    private fun resultJson(ok: Boolean, tier: String, tool: String, note: String, ms: Long): String =
        JSONObject().apply {
            put("ok", ok)
            put("tier", tier)
            put("tool", tool)
            put("note", note)
            put("ms", ms)
        }.toString()
}
