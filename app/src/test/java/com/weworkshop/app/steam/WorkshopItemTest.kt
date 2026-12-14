package com.weworkshop.app.steam

import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesPublishedfileSteamclient.PublishedFileDetails
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class WorkshopItemTest {
    private fun tag(name: String) = PublishedFileDetails.Tag.newBuilder().setTag(name)
    private fun preview(type: Int, url: String) = PublishedFileDetails.Preview.newBuilder().setPreviewType(type).setUrl(url)
    private fun PublishedFileDetails.item() = with(Workshop) { toItem() }

    @Test
    fun mapsEveryFieldOfTheSteamDetails() {
        val details = PublishedFileDetails.newBuilder()
            .setResult(1)
            .setPublishedfileid(123456789L)
            .setTitle("Rainy window")
            .setPreviewUrl("https://example.invalid/preview.jpg")
            .setFileSize(42_000_000L)
            .addTags(tag("Video")).addTags(tag("Anime")).addTags(tag("Everyone"))
            .setFileDescription("Long description")
            .setShortDescription("Short")
            .setSubscriptions(1500)
            .setFavorited(300)
            .setTimeUpdated(1_700_000_000)
            .setVoteData(PublishedFileDetails.VoteData.newBuilder().setScore(0.875f).setVotesUp(99))
            .setHcontentFile(987654321987L)
            .setFileUrl("https://example.invalid/file")
            .setFilename("legacy.mp4")
            .build()

        val item = details.item()

        assertEquals(123456789L, item.id)
        assertEquals("Rainy window", item.title)
        assertEquals("https://example.invalid/preview.jpg", item.previewUrl)
        assertEquals(42_000_000L, item.fileSize)
        assertEquals(listOf("Video", "Anime", "Everyone"), item.tags)
        assertEquals("Long description", item.description)
        assertEquals(1500, item.subscriptions)
        assertEquals(300, item.favorited)
        assertEquals(1_700_000_000L, item.timeUpdated)
        assertEquals(0.875f, item.voteScore, 0f)
        assertEquals(99, item.votesUp)
        assertEquals(987654321987L, item.hcontentFile)
        assertEquals("https://example.invalid/file", item.fileUrl)
        assertEquals("legacy.mp4", item.fileName)
        assertFalse(item.partial)
    }

    @Test
    fun blankTitleFallsBackToTheId() {
        val details = PublishedFileDetails.newBuilder().setPublishedfileid(77).setTitle("  ").build()
        assertEquals("#77", details.item().title)
    }

    @Test
    fun blankDescriptionFallsBackToTheShortOne() {
        val details = PublishedFileDetails.newBuilder()
            .setPublishedfileid(1).setFileDescription("").setShortDescription("Short").build()
        assertEquals("Short", details.item().description)
    }

    @Test
    fun onlyImagePreviewsWithAUrlAreKept() {
        val details = PublishedFileDetails.newBuilder()
            .setPublishedfileid(1)
            .addPreviews(preview(0, "https://example.invalid/a.jpg"))
            .addPreviews(preview(1, "https://youtube.invalid/watch")) // video preview
            .addPreviews(preview(0, ""))
            .addPreviews(preview(0, "https://example.invalid/b.jpg"))
            .build()
        assertEquals(listOf("https://example.invalid/a.jpg", "https://example.invalid/b.jpg"), details.item().extraPreviews)
    }

    @Test
    fun missingFieldsGiveEmptyDefaults() {
        val item = PublishedFileDetails.newBuilder().setPublishedfileid(5).build().item()
        assertEquals(emptyList<String>(), item.tags)
        assertEquals(emptyList<String>(), item.extraPreviews)
        assertEquals("", item.previewUrl)
        assertEquals(0L, item.hcontentFile)
        assertEquals(0f, item.voteScore, 0f)
    }

    @Test
    fun typeAndAgeRatingComeFromTheirTags() {
        val item = WorkshopItem(
            id = 1, title = "t", previewUrl = "", fileSize = 0,
            tags = listOf("Anime", "Mature", "Scene", "Portrait 1080 x 1920"),
            description = "", subscriptions = 0, favorited = 0, timeUpdated = 0, voteScore = 0f, votesUp = 0,
        )
        assertEquals("Scene", item.type)
        assertEquals("Mature", item.ageRating)
    }

    @Test
    fun typeAndAgeRatingAreNullWithoutTheirTags() {
        val item = WorkshopItem(
            id = 1, title = "t", previewUrl = "", fileSize = 0, tags = listOf("Anime", "scene"),
            description = "", subscriptions = 0, favorited = 0, timeUpdated = 0, voteScore = 0f, votesUp = 0,
        )
        assertNull("tag names are case sensitive", item.type)
        assertNull(item.ageRating)
    }

    @Test
    fun pageUrlPointsAtTheWorkshopPage() {
        val item = WorkshopItem(
            id = 3009876543, title = "t", previewUrl = "", fileSize = 0, tags = emptyList(),
            description = "", subscriptions = 0, favorited = 0, timeUpdated = 0, voteScore = 0f, votesUp = 0,
        )
        assertEquals("https://steamcommunity.com/sharedfiles/filedetails/?id=3009876543", item.pageUrl)
    }
}
