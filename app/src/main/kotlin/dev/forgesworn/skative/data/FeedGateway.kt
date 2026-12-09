package dev.forgesworn.skative.data

import dev.forgesworn.skative.identity.LoginState
import dev.forgesworn.skative.protocol.FeedAccess
import dev.forgesworn.skative.protocol.FeedGate
import dev.forgesworn.skative.protocol.IdentityKind
import dev.forgesworn.skative.protocol.SignetDependantStatus
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf

/**
 * Everything the Everyone feed's switch depends on, in one flow (§14).
 *
 * [FeedGate] is the rule and lives in `protocol`, where it can be read and
 * tested without a phone. This is the wiring: which identity is signing, what
 * the rider set, and what the guardian last said. Keeping the two apart is
 * what lets the rule be stated once and the sources be swapped for fakes.
 *
 * The gate is a courtesy, not a lock, and it is worth saying again here
 * because this is the class a future change would be made in: a dependant who
 * wants the open feed can make a local identity in half a minute. What this
 * honours is what a guardian set inside the app that knows about it.
 *
 * The guardian's side arrives as one [SignetStatusSync.Policy], whole, so a
 * stage and an adult answer from two different moments can never be combined.
 * Only [SignetStatusSync.Policy.unmanaged] is read here, never
 * [SignetStatusSync.Policy.likelyAdult]: while
 * [SignetStatusSync.ADULT_INFERENCE_OPENS_GATES] is off (decisions v0.2 §57)
 * every gate below opens on a Signet identity only for `full-autonomy`.
 */
class FeedGateway(
    private val identityKind: Flow<IdentityKind>,
    private val userToggle: Flow<Boolean>,
    private val guardian: Flow<SignetStatusSync.Policy>,
) {

    /** The same gate from a stage and an adult answer given separately, for a test that drives each one. */
    constructor(
        identityKind: Flow<IdentityKind>,
        userToggle: Flow<Boolean>,
        dependantStage: Flow<SignetDependantStatus.Stage?>,
        unmanaged: Flow<Boolean> = flowOf(false),
    ) : this(identityKind, userToggle, policyOf(dependantStage, unmanaged))

    /** What the switch is currently set to, and why. */
    val access: Flow<FeedAccess> =
        combine(identityKind, userToggle, guardian) { kind, toggle, policy ->
            FeedGate.decide(kind, toggle, policy.stage, policy.unmanaged)
        }.distinctUntilChanged()

    /**
     * Whether a coach's contact link may be shown (§21c).
     *
     * Deliberately **not** [access]: a rider who has turned the open feed off
     * has said something about strangers' clips, not about whether they may
     * be shown a coaching website. The only thing that closes this is a
     * guardian's autonomy stage on a Signet identity, which is exactly §21c's
     * sentence -- "coach contact links are shown to a child only when the
     * guardian's autonomy stage allows".
     */
    val coachContact: Flow<Boolean> =
        combine(identityKind, guardian) { kind, policy ->
            kind != IdentityKind.SIGNET || (policy.unmanaged && policy.stage == null) ||
                SignetDependantStatus.contactAllowed(policy.stage)
        }.distinctUntilChanged()

    /**
     * Whether an answer to an event may go to the relays (§21c).
     *
     * Read by [EventsRepository], not by a screen: §21c says a child's RSVP is
     * never *published*, and says nothing about their being able to answer.
     * The row is written either way -- their diary is theirs -- and the screen
     * tells them what happened to it.
     *
     * [coachContact]'s shape, deliberately: only a guardian's autonomy stage
     * on a Signet identity closes it, and a rider who turned the open feed off
     * has said nothing about whether they are going to Saturday's jam.
     */
    val rsvpPublishing: Flow<Boolean> =
        combine(identityKind, guardian) { kind, policy ->
            kind != IdentityKind.SIGNET || (policy.unmanaged && policy.stage == null) ||
                SignetDependantStatus.rsvpAllowed(policy.stage)
        }.distinctUntilChanged()

    /**
     * Whether a clip may be shared **Public** (§4).
     *
     * Dependants need the guardian's full-autonomy stage (§4). A missing
     * record alone never opens Public, and neither does the status reader's
     * adult inference while [SignetStatusSync.ADULT_INFERENCE_OPENS_GATES] is
     * off (§57). Every new claim still starts Private.
     *
     * [rsvpPublishing]'s shape, deliberately: only a guardian's autonomy stage
     * on a Signet identity closes it, and a rider who turned the open feed off
     * has said nothing about their own clips. Private and Friends stay open --
     * a dependant keeps their scrapbook and may still send a clip to the
     * friends they scanned in person.
     */
    val publicSharing: Flow<Boolean> =
        combine(identityKind, guardian) { kind, policy ->
            kind != IdentityKind.SIGNET || (policy.unmanaged && policy.stage == null) ||
                SignetDependantStatus.publicSharingAllowed(policy.stage)
        }.distinctUntilChanged()

    companion object {
        /** A stage and an adult answer given separately, as one policy (the test constructor's). */
        private fun policyOf(
            stage: Flow<SignetDependantStatus.Stage?>,
            unmanaged: Flow<Boolean>,
        ): Flow<SignetStatusSync.Policy> =
            combine(stage, unmanaged) { s, adult -> SignetStatusSync.Policy(stage = s, unmanaged = adult) }

        /**
         * The login, as the gate's vocabulary.
         *
         * Logged in is always a Signet identity now (§45). [SignetStatusSync.Policy.unmanaged]
         * is the only adult answer a gate reads, and it is off while the inference is switched off.
         * Logged out maps to LOCAL: there is no identity
         * for a guardian to manage, and nothing gets published either way.
         */
        fun identityKind(login: LoginState): IdentityKind = when (login) {
            is LoginState.LoggedIn -> IdentityKind.SIGNET
            LoginState.LoggedOut -> IdentityKind.LOCAL
        }
    }
}
