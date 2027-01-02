package io.mahlune.ios

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.ComposeUIViewController
import io.mahlune.download.DefaultDownloadStorage
import io.mahlune.download.DownloadFolderAccessException
import io.mahlune.download.DownloadService
import io.mahlune.download.DownloadStore
import io.mahlune.download.downloadDatabaseNativeDriver
import io.mahlune.dynamicengine.DynamicEngineManager
import io.mahlune.dynamicengine.EMBEDDED_ENGINE_JS_VERSION
import io.mahlune.dynamicengine.EMBEDDED_PLAYER_JS_VERSION
import io.mahlune.dynamicengine.appleEngineCacheStore
import io.mahlune.dynamicengine.engineJsSource
import io.mahlune.dynamicengine.player.bindMseNativeLogs
import io.mahlune.dynamicengine.playerJsSource
import io.mahlune.imageloader.DiskScaledImageCache
import io.mahlune.imageloader.ImageLoader
import io.mahlune.imageloader.fileFetcher
import io.mahlune.imageloader.networkFetcher
import io.mahlune.logstore.DbLogger
import io.mahlune.logstore.LogStore
import io.mahlune.logstore.nativeLogDatabaseDriver
import io.mahlune.mahluneaccount.HttpMahluneAccountApi
import io.mahlune.mediastore.BetterMediaStore
import io.mahlune.mediastore.mediaStoreNativeDriver
import io.mahlune.mse.MseVideoSurface
import io.mahlune.player.LocalPlayerContext
import io.mahlune.player.PlayerEngines
import io.mahlune.player.createLocalPlayer
import io.mahlune.player.createPlayer
import io.mahlune.player.mse.MsePlayer
import io.mahlune.remoteconfig.HttpApiService
import io.mahlune.remoteconfig.RemoteConfig
import io.mahlune.remoteconfig.RunningBundles
import io.mahlune.remoteconfig.StatUsage
import io.mahlune.remoteplay.HttpRemoteDevicesApi
import io.mahlune.settings.AppSettings
import io.mahlune.settings.anonymousDeviceId
import io.mahlune.settings.flow
import io.mahlune.settings.put
import io.mahlune.ui.App
import io.mahlune.ui.AppGraph
import io.mahlune.ui.AppHttpClients
import io.mahlune.ui.CatalogueScreen
import io.mahlune.ui.InterruptedDownloads
import io.mahlune.ui.LrclibLyrics
import io.mahlune.ui.SideStoreUpdates
import io.mahlune.ui.YmixClients
import io.mahlune.ui.YtEngineSabrSpecResolver
import io.mahlune.ui.bundleConfig
import io.mahlune.ui.downloadLocationFolder
import io.mahlune.ui.ensureAppLanguage
import io.mahlune.ui.loaderYoutubeArt
import io.mahlune.ui.playhistory.PlayHistoryStore
import io.mahlune.ui.playhistory.playHistoryNativeDriver
import io.mahlune.ui.sponsorblock.SqliteSponsorBlockStore
import io.mahlune.ui.sponsorblock.sponsorBlockNativeDriver
import io.mahlune.ui.startupFailedMessage
import io.mahlune.ui.toLocalMedia
import io.mahlune.ui.vocals.PartsPlayer
import io.mahlune.ui.vocals.VocalSplits
import io.mahlune.ymix.HttpYmixApi
import io.mahlune.ytmedia.YOUTUBE_USER_AGENT
import io.mahlune.ytmedia.cache.DiskMediaBlobCache
import io.mahlune.ytmedia.cache.MediaCache
import io.mahlune.ytmedia.cache.SqlDelightBlobIndex
import io.mahlune.ytmedia.cache.SqlDelightCacheStats
import io.mahlune.ytmedia.cache.SqlDelightSegmentIndex
import io.mahlune.ytmedia.cache.nativeSegmentDatabaseDriver
import io.mahlune.ytmedia.proxy.LocalMediaProxy
import kmpcommon.log.TeeLogger
import kmpcommon.uri.fileUri
import kmphttp.KmpHttpClient
import kmphttp.RedirectOptions
import kmphttp.create
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import okio.FileSystem
import okio.Path.Companion.toPath
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSBundle
import platform.Foundation.NSCachesDirectory
import platform.Foundation.NSDate
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUserDomainMask
import platform.Foundation.timeIntervalSince1970
import platform.UIKit.UIDevice
import platform.UIKit.UIView
import platform.UIKit.UIViewController
import projectcommon.error.runSuspendCatching

/**
 * The iOS entry point — the Swift app hosts `MainViewControllerKt.MainViewController()`. Builds the
 * [AppGraph] (scraping engine + player facade over AVFoundation local + MSE YouTube, VideoToolbox
 * hole) and runs the same shared [App] the desktop and Android shells run.
 */
@Suppress("FunctionName", "unused")
fun MainViewController(): UIViewController = ComposeUIViewController { IosAppRoot() }

@Composable
private fun IosAppRoot() {
    // Host for the AVFoundation local player; YouTube MSE paints into [IosMseVideo].
    val container = remember { UIView() }
    var graph by remember { mutableStateOf<AppGraph?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        try {
            graph = buildIosGraph(container)
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c // the effect was disposed — not a boot failure
        } catch (t: Throwable) {
            IosLogger().fork("boot").captureError(t)
            error = t.message ?: t.toString()
        }
    }

    val g = graph
    when {
        error != null -> Center { Text(startupFailedMessage("$error"), color = MaterialTheme.colorScheme.error) }
        g == null -> Center { CircularProgressIndicator() }
        else -> {
            LaunchedEffect(g) {
                combine(
                    g.settings.flow(AppSettings.enablePip),
                    g.pip.nowPlayingOpen,
                    g.pip.videoFullscreen,
                    g.localPlayer.status,
                    g.localPlayer.videoQuality,
                ) { _, _, _, _, _ -> }
                    .combine(g.localPlayer.config) { _, _ -> }
                    .combine(g.ymixLocked) { _, _ -> }
                    .collect { iosNotifyPipPrepare() }
            }
            App(g, catalogue = if (DEBUG_BUILD) ({ CatalogueScreen() }) else null)
        }
    }
}

@Composable
private fun Center(content: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { content() }
}

@OptIn(ExperimentalForeignApi::class)
private suspend fun buildIosGraph(container: UIView): AppGraph {
    val logDir = (NSSearchPathForDirectoriesInDomains(NSCachesDirectory, NSUserDomainMask, true).first() as String)
        .toPath()
        .resolve("ymusic-logs")
    // The log moved to logs.db: the text log files of older builds go.
    FileSystem.SYSTEM.listOrNull(logDir)?.filter { it.name.startsWith("mahlune.log") }?.forEach { FileSystem.SYSTEM.delete(it) }
    val logStore = LogStore(nativeLogDatabaseDriver())
    // The app log, and the console in debug builds only.
    val rootLogger = (if (DEBUG_BUILD) TeeLogger(DbLogger(logStore), IosLogger()) else DbLogger(logStore))
        .also { it.bindMseNativeLogs() }
    val cookies = IosWebViewCookieJar()
    val http = AppHttpClients(
        (NSSearchPathForDirectoriesInDomains(NSCachesDirectory, NSUserDomainMask, true).first() as String)
            .toPath()
            .resolve("ymusic-http-cache"),
        logger = rootLogger,
    )
    val settings = IosSettingsStore.settingsStore
    // First launch decides the app language (device if supported, else English) and persists it —
    // BEFORE the engine starts, because the engine pulls the same key as its content-language (hl).
    ensureAppLanguage(settings)
    val cacheStore = appleEngineCacheStore(logger = rootLogger)
    // The running engine.js / player.js revisions the service calls report.
    val runningBundles = RunningBundles(
        engineFloor = maxOf(EMBEDDED_ENGINE_JS_VERSION.toInt(), settings.flow(AppSettings.lastLoadedEngineJsVer).value),
        playerFloor = maxOf(EMBEDDED_PLAYER_JS_VERSION.toInt(), settings.flow(AppSettings.lastLoadedPlayerJsVer).value),
    )
    val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val appVersionCode = (NSBundle.mainBundle.objectForInfoDictionaryKey("CFBundleVersion") as? String)?.toIntOrNull() ?: -1
    // The one client of the Mahlune service; null when this build has no service url. Versions come
    // from Info.plist, the same values the App Store sees.
    val now = { (NSDate().timeIntervalSince1970 * 1000).toLong() }
    val appVersionName = NSBundle.mainBundle.objectForInfoDictionaryKey("CFBundleShortVersionString") as? String ?: ""
    val api = REMOTE_CONFIG_URL.takeIf { it.isNotBlank() }?.let { baseUrl ->
        HttpApiService(
            client = http.engine.newBuilder().apply {
                cookieJar = cookies
            }.build(),
            os = "ios",
            osVersion = UIDevice.currentDevice.systemVersion,
            appVersionCode = appVersionCode,
            appVersionName = appVersionName,
            deviceId = settings.anonymousDeviceId(),
            baseUrl = baseUrl,
            now = now,
            bundles = runningBundles,
        )
    }
    // Kept, not cached: Application Support is never purged under storage pressure.
    val dataDir = (NSSearchPathForDirectoriesInDomains(NSApplicationSupportDirectory, NSUserDomainMask, true).first() as String)
        .toPath()
        .resolve("ymusic")
    FileSystem.SYSTEM.createDirectories(dataDir)
    // Flags and the newest JS bundle revisions (app updates come through SideStoreUpdates). Started here so
    // the first fetch overlaps the rest of startup.
    val remoteConfig = RemoteConfig(
        api = api,
        cacheFile = dataDir.resolve("remote-config.json"),
        fileSystem = FileSystem.SYSTEM,
        scope = backgroundScope,
        now = now,
        log = rootLogger.fork("remote-config"),
    ).also { it.checkUpdate() }
    val remoteFeature: suspend (String) -> JsonElement? = { key ->
        remoteConfig.awaitLoaded().features.getByKey(key)
    }
    val engines = DynamicEngineManager(
        http.engine,
        appVersion = appVersionCode,
        jsSource = engineJsSource(
            client = http.engine,
            config = remoteConfig.bundleConfig(remoteConfig.engineJs),
            publicKey = BUNDLE_PUBLIC_KEY,
            fileSystem = FileSystem.SYSTEM,
            directory = dataDir.resolve("engine-js"),
            now = now,
            logger = rootLogger,
        ),
        logger = rootLogger,
        cookieJar = cookies,
        settings = settings,
        remoteFeature = remoteFeature,
        cacheStore = cacheStore,
        strictStints = DEBUG_BUILD,
        onBackendVersion = { version ->
            runningBundles.engine = version
            backgroundScope.launch { settings.put(AppSettings.lastLoadedEngineJsVer, version) }
        },
    )
    engines.start()

    val cacheRoot = (NSSearchPathForDirectoriesInDomains(NSCachesDirectory, NSUserDomainMask, true).first() as String)
        .toPath()
        .resolve("ymusic-images")
    val mediaStore = BetterMediaStore.create(mediaStoreNativeDriver())
    lateinit var imageLoader: ImageLoader
    imageLoader = ImageLoader(
        fetchers = listOf(
            networkFetcher(http.image, FileSystem.SYSTEM, cacheRoot.resolve("source")),
            fileFetcher(),
            iosLocalArtFetcher(mediaStore, loaderYoutubeArt { imageLoader }, rootLogger.fork("local-art")),
        ),
        scaledCache = DiskScaledImageCache(FileSystem.SYSTEM, cacheRoot.resolve("scaled")),
    )

    backgroundScope.launch {
        // The cap waits for the loaded config: the store trims nothing until it has one.
        remoteConfig.awaitLoaded()
        remoteConfig.features.collect { logStore.setMaxLines(it.logLines) }
    }
    // Anonymous usage stats, gated per event by the "Send anonymous stats" setting.
    val stats = StatUsage(
        api = api,
        enabled = { settings.flow(AppSettings.stats).value },
        queueFile = dataDir.resolve("stat-queue.json"),
        fileSystem = FileSystem.SYSTEM,
        scope = backgroundScope,
        now = now,
        log = rootLogger.fork("stats"),
    ).also { it.onAppStart() }

    val playerCacheRoot = (NSSearchPathForDirectoriesInDomains(NSCachesDirectory, NSUserDomainMask, true).first() as String)
        .toPath()
        .resolve("ymusic-player-cache")
    FileSystem.SYSTEM.createDirectories(playerCacheRoot)
    val cacheDriver = nativeSegmentDatabaseDriver()
    val playerCache = MediaCache(
        DiskMediaBlobCache(
            playerCacheRoot,
            FileSystem.SYSTEM,
            SqlDelightBlobIndex(cacheDriver, now = { (NSDate().timeIntervalSince1970 * 1000).toLong() }),
            logger = rootLogger.fork("player-cache"),
        ),
        SqlDelightSegmentIndex(
            cacheDriver,
            now = { (NSDate().timeIntervalSince1970 * 1000).toLong() },
        ),
        SqlDelightCacheStats(cacheDriver),
        logger = rootLogger.fork("player-cache"),
    )
    val mediaProxy = LocalMediaProxy(
        cache = playerCache,
        client = KmpHttpClient.create {
            cookieJar = cookies
            defaultRedirectOptions = RedirectOptions(followRedirects = true, followSslRedirects = true)
        },
        userAgent = YOUTUBE_USER_AGENT,
        cacheEnabled = { remoteConfig.config.value.features.playerCacheEnabled },
    )

    val mseHole = IosMseHole()
    val mseSurface = MseVideoSurface().apply { layer = mseHole.layerPtr() }
    val msePlayer = MsePlayer.create(
        client = http.engine,
        appVersion = appVersionCode,
        logger = rootLogger,
        cacheStore = cacheStore,
        cookieJar = cookies,
        settings = settings,
        remoteFeature = remoteFeature,
        videoSurface = mseSurface,
        main = engines,
        mediaProxy = mediaProxy,
        playerJs = playerJsSource(
            client = http.engine,
            config = remoteConfig.bundleConfig(remoteConfig.playerJs),
            publicKey = BUNDLE_PUBLIC_KEY,
            fileSystem = FileSystem.SYSTEM,
            directory = dataDir.resolve("player-js"),
            now = now,
            logger = rootLogger,
        ),
        onPlayerJsVersion = { version ->
            runningBundles.player = version
            backgroundScope.launch { settings.put(AppSettings.lastLoadedPlayerJsVer, version) }
        },
    )
    val vocalsDir = dataDir.resolve("vocals")
    val vocals = if (!IosVocalEngine.available) {
        null
    } else {
        VocalSplits(
            IosVocalEngine(http.engine, dataDir.resolve("vocal-model"), FileSystem.SYSTEM, rootLogger.fork("vocals")),
            vocalsDir, FileSystem.SYSTEM, backgroundScope, rootLogger.fork("vocals"),
        ).also { it.start() }
    }
    val player = createPlayer(
        PlayerEngines(
            local = { createLocalPlayer(LocalPlayerContext(container)).let { own -> vocals?.let { PartsPlayer(own, it) } ?: own } },
            youtube = { msePlayer },
            beforePlay = { IosSoundInterruptions.current?.beforePlay() },
        ),
    )

    // Offline downloads. There is no ffmpeg on iOS, so the service saves the best AAC stream as .m4a.
    // Files go to Documents/Downloads, which the Files app can show. The container path can change
    // between installs, so the location is written on every launch.
    val documentsDir = (NSSearchPathForDirectoriesInDomains(NSDocumentDirectory, NSUserDomainMask, true).first() as String).toPath()
    val downloadsDir = documentsDir.resolve("Downloads")
    FileSystem.SYSTEM.createDirectories(downloadsDir)
    settings.put(AppSettings.downloadLocation, fileUri(downloadsDir.toString()).toString())
    val libraryLog = rootLogger.fork("library")
    val library = IosLibrary(mediaStore, documentsDir, downloadsDir, settings, libraryLog)
    backgroundScope.launch {
        runSuspendCatching { library.start() }
            .onFailure { libraryLog.captureError(it, "library start failed") }
    }
    val resolver = YtEngineSabrSpecResolver {
        withContext(Dispatchers.Main) { player.prepareYoutubeEngine() }
        msePlayer
    }
    val downloads = DownloadService(
        store = DownloadStore(downloadDatabaseNativeDriver(), rootLogger),
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        now = now,
        resolver = resolver,
        client = KmpHttpClient.create {
            cookieJar = cookies
            defaultRedirectOptions = RedirectOptions(followRedirects = false, followSslRedirects = false)
        },
        userAgent = YOUTUBE_USER_AGENT,
        ffmpeg = null,
        storage = DefaultDownloadStorage(FileSystem.SYSTEM, dataDir.resolve("download-work")),
        mediaCache = playerCache,
        segmentIndex = SqlDelightSegmentIndex(
            nativeSegmentDatabaseDriver(name = "download_segments.db"),
            now = now,
        ),
        onCompleted = { task, result -> library.addDownload(task, result) },
        logger = rootLogger,
        downloadFolder = {
            settings.downloadLocationFolder()
                ?: throw DownloadFolderAccessException("(none)", IllegalStateException("no download folder is set"))
        },
        playerResponse = resolver::playerResponse,
    )

    val graph = AppGraph(
        engines = engines,
        player = player,
        logger = rootLogger,
        playerCache = playerCache,
        mediaStore = mediaStore,
        downloads = downloads,
        playHistory = PlayHistoryStore(playHistoryNativeDriver()),
        sponsorBlockStore = SqliteSponsorBlockStore(sponsorBlockNativeDriver()),
        scanLibraryFolder = { onProgress -> library.importFiles(onProgress) },
        rescanLibrary = { folderUri, onProgress -> library.rescan(folderUri, onProgress) },
        deleteFromDisk = { item ->
            library.delete(item)
            vocals?.remove(item.toLocalMedia())
        },
        vocals = vocals,
        imageLoader = imageLoader,
        settings = settings,
        appVersion = appVersionName,
        appVersionName = appVersionName,
        appVersionCode = appVersionCode,
        platformInfo = "iOS ${UIDevice.currentDevice.systemVersion}",
        runningBundles = runningBundles,
        stats = stats,
        api = api,
        ymixClients = { baseUrl ->
            YmixClients(
                HttpMahluneAccountApi(http.engine, baseUrl, "ios"),
                HttpYmixApi(http.engine, baseUrl, "ios"),
                HttpRemoteDevicesApi(http.engine, baseUrl, "ios"),
            )
        },
        devYmixUrl = DEV_YMIX_URL.ifEmpty { null },
        offersYmixShop = false,
        remoteConfig = remoteConfig.config,
        updates = UPDATE_REPOSITORY.takeIf { it.isNotEmpty() }?.let { repository ->
            SideStoreUpdates(
                client = http.engine,
                repository = repository,
                installedVersionCode = appVersionCode,
                scope = backgroundScope,
                openUrl = ::iosOpenInOtherApp,
                logger = rootLogger.fork("updates"),
            )
        },
        lyrics = LrclibLyrics(http.engine),
        callSoundSetting = true,
        surfaceScalesDown = true,
        loginBrowser = { url, userAgent, state, onPageChanged, modifier ->
            IosLoginBrowser(url, userAgent, state, onPageChanged, modifier)
        },
        exportSessionCookies = { cookies.exportSessionCookies() },
        scanQrCode = { iosScanQrCode() },
        confirmDeviceOwner = { title, subtitle -> iosConfirmDeviceOwner(title, subtitle) },
        deviceName = { UIDevice.currentDevice.name },
        shareText = ::iosShareText,
        fileRenaming = IosFileRenaming(library::currentUri),
        createDocument = { name, _ -> iosCreateDocument(name) },
        openDocument = { _ -> iosOpenDocument() },
        shareLog = {
            val file = NSTemporaryDirectory().toPath().resolve("mahlune-log.txt.gz")
            logStore.exportGzip(FileSystem.SYSTEM, file)
            withContext(Dispatchers.Main) { iosShareFile(file.toString()) }
        },
    ) { modifier -> IosMseVideo(mseHole, msePlayer, modifier) }
    // Not the screen's scope: both work on with the phone locked, when nothing is drawn.
    val background = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    val silence = IosSilentPlayer(rootLogger.fork("silence"))
    connectIosMediaSession(graph.player, graph.transport, background, graph.ymixLocked, silence, graph.logger?.fork("now-playing"), graph.imageLoader)
    background.launch {
        runSuspendCatching { graph.restoreLastQueue(library::currentUri) }
            .onFailure { rootLogger.fork("play-again").captureError(it, "last queue not restored") }
    }
    IosSoundInterruptions(graph.localPlayer, settings, background, rootLogger.fork("calls")).also { IosSoundInterruptions.current = it }.start()
    IosStayAwake(graph.localPlayer, silence, graph.playback.recovering, downloads, InterruptedDownloads(downloads, settings), background, rootLogger.fork("awake")).start()
    IosPipHost.hole = mseHole
    IosPipHost.pip = graph.pip
    IosPipHost.player = player
    IosPipHost.mse = msePlayer
    IosPipHost.transport = graph.transport
    IosPipHost.liveLocked = graph.ymixLocked
    return graph
}
