package com.marco.mlplayer.yt.potoken

import com.marco.mlplayer.util.AppLog
import kotlinx.coroutines.runBlocking
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.services.youtube.InnertubeClientRequestInfo
import org.schabi.newpipe.extractor.services.youtube.PoTokenProvider
import org.schabi.newpipe.extractor.services.youtube.PoTokenResult as NewPipePoToken
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper

/**
 * Fornisce a NewPipeExtractor i token «proof of origin» generati da BotGuard (come in LastWave):
 * YouTube li chiede per non rispondere «conferma che non sei un bot». Solo per i client web;
 * Android e iOS non ne hanno bisogno.
 */
class SonaraPoTokenProvider : PoTokenProvider {
    @Volatile private var visitorData: String? = null

    private fun visitor(): String? {
        visitorData?.let { return it }
        return runCatching {
            YoutubeParsingHelper.getVisitorDataFromInnertube(
                InnertubeClientRequestInfo.ofWebClient(),
                NewPipe.getPreferredLocalization(),
                NewPipe.getPreferredContentCountry(),
                YoutubeParsingHelper.getYouTubeHeaders(),
                YoutubeParsingHelper.YOUTUBEI_V1_URL,
                null,
                false,
            )
        }.onFailure { AppLog.w("PoToken", "visitorData non disponibile: ${it.message}") }.getOrNull()
            ?.also { visitorData = it }
    }

    private fun mint(videoId: String): NewPipePoToken? {
        val visitor = visitor() ?: return null
        val minted = runBlocking { BotGuardTokenGenerator.mintToken(videoId, visitor) }
        if (minted == null) {
            AppLog.w("PoToken", "Token non generato per $videoId")
            return null
        }
        return NewPipePoToken(visitor, minted.playerToken, minted.sessionToken)
    }

    override fun getWebClientPoToken(videoId: String): NewPipePoToken? = mint(videoId)
    override fun getWebEmbedClientPoToken(videoId: String): NewPipePoToken? = mint(videoId)
    override fun getAndroidClientPoToken(videoId: String): NewPipePoToken? = null
    override fun getIosClientPoToken(videoId: String): NewPipePoToken? = null
}
