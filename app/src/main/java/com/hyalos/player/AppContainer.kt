package com.hyalos.player

import android.content.Context
import com.hyalos.player.data.CredentialStore
import com.hyalos.player.data.PlaylistRepository
import com.hyalos.player.data.ServerRepository
import com.hyalos.player.data.SettingsRepository
import com.hyalos.player.files.CopyCoordinator
import com.hyalos.player.files.FileClipboard
import com.hyalos.player.files.FileOperations
import com.hyalos.player.files.KernelFileSession
import com.hyalos.player.files.openCacheDir
import com.hyalos.player.files.purgeOpenCache
import com.hyalos.player.kernel.SessionManager
import com.hyalos.player.kernel.shutdown
import com.hyalos.player.thumbnails.ExtractLane
import com.hyalos.player.thumbnails.LanePool
import com.hyalos.player.thumbnails.ThumbnailCache
import com.hyalos.player.thumbnails.ThumbnailLoader
import com.hyalos.player.thumbnails.ThumbnailSources
import com.hyalos.player.ui.player.ScreenLevels
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import uniffi.krystallos_ffi.Kernel
import java.io.File

/**
 * A file whose contents changed while another screen was on top.
 *
 * Published rather than pushed: the directory listing that has to notice is
 * behind the screen that did the saving, and may or may not still be alive. The
 * browser listens and re-reads only the directory that contains [path].
 */
data class ChangedPath(val serverId: String, val path: String)

/**
 * Process-wide objects, created once in [HyalosApp].
 *
 * Everything here outlives any screen, which is the point: sessions and
 * credentials must not be re-created on rotation or navigation.
 */
class AppContainer(context: Context) {
    val appContext: Context = context.applicationContext

    /**
     * For work that must finish even after the screen that started it is gone —
     * disconnecting a session when a player closes, for one.
     */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * Lazy because constructing it loads the Rust library through JNA, which
     * is not free and need not happen before the first screen draws.
     */
    val kernel: Kernel by lazy { Kernel() }

    val servers = ServerRepository.create(appContext)
    val credentials = CredentialStore.create(appContext)
    val settings = SettingsRepository.create(appContext)
    val playlists = PlaylistRepository.create(appContext)
    val sessions = SessionManager({ kernel }, servers, credentials, appScope)

    private val thumbnailCache = ThumbnailCache(File(appContext.cacheDir, THUMBNAIL_DIR))

    private val thumbnailSources = ThumbnailSources(
        connect = { serverId -> sessions.connectDedicated(serverId) },
        scope = appScope,
    )

    private val thumbnailLanes = LanePool(
        lanes = List(THUMBNAIL_LANES) { ExtractLane(appContext, thumbnailSources, it) },
        sources = thumbnailSources,
    )

    val thumbnails = ThumbnailLoader(thumbnailCache, thumbnailLanes)

    val clipboard = FileClipboard()

    /**
     * Files that were edited under a browser's feet, by the text editor.
     *
     * A listing is read once and kept; an editor sitting on top of it can save
     * the very file whose size and date are in that listing. There is no shared
     * model between the two screens to update, so the news travels through here
     * and the directory that contains the path re-reads itself. Nothing is
     * replayed: an emission nobody is listening for belongs to a screen that has
     * already gone, and re-reading on the next visit happens anyway.
     */
    val changes = MutableSharedFlow<ChangedPath>(extraBufferCapacity = 16)

    /**
     * The brightness the player's gesture was last set to, or null for the
     * system's.
     *
     * Here rather than in `PlayerViewModel` because that one is **per film** —
     * a `Route.Play` entry gets a ViewModel and keeps it only as long as the
     * screen — and what was asked for is a brightness that survives going from
     * one film to the next. It is not a setting either: it does not outlive the
     * app, and it is not written to disk.
     *
     * Nothing acts on this on its own. `PlayerScreen` applies it to the window
     * while it is composed and puts the window back to the system value when it
     * leaves, so the browser is never left dimmed by a film.
     */
    val screenLevels = ScreenLevels()

    /**
     * The copy that is running, if one is. Application-scoped for the same reason
     * the clipboard is: an operation that outlives the screen that began it has to
     * live somewhere the screen cannot take with it.
     */
    val copy by lazy { CopyCoordinator(appContext, appScope, files, clipboard) }

    /**
     * File operations get a connection of their own, never the browsing one.
     *
     * A kernel session runs one operation at a time with a 20-second timeout, so
     * a copy running on the shared session would freeze the directory listing
     * behind it for as long as the film takes.
     */
    val files = FileOperations { serverId ->
        val session = sessions.connectDedicated(serverId)
        FileOperations.OpenSession(KernelFileSession(session)) { session.shutdown() }
    }

    init {
        // A file handed to another app leaves a copy in the cache, and nothing
        // owns it once that app is done with it. Old ones are dropped at every
        // start, off the main thread and before anything can want the cache.
        appScope.launch(Dispatchers.IO) {
            purgeOpenCache(openCacheDir(appContext), System.currentTimeMillis())
        }
        // The limit is a setting; the cache is what acts on it. Collected here
        // rather than read once, so changing it takes effect without a restart.
        appScope.launch {
            settings.settings.collect { current ->
                thumbnailCache.setLimit(current.thumbnailCacheMb.toLong() * BYTES_PER_MB)
            }
        }
    }

    /**
     * Drop everything tied to one server: its browsing session, its thumbnails'
     * session. For when its settings change or it is deleted.
     */
    fun forgetServer(serverId: String) {
        sessions.invalidate(serverId)
        thumbnailSources.invalidate(serverId)
    }

    private companion object {
        const val THUMBNAIL_DIR = "thumbnails"

        /**
         * Two, so a directory fills in about twice as fast without putting four
         * simultaneous decoders and SMB sessions on a NAS. Each lane is a thread
         * and a connection of its own.
         */
        const val THUMBNAIL_LANES = 2

        const val BYTES_PER_MB = 1024L * 1024L
    }
}
