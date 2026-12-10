package com.example.data.model

import com.squareup.moshi.JsonClass
import java.io.Serializable

enum class AccountType {
    MICROSOFT,
    OFFLINE
}

@JsonClass(generateAdapter = true)
data class AccountModel(
    val id: String,
    val username: String,
    val uuid: String,
    val accountType: AccountType,
    val accessToken: String,
    val refreshToken: String? = null,
    val tokenExpiresAtMs: Long = 0L,
    val skinUrl: String? = null
) : Serializable {

    val isMicrosoft: Boolean
        get() = accountType == AccountType.MICROSOFT

    fun isTokenExpired(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!isMicrosoft) return false
        if (accessToken.isBlank() || accessToken == "0") return true
        // Refresh 2 minutes before nominal expiry to avoid mid-launch auth failures
        return nowMs >= (tokenExpiresAtMs - EXPIRY_SAFETY_MARGIN_MS)
    }

    companion object {
        private const val EXPIRY_SAFETY_MARGIN_MS = 120_000L
    }
}

@JsonClass(generateAdapter = true)
data class AccountsStore(
    val activeAccountId: String? = null,
    val accounts: List<AccountModel> = emptyList()
)
