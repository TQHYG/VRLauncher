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
 * Root-cause design for wide Android 11–16+ & OEM (ColorOS/HyperOS/OneUI) compatibility:
 * In AOSP NotificationManagerService, `enqueueTextToast` and `enqueueToast` are implemented
 * on the anonymous inner class `mService` (`INotificationManager.Stub`), whose `$N` suffix
 * changes across every Android version and ROM. Instead of guessing the inner class name,
 * we hook NotificationManagerService.onStart / onBootPhase, grab the live `mService` instance
 * at runtime, and hook its public AIDL `enqueueTextToast` and `enqueueToast` methods via
 * `XposedBridge.hookAllMethods` with dynamic parameter-type extraction.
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
    private var lastSettingsReadMs: Long = 0L

    private val observerInitialized = AtomicBoolean(false)
    private val hookMarkerWritten = AtomicBoolean(false)
    private val serviceMethodsHooked = AtomicBoolean(false)

    @Volatile
    private var cachedNmsContext: Context? = null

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

        // Hook onStart & onBootPhase to obtain live NMS context and the `mService` INotificationManager.Stub instance
        runCatching {
            XposedBridge.hookAllMethods(nmsClass, "onStart", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val ctx = extractNmsContext(param.thisObject)
                    if (ctx != null) cachedNmsContext = ctx
                    hookInnerNotificationService(param.thisObject)
                }
            })
        }

        runCatching {
            XposedBridge.hookAllMethods(nmsClass, "onBootPhase", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val phase = (param.args.firstOrNull() as? Int) ?: return
                    val ctx = extractNmsContext(param.thisObject)
                    if (ctx != null) cachedNmsContext = ctx
                    hookInnerNotificationService(param.thisObject)
                    if (phase >= 500 && ctx != null) {
                        ensureInitialized(ctx)
                    }
                }
            })
        }

        XposedBridge.log("$TAG: Armed NotificationManagerService lifecycle hooks")
    }

    private fun hookInnerNotificationService(nmsInstance: Any?) {
        if (nmsInstance == null || !serviceMethodsHooked.compareAndSet(false, true)) return
        try {
            val serviceObj = findBinderServiceField(nmsInstance)
            if (serviceObj == null) {
                serviceMethodsHooked.set(false)
                XposedBridge.log("$TAG: Could not locate mService (INotificationManager.Stub) on ${nmsInstance.javaClass.name}")
                return
            }

            val serviceClass = serviceObj.javaClass
            val callback = createToastInterceptor()

            val textHooks = XposedBridge.hookAllMethods(serviceClass, "enqueueTextToast", callback)
            val toastHooks = XposedBridge.hookAllMethods(serviceClass, "enqueueToast", callback)

            // Also hook outer class just in case a ROM moves enqueueToast to NotificationManagerService itself
            val outerHooks = XposedBridge.hookAllMethods(nmsInstance.javaClass, "enqueueToast", callback)

            XposedBridge.log(
                "$TAG: Hooked ${serviceClass.name} -> enqueueTextToast=${textHooks.size}, enqueueToast=${toastHooks.size}, outerEnqueueToast=${outerHooks.size}"
            )
            if (textHooks.isEmpty() && toastHooks.isEmpty() && outerHooks.isEmpty()) {
                serviceMethodsHooked.set(false)
            }
        } catch (t: Throwable) {
            serviceMethodsHooked.set(false)
            XposedBridge.log("$TAG: Failed to hook inner mService: ${t.message}")
        }
    }

    private fun findBinderServiceField(nmsInstance: Any): Any? {
        // Fast path: standard AOSP field name `mService`
        runCatching {
            val obj = XposedHelpers.getObjectField(nmsInstance, "mService")
            if (obj != null) return obj
        }
        // Fallback: scan declared fields along class hierarchy for an INotificationManager implementation
        var cls: Class<*>? = nmsInstance.javaClass
        while (cls != null && cls != Any::class.java) {
            for (field in cls.declaredFields) {
                runCatching {
                    field.isAccessible = true
                    val v = field.get(nmsInstance) ?: return@runCatching
                    val ifaces = v.javaClass.interfaces
                    if (ifaces.any { it.name == "android.app.INotificationManager" } ||
                        v.javaClass.superclass?.name == "android.app.INotificationManager\$Stub"
                    ) {
                        return v
                    }
                }
            }
            cls = cls.superclass
        }
        return null
    }

    private fun createToastInterceptor(): XC_MethodHook = object : XC_MethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) {
            val method = param.method as? Method ?: return
            val paramTypes = method.parameterTypes
            if (paramTypes.size < 4) return

            val ctx = cachedNmsContext ?: extractNmsContext(param.thisObject) ?: return
            ensureInitialized(ctx)

            // Fast-path pass-through when VRLauncher is not actively running in VR foreground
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

            // Suppress Display 0 Toast rendering cleanly (supports both void and boolean return types)
            val retType = method.returnType
            if (retType == Boolean::class.javaPrimitiveType || retType == Boolean::class.javaObjectType) {
                param.result = false
            } else {
                param.result = null
            }
        }
    }

    private fun extractNmsContext(instance: Any?): Context? {
        if (instance == null) return null
        return runCatching {
            XposedHelpers.callMethod(instance, "getContext") as? Context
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
                lastSettingsReadMs = System.currentTimeMillis()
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
                                lastSettingsReadMs = System.currentTimeMillis()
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
        // Refresh from Settings.Global at most once every 300ms so lease updates are
        // guaranteed fresh even if ContentObserver ever misses a cross-user/shell write.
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
