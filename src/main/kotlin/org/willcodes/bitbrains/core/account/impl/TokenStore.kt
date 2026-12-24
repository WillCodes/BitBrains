package org.willcodes.bitbrains.core.account.impl

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.willcodes.bitbrains.core.model.AccountId
import java.security.MessageDigest

/** Where account tokens are kept, keyed by account id. */
internal interface TokenStore {
    /** The token of [account], or null when none is stored. */
    suspend fun get(account: AccountId): String?

    /** Stores [token] for [account], or deletes the stored token when null. */
    suspend fun set(account: AccountId, token: String?)
}

/**
 * Tokens in the IDE's credential store (Password Safe), one entry per account id. Reads and writes run on the IO
 * dispatcher, since the store may be the operating system's keychain. Nothing is cached here.
 */
internal object PasswordSafeTokenStore : TokenStore {
    private const val SERVICE = "BitBrains Bitbucket"

    private fun attributes(account: AccountId) = CredentialAttributes(generateServiceName(SERVICE, account.value))

    override suspend fun get(account: AccountId): String? = withContext(Dispatchers.IO) {
        PasswordSafe.instance.getPassword(attributes(account))
    }

    override suspend fun set(account: AccountId, token: String?) = withContext(Dispatchers.IO) {
        PasswordSafe.instance.set(attributes(account), token?.let { Credentials(account.value, it) })
    }
}

/** Compares two tokens in time independent of where they differ. */
internal fun sameToken(a: String, b: String): Boolean = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
