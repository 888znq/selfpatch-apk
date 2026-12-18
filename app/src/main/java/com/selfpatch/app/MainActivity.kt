package com.selfpatch.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.selfpatch.app.fastvoice.AiPatchActivity
import com.selfpatch.app.fastvoice.CloudApkAutoUpdater
import com.selfpatch.app.fastvoice.HotPushManager

class MainActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AiPatchActivity.attach(this)
        CloudApkAutoUpdater.start(applicationContext)
        HotPushManager.init(applicationContext)
        startActivity(Intent(this, AiPatchActivity::class.java))
        finish()
    }
}
