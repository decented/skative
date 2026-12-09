package dev.forgesworn.skative.ui.support

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.protocol.LnurlPay
import dev.forgesworn.skative.protocol.SkativeProject
import dev.forgesworn.skative.protocol.SupporterStatus
import dev.forgesworn.skative.protocol.ZapRequest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class SupportUiState(
    val configured: Boolean = SkativeProject.isConfigured,
    val lightningAddress: String = SkativeProject.LIGHTNING_ADDRESS,
    /** The amount chooser: 1k, 5k, 21k or whatever the rider typed. */
    val amountSats: Long = SupportViewModel.PRESETS[1],
    val customSats: String = "",
    val busy: Boolean = false,
    /** A bolt11 the wallet is being handed, so the screen can offer it again. */
    val invoice: String? = null,
    val message: String? = null,
    /** The rider's own badge, once a receipt has come back. */
    val myStatus: SupporterStatus? = null,
    val watchingForReceipt: Boolean = false,
) {
    /** What a QR of the address encodes: `lightning:<address>`, which any wallet reads. */
    val lightningUri: String get() = SkativeProject.lightningUri(lightningAddress)

    val amountMsat: Long get() = amountSats * 1_000
}

/**
 * Supporting Skative (decisions-v0.2 §13a).
 *
 * Value for value, with no server anywhere in it. The app resolves the
 * project's Lightning address to its provider's LNURL-pay endpoint, signs a
 * kind 9734 zap request naming the project, asks the provider for an invoice
 * for the chosen amount, and hands the bolt11 to whatever wallet the rider
 * has. Nothing is held, nothing is brokered, and the receipt the provider
 * publishes afterwards is checkable by anybody without asking Skative.
 *
 * Every failure falls back to the same place: the address itself. A rider
 * whose provider is down, or who has no wallet that answers a `lightning:`
 * intent, can still copy `name@domain` and pay it from anything. That is why
 * nothing here throws.
 *
 * With [SkativeProject.isConfigured] false, the screen says "Support isn't set
 * up yet" and every action is inert. §13's "no freemium, no advertising" cuts
 * both ways: an unconfigured build must not nag, and must certainly not send a
 * rider's money at a placeholder.
 */
class SupportViewModel(application: Application) : AndroidViewModel(application) {

    private val container = SkativeContainer.get(application)
    private val _state = MutableStateFlow(SupportUiState())
    val state: StateFlow<SupportUiState> = _state.asStateFlow()

    init {
        if (SkativeProject.isConfigured) {
            viewModelScope.launch {
                val me = container.signers.activePubkey.value.orEmpty().lowercase()
                container.support.observeSupporter(me).collect { status ->
                    _state.update { it.copy(myStatus = status, watchingForReceipt = status == null) }
                }
            }
            viewModelScope.launch { watchForReceipt() }
        }
    }

    fun onAmount(sats: Long) = _state.update { it.copy(amountSats = sats, customSats = "") }

    fun onCustomAmount(value: String) = _state.update { state ->
        val digits = value.filter { it.isDigit() }.take(9)
        state.copy(customSats = digits, amountSats = digits.toLongOrNull()?.takeIf { it > 0 } ?: state.amountSats)
    }

    fun dismissMessage() = _state.update { it.copy(message = null, invoice = null) }

    /**
     * No app on the phone answered the `lightning:` intent.
     *
     * Not an error worth a dialog: the invoice is on the screen to copy and
     * the address is above it, so the rider has two ways left to pay.
     */
    fun onNoWallet() = _state.update {
        it.copy(message = "No Lightning wallet answered. Copy the invoice, or the address above.")
    }

    /**
     * The whole zap, up to the wallet.
     *
     * Returns the `lightning:` URI the caller should fire an intent at, or
     * null when it could not get that far -- in which case [SupportUiState.message]
     * says what happened and the address is still on the screen to pay by hand.
     *
     * The zap request is signed *before* the callback is built, because the
     * provider needs it inside the request: that signature is what binds the
     * eventual receipt to this rider's pubkey, and without it the payment
     * happens but the badge never can.
     */
    suspend fun zap(): String? {
        if (!SkativeProject.isConfigured) {
            _state.update { it.copy(message = NOT_SET_UP) }
            return null
        }
        _state.update { it.copy(busy = true, message = null, invoice = null) }
        val amountMsat = _state.value.amountMsat

        val payUrl = LnurlPay.payUrl(SkativeProject.LIGHTNING_ADDRESS)
        if (payUrl == null) {
            // Not a Lightning address: hand the wallet the raw URI and let it
            // work out what to do, which is what a wallet is for.
            _state.update { it.copy(busy = false) }
            return _state.value.lightningUri
        }

        val params = LnurlPay.parseParams(container.lnurl.get(payUrl))
        if (params == null) {
            return failQuietly("That provider did not answer. The address below still works in any wallet.")
        }
        if (!params.accepts(amountMsat)) {
            return failQuietly(
                "That provider takes between ${params.minSendableMsat / 1000} and " +
                    "${params.maxSendableMsat / 1000} sats. Pick another amount.",
            )
        }

        // A zap is signed at the tap, not queued: the invoice is wanted now.
        // Logged in with My Signet quiet, it says so rather than going out
        // as an anonymous payment the rider never gets a badge for.
        val signers = container.signers
        if (!signers.loggedIn) return failQuietly("Log in with My Signet to send a zap.")
        if (!signers.signetReachable.value) return failQuietly(OPEN_MY_SIGNET)
        val request = runCatching {
            val relays = container.networkSettings.relays.first()
            container.signers.requireSigner().sign(
                ZapRequest(
                    payerPubkey = container.signers.requirePubkey(),
                    recipientPubkey = SkativeProject.PROJECT_PUBKEY_HEX,
                    amountMsat = amountMsat,
                    relays = relays,
                    message = "Support Skative",
                ).toUnsigned(),
            )
        }.getOrNull()
        if (request == null && signers.loggedIn && !signers.signetReachable.value) return failQuietly(OPEN_MY_SIGNET)

        val body = container.lnurl.get(LnurlPay.callbackUrl(params, amountMsat, request))
        // For the amount that was asked for, and no other. The screen has the
        // rider's chosen figure on it; an invoice for a different one would
        // have this app saying one thing and their wallet another.
        val invoice = LnurlPay.parseInvoice(body, expectedMsat = amountMsat)
            ?: return failQuietly(
                LnurlPay.parseError(body)?.let { "That provider said: $it" }
                    ?: if (LnurlPay.parseInvoice(body) != null) {
                        "That provider sent an invoice for a different amount. Pay the address below instead."
                    } else {
                        "No invoice came back. The address below still works in any wallet."
                    },
            )

        _state.update { it.copy(busy = false, invoice = invoice, watchingForReceipt = true) }
        viewModelScope.launch { watchForReceipt() }
        return "lightning:$invoice"
    }

    /**
     * Watches for the receipt that turns the payment into a badge.
     *
     * A pull rather than a wait: the provider publishes the kind 9735 some
     * seconds after the invoice settles, and this is the same subscription the
     * rest of the app uses -- so the badge appears here and on the rider's own
     * profile at the same moment.
     */
    private suspend fun watchForReceipt() {
        val me = container.signers.activePubkey.value?.lowercase() ?: return
        runCatching {
            container.supportSync.start(container.appScope, listOf(me))
            container.supportSync.refreshOnce(listOf(me))
        }
    }

    fun refresh() {
        viewModelScope.launch { watchForReceipt() }
    }

    private fun failQuietly(message: String): String? {
        _state.update { it.copy(busy = false, message = message) }
        return null
    }

    companion object {
        /** 1k, 5k and 21k sats, as §13a's "any amount" needs somewhere to start. */
        val PRESETS: List<Long> = listOf(1_000, 5_000, 21_000)

        const val NOT_SET_UP: String = "Support isn't set up yet."

        const val OPEN_MY_SIGNET: String = "My Signet isn't answering. Open My Signet, then try again."

        fun factory(application: Application): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = SupportViewModel(application) as T
            }
    }
}
