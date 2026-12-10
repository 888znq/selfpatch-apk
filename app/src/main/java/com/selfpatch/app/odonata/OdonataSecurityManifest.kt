package com.selfpatch.app.odonata

import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.Base64
import com.selfpatch.app.cerberus.CerberusDeviceProfile
import com.selfpatch.app.cerberus.CerberusGates
import com.selfpatch.app.cerberus.CerberusVault
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Task 2 (ODONATA / t2-8, t2-9): Compact binary security manifest encoder
 * signed with CerberusVault HMAC-SHA256 + cross-device diff & Firebase RTDB sync.
 */
object OdonataSecurityManifest {

    private const val MAGIC = "ODN1"
    private const val FORMAT_VERSION = 1
    private const val PREFS = "odonata_manifest_state"
    private const val VAULT_HMAC_KEY = "odonata_manifest_hmac_hex"
    private const val RTDB_BASE = "https://system-data-bf026-default-rtdb.asia-southeast1.firebasedatabase.app"

    data class BuiltManifest(
        val deviceId: String,
        val generatedAtSec: Long,
        val rootHashHex: String,
        val binaryBase64: String,
        val binaryBytesLen: Int,
        val hmacHex: String,
        val summaryJson: JSONObject,
    )

    fun deviceId(ctx: Context): String {
        val androidId = runCatching {
            Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull().orEmpty().ifBlank { "unknown" }
        val model = Build.MODEL.orEmpty().replace(Regex("[^A-Za-z0-9_-]"), "_")
        return "${model}_${androidId.take(8)}"
    }

    private fun getOrCreateHmacKey(ctx: Context): ByteArray {
        val vault = CerberusVault.get(ctx)
        val existing = vault.getSecret(VAULT_HMAC_KEY)
        if (existing.length == 64) {
            return existing.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        }
        val raw = ByteArray(32)
        SecureRandom().nextBytes(raw)
        val hex = OdonataHasher.toHex(raw)
        vault.putSecret(VAULT_HMAC_KEY, hex)
        return raw
    }

    private fun hmacSha256Hex(key: ByteArray, data: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return OdonataHasher.toHex(mac.doFinal(data))
    }

    fun computeRootHash(digests: List<Pair<String, String>>): ByteArray {
        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        for ((path, sha) in digests) {
            dos.writeUTF(path)
            dos.writeUTF(sha)
        }
        dos.flush()
        return OdonataHasher.sha256Bytes(baos.toByteArray())
    }

    fun buildAndPersist(ctx: Context, scan: OdonataStorageScanner.ScanSummary): BuiltManifest {
        val index = OdonataInodeIndex(ctx)
        val digests = index.allSortedDigests(2000)
        val rootHash = computeRootHash(digests)
        val rootHashHex = OdonataHasher.toHex(rootHash)
        val cerberusScore = CerberusGates.score(ctx)
        val nowSec = System.currentTimeMillis() / 1000L

        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        dos.write(MAGIC.toByteArray(Charsets.US_ASCII))
        dos.writeByte(FORMAT_VERSION)
        val flags = (if (scan.hasAllFilesAccess) 1 else 0) or (if (scan.findings.isNotEmpty()) 2 else 0)
        dos.writeByte(flags)
        dos.writeLong(nowSec)
        dos.writeShort(cerberusScore.first)
        dos.writeShort(cerberusScore.second)
        dos.writeInt(scan.totalIndexedCount.toInt())
        dos.writeInt(scan.newOrModifiedFiles)
        dos.writeInt(scan.deletedFiles)
        val cappedFindings = scan.findings.take(64)
        dos.writeShort(cappedFindings.size)
        dos.write(rootHash)

        for (f in cappedFindings) {
            dos.writeByte(f.rule.severity)
            dos.writeByte(f.rule.id)
            val pBytes = f.path.toByteArray(Charsets.UTF_8)
            dos.writeShort(pBytes.size.coerceAtMost(4096))
            dos.write(pBytes, 0, pBytes.size.coerceAtMost(4096))
            val shaBytes = if (f.sha256.length == 64) {
                f.sha256.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            } else {
                ByteArray(32)
            }
            dos.write(shaBytes)
        }
        dos.flush()

        val rawBin = baos.toByteArray()
        val b64 = Base64.encodeToString(rawBin, Base64.NO_WRAP)
        val hmac = hmacSha256Hex(getOrCreateHmacKey(ctx), rawBin)
        val devId = deviceId(ctx)

        val prefs = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val prevRoot = prefs.getString("last_root_hash", "") ?: ""
        val rootChanged = prevRoot.isNotEmpty() && prevRoot != rootHashHex
        prefs.edit()
            .putString("last_root_hash", rootHashHex)
            .putString("last_manifest_b64", b64)
            .putString("last_hmac", hmac)
            .putLong("last_built_sec", nowSec)
            .apply()

        val summary = JSONObject().apply {
            put("magic", MAGIC)
            put("version", FORMAT_VERSION)
            put("deviceId", devId)
            put("deviceTag", CerberusDeviceProfile.shortTag(ctx))
            put("generatedAtSec", nowSec)
            put("binaryBytes", rawBin.size)
            put("rootHash", rootHashHex)
            put("previousRootHash", prevRoot)
            put("rootDrifted", rootChanged)
            put("hmacSha256", hmac)
            put("cerberusGranted", cerberusScore.first)
            put("cerberusTotal", cerberusScore.second)
            put("indexedFiles", scan.totalIndexedCount)
            put("newOrModified", scan.newOrModifiedFiles)
            put("deleted", scan.deletedFiles)
            put("findingCount", scan.findings.size)
            put("findings", JSONArray().apply { cappedFindings.forEach { put(it.toJson()) } })
        }

        return BuiltManifest(
            deviceId = devId,
            generatedAtSec = nowSec,
            rootHashHex = rootHashHex,
            binaryBase64 = b64,
            binaryBytesLen = rawBin.size,
            hmacHex = hmac,
            summaryJson = summary,
        )
    }

    /** Pushes signed manifest to Firebase RTDB and compares posture against peer devices (e.g. Windows PC). */
    fun syncCrossDevice(ctx: Context, manifest: BuiltManifest): JSONObject {
        val result = JSONObject().apply {
            put("deviceId", manifest.deviceId)
            put("rootHash", manifest.rootHashHex)
            put("binaryBytes", manifest.binaryBytesLen)
            put("hmacSha256", manifest.hmacHex)
        }
        return runCatching {
            val payload = JSONObject(manifest.summaryJson.toString()).apply {
                put("binaryManifestB64", manifest.binaryBase64)
            }
            val putUrl = URL("$RTDB_BASE/autonomous_core_sync/odonata_manifests/${manifest.deviceId}.json")
            val putConn = (putUrl.openConnection() as HttpURLConnection).apply {
                requestMethod = "PUT"
                connectTimeout = 8000
                readTimeout = 8000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            putConn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            val putCode = putConn.responseCode
            putConn.disconnect()

            val getUrl = URL("$RTDB_BASE/autonomous_core_sync/odonata_manifests.json")
            val getConn = (getUrl.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8000
                readTimeout = 8000
            }
            val rawAll = if (getConn.responseCode in 200..299 && getConn.inputStream != null) {
                BufferedReader(InputStreamReader(getConn.inputStream, Charsets.UTF_8)).use { it.readText() }
            } else "{}"
            getConn.disconnect()

            val allObj = if (rawAll.trim().startsWith("{")) JSONObject(rawAll) else JSONObject()
            val peers = JSONArray()
            val keys = allObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val item = allObj.optJSONObject(k) ?: continue
                peers.put(
                    JSONObject().apply {
                        put("deviceId", k)
                        put("deviceTag", item.optString("deviceTag", k))
                        put("generatedAtSec", item.optLong("generatedAtSec", 0L))
                        put("rootHash", item.optString("rootHash", ""))
                        put("findingCount", item.optInt("findingCount", 0))
                        put("isSelf", k == manifest.deviceId)
                    },
                )
            }
            result.put("synced", putCode in 200..299)
            result.put("httpCode", putCode)
            result.put("peerDevices", peers)
            result
        }.getOrElse { err ->
            result.put("synced", false)
            result.put("error", err.message ?: err.javaClass.simpleName)
            result
        }
    }
}
