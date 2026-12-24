package org.willcodes.bitbrains.git.impl

import org.willcodes.bitbrains.core.account.BitbucketAccount
import org.willcodes.bitbrains.core.model.ServerAddress
import org.willcodes.bitbrains.git.GitIntegrationBundle

/** Accounts as the clone and share views offer them. */
internal object AccountTitles {
    /** [name], followed by the host of the account's own server when it is not on Bitbucket Cloud. Plain text. */
    fun of(account: BitbucketAccount, name: String): String = when (val server = account.server) {
        ServerAddress.Cloud -> name
        is ServerAddress.DataCenter -> GitIntegrationBundle.message("account.on.server", name, server.host)
    }
}
