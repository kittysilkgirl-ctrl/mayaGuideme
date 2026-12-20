package maya.data.share

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Telephony
import androidx.core.content.FileProvider
import java.io.File
import java.lang.ref.WeakReference
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import maya.domain.share.BuildLocationSharePayloadUseCase
import maya.domain.share.ShareChannel
import maya.domain.share.ShareDispatchOutcome
import maya.domain.share.ShareDispatchRequest
import maya.domain.share.ShareIntentDispatcher

/**
 * Platform implementation of [ShareIntentDispatcher] (`DEC-009` / Spec `DEC-005` Section 2.E & Gate 3):
 * - Mints `FileProvider` (`${applicationId}.fileprovider`) `content://` URIs with
 *   `FLAG_GRANT_READ_URI_PERMISSION` and populated [ClipData].
 * - Dispatches text-only SMS (`smsto:` -> `ACTION_SEND text/plain` chooser -> clipboard notice).
 * - Dispatches MMS (`ACTION_SEND_MULTIPLE` targeted to `Telephony.Sms.getDefaultSmsPackage` ->
 *   chooser -> text-only `smsto:`).
 * - Dispatches Email (`mailto:`-scoped `ACTION_SEND_MULTIPLE` -> chooser -> `mailto:` / notice).
 */
class AndroidShareIntentDispatcher(
    private val appContext: Context,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main
) : ShareIntentDispatcher {

    @Volatile
    private var activityRef: WeakReference<Activity>? = null

    fun attachActivity(activity: Activity) {
        activityRef = WeakReference(activity)
    }

    fun detachActivity(activity: Activity) {
        if (activityRef?.get() === activity) activityRef = null
    }

    override suspend fun dispatchShare(request: ShareDispatchRequest): ShareDispatchOutcome {
        val uris = ShareIntentFactory.mintFileProviderUris(appContext, request.attachmentFiles)
        return withContext(mainDispatcher) {
            when (request.channel) {
                ShareChannel.SMS -> dispatchSmsTextOnly(
                    phone = request.recipient.destination.trim(),
                    body = request.payloadText,
                    fallbackNotice = null
                )
                ShareChannel.MMS -> dispatchMms(request, uris)
                ShareChannel.EMAIL -> dispatchEmail(request, uris)
            }
        }
    }

    private fun dispatchSmsTextOnly(
        phone: String,
        body: String,
        fallbackNotice: String?
    ): ShareDispatchOutcome {
        val smsToIntent = ShareIntentFactory.buildSmsTo(phone, body)
        val launchedPrimary = tryStartActivity(smsToIntent)
        return if (launchedPrimary) {
            ShareDispatchOutcome.Launched(
                statusNotice = fallbackNotice,
                usedFallback = fallbackNotice != null
            )
        } else {
            val chooser = Intent.createChooser(
                ShareIntentFactory.buildPlainTextSend(body),
                "Share location text"
            )
            if (tryStartActivity(chooser)) {
                ShareDispatchOutcome.Launched(
                    statusNotice = SMS_APP_MISSING_CHOOSER_NOTICE,
                    usedFallback = true
                )
            } else {
                ShareIntentFactory.copyToClipboard(appContext, body)
                ShareDispatchOutcome.Launched(
                    statusNotice = SMS_CLIPBOARD_FALLBACK_NOTICE,
                    usedFallback = true
                )
            }
        }
    }

    private fun dispatchMms(
        request: ShareDispatchRequest,
        uris: List<Uri>
    ): ShareDispatchOutcome {
        val phone = request.recipient.destination.trim()
        if (uris.isEmpty()) {
            return dispatchSmsTextOnly(phone, request.payloadText, MMS_TEXT_FALLBACK_NOTICE)
        }
        val resolver = appContext.contentResolver
        val defaultSmsPkg = Telephony.Sms.getDefaultSmsPackage(appContext)?.takeIf(String::isNotBlank)
        val targetedLaunched = defaultSmsPkg?.let { pkg ->
            val targeted = ShareIntentFactory
                .buildMmsMultiple(resolver, phone, request.payloadText, uris)
                .apply { setPackage(pkg) }
            tryStartActivity(targeted)
        } ?: false

        return if (targetedLaunched) {
            ShareDispatchOutcome.Launched()
        } else {
            launchMmsFallback(resolver, phone, request.payloadText, uris)
        }
    }

    private fun launchMmsFallback(
        resolver: ContentResolver,
        phone: String,
        body: String,
        uris: List<Uri>
    ): ShareDispatchOutcome {
        val untargeted = ShareIntentFactory.buildMmsMultiple(resolver, phone, body, uris)
        val canHandleMulti = appContext.packageManager.queryIntentActivities(untargeted, 0).isNotEmpty()
        val chooserLaunched = if (canHandleMulti) {
            tryStartActivity(ShareIntentFactory.wrapChooserWithGrant(untargeted, "Share location and photos"))
        } else {
            false
        }
        return if (chooserLaunched) {
            ShareDispatchOutcome.Launched(usedFallback = true)
        } else {
            dispatchSmsTextOnly(phone, body, MMS_TEXT_FALLBACK_NOTICE)
        }
    }

    private fun dispatchEmail(
        request: ShareDispatchRequest,
        uris: List<Uri>
    ): ShareDispatchOutcome {
        val email = request.recipient.destination.trim()
        if (uris.isEmpty()) {
            return launchTextOnlyEmail(email, request.payloadText)
        }
        val resolver = appContext.contentResolver
        val scopedEmail = ShareIntentFactory.buildScopedEmailMultiple(
            resolver = resolver,
            email = email,
            body = request.payloadText,
            uris = uris
        )
        val scopedResolvable = appContext.packageManager.queryIntentActivities(scopedEmail, 0).isNotEmpty()
        val launchedScoped = if (scopedResolvable) tryStartActivity(scopedEmail) else false
        return if (launchedScoped) {
            ShareDispatchOutcome.Launched()
        } else {
            launchEmailChooserOrFallback(resolver, email, request.payloadText, uris)
        }
    }

    private fun launchEmailChooserOrFallback(
        resolver: ContentResolver,
        email: String,
        body: String,
        uris: List<Uri>
    ): ShareDispatchOutcome {
        val unscoped = ShareIntentFactory.buildUnscopedEmailMultiple(resolver, email, body, uris)
        val chooser = ShareIntentFactory.wrapChooserWithGrant(unscoped, "Share location via Email")
        return if (tryStartActivity(chooser)) {
            ShareDispatchOutcome.Launched(usedFallback = true)
        } else {
            launchTextOnlyEmail(email, body)
        }
    }

    private fun launchTextOnlyEmail(email: String, body: String): ShareDispatchOutcome {
        val mailTo = ShareIntentFactory.buildMailTo(email, body)
        return if (tryStartActivity(mailTo)) {
            ShareDispatchOutcome.Launched(usedFallback = true)
        } else {
            val chooser = Intent.createChooser(
                ShareIntentFactory.buildPlainTextSend(body),
                "Share location via Email"
            )
            if (tryStartActivity(chooser)) {
                ShareDispatchOutcome.Launched(
                    statusNotice = EMAIL_APP_MISSING_NOTICE,
                    usedFallback = true
                )
            } else {
                ShareDispatchOutcome.Failed(EMAIL_UNAVAILABLE_REASON)
            }
        }
    }

    private fun tryStartActivity(intent: Intent): Boolean = try {
        val activity = activityRef?.get()
        if (activity != null) {
            activity.startActivity(intent)
        } else {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            appContext.startActivity(intent)
        }
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }

    companion object {
        const val SMS_APP_MISSING_CHOOSER_NOTICE =
            "No dedicated SMS app found — opened system text share chooser."
        const val SMS_CLIPBOARD_FALLBACK_NOTICE =
            "No SMS app available — location telemetry copied to clipboard."
        const val MMS_TEXT_FALLBACK_NOTICE =
            "MMS photo attachment unavailable — opened text-only SMS with full coordinates."
        const val EMAIL_APP_MISSING_NOTICE =
            "No dedicated Email client found — opened system share chooser."
        const val EMAIL_UNAVAILABLE_REASON =
            "No email or share client is available on this device."
    }
}

internal object ShareIntentFactory {

    private const val MIME_JPEG = "image/jpeg"
    private const val MIME_PLAIN_TEXT = "text/plain"
    private const val EXTRA_SMS_BODY = "sms_body"
    private const val EXTRA_SMS_ADDRESS = "address"

    fun mintFileProviderUris(context: Context, files: List<File>): List<Uri> {
        if (files.isEmpty()) return emptyList()
        val authority = "${context.packageName}.fileprovider"
        return files.filter(File::exists).mapNotNull { file ->
            try {
                FileProvider.getUriForFile(context, authority, file)
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }

    fun copyToClipboard(context: Context, body: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText("Maya Location Share", body))
    }

    fun buildSmsTo(phone: String, body: String): Intent =
        Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(phone)}")).apply {
            putExtra(EXTRA_SMS_BODY, body)
            putExtra(Intent.EXTRA_TEXT, body)
        }

    fun buildPlainTextSend(body: String): Intent =
        Intent(Intent.ACTION_SEND).apply {
            type = MIME_PLAIN_TEXT
            putExtra(Intent.EXTRA_TEXT, body)
        }

    fun buildMmsMultiple(
        resolver: ContentResolver,
        phone: String,
        body: String,
        uris: List<Uri>
    ): Intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
        type = MIME_JPEG
        putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
        if (phone.isNotEmpty()) putExtra(EXTRA_SMS_ADDRESS, phone)
        putExtra(EXTRA_SMS_BODY, body)
        putExtra(Intent.EXTRA_TEXT, body)
        clipData = buildClipData(resolver, uris)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    fun buildScopedEmailMultiple(
        resolver: ContentResolver,
        email: String,
        body: String,
        uris: List<Uri>
    ): Intent = buildUnscopedEmailMultiple(resolver, email, body, uris).apply {
        selector = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:"))
    }

    fun buildUnscopedEmailMultiple(
        resolver: ContentResolver,
        email: String,
        body: String,
        uris: List<Uri>
    ): Intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
        type = MIME_JPEG
        if (email.isNotEmpty()) putExtra(Intent.EXTRA_EMAIL, arrayOf(email))
        putExtra(Intent.EXTRA_SUBJECT, BuildLocationSharePayloadUseCase.EMAIL_SUBJECT)
        putExtra(Intent.EXTRA_TEXT, body)
        putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
        clipData = buildClipData(resolver, uris)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    fun buildMailTo(email: String, body: String): Intent =
        Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:${Uri.encode(email)}")).apply {
            if (email.isNotEmpty()) putExtra(Intent.EXTRA_EMAIL, arrayOf(email))
            putExtra(Intent.EXTRA_SUBJECT, BuildLocationSharePayloadUseCase.EMAIL_SUBJECT)
            putExtra(Intent.EXTRA_TEXT, body)
        }

    fun wrapChooserWithGrant(target: Intent, title: String): Intent =
        Intent.createChooser(target, title).apply {
            target.clipData?.let { clipData = it }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

    private fun buildClipData(resolver: ContentResolver, uris: List<Uri>): ClipData? {
        val first = uris.firstOrNull() ?: return null
        val clip = ClipData.newUri(resolver, "Maya Guide Me Share", first)
        for (i in 1 until uris.size) {
            clip.addItem(ClipData.Item(uris[i]))
        }
        return clip
    }
}
