package com.dovimu

import com.dovimu.data.canonicalizeMediaUrl
import com.dovimu.data.extractUrl
import com.dovimu.data.facebookVideoId
import com.dovimu.data.isBrowsableUrl
import com.dovimu.data.isDownloadablePage
import com.dovimu.data.isPlaylistUrl
import com.dovimu.data.isStaleBrowserUpdate
import com.dovimu.data.looksLikeUrl
import com.dovimu.data.mediaSiteKey
import com.dovimu.data.preferredDownloadUrl
import com.dovimu.data.resolveAddress
import com.dovimu.data.sameMediaIdentity
import com.dovimu.data.sameMediaSite
import com.dovimu.data.videoIdentity
import com.dovimu.data.youtubeVideoId
import com.dovimu.data.statusLabel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FormattersTest {
    @Test
    fun extractsUrlFromShareText() {
        val raw = "Mira esto https://youtu.be/dQw4w9WgXcQ?si=abc extra"
        assertEquals("https://youtu.be/dQw4w9WgXcQ?si=abc", extractUrl(raw))
        assertTrue(looksLikeUrl(raw))
        assertFalse(looksLikeUrl("hola"))
    }

    @Test
    fun detectsPlaylist() {
        assertTrue(isPlaylistUrl("https://www.youtube.com/playlist?list=PLtest"))
        assertTrue(isPlaylistUrl("https://www.youtube.com/watch?v=x&list=PLtest"))
        assertFalse(isPlaylistUrl("https://www.youtube.com/watch?v=x"))
    }

    @Test
    fun statusInSpanish() {
        assertEquals("Guardado", statusLabel("saved"))
        assertEquals("Descargando", statusLabel("downloading"))
    }

    @Test
    fun youtubeAliasOpensOfficialSite() {
        assertEquals("https://m.youtube.com", resolveAddress("youtube"))
        assertEquals("https://m.youtube.com", resolveAddress("YouTube"))
        assertEquals("https://m.youtube.com", resolveAddress("yt"))
        assertEquals("https://www.tiktok.com", resolveAddress("tiktok"))
    }

    @Test
    fun searchGoesToOfficialYoutube() {
        val url = resolveAddress("bad bunny dtmf")
        assertTrue(url.startsWith("https://m.youtube.com/results?search_query="))
        assertTrue("bad" in url)
    }

    @Test
    fun downloadableWatchUrl() {
        assertTrue(isDownloadablePage("https://m.youtube.com/watch?v=abc"))
        assertFalse(isDownloadablePage("https://m.youtube.com/"))
    }

    @Test
    fun canonicalizesYoutubeUrls() {
        assertEquals("dQw4w9WgXcQ", youtubeVideoId("https://youtu.be/dQw4w9WgXcQ?si=abc"))
        assertEquals(
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            canonicalizeMediaUrl("https://m.youtube.com/shorts/dQw4w9WgXcQ?feature=share"),
        )
        assertEquals(
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            canonicalizeMediaUrl("https://m.youtube.com/watch?v=dQw4w9WgXcQ&pp=ygU"),
        )
        assertFalse(isBrowsableUrl("about:blank"))
        assertTrue(isBrowsableUrl("https://m.youtube.com/watch?v=dQw4w9WgXcQ"))
    }

    @Test
    fun doesNotTreatFacebookWatchAsYoutube() {
        val facebook = "https://www.facebook.com/watch/?v=29253142170"
        assertEquals(null, youtubeVideoId(facebook))
        assertEquals(facebook, canonicalizeMediaUrl(facebook))
        assertEquals("29253142170", facebookVideoId(facebook))
        assertEquals("facebook:29253142170", videoIdentity(facebook))
        assertEquals(
            "https://www.instagram.com/reel/AbCdEfGhIjk/",
            canonicalizeMediaUrl("https://www.instagram.com/reel/AbCdEfGhIjk/"),
        )
    }

    @Test
    fun distinguishesYoutubeAndFacebookSites() {
        val youtube = "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
        val facebook = "https://www.facebook.com/watch/?v=29253142170"
        assertEquals("youtube", mediaSiteKey(youtube))
        assertEquals("facebook", mediaSiteKey(facebook))
        assertEquals("facebook", mediaSiteKey("https://m.facebook.com/reel/29253142170"))
        assertFalse(sameMediaSite(youtube, facebook))
        assertTrue(sameMediaIdentity(facebook, "https://m.facebook.com/watch/?v=29253142170"))
        assertFalse(sameMediaIdentity(youtube, facebook))
    }

    @Test
    fun ignoresStaleYoutubeCallbackAfterFacebookPaste() {
        val facebook = "https://www.facebook.com/watch/?v=29253142170"
        val youtube = "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
        assertTrue(isStaleBrowserUpdate(facebook, youtube, waitingForNavigation = true))
        assertFalse(isStaleBrowserUpdate(facebook, facebook, waitingForNavigation = true))
        assertFalse(isStaleBrowserUpdate(facebook, youtube, waitingForNavigation = false))
        assertTrue(
            isStaleBrowserUpdate(
                "https://www.youtube.com/watch?v=AAAAAAAAAAA",
                youtube,
                waitingForNavigation = true,
            ),
        )
        assertFalse(
            isStaleBrowserUpdate(
                "https://m.youtube.com/results?search_query=bad+bunny",
                youtube,
                waitingForNavigation = true,
            ),
        )
    }

    @Test
    fun downloadUsesPastedFacebookWhileYoutubePageIsStale() {
        val facebook = "https://www.facebook.com/watch/?v=29253142170"
        val youtube = "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
        assertEquals(
            facebook,
            preferredDownloadUrl(
                requestedUrl = facebook,
                browserCurrentUrl = youtube,
                inspectedUrl = "",
                typedUrl = youtube,
                waitingForNavigation = true,
            ),
        )
        assertEquals(
            facebook,
            preferredDownloadUrl(
                requestedUrl = facebook,
                browserCurrentUrl = youtube,
                inspectedUrl = facebook,
                typedUrl = youtube,
                waitingForNavigation = false,
            ),
        )
        assertEquals(
            youtube,
            preferredDownloadUrl(
                requestedUrl = youtube,
                browserCurrentUrl = youtube,
                inspectedUrl = "",
                typedUrl = youtube,
                waitingForNavigation = false,
            ),
        )
    }
}
