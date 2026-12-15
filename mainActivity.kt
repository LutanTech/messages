
package com.lutan.messages

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.ProgressDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.os.Build
import android.content.BroadcastReceiver
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.content.pm.PackageManager
import android.graphics.Color
import java.security.MessageDigest
import java.net.URL
import java.net.HttpURLConnection
import java.io.ByteArrayOutputStream
import android.util.AtomicFile
import android.net.Uri
import android.os.Bundle
import android.provider.Telephony
import android.webkit.JavascriptInterface
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

private object SmsWorker {
    val executor = Executors.newSingleThreadExecutor()
}

private data class ImportOutcome(
    val success: Boolean,
    val cancelled: Boolean = false,
    val total: Int = 0,
    val imported: Int = 0,
    val duplicates: Int = 0,
    val error: String? = null
)

private class InterfaceUpdateManager(context: Context) {
    private val app = context.applicationContext
    private val root = File(app.filesDir, "interface_updates")
    private val versions = File(root, "versions")
    private val activeFile = AtomicFile(File(root, "active_version"))
    private val checking = AtomicBoolean(false)

    fun entryUrl(): String {
        return try {
            val version = activeFile.baseFile.takeIf { it.isFile }?.readText()?.trim().orEmpty()
            val activeEntry = if (version.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,79}"))) File(versions, version).canonicalFile else null
            if (activeEntry != null && File(activeEntry, "index.html").isFile) return Uri.fromFile(File(activeEntry, "index.html")).toString()
            val fallback = versions.listFiles()?.filter { it.isDirectory && it.name.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,79}")) && File(it, "index.html").isFile }?.maxByOrNull { it.lastModified() }
            if (fallback != null) {
                val pointer = activeFile.startWrite()
                try {
                    pointer.write(fallback.name.toByteArray(Charsets.UTF_8))
                    activeFile.finishWrite(pointer)
                } catch (error: Exception) {
                    activeFile.failWrite(pointer)
                    throw error
                }
                Uri.fromFile(File(fallback, "index.html")).toString()
            } else "file:///android_asset/index.html"
        } catch (_: Exception) { "file:///android_asset/index.html" }
    }

    fun checkForUpdates(onProgress: ((String, Int) -> Unit)? = null, onComplete: ((String) -> Unit)? = null, expectedVersion: String? = null) {
        if (!checking.compareAndSet(false, true)) {
            onComplete?.invoke("busy")
            return
        }
        executor.execute {
            var status = "failed"
            try {
                onProgress?.invoke("Checking for updates", 0)
                val manifest = JSONObject(String(fetchBytes(MANIFEST_URL, 1024 * 1024), Charsets.UTF_8))
                val version = manifest.optString("version")
                val entry = manifest.optString("entry", "index.html")
                if (!version.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,79}"))) throw IllegalArgumentException("Invalid update version")
                val current = activeFile.baseFile.takeIf { it.isFile }?.readText()?.trim().orEmpty()
                if (version == current) {
                    status = "latest"
                    return@execute
                }
                if (expectedVersion != null && expectedVersion != version) {
                    status = "unavailable"
                    return@execute
                }
                val files = manifest.optJSONArray("files") ?: throw IllegalArgumentException("Update manifest is invalid")
                if (files.length() !in 1..100 || entry != "index.html" || !safeRelativePath(entry)) throw IllegalArgumentException("Update manifest is invalid")
                root.mkdirs()
                versions.mkdirs()
                val staging = File(versions, ".staging_" + version)
                val destination = File(versions, version)
                staging.deleteRecursively()
                if (!staging.mkdirs()) throw IllegalStateException("Could not prepare update")
                var totalBytes = 0L
                var hasEntry = false
                for (i in 0 until files.length()) {
                    val item = files.optJSONObject(i) ?: throw IllegalArgumentException("Invalid update file entry")
                    val relative = item.optString("path")
                    val expected = item.optString("sha256").lowercase(Locale.ROOT)
                    if (!safeRelativePath(relative) || !expected.matches(Regex("[a-f0-9]{64}"))) throw IllegalArgumentException("Invalid update file metadata")
                    onProgress?.invoke("Downloading " + relative, ((i.toDouble() / files.length()) * 90).toInt())
                    val bytes = fetchBytes(BASE_URL + "/versions/" + version + "/" + relative, MAX_FILE_BYTES)
                    totalBytes += bytes.size
                    if (totalBytes > MAX_TOTAL_BYTES) throw IllegalArgumentException("Update bundle is too large")
                    val actual = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                    if (actual != expected) throw SecurityException("Update integrity check failed")
                    val output = File(staging, relative).canonicalFile
                    if (!output.path.startsWith(staging.canonicalPath + File.separator)) throw SecurityException("Invalid update destination")
                    output.parentFile?.mkdirs()
                    output.writeBytes(bytes)
                    if (relative == entry) hasEntry = true
                    onProgress?.invoke("Verifying " + relative, (((i + 1).toDouble() / files.length()) * 95).toInt())
                }
                if (!hasEntry || !File(staging, entry).isFile) throw IllegalArgumentException("Update entry point is missing")
                if (destination.exists() && !destination.deleteRecursively()) throw IllegalStateException("Could not replace staged version")
                if (!staging.renameTo(destination)) throw IllegalStateException("Could not activate downloaded files")
                val pointer = activeFile.startWrite()
                try {
                    pointer.write(version.toByteArray(Charsets.UTF_8))
                    activeFile.finishWrite(pointer)
                } catch (error: Exception) {
                    activeFile.failWrite(pointer)
                    throw error
                }
                pruneVersions(version)
                status = "updated"
                onProgress?.invoke("Update ready", 100)
            } catch (_: Exception) {
                status = "failed"
            } finally {
                checking.set(false)
                onComplete?.invoke(status)
            }
        }
    }

    private fun fetchBytes(address: String, limit: Int): ByteArray {
        val connection = (URL(address).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10000
            readTimeout = 20000
            instanceFollowRedirects = false
            setRequestProperty("Accept", "application/json, text/html, text/css, application/javascript, image/*, font/*, */*")
            setRequestProperty("Cache-Control", "no-cache")
        }
        try {
            if (connection.responseCode !in 200..299) throw IllegalStateException("Update server unavailable")
            if (connection.contentLength > limit) throw IllegalArgumentException("Update file exceeds size limit")
            val output = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(8192)
                var count: Int
                while (input.read(buffer).also { count = it } != -1) {
                    if (output.size() + count > limit) throw IllegalArgumentException("Update file exceeds size limit")
                    output.write(buffer, 0, count)
                }
            }
            return output.toByteArray()
        } finally { connection.disconnect() }
    }

    private fun safeRelativePath(value: String): Boolean {
        if (value.isBlank() || value.startsWith("/") || value.contains("\\")) return false
        return value.split("/").all { it.isNotBlank() && it != "." && it != ".." && it.matches(Regex("[A-Za-z0-9._-]{1,120}")) }
    }

    private fun pruneVersions(active: String) {
        try {
            versions.listFiles()?.filter { it.isDirectory && it.name != active && !it.name.startsWith(".staging_") }
                ?.sortedByDescending { it.lastModified() }?.drop(1)?.forEach { it.deleteRecursively() }
        } catch (_: Exception) { }
    }

    companion object {
        private const val BASE_URL = "https://www.lutan-tech.co.ke/apps/native/messages/updates"
        private const val MANIFEST_URL = BASE_URL + "/manifest.json"
        private const val MAX_FILE_BYTES = 20 * 1024 * 1024
        private const val MAX_TOTAL_BYTES = 50L * 1024L * 1024L
        private val executor = Executors.newSingleThreadExecutor()
    }
}

private class AppInfoBridge {
    @JavascriptInterface
    fun getReleaseInfo(): String {
        return try {
            val connection = (URL("https://www.lutan-tech.co.ke/apps/native/messages/updates/manifest.json").openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 5000
                setRequestProperty("Cache-Control", "no-cache")
            }
            try {
                if (connection.responseCode !in 200..299) return "{}"
                val manifest = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                JSONObject().put("version", manifest.optString("version", "1.0.1")).put("releaseDate", manifest.optString("saved_at", "")).toString()
            } finally { connection.disconnect() }
        } catch (_: Exception) { "{}" }
    }
}

class MainActivity : Activity() {
    companion object {
        @Volatile
        private var activeActivity: MainActivity? = null

        fun refreshOpenWebView() {
            activeActivity?.runOnUiThread {
                activeActivity?.refreshWebView()
            }
        }
    }

    private var webView: WebView? = null
    private lateinit var messageStorage: MessageStorage
    private lateinit var interfaceUpdates: InterfaceUpdateManager
    private var pageLoaded = false
    private var smsAccessReady = false
    private var progressDialog: ProgressDialog? = null
    private val importStarted = AtomicBoolean(false)
    private val mpesaImportStarted = AtomicBoolean(false)
    private val mpesaImportCancelled = AtomicBoolean(false)
    private val importCancelled = AtomicBoolean(false)

    private val smsPermissions = arrayOf(
        Manifest.permission.RECEIVE_SMS,
        Manifest.permission.READ_SMS,
        Manifest.permission.READ_CONTACTS
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        activeActivity = this
        interfaceUpdates = InterfaceUpdateManager(this)

        window.statusBarColor = Color.rgb(11, 12, 14)
        window.navigationBarColor = Color.rgb(11, 12, 14)

        val numbersFile = File(filesDir, "numbers.js")

        if (!numbersFile.exists()) {
            assets.open("numbers.js").use {
                numbersFile.writeBytes(it.readBytes())
            }
        }

        messageStorage = MessageStorage(this, File(filesDir, "messages.json"))
        messageStorage.deleteDummyMessages()

        webView = WebView(this).apply {
            addJavascriptInterface(NumberStorage(numbersFile), "AndroidNumbers")
            addJavascriptInterface(messageStorage, "AndroidMessages")
            addJavascriptInterface(ImportBridge(this@MainActivity), "AndroidImport")
            addJavascriptInterface(ContactsBridge(this@MainActivity), "AndroidContacts")
            addJavascriptInterface(AppInfoBridge(), "AndroidAppInfo")
            addJavascriptInterface(NotificationsBridge(this@MainActivity, this, interfaceUpdates), "AndroidNotifications")

            setBackgroundColor(Color.rgb(5, 6, 8))

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                allowFileAccess = true
                allowContentAccess = false
                loadsImagesAutomatically = true
                setSupportZoom(false)
                builtInZoomControls = false
                displayZoomControls = false
                useWideViewPort = true
                loadWithOverviewMode = true
                javaScriptCanOpenWindowsAutomatically = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            }

            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    pageLoaded = true
                    refreshWebView()
                    view?.evaluateJavascript("if(typeof loadRemoteNotifications==='function'){loadRemoteNotifications();}", null)
                    scheduleInboxImport()
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onJsConfirm(
                    view: WebView?,
                    url: String?,
                    message: String?,
                    result: JsResult
                ): Boolean {
                    AlertDialog.Builder(this@MainActivity)
                        .setMessage(message ?: "Are you sure?")
                        .setPositiveButton("Delete") { _, _ -> result.confirm() }
                        .setNegativeButton("Cancel") { _, _ -> result.cancel() }
                        .setOnCancelListener { result.cancel() }
                        .show()

                    return true
                }
            }
        }

        setContentView(webView)

        webView?.loadUrl(interfaceUpdates.entryUrl())
        handleNotificationIntent(intent)

        requestSmsPermissions()
    }

    fun startMpesaImport() {
        if (importStarted.get()) {
            Toast.makeText(this, "Wait for the inbox import to finish first.", Toast.LENGTH_SHORT).show()
            return
        }
        if (!smsAccessReady || !pageLoaded) {
            Toast.makeText(this, "SMS permission is required.", Toast.LENGTH_SHORT).show()
            return
        }
        if (!mpesaImportStarted.compareAndSet(false, true)) return
        mpesaImportCancelled.set(false)
        val dialog = ProgressDialog(this).apply {
            setTitle("Importing M PESA messages")
            setMessage("Scanning your SMS inbox...")
            setProgressStyle(ProgressDialog.STYLE_HORIZONTAL)
            isIndeterminate = false
            max = 1
            progress = 0
            setCancelable(false)
            setButton(DialogInterface.BUTTON_NEGATIVE, "Cancel") { _, _ ->
                mpesaImportCancelled.set(true)
                setMessage("Saving matching messages...")
                getButton(DialogInterface.BUTTON_NEGATIVE)?.isEnabled = false
            }
        }
        progressDialog = dialog
        dialog.show()
        SmsWorker.executor.execute {
            val outcome = importMpesaMessages()
            runOnUiThread {
                dialog.dismiss()
                if (progressDialog === dialog) progressDialog = null
                mpesaImportStarted.set(false)
                refreshWebView()
                val title = if (outcome.success || outcome.cancelled) "M PESA import" else "Import failed"
                val message = if (outcome.success || outcome.cancelled) {
                    "Imported: ${outcome.imported}\nDuplicates skipped: ${outcome.duplicates}" +
                        if (outcome.cancelled) "\nImport cancelled." else "\nM PESA import complete."
                } else {
                    "${outcome.error ?: "Unable to import M PESA messages."}\nSaved: ${outcome.imported}"
                }
                AlertDialog.Builder(this).setTitle(title).setMessage(message).setPositiveButton("OK", null).show()
            }
        }
    }

    private fun importMpesaMessages(): ImportOutcome {
        if (checkSelfPermission(Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) {
            return ImportOutcome(success = false, error = "SMS permission was not granted.")
        }
        var total = 0
        var imported = 0
        var duplicates = 0
        var processed = 0
        try {
            val cursor = contentResolver.query(
                Telephony.Sms.Inbox.CONTENT_URI,
                arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE),
                null, null, "${Telephony.Sms.DATE} DESC"
            ) ?: return ImportOutcome(success = false, error = "Could not access your SMS inbox.")
            cursor.use { c ->
                total = c.count
                val addressIndex = c.getColumnIndexOrThrow(Telephony.Sms.ADDRESS)
                val bodyIndex = c.getColumnIndexOrThrow(Telephony.Sms.BODY)
                val dateIndex = c.getColumnIndexOrThrow(Telephony.Sms.DATE)
                var batch = JSONArray()
                fun saveBatch(): Boolean {
                    if (batch.length() == 0) return true
                    val stats = messageStorage.importSms(batch) ?: return false
                    imported += stats.first
                    duplicates += stats.second
                    batch = JSONArray()
                    return true
                }
                while (c.moveToNext()) {
                    if (mpesaImportCancelled.get()) {
                        if (!saveBatch()) return ImportOutcome(false, true, total, imported, duplicates, "Could not save matching messages.")
                        return ImportOutcome(false, true, total, imported, duplicates)
                    }
                    val sender = c.getString(addressIndex).orEmpty()
                    val body = c.getString(bodyIndex).orEmpty()
                    val normalizedSender = sender.uppercase(Locale.ROOT).replace(Regex("[^A-Z0-9]"), "")
                    val normalizedBody = body.uppercase(Locale.ROOT)
                    val isMpesa = normalizedSender.contains("MPESA") ||
                        (normalizedBody.contains("M-PESA") && normalizedBody.contains("CONFIRMED"))
                    if (sender.isNotBlank() && body.isNotBlank() && isMpesa) {
                        batch.put(MessageStorage.createSms(sender, body, c.getLong(dateIndex), false))
                    }
                    processed++
                    if (batch.length() >= 500 && !saveBatch()) {
                        return ImportOutcome(false, total = total, imported = imported, duplicates = duplicates, error = "Could not save an import batch.")
                    }
                    if (processed % 100 == 0 || processed == total) {
                        runOnUiThread {
                            progressDialog?.takeIf { it.isShowing }?.apply {
                                max = total.coerceAtLeast(1)
                                progress = processed.coerceAtMost(total.coerceAtLeast(1))
                                setMessage("Scanning inbox: $processed / $total")
                            }
                        }
                    }
                }
                if (!saveBatch()) return ImportOutcome(false, total = total, imported = imported, duplicates = duplicates, error = "Could not save the final batch.")
            }
            return ImportOutcome(true, total = total, imported = imported, duplicates = duplicates)
        } catch (e: Exception) {
            return ImportOutcome(false, total = total, imported = imported, duplicates = duplicates, error = e.message ?: "An unexpected import error occurred.")
        }
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 101)
        }
    }

    fun openNotification(type: String, version: String?) {
        if (type.equals("app-download", true)) {
            runOnUiThread {
                AlertDialog.Builder(this)
                    .setTitle("App update available")
                    .setMessage(if (version.isNullOrBlank()) "Check for and download the latest app interface?" else "Download app interface version " + version + "?")
                    .setPositiveButton("Check") { _, _ ->
                        interfaceUpdates.checkForUpdates({ label, percent ->
                            runOnUiThread {
                                webView?.evaluateJavascript("if(window.setAppUpdateProgress)window.setAppUpdateProgress(" + JSONObject.quote(label) + "," + percent + ",true);", null)
                            }
                        }, { status ->
                            runOnUiThread {
                                when (status) {
                                    "updated" -> webView?.post { webView?.loadUrl(interfaceUpdates.entryUrl()) }
                                    "latest" -> {
                                        webView?.evaluateJavascript("if(window.setAppUpdateProgress)window.setAppUpdateProgress('',0,false);", null)
                                        AlertDialog.Builder(this).setMessage("You're using the latest version.").setPositiveButton("OK", null).show()
                                    }
                                    "unavailable" -> {
                                        webView?.evaluateJavascript("if(window.setAppUpdateProgress)window.setAppUpdateProgress('',0,false);", null)
                                        Toast.makeText(this, "That version is not available in the update manifest.", Toast.LENGTH_LONG).show()
                                    }
                                    "busy" -> Toast.makeText(this, "An update check is already running.", Toast.LENGTH_SHORT).show()
                                    else -> {
                                        webView?.evaluateJavascript("if(window.setAppUpdateProgress)window.setAppUpdateProgress('',0,false);", null)
                                        Toast.makeText(this, "Update failed. Your current version is unchanged.", Toast.LENGTH_LONG).show()
                                    }
                                }
                            }
                        }, version?.takeIf { it.isNotBlank() })
                    }
                    .setNegativeButton("Not now", null)
                    .show()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleNotificationIntent(intent)
    }

    private fun handleNotificationIntent(intent: Intent?) {
        if (intent?.getBooleanExtra("open_notification", false) != true) return
        intent.removeExtra("open_notification")
        openNotification(intent.getStringExtra("notification_type") ?: "system", intent.getStringExtra("notification_version"))
    }

    private fun requestSmsPermissions() {
        smsAccessReady = checkSelfPermission(
            Manifest.permission.READ_SMS
        ) == PackageManager.PERMISSION_GRANTED

        if (smsPermissions.all {
                checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
            }) {
            scheduleInboxImport()
            requestNotificationPermission()
        } else {
            requestPermissions(smsPermissions, 100)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)

        if (requestCode == 100) {
            webView?.evaluateJavascript("if(typeof loadDeviceContacts==='function'){loadDeviceContacts();}", null)
            smsAccessReady = checkSelfPermission(
                Manifest.permission.READ_SMS
            ) == PackageManager.PERMISSION_GRANTED

            if (smsAccessReady) {
                scheduleInboxImport()
            }
            requestNotificationPermission()
            if (!smsAccessReady) {
                Toast.makeText(
                    this,
                    "Allow SMS access to import your inbox.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun scheduleInboxImport() {
        if (!pageLoaded || !smsAccessReady) return
        if (!importStarted.compareAndSet(false, true)) return

        importCancelled.set(false)
        showImportDialog()

        SmsWorker.executor.execute {
            val outcome = importInboxMessages()

            runOnUiThread {
                finishImport(outcome)
            }
        }
    }

    private fun showImportDialog() {
        val dialog = ProgressDialog(this).apply {
            setTitle("Importing SMS messages")
            setMessage("Preparing your inbox...")
            setProgressStyle(ProgressDialog.STYLE_HORIZONTAL)
            isIndeterminate = false
            max = 1
            progress = 0
            setCancelable(false)

            setButton(DialogInterface.BUTTON_NEGATIVE, "Cancel") { _, _ ->
                importCancelled.set(true)
                setMessage("Saving imported messages...")
                getButton(DialogInterface.BUTTON_NEGATIVE)?.isEnabled = false
            }
        }

        progressDialog = dialog
        dialog.show()
    }

    private fun updateImportProgress(processed: Int, total: Int) {
        runOnUiThread {
            val dialog = progressDialog ?: return@runOnUiThread
            val safeTotal = total.coerceAtLeast(1)

            dialog.max = safeTotal
            dialog.progress = processed.coerceAtMost(safeTotal)
            dialog.setMessage(
                "$processed / $total messages processed\n" +
                        "${if (total > 0) processed * 100 / total else 0}% completed"
            )
        }
    }

    private fun importInboxMessages(): ImportOutcome {
        val marker = File(filesDir, "sms_inbox_imported_v3")

        if (marker.exists()) {
            return ImportOutcome(success = true)
        }

        if (checkSelfPermission(Manifest.permission.READ_SMS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return ImportOutcome(
                success = false,
                error = "SMS permission was not granted."
            )
        }

        var total = 0
        var imported = 0
        var duplicates = 0
        var processed = 0

        try {
            val cursor = contentResolver.query(
                Telephony.Sms.Inbox.CONTENT_URI,
                arrayOf(
                    Telephony.Sms.ADDRESS,
                    Telephony.Sms.BODY,
                    Telephony.Sms.DATE
                ),
                null,
                null,
                "${Telephony.Sms.DATE} DESC"
            ) ?: return ImportOutcome(
                success = false,
                error = "Could not access your SMS inbox."
            )

            cursor.use { smsCursor ->
                total = smsCursor.count
                updateImportProgress(0, total)

                val addressIndex = smsCursor.getColumnIndexOrThrow(
                    Telephony.Sms.ADDRESS
                )
                val bodyIndex = smsCursor.getColumnIndexOrThrow(
                    Telephony.Sms.BODY
                )
                val dateIndex = smsCursor.getColumnIndexOrThrow(
                    Telephony.Sms.DATE
                )

                var batch = JSONArray()

                fun saveBatch(): Boolean {
                    if (batch.length() == 0) return true

                    val stats = messageStorage.importSms(batch) ?: return false

                    imported += stats.first
                    duplicates += stats.second
                    batch = JSONArray()
                    return true
                }

                while (smsCursor.moveToNext()) {
                    if (importCancelled.get()) {
                        if (!saveBatch()) {
                            return ImportOutcome(
                                success = false,
                                cancelled = true,
                                total = total,
                                imported = imported,
                                duplicates = duplicates,
                                error = "Could not save the remaining messages."
                            )
                        }

                        return ImportOutcome(
                            success = false,
                            cancelled = true,
                            total = total,
                            imported = imported,
                            duplicates = duplicates
                        )
                    }

                    val address = smsCursor.getString(addressIndex)
                    val body = smsCursor.getString(bodyIndex)
                    val timestamp = smsCursor.getLong(dateIndex)

                    if (!address.isNullOrBlank() && !body.isNullOrBlank()) {
                        batch.put(
                            MessageStorage.createSms(
                                address,
                                body,
                                timestamp,
                                false
                            )
                        )
                    }

                    processed++

                    if (batch.length() >= 1000) {
                        if (!saveBatch()) {
                            return ImportOutcome(
                                success = false,
                                total = total,
                                imported = imported,
                                duplicates = duplicates,
                                error = "Could not save an import batch."
                            )
                        }
                    }

                    if (processed % 100 == 0 || processed == total) {
                        updateImportProgress(processed, total)
                    }
                }

                if (!saveBatch()) {
                    return ImportOutcome(
                        success = false,
                        total = total,
                        imported = imported,
                        duplicates = duplicates,
                        error = "Could not save the final import batch."
                    )
                }
            }

            if (importCancelled.get()) {
                return ImportOutcome(
                    success = false,
                    cancelled = true,
                    total = total,
                    imported = imported,
                    duplicates = duplicates
                )
            }

            marker.writeText("1")

            return ImportOutcome(
                success = true,
                total = total,
                imported = imported,
                duplicates = duplicates
            )
        } catch (e: Exception) {
            return ImportOutcome(
                success = false,
                total = total,
                imported = imported,
                duplicates = duplicates,
                error = e.message ?: "An unexpected import error occurred."
            )
        }
    }

    private fun finishImport(outcome: ImportOutcome) {
        val dialog = progressDialog

        refreshWebView()

        if (outcome.success) {
            if (outcome.total == 0) {
                dialog?.dismiss()
            } else {
                dialog?.apply {
                    max = outcome.total.coerceAtLeast(1)
                    progress = outcome.total.coerceAtLeast(1)
                    setMessage(
                        "Import complete!\n\n" +
                                "Imported: ${outcome.imported}\n" +
                                "Duplicates skipped: ${outcome.duplicates}\n" +
                                "Inbox messages: ${outcome.total}"
                    )

                    setButton(DialogInterface.BUTTON_NEGATIVE, "Done") { _, _ ->
                        dismiss()
                    }

                    getButton(DialogInterface.BUTTON_NEGATIVE)?.isEnabled = true
                }
            }
        } else {
            dialog?.dismiss()

            if (outcome.cancelled) {
                Toast.makeText(
                    this,
                    "Import stopped. ${outcome.imported} messages were saved.",
                    Toast.LENGTH_LONG
                ).show()
            } else {
                AlertDialog.Builder(this)
                    .setTitle("Import failed")
                    .setMessage(
                        (outcome.error ?: "Unable to import messages.") +
                                "\n\nSaved so far: ${outcome.imported}"
                    )
                    .setPositiveButton("OK", null)
                    .show()
            }

            importStarted.set(false)
        }

        progressDialog = if (outcome.success && outcome.total > 0) {
            dialog
        } else {
            null
        }
    }

    private fun refreshWebView() {
        if (!pageLoaded) return

        webView?.evaluateJavascript(
            "if(typeof refreshMessagesFromAndroid==='function'){refreshMessagesFromAndroid();}",
            null
        )
    }

    override fun onResume() {
        super.onResume()
        refreshWebView()
        webView?.evaluateJavascript("if(typeof loadRemoteNotifications==='function'){loadRemoteNotifications();}", null)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        webView?.saveState(outState)
        super.onSaveInstanceState(outState)
    }

    @Deprecated("Deprecated in Android")
    override fun onBackPressed() {
        val view = webView
        if (view == null) {
            super.onBackPressed()
            return
        }
        view.evaluateJavascript(
            "if(typeof closeTopOverlay==='function'&&closeTopOverlay()){true;}else if(typeof closeThread==='function'&&document.getElementById('phone-frame')?.classList.contains('in-thread')){closeThread();true;}else{false;}"
        ) { result ->
            if (result == "true") return@evaluateJavascript
            if (view.canGoBack()) view.goBack() else super.onBackPressed()
        }
    }

    override fun onDestroy() {
        importCancelled.set(true)
        progressDialog?.dismiss()
        progressDialog = null

        if (activeActivity === this) {
            activeActivity = null
        }

        webView?.apply {
            stopLoading()
            loadUrl("about:blank")
            removeJavascriptInterface("AndroidNumbers")
            removeJavascriptInterface("AndroidMessages")
            removeJavascriptInterface("AndroidImport")
            removeJavascriptInterface("AndroidContacts")
            removeJavascriptInterface("AndroidNotifications")
            removeAllViews()
            destroy()
        }

        webView = null
        pageLoaded = false

        super.onDestroy()
    }
}


private class NotificationsBridge(private val context: MainActivity, private val webView: WebView, private val interfaceUpdates: InterfaceUpdateManager) {
    private val preferences = context.getSharedPreferences("remote_notifications", Context.MODE_PRIVATE)
    private val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    init {
        if (Build.VERSION.SDK_INT >= 26) {
            notificationManager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Messages notifications", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "App updates and important Messages notifications"
            })
        }
    }

    @JavascriptInterface
    fun getCached(): String = preferences.getString("items", "[]") ?: "[]"

    @JavascriptInterface
    fun markRead(id: String) {
        updateReadState(setOf(id), true)
    }

    @JavascriptInterface
    fun markAllRead() {
        val items = try { JSONArray(preferences.getString("items", "[]") ?: "[]") } catch (_: Exception) { JSONArray() }
        val ids = (0 until items.length()).mapNotNull { items.optJSONObject(it)?.optString("id")?.takeIf { value -> value.isNotBlank() } }.toSet()
        updateReadState(ids, true)
    }

    private fun updateReadState(ids: Set<String>, read: Boolean) {
        val items = try { JSONArray(preferences.getString("items", "[]") ?: "[]") } catch (_: Exception) { JSONArray() }
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            if (item.optString("id") in ids) item.put("read", read)
        }
        preferences.edit().putString("items", items.toString()).apply()
    }

    @JavascriptInterface
    fun open(type: String, version: String?) {
        context.runOnUiThread { context.openNotification(type, version) }
    }

    private fun showNativeNotification(item: JSONObject) {
        val id = item.optString("id")
        if (id.isBlank()) return
        val type = item.optString("type", "system")
        val data = item.optJSONObject("data") ?: JSONObject()
        val version = data.optString("version").takeIf { it.isNotBlank() }
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("open_notification", true)
            putExtra("notification_type", type)
            putExtra("notification_version", version)
        }
        val pending = PendingIntent.getActivity(context, id.hashCode(), intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(context, CHANNEL_ID) else Notification.Builder(context)
        val notification = builder
            .setSmallIcon(context.applicationInfo.icon)
            .setContentTitle(item.optString("title", "Messages"))
            .setContentText(item.optString("body", ""))
            .setStyle(Notification.BigTextStyle().bigText(item.optString("body", "")))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setPriority(Notification.PRIORITY_DEFAULT)
            .build()
        notificationManager.notify(id.hashCode(), notification)
    }

    @JavascriptInterface
    fun fetch() {
        executor.execute {
            var connection: java.net.HttpURLConnection? = null
            try {
                connection = (java.net.URL(ENDPOINT).openConnection() as java.net.HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 8000
                    readTimeout = 10000
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("Cache-Control", "no-cache")
                }
                if (connection.responseCode !in 200..299) return@execute
                val raw = connection.inputStream.bufferedReader().use { it.readText() }
                val root = org.json.JSONTokener(raw).nextValue()
                val source = when (root) {
                    is JSONArray -> root
                    is JSONObject -> root.optJSONArray("notifications")
                        ?: root.optJSONArray("data")
                        ?: root.optJSONArray("results")
                        ?: root.optJSONObject("data")?.optJSONArray("notifications")
                        ?: if (root.has("id") || root.has("title") || root.has("message")) JSONArray().put(root) else null
                    else -> null
                } ?: return@execute

                val cached = try { JSONArray(preferences.getString("items", "[]") ?: "[]") } catch (_: Exception) { JSONArray() }
                val cachedRead = HashMap<String, Boolean>()
                for (i in 0 until cached.length()) cached.optJSONObject(i)?.let { cachedRead[it.optString("id")] = it.optBoolean("read", false) }
                val normalized = JSONArray()
                for (i in 0 until source.length()) {
                    val item = source.optJSONObject(i) ?: continue
                    val addedAt = item.optString("added_at", item.optString("added-at", item.optString("addedAt", "")))
                    val type = item.optString("type", "general")
                    val urgency = item.optString("urgency", item.optString("priority", "normal"))
                    val id = item.optString("id")
                    val read = cachedRead[id] == true || item.optBoolean("read", false)
                    item.put("type", type)
                    item.put("added_at", addedAt)
                    item.put("added-at", addedAt)
                    item.put("read", read)
                    item.put("urgency", urgency)
                    normalized.put(item)
                }

                val result = normalized.toString()
                val ids = (preferences.getStringSet("seen_ids", emptySet()) ?: emptySet()).toMutableSet()
                val firstFetch = !preferences.contains("seen_ids")
                for (i in 0 until normalized.length()) {
                    val item = normalized.optJSONObject(i) ?: continue
                    val id = item.optString("id")
                    if (id.isNotBlank() && !firstFetch && ids.add(id)) showNativeNotification(item)
                }
                for (i in 0 until normalized.length()) normalized.optJSONObject(i)?.optString("id")?.takeIf { it.isNotBlank() }?.let { ids.add(it) }
                preferences.edit().putStringSet("seen_ids", ids).putString("items", result).putLong("fetched_at", System.currentTimeMillis()).apply()
                webView.post {
                    webView.evaluateJavascript(
                        "if(window.onRemoteNotificationsFetched){window.onRemoteNotificationsFetched(" + JSONObject.quote(result) + ");}",
                        null
                    )
                }
            } catch (_: Exception) {
            } finally {
                connection?.disconnect()
            }
        }
    }

    companion object {
        private const val ENDPOINT = "https://www.lutan-tech.co.ke/apps/native/messages/notifications"
        private const val CHANNEL_ID = "messages_notifications"
        private val executor = Executors.newSingleThreadExecutor()
    }
}

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) {
            return
        }

        val pendingResult = goAsync()
        val appContext = context.applicationContext

        SmsWorker.executor.execute {
            try {
                val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent)
                if (parts.isEmpty()) return@execute

                val sender = parts.first().originatingAddress ?: return@execute
                val body = parts.joinToString("") { it.messageBody ?: "" }
                val timestamp = parts.maxOf { it.timestampMillis }

                MessageStorage(
                    appContext,
                    File(appContext.filesDir, "messages.json")
                ).addSms(sender, body, timestamp)

                MainActivity.refreshOpenWebView()
            } catch (_: Exception) {
            } finally {
                pendingResult.finish()
            }
        }
    }
}

private class NumberStorage(private val file: File) {
    @JavascriptInterface
    @Synchronized
    fun loadNumbers(): String {
        return try {
            val source = file.readText()
            val json = source
                .substringAfter("=", "[]")
                .trim()
                .removeSuffix(";")
                .trim()

            JSONArray(json)
            json
        } catch (_: Exception) {
            "[]"
        }
    }

    @JavascriptInterface
    @Synchronized
    fun saveNumbers(json: String): Boolean {
        return try {
            val array = JSONArray(json)
            writeAtomically(file, "window.num_dict = $array;\n")
            true
        } catch (_: Exception) {
            false
        }
    }
}

private class MessageDatabase(context: Context) : SQLiteOpenHelper(context, "messages.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE messages(id TEXT PRIMARY KEY, group_key TEXT NOT NULL, timestamp INTEGER NOT NULL DEFAULT 0, unread INTEGER NOT NULL DEFAULT 0, fingerprint TEXT, body TEXT NOT NULL)")
        db.execSQL("CREATE INDEX idx_messages_group_time ON messages(group_key, timestamp DESC)")
        db.execSQL("CREATE INDEX idx_messages_time ON messages(timestamp DESC)")
        db.execSQL("CREATE INDEX idx_messages_fingerprint ON messages(fingerprint)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}
}

class MessageStorage(context: Context, private val file: File) {
    companion object {
        private val storageLock = Any()
        fun createSms(sender: String, body: String, timestamp: Long, unread: Boolean = true): JSONObject {
            val fingerprint = "$sender|$timestamp|$body"
            val safeSender = sender.filter { it.isLetterOrDigit() }.takeLast(24)
            val groupKey = "sms_${safeSender.ifBlank { "unknown" }}"
            val id = "sms_${timestamp}_${fingerprint.hashCode().toUInt().toString(16)}"
            return JSONObject().apply {
                put("id", id); put("groupKey", groupKey); put("sender", sender); put("address", sender); put("text", body)
                put("time", SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault()).format(Date(timestamp)))
                put("timestamp", timestamp); put("unread", unread); put("type", "sms"); put("source", "sms"); put("smsFingerprint", fingerprint)
            }
        }
    }
    private val helper = MessageDatabase(context.applicationContext)
    fun deleteDummyMessages() = synchronized(storageLock) {
        helper.writableDatabase.delete("messages", "id IN ('m1','m2','m3','m4','m5','m6','m7','m8','m9','m10','m11')", null)
    }
    init {
        synchronized(storageLock) {
            val db = helper.writableDatabase
            val count = db.rawQuery("SELECT COUNT(*) FROM messages", null).use { it.moveToFirst(); it.getLong(0) }
            if (file.exists() && count == 0L) {
                db.beginTransaction()
                try {
                    val old = JSONArray(file.readText())
                    for (i in 0 until old.length()) old.optJSONObject(i)?.let { putMessage(db, it) }
                    db.setTransactionSuccessful()
                } catch (_: Exception) {
                } finally { db.endTransaction() }
            }
        }
    }
    private fun putMessage(db: SQLiteDatabase, item: JSONObject) {
        val sender = item.optString("sender", item.optString("address")).filter { it.isLetterOrDigit() }.uppercase()
        val text = item.optString("text")
        val isMpesa = (item.optString("source") == "sms" || item.optString("type") == "sms") && (sender == "MPESA" || sender == "SAFARICOMMPESA" || (text.contains(Regex("M[ -]?PESA", RegexOption.IGNORE_CASE)) && text.contains(Regex("confirmed", RegexOption.IGNORE_CASE))))
        val group = if (isMpesa) "mpesa" else item.optString("groupKey").ifBlank { "sms_${item.optString("address").filter { c -> c.isDigit() }.takeLast(15)}" }
        if (isMpesa) item.put("groupKey", "mpesa")
        val values = ContentValues().apply {
            put("id", item.optString("id").ifBlank { "msg_${System.nanoTime()}" }); put("group_key", group)
            put("timestamp", item.optLong("timestamp")); put("unread", if (item.optBoolean("unread")) 1 else 0)
            put("fingerprint", item.optString("smsFingerprint").ifBlank { null }); put("body", item.toString())
        }
        db.insertWithOnConflict("messages", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }
    @JavascriptInterface fun loadConversations(offset: Int, limit: Int): String {
        synchronized(storageLock) {
            val db = helper.readableDatabase; val out = JSONArray()
            val cursor = db.rawQuery("SELECT group_key, MAX(timestamp) latest, SUM(unread) unread_count, COUNT(*) total FROM messages GROUP BY group_key ORDER BY latest DESC LIMIT ? OFFSET ?", arrayOf(limit.coerceIn(1, 50).toString(), offset.coerceAtLeast(0).toString()))
            cursor.use { while (it.moveToNext()) {
                val key = it.getString(0); val latest = db.rawQuery("SELECT body FROM messages WHERE group_key=? ORDER BY timestamp DESC LIMIT 1", arrayOf(key)).use { c -> if (c.moveToFirst()) JSONObject(c.getString(0)) else JSONObject() }
                out.put(JSONObject().put("groupKey", key).put("latestMessage", latest).put("unreadCount", it.getInt(2)).put("total", it.getInt(3)))
            } }
            return out.toString()
        }
    }
    @JavascriptInterface fun getConversationCount(): Int = synchronized(storageLock) { helper.readableDatabase.rawQuery("SELECT COUNT(DISTINCT group_key) FROM messages", null).use { if (it.moveToFirst()) it.getInt(0) else 0 } }
    @JavascriptInterface fun getTotalUnread(): Int = synchronized(storageLock) { helper.readableDatabase.rawQuery("SELECT COALESCE(SUM(unread),0) FROM messages", null).use { if (it.moveToFirst()) it.getInt(0) else 0 } }
    @JavascriptInterface fun loadThread(groupKey: String, offset: Int, limit: Int): String {
        synchronized(storageLock) {
            val out = JSONArray()
            val c = helper.readableDatabase.rawQuery("SELECT body,unread FROM messages WHERE group_key=? ORDER BY timestamp DESC LIMIT ? OFFSET ?", arrayOf(groupKey, limit.coerceIn(1, 50).toString(), offset.coerceAtLeast(0).toString()))
            c.use { while (it.moveToNext()) out.put(JSONObject(it.getString(0)).put("unread", it.getInt(1) != 0)) }
            return out.toString()
        }
    }
    @JavascriptInterface fun getThreadCount(groupKey: String): Int = synchronized(storageLock) { helper.readableDatabase.rawQuery("SELECT COUNT(*) FROM messages WHERE group_key=?", arrayOf(groupKey)).use { if (it.moveToFirst()) it.getInt(0) else 0 } }
    @JavascriptInterface fun loadGroupMessages(groupKey: String): String = synchronized(storageLock) {
        val out = JSONArray(); helper.readableDatabase.rawQuery("SELECT body FROM messages WHERE group_key=? ORDER BY timestamp DESC", arrayOf(groupKey)).use { c -> while (c.moveToNext()) out.put(JSONObject(c.getString(0))) }; out.toString()
    }
    @JavascriptInterface fun saveMessages(json: String): Boolean = synchronized(storageLock) {
        try { val incoming = JSONArray(json); val db = helper.writableDatabase; db.beginTransaction(); try { for (i in 0 until incoming.length()) incoming.optJSONObject(i)?.let { putMessage(db, it) }; db.setTransactionSuccessful() } finally { db.endTransaction() }; true } catch (_: Exception) { false }
    }
    private fun markRead(groupKey: String?) {
        val values=ContentValues().apply { put("unread",0) }
        if(groupKey==null) helper.writableDatabase.update("messages",values,null,null)
        else helper.writableDatabase.update("messages",values,"group_key=?",arrayOf(groupKey))
    }
    @JavascriptInterface fun markThreadRead(groupKey: String) = synchronized(storageLock) { markRead(groupKey) }
    @JavascriptInterface fun markAllRead() = synchronized(storageLock) { markRead(null) }
    @JavascriptInterface fun deleteMessage(id: String) = synchronized(storageLock) { helper.writableDatabase.delete("messages", "id=?", arrayOf(id)) }
    @JavascriptInterface fun deleteThread(groupKey: String) = synchronized(storageLock) { helper.writableDatabase.delete("messages", "group_key=?", arrayOf(groupKey)) }
    fun addSms(sender: String, body: String, timestamp: Long) { synchronized(storageLock) { try { putMessage(helper.writableDatabase, createSms(sender, body, timestamp, true)) } catch (_: Exception) {} } }
    fun importSms(incoming: JSONArray): Pair<Int, Int>? = synchronized(storageLock) {
        try { val db = helper.writableDatabase; var added=0; var duplicates=0; db.beginTransaction(); try {
            for (i in 0 until incoming.length()) { val item=incoming.optJSONObject(i) ?: continue; val fp=item.optString("smsFingerprint")
                val exists = if (fp.isNotBlank()) db.rawQuery("SELECT 1 FROM messages WHERE fingerprint=? LIMIT 1", arrayOf(fp)).use { it.moveToFirst() } else false
                if (exists) duplicates++ else { putMessage(db,item); added++ }
            }; db.setTransactionSuccessful()
        } finally { db.endTransaction() }; Pair(added,duplicates) } catch (_: Exception) { null }
    }
}
private fun writeAtomically(file: File, content: String) {
    val temp = File(file.parentFile, file.name + ".tmp")
    temp.writeText(content)

    if (file.exists() && !file.delete()) {
        temp.delete()
        throw IllegalStateException("Could not replace ${file.name}")
    }

    if (!temp.renameTo(file)) {
        temp.copyTo(file, overwrite = true)
        temp.delete()
    }
}

private class ImportBridge(private val activity: MainActivity) {
    @JavascriptInterface
    fun importMpesaInbox() {
        activity.runOnUiThread { activity.startMpesaImport() }
    }
}

private class ContactsBridge(private val activity: MainActivity) {
    @JavascriptInterface
    fun loadContacts(): String {
        if (activity.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return "[]"
        val result = JSONArray()
        val uri = android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI
        val projection = arrayOf(android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER)
        val cursor = activity.contentResolver.query(uri, projection, null, null, android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " COLLATE NOCASE ASC") ?: return "[]"
        cursor.use {
            val nameIndex = it.getColumnIndexOrThrow(android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
            val numberIndex = it.getColumnIndexOrThrow(android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER)
            while (it.moveToNext()) {
                val name = it.getString(nameIndex)?.trim().orEmpty()
                val number = it.getString(numberIndex)?.trim().orEmpty()
                if (name.isNotBlank() && number.isNotBlank()) result.put(JSONObject().put("name", name).put("phone", number))
            }
        }
        return result.toString()
    }
}