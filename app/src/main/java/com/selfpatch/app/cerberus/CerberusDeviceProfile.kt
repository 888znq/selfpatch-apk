package com.selfpatch.app.cerberus

import android.content.Context
import android.os.Build
import org.json.JSONObject

/**
 * Task 1 (CERBERUS / t1-registry): device baseline for the v1 target, Moto G85 5G (XT2427-3).
 */
object CerberusDeviceProfile {

    data class Profile(
        val manufacturer: String,
        val model: String,
        val sdk: Int,
        val release: String,
        val securityPatch: String,
        val isMotorola: Boolean,
        val isTargetG85: Boolean,
        val hasNfc: Boolean,
        val hasStrongBox: Boolean,
        val hasFingerprint: Boolean,
        val hasHeartRate: Boolean,
        val hasUwb: Boolean,
    )

    fun read(ctx: Context): Profile {
        val pm = ctx.packageManager
        val maker = Build.MANUFACTURER.orEmpty()
        val model = Build.MODEL.orEmpty()
        val moto = maker.equals("motorola", ignoreCase = true)
        val g85 = moto && (model.contains("g85", ignoreCase = true) || model.contains("xt2427", ignoreCase = true))
        return Profile(
            manufacturer = maker,
            model = model,
            sdk = Build.VERSION.SDK_INT,
            release = Build.VERSION.RELEASE.orEmpty(),
            securityPatch = Build.VERSION.SECURITY_PATCH.orEmpty(),
            isMotorola = moto,
            isTargetG85 = g85,
            hasNfc = pm.hasSystemFeature("android.hardware.nfc"),
            hasStrongBox = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && pm.hasSystemFeature("android.hardware.strongbox_keystore"),
            hasFingerprint = pm.hasSystemFeature("android.hardware.fingerprint"),
            hasHeartRate = pm.hasSystemFeature("android.hardware.sensor.heartrate"),
            hasUwb = pm.hasSystemFeature("android.hardware.uwb"),
        )
    }

    fun shortTag(ctx: Context): String {
        val p = read(ctx)
        return "${p.model} A${p.release}/${p.sdk}" + if (p.isTargetG85) "" else " (not G85)"
    }

    fun json(ctx: Context): JSONObject = JSONObject().apply {
        val p = read(ctx)
        put("manufacturer", p.manufacturer)
        put("model", p.model)
        put("sdk", p.sdk)
        put("release", p.release)
        put("securityPatch", p.securityPatch)
        put("isMotorola", p.isMotorola)
        put("isTargetG85", p.isTargetG85)
        put("hasNfc", p.hasNfc)
        put("hasStrongBox", p.hasStrongBox)
        put("hasFingerprint", p.hasFingerprint)
        put("hasHeartRate", p.hasHeartRate)
        put("hasUwb", p.hasUwb)
    }
}