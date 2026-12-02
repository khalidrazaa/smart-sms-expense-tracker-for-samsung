package com.samsung.spendtracker.receiver

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import com.samsung.spendtracker.data.AppDatabase
import com.samsung.spendtracker.data.PaymentMode
import com.samsung.spendtracker.data.TransactionEntity
import com.samsung.spendtracker.data.TransactionType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 100% Read-Only Android NotificationListenerService.
 * Listens for transaction alerts posted by:
 *  - Amazon / Amazon Pay app notifications (in.amazon.mShop.android.shopping, com.amazon.mShop.android.shopping)
 *  - Email apps (Microsoft Outlook, Samsung Email, Gmail, Yahoo Mail, Proton, Spark, BlueMail, K-9, Thunderbird, Zoho)
 *  - UPI & Payment apps (GPay, PhonePe, Paytm, CRED, BHIM)
 *
 * SAFETY GUARANTEE: Never calls cancelNotification() or cancelAllNotifications().
 * Every notification, email, and SMS stays untouched on the user's phone.
 */
class TransactionNotificationListener : NotificationListenerService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onListenerConnected() {
        super.onListenerConnected()
        activeInstance = this
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        if (activeInstance === this) {
            activeInstance = null
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val pkg = sbn.packageName ?: return

        // Ignore our own notifications and persistent foreground service banners
        if (pkg == packageName) return
        val notification = sbn.notification ?: return
        if ((notification.flags and Notification.FLAG_ONGOING_EVENT) != 0) return

        val sourceCategory = classifyPackage(this, pkg) ?: return
        val candidates = extractCandidateTexts(notification, pkg, sourceCategory)
        if (candidates.isEmpty()) return

        val postTime = if (sbn.postTime > 0L) sbn.postTime else System.currentTimeMillis()
        val appLabel = getFriendlyAppName(pkg, sourceCategory)

        serviceScope.launch {
            val dao = AppDatabase.getDatabase(applicationContext).transactionDao()
            for (rawText in candidates) {
                val mode = resolvePaymentMode(sourceCategory, rawText)
                val parsed = SmsParser.parse(rawText, postTime, mode) ?: continue

                val enrichedEntity = parsed.copy(
                    accountDetails = parsed.accountDetails ?: appLabel,
                    comment = formatComment(appLabel, parsed)
                )

                val inserted = insertWithDeduplication(dao, enrichedEntity, rawText)
                if (inserted) {
                    showLoggedNotification(applicationContext, enrichedEntity, appLabel)
                }
            }
        }
    }

    private enum class SourceCategory {
        AMAZON,
        EMAIL_APP,
        UPI_APP
    }

    companion object {
        const val PREFS_NAME = "spendtracker_prefs"
        const val PREF_LISTEN_AMAZON = "pref_listen_amazon"
        const val PREF_LISTEN_EMAIL_APPS = "pref_listen_email_apps"
        const val PREF_LISTEN_UPI_APPS = "pref_listen_upi_apps"

        @Volatile
        private var activeInstance: TransactionNotificationListener? = null

        private val AMAZON_PACKAGES = setOf(
            "in.amazon.mShop.android.shopping",
            "com.amazon.mShop.android.shopping",
            "com.amazon.pay",
            "in.amazon.pay"
        )

        private val EMAIL_APP_PACKAGES = setOf(
            "com.microsoft.office.outlook",
            "com.samsung.android.email.provider",
            "com.google.android.gm",
            "com.yahoo.mobile.client.android.mail",
            "me.bluemail.mail",
            "com.bluemail.mail",
            "com.fsck.k9",
            "net.thunderbird.android",
            "ch.protonmail.android",
            "com.readdle.spark",
            "com.zoho.mail",
            "com.my.mail",
            "com.edisonmail.edison"
        )

        private val UPI_APP_PACKAGES = setOf(
            "com.google.android.apps.nbu.paisa.user",
            "com.phonepe.app",
            "net.one97.paytm",
            "com.dreamplug.androidapp",
            "in.org.npci.upiapp"
        )

        fun isEnabled(context: Context): Boolean {
            val enabledListeners = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ) ?: return false
            val expectedComponent = ComponentName(context, TransactionNotificationListener::class.java)
            return enabledListeners.split(":").any { component ->
                val parsed = ComponentName.unflattenFromString(component)
                parsed == expectedComponent || component.contains(context.packageName)
            }
        }

        fun openNotificationAccessSettings(context: Context) {
            val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }

        /**
         * Scans notifications currently sitting in the Android status bar (100% Read-Only).
         */
        fun scanActiveNotifications(
            context: Context,
            onComplete: (addedCount: Int, duplicateCount: Int, errorMessage: String?) -> Unit
        ) {
            val service = activeInstance
            if (service == null) {
                val msg = if (isEnabled(context)) {
                    "Notification Reader is starting. Pull down your shade or toggle Notification Access once."
                } else {
                    "Grant Notification Access in Android Settings first to read Amazon & Email app notifications."
                }
                onComplete(0, 0, msg)
                return
            }

            CoroutineScope(Dispatchers.IO).launch {
                var added = 0
                var duplicates = 0
                var error: String? = null

                try {
                    val active = service.activeNotifications ?: emptyArray()
                    val dao = AppDatabase.getDatabase(context.applicationContext).transactionDao()

                    for (sbn in active) {
                        val pkg = sbn.packageName ?: continue
                        if (pkg == context.packageName) continue
                        val notification = sbn.notification ?: continue
                        if ((notification.flags and Notification.FLAG_ONGOING_EVENT) != 0) continue

                        val sourceCategory = classifyPackage(context, pkg) ?: continue
                        val candidates = extractCandidateTexts(notification, pkg, sourceCategory)
                        val postTime = if (sbn.postTime > 0L) sbn.postTime else System.currentTimeMillis()
                        val appLabel = getFriendlyAppName(pkg, sourceCategory)

                        for (rawText in candidates) {
                            val mode = resolvePaymentMode(sourceCategory, rawText)
                            val parsed = SmsParser.parse(rawText, postTime, mode) ?: continue
                            val enriched = parsed.copy(
                                accountDetails = parsed.accountDetails ?: appLabel,
                                comment = formatComment(appLabel, parsed)
                            )
                            val inserted = insertWithDeduplication(dao, enriched, rawText)
                            if (inserted) added++ else duplicates++
                        }
                    }
                } catch (e: Exception) {
                    error = e.message ?: "Failed to read active notifications."
                }

                withContext(Dispatchers.Main) {
                    onComplete(added, duplicates, error)
                }
            }
        }

        private fun classifyPackage(context: Context, pkg: String): SourceCategory? {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val listenAmazon = prefs.getBoolean(PREF_LISTEN_AMAZON, true)
            val listenEmail = prefs.getBoolean(PREF_LISTEN_EMAIL_APPS, true)
            val listenUpi = prefs.getBoolean(PREF_LISTEN_UPI_APPS, true)

            if (listenAmazon && (pkg in AMAZON_PACKAGES || pkg.startsWith("in.amazon.") || pkg.startsWith("com.amazon.mShop"))) {
                return SourceCategory.AMAZON
            }
            if (listenEmail && (pkg in EMAIL_APP_PACKAGES || pkg.contains("outlook", ignoreCase = true) || pkg.contains("mail", ignoreCase = true))) {
                return SourceCategory.EMAIL_APP
            }
            if (listenUpi && pkg in UPI_APP_PACKAGES) {
                return SourceCategory.UPI_APP
            }
            return null
        }

        private fun getFriendlyAppName(pkg: String, category: SourceCategory): String {
            return when {
                pkg == "com.microsoft.office.outlook" -> "Outlook App"
                pkg == "com.samsung.android.email.provider" -> "Samsung Email"
                pkg == "com.google.android.gm" -> "Gmail App"
                pkg == "com.yahoo.mobile.client.android.mail" -> "Yahoo Mail"
                category == SourceCategory.AMAZON -> "Amazon Pay"
                pkg == "com.google.android.apps.nbu.paisa.user" -> "Google Pay"
                pkg == "com.phonepe.app" -> "PhonePe"
                pkg == "net.one97.paytm" -> "Paytm"
                pkg == "com.dreamplug.androidapp" -> "CRED"
                category == SourceCategory.EMAIL_APP -> "Email App"
                else -> "App Notification"
            }
        }

        private fun resolvePaymentMode(category: SourceCategory, rawText: String): PaymentMode {
            val lower = rawText.lowercase()
            return when (category) {
                SourceCategory.EMAIL_APP -> PaymentMode.EMAIL
                SourceCategory.AMAZON -> {
                    if (lower.contains("upi") || lower.contains("amazon pay") || lower.contains("@apl") || lower.contains("paid to") || lower.contains("sent to")) {
                        PaymentMode.UPI
                    } else {
                        PaymentMode.NOTIFICATION
                    }
                }
                SourceCategory.UPI_APP -> PaymentMode.UPI
            }
        }

        private fun extractCandidateTexts(
            notification: Notification,
            pkg: String,
            category: SourceCategory
        ): List<String> {
            val extras = notification.extras ?: return emptyList()
            val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
            val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()
            val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
            val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim().orEmpty()
            val textLines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)

            val isGroupSummary = (notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0
            val results = linkedSetOf<String>()

            // Bundled Outlook / Email app notifications often place each email preview inside EXTRA_TEXT_LINES
            if (textLines != null && textLines.isNotEmpty()) {
                for (line in textLines) {
                    val cleanLine = line?.toString()?.trim().orEmpty()
                    if (cleanLine.length >= 12) {
                        results.add(withSourceHint(cleanLine, category))
                    }
                }
            }

            if (!isGroupSummary || results.isEmpty()) {
                val primaryBody = bigText.ifBlank { text }
                val combined = listOf(title, primaryBody, subText)
                    .filter { it.isNotBlank() }
                    .distinct()
                    .joinToString(" - ")
                    .trim()

                if (combined.length >= 12) {
                    results.add(withSourceHint(combined, category))
                }
            }

            return results.toList()
        }

        private fun withSourceHint(raw: String, category: SourceCategory): String {
            if (category == SourceCategory.AMAZON && !raw.contains("amazon", ignoreCase = true)) {
                return "Amazon Pay: $raw"
            }
            return raw
        }

        private fun formatComment(appLabel: String, entity: TransactionEntity): String {
            val base = entity.comment ?: "${if (entity.type == TransactionType.DEBIT) "Paid to" else "Received from"} ${entity.vendor}"
            return if (base.contains(appLabel, ignoreCase = true)) base else "$appLabel · $base"
        }

        private suspend fun insertWithDeduplication(
            dao: com.samsung.spendtracker.data.TransactionDao,
            transaction: TransactionEntity,
            rawText: String
        ): Boolean {
            // Layer 1: Reference / UTR ID deduplication across SMS, Email App, and Amazon notifications
            if (transaction.referenceId != null && dao.countByReferenceId(transaction.referenceId) > 0) {
                return false
            }

            // Layer 2: Exact raw content check
            if (dao.countByRawSms(rawText) > 0) {
                return false
            }

            // Layer 3: 3-minute sliding window check (merges Ref ID if follow-up notification has it)
            val recentDup = dao.findRecentDuplicate(
                type = transaction.type,
                amount = transaction.amount,
                timestamp = transaction.timestamp,
                windowMs = 180_000L
            )
            if (recentDup != null) {
                if (recentDup.referenceId == null && transaction.referenceId != null) {
                    dao.updateTransaction(
                        recentDup.copy(
                            referenceId = transaction.referenceId,
                            accountDetails = recentDup.accountDetails ?: transaction.accountDetails
                        )
                    )
                }
                return false
            }

            dao.insertTransaction(transaction)
            return true
        }

        private fun showLoggedNotification(
            context: Context,
            txn: TransactionEntity,
            sourceLabel: String
        ) {
            val channelId = "spend_tracker_channel"
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    channelId,
                    "Transaction Alerts",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "Notifies when a bank SMS, Email, or Amazon Pay transaction is logged"
                }
                nm.createNotificationChannel(channel)
            }

            val title = if (txn.type == TransactionType.DEBIT) {
                "Debited: ₹${String.format("%.2f", txn.amount)}"
            } else {
                "Credited: ₹${String.format("%.2f", txn.amount)}"
            }

            val notification = NotificationCompat.Builder(context, channelId)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText("Auto-logged via $sourceLabel for ${txn.vendor}")
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
                .build()

            nm.notify((System.currentTimeMillis() % 10000).toInt(), notification)
        }
    }
}
