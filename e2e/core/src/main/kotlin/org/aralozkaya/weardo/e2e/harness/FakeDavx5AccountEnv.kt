package org.aralozkaya.weardo.e2e.harness

import android.accounts.Account
import android.accounts.AccountManager
import android.content.Context

/**
 * Robolectric [AccountManager] helper simulating DAVx⁵ (`at.bitfire.davdroid`) accounts
 * and Android's cross-UID `getPassword()` [SecurityException] behavior.
 */
class FakeDavx5AccountEnv(private val context: Context) {

    private val accountManager: AccountManager = AccountManager.get(context)
    private val restrictedAccounts = mutableSetOf<Pair<String, String>>()

    fun addDavx5Account(
        accountName: String = "alice@cloud.example.com",
        accountType: String = DAVX5_ACCOUNT_TYPE,
        password: String = "app-password",
        disallowCrossUidPasswordRead: Boolean = true,
    ): Account {
        val account = Account(accountName, accountType)
        accountManager.addAccountExplicitly(account, password, null)
        if (disallowCrossUidPasswordRead) {
            restrictedAccounts += accountName to accountType
        } else {
            restrictedAccounts -= accountName to accountType
        }
        return account
    }

    fun getDavx5Accounts(accountType: String = DAVX5_ACCOUNT_TYPE): Array<Account> =
        accountManager.getAccountsByType(accountType)

    /**
     * Simulates calling [AccountManager.getPassword] from an unprivileged third-party UID.
     */
    fun readAccountPassword(account: Account): String? {
        if ((account.name to account.type) in restrictedAccounts) {
            throw SecurityException("Caller uid does not match authenticator uid for ${account.type}")
        }
        return accountManager.getPassword(account)
    }

    fun clear() {
        restrictedAccounts.clear()
        for (account in accountManager.getAccountsByType(DAVX5_ACCOUNT_TYPE)) {
            @Suppress("DEPRECATION")
            accountManager.removeAccount(account, null, null)
        }
    }

    companion object {
        const val DAVX5_ACCOUNT_TYPE = "at.bitfire.davdroid"
    }
}
