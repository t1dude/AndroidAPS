package app.aaps.pump.omnipod.omnipod5.bledriver.pod.security

import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.pump.omnipod.omnipod5.bledriver.comm.pair.O5RegistrationData
import app.aaps.pump.omnipod.omnipod5.bledriver.comm.pair.formatControllerId
import app.aaps.pump.omnipod.omnipod5.keys.O5StringNonPreferenceKey
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull

/**
 * Persists O5 registration (credential) data across app restarts, encrypted at rest via
 * the platform's [O5RegistrationCipher] (Android: `AndroidKeystoreAesCipher`) - the persistence-layer counterpart to
 * [app.aaps.pump.omnipod.omnipod5.bledriver.comm.pair.O5RegistrationData]'s in-memory
 * registry, mirroring OmnipodKit's O5CertificateKeychain.swift.
 *
 * Call [loadAndInstallAll] once at app startup (before any O5 pairing/connection code
 * runs) to restore previously-imported credentials into the in-memory registry. Call
 * [persistEntry] whenever a new credential is imported (e.g. via a future settings screen
 * accepting a packed string or keypair file) so it survives the next cold start.
 *
 * Note on scope: only [O5RegistrationData.O5RegistrationSource.IMPORTED] entries are
 * persisted here - BUILT_IN entries are, by definition, re-derived from the compiled
 * ServiceLoader-discovered module on every app start, and DOWNLOADED entries aren't a
 * pattern this codebase actually implements yet (see O5RegistrationData's class doc).
 */
@SingleIn(AppScope::class)
@Inject
class SecureO5RegistrationStorage(
    private val logger: AAPSLogger,
    private val preferences: Preferences,
    private val cipher: O5RegistrationCipher
) {

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * The stored shape of one entry. The source is kept as its name, so an unknown name can be read as IMPORTED.
     * Builds before this one wrote it with Gson: the same keys, so each build reads the text of the other
     * (`SecureO5RegistrationStorageTest`).
     */
    @Serializable
    private data class PersistedEntry(
        val controllerId: Long,
        val privateKeyHex: String,
        val publicKeyHex: String,
        val intermediateCABase64: String,
        val tlsCertificateBase64: String,
        val sourceName: String
    )

    /**
     * Loads any previously-persisted, imported registration entries and installs them into
     * [O5RegistrationData]'s in-memory registry. Safe to call even if nothing has ever been
     * persisted (no-ops). Logs and skips (rather than throwing) if decryption fails - e.g.
     * after a device restore where the Keystore key itself didn't survive, which is
     * expected Android Keystore behavior, not a bug.
     */
    fun loadAndInstallAll() {
        val encrypted = preferences.getIfExists(O5StringNonPreferenceKey.RegistrationData)
        if (encrypted.isNullOrEmpty()) return

        try {
            val json = cipher.decrypt(encrypted).decodeToString()
            val entries = parseEntries(json)
            install(entries)
            logger.debug(LTag.PUMPCOMM, "Restored ${entries.size} persisted O5 registration entr${if (entries.size == 1) "y" else "ies"}")
        } catch (ex: Exception) {
            logger.error(LTag.PUMPCOMM, "Failed to load/decrypt persisted O5 registration data", ex)
        }
    }

    /**
     * AAPS on watch: the certificate of [controllerId] as plain text, for the other device. The stored copy is encrypted
     * with a key that never leaves this device. The text goes over the encrypted Wear data layer only. Null when this
     * device does not have it.
     */
    fun exportForHandover(controllerId: Long): String? {
        val data = O5RegistrationData.get(controllerId) ?: return null
        val source = O5RegistrationData.source(controllerId) ?: O5RegistrationData.O5RegistrationSource.IMPORTED
        return json.encodeToString(ListSerializer(PersistedEntry.serializer()), listOf(entryOf(data, source)))
    }

    /**
     * AAPS on watch: takes the certificate the other device sent, encrypted again with this device's own key. One that
     * is here already stays as it is, and all others stay too. False when it could not be read or saved.
     */
    fun importFromHandover(text: String): Boolean {
        val entries = try {
            parseEntries(text)
        } catch (ex: Exception) {
            logger.error(LTag.PUMPCOMM, "AAPS on watch: the O5 certificate of the other device can not be read", ex)
            return false
        }
        val missing = entries.filter { O5RegistrationData.get(it.controllerId) != it.toData() }
        val saved = missing.all { persistEntry(it.toData(), it.source()) }
        if (saved) install(missing)
        logger.debug(LTag.PUMPCOMM, "AAPS on watch: ${missing.size} of ${entries.size} O5 certificates were missing here, saved: $saved")
        return saved
    }

    private fun entryOf(data: O5RegistrationData, source: O5RegistrationData.O5RegistrationSource) = PersistedEntry(
        controllerId = data.controllerId,
        privateKeyHex = data.privateKeyHex,
        publicKeyHex = data.publicKeyHex,
        intermediateCABase64 = data.intermediateCABase64,
        tlsCertificateBase64 = data.tlsCertificateBase64,
        sourceName = source.name
    )

    private fun PersistedEntry.toData() = O5RegistrationData(
        controllerId = controllerId,
        privateKeyHex = privateKeyHex,
        publicKeyHex = publicKeyHex,
        intermediateCABase64 = intermediateCABase64,
        tlsCertificateBase64 = tlsCertificateBase64
    )

    private fun PersistedEntry.source(): O5RegistrationData.O5RegistrationSource = try {
        O5RegistrationData.O5RegistrationSource.valueOf(sourceName)
    } catch (_: IllegalArgumentException) {
        O5RegistrationData.O5RegistrationSource.IMPORTED
    }

    private fun install(entries: List<PersistedEntry>) = entries.forEach { O5RegistrationData.install(it.toData(), it.source()) }

    /**
     * Persists [data] (with the given [source]) so it survives app restarts, alongside any
     * other already-persisted entries. Re-encrypts and re-saves the entire entry set - simple
     * and safe for the very small number of entries (realistically 1) this ever holds.
     *
     * @return false when it could not be saved. The caller must tell the user then: a certificate that is only in
     * memory is gone at the next app start, and the pod that was paired with it cannot be reached any more.
     */
    fun persistEntry(data: O5RegistrationData, source: O5RegistrationData.O5RegistrationSource): Boolean =
        try {
            val current = loadPersistedEntriesOnly().filterNot { it.controllerId == data.controllerId }
            val updated = current + entryOf(data, source)
            saveEntries(updated)
            logger.debug(LTag.PUMPCOMM, "Persisted O5 registration entry for controller ${formatControllerId(data.controllerId)}")
            true
        } catch (ex: Exception) {
            logger.error(LTag.PUMPCOMM, "Failed to encrypt/persist O5 registration data", ex)
            false
        }

    /** Removes a persisted entry (e.g. when the user deletes a saved credential). Does not
     *  affect the in-memory registry - call [O5RegistrationData.remove] separately if the
     *  entry should also stop being usable immediately, not just on next restart. */
    fun removeEntry(controllerId: Long) {
        try {
            val current = loadPersistedEntriesOnly().filterNot { it.controllerId == controllerId }
            saveEntries(current)
        } catch (ex: Exception) {
            logger.error(LTag.PUMPCOMM, "Failed to remove persisted O5 registration entry", ex)
        }
    }

    private fun loadPersistedEntriesOnly(): List<PersistedEntry> {
        val encrypted = preferences.getIfExists(O5StringNonPreferenceKey.RegistrationData)
        if (encrypted.isNullOrEmpty()) return emptyList()
        return try {
            parseEntries(cipher.decrypt(encrypted).decodeToString())
        } catch (ex: Exception) {
            logger.error(LTag.PUMPCOMM, "Failed to decrypt existing O5 registration data before update", ex)
            emptyList()
        }
    }

    private fun saveEntries(entries: List<PersistedEntry>) {
        val text = json.encodeToString(ListSerializer(PersistedEntry.serializer()), entries)
        val encrypted = cipher.encrypt(text.encodeToByteArray())
        preferences.put(O5StringNonPreferenceKey.RegistrationData, encrypted)
    }

    /** A stored JSON null is no entries, as Gson read it. */
    private fun parseEntries(text: String): List<PersistedEntry> {
        val element = json.parseToJsonElement(text)
        return if (element is JsonNull) emptyList() else json.decodeFromJsonElement(ListSerializer(PersistedEntry.serializer()), element)
    }
}
