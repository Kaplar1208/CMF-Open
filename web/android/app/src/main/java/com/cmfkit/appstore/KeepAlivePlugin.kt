package com.cmfkit.appstore

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import com.getcapacitor.JSObject
import com.getcapacitor.PermissionState
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import com.getcapacitor.annotation.Permission
import com.getcapacitor.annotation.PermissionCallback

/** JS bridge (`KeepAlive`) for [KeepAliveService]. */
@CapacitorPlugin(
    name = "KeepAlive",
    permissions = [Permission(strings = [Manifest.permission.POST_NOTIFICATIONS], alias = "notifications")],
)
class KeepAlivePlugin : Plugin() {

    private fun needsNotificationPermission() =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            getPermissionState("notifications") != PermissionState.GRANTED

    @PluginMethod
    fun start(call: PluginCall) {
        if (needsNotificationPermission()) {
            // The service runs either way; without the permission its notification is just hidden.
            requestPermissionForAlias("notifications", call, "startAfterPermission")
            return
        }
        KeepAliveService.start(context)
        call.resolve()
    }

    @PermissionCallback
    private fun startAfterPermission(call: PluginCall) {
        KeepAliveService.start(context)
        call.resolve()
    }

    @PluginMethod
    fun stop(call: PluginCall) {
        KeepAliveService.stop(context)
        call.resolve()
    }

    @PluginMethod
    fun isRunning(call: PluginCall) {
        call.resolve(JSObject().put("running", KeepAliveService.running))
    }

    @PluginMethod
    fun requestNotificationPermission(call: PluginCall) {
        if (!needsNotificationPermission()) {
            call.resolve(JSObject().put("granted", true))
            return
        }
        requestPermissionForAlias("notifications", call, "notificationPermissionResult")
    }

    @PermissionCallback
    private fun notificationPermissionResult(call: PluginCall) {
        call.resolve(JSObject().put("granted", getPermissionState("notifications") == PermissionState.GRANTED))
    }

    @SuppressLint("BatteryLife")
    @PluginMethod
    fun requestBatteryExemption(call: PluginCall) {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(context.packageName)) {
            call.resolve(JSObject().put("exempt", true))
            return
        }
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            .setData(Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        call.resolve(JSObject().put("exempt", false))
    }
}
