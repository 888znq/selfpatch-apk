package com.selfpatch.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.selfpatch.app.fastvoice.AiPatchActivity
import com.selfpatch.app.fastvoice.CloudApkAutoUpdater
import com.selfpatch.app.fastvoice.HotPushManager

// Pipeline test: this comment was added to verify the patch -> commit -> build flow.
class MainActivity : Activity() {

    // Entry point: wires up the patcher, updater, and hot-push, then hands off to AiPatchActivity.
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Attach the AI patch UI to this activity before anything else starts.
        AiPatchActivity.attach(this)
        CloudApkAutoUpdater.start(applicationContext)
        HotPushManager.init(applicationContext)
        startActivity(Intent(this, AiPatchActivity::class.java))
        finish()
    }
}
