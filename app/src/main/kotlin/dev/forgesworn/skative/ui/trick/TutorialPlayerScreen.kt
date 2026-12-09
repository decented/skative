@file:OptIn(ExperimentalMaterial3Api::class)

package dev.forgesworn.skative.ui.trick

import android.annotation.SuppressLint
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.CleanResult
import dev.forgesworn.skative.core.PlayerError
import dev.forgesworn.skative.core.PlayerNavigation
import dev.forgesworn.skative.core.TutorialPlayback
import dev.forgesworn.skative.core.YouTubeLinks

/**
 * The in-app tutorial player (§32c): a full-screen WebView on a small page of
 * ours that creates the YouTube IFrame player on `youtube-nocookie.com`.
 *
 * The WebView is locked down. JavaScript is on here and nowhere else in the
 * app, no JavaScript interface is exposed, file and content access are off,
 * mixed content is refused, and it cannot navigate away from the player: a
 * YouTube link goes out to YouTube and anything else is dropped. When the
 * player says embedding is off (errors 101 and 150), or fails to load, the
 * rider is told why and the video opens in YouTube instead.
 *
 * The page is served under an origin of ours ([TutorialPlayback.PAGE_ORIGIN]),
 * so YouTube's frame is cross-origin to it and a third party, and WebView's
 * own third-party-cookie blocking applies (it is also asked for outright).
 * Whatever the player stored is wiped when it closes: this is the app's only
 * WebView, so nothing else is touched. Subframe loads (the player's own frame
 * and what it fetches) are not held, because they are YouTube's business and
 * cannot reach the app: no JavaScript interface exists to call. If the
 * renderer dies the app does not, and the video opens out instead.
 *
 * The URL arrives in a route argument and is cleaned again here.
 */
@Composable
fun TutorialPlayerScreen(url: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val link = remember(url) { YouTubeLinks.clean(url) as? CleanResult.Ok }
    var failure by remember(url) { mutableStateOf<PlayerError?>(null) }
    var openedOut by remember(url) { mutableStateOf(false) }

    // Anything that cannot be played in here is opened out, once, with the reason on screen.
    LaunchedEffect(failure, link) {
        if (!openedOut && (failure != null || link == null)) {
            openedOut = true
            if (link != null) openTutorialInYouTube(context, link.url)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.tutorial_player_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
                    }
                },
            )
        },
    ) { padding ->
        val problem = failure
        if (link == null || problem != null) {
            Column(
                modifier = Modifier.fillMaxSize().padding(padding).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                horizontalAlignment = Alignment.Start,
            ) {
                Text(
                    text = problem?.reason ?: stringResource(R.string.tutorial_cannot_open),
                    style = MaterialTheme.typography.bodyLarge,
                )
                if (link != null) {
                    Button(onClick = { openTutorialInYouTube(context, link.url) }) {
                        Text(stringResource(R.string.tutorial_open_in_youtube))
                    }
                }
            }
        } else {
            PlayerWebView(
                link = link,
                onFailed = { failure = it },
                onOpenOut = { out -> openTutorialInYouTube(context, out) },
                modifier = Modifier.fillMaxSize().padding(padding),
            )
        }
    }
}

// The player cannot run without JavaScript, and this is the only WebView in the app: no JavaScript
// interface is added, the page is ours, and every address it may touch is held by TutorialPlayback.
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun PlayerWebView(
    link: CleanResult.Ok,
    onFailed: (PlayerError) -> Unit,
    onOpenOut: (String) -> Unit,
    modifier: Modifier,
) {
    val holder = remember { arrayOfNulls<WebView>(1) }

    DisposableEffect(Unit) {
        onDispose {
            holder[0]?.apply {
                stopLoading()
                clearCache(true)
                clearHistory()
                destroy()
            }
            holder[0] = null
            forgetWhatThePlayerStored()
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { context ->
            WebView(context).apply {
                layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                setBackgroundColor(android.graphics.Color.BLACK)
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    allowFileAccess = false
                    allowContentAccess = false
                    @Suppress("DEPRECATION")
                    allowFileAccessFromFileURLs = false
                    @Suppress("DEPRECATION")
                    allowUniversalAccessFromFileURLs = false
                    setSupportMultipleWindows(false)
                    setGeolocationEnabled(false)
                    mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    mediaPlaybackRequiresUserGesture = true
                    cacheMode = WebSettings.LOAD_DEFAULT
                }
                // The default, said out loud: the player's frame is a third party and gets no cookies.
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
                webChromeClient = object : WebChromeClient() {
                    // The page puts "skative-error:<code>" in its title when the player says it cannot play.
                    override fun onReceivedTitle(view: WebView?, title: String?) {
                        TutorialPlayback.errorFromTitle(title)?.let(onFailed)
                    }
                }
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                        // Only the top-level page is held here; the player's own frame is its business.
                        if (!request.isForMainFrame) return false
                        when (val next = TutorialPlayback.navigation(request.url.toString())) {
                            PlayerNavigation.Allow -> return false
                            PlayerNavigation.Block -> Unit
                            is PlayerNavigation.OpenOut -> onOpenOut(next.url)
                        }
                        return true
                    }

                    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                        if (request.isForMainFrame) onFailed(TutorialPlayback.errorFromTitle("skative-error:load")!!)
                    }

                    // The renderer was killed or crashed (the player is heavy and memory is tight). Returning false
                    // would take the whole app with it. Say so, let the screen close this view, and open out.
                    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                        onFailed(TutorialPlayback.errorFromTitle("skative-error:render")!!)
                        return true
                    }
                }
                // The page is ours, served under an origin that names the app, so the embed gets a real https
                // origin and referrer to check but is not same-origin with it.
                loadDataWithBaseURL(TutorialPlayback.PAGE_ORIGIN + "/", TutorialPlayback.playerPage(link), "text/html", "UTF-8", null)
                holder[0] = this
            }
        },
    )
}

/**
 * Clears what the player left behind: DOM storage, IndexedDB, cookies and the
 * cache. The player screen is the only place a WebView exists in the app, so
 * wiping the WebView's process-wide stores affects nothing else.
 */
private fun forgetWhatThePlayerStored() {
    WebStorage.getInstance().deleteAllData()
    CookieManager.getInstance().apply {
        removeAllCookies(null)
        flush()
    }
}
