package org.willcodes.bitbrains.agent.links

import com.intellij.openapi.components.service
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import org.willcodes.bitbrains.core.account.AccountRegistry
import org.willcodes.bitbrains.core.account.BitbucketAccount
import org.willcodes.bitbrains.core.account.ServerCapabilities
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.ServerAddress

/** What a server offers, as far as the agent tools need to know. */
internal data class ServerOffers(val builds: Boolean, val threadResolve: Boolean) {
    companion object {
        fun of(server: ServerAddress): ServerOffers =
            ServerCapabilities.of(server).let { ServerOffers(builds = it.buildStatuses, threadResolve = it.threadResolve) }

        /** What at least one of [servers] offers; with none, as on Bitbucket Cloud. */
        fun ofAny(servers: List<ServerAddress>): ServerOffers {
            val offers = servers.ifEmpty { listOf(ServerAddress.Cloud) }.map(::of)
            return ServerOffers(builds = offers.any { it.builds }, threadResolve = offers.any { it.threadResolve })
        }
    }
}

/** The server an account is on. The agent tools learn about accounts only through this, so they never hold one. */
internal object AccountServers {
    /** The server of [account]; Bitbucket Cloud for an account no longer signed in. */
    fun of(account: AccountId): ServerAddress = service<AccountRegistry>().find(account)?.server ?: ServerAddress.Cloud

    /** What the servers of the signed-in accounts offer between them now. */
    fun offeredNow(): ServerOffers = ServerOffers.ofAny(service<AccountRegistry>().accounts.value.map { it.server })

    /** What the servers of the signed-in accounts offer between them, following accounts added and removed. */
    fun offered(scope: CoroutineScope): StateFlow<ServerOffers> {
        val accounts = service<AccountRegistry>().accounts
        fun offers(signedIn: List<BitbucketAccount>) = ServerOffers.ofAny(signedIn.map { it.server })
        return accounts.map(::offers).stateIn(scope, SharingStarted.Eagerly, offers(accounts.value))
    }
}
