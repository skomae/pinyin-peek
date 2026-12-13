package com.pinyinpeek.ocr

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.IBinder
import android.util.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Whether this phone will let a third-party app use ColorOS's own OCR, and why not.
 *
 * [reason] is written from what the phone actually answered, so it can be shown to the
 * user instead of a bare "unavailable".
 */
data class ColorOsAvailability(val available: Boolean, val reason: String)

/**
 * Adapter for ColorOS/OPPO's on-device OCR.
 *
 * ColorOS exposes OCR as an out-of-process service, not a library: either
 * `com.coloros.ocrservice` (the AIDL declared in `coloros.intent.action.OCR_SERVICE`) or,
 * on phones without that package, `com.oplus.aiunit`'s AIUnit OCR engine. Both are reached
 * by binding a service and calling the vendor's Binder interface.
 *
 * [probe] finds out whether either is reachable. Nothing is assumed: the answer comes from
 * the package manager and from an actual `bindService`, and every step is logged under
 * [TAG] so it can be read back with `adb logcat -s ColorOsOcr`.
 */
internal object ColorOsOcr {

    const val TAG = "ColorOsOcr"

    /** Package that declares the OCR service on most ColorOS builds. */
    private const val OCR_SERVICE_PKG = "com.coloros.ocrservice"
    /** On newer builds the same service class is hosted inside AIUnit. */
    private const val AIUNIT_PKG = "com.oplus.aiunit"
    private const val SERVICE_CLASS = "com.coloros.ocrservice.service.OcrService"
    /** The AIUnit service every vendor OCR/vision client binds. */
    private const val AIUNIT_SERVICE_CLASS = "com.oplus.aiunit.core.AIUnitService"

    private val ACTIONS = listOf(
        "coloros.intent.action.OCR_SERVICE",
        "oplus.intent.action.OCR_SERVICE",
        "oplus.intent.action.AIUNIT_OCR_SERVICE",
    )

    /**
     * Asks the phone whether ColorOS OCR is usable from here.
     *
     * Returns only after trying to bind, so a phone that lists the service but refuses the
     * caller is reported as unavailable with the refusal in [ColorOsAvailability.reason].
     */
    fun probe(context: Context): ColorOsAvailability {
        val pm = context.packageManager
        val evidence = mutableListOf<String>()

        val candidates = listOf(OCR_SERVICE_PKG, AIUNIT_PKG)
        for (pkg in candidates) {
            val service = ComponentName(pkg, SERVICE_CLASS)
            val declared = describeService(pm, service)
            Log.i(TAG, "probe: $pkg/$SERVICE_CLASS -> " + (declared ?: "not declared"))
            if (declared == null) {
                evidence += if (installed(pm, pkg)) "$pkg/$SERVICE_CLASS is not declared"
                else "$pkg is not installed"
                continue
            }
            bind(context, service, "$pkg/$SERVICE_CLASS")?.let { binder ->
                Log.i(TAG, "probe: bound $pkg/$SERVICE_CLASS, binder=${binder.javaClass.name}")
                return ColorOsAvailability(true, "bound to $pkg/$SERVICE_CLASS")
            }
            evidence += "$pkg/$SERVICE_CLASS is declared but could not be bound"
        }

        // The AIUnit path: a service that exists on this phone, behind a signature permission.
        val aiunitService = ComponentName(AIUNIT_PKG, AIUNIT_SERVICE_CLASS)
        describeService(pm, aiunitService)?.let { declared ->
            Log.i(TAG, "probe: $AIUNIT_PKG/$AIUNIT_SERVICE_CLASS -> $declared")
            when (val attempt = bind(context, aiunitService, "$AIUNIT_PKG/$AIUNIT_SERVICE_CLASS")) {
                null -> evidence += "binding $AIUNIT_PKG/$AIUNIT_SERVICE_CLASS was refused ($lastBindError)"
                else -> {
                    Log.i(TAG, "probe: bound AIUnit service, binder=${attempt.javaClass.name}")
                    return ColorOsAvailability(true, "bound to $AIUNIT_PKG/$AIUNIT_SERVICE_CLASS")
                }
            }
        }

        for (action in ACTIONS) {
            val found = pm.queryIntentServices(Intent(action), 0)
            Log.i(TAG, "probe: action $action -> ${found.size} service(s)")
            if (found.isEmpty()) evidence += "no service answers $action"
        }

        // Nothing to bind, so no OCR: say exactly what stopped it.
        val reason = if (evidence.isEmpty()) {
            "no ColorOS OCR service found"
        } else {
            evidence.joinToString("; ")
        }
        Log.i(TAG, "probe: unavailable: $reason")
        return ColorOsAvailability(false, reason)
    }

    /** The last refusal, worded for the user. */
    private var lastBindError: String = "unreachable"

    /**
     * Reads [bitmap] with ColorOS OCR, or returns null when there is no engine to call.
     *
     * Nothing is faked here: without a reachable service there is no OCR to run, and the
     * caller falls back to ML Kit. A real transport belongs in this method, speaking the
     * vendor's `com.coloros.ocrservice.IOcrService` Binder interface to the bound service.
     */
    fun recognize(bitmap: Bitmap): OcrResult? {
        Log.w(TAG, "no ColorOS OCR transport: no OCR service could be bound on this phone")
        return null
    }

    /** Non-null description of a declared service, or null when it is not declared. */
    private fun describeService(pm: PackageManager, component: ComponentName): String? = try {
        val si = pm.getServiceInfo(component, 0)
        "exported=${si.exported} permission=${si.permission ?: "none"}"
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }

    private fun installed(pm: PackageManager, pkg: String): Boolean = try {
        pm.getPackageInfo(pkg, 0); true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    /**
     * Binds [component] and waits for the binder.
     *
     * Returns the binder, or null after recording why not in [lastBindError]. A refused
     * bind throws [SecurityException] before any connection is made.
     */
    private fun bind(context: Context, component: ComponentName, label: String): IBinder? {
        val latch = CountDownLatch(1)
        val holder = arrayOfNulls<IBinder>(1)
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                holder[0] = service
                Log.i(TAG, "probe: connected to $label")
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                Log.i(TAG, "probe: disconnected from $label")
            }
        }
        val intent = Intent().setComponent(component)
        try {
            val bound = context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
            Log.i(TAG, "probe: bindService($label) returned $bound")
            if (!bound) {
                lastBindError = "bindService returned false"
                return null
            }
            if (!latch.await(4, TimeUnit.SECONDS)) {
                lastBindError = "no connection within 4s"
                return null
            }
            return holder[0]
        } catch (e: SecurityException) {
            lastBindError = "SecurityException: " + e.message
            Log.e(TAG, "probe: bindService($label) SECURITY: " + e.message)
            return null
        } catch (e: Throwable) {
            lastBindError = e.javaClass.simpleName + ": " + e.message
            Log.e(TAG, "probe: bindService($label) FAILED: " + lastBindError)
            return null
        } finally {
            runCatching { context.unbindService(connection) }
        }
    }
}
