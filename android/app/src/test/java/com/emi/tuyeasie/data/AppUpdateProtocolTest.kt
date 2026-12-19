package com.emi.tuyeasie.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateProtocolTest {
    @Test
    fun comparesSemanticVersions() {
        assertTrue(AppUpdateProtocol.isNewerVersion("3.0.1", "3.0.0"))
        assertTrue(AppUpdateProtocol.isNewerVersion("v3.1.0", "3.0.9"))
        assertTrue(AppUpdateProtocol.isNewerVersion("4.0.0", "3.9.9"))
        assertTrue(AppUpdateProtocol.isNewerVersion("3.0.0", "3.0.0-rc1"))
        assertTrue(AppUpdateProtocol.isNewerVersion("3.0.0.1", "3.0.0"))

        assertFalse(AppUpdateProtocol.isNewerVersion("3.0.0", "3.0.0"))
        assertFalse(AppUpdateProtocol.isNewerVersion("v3.0.0", "3.0.0"))
        assertFalse(AppUpdateProtocol.isNewerVersion("2.9.9", "3.0.0"))
        assertFalse(AppUpdateProtocol.isNewerVersion("3.0.0-rc1", "3.0.0"))
        assertFalse(AppUpdateProtocol.isNewerVersion("nightly", "3.0.0"))
    }

    @Test
    fun parsesNewerGithubReleaseWithApkAsset() {
        val payload = """
            {
              "tag_name": "v3.1.0",
              "draft": false,
              "prerelease": false,
              "body": "  - Fix pairing\n  - Add updater  ",
              "assets": [
                {
                  "name": "checksums.txt",
                  "size": 128,
                  "browser_download_url": "https://github.com/esauvisky/Tuyeasie/releases/download/v3.1.0/checksums.txt"
                },
                {
                  "name": "Tuyeasie-3.1.0.apk",
                  "size": 34567890,
                  "browser_download_url": "https://github.com/esauvisky/Tuyeasie/releases/download/v3.1.0/Tuyeasie-3.1.0.apk"
                }
              ]
            }
        """.trimIndent()

        val release = AppUpdateProtocol.parseLatestRelease(payload, "3.0.0")
        assertEquals(
            AppRelease(
                version = "3.1.0",
                apkUrl = "https://github.com/esauvisky/Tuyeasie/releases/download/v3.1.0/Tuyeasie-3.1.0.apk",
                apkName = "Tuyeasie-3.1.0.apk",
                apkSizeBytes = 34567890L,
                notes = "- Fix pairing\n  - Add updater"
            ),
            release
        )
    }

    @Test
    fun ignoresSameVersionDraftPrereleaseOrMissingApk() {
        val base = """
            {
              "tag_name": "v3.0.0",
              "draft": false,
              "prerelease": false,
              "body": "",
              "assets": [
                {
                  "name": "Tuyeasie-3.0.0.apk",
                  "size": 1000,
                  "browser_download_url": "https://github.com/esauvisky/Tuyeasie/releases/download/v3.0.0/Tuyeasie-3.0.0.apk"
                }
              ]
            }
        """.trimIndent()
        assertNull(AppUpdateProtocol.parseLatestRelease(base, "3.0.0"))
        assertNull(AppUpdateProtocol.parseLatestRelease(base.replace("v3.0.0", "v3.1.0").replace("\"draft\": false", "\"draft\": true"), "3.0.0"))
        assertNull(AppUpdateProtocol.parseLatestRelease(base.replace("v3.0.0", "v3.1.0").replace("\"prerelease\": false", "\"prerelease\": true"), "3.0.0"))
        assertNull(AppUpdateProtocol.parseLatestRelease(base.replace("v3.0.0", "v3.1.0").replace("Tuyeasie-3.0.0.apk", "notes.txt"), "3.0.0"))
    }

    @Test
    fun parsesReleaseNotesMarkdownBlocksAndInlineTokens() {
        val md = """
            ## What's new

            ### Fixes
            - Added **Network and advanced** screen with `onvif` support.
            - See [release](https://github.com/esauvisky/Tuyeasie/releases/tag/v3.0.0).

            ---
            **Full changelog:** https://github.com/esauvisky/Tuyeasie/compare/v2.7.3...v3.0.0.
        """.trimIndent()

        val blocks = ReleaseNotesMarkdown.parseBlocks(md)
        assertEquals(
            listOf(
                MarkdownBlock.Heading(2, "What's new"),
                MarkdownBlock.Heading(3, "Fixes"),
                MarkdownBlock.Bullet("Added **Network and advanced** screen with `onvif` support."),
                MarkdownBlock.Bullet("See [release](https://github.com/esauvisky/Tuyeasie/releases/tag/v3.0.0)."),
                MarkdownBlock.Divider,
                MarkdownBlock.Paragraph("**Full changelog:** https://github.com/esauvisky/Tuyeasie/compare/v2.7.3...v3.0.0.")
            ),
            blocks
        )

        assertEquals(
            listOf(
                InlineToken.Text("Added "),
                InlineToken.Bold("Network and advanced"),
                InlineToken.Text(" screen with "),
                InlineToken.Code("onvif"),
                InlineToken.Text(" support.")
            ),
            ReleaseNotesMarkdown.parseInline((blocks[2] as MarkdownBlock.Bullet).text)
        )
        assertEquals(
            listOf(
                InlineToken.Text("See "),
                InlineToken.Link("release", "https://github.com/esauvisky/Tuyeasie/releases/tag/v3.0.0"),
                InlineToken.Text(".")
            ),
            ReleaseNotesMarkdown.parseInline((blocks[3] as MarkdownBlock.Bullet).text)
        )
        assertEquals(
            listOf(
                InlineToken.Bold("Full changelog:"),
                InlineToken.Text(" "),
                InlineToken.Link(
                    "https://github.com/esauvisky/Tuyeasie/compare/v2.7.3...v3.0.0",
                    "https://github.com/esauvisky/Tuyeasie/compare/v2.7.3...v3.0.0"
                ),
                InlineToken.Text(".")
            ),
            ReleaseNotesMarkdown.parseInline((blocks[5] as MarkdownBlock.Paragraph).text)
        )
    }

    @Test
    fun rejectsNonJsonAndNonObjectReleasePayloadsAsAppUpdateException() {
        assertThrows(AppUpdateException::class.java) {
            AppUpdateProtocol.parseLatestRelease("<html><body>Captive portal</body></html>", "3.0.0")
        }
        assertThrows(AppUpdateException::class.java) {
            AppUpdateProtocol.parseLatestRelease("[]", "3.0.0")
        }
    }

    @Test
    fun handlesNumberedListsCodeFencesQuotedUrlsAndUnderscoreIdentifiers() {
        val md = """
            1. First step with __init__
            2. Visit "https://example.com/a"!
            ```sh
            adb devices
            ```
        """.trimIndent()

        val blocks = ReleaseNotesMarkdown.parseBlocks(md)
        assertEquals(
            listOf(
                MarkdownBlock.Numbered("1.", "First step with __init__"),
                MarkdownBlock.Numbered("2.", "Visit \"https://example.com/a\"!"),
                MarkdownBlock.CodeBlock("adb devices")
            ),
            blocks
        )
        assertEquals(
            listOf(InlineToken.Text("First step with __init__")),
            ReleaseNotesMarkdown.parseInline((blocks[0] as MarkdownBlock.Numbered).text)
        )
        assertEquals(
            listOf(
                InlineToken.Text("Visit \""),
                InlineToken.Link("https://example.com/a", "https://example.com/a"),
                InlineToken.Text("\"!")
            ),
            ReleaseNotesMarkdown.parseInline((blocks[1] as MarkdownBlock.Numbered).text)
        )
    }
}
