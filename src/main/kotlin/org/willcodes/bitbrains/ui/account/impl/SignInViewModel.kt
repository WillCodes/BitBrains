package org.willcodes.bitbrains.ui.account.impl

import com.intellij.openapi.diagnostic.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.core.account.BitbucketAccount
import org.willcodes.bitbrains.core.account.BitbucketScopes
import org.willcodes.bitbrains.core.account.DataCenterSignIn
import org.willcodes.bitbrains.core.account.OptionalScope
import org.willcodes.bitbrains.core.account.SignInResult
import org.willcodes.bitbrains.core.data.ErrorText
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.ServerAddress
import org.willcodes.bitbrains.core.model.plainText
import org.willcodes.bitbrains.ui.account.UiAccountBundle
import java.util.Locale

private val LOG = Logger.getInstance("bitbrains.ui.account")

/** Which kind of Bitbucket the user signs in to. */
internal enum class ServerKind { CLOUD, DATA_CENTER }

/** The parts of the sign-in dialog a message can point at. */
internal enum class SignInField { SERVER_ADDRESS, HTTP_CONSENT, TOKEN, USER_NAME }

/** What the sign-in dialog shows. */
internal sealed interface SignInState {
    data object Idle : SignInState

    /** The token is being checked with Bitbucket. */
    data object Checking : SignInState

    /** The token was not accepted; [message] says why and what to do, next to [field]. */
    data class Failed(@Nls val message: String, val field: SignInField = SignInField.TOKEN) : SignInState

    /** The account was added or re-authenticated; the dialog closes. */
    data class Done(val account: BitbucketAccount, val missingOptionalScopes: List<OptionalScope>) : SignInState
}

/** What the server address field says about its text, as the user types. */
internal sealed interface AddressNote {
    /** Nothing typed yet: nothing to say. */
    data object Empty : AddressNote

    /** A usable https address. */
    data class Fine(val server: ServerAddress.DataCenter) : AddressNote

    /** A usable address over plain http: the token would travel unencrypted, so sending needs an explicit tick. */
    data class Unencrypted(val server: ServerAddress.DataCenter, @Nls val warning: String) : AddressNote

    /** Not a usable address; [message] says what is wrong. */
    data class Problem(@Nls val message: String) : AddressNote
}

/**
 * What the user filled in: the [kind] of server, for Data Center its [address] and whether sending over http is
 * allowed ([allowHttp]), the [token] and, when the server asked for it, the [userName]. [toString] leaves the token out.
 */
internal data class SignInForm(
    val kind: ServerKind,
    val token: String,
    val address: String = "",
    val allowHttp: Boolean = false,
    val userName: String = "",
) {
    override fun toString(): String = "SignInForm($kind, $address)"
}

/**
 * Signs in: the server, the token, the account to re-authenticate and the user name to pass, if any, and whether the
 * user allowed the token to go to a plain http server.
 */
internal typealias SignInCall =
    suspend (server: ServerAddress, token: String, reauthenticate: AccountId?, userName: String?, allowPlainHttp: Boolean) -> SignInResult

/**
 * The logic of the sign-in dialog, without Swing: takes the server and token, checks them through [signIn] in
 * [scope], and turns the outcome into a state the dialog renders. Re-authenticates [reauthenticate] when given, on
 * that account's own server, which cannot be changed. Without [offersDataCenter] a new account is on Bitbucket Cloud;
 * without [offersSharing] the scope only sharing a project needs is not asked for. When the server does not say who a token belongs to,
 * [askUserName] turns true and the next submission passes the user name. The token is passed on and not kept.
 */
internal class SignInViewModel(
    private val scope: CoroutineScope,
    val reauthenticate: BitbucketAccount?,
    private val offersDataCenter: Boolean = true,
    private val offersSharing: Boolean = true,
    private val signIn: SignInCall,
) {
    private val mutableState = MutableStateFlow<SignInState>(SignInState.Idle)
    val state: StateFlow<SignInState> = mutableState.asStateFlow()

    private val mutableAskUserName = MutableStateFlow(false)

    /** The Data Center server that asked for the user name, or null; the user name goes to that server only. */
    @Volatile
    private var askedFor: ServerAddress.DataCenter? = null

    /**
     * True while the server that said it needs the user name is the one chosen: the dialog then enables the user name
     * field. Choosing Cloud or another address turns it off again.
     */
    val askUserName: StateFlow<Boolean> = mutableAskUserName.asStateFlow()

    private var job: Job? = null

    /** The server of the account being re-authenticated, shown and not editable; null when adding an account. */
    val fixedServer: ServerAddress? get() = reauthenticate?.server

    /** The kind of server the dialog starts with: the re-authenticated account's, otherwise Cloud. */
    val initialKind: ServerKind get() = if (fixedServer is ServerAddress.DataCenter) ServerKind.DATA_CENTER else ServerKind.CLOUD

    /** Whether the user chooses the kind of server: not for an existing account, nor while only Bitbucket Cloud is offered. */
    val choosesServer: Boolean get() = fixedServer == null && offersDataCenter

    /** The user name to offer when the field appears: the re-authenticated account's own, if known. */
    val suggestedUserName: String get() = reauthenticate?.user?.nickname.orEmpty()

    /** The required scopes, in the order the dialog lists them. */
    val requiredScopes: List<String> get() = BitbucketScopes.REQUIRED

    /** The optional scopes, each with the feature it unlocks. */
    val optionalScopes: List<OptionalScope> get() = OptionalScope.entries.filter { offersSharing || it != OptionalScope.SHARE_PROJECT }

    /** What [scope] is used for, of the features offered now. */
    @Nls
    fun purposeOf(scope: OptionalScope): String = scope.purpose(offersSharing)

    /** Starts checking [token] with Bitbucket Cloud (or the re-authenticated account's server); see [submit]. */
    fun submit(token: String) = submit(SignInForm(initialKind, token, address = fixedServer?.asString().orEmpty(), allowHttp = false))

    /** Starts checking [form]; ignored while a check is running or once signed in. Problems are shown without asking anything. */
    fun submit(form: SignInForm) {
        if (mutableState.value == SignInState.Checking || mutableState.value is SignInState.Done) return
        val server = fixedServer ?: when (form.kind) {
            ServerKind.CLOUD -> ServerAddress.Cloud
            ServerKind.DATA_CENTER -> when (val note = addressNote(form.address)) {
                AddressNote.Empty -> return fail(UiAccountBundle.message("signin.address.empty"), SignInField.SERVER_ADDRESS)
                is AddressNote.Problem -> return fail(note.message, SignInField.SERVER_ADDRESS)
                is AddressNote.Fine -> note.server
                is AddressNote.Unencrypted -> note.server
            }
        }
        if (server is ServerAddress.DataCenter && !server.isHttps && !form.allowHttp) {
            return fail(UiAccountBundle.message("signin.http.consent.needed"), SignInField.HTTP_CONSENT)
        }
        val trimmed = form.token.trim()
        if (trimmed.isEmpty()) return fail(UiAccountBundle.message("signin.error.empty"), SignInField.TOKEN)
        forgetUserNameUnlessFor(server)
        val asking = askedFor != null
        val userName = form.userName.trim().takeIf { asking && it.isNotEmpty() }
        if (asking && userName == null) return fail(UiAccountBundle.message("signin.user.name.empty"), SignInField.USER_NAME)

        mutableState.value = SignInState.Checking
        job = scope.launch {
            mutableState.value = try {
                stateOf(signIn(server, trimmed, reauthenticate?.id, userName, form.allowHttp), server)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Only the class name: the message of an unexpected failure could carry request details.
                LOG.warn("Sign-in failed unexpectedly (${e.javaClass.name})")
                SignInState.Failed(UiAccountBundle.message("signin.error.other"))
            }
        }
    }

    /**
     * Tells the model the user changed the kind of server or the address: a user name asked for by another server is
     * no longer asked for, nor sent.
     */
    fun formChanged(kind: ServerKind, address: String) {
        val server = fixedServer ?: when (kind) {
            ServerKind.CLOUD -> ServerAddress.Cloud
            ServerKind.DATA_CENTER -> ServerAddress.dataCenter(address)
        }
        forgetUserNameUnlessFor(server)
    }

    private fun forgetUserNameUnlessFor(server: ServerAddress?) {
        if (askedFor != null && askedFor != server) {
            askedFor = null
            mutableAskUserName.value = false
        }
    }

    /** Stops a running check; its outcome is discarded. */
    fun cancel() {
        job?.cancel()
        if (mutableState.value == SignInState.Checking) mutableState.value = SignInState.Idle
    }

    private fun fail(@Nls message: String, field: SignInField) {
        mutableState.value = SignInState.Failed(message, field)
    }

    private fun stateOf(result: SignInResult, server: ServerAddress): SignInState = when (result) {
        is SignInResult.Success -> SignInState.Done(result.account, result.missingOptionalScopes)
        // Only a Data Center server can ask; Cloud always says whose a token is.
        is SignInResult.UserNameNeeded -> if (server is ServerAddress.DataCenter) {
            askedFor = server
            mutableAskUserName.value = true
            SignInState.Failed(messageOf(result), SignInField.USER_NAME)
        } else {
            SignInState.Failed(messageOf(result))
        }
        SignInResult.PlainHttpNotAllowed -> SignInState.Failed(messageOf(result), SignInField.HTTP_CONSENT)
        SignInResult.UnknownUser -> SignInState.Failed(messageOf(result), SignInField.USER_NAME)
        is SignInResult.ServerTooOld -> SignInState.Failed(messageOf(result), SignInField.SERVER_ADDRESS)
        else -> SignInState.Failed(messageOf(result))
    }

    companion object {
        /** What the server address field says about [text]; see [AddressNote]. */
        fun addressNote(text: String): AddressNote {
            if (text.isBlank()) return AddressNote.Empty
            ServerAddress.problemOf(text)?.let { return AddressNote.Problem(problemMessage(it)) }
            val server = ServerAddress.dataCenter(text) ?: return AddressNote.Problem(problemMessage(ServerAddress.Problem.NOT_A_URL))
            return if (server.isHttps) AddressNote.Fine(server) else AddressNote.Unencrypted(server, UiAccountBundle.message("signin.http.warning"))
        }

        /** The plain message for one way an address can be wrong. */
        @Nls
        fun problemMessage(problem: ServerAddress.Problem): String =
            UiAccountBundle.message("signin.address.problem." + problem.name.lowercase(Locale.ROOT).replace('_', '.'))

        /** Explains a failed sign-in to the user. */
        @Nls
        fun messageOf(result: SignInResult): String = when (result) {
            is SignInResult.Success -> ""
            SignInResult.InvalidToken -> UiAccountBundle.message("signin.error.invalid")
            is SignInResult.MissingRequiredScopes -> UiAccountBundle.message("signin.error.scopes", result.scopes.size, result.scopes.joinToString(", "))
            is SignInResult.NetworkFailure -> {
                val description = plainText(result.description)
                if (description.isEmpty()) ErrorText.message(BitbucketError.Network())
                else UiAccountBundle.message("signin.error.network.detail", description)
            }
            SignInResult.DifferentUser -> UiAccountBundle.message("signin.error.different.user")
            SignInResult.AccountRemoved -> UiAccountBundle.message("signin.error.removed")
            SignInResult.PlainHttpNotAllowed -> UiAccountBundle.message("signin.http.consent.needed")
            SignInResult.StorageFailure -> UiAccountBundle.message("signin.error.storage")
            is SignInResult.ServerTooOld -> plainText(result.message)
            is SignInResult.UserNameNeeded -> plainText(result.message)
            SignInResult.UnknownUser -> UiAccountBundle.message("signin.error.unknown.user")
            SignInResult.CannotReadUser -> UiAccountBundle.message("signin.error.cannot.read.user")
            is SignInResult.Failed -> ErrorText.message(result.error)
        }

        /** The oldest Data Center version the dialog names. */
        val minimumDataCenterVersion: String get() = DataCenterSignIn.MINIMUM_VERSION
    }
}
