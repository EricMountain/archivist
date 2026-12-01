package fr.enry.archivist.data.local

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import javax.inject.Inject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * The share sheet's "Remove location" switch, remembered across shares (android.md
 * "Sharing originals", decision S2). Device-local on purpose: sharing is something this
 * phone does, unlike the owner-level `stripLocationOnUpload`. On until turned off.
 */
class ShareSettingsStore
    @Inject
    constructor(
        @ShareSettingsDataStore private val dataStore: DataStore<Preferences>,
    ) {
        val removeLocation: Flow<Boolean> = dataStore.data.map { it[REMOVE_LOCATION_KEY] ?: true }

        suspend fun setRemoveLocation(remove: Boolean) {
            dataStore.edit { it[REMOVE_LOCATION_KEY] = remove }
        }

        private companion object {
            val REMOVE_LOCATION_KEY = booleanPreferencesKey("remove_location")
        }
    }
