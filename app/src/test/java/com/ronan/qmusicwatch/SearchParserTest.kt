package com.ronan.qmusicwatch

import com.ronan.qmusicwatch.network.parseSearchTrack
import com.ronan.qmusicwatch.network.isUsableQqSongMid
import com.ronan.qmusicwatch.network.QqBusinessException
import com.ronan.qmusicwatch.network.QqResponseException
import com.ronan.qmusicwatch.network.QqSearchKind
import com.ronan.qmusicwatch.network.parseQqSearchCollection
import com.ronan.qmusicwatch.network.parseQqSearchPage
import com.ronan.qmusicwatch.network.normalizeHttpsUrl
import com.ronan.qmusicwatch.network.qqStreamFileName
import com.ronan.qmusicwatch.network.inferQqStreamQuality
import com.ronan.qmusicwatch.network.higherQualityStream
import com.ronan.qmusicwatch.model.QUALITY_HI_RES
import com.ronan.qmusicwatch.model.QUALITY_HQ
import com.ronan.qmusicwatch.model.QUALITY_SQ
import com.ronan.qmusicwatch.model.QUALITY_STANDARD
import com.ronan.qmusicwatch.model.QUALITY_LOW_BITRATE
import com.ronan.qmusicwatch.model.QUALITY_UNVERIFIED
import com.ronan.qmusicwatch.model.StreamData
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class SearchParserTest {
    private fun json(value: String) = Json.parseToJsonElement(value).jsonObject

    @Test fun paginationUsesRawPageSizeInsteadOfSuccessfullyParsedCount() {
        fun page(count: Int) = parseQqSearchPage(
            json("""{"body":{"item_song":[${List(count) { "{}" }.joinToString(",")}]},"meta":{"sum":40,"perpage":20}}"""),
            QqSearchKind.Track, 2,
        )
        assertEquals("3", page(19).nextCursor)
        assertEquals(null, page(20).nextCursor)
    }

    @Test fun liteSearchUsesOnlyTheRequestedBucketAndServerNextPage() {
        for (kind in QqSearchKind.entries) {
            val page = parseQqSearchPage(json("""{"body":{"${kind.modernKey}":[{}]},"meta":{"nextpage":4,"sum":1}}"""),
                kind, 1)
            assertEquals(1, page.items.size)
            assertEquals("4", page.nextCursor)
        }
    }

    @Test fun missingOrRejectedResultsAreNotAnExplicitEmptyPage() {
        fun parse(body: String) = parseQqSearchPage(json(body), QqSearchKind.Playlist, 1)
        assertEquals(null, parse("""{"body":{"item_songlist":[]},"meta":{"nextpage":-1}}""").nextCursor)
        assertThrows(QqResponseException::class.java) { parse("""{"body":{"item_song":[]},"meta":{"nextpage":-1}}""") }
        assertThrows(QqResponseException::class.java) { parse("""{"body":{"item_songlist":{}},"meta":{"nextpage":-1}}""") }
        assertThrows(QqBusinessException::class.java) { parse("""{"code":2001,"body":{"item_songlist":[]}}""") }
        assertThrows(QqResponseException::class.java) { parse("""{"body":{"item_songlist":[]},"meta":{"nextpage":2}}""") }
    }

    @Test fun missingOrStaleMetadataDoesNotDiscardUsableHits() {
        val results = List(20) { "{}" }.joinToString(",")
        fun page(raw: String) = parseQqSearchPage(json(raw), QqSearchKind.Track, 1)
        assertEquals("2", page("""{"body":{"item_song":[$results]}}""").nextCursor)
        assertEquals("2", page("""{"body":{"item_song":null,"song":{"list":[{}],"totalnum":2}},"meta":{"nextpage":1}}""").nextCursor)
        assertEquals(1, page("""{"body":{"item_song":[{}]},"meta":{"nextpage":null}}""").items.size)
        assertNull(page("""{"body":{"item_song":[{}]}}""").nextCursor)
    }

    @Test fun legacyTotalCanContinueAShortPageAndModernMetadataCanEndAFullPage() {
        val nested = parseQqSearchPage(json("""{"body":{"album":{"list":[{}],"totalnum":90}}}"""), QqSearchKind.Album, 2)
        assertEquals("3", nested.nextCursor)
        val lite = parseQqSearchPage(json("""{"body":{"item_album":[${List(20) { "{}" }.joinToString(",")}]},"meta":{"nextpage":-1,"sum":200}}"""),
            QqSearchKind.Album, 1)
        assertEquals(null, lite.nextCursor)
    }

    @Test fun collectionResultsKeepTheCorrectIdentifierAndUnknownCount() {
        assertEquals("artist-mid", parseQqSearchCollection(QqSearchKind.Artist,
            json("""{"singerMid":"artist-mid","singerName":"Singer","id":42}"""))?.id)
        assertEquals(-1, parseQqSearchCollection(QqSearchKind.Album, json("""{"mid":"album-mid","title":"Album"}"""))?.trackCount)
        assertEquals("12345", parseQqSearchCollection(QqSearchKind.Playlist,
            json("""{"tid":12345,"dirId":202,"title":"Playlist"}"""))?.id)
    }

    @Test fun liteAlbumUsesItsLowercaseMidAndDoesNotPresentAPlaceholderZero() {
        val item = json("""{"id":123,"albummid":"album-mid","name":"Album","song_num":0}""")
        val album = parseQqSearchCollection(QqSearchKind.Album, item)!!
        assertEquals("album-mid", album.id)
        assertEquals("Album", album.title)
        assertEquals(-1, album.trackCount)
        assertEquals(13, parseQqSearchCollection(QqSearchKind.Album,
            json("""{"albummid":"album-mid","name":"Album","song_num":13}"""))?.trackCount)
    }

    @Test fun onlyOfficialTencentArtworkUrlsAreAccepted() {
        assertEquals("", normalizeHttpsUrl("//img.qq.com/a.jpg"))
        assertEquals("", normalizeHttpsUrl("http://img.qq.com/a.jpg"))
        val gateway = "https://heyboxlite.xyz/api/qmusic-watch/gateway/media/${"a".repeat(32)}/cover.jpg"
        assertEquals("", normalizeHttpsUrl(gateway))
        val artwork = "https://y.gtimg.cn/music/photo_new/T002R300x300M000albumMID123.jpg"
        assertEquals(artwork, normalizeHttpsUrl(artwork))
    }
    @Test fun parsesFullSearchSongShape() {
        val item = Json.parseToJsonElement("""{"songmid":"001","songname":"搁浅","songid":12,"albummid":"alb","albumname":"七里香","size128":10,"size320":20,"singer":[{"name":"周杰伦"}],"pay":{"payplay":1}}""").jsonObject
        val track = parseSearchTrack(item)!!
        assertEquals("001", track.id)
        assertEquals(listOf("周杰伦"), track.artists)
        assertEquals(listOf(QUALITY_STANDARD, QUALITY_HQ), track.qualities)
        assertEquals(true, track.requiresVip)
    }

    @Test fun readsModernNestedFileQualityFields() {
        val item = Json.parseToJsonElement("""{"mid":"song-mid","title":"Song","id":42,"type":0,"isonly":1,"singer":[{"name":"Singer"}],"album":{"title":"Album","mid":"albumMID123"},"file":{"media_mid":"media-mid","size_128mp3":100,"size_320mp3":200,"size_flac":300,"size_hires":400},"pay":{"pay_play":1}}""").jsonObject
        val track = parseSearchTrack(item)!!
        assertEquals(listOf(QUALITY_STANDARD, QUALITY_HQ, QUALITY_SQ, QUALITY_HI_RES), track.qualities)
        assertEquals("media-mid", track.mediaMid)
        assertEquals(42L, track.numericId)
        assertEquals("Album", track.album)
        assertEquals("https://y.gtimg.cn/music/photo_new/T002R300x300M000albumMID123.jpg", track.artworkUrl)
        assertEquals(true, track.requiresVip)
    }

    @Test fun placeholderSongMidFallsBackToModernMid() {
        val item = Json.parseToJsonElement("""{"songmid":"0","mid":"001ValidMid001","songname":"Song","singer":[{"name":"Singer"}]}""").jsonObject
        assertEquals("001ValidMid001", parseSearchTrack(item)?.id)
    }

    @Test fun placeholderSongMidCanRecoverFromGroupedResult() {
        val item = Json.parseToJsonElement("""{"songmid":"0","songname":"Container","grp":[{"songmid":"002GroupedMid1","songname":"Song","singer":[{"name":"Singer"}]}]}""").jsonObject
        assertEquals("002GroupedMid1", parseSearchTrack(item)?.id)
    }

    @Test fun unresolvedPlaceholderSongMidIsRejected() {
        val item = Json.parseToJsonElement("""{"songmid":"0","songname":"Broken","singer":[{"name":"Singer"}]}""").jsonObject
        assertEquals(null, parseSearchTrack(item))
        assertEquals(false, isUsableQqSongMid("0"))
        assertEquals(false, isUsableQqSongMid("0000"))
        assertEquals(false, isUsableQqSongMid("null"))
    }

    @Test fun verifiedDirectFormatsUseStableQqFileNames() {
        assertEquals("M500media-mid.mp3", qqStreamFileName(QUALITY_STANDARD, "media-mid"))
        assertEquals("M800media-mid.mp3", qqStreamFileName(QUALITY_HQ, "media-mid"))
        assertEquals("F000media-mid.flac", qqStreamFileName(QUALITY_SQ, "media-mid"))
    }

    @Test fun returnedFileNameWinsOverTheRequestedQualityLabel() {
        assertEquals(QUALITY_LOW_BITRATE, inferQqStreamQuality("C400media-mid.m4a?vkey=x", "purl"))
        assertEquals(QUALITY_HQ, inferQqStreamQuality("M800media-mid.mp3?vkey=x", "purl"))
        assertEquals(QUALITY_SQ, inferQqStreamQuality("F000media-mid.flac?vkey=x", "purl"))
        assertEquals(QUALITY_STANDARD, inferQqStreamQuality("https://cdn.example/audio", "opi128kurl"))
        assertEquals(QUALITY_UNVERIFIED, inferQqStreamQuality("https://cdn.example/opaque?filename=F000media.flac", "purl"))
        assertEquals(QUALITY_UNVERIFIED, inferQqStreamQuality("https://cdn.example/F000media/opaque", "purl"))
    }

    @Test fun laterLowerTierResponseCannotReplaceAWorkingHigherTierFallback() {
        val hq = StreamData("https://cdn.example/hq", QUALITY_HQ, 2_000)
        val standard = StreamData("https://cdn.example/standard", QUALITY_STANDARD, 2_000)
        assertEquals(hq, higherQualityStream(null, hq))
        assertEquals(hq, higherQualityStream(hq, standard))
        assertEquals(hq, higherQualityStream(standard, hq))
    }
}
