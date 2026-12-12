package com.tqhyg.vrlauncher.xposed

import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.os.Binder
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Layer-1 System Framework (android / system_server) LSPosed hook for VRLauncher.
 *
 * Intercepts NotificationManagerService.enqueueToast(...) across Android 11–16+ (API 30–36+)
 * using dynamic parameter-type inspection so signature drift (e.g. Android 14's `isUiContext`
 * boolean or void vs boolean return type) never breaks the hook.
 *
 * Safety guarantee for daily phone use:
 * - Default state is inactive (pass-through).
 * - Only intercepts while VRLauncher's Settings.Global lease timestamp is in the future.
 * - Even if VRLauncher crashes without clearing the lease, it auto-expires within ~15s.
 */
class VrToastXposedHook : IXposedHookLoadPackage {

    @Volatile
    private var cachedActiveUntilMs: Long = 0L

    @Volatile
    private var lastFallbackPollMs: Long = 0L

    private val observerInitialized = AtomicBoolean(false)
    private val hookMarkerWritten = AtomicBoolean(false)

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != "android") return

        val nmsClass = XposedHelpers.findClassIfExists(
            "com.android.server.notification.NotificationManagerService",
            lpparam.classLoader
        )
        if (nmsClass == null) {
            XposedBridge.log("$TAG: NotificationManagerService not found")
            return
        }

        // 1. Register ContentObserver & write activation marker once system_server reaches boot phase
        runCatching {
            XposedBridge.hookAllMethods(nmsClass, "onBootPhase", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val phase = (param.args.firstOrNull() as? Int) ?: return
                    if (phase >= 500) {
                        val ctx = extractNmsContext(param.thisObject) ?: return
                        ensureInitialized(ctx)
                    }
                }
            })
        }

        // 2. Hook converged private enqueueToast(...) for both standard text & custom-view toasts
        val hooked = XposedBridge.hookAllMethods(nmsClass, "enqueueToast", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val method = param.method as? Method ?: return
                val paramTypes = method.parameterTypes
                // Converged NotificationManagerService.enqueueToast has >= 6 parameters
                // (pkg, token, text, callback, duration, [isUiContext,] displayId, [textCallback])
                if (paramTypes.size < 6) return

                val ctx = extractNmsContext(param.thisObject) ?: return
                ensureInitialized(ctx)

                // Fast-path pass-through when VRLauncher is not running in foreground
                val now = System.currentTimeMillis()
                if (!isVrSessionActive(ctx, now)) return

                var pkg: String? = null
                var text: CharSequence? = null
                var hasCustomCallback = false
                var duration = 0
                var seenFirstInt = false

                for (i in paramTypes.indices) {
                    val declaredType = paramTypes[i]
                    val arg = param.args.getOrNull(i)
                    when {
                        pkg == null && declaredType == String::class.java -> {
                            pkg = arg as? String
                        }
                        text == null && declaredType == CharSequence::class.java -> {
                            text = arg as? CharSequence
                        }
                        declaredType.name == "android.app.ITransientNotification" -> {
                            if (arg != null) hasCustomCallback = true
                        }
                        !seenFirstInt && (declaredType == Int::class.javaPrimitiveType || declaredType == Int::class.javaObjectType) -> {
                            duration = (arg as? Int) ?: 0
                            seenFirstInt = true
                        }
                    }
                }

                // Never intercept VRLauncher's own Toasts
                if (pkg == VrToastContract.VR_LAUNCHER_PACKAGE) return

                val textStr = text?.toString()?.trim().orEmpty()
                val isCustom = textStr.isEmpty() && hasCustomCallback
                if (textStr.isEmpty() && !isCustom) return

                forwardToastToVrLauncher(ctx, pkg.orEmpty(), textStr, duration, isCustom)

                // Suppress Display 0 Toast rendering cleanly (handle both void and boolean signatures)
                val retType = method.returnType
                if (retType == Boolean::class.javaPrimitiveType || retType == Boolean::class.javaObjectType) {
                    param.result = false
                } else {
                    param.result = null
                }
            }
        })

        XposedBridge.log("$TAG: Hooked ${hooked.size} NotificationManagerService.enqueueToast overload(s)")
    }

    private fun extractNmsContext(nmsInstance: Any?): Context? {
        if (nmsInstance == null) return null
        return runCatching {
            XposedHelpers.callMethod(nmsInstance, "getContext") as? Context
        }.getOrNull()
    }

    private fun ensureInitialized(ctx: Context) {
        if (hookMarkerWritten.compareAndSet(false, true)) {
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
        }

        if (observerInitialized.compareAndSet(false, true)) {
            val token = Binder.clearCallingIdentity()
            try {
                val cr = ctx.contentResolver
                cachedActiveUntilMs = Settings.Global.getLong(
                    cr, VrToastContract.SETTINGS_KEY_ACTIVE_UNTIL, 0L
                )
                val uri = Settings.Global.getUriFor(VrToastContract.SETTINGS_KEY_ACTIVE_UNTIL)
                cr.registerContentObserver(
                    uri,
                    false,
                    object : ContentObserver(Handler(Looper.getMainLooper())) {
                        override fun onChange(selfChange: Boolean) {
                            val id = Binder.clearCallingIdentity()
                            try {
                                cachedActiveUntilMs = Settings.Global.getLong(
                                    cr, VrToastContract.SETTINGS_KEY_ACTIVE_UNTIL, 0L
                                )
                            } catch (_: Throwable) {
                            } finally {
                                Binder.restoreCallingIdentity(id)
                            }
                        }
                    }
                )
            } catch (t: Throwable) {
                observerInitialized.set(false)
                XposedBridge.log("$TAG: ContentObserver registration failed: ${t.message}")
            } finally {
                Binder.restoreCallingIdentity(token)
            }
        }
    }

    private fun isVrSessionActive(ctx: Context, nowMs: Long): Boolean {
        if (!observerInitialized.get() && nowMs - lastFallbackPollMs > 1500L) {
            lastFallbackPollMs = nowMs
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
