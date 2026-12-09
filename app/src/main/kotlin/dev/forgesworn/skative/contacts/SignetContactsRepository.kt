package dev.forgesworn.skative.contacts

import dev.forgesworn.signet.contacts.AppInviteClient
import dev.forgesworn.signet.contacts.RelayIo
import dev.forgesworn.signet.contacts.SignetContactsClient
import dev.forgesworn.signet.contacts.wire.AppInviteMode
import dev.forgesworn.signet.contacts.wire.AppInviteStatus
import dev.forgesworn.signet.contacts.wire.Capability
import dev.forgesworn.signet.contacts.wire.ContactInvite
import dev.forgesworn.signet.contacts.wire.DirectoryKind
import dev.forgesworn.signet.contacts.wire.PairingCodeInput
import dev.forgesworn.signet.contacts.wire.PairingV2
import dev.forgesworn.signet.contacts.wire.formatPairingCode
import dev.forgesworn.signet.contacts.wire.pairingCode
import dev.forgesworn.signet.contacts.wire.randomHex
import dev.forgesworn.skative.identity.NotLoggedIn
import dev.forgesworn.skative.identity.SignerProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** A thin consumer: Signet owns contact changes, invites and the spoken-word exchange. */
internal class SignetContactsRepository(
    private val signers: SignerProvider,
    private val cache: ContactsCache,
    private val relay: RelayIo,
    private val scope: CoroutineScope,
    /** Asks the remembered Signet pairing to try again (the app's reconnect nudge). */
    private val reconnectSignet: () -> Unit = {},
    /** How long an operation waits for a quiet My Signet to come back before giving up on it. */
    private val signetWaitMs: Long = SIGNET_WAIT_MS,
    private val elapsedMs: () -> Long,
) : ContactsDirectory {
    private val _state = MutableStateFlow(restore(signers.activePubkey.value))
    override val state: StateFlow<ContactsDirectoryState> = _state.asStateFlow()
    /**
     * Held only to read state and to commit it, never across a call to My
     * Signet or a relay. It used to be held for a whole operation, and a
     * patient decrypt waits up to [signetWaitMs] for My Signet: every other
     * contacts read and refresh sat behind it.
     */
    private val mutex = Mutex()

    /**
     * Moves, under [mutex], when what a commit was computed against goes
     * away: a different login, or a new approval. A refresh that started
     * before either drops its result rather than write it over the new one.
     */
    private var generation = 0L

    /** One refresh at a time: they share the SDK's saved state for the grant. */
    private val refreshMutex = Mutex()
    private val operationLock = Any()
    private var operation: Job? = null

    override fun current(): ContactsDirectoryState {
        val owner = signers.activePubkey.value
        return _state.value.takeIf { it.owner == owner } ?: ContactsDirectoryState(owner = owner, blocksAvailable = false)
    }

    fun start() {
        scope.launch {
            combine(signers.activePubkey, signers.signetReachable) { owner, ready -> owner to ready }
                .distinctUntilChanged().collectLatest { (owner, ready) ->
                    if (_state.value.owner != owner) {
                        synchronized(operationLock) { operation?.cancel(); operation = null }
                        mutex.withLock { generation += 1; _state.value = restore(owner) }
                    }
                    if (owner != null && ready) refresh()
                }
        }
    }

    override suspend fun refreshForSharing(): ContactsDirectoryState {
        refresh()
        return current()
    }

    private fun restore(owner: String?): ContactsDirectoryState {
        if (owner == null) return ContactsDirectoryState()
        return try {
            val pairing = cache.read(owner, "pairing")?.let { PairingV2.fromJson(it) ?: error("Unreadable approval") }
            check(pairing != null || cache.read(owner, "snapshot") == null)
            val saved = pairing?.let { cache.restore(owner, it) } ?: dev.forgesworn.signet.contacts.wire.emptyContactsState()
            val labels = saved.projection?.contacts.orEmpty().flatMap { it.identities.orEmpty() }
                .mapNotNull { identity -> cache.read(owner, "label:" + identity.pubkey)?.let { identity.pubkey to it } }.toMap()
            ContactsDirectoryState(
                owner = owner, pairing = pairing, contacts = saved, localLabels = labels,
                blocksAvailable = pairing == null || hasCompleteBlocks(saved),
                pairingCode = cache.read(owner, "pairing-code"),
            )
        } catch (_: Exception) {
            ContactsDirectoryState(owner = owner, blocksAvailable = false, error = "Couldn't read saved contacts. Reconnect them in My Signet.")
        }
    }

    private fun apply(owner: String, change: (ContactsDirectoryState) -> ContactsDirectoryState) {
        if (signers.activePubkey.value != owner) return
        _state.update { old ->
            if (old.owner != owner) old else change(old)
        }
    }

    /**
     * [patient] is for the one-shot operations the rider is waiting on (a
     * pairing answer is decrypted once and never again). A refresh is not:
     * the next one tries again anyway, and a wait there would hold up every
     * refresh behind it.
     */
    private fun contactsSigner(owner: String, patient: Boolean = true) =
        if (!patient) Nip46ContactsSigner(signers, owner) else Nip46ContactsSigner(signers, owner) {
            reconnectSignet()
            withTimeoutOrNull(signetWaitMs) { signers.signetReachable.first { it } } != null
        }

    private fun client(owner: String, patient: Boolean = true) = SignetContactsClient(
        contactsSigner(owner, patient), relay, cache.storage(owner),
        elapsedMs = elapsedMs,
    )

    private fun launchOperation(block: suspend (String) -> Unit) {
        val owner = signers.requirePubkey()
        synchronized(operationLock) {
            if (operation?.isActive == true) return
            operation = scope.launch {
                apply(owner) { it.copy(busy = true, error = null, message = null) }
                try {
                    // Not under [mutex]: an operation waits on My Signet for
                    // minutes. It is single-flight already ([operation]), and
                    // takes the lock itself for the moment it commits.
                    if (signers.activePubkey.value != owner) throw NotLoggedIn()
                    block(owner)
                } catch (silent: TimeoutCancellationException) {
                    // waitForSigner gave up. A TimeoutCancellationException is a
                    // CancellationException, so this used to end the operation
                    // with no word at all.
                    apply(owner) { it.copy(error = SIGNET_SILENT) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    runCatching { android.util.Log.w("SignetContacts", "contacts operation failed: ${failure.javaClass.simpleName}") }
                    apply(owner) { it.copy(error = (failure as? ContactsNotAllowed)?.message ?: "My Signet hasn't answered yet. Open it, then try again.") }
                } finally {
                    apply(owner) { it.copy(busy = false) }
                }
            }
        }
    }

    fun beginPairing(rendezvousRelay: String) = launchOperation { owner ->
        val sdk = client(owner)
        try {
            val challenge = randomHex(16)
            val uri = sdk.buildPairingUri("Skative", REQUESTED, DirectoryKind.OWNER, rendezvousRelay, now(), challenge)
            val link = "https://mysignet.app/pair?" + uri.substringAfter('?')
            apply(owner) { it.copy(pairingLink = link, pairingCode = null) }
            // Stored acknowledgements survive the trip to Signet while the signing session wakes.
            waitForSigner(owner, 180_000)
            val pairing = sdk.awaitPairingAck(
                challenge, listOf(rendezvousRelay), timeoutMs = 180_000,
                requestedCapabilities = REQUESTED,
            ) ?: error("No contacts approval")
            runCatching { android.util.Log.i("SignetContacts", "contacts approval granted ${pairing.grantedCapabilities.map { it.wire }}") }
            // Directory and tier consent are required for the Friends defaults.
            // My Signet ticks only the first box by default, so an approval
            // left as it came is short of these: say which, rather than
            // "hasn't answered", which sent the rider looking for the wrong fault.
            val missing = REQUIRED.filter { it !in pairing.grantedCapabilities }
            if (missing.isNotEmpty()) throw ContactsNotAllowed(missing)
            val code = formatPairingCode(pairingCode(PairingCodeInput(owner, challenge, pairing.grantId, pairing.railPubkey)))
            mutex.withLock {
                if (signers.activePubkey.value != owner) throw NotLoggedIn()
                val seed = dev.forgesworn.signet.contacts.wire.ContactsState(
                    pairing.grantId, null, 0, current().contacts.blockedPubkeys, false,
                )
                cache.write(owner, "snapshot", seed.toJson().stringify())
                cache.write(owner, "signet-contacts:state:" + pairing.grantId, seed.toJson().stringify())
                // Write the new approval last. An interrupted save fails closed on a grant mismatch.
                cache.write(owner, "pairing-code", code)
                cache.write(owner, "pairing", pairing.toJson().stringify())
                // A refresh still out on the old approval must not land on this one.
                generation += 1
                apply(owner) {
                    // Blocks survive a new grant as well as revocation/expiry.
                    it.copy(pairing = pairing, contacts = seed, blocksAvailable = false, pairingCode = code, pairingLink = null,
                        message = "Type the code into My Signet, then tap I've entered it.")
                }
            }
        } finally { sdk.close() }
    }

    /** The rider has typed the code into My Signet: stop showing it, and load the contacts. */
    suspend fun confirmCodeEntered() {
        val owner = signers.activePubkey.value ?: return
        cache.write(owner, "pairing-code", null)
        apply(owner) { it.copy(pairingCode = null, message = null) }
        refresh()
    }

    fun cancelPairing() {
        synchronized(operationLock) { operation?.cancel(); operation = null }
        val owner = signers.activePubkey.value ?: return
        apply(owner) { it.copy(pairingLink = null, busy = false) }
    }

    suspend fun refresh() {
        val owner = signers.activePubkey.value ?: return
        refreshMutex.withLock {
            // What this refresh is for, read under the lock and then let go
            // of: the fetch below can wait out a My Signet timeout.
            val (started, pairing, seed) = mutex.withLock {
                if (signers.activePubkey.value != owner) return
                val pairing = current().pairing ?: return
                // One validated snapshot is authoritative; preserve its block set and frontier.
                val seed = current().contacts.let { if (it.grantId == pairing.grantId) it else
                    dev.forgesworn.signet.contacts.wire.ContactsState(pairing.grantId, null, 0, it.blockedPubkeys, false) }
                Triple(generation, pairing, seed)
            }
            val sdk = client(owner, patient = false)
            try {
                cache.write(owner, "signet-contacts:state:" + pairing.grantId, seed.toJson().stringify())
                sdk.load(pairing.grantId)
                val projection = sdk.fetchProjection(pairing) ?: return
                mutex.withLock {
                    // A new login or a new approval since this started: its
                    // answer is about something that is no longer here.
                    if (generation != started || signers.activePubkey.value != owner) return
                    val loaded = preserveBlockFloor(current().contacts, sdk.getState())
                    cache.write(owner, "snapshot", loaded.toJson().stringify())
                    // The code stays until the rider says it is typed in
                    // ([confirmCodeEntered]). My Signet 0.14.0 publishes the first
                    // projection before it asks for the code, so clearing it
                    // here on the resume-refresh took it off the screen before
                    // anyone could read it.
                    apply(owner) {
                        it.copy(contacts = loaded,
                            blocksAvailable = hasCompleteBlocks(loaded), error = null,
                            message = if (projection.revoked) "Contacts access was stopped in My Signet." else null)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                mutex.withLock {
                    if (generation == started) {
                        apply(owner) { it.copy(error = "Couldn't refresh contacts. Your saved contacts are still here.") }
                    }
                }
            } finally { sdk.close() }
        }
    }

    private suspend fun waitForSigner(owner: String, timeoutMs: Long = 45_000) {
        withTimeout(timeoutMs) { signers.signetReachable.first { it } }
        if (signers.activePubkey.value != owner) throw NotLoggedIn()
    }

    fun requestInvite() {
        dismissInvite()
        launchOperation { owner ->
            check(!current().contacts.revoked)
            val pairing = current().pairing ?: error("Connect contacts first")
            apply(owner) { it.copy(inviteLink = null) }
            waitForSigner(owner)
            val reply = AppInviteClient(contactsSigner(owner), relay, elapsedMs = elapsedMs)
                .requestInvite(pairing, AppInviteMode.SINGLE_USE, timeoutMs = 90_000) ?: error("No invite answer")
            require(reply.status == AppInviteStatus.ISSUED)
            val invite = reply.invite ?: error("No invite")
            require(invite.recipient == owner) { "Choose the identity logged into Skative" }
            val link = contactInviteLink(invite)
            apply(owner) { it.copy(inviteLink = link, message = "Invite ready. Compare the three words in My Signet.") }
        }
    }

    /**
     * Hands a scanned invite to My Signet over the approved grant.
     * [onQueued] runs once My Signet has the invite and not before, so a
     * caller that opens My Signet "to finish" does so only when there is
     * something there to finish.
     */
    fun receiveInvite(invite: ContactInvite, onQueued: () -> Unit = {}) = launchOperation { owner ->
        require(invite.recipient != owner)
        check(!current().contacts.revoked)
        val pairing = current().pairing ?: error("Connect contacts first")
        waitForSigner(owner)
        val reply = AppInviteClient(contactsSigner(owner), relay, elapsedMs = elapsedMs)
            .handOverInvite(pairing, invite, timeoutMs = 90_000) ?: error("No invite answer")
        require(reply.status == AppInviteStatus.QUEUED)
        // Queue acknowledgement is NOT a friendship or word verification.
        apply(owner) { it.copy(message = "Open My Signet to finish and compare the three words.") }
        onQueued()
    }

    override fun renameLocal(pubkey: String, label: String) {
        val owner = signers.requirePubkey()
        cache.write(owner, "label:" + pubkey, label.trim().takeIf { it.isNotEmpty() })
        apply(owner) { it.copy(localLabels = it.localLabels + (pubkey to label.trim())) }
    }

    fun dismissInvite() {
        val owner = signers.activePubkey.value ?: return
        apply(owner) { it.copy(inviteLink = null) }
    }

    fun dismissMessage() {
        val owner = signers.activePubkey.value ?: return
        apply(owner) { it.copy(error = null, message = null) }
    }

    companion object {
        /** Without these the Friends list cannot be built; the invite grants are optional. */
        val REQUIRED = listOf(Capability.READ_DIRECTORY, Capability.READ_TIER, Capability.BLOCKS_READ)
        const val SIGNET_WAIT_MS: Long = 60_000
        const val SIGNET_SILENT: String =
            "My Signet isn't answering Skative. Unlock it and turn on Bunker serving (Always on), then try again."
        val REQUESTED = listOf(Capability.READ_DIRECTORY, Capability.READ_TIER, Capability.BLOCKS_READ,
            Capability.INVITES_CREATE, Capability.INVITES_RECEIVE)
        private fun now() = System.currentTimeMillis() / 1000
    }
}

/** My Signet approved contacts without something the Friends list needs. */
internal class ContactsNotAllowed(missing: List<Capability>) : Exception(
    "My Signet didn't allow " + missing.joinToString(", ") { describe(it) } +
        ". Connect again and tick names, Kin/Kith labels and blocks.",
)

private fun describe(capability: Capability): String = when (capability) {
    Capability.READ_DIRECTORY -> "contact names"
    Capability.READ_TIER -> "Kin/Kith labels"
    Capability.BLOCKS_READ -> "blocks"
    else -> capability.wire
}
