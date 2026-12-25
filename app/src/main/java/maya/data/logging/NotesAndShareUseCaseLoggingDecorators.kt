package maya.data.logging

import maya.data.logging.OperationalLogSanitizer.sanitize
import maya.domain.notes.NotesLoadResult
import maya.domain.share.BuildLocationSharePayloadInteractor
import maya.domain.share.CaptureHighPassShareBundleInteractor
import maya.domain.share.CapturedShareBundle
import maya.domain.share.LocationShareTelemetrySnapshot
import maya.domain.share.ShareChannel
import maya.domain.usecase.DeleteNoteInteractor
import maya.domain.usecase.DeleteNoteOutcome
import maya.domain.usecase.GetNotesInteractor
import maya.domain.usecase.SaveNoteInteractor
import maya.domain.usecase.SaveNoteRequest
import maya.domain.usecase.SaveNoteResult

/**
 * Kotlin `by`-delegation logging decorator for [GetNotesInteractor] (`GetNotesUseCase`).
 */
class LoggingGetNotesUseCase(
    private val delegate: GetNotesInteractor,
    private val log: OperationalLogSink = DefaultLogcatSink
) : GetNotesInteractor by delegate {

    override suspend fun execute(): NotesLoadResult {
        log(MAYA_OPERATIONAL_LOG_TAG, "GetNotesUseCase.execute()")
        return delegate.execute()
    }
}

/**
 * Kotlin `by`-delegation logging decorator for [SaveNoteInteractor] (`SaveNoteUseCase`).
 */
class LoggingSaveNoteUseCase(
    private val delegate: SaveNoteInteractor,
    private val log: OperationalLogSink = DefaultLogcatSink
) : SaveNoteInteractor by delegate {

    override suspend fun execute(request: SaveNoteRequest): SaveNoteResult {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "SaveNoteUseCase.execute(request=${sanitize(request)})"
        )
        return delegate.execute(request)
    }
}

/**
 * Kotlin `by`-delegation logging decorator for [DeleteNoteInteractor] (`DeleteNoteUseCase`).
 */
class LoggingDeleteNoteUseCase(
    private val delegate: DeleteNoteInteractor,
    private val log: OperationalLogSink = DefaultLogcatSink
) : DeleteNoteInteractor by delegate {

    override suspend fun execute(noteId: String): DeleteNoteOutcome {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "DeleteNoteUseCase.execute(noteId=${sanitize(noteId)})"
        )
        return delegate.execute(noteId)
    }
}

/**
 * Kotlin `by`-delegation logging decorator for [BuildLocationSharePayloadInteractor]
 * (`BuildLocationSharePayloadUseCase`).
 */
class LoggingBuildLocationSharePayloadUseCase(
    private val delegate: BuildLocationSharePayloadInteractor,
    private val log: OperationalLogSink = DefaultLogcatSink
) : BuildLocationSharePayloadInteractor by delegate {

    override suspend fun execute(snapshot: LocationShareTelemetrySnapshot): String {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "BuildLocationSharePayloadUseCase.execute(snapshot=${sanitize(snapshot)})"
        )
        return delegate.execute(snapshot)
    }
}

/**
 * Kotlin `by`-delegation logging decorator for [CaptureHighPassShareBundleInteractor]
 * (`CaptureHighPassShareBundleUseCase`).
 */
class LoggingCaptureHighPassShareBundleUseCase(
    private val delegate: CaptureHighPassShareBundleInteractor,
    private val log: OperationalLogSink = DefaultLogcatSink
) : CaptureHighPassShareBundleInteractor by delegate {

    override suspend fun execute(
        channel: ShareChannel,
        hasCameraPermission: Boolean
    ): CapturedShareBundle {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "CaptureHighPassShareBundleUseCase.execute(" +
                "channel=$channel, hasCameraPermission=$hasCameraPermission)"
        )
        return delegate.execute(channel, hasCameraPermission)
    }
}
