package com.lingxi.ime

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.core.content.ContextCompat

/**
 * 语音输入权限申请（2026-12-10）。
 *
 * InputMethodService 不是 Activity，无法直接弹运行时权限对话框，
 * 因此长按空格触发语音时若缺 RECORD_AUDIO，就用一个透明 Activity 申请，
 * 结果通过广播 [ACTION_VOICE_PERMISSION] 回传给 IME。
 */
class VoicePermissionActivity : Activity() {

    companion object {
        private const val TAG = "LingxiVoice"
        const val ACTION_VOICE_PERMISSION = "com.lingxi.ime.action.VOICE_PERMISSION"
        const val EXTRA_GRANTED = "granted"
        private const val REQ = 1001
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            notifyIme(true)
            finish()
            return
        }
        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = requestCode == REQ && grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            Toast.makeText(this, "需要麦克风权限才能语音输入", Toast.LENGTH_SHORT).show()
        }
        notifyIme(granted)
        finish()
    }

    private fun notifyIme(granted: Boolean) {
        try {
            sendBroadcast(
                Intent(ACTION_VOICE_PERMISSION)
                    .setPackage(packageName)
                    .putExtra(EXTRA_GRANTED, granted)
            )
        } catch (t: Throwable) {
            Log.w(TAG, "notifyIme: ${t.message}")
        }
    }
}
