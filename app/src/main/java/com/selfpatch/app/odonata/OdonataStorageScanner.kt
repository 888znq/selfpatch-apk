package com.selfpatch.app.odonata

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import com.selfpatch.app.cerberus.PrivacySafeZone
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Task 2 (ODONATA / t2-1, t2-2): Multi-threaded POSIX lstat file scanner
 * combining All-Files access (MANAGE_EXTERNAL_STORAGE) with app-private roots.
 */
object OdonataStorageScanner {

    private const val MAX_HASH_BYTES = 16L * 1024L * 1024L // 16 MB cap per file
    private const val MAX_FILES_PER_SCAN = 25_000

    private val SKIP_DIR_NAMES = setOf(
        ".git", ".gradle", ".cxx", ".idea", "build", ".thumbnails", ".cache", "cache", "code_cache",
    )

    data class ScanSummary(
        val runId: Long,
        val mode: String,
        val hasAllFilesAccess: Boolean,
        val rootsScanned: List<String>,
        val scannedFiles: Int,
        val unchangedFiles: Int,
        val newOrModifiedFiles: Int,
        val deletedFiles: Int,
        val skippedSymlinks: Int,
        val totalBytesHashed: Long,
        val durationMs: Long,
        val findings: List<OdonataThreatAuditor.Finding>,
        val totalIndexedCount: Long,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("runId", runId)
            put("mode", mode)
            put("hasAllFilesAccess", hasAllFilesAccess)
            put("rootsScanned", JSONArray(rootsScanned))
            put("scannedFiles", scannedFiles)
            put("unchangedFiles", unchangedFiles)
            put("newOrModifiedFiles", newOrModifiedFiles)
            put("deletedFiles", deletedFiles)
            put("skippedSymlinks", skippedSymlinks)
            put("totalBytesHashed", totalBytesHashed)
            put("durationMs", durationMs)
            put("findingCount", findings.size)
            put("totalIndexedCount", totalIndexedCount)
            put(
                "findings",
                JSONArray().apply {
                    findings.take(50).forEach { put(it.toJson()) }
                },
            )
        }
    }

    fun hasAllFilesAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)
        } else {
            true
        }

    fun resolveRoots(ctx: Context, mode: String): List<File> {
        val roots = LinkedHashMap<String, File>()
        fun addIfDir(f: File?) {
            if (f != null && f.exists() && f.isDirectory) {
                roots[f.absolutePath] = f
            }
        }
        addIfDir(ctx.filesDir)
        ctx.getExternalFilesDir(null)?.let { addIfDir(it) }

        if (mode.equals("full", ignoreCase = true) && hasAllFilesAccess()) {
            @Suppress("DEPRECATION")
            val ext = runCatching { Environment.getExternalStorageDirectory() }.getOrNull()
            addIfDir(ext)
        }
        return roots.values.toList()
    }

    fun scan(ctx: Context, mode: String = "quick"): ScanSummary {
        val t0 = SystemClock.elapsedRealtime()
        val runId = System.currentTimeMillis()
        val index = OdonataInodeIndex(ctx)
        val roots = resolveRoots(ctx, mode)
        val rootPaths = roots.map { it.absolutePath }

        val candidateFiles = ArrayList<File>(1024)
        val skippedSymlinks = AtomicInteger(0)

        fun walkPosix(dir: File, depth: Int) {
            if (depth > 14 || candidateFiles.size >= MAX_FILES_PER_SCAN) return
            val children = dir.listFiles() ?: return
            for (child in children) {
                if (candidateFiles.size >= MAX_FILES_PER_SCAN) break
                val name = child.name
                val lower = name.lowercase(Locale.US)
                if (lower in SKIP_DIR_NAMES) continue

                val st = runCatching { Os.lstat(child.absolutePath) }.getOrNull() ?: continue
                if (OsConstants.S_ISLNK(st.st_mode)) {
                    skippedSymlinks.incrementAndGet()
                    continue
                }
                if (OsConstants.S_ISDIR(st.st_mode)) {
                    // Never descend into Android/data or Android/obb protected trees
                    val abs = child.absolutePath
                    if (abs.endsWith("/Android/data") || abs.endsWith("/Android/obb")) continue
                    walkPosix(child, depth + 1)
                } else if (OsConstants.S_ISREG(st.st_mode)) {
                    // Skip Cerberus Safe-Zone blocked package artifacts
                    if (PrivacySafeZone.isBlockedPackage(lower)) continue
                    candidateFiles.add(child)
                }
            }
        }

        roots.forEach { walkPosix(it, 0) }

        val unchanged = AtomicInteger(0)
        val modified = AtomicInteger(0)
        val bytesHashed = AtomicLong(0L)
        val allFindings = java.util.Collections.synchronizedList(mutableListOf<OdonataThreatAuditor.Finding>())

        val pool = Executors.newFixedThreadPool(2) { r ->
            Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                r.run()
            }, "OdonataWorker")
        }

        try {
            val tasks = candidateFiles.map { file ->
                Callable {
                    val abs = file.absolutePath
                    val st = runCatching { Os.lstat(abs) }.getOrNull() ?: return@Callable
                    val ino = st.st_ino
                    val dev = st.st_dev
                    val mtime = st.st_mtime
                    val size = st.st_size
                    val modeBits = st.st_mode

                    val prev = index.getEntry(abs)
                    if (prev != null &&
                        prev.inode == ino &&
                        prev.dev == dev &&
                        prev.mtimeSec == mtime &&
                        prev.sizeBytes == size
                    ) {
                        index.markSeen(abs, runId)
                        unchanged.incrementAndGet()
                        return@Callable
                    }

                    val dig = runCatching { OdonataHasher.hashAndEntropy(file, MAX_HASH_BYTES) }.getOrNull()
                        ?: return@Callable
                    bytesHashed.addAndGet(dig.bytesRead)

                    val (flags, findings) = OdonataThreatAuditor.auditFile(
                        file = file,
                        mode = modeBits,
                        sizeBytes = size,
                        sha256 = dig.sha256,
                        entropy = dig.entropy,
                    )
                    if (findings.isNotEmpty()) {
                        allFindings.addAll(findings)
                    }

                    index.upsert(
                        OdonataInodeIndex.IndexedEntry(
                            path = abs,
                            inode = ino,
                            dev = dev,
                            mtimeSec = mtime,
                            sizeBytes = size,
                            sha256 = dig.sha256,
                            entropy = dig.entropy,
                            flags = flags,
                            lastSeenRun = runId,
                        ),
                    )
                    modified.incrementAndGet()
                }
            }
            pool.invokeAll(tasks)
        } finally {
            pool.shutdown()
        }

        val deleted = index.pruneDeletedUnder(rootPaths, runId)
        val elapsed = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)

        return ScanSummary(
            runId = runId,
            mode = mode,
            hasAllFilesAccess = hasAllFilesAccess(),
            rootsScanned = rootPaths,
            scannedFiles = candidateFiles.size,
            unchangedFiles = unchanged.get(),
            newOrModifiedFiles = modified.get(),
            deletedFiles = deleted.size,
            skippedSymlinks = skippedSymlinks.get(),
            totalBytesHashed = bytesHashed.get(),
            durationMs = elapsed,
            findings = allFindings.toList(),
            totalIndexedCount = index.totalCount(),
        )
    }
}
