package maya.data.sendme

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Telephony
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.lang.ref.WeakReference
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import maya.domain.cache.ColdStartCacheSweeper
import maya.domain.sendme.MayaSendMeChannel
import maya.domain.sendme.MayaSendMeImageAttachment
import maya.domain.sendme.MayaSendMeMessageFormatter
import maya.domain.sendme.MayaSendMeShareGateway
import maya.domain.sendme.MayaSendMeShareOutcome
import maya.domain.sendme.MayaSendMeShareRequest

/**
 * Android [FileProvider] and `Intent` handoff implementation of [MayaSendMeShareGateway]
 * (`maya-send-me.yaml` Scenarios 1, 2, & 6).
 *
 * Writes hi-res B&W JPEGs to `cacheDir/maya_send_me/`, mints temporary `FLAG_GRANT_READ_URI_PERMISSION`
 * `content://` URIs retained until the next cold start (`ColdStartCacheSweeper`), and dispatches
 * MMS/RCS or Email `ACTION_SEND_MULTIPLE` intents with graceful `ACTION_SENDTO` (`smsto:` / `mailto:`)
 * fallback so coordinate text is never lost.
 */
class AndroidMayaSendMeShareGateway(
    private val appContext: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main
) : MayaSendMeShareGateway {

    @Volatile
    private var activityRef: WeakReference<Activity>? = null

    fun attachActivity(activity: Activity) {
        activityRef = WeakReference(activity)
    }

    fun detachActivity(activity: Activity) {
        if (activityRef?.get() === activity) {
            activityRef = null
        }
    }

    override suspend fun share(request: MayaSendMeShareRequest): MayaSendMeShareOutcome {
        val urisResult = withContext(ioDispatcher) {
            writeAttachmentsAndMintUris(
                listOfNotNull(request.mapSnapshot, request.frontPhoto)
            )
        }
        return when (urisResult) {
            is AttachmentUriResult.Failure -> MayaSendMeShareOutcome.Failed(urisResult.reason)
            is AttachmentUriResult.Success -> withContext(mainDispatcher) {
                when (request.channel) {
                    MayaSendMeChannel.SMS -> dispatchSmsOrMms(request, urisResult.uris)
                    MayaSendMeChannel.EMAIL -> dispatchEmail(request, urisResult.uris)
                }
            }
        }
    }

    private fun writeAttachmentsAndMintUris(
        attachments: List<MayaSendMeImageAttachment>
    ): AttachmentUriResult = try {
        val shareDir = File(appContext.cacheDir, ColdStartCacheSweeper.MAYA_SEND_ME_DIR).apply {
            mkdirs()
        }
        val authority = "${appContext.packageName}.fileprovider"
        val uris = attachments.map { attachment ->
            val safeName = MayaSendMeIntentBuilder.sanitizeFileName(attachment.fileName)
            val targetFile = File(shareDir, safeName)
            targetFile.writeBytes(attachment.bytes)
            FileProvider.getUriForFile(appContext, authority, targetFile)
        }
        AttachmentUriResult.Success(uris)
    } catch (e: IOException) {
        AttachmentUriResult.Failure(e.message ?: "Unable to write attachment files")
    } catch (e: IllegalArgumentException) {
        AttachmentUriResult.Failure(e.message ?: "Unable to mint FileProvider URI")
    } catch (e: SecurityException) {
        AttachmentUriResult.Failure(e.message ?: "FileProvider security error")
    }

    private fun dispatchSmsOrMms(
        request: MayaSendMeShareRequest,
        attachmentUris: List<Uri>
    ): MayaSendMeShareOutcome {
        val resolver = appContext.contentResolver
        val recipientPhone = request.recipient.trim()
        val defaultSmsPkg = resolveDefaultSmsPackage()
        val targetedMms = if (attachmentUris.isNotEmpty() && defaultSmsPkg != null) {
            MayaSendMeIntentBuilder
                .buildMmsSendMultiple(resolver, recipientPhone, request.messageBody, attachmentUris)
                .apply { setPackage(defaultSmsPkg) }
                .takeIf(::canResolveIntent)
        } else {
            null
        }
        val smsToFallback = MayaSendMeIntentBuilder
            .buildSmsTo(recipientPhone, request.messageBody)
            .takeIf(::canResolveIntent)
        val untargetedMms = if (attachmentUris.isNotEmpty()) {
            MayaSendMeIntentBuilder
                .buildMmsSendMultiple(resolver, recipientPhone, request.messageBody, attachmentUris)
                .takeIf(::canResolveIntent)
        } else {
            null
        }

        return when {
            targetedMms != null -> launchIntentSafely(targetedMms, textOnlyFallback = false)
            smsToFallback != null -> launchIntentSafely(
                intent = smsToFallback,
                textOnlyFallback = attachmentUris.isNotEmpty(),
                notice = if (attachmentUris.isNotEmpty()) SMS_TEXT_FALLBACK_NOTICE else null
            )
            untargetedMms != null -> launchIntentSafely(
                intent = MayaSendMeIntentBuilder.wrapChooserWithGrant(
                    untargetedMms,
                    "Share location via Messaging"
                ),
                textOnlyFallback = false
            )
            else -> MayaSendMeShareOutcome.Failed("No messaging app is available on this device.")
        }
    }

    private fun dispatchEmail(
        request: MayaSendMeShareRequest,
        attachmentUris: List<Uri>
    ): MayaSendMeShareOutcome {
        val resolver = appContext.contentResolver
        val recipientEmail = request.recipient.trim()
        val multiAttachmentEmail = if (attachmentUris.isNotEmpty()) {
            MayaSendMeIntentBuilder
                .buildEmailSendMultiple(resolver, recipientEmail, request.messageBody, attachmentUris)
                .takeIf(::canResolveIntent)
        } else {
            null
        }
        val mailToFallback = MayaSendMeIntentBuilder
            .buildMailTo(recipientEmail, request.messageBody)
            .takeIf(::canResolveIntent)

        return when {
            multiAttachmentEmail != null -> launchIntentSafely(
                intent = MayaSendMeIntentBuilder.wrapChooserWithGrant(
                    multiAttachmentEmail,
                    "Send location via Email"
                ),
                textOnlyFallback = false
            )
            mailToFallback != null -> launchIntentSafely(
                intent = mailToFallback,
                textOnlyFallback = false
            )
            else -> MayaSendMeShareOutcome.Failed("No email client is available on this device.")
        }
    }

    private fun resolveDefaultSmsPackage(): String? {
        val telephonyPkg = Telephony.Sms.getDefaultSmsPackage(appContext)
            ?.takeIf { it.isNotBlank() }
        return telephonyPkg ?: appContext.packageManager
            .queryIntentActivities(
                Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:")),
                PackageManager.MATCH_DEFAULT_ONLY
            )
            .firstOrNull()
            ?.activityInfo
            ?.packageName
            ?.takeIf { it.isNotBlank() }
    }

    private fun canResolveIntent(intent: Intent): Boolean =
        appContext.packageManager.queryIntentActivities(intent, 0).isNotEmpty()

    private fun launchIntentSafely(
        intent: Intent,
        textOnlyFallback: Boolean,
        notice: String? = null
    ): MayaSendMeShareOutcome = try {
        val hostActivity = activityRef?.get()
        if (hostActivity != null) {
            hostActivity.startActivity(intent)
        } else {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            appContext.startActivity(intent)
        }
        MayaSendMeShareOutcome.Launched(
            usedTextOnlySmsFallback = textOnlyFallback,
            statusNotice = notice
        )
    } catch (e: ActivityNotFoundException) {
        MayaSendMeShareOutcome.Failed(e.message ?: "No matching app found to share location.")
    } catch (e: SecurityException) {
        MayaSendMeShareOutcome.Failed(e.message ?: "Unable to launch sharing app.")
    }

    private sealed interface AttachmentUriResult {
        data class Success(val uris: List<Uri>) : AttachmentUriResult
        data class Failure(val reason: String) : AttachmentUriResult
    }

    companion object {
        const val SMS_TEXT_FALLBACK_NOTICE =
            "MMS image attachment handler unavailable — opened SMS with your full coordinates."
    }
}

private object MayaSendMeIntentBuilder {

    private const val JPEG_MIME_TYPE = "image/jpeg"
    private const val EXTRA_SMS_BODY = "sms_body"
    private const val EXTRA_SMS_ADDRESS = "address"

    fun buildMmsSendMultiple(
        resolver: ContentResolver,
        recipientPhone: String,
        body: String,
        uris: List<Uri>
    ): Intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
        type = JPEG_MIME_TYPE
        putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
        putExtra(Intent.EXTRA_TEXT, body)
        putExtra(EXTRA_SMS_BODY, body)
        if (recipientPhone.isNotEmpty()) {
            putExtra(EXTRA_SMS_ADDRESS, recipientPhone)
        }
        clipData = buildClipData(resolver, uris)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    fun buildSmsTo(recipientPhone: String, body: String): Intent {
        val encodedPhone = Uri.encode(recipientPhone)
        return Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$encodedPhone")).apply {
            putExtra(EXTRA_SMS_BODY, body)
            putExtra(Intent.EXTRA_TEXT, body)
        }
    }

    fun buildEmailSendMultiple(
        resolver: ContentResolver,
        recipientEmail: String,
        body: String,
        uris: List<Uri>
    ): Intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
        type = JPEG_MIME_TYPE
        if (recipientEmail.isNotEmpty()) {
            putExtra(Intent.EXTRA_EMAIL, arrayOf(recipientEmail))
        }
        putExtra(Intent.EXTRA_SUBJECT, MayaSendMeMessageFormatter.EMAIL_SUBJECT)
        putExtra(Intent.EXTRA_TEXT, body)
        putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
        clipData = buildClipData(resolver, uris)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    fun buildMailTo(recipientEmail: String, body: String): Intent {
        val encodedEmail = Uri.encode(recipientEmail)
        return Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:$encodedEmail")).apply {
            if (recipientEmail.isNotEmpty()) {
                putExtra(Intent.EXTRA_EMAIL, arrayOf(recipientEmail))
            }
            putExtra(Intent.EXTRA_SUBJECT, MayaSendMeMessageFormatter.EMAIL_SUBJECT)
            putExtra(Intent.EXTRA_TEXT, body)
        }
    }

    fun wrapChooserWithGrant(target: Intent, title: String): Intent =
        Intent.createChooser(target, title).apply {
            target.clipData?.let { clipData = it }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

    fun sanitizeFileName(rawName: String): String {
        val cleaned = rawName.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('_')
        return when {
            cleaned.isEmpty() -> "maya_attachment.jpg"
            cleaned.endsWith(".jpg", ignoreCase = true) -> cleaned
            else -> "$cleaned.jpg"
        }
    }

    private fun buildClipData(resolver: ContentResolver, uris: List<Uri>): ClipData? {
        val first = uris.firstOrNull() ?: return null
        val clip = ClipData.newUri(resolver, "MayaSendMe", first)
        for (idx in 1 until uris.size) {
            clip.addItem(ClipData.Item(uris[idx]))
        }
        return clip
    }
}
