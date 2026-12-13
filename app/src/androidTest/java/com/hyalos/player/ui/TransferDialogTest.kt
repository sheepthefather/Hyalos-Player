package com.hyalos.player.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.hyalos.player.HyalosApp
import com.hyalos.player.MainActivity
import com.hyalos.player.data.LocalSource
import com.hyalos.player.data.ServerConfig
import com.hyalos.player.files.RemoteItem
import com.hyalos.player.kernel.shutdown
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Requires the emulator's existing shared storage grant and the writable media fixture. */
@RunWith(AndroidJUnit4::class)
class TransferDialogTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun conflictAndRetry() = runBlocking {
        assumeTrue(LocalSource.granted())
        val app = (rule.activity.application as HyalosApp).container
        val id = UUID.randomUUID().toString()
        val name = "transfer-$id"
        val root = "/$name"
        val local = File(LocalSource.root, name)
        check(local.mkdir())
        val file = File(local, "sample.txt")
        val item = RemoteItem(LocalSource.ID, "$root/sample.txt", file.name, false)
        val dest = RemoteItem(id, root, name, true)
        val server = ServerConfig(id, "SMB-${id.take(6)}", "10.0.2.2", "media", root)
        fun paste() {
            app.clipboard.cut(listOf(item))
            rule.waitForIdle()
            rule.onNodeWithContentDescription("粘贴").performClick()
        }
        fun awaitResult() = rule.waitUntil(20_000) { app.copy.outcome.value != null }
        try {
            app.servers.upsert(server)
            val session = app.sessions.connectDedicated(id)
            try {
                session.mkdir(root)
            } finally {
                session.shutdown()
            }
            try {
                file.writeText("old")
                check(!app.files.copyInto(listOf(item), dest).hasProblems)
                file.writeText("new")
                rule.onNodeWithText(server.name).performClick()
                rule.waitForIdle()
                paste()
                rule.waitUntil(20_000) { app.copy.prompt.value != null }
                rule.onNodeWithText("覆盖目标文件").assertIsDisplayed()
                rule.onNodeWithText("保留两者").assertIsDisplayed()
                rule.onNodeWithText("跳过").performClick()
                awaitResult()
                rule.onNodeWithText("成功 0 项，跳过 1 项，失败 0 项").assertIsDisplayed()
                rule.onNodeWithText("关闭").performClick()
                assertEquals("new", file.readText())
                // An unavailable source must be reported and become retryable.
                check(file.delete())
                val missing = RemoteItem(LocalSource.ID, "$root/retry.txt", "retry.txt", false)
                app.clipboard.cut(listOf(missing))
                rule.waitForIdle()
                rule.onNodeWithContentDescription("粘贴").performClick()
                awaitResult()
                val restored = File(local, "retry.txt")
                restored.writeText("retry")
                rule.onNodeWithText("重试失败项").performClick()
                awaitResult()
                assertEquals(1, app.copy.outcome.value!!.result.succeeded)
                assertFalse(restored.exists())
            } finally {
                app.copy.cancel()
                rule.waitUntil(20_000) { !app.copy.busy }
                check(!app.files.delete(listOf(dest)).hasProblems)
            }
        } finally {
            app.forgetServer(id)
            app.servers.delete(id)
            local.deleteRecursively()
        }
        Unit
    }
}
