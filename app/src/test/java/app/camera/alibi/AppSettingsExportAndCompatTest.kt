package app.camera.alibi

import app.camera.alibi.db.AppSettings
import app.camera.alibi.db.VideoRecorderSettings
import app.camera.alibi.ui.RECORDER_INTERNAL_SELECTED_VALUE
import app.camera.alibi.ui.RECORDER_MEDIA_SELECTED_VALUE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppSettingsExportAndCompatTest {

    @Test
    fun legacySettingsJson_migratesExportLocationCorrectly() {
        val legacyInternalJson = """{"hasSeenOnboarding":true,"saveFolder":null}"""
        val internal = AppSettings.fromExportedString(legacyInternalJson)
        assertEquals(AppSettings.ExportMode.ASK_EVERY_TIME, internal.resolveExportMode())
        assertNull(internal.resolveExportFolderUri())

        val legacyInternalMarkerJson = """{"saveFolder":"$RECORDER_INTERNAL_SELECTED_VALUE"}"""
        val internalMarker = AppSettings.fromExportedString(legacyInternalMarkerJson)
        assertEquals(AppSettings.ExportMode.ASK_EVERY_TIME, internalMarker.resolveExportMode())
        assertNull(internalMarker.resolveExportFolderUri())

        val legacyMediaJson = """{"saveFolder":"$RECORDER_MEDIA_SELECTED_VALUE"}"""
        val media = AppSettings.fromExportedString(legacyMediaJson)
        assertEquals(AppSettings.ExportMode.MEDIA_STORE, media.resolveExportMode())
        assertNull(media.resolveExportFolderUri())

        val safUri = "content://com.android.externalstorage.documents/tree/primary%3ARecordings"
        val legacyCustomJson = """{"saveFolder":"$safUri"}"""
        val custom = AppSettings.fromExportedString(legacyCustomJson)
        assertEquals(AppSettings.ExportMode.CUSTOM_FOLDER, custom.resolveExportMode())
        assertEquals(safUri, custom.resolveExportFolderUri())
    }

    @Test
    fun settingsSerialization_ignoresUnknownKeysAndRoundTripsExportMode() {
        val jsonWithUnknown = """{"hasSeenOnboarding":true,"futureFlag":123,"exportMode":"MEDIA_STORE"}"""
        val parsed = AppSettings.fromExportedString(jsonWithUnknown)
        assertEquals(true, parsed.hasSeenOnboarding)
        assertEquals(AppSettings.ExportMode.MEDIA_STORE, parsed.resolveExportMode())

        val safUri = "content://com.android.externalstorage.documents/tree/primary%3AAlibiExports"
        val updated = AppSettings.getDefaultInstance()
            .setExportLocation(AppSettings.ExportMode.CUSTOM_FOLDER, safUri)
        val roundTripped = AppSettings.fromExportedString(updated.exportToString())
        assertEquals(AppSettings.ExportMode.CUSTOM_FOLDER, roundTripped.resolveExportMode())
        assertEquals(safUri, roundTripped.resolveExportFolderUri())
        assertNull(roundTripped.saveFolder)
    }

    @Test
    fun setExportLocation_clearsFolderUriWhenNotCustom() {
        val safUri = "content://com.android.externalstorage.documents/tree/primary%3AAlibi"
        val custom = AppSettings.getDefaultInstance()
            .setExportLocation(AppSettings.ExportMode.CUSTOM_FOLDER, safUri)
        assertEquals(safUri, custom.resolveExportFolderUri())

        val switchedToMedia = custom.setExportLocation(AppSettings.ExportMode.MEDIA_STORE, safUri)
        assertEquals(AppSettings.ExportMode.MEDIA_STORE, switchedToMedia.resolveExportMode())
        assertNull(switchedToMedia.resolveExportFolderUri())
    }

    @Test(expected = Exception::class)
    fun setMaxDuration_rejectsBelowIntervalDuration() {
        AppSettings.getDefaultInstance()
            .setIntervalDuration(5 * 60 * 1000L)
            .setMaxDuration(2 * 60 * 1000L)
    }

    @Test
    fun stabilizationMode_defaultsToAutoForLegacyJsonAndRoundTrips() {
        val legacyJson = """{"videoRecorderSettings":{"quality":"UHD"}}"""
        val legacyParsed = AppSettings.fromExportedString(legacyJson)
        assertEquals(
            VideoRecorderSettings.StabilizationMode.AUTO,
            legacyParsed.videoRecorderSettings.stabilizationMode,
        )

        VideoRecorderSettings.StabilizationMode.entries.forEach { mode ->
            val updated = AppSettings.getDefaultInstance().setVideoRecorderSettings(
                VideoRecorderSettings().setStabilizationMode(mode)
            )
            val roundTripped = AppSettings.fromExportedString(updated.exportToString())
            assertEquals(mode, roundTripped.videoRecorderSettings.stabilizationMode)
        }
    }
}
