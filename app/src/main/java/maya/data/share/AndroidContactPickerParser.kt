package maya.data.share

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.provider.ContactsContract
import android.provider.ContactsPickerSessionContract
import maya.domain.share.ShareChannel

/**
 * Zero-permission system Contact Picker intent factory and one-shot `ActivityResult` cursor parser
 * (`DEC-009` / Spec `DEC-005` Section 2.B & Gate 3).
 *
 * - API 37+: uses [ContactsPickerSessionContract.ACTION_PICK_CONTACTS] requesting strictly
 *   `CommonDataKinds.Phone.CONTENT_ITEM_TYPE` (SMS/MMS) or
 *   `CommonDataKinds.Email.CONTENT_ITEM_TYPE` (Email), falling back to [Intent.ACTION_PICK] if no
 *   system session picker resolves on the build.
 * - API < 37: uses [Intent.ACTION_PICK] against `CommonDataKinds.Phone.CONTENT_URI` or
 *   `CommonDataKinds.Email.CONTENT_URI`.
 * - Reads the returned URI immediately inside the callback with `null` `selection` and `null`
 *   `selectionArgs` and NEVER caches or stores the Session URI.
 */
object AndroidContactPickerParser {

    private const val API_LEVEL_37 = 37

    fun createPickerIntent(
        context: Context,
        channel: ShareChannel,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): Intent {
        val legacyIntent = buildLegacyPickIntent(channel)
        return if (sdkInt >= API_LEVEL_37) {
            val sessionIntent = buildApi37SessionIntent(channel)
            if (context.packageManager.resolveActivity(sessionIntent, 0) != null) {
                sessionIntent
            } else {
                legacyIntent
            }
        } else {
            legacyIntent
        }
    }

    fun parsePickedContact(
        context: Context,
        channel: ShareChannel,
        returnedUri: Uri?
    ): Pair<String?, String?>? {
        if (returnedUri == null) return null
        val (nameCol, valueCol) = columnsFor(channel)
        return try {
            context.contentResolver.query(
                returnedUri,
                arrayOf(nameCol, valueCol),
                null,
                null,
                null
            )?.use { cursor ->
                readFirstContactRow(cursor, nameCol, valueCol)
            }
        } catch (_: SecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: UnsupportedOperationException) {
            null
        }
    }

    @SuppressLint("NewApi")
    private fun buildApi37SessionIntent(channel: ShareChannel): Intent {
        val requestedMime = if (channel.usesPhoneRecipient) {
            ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE
        } else {
            ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE
        }
        return Intent(ContactsPickerSessionContract.ACTION_PICK_CONTACTS).apply {
            putStringArrayListExtra(
                ContactsPickerSessionContract.EXTRA_PICK_CONTACTS_REQUESTED_DATA_FIELDS,
                arrayListOf(requestedMime)
            )
            putExtra(ContactsPickerSessionContract.EXTRA_PICK_CONTACTS_SELECTION_LIMIT, 1)
        }
    }

    private fun buildLegacyPickIntent(channel: ShareChannel): Intent {
        val contentUri = if (channel.usesPhoneRecipient) {
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI
        } else {
            ContactsContract.CommonDataKinds.Email.CONTENT_URI
        }
        return Intent(Intent.ACTION_PICK, contentUri)
    }

    private fun columnsFor(channel: ShareChannel): Pair<String, String> =
        if (channel.usesPhoneRecipient) {
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME to
                ContactsContract.CommonDataKinds.Phone.NUMBER
        } else {
            ContactsContract.CommonDataKinds.Email.DISPLAY_NAME to
                ContactsContract.CommonDataKinds.Email.ADDRESS
        }

    private fun readFirstContactRow(
        cursor: Cursor,
        nameCol: String,
        valueCol: String
    ): Pair<String?, String?>? {
        if (!cursor.moveToFirst()) return null
        val nameIdx = cursor.getColumnIndex(nameCol)
        val valIdx = cursor.getColumnIndex(valueCol)
        val displayName = if (nameIdx >= 0) cursor.getString(nameIdx)?.trim() else null
        val destination = if (valIdx >= 0) cursor.getString(valIdx)?.trim() else null
        return displayName to destination
    }
}
