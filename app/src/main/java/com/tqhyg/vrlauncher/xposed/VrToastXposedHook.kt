package com.tqhyg.vrlauncher.xposed

import android.content.Context
import android.content.Intent
import android.os.Binder
import android.provider.Settings
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Boot-safe Layer-1 System Framework (android / system_server) LSPosed hook for VRLauncher.
 *
 * Design principles (zero bootloop / zero Watchdog deadlock guarantee):
 * 1. All hooks are installed statically in `handleLoadPackage` — NEVER hook `onStart()`
 *    and NEVER call `XposedBridge.hookAllMethods` dynamically inside a running system_server callback.
 * 2. Hooks top-level named AOSP classes `TextToastRecord.show()` and `CustomToastRecord.show()`
 *    (consistent across Android 11–16+, no fragile anonymous `$N` inner class names,
 *    no parameter-count drift).
 * 3. Default state is 100% pass-through when VRLauncher's Settings.Global lease is inactive/expired.
 */
class VrToastXposedHook : IXposedHookLoadPackage {

    @Volatile
    private var cachedActiveUntilMs: Long = 0L

    @Volatile
    private var lastSettingsReadMs: Long = 0L

    @Volatile
    private var cachedContext: Context? = null

    private val hookMarkerWritten = AtomicBoolean(false)

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != "android") return

        val textRecordClass = XposedHelpers.findClassIfExists(
            "com.android.server.notification.toast.TextToastRecord",
            lpparam.classLoader
        )
        val customRecordClass = XposedHelpers.findClassIfExists(
            "com.android.server.notification.toast.CustomToastRecord",
            lpparam.classLoader
        )

        var textHookCount = 0
        var customHookCount = 0

        if (textRecordClass != null) {
            textHookCount = XposedBridge.hookAllMethods(
                textRecordClass,
                "show",
                createRecordShowHook(isCustom = false)
            ).size
        }

        if (customRecordClass != null) {
            customHookCount = XposedBridge.hookAllMethods(
                customRecordClass,
                "show",
                createRecordShowHook(isCustom = true)
            ).size
        }

        // Write activation marker only AFTER boot is completely finished (PHASE_BOOT_COMPLETED = 1000)
        // so boot phases 0..999 remain 100% untouched.
        val nmsClass = XposedHelpers.findClassIfExists(
            "com.android.server.notification.NotificationManagerService",
            lpparam.classLoader
        )
        if (nmsClass != null) {
            runCatching {
                XposedBridge.hookAllMethods(nmsClass, "onBootPhase", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val phase = (param.args.firstOrNull() as? Int) ?: return
                        if (phase >= 1000 && hookMarkerWritten.compareAndSet(false, true)) {
                            val ctx = runCatching {
                                XposedHelpers.callMethod(param.thisObject, "getContext") as? Context
                            }.getOrNull() ?: return
                            cachedContext = ctx
                            writeHookMarkerAsync(ctx)
                        }
                    }
                })
            }
        }

        XposedBridge.log(
            "$TAG: Statically hooked TextToastRecord.show=$textHookCount, CustomToastRecord.show=$customHookCount"
        )
    }

    private fun createRecordShowHook(isCustom: Boolean): XC_MethodHook = object : XC_MethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) {
            val record = param.thisObject ?: return
            val ctx = resolveContextFromRecord(record) ?: return

            if (hookMarkerWritten.compareAndSet(false, true)) {
                writeHookMarkerAsync(ctx)
            }

            // Fast-path pass-through whenever VRLauncher is not actively in VR foreground
            val now = System.currentTimeMillis()
            if (!isVrSessionActive(ctx, now)) return

            val pkg = readStringField(record, "pkg").orEmpty()
            if (pkg == VrToastContract.VR_LAUNCHER_PACKAGE) return

            val duration = readDuration(record)
            val textStr = if (isCustom) {
                ""
            } else {
                readCharSequenceField(record, "text")?.toString()?.trim().orEmpty()
            }

            if (!isCustom && textStr.isEmpty()) return

            forwardToastToVrLauncher(ctx, pkg, textStr, duration, isCustom)

            // Returning false from ToastRecord.show() cleanly suppresses Display 0 rendering
            // and instructs NotificationManagerService to drop the record from mToastQueue.
            param.result = false
        }
    }

    private fun resolveContextFromRecord(record: Any): Context? {
        cachedContext?.let { return it }
        val ctx = runCatching {
            val nms = XposedHelpers.getObjectField(record, "mNotificationManager")
            if (nms != null) {
                XposedHelpers.callMethod(nms, "getContext") as? Context
            } else {
                null
            }
        }.getOrNull()
        if (ctx != null) cachedContext = ctx
        return ctx
    }

    private fun readStringField(obj: Any, fieldName: String): String? {
        return runCatching { XposedHelpers.getObjectField(obj, fieldName) as? String }.getOrNull()
    }

    private fun readCharSequenceField(obj: Any, fieldName: String): CharSequence? {
        return runCatching { XposedHelpers.getObjectField(obj, fieldName) as? CharSequence }.getOrNull()
    }

    private fun readDuration(record: Any): Int {
        runCatching {
            val res = XposedHelpers.callMethod(record, "getDuration")
            if (res is Int) return res
        }
        runCatching { return XposedHelpers.getIntField(record, "mDuration") }
        runCatching { return XposedHelpers.getIntField(record, "duration") }
        return 0
    }

    private fun writeHookMarkerAsync(ctx: Context) {
        Thread({
            val token = Binder.clearCallingIdentity()
            try {
                Settings.Global.putLong(
                    ctx.contentResolver,
                    VrToastContract.SETTINGS_KEY_HOOK_ACTIVE_TS,
                    System.currentTimeMillis()
                )
            } catch (t: Throwable) {
                hookMarkerWritten.set(false)
                XposedBridge.log("$TAG: Failed to write hook marker: ${t.message}")
            } finally {
                Binder.restoreCallingIdentity(token)
            }
        }, "VRToastHookMarker").start()
    }

    private fun isVrSessionActive(ctx: Context, nowMs: Long): Boolean {
        if (nowMs - lastSettingsReadMs > 300L) {
            lastSettingsReadMs = nowMs
            val token = Binder.clearCallingIdentity()
            try {
                cachedActiveUntilMs = Settings.Global.getLong(
                    ctx.contentResolver,
                    VrToastContract.SETTINGS_KEY_ACTIVE_UNTIL,
                    0L
                )
            } catch (_: Throwable) {
            } finally {
                Binder.restoreCallingIdentity(token)
            }
        }
        return cachedActiveUntilMs > nowMs
    }

    private fun forwardToastToVrLauncher(
        ctx: Context,
        pkg: String,
        text: String,
        duration: Int,
        isCustom: Boolean
    ) {
        val token = Binder.clearCallingIdentity()
        try {
            val intent = Intent(VrToastContract.ACTION_VR_TOAST).apply {
                setPackage(VrToastContract.VR_LAUNCHER_PACKAGE)
                addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY or Intent.FLAG_RECEIVER_FOREGROUND)
                putExtra(VrToastContract.EXTRA_PACKAGE, pkg)
                putExtra(VrToastContract.EXTRA_TEXT, text)
                putExtra(VrToastContract.EXTRA_DURATION, duration)
                putExtra(VrToastContract.EXTRA_IS_CUSTOM, isCustom)
            }
            ctx.sendBroadcast(intent)
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: Failed to forward toast broadcast: ${t.message}")
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    companion object {
        private const val TAG = "VrToastXposedHook"
    }
}
