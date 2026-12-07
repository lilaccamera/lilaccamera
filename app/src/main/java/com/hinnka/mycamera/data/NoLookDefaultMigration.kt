package com.hinnka.mycamera.data

import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey

/** Once: a photo or video look left on the old "standard" default moves to the new "none" default. */
internal class NoLookDefaultMigration : DataMigration<Preferences> {
    override suspend fun shouldMigrate(currentData: Preferences): Boolean = currentData[APPLIED] != true

    override suspend fun migrate(currentData: Preferences): Preferences = UserPreferences(currentData).edited {
        if (lutId == STANDARD) lutId = NONE
        if (videoLutId == STANDARD) videoLutId = NONE
    }.raw.toMutablePreferences().apply { this[APPLIED] = true }

    override suspend fun cleanUp() = Unit

    private companion object {
        const val STANDARD = "standard"
        const val NONE = "none"
        val APPLIED = booleanPreferencesKey("no_look_default_v1")
    }
}
