package dev.forgesworn.skative.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.forgesworn.skative.data.riderPreferencesDataStore
import dev.forgesworn.skative.net.LnurlClient
import dev.forgesworn.skative.protocol.LnurlPay
import dev.forgesworn.skative.protocol.SkativeProject
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val Context.supportDataStore by riderPreferencesDataStore(name = "skative_support")

/**
 * The Lightning provider key that witnesses payments to the project (§13a).
 *
 * §13a is explicit that the provider is the owner's choice and that Skative
 * does not depend on which one it is -- so unlike the project key and the
 * release key, this one cannot be compiled in. It is declared by the project's
 * own LNURL-pay endpoint as `nostrPubkey`, which is the only place that can
 * name it without inventing a second pinned key.
 *
 * Cached rather than fetched per receipt, because a sync verifies dozens of
 * them and the answer changes about as often as the owner changes provider.
 * Keyed by the Lightning address, so changing that address is what invalidates
 * it -- a stale key from an old provider must not keep granting badges.
 *
 * Every failure is silence. §13's "no advertising" cuts both ways: a build
 * that cannot reach the provider shows no badges from receipts and says
 * nothing about it, rather than nagging.
 */
class SupportPreferences(
    private val context: Context,
    private val lnurl: LnurlClient,
    private val address: String = SkativeProject.LIGHTNING_ADDRESS,
    private val now: () -> Long = System::currentTimeMillis,
) {

    private object Keys {
        val PROVIDER_PUBKEY = stringPreferencesKey("support_provider_pubkey")
        val PROVIDER_ADDRESS = stringPreferencesKey("support_provider_address")
        val FETCHED_AT = longPreferencesKey("support_provider_fetched_at")
    }

    private val lock = Mutex()

    /**
     * The provider key, fetching it if this device has not got a current one.
     *
     * Returns null when the round trip fails or the provider declares no
     * `nostrPubkey` -- which is itself an answer: a provider that will not say
     * which key it signs receipts with cannot have its receipts believed.
     */
    suspend fun providerPubkey(): String? {
        if (!SkativeProject.isConfigured) return null
        cached()?.let { return it }
        return lock.withLock {
            // Re-read under the lock: two syncs starting together should make
            // one round trip, not two.
            cached() ?: fetch()
        }
    }

    private suspend fun cached(): String? {
        val prefs = context.supportDataStore.data.first()
        if (prefs[Keys.PROVIDER_ADDRESS] != address) return null
        val fetchedAt = prefs[Keys.FETCHED_AT] ?: return null
        if (now() - fetchedAt > TTL_MS) return null
        return prefs[Keys.PROVIDER_PUBKEY]?.takeIf { it.isNotBlank() }
    }

    private suspend fun fetch(): String? {
        val payUrl = LnurlPay.payUrl(address) ?: return null
        val params = LnurlPay.parseParams(lnurl.get(payUrl)) ?: return null
        val key = params.nostrPubkey?.takeIf { params.allowsNostr }
        // The negative answer is cached too, or a phone with no signal would
        // ask on every single receipt.
        context.supportDataStore.edit { prefs ->
            prefs[Keys.PROVIDER_ADDRESS] = address
            prefs[Keys.FETCHED_AT] = now()
            key?.let { prefs[Keys.PROVIDER_PUBKEY] = it } ?: prefs.remove(Keys.PROVIDER_PUBKEY)
        }
        return key
    }

    private companion object {
        /**
         * A day. A provider's signing key is not a thing that moves often, and
         * a build that never re-asked would keep a rotated key forever.
         */
        const val TTL_MS: Long = 24L * 60 * 60 * 1000
    }
}
