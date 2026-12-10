package com.selfpatch.app.odonata

import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.util.Locale
import java.util.zip.ZipFile

/**
 * Task 2 (ODONATA / t2-5, t2-6): File entropy / sideloaded APK auditor
 * and plaintext credential/config leak scanner (never logs raw secrets).
 */
object OdonataThreatAuditor {

    const val FLAG_HIGH_ENTROPY = 1 shl 0
    const val FLAG_SIDELOAD_APK = 1 shl 1
    const val FLAG_HIDDEN_EXEC = 1 shl 2
    const val FLAG_SECRET_LEAK = 1 shl 3

    enum class Rule(val id: Int, val severity: Int, val label: String) {
        HIGH_ENTROPY_BLOB(1, 2, "High-Entropy Unknown Payload"),
        SIDELOADED_APK(2, 2, "Sideloaded APK on Storage"),
        HIDDEN_EXECUTABLE(3, 3, "Hidden Executable / ELF Binary"),
        GOOGLE_API_KEY(4, 3, "Exposed Google API Key"),
        GITHUB_TOKEN(5, 3, "Exposed GitHub PAT"),
        CLOUD_SECRET_KEY(6, 3, "Exposed Cloud / LLM Secret Key"),
        PRIVATE_KEY_PEM(7, 3, "Exposed Private Key PEM"),
    }

    data class Finding(
        val path: String,
        val rule: Rule,
        val detail: String,
        val sha256: String,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("path", path)
            put("ruleId", rule.id)
            put("rule", rule.name)
            put("severity", rule.severity)
            put("label", rule.label)
            put("detail", detail)
            put("sha256", sha256)
        }
    }

    private val EXPECTED_COMPRESSED_EXT = setOf(
        "jpg", "jpeg", "png", "webp", "gif", "mp4", "mkv", "webm", "mp3", "ogg", "aac", "flac",
        "zip", "gz", "tar", "7z", "rar", "xz", "bz2", "zst", "apk", "aab", "jar", "aar",
        "tflite", "onnx", "wasm", "pdf", "woff", "woff2",
    )

    private val TEXT_SCAN_EXT = setOf(
        "env", "json", "properties", "yml", "yaml", "xml", "txt", "md",
        "sh", "ps1", "bat", "pem", "key", "cfg", "conf", "ini", "kt", "js", "html",
    )

    private val SECRET_RULES: List<Pair<Rule, Regex>> = listOf(
        Rule.GOOGLE_API_KEY to Regex("""AIza[0-9A-Za-z_\-]{35}"""),
        Rule.GITHUB_TOKEN to Regex("""(?:gh[pousr]_[0-9A-Za-z]{36,}|github_pat_[0-9A-Za-z_]{40,})"""),
        Rule.CLOUD_SECRET_KEY to Regex("""(?:sk-[0-9A-Za-z_\-]{20,}|AKIA[0-9A-Z]{16})"""),
        Rule.PRIVATE_KEY_PEM to Regex("""-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----"""),
    )

    fun auditFile(
        file: File,
        mode: Int,
        sizeBytes: Long,
        sha256: String,
        entropy: Double,
    ): Pair<Int, List<Finding>> {
        val findings = mutableListOf<Finding>()
        var flags = 0
        val name = file.name
        val lowerName = name.lowercase(Locale.US)
        val ext = lowerName.substringAfterLast('.', "")

        // 1. Sideloaded APK structural audit (t2-5)
        if (ext == "apk") {
            flags = flags or FLAG_SIDELOAD_APK
            val apkSummary = inspectApk(file)
            findings.add(
                Finding(
                    path = file.absolutePath,
                    rule = Rule.SIDELOADED_APK,
                    detail = apkSummary,
                    sha256 = sha256,
                ),
            )
        }

        // 2. Hidden dotfile executable / ELF magic check (t2-5)
        val isExecBit = (mode and 0b001001001) != 0
        val isElf = sizeBytes >= 4L && hasElfMagic(file)
        if ((lowerName.startsWith(".") && (isExecBit || isElf)) || (isElf && ext !in setOf("so", ""))) {
            flags = flags or FLAG_HIDDEN_EXEC
            findings.add(
                Finding(
                    path = file.absolutePath,
                    rule = Rule.HIDDEN_EXECUTABLE,
                    detail = "mode=0${Integer.toOctalString(mode and 0x1FF)} elf=$isElf size=$sizeBytes",
                    sha256 = sha256,
                ),
            )
        }

        // 3. High-entropy unknown blob check (t2-5)
        if (sizeBytes >= 4096L && entropy >= 7.55 && ext !in EXPECTED_COMPRESSED_EXT) {
            flags = flags or FLAG_HIGH_ENTROPY
            findings.add(
                Finding(
                    path = file.absolutePath,
                    rule = Rule.HIGH_ENTROPY_BLOB,
                    detail = "entropy=$entropy bits/B (packed/encrypted payload candidate)",
                    sha256 = sha256,
                ),
            )
        }

        // 4. Plaintext credential / config leak scan (t2-6)
        val shouldScanText = (ext in TEXT_SCAN_EXT || lowerName.startsWith(".env")) && sizeBytes in 1L..262_144L
        if (shouldScanText) {
            val leakFindings = scanTextForLeaks(file, sha256)
            if (leakFindings.isNotEmpty()) {
                flags = flags or FLAG_SECRET_LEAK
                findings.addAll(leakFindings)
            }
        }

        return flags to findings
    }

    private fun hasElfMagic(file: File): Boolean = runCatching {
        FileInputStream(file).use { inp ->
            val hdr = ByteArray(4)
            inp.read(hdr) == 4 &&
                hdr[0] == 0x7F.toByte() &&
                hdr[1] == 'E'.code.toByte() &&
                hdr[2] == 'L'.code.toByte() &&
                hdr[3] == 'F'.code.toByte()
        }
    }.getOrDefault(false)

    private fun inspectApk(file: File): String = runCatching {
        ZipFile(file).use { zf ->
            var dexCount = 0
            var soCount = 0
            var hasManifest = false
            val entries = zf.entries()
            while (entries.hasMoreElements()) {
                val e = entries.nextElement().name
                if (e == "AndroidManifest.xml") hasManifest = true
                else if (e.endsWith(".dex")) dexCount++
                else if (e.endsWith(".so")) soCount++
            }
            "manifest=$hasManifest dex=$dexCount nativeLibs=$soCount sizeKB=${file.length() / 1024}"
        }
    }.getOrElse { "unreadable_apk(${it.javaClass.simpleName})" }

    private fun scanTextForLeaks(file: File, sha256: String): List<Finding> {
        val out = mutableListOf<Finding>()
        val matchedRules = HashSet<Rule>()
        runCatching {
            file.bufferedReader(Charsets.UTF_8).useLines { lines ->
                var lineNo = 0
                for (ln in lines) {
                    lineNo++
                    if (lineNo > 4000) break
                    for ((rule, regex) in SECRET_RULES) {
                        if (rule !in matchedRules && regex.containsMatchIn(ln)) {
                            matchedRules.add(rule)
                            out.add(
                                Finding(
                                    path = file.absolutePath,
                                    rule = rule,
                                    detail = "Detected ${rule.label} at line $lineNo (value redacted)",
                                    sha256 = sha256,
                                ),
                            )
                        }
                    }
                }
            }
        }
        return out
    }
}
