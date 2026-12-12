package com.example.data.local

import android.content.Context
import com.example.data.model.AccountModel
import com.example.data.model.AccountType
import com.example.data.model.AccountsStore
import com.squareup.moshi.Moshi
import java.io.File
import java.util.UUID

/**
 * Ultra-lightweight account persistence using a tiny JSON file (`filesDir/accounts.json`).
 * Avoids Room / SQLite overhead to keep launcher idle memory minimal.
 */
class AccountRepository(
    private val context: Context,
    private val moshi: Moshi
) {
    private val storeAdapter = moshi.adapter(AccountsStore::class.java)

    private val accountsFile: File
        get() = File(context.filesDir, ACCOUNTS_FILE_NAME)

    @Synchronized
    fun loadStore(): AccountsStore {
        if (!accountsFile.exists()) {
            val defaultOffline = buildOfflineAccount("Player")
            val initial = AccountsStore(
                activeAccountId = defaultOffline.id,
                accounts = listOf(defaultOffline)
            )
            saveStore(initial)
            return initial
        }

        val parsed = runCatching {
            storeAdapter.fromJson(accountsFile.readText())
        }.getOrNull()

        if (parsed == null || parsed.accounts.isEmpty()) {
            val fallback = buildOfflineAccount("Player")
            val store = AccountsStore(activeAccountId = fallback.id, accounts = listOf(fallback))
            saveStore(store)
            return store
        }
        return parsed
    }

    @Synchronized
    fun getActiveAccount(): AccountModel {
        val store = loadStore()
        return store.accounts.firstOrNull { it.id == store.activeAccountId }
            ?: store.accounts.first()
    }

    @Synchronized
    fun getAllAccounts(): List<AccountModel> = loadStore().accounts

    @Synchronized
    fun upsertAndActivate(account: AccountModel): AccountsStore {
        val current = loadStore()
        val updatedList = current.accounts.filterNot {
            it.id == account.id ||
                (it.accountType == account.accountType && it.username.equals(account.username, ignoreCase = true))
        } + account

        val next = AccountsStore(
            activeAccountId = account.id,
            accounts = updatedList
        )
        saveStore(next)
        return next
    }

    @Synchronized
    fun setActiveAccount(accountId: String): AccountsStore {
        val current = loadStore()
        val exists = current.accounts.any { it.id == accountId }
        if (!exists) return current
        val next = current.copy(activeAccountId = accountId)
        saveStore(next)
        return next
    }

    @Synchronized
    fun removeAccount(accountId: String): AccountsStore {
        val current = loadStore()
        val remaining = current.accounts.filterNot { it.id == accountId }
        val finalAccounts = remaining.ifEmpty { listOf(buildOfflineAccount("Player")) }
        val nextActive = if (current.activeAccountId == accountId) {
            finalAccounts.first().id
        } else {
            current.activeAccountId ?: finalAccounts.first().id
        }
        val next = AccountsStore(activeAccountId = nextActive, accounts = finalAccounts)
        saveStore(next)
        return next
    }

    fun createOfflineAccount(rawUsername: String): Result<AccountModel> {
        val clean = rawUsername.trim()
        if (clean.length !in 3..16 || !clean.all { it.isLetterOrDigit() || it == '_' }) {
            return Result.failure(
                IllegalArgumentException("Username must be 3–16 letters, numbers, or underscores.")
            )
        }
        val model = buildOfflineAccount(clean)
        upsertAndActivate(model)
        return Result.success(model)
    }

    @Synchronized
    fun updateOfflineAccountSkin(skinPath: String?): AccountsStore {
        val current = loadStore()
        val updatedAccounts = current.accounts.map { acc ->
            if (!acc.isMicrosoft) {
                acc.copy(skinUrl = skinPath)
            } else {
                acc
            }
        }
        val next = current.copy(accounts = updatedAccounts)
        saveStore(next)
        return next
    }

    fun hasCustomOfflineSkin(): Boolean =
        com.example.engine.OfflineSkinManager.hasCustomSkin(context)

    private fun saveStore(store: AccountsStore) {
        accountsFile.parentFile?.mkdirs()
        val tmp = File(accountsFile.parentFile, "$ACCOUNTS_FILE_NAME.tmp")
        tmp.writeText(storeAdapter.toJson(store))
        if (accountsFile.exists()) accountsFile.delete()
        if (!tmp.renameTo(accountsFile)) {
            tmp.copyTo(accountsFile, overwrite = true)
            tmp.delete()
        }
    }

    companion object {
        private const val ACCOUNTS_FILE_NAME = "accounts.json"

        fun offlineUuidFor(username: String): String =
            UUID.nameUUIDFromBytes("OfflinePlayer:$username".toByteArray(Charsets.UTF_8)).toString()

        fun buildOfflineAccount(username: String): AccountModel {
            val uuid = offlineUuidFor(username)
            return AccountModel(
                id = "offline_$uuid",
                username = username,
                uuid = uuid,
                accountType = AccountType.OFFLINE,
                accessToken = "0",
                refreshToken = null,
                tokenExpiresAtMs = 0L,
                skinUrl = null
            )
        }
    }
}
