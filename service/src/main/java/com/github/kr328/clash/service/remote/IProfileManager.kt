package com.github.kr328.clash.service.remote

import com.github.kr328.clash.service.model.Profile
import com.github.kr328.kaidl.BinderInterface
import java.util.*

@BinderInterface
interface IProfileManager {
    suspend fun create(type: Profile.Type, name: String, source: String = "", ageSecretKey: String? = null): UUID
    suspend fun clone(uuid: UUID): UUID
    suspend fun commit(uuid: UUID, callback: IFetchObserver? = null)
    suspend fun release(uuid: UUID)
    suspend fun delete(uuid: UUID)
    suspend fun patch(uuid: UUID, name: String, source: String, interval: Long, ageSecretKey: String?)
    suspend fun update(uuid: UUID)
    suspend fun queryByUUID(uuid: UUID): Profile?
    suspend fun queryAll(): List<Profile>
    suspend fun queryActive(): Profile?
    suspend fun setActive(profile: Profile)

    /**
     * Writes a backup to the file [path] in this app's storage. Without a
     * [password] anyone can read it. [ui] is kept as it is for the app.
     */
    suspend fun exportBackup(path: String, password: String, ui: String)

    /** Both return a [com.github.kr328.clash.service.backup.BackupResult] as JSON. */
    suspend fun inspectBackup(path: String, password: String): String
    suspend fun importBackup(path: String, password: String): String

    /** All three return an [com.github.kr328.clash.service.backup.AutoBackupStatus] as JSON. */
    suspend fun queryAutoBackup(): String

    /**
     * Has backups saved to [folder], a tree the app may write to; empty turns
     * them off. Null leaves the [password] as it is, empty is for none.
     */
    suspend fun setAutoBackup(folder: String, password: String?): String

    /** Saves one now, whether or not something has changed. */
    suspend fun runAutoBackup(ui: String): String
}
