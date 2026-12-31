// VseeCast — hears back from Android's package installer and shows the
// "Install this app?" confirmation on the box when it's needed.
// Copyright (c) 2026 RPautomation
package com.rpautomation.vseecast

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller

class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)
        val pkg = intent.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME) ?: "app"
        val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: ""
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // The box must confirm the install on screen. Bring up that prompt.
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    try {
                        context.startActivity(confirm)
                        VLog.add("Install: waiting for you to confirm on the box")
                    } catch (e: Exception) {
                        VLog.add("Install: couldn't show the confirm screen (${e.message})")
                    }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> VLog.add("Install: success ($pkg)")
            PackageInstaller.STATUS_FAILURE_ABORTED -> VLog.add("Install: cancelled on the box")
            else -> VLog.add("Install: failed (status $status ${msg})")
        }
    }
}
