package com.musicone.source.netease

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.musicone.source.sdk.*

internal val LocalNeteaseReduceMotion = staticCompositionLocalOf { false }
class NeteaseSourceEntry : SourceEntry, SourceMembershipProvider {
    override val descriptor = SourceDescriptor(NETEASE_SOURCE_ID, "网易云音乐", SourceKind.MAIN, 18, "0.18",
        setOf(SourceCapability.HOME, SourceCapability.SEARCH, SourceCapability.ACCOUNT, SourceCapability.PLAYLIST,
            SourceCapability.PLAYBACK, SourceCapability.LYRICS, SourceCapability.RADIO),
        useCustomPages = true, requiresLogin = true,
        permissions = SourcePermissions(adjustLineOffset = true),
        presentation = SourcePresentation(pageColorArgb = NETEASE_PAGE_COLOR, radioColorArgb = NETEASE_PAGE_COLOR,
            radioLabel = "私人FM", lineLeadMs = 565, wordLeadMs = 0))
    override val implementedCapabilities = descriptor.capabilities
    override val pageState: kotlinx.coroutines.flow.StateFlow<SourcePageState>? get() = if (::owner.isInitialized) owner.pageState else null
    private lateinit var owner: NeteasePackageState
    private val membershipService = NeteaseMembershipDetection { if (::owner.isInitialized) owner else null }
    override val membershipDetector: SourceMembershipDetector = membershipService
    private val authenticationService = NeteaseSourceAuthentication { owner }
    private val services = NeteaseSourceServices { owner }
    private val radioService = NeteaseSourceRadio { owner }
    override val radio: SourceRadio = radioService
    private val visualService = NeteaseSourceVisuals { owner }
    override val visuals: SourceVisuals = visualService
    private val loginPage = NeteaseAuthenticationPage({ owner }, authenticationService)
    private lateinit var trackActions: NeteaseTrackActions
    override val authentication: SourceAuthentication = authenticationService
    override val authenticationPage: SourceAuthenticationPage = loginPage
    override val discovery: SourceDiscovery = services
    override val search: SourceSearch = services
    override val collections: SourceCollections = services
    override val favorites: SourceFavorites = services
    override val collectionEditing: SourceCollectionEditing = services
    override val mediaPlayback: SourceMediaPlayback = services
    override val lyricProvider: SourceLyricProvider = services
    override val trackTheme: SourceTrackTheme = services
    // 必须覆写 settings 属性：宿主的能力校验只认这个属性（entry.settings != null 才在
    // 主音源卡片上给齿轮入口），只靠 Content 的 "settings" 路由页面永远点不进去。
    override val settings: SourceSettings = object : SourceSettings {
        @Composable override fun Content() {
            if (::owner.isInitialized) NeteaseSettingsContent(owner, authenticationService)
        }
    }
    override fun initialize(environment: SourceEnvironment) {
        check(!::owner.isInitialized); owner = NeteasePackageState(environment); trackActions = NeteaseTrackActions(owner, services)
    }
    override fun onBack(): Boolean {
        if (trackActions.back()) return true
        if (owner.page == "authentication" && loginPage.back()) return true
        return owner.back()
    }
    override fun close() { if (::owner.isInitialized) { loginPage.cancel(); owner.close() } }
    @Composable override fun Content(route: SourceRoute) {
        val active = route.arguments["active"] != "false"
        SideEffect { owner.bottomInset = route.arguments["bottomInsetDp"]?.toFloatOrNull()?.coerceAtLeast(0f) ?: 80f }
        LaunchedEffect(route.page, route.arguments["id"], active) {
            if (!active) return@LaunchedEffect
            val page = route.page.lowercase()
            if (page in setOf("home", "search", "my", "authentication", "settings")) owner.primary(page)
            if (page == "playlist") route.arguments["id"]?.let { id -> owner.openPlaylist(NeteasePlaylist("netease-$id", NeteaseOrigin.NETEASE,
                route.arguments["title"].orEmpty(), "", "", 0, NETEASE_PAGE_COLOR, NETEASE_PAGE_COLOR, "", emptyList(), remoteKey = id)) }
        }
        val colors = MaterialTheme.colorScheme.copy(primary = NeteaseMusicThemeColor)
        CompositionLocalProvider(LocalNeteaseReduceMotion provides owner.environment.host.reduceMotion) {
            MaterialTheme(colorScheme = colors) {
                val background = rememberNeteaseBackgroundUiController(visualService::refresh)
                val visiblePage = owner.navigation.visible(route.page.lowercase(), active)
                Box(Modifier.fillMaxSize()) {
                    if (route.page == "search-overlay") {
                        // 宿主展开层呈现：直接画搜索页，不动包内导航栈，底下的根页保持原样。
                        NeteaseSearchContent(owner, trackActions, background, overlay = true)
                    } else when (visiblePage) {
                        "authentication" -> loginPage.Content()
                        "my" -> {
                            key(owner.dataRevision) {
                                LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { owner.ensureLibrary() }
                            }
                            NeteaseProfileBackdrop(background.visual, Modifier.fillMaxSize())
                            NeteaseAdaptiveForeground(background.visual) { NeteaseMyScreen(owner.account, owner.catalog, background.visual, owner.bottomInset.dp,
                                owner::openPlaylist, { owner.refreshLibrary() }, background.hasCustomGlobal, background.chooseGlobal, background.restoreGlobal,
                                listenSummary = with(owner.listenTracker) {
                                    "今日听歌 ${formatListenDuration(todayMs())} · 本周 ${formatListenDuration(weekMs())} · 累计 ${formatListenDuration(totalMs())}"
                                },
                                onOpenRecent = { owner.open("recent") }) }
                            if (owner.account == null) TextButton(onClick = { owner.open("authentication") }, modifier = Modifier.padding(top = 42.dp, start = 20.dp)) { Text("登录网易云音乐") }
                        }
                        "search" -> NeteaseSearchContent(owner, trackActions, background)
                        "playlist" -> NeteasePlaylistContent(owner, trackActions, background)
                        "recent" -> NeteaseRecentContent(owner, trackActions, background)
                        "settings" -> NeteaseSettingsContent(owner, authenticationService)
                        else -> NeteaseHomeContent(owner, trackActions, background.visual)
                    }
                    if (active) { trackActions.Dialogs(); background.dialogContent() }
                }
            }
        }
    }
}
