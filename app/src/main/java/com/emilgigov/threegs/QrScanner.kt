package com.emilgigov.threegs

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.net.wifi.WifiNetworkSuggestion
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.util.ArrayList
import kotlin.math.hypot

/**
 * On-device QR decoder and direct one-tap action dispatcher.
 * No confirmation tabs or interstitials: tapping a detected QR opens the website, launches the
 * matching app, invokes Android's native Wi-Fi join prompt, or copies plain text immediately.
 */
class QrScanner(context: Context) {

    enum class Kind { WEB, APP, WIFI, PHONE, EMAIL, SMS, MAPS, TEXT }

    data class Action(
        val rawValue: String,
        val kind: Kind,
        val label: String,
        val wifiSsid: String = "",
        val wifiPassword: String = "",
        val wifiEncryption: Int = Barcode.WiFi.TYPE_OPEN,
        val targetUri: String = "",
    )

    private val appContext = context.applicationContext
    private val scanner = BarcodeScanning.getClient(
        BarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            .build(),
    )

    fun analyze(bitmap: Bitmap, onResult: (Action?) -> Unit, onDone: () -> Unit) {
        val image = try {
            InputImage.fromBitmap(bitmap, 0)
        } catch (t: Throwable) {
            Log.w(TAG, "qr input failed", t)
            onDone()
            return
        }
        val cx = bitmap.width * 0.5f
        val cy = bitmap.height * 0.5f
        scanner.process(image)
            .addOnSuccessListener { codes ->
                val best = codes
                    .filter { !it.rawValue.isNullOrBlank() }
                    .minByOrNull { b ->
                        val box = b.boundingBox ?: return@minByOrNull Float.MAX_VALUE
                        hypot(box.exactCenterX() - cx, box.exactCenterY() - cy)
                    }
                onResult(best?.let { toAction(it) })
            }
            .addOnFailureListener {
                onResult(null)
            }
            .addOnCompleteListener {
                onDone()
            }
    }

    fun close() {
        runCatching { scanner.close() }
    }

    private fun toAction(barcode: Barcode): Action? {
        val raw = barcode.rawValue?.trim().orEmpty()
        if (raw.isEmpty()) return null

        // Wi-Fi QR (WIFI:T:WPA;S:...;P:...;;)
        if (barcode.valueType == Barcode.TYPE_WIFI) {
            val w = barcode.wifi
            val ssid = w?.ssid?.trim().orEmpty()
            if (ssid.isNotEmpty()) {
                return Action(
                    rawValue = raw,
                    kind = Kind.WIFI,
                    label = "Wi-Fi · $ssid",
                    wifiSsid = ssid,
                    wifiPassword = w?.password.orEmpty(),
                    wifiEncryption = w?.encryptionType ?: Barcode.WiFi.TYPE_OPEN,
                )
            }
        }

        // Phone / Email / SMS / Geo
        when (barcode.valueType) {
            Barcode.TYPE_PHONE -> {
                val num = barcode.phone?.number?.trim().orEmpty().ifEmpty { raw.removePrefix("tel:").trim() }
                if (num.isNotEmpty()) {
                    return Action(raw, Kind.PHONE, "Call $num", targetUri = "tel:${Uri.encode(num)}")
                }
            }
            Barcode.TYPE_EMAIL -> {
                val addr = barcode.email?.address?.trim().orEmpty()
                val uri = if (raw.startsWith("mailto:", ignoreCase = true)) raw else "mailto:$addr"
                if (addr.isNotEmpty() || raw.startsWith("mailto:", ignoreCase = true)) {
                    return Action(raw, Kind.EMAIL, addr.ifEmpty { raw.removePrefix("mailto:") }, targetUri = uri)
                }
            }
            Barcode.TYPE_SMS -> {
                val phone = barcode.sms?.phoneNumber?.trim().orEmpty()
                val uri = if (raw.startsWith("sms", ignoreCase = true)) raw else "smsto:$phone"
                if (phone.isNotEmpty()) {
                    return Action(raw, Kind.SMS, "Message $phone", targetUri = uri)
                }
            }
            Barcode.TYPE_GEO -> {
                val geo = barcode.geoPoint
                val uri = if (raw.startsWith("geo:", ignoreCase = true)) raw
                else if (geo != null) "geo:${geo.lat},${geo.lng}"
                else ""
                if (uri.isNotEmpty()) {
                    return Action(raw, Kind.MAPS, "Open in Maps", targetUri = uri)
                }
            }
        }

        // Standard web URLs or bare www.* links
        val webUrl = when {
            raw.startsWith("https://", ignoreCase = true) || raw.startsWith("http://", ignoreCase = true) -> raw
            BARE_WWW.matches(raw) -> "https://$raw"
            else -> null
        }
        if (webUrl != null) {
            return Action(raw, Kind.WEB, formatUrlLabel(webUrl), targetUri = webUrl)
        }

        // Explicit schemes (app deep links, intent://, mailto:, tel:, geo:, spotify://, tg://, etc.)
        val scheme = Uri.parse(raw).scheme?.lowercase()
        if (!scheme.isNullOrEmpty() && SCHEME_VALID.matches(scheme) && scheme !in BLOCKED_SCHEMES) {
            return when (scheme) {
                "tel" -> Action(raw, Kind.PHONE, "Call ${raw.substringAfter(':')}", targetUri = raw)
                "mailto" -> Action(raw, Kind.EMAIL, raw.substringAfter(':').substringBefore('?'), targetUri = raw)
                "sms", "smsto" -> Action(raw, Kind.SMS, "Message ${raw.substringAfter(':').substringBefore('?')}", targetUri = raw)
                "geo" -> Action(raw, Kind.MAPS, "Open in Maps", targetUri = raw)
                else -> {
                    val appLabel = resolveAppLabel(raw)
                    val host = Uri.parse(raw).host?.takeIf { it.isNotBlank() }
                    val label = when {
                        appLabel != null -> "Open in $appLabel"
                        host != null -> "$scheme · $host"
                        else -> "Open $scheme"
                    }
                    Action(raw, Kind.APP, label, targetUri = raw)
                }
            }
        }

        // Fallback: plain text (copy straight to clipboard on tap)
        val preview = raw.replace(Regex("\\s+"), " ")
        return Action(raw, Kind.TEXT, preview)
    }

    private fun resolveAppLabel(rawUri: String): String? {
        return runCatching {
            val intent = buildViewIntent(rawUri) ?: return null
            val pm = appContext.packageManager
            @Suppress("DEPRECATION")
            val info = pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY) ?: return null
            val pkg = info.activityInfo?.packageName ?: return null
            if (pkg == "android" || pkg == appContext.packageName) return null
            info.loadLabel(pm)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    companion object {
        private const val TAG = "3GS-QR"
        private val BARE_WWW = Regex("^www\\.[A-Za-z0-9.-]+\\.[A-Za-z]{2,}(/.*)?$", RegexOption.IGNORE_CASE)
        private val SCHEME_VALID = Regex("^[a-z][a-z0-9+.-]{1,31}$")
        private val BLOCKED_SCHEMES = setOf("file", "content", "javascript", "data", "blob", "about", "android-app")

        fun formatUrlLabel(url: String): String {
            val uri = Uri.parse(url)
            val host = uri.host?.removePrefix("www.")?.takeIf { it.isNotBlank() } ?: return url
            val path = uri.encodedPath?.trimEnd('/').orEmpty()
            return if (path.isNotEmpty() && path != "/") "$host$path" else host
        }

        fun buildViewIntent(rawUri: String): Intent? {
            val uri = Uri.parse(rawUri)
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme in BLOCKED_SCHEMES) return null
            if (scheme == "intent") {
                return runCatching {
                    Intent.parseUri(rawUri, Intent.URI_INTENT_SCHEME).apply {
                        addCategory(Intent.CATEGORY_BROWSABLE)
                        component = null
                        selector = null
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                }.getOrNull()
            }
            return Intent(Intent.ACTION_VIEW, uri).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }

        /**
         * Executes the QR action immediately with zero intermediate confirmation screen.
         * Returns a short HUD feedback string if copied or handled locally, or null when another app opened.
         */
        fun execute(context: Context, action: Action): String? {
            return when (action.kind) {
                Kind.TEXT -> {
                    copyToClipboard(context, action.rawValue)
                    "Copied"
                }
                Kind.WIFI -> {
                    val suggestion = WifiNetworkSuggestion.Builder()
                        .setSsid(action.wifiSsid)
                        .apply {
                            when (action.wifiEncryption) {
                                Barcode.WiFi.TYPE_WPA -> if (action.wifiPassword.isNotEmpty()) setWpa2Passphrase(action.wifiPassword)
                                Barcode.WiFi.TYPE_WEP -> {
                                    // Android 11+ WifiNetworkSuggestion does not support WEP; copy password cleanly.
                                    copyToClipboard(context, action.wifiPassword.ifEmpty { action.rawValue })
                                    return "Wi-Fi password copied"
                                }
                            }
                        }
                        .build()
                    val bundle = Bundle().apply {
                        putParcelableArrayList(Settings.EXTRA_WIFI_NETWORK_LIST, ArrayList<WifiNetworkSuggestion>().apply { add(suggestion) })
                    }
                    val intent = Intent(Settings.ACTION_WIFI_ADD_NETWORKS).apply {
                        putExtras(bundle)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    try {
                        context.startActivity(intent)
                        null
                    } catch (_: Exception) {
                        copyToClipboard(context, action.wifiPassword.ifEmpty { action.rawValue })
                        "Wi-Fi password copied"
                    }
                }
                Kind.PHONE -> launchOrCopy(context, Intent(Intent.ACTION_DIAL, Uri.parse(action.targetUri)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), action.rawValue)
                Kind.EMAIL, Kind.SMS -> launchOrCopy(context, Intent(Intent.ACTION_SENDTO, Uri.parse(action.targetUri)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), action.rawValue)
                Kind.MAPS, Kind.WEB, Kind.APP -> {
                    val intent = buildViewIntent(action.targetUri)
                    if (intent != null) launchOrCopy(context, intent, action.rawValue)
                    else {
                        copyToClipboard(context, action.rawValue)
                        "Copied"
                    }
                }
            }
        }

        fun copyToClipboard(context: Context, text: String) {
            val cm = context.getSystemService(ClipboardManager::class.java) ?: return
            cm.setPrimaryClip(ClipData.newPlainText("QR code", text))
        }

        private fun launchOrCopy(context: Context, intent: Intent, fallbackText: String): String? {
            return try {
                context.startActivity(intent)
                null
            } catch (_: ActivityNotFoundException) {
                copyToClipboard(context, fallbackText)
                "Copied · no app to open"
            } catch (_: SecurityException) {
                copyToClipboard(context, fallbackText)
                "Copied"
            }
        }
    }
}
