package dev.forgesworn.skative.ui.friends

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.GameMode
import dev.forgesworn.skative.core.GameWords
import dev.forgesworn.skative.core.PickRule
import dev.forgesworn.skative.core.SessionGrouper
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.data.db.SessionAttendeeEntity
import dev.forgesworn.skative.data.db.SessionEntity
import dev.forgesworn.skative.contacts.InviteScan
import dev.forgesworn.skative.contacts.scanInvite
import dev.forgesworn.skative.social.Friend
import dev.forgesworn.skative.social.GameWithState
import dev.forgesworn.skative.social.InboxOffer
import dev.forgesworn.skative.protocol.Verdict
import dev.forgesworn.skative.social.RemoteClaim
import dev.forgesworn.skative.social.ReportItems
import dev.forgesworn.skative.ui.common.userMessage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

data class FriendsUiState(
    val friends: List<Friend> = emptyList(),
    val feed: List<RemoteClaim> = emptyList(),
    /** The report filter's verdict per feed address: a note, or a Blur the card covers. Hidden claims are not in [feed]. */
    val verdicts: Map<String, Verdict> = emptyMap(),
    val busy: Boolean = false,
    /** A refresh is running: the Refresh button shows progress and waits. */
    val refreshing: Boolean = false,
    val message: String? = null,
    val error: String? = null,
    val showingMyQr: Boolean = false,
    /** Clip offers waiting on an answer (decisions-v0.2 §15). */
    val offers: List<InboxOffer> = emptyList(),
    /** The offer being downloaded right now, and how far in. */
    val acceptingOfferId: String? = null,
    val acceptProgress: Int = 0,
    /** Games of SKATE by post, newest activity first (decisions-v0.2 §19). */
    val games: List<GameWithState> = emptyList(),
    /** This device's own pubkey, so a games row can say whose move it is. */
    val me: String = "",
    /** The friend a challenge is being written for. */
    val challenging: Friend? = null,
    val challengeTries: Int = 1,
    val challengeLiveOnly: Boolean = false,
    /** A random trick from both bags (§19a): proposed here, fixed for the game. */
    val challengeBothBags: Boolean = false,
    /** Which word chip is on (§19b): the sport's own, SKATIVE, or "Your own...". */
    val challengeWord: GameWords.Choice = GameWords.Choice.SPORT,
    /** What has been typed into "Your own...": upper case, A to Z, at most nine. */
    val challengeCustomWord: String = "",
    /** True when the last thing typed had something other than a letter in it: the hint shows. */
    val challengeCustomRefused: Boolean = false,
    /**
     * How many sessions a QR scan has marked each friend present at (§5,
     * review round 6 gap survey item 9), keyed by pubkey.
     *
     * `SessionAttendeeDao.forFriend` existed unused: [markPresentToday]
     * wrote the rows and nothing ever read them back, so a friend's own page
     * never said how many sessions the two of you actually shared.
     */
    val sessionsTogether: Map<String, Int> = emptyMap(),
)

/** The Friends tab: who you ride with, and what they have been landing. */
class FriendsViewModel(application: Application) : AndroidViewModel(application) {

    private val container = SkativeContainer.get(application)

    private val _state = MutableStateFlow(FriendsUiState())
    val state: StateFlow<FriendsUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            container.friends.observeFriends().collect { friends ->
                // §5: how many sessions a QR scan has marked each friend
                // present at. One suspend read per friend rather than a
                // reactive query per row -- the roster is small, and the
                // count only needs to be current when it is about to be shown.
                val sessionsTogether = friends.associate { friend ->
                    friend.pubkey to container.database.sessionAttendeeDao().forFriend(friend.pubkey).size
                }
                _state.update { it.copy(friends = friends, sessionsTogether = sessionsTogether) }
            }
        }
        viewModelScope.launch {
            // The report filter over the Friends feed: Hide takes a claim out, Blur keeps it with its reason.
            container.reportFilter.filter(container.feed.observeFeed()) { ReportItems.filterItem(it) }
                .collect { judged ->
                    _state.update {
                        it.copy(
                            feed = judged.map { (claim, _) -> claim },
                            verdicts = judged.associate { (claim, verdict) -> claim.address to verdict },
                        )
                    }
                }
        }
        viewModelScope.launch {
            container.offers.observeInbox().collect { offers ->
                _state.update { it.copy(offers = offers) }
            }
        }
        viewModelScope.launch {
            container.games.observeGames().collect { games ->
                _state.update { it.copy(games = games, me = container.games.me()) }
            }
        }
        refresh()
    }

    /**
     * Fetches one offer's sticker, because its row is on screen.
     *
     * The sticker is the only thing that makes an offer legible at a glance,
     * and it is encrypted like the clip, so it has to be fetched and opened
     * before it can be shown. On demand rather than for every offer as it
     * arrives: the url is a stranger's, and an offer the rider has not looked
     * at yet should not have made this phone open a socket to it. Attempted
     * once per offer per process -- a failure is silent, and a rider on no
     * signal should still see who it is from and what it says.
     */
    fun onOfferShown(offerId: String) {
        if (!stickerFetches.add(offerId)) return
        viewModelScope.launch { runCatching { container.offers.fetchSticker(offerId) } }
    }

    /** Offers whose sticker this process has already tried to fetch. */
    private val stickerFetches = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    fun showMyQr(show: Boolean) {
        _state.update { it.copy(showingMyQr = show) }
        if (!show) container.contacts.dismissInvite()
        if (show) {
            container.contacts.requestInvite()
            container.signetReconnect.nudge()
        }
    }

    fun refreshContacts() {
        container.signetReconnect.nudge()
        viewModelScope.launch { container.contacts.refresh() }
    }

    /** Pulls the feed once and re-opens the subscriptions with the new friend set. */
    fun refresh() {
        if (_state.value.refreshing) return
        _state.update { it.copy(busy = true, refreshing = true) }
        viewModelScope.launch {
            runCatching {
                container.contacts.refresh()
                container.relayPool.awaitReady(5_000)
                container.feed.start(container.appScope)
                container.feed.refreshOnce()
            }.onFailure { failure -> _state.update { it.copy(error = failure.userMessage(getApplication<Application>(), R.string.friends_refresh_failed)) } }
            _state.update { it.copy(busy = false, refreshing = false) }
        }
    }

    /**
     * Signet performs the exchange; QUEUED never adds a friend locally.
     * [onQueued] runs once My Signet holds the invite. A refusal shows its
     * reason and returns false, and My Signet is not opened.
     */
    fun addFromQrText(text: String, onQueued: () -> Unit = {}): Boolean {
        val scan = scanInvite(
            text, System.currentTimeMillis() / 1000,
            container.signers.activePubkey.value, container.contacts.current(),
        )
        when (scan) {
            is InviteScan.Refuse -> {
                _state.update { it.copy(error = scan.message) }
                return false
            }
            is InviteScan.Forward -> {
                container.contacts.receiveInvite(scan.invite, onQueued)
                container.signetReconnect.nudge()
                return true
            }
        }
    }

    /**
     * "They're here with me": records the friend on today's session, creating
     * one if the rider has not filmed anything yet today.
     *
     * On the container's scope for the same reason [remove] is: the dialog
     * that offers this closes the scan screen in the same tap, and a write
     * cancelled by that teardown loses the session everybody was standing in.
     */
    fun markPresentToday(pubkey: String) {
        container.appScope.launch {
            val now = System.currentTimeMillis()
            val date = SessionGrouper.localDate(now)
            val existing = container.database.sessionDao().onDate(date)
            val sessionId = existing.firstOrNull()?.id ?: UUID.randomUUID().toString().also { id ->
                container.database.sessionDao().upsert(
                    SessionEntity(id = id, date = date, spotId = null, spotName = null, createdAt = now),
                )
            }
            container.database.sessionAttendeeDao()
                .upsert(SessionAttendeeEntity(sessionId = sessionId, pubkey = pubkey, addedAt = now))
            _state.update { it.copy(message = "Marked as here with you today.") }
        }
    }

    // ---- clip offers (decisions-v0.2 §15) ---------------------------------

    /**
     * Takes a clip somebody filmed of this rider.
     *
     * The download and decrypt happen here rather than in the outbox because
     * the rider is looking at it: they tapped Accept and are owed a progress
     * bar, not a queue entry. Only the acknowledgement that goes back to the
     * filmer is queued.
     */
    fun acceptOffer(offerId: String) {
        if (_state.value.acceptingOfferId != null) return
        _state.update { it.copy(acceptingOfferId = offerId, acceptProgress = 0, error = null) }
        viewModelScope.launch {
            runCatching {
                container.offers.accept(offerId) { percent ->
                    _state.update { it.copy(acceptProgress = percent) }
                }
            }.onSuccess {
                container.outbox.kick()
                _state.update {
                    it.copy(acceptingOfferId = null, acceptProgress = 0, message = "Saved to your bag.")
                }
            }.onFailure { failure ->
                _state.update { it.copy(acceptingOfferId = null, acceptProgress = 0, error = failure.userMessage(getApplication<Application>(), R.string.offer_accept_failed)) }
            }
        }
    }

    // ---- the game of SKATE by post (decisions-v0.2 §19) -------------------

    /** Opens the challenge sheet for one friend, or closes it. */
    fun challenge(friend: Friend?) =
        _state.update { 
            it.copy(
                challenging = friend,
                challengeTries = 1,
                challengeLiveOnly = false,
                challengeBothBags = false,
                challengeWord = GameWords.Choice.SPORT,
                challengeCustomWord = "",
                challengeCustomRefused = false,
            )
        }

    fun onChallengeTriesChanged(tries: Int) = _state.update { it.copy(challengeTries = tries) }

    fun onChallengeLiveOnlyChanged(liveOnly: Boolean) = _state.update { it.copy(challengeLiveOnly = liveOnly) }

    fun onChallengeBothBagsChanged(bothBags: Boolean) = _state.update { it.copy(challengeBothBags = bothBags) }

    fun onChallengeWordChanged(choice: GameWords.Choice) = _state.update { it.copy(challengeWord = choice) }

    /** Letters only, upper case, nine at most; anything else is dropped and the hint shows (§19b). */
    fun onChallengeCustomWordChanged(raw: String) = _state.update {
        val typed = GameWords.filterTyped(raw)
        it.copy(challengeCustomWord = typed.text, challengeCustomRefused = typed.refused)
    }

    /**
     * Sends the challenge.
     *
     * The sport is the one the dialog shows selected, and the word is the chip
     * that is on (§19b): the sport's own unless the rider chose another.
     */
    fun sendChallenge(sport: Sport) {
        val friend = _state.value.challenging ?: return
        val tries = _state.value.challengeTries
        val liveOnly = _state.value.challengeLiveOnly
        val bothBags = _state.value.challengeBothBags
        // Null only for an own word that is not yet three letters; the dialog
        // keeps Send off then, so this is a guard and not a path.
        val word = GameWords.resolve(_state.value.challengeWord, _state.value.challengeCustomWord, sport) ?: return
        _state.update { it.copy(challenging = null, busy = true) }
        viewModelScope.launch {
            runCatching {
                container.games.startGame(
                    opponentPubkey = friend.pubkey,
                    sport = sport,
                    letters = word,
                    tries = tries,
                    mode = if (liveOnly) GameMode.LIVE else GameMode.ANY,
                    pick = if (bothBags) PickRule.BOTH_BAGS else PickRule.SETTERS_CHOICE,
                )
            }.onSuccess {
                container.outbox.kick()
                _state.update { it.copy(busy = false, message = "Challenge sent to ${friend.displayName}.") }
            }.onFailure { failure ->
                _state.update { it.copy(busy = false, error = failure.userMessage(getApplication<Application>(), R.string.challenge_failed)) }
            }
        }
    }

    /** Says no, to this phone only: §15 sends the filmer nothing at all. */
    fun declineOffer(offerId: String) {
        viewModelScope.launch {
            container.offers.decline(offerId)
            _state.update { it.copy(message = "Declined. Nothing was sent.") }
        }
    }

    /**
     * Removes a friend.
     *
     * On the container's scope, not this view model's: the screen that calls
     * this navigates back in the same breath, which used to cancel the write
     * before the DAO ever saw it -- the friend was "removed" on screen and
     * still there when the rider came back.
     */
    fun remove(pubkey: String) {
        container.appScope.launch {
            runCatching { container.friends.remove(pubkey) }
                .onSuccess { _state.update { it.copy(message = "Removed.") } }
                .onFailure { failure -> _state.update { it.copy(error = failure.userMessage(getApplication<Application>(), R.string.friend_remove_failed)) } }
        }
    }

    /**
     * Sets the rider's own local label for a friend, or clears it back to
     * their self-reported name when [name] is blank (§35 session 3, "Rename
     * friends"). Local only -- see [dev.forgesworn.skative.social.Friend.localName].
     *
     * On the container's scope, same reasoning as [remove]: the dialog that
     * calls this dismisses itself in the same breath.
     */
    fun rename(pubkey: String, name: String) {
        container.appScope.launch {
            runCatching { container.friends.rename(pubkey, name) }
                .onFailure { failure -> _state.update { it.copy(error = failure.userMessage(getApplication<Application>(), R.string.friend_rename_failed)) } }
        }
    }

    fun dismissMessage() = _state.update { it.copy(message = null, error = null) }

    companion object {
        fun factory(application: Application): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = FriendsViewModel(application) as T
        }
    }
}
