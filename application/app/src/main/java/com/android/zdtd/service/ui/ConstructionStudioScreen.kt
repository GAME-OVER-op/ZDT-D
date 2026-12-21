package com.android.zdtd.service.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateOffsetAsState
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.CallSplit
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Timeline
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.Locale
import com.android.zdtd.service.R
import com.android.zdtd.service.RootConfigManager
import com.android.zdtd.service.ZdtdActions
import com.android.zdtd.service.api.ApiModels
import com.android.zdtd.service.api.T2sApiClient
import com.android.zdtd.service.api.T2sPollResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max

// ---------------------------------------------------------------------------
// Construction Studio is a single living canvas (pan + zoom), not a list of
// cards.  Traffic routes are laid out as a left-to-right dependency graph:
//   app-list -> program/rule -> [t2s backend split] -> global layers -> internet
// The whole map moves and scales as one surface, similar to the GitHub Actions
// workflow visualization.
// ---------------------------------------------------------------------------

private data class StudioAppGroup(
  val key: String,
  val programId: String,
  val profile: String?,
  val slot: String?,
  val uidFile: String?,
  val rules: List<ApiModels.TrafficRuleCounter>,
)

private enum class StudioNodeKind { APP, PROGRAM, BACKEND, VPN, GLOBAL, INTERNET }

private data class StudioNode(
  val id: String,
  val x: Float,
  val y: Float,
  val w: Float,
  val h: Float,
  val title: String,
  val subtitle: String,
  val icon: ImageVector,
  val accent: Color,
  val active: Boolean,
  val kind: StudioNodeKind,
  val onClick: (() -> Unit)?,
  val iconRes: Int? = null,
  val warn: Boolean = false,
  // When set, the card shows a tappable output port. Tapping it (or, for hub
  // cards like t2s, the whole card) opens the "direct connection" picker
  // instead of requiring a drag gesture.
  val onPort: (() -> Unit)? = null,
)

private enum class StudioEdgeKind { NORMAL, DIRECT_FALLBACK }

private data class StudioEdge(
  val fromId: String,
  val toId: String,
  val accent: Color,
  val active: Boolean,
  val kind: StudioEdgeKind = StudioEdgeKind.NORMAL,
)

private data class StudioGraph(
  val nodes: List<StudioNode>,
  val edges: List<StudioEdge>,
  val width: Float,
  val height: Float,
)

private class StudioExitingNodeState(initial: StudioNode) {
  var node by mutableStateOf(initial)
  val alpha = Animatable(1f)
}

private class StudioEdgeRenderState(initial: StudioEdge) {
  var edge by mutableStateOf(initial)
  var exiting by mutableStateOf(false)
  var activeExiting by mutableStateOf(false)
  val reveal = Animatable(1f)
  val activeLevel = Animatable(if (initial.active) 1f else 0f)
  val activeReveal = Animatable(if (initial.active) 1f else 0f)
}

private data class StudioRenderedEdge(
  val edge: StudioEdge,
  val reveal: Float,
  val activeLevel: Float,
  val activeReveal: Float,
  val exiting: Boolean,
  val activeExiting: Boolean,
)

private fun studioEdgeId(edge: StudioEdge): String = "${edge.fromId}->${edge.toId}:${edge.kind}"

private fun lerpFloat(start: Float, stop: Float, fraction: Float): Float = start + (stop - start) * fraction.coerceIn(0f, 1f)

@Composable
fun ConstructionStudioScreen(
  programs: List<ApiModels.Program>,
  actions: ZdtdActions,
  onOpenProgram: (String) -> Unit,
  onOpenProfile: (String, String) -> Unit,
  topContentPadding: Dp = 0.dp,
  bottomContentPadding: Dp = 0.dp,
) {
  var loading by remember { mutableStateOf(false) }
  var requestInFlight by remember { mutableStateOf(false) }
  var report by remember { mutableStateOf(ApiModels.TrafficReport()) }
  var constructionEndpoints by remember { mutableStateOf<List<ApiModels.ConstructionProxyEndpointCandidate>>(emptyList()) }
  var t2sPolls by remember { mutableStateOf<Map<Int, T2sPollResult>>(emptyMap()) }
  var selectedGroup by remember { mutableStateOf<StudioAppGroup?>(null) }
  var selectedVpn by remember { mutableStateOf<ApiModels.VpnTraffic?>(null) }
  var showWarnings by remember { mutableStateOf(false) }

  // Canvas transform state: the entire map pans and zooms as one surface.
  // Animatable so button zoom, reset and "center on card" glide smoothly,
  // while finger gestures stay instant via snapTo.
  val scope = rememberCoroutineScope()
  val scaleAnim = remember { Animatable(0.82f) }
  val panX = remember { Animatable(0f) }
  val panY = remember { Animatable(0f) }
  val transformTween = tween<Float>(320, easing = FastOutSlowInEasing)

  // Per-card position overrides (user can drag cards); persisted so the layout
  // is restored on next open instead of being rebuilt from scratch.
  val density = LocalDensity.current
  val context = LocalContext.current
  val lifecycle = LocalLifecycleOwner.current.lifecycle
  val rootManager = remember(context) { RootConfigManager(context) }
  val layoutPrefs = remember { context.getSharedPreferences("construction_studio_layout", android.content.Context.MODE_PRIVATE) }
  val nodeOffsets = remember { mutableStateMapOf<String, Offset>() }
  var showSearch by remember { mutableStateOf(false) }
  // Id of the card whose output port was tapped; drives the "direct connection" picker.
  var connectFromId by remember { mutableStateOf<String?>(null) }
  LaunchedEffect(Unit) {
    layoutPrefs.all.forEach { (key, value) ->
      val parts = (value as? String)?.split(",")
      val px = parts?.getOrNull(0)?.toFloatOrNull()
      val py = parts?.getOrNull(1)?.toFloatOrNull()
      if (px != null && py != null) nodeOffsets[key] = Offset(px, py)
    }
  }

  fun requestTraffic() {
    if (requestInFlight) return
    requestInFlight = true
    loading = true
    actions.loadTrafficRules { loaded ->
      if (loaded != null) {
        // Busy/preparing keeps the last good graph visible and only updates header state.
        report = if ((loaded.busy || loaded.preparing) && report.updatedAtUnix > 0L) {
          report.copy(ok = loaded.ok, busy = true, preparing = true, message = loaded.message, error = loaded.error)
        } else {
          loaded
        }
      } else {
        report = report.copy(ok = false, error = "/api/traffic/rules: load failed")
      }
      requestInFlight = false
      loading = false
    }
  }

  fun requestConstructionEndpoints() {
    actions.loadConstructionProxyEndpoints { loaded ->
      if (loaded != null) constructionEndpoints = loaded
    }
  }

  LaunchedEffect(lifecycle, actions) {
    lifecycle.pollWhileStarted(5_000L) {
      requestTraffic()
      requestConstructionEndpoints()
    }
  }

  LaunchedEffect(connectFromId) {
    if (connectFromId != null) requestConstructionEndpoints()
  }

  val ports = remember(report.t2sInstances) {
    report.t2sInstances.map { it.webPort }.filter { it > 0 }.distinct()
  }
  LaunchedEffect(lifecycle, rootManager, ports) {
    if (ports.isEmpty()) {
      t2sPolls = emptyMap()
      return@LaunchedEffect
    }
    lifecycle.pollWhileStarted(1_500L) {
      val next = withContext(Dispatchers.IO) {
        ports.mapNotNull { port ->
          currentCoroutineContext().ensureActive()
          runCatching { port to T2sApiClient(rootManager, port).poll() }.getOrNull()
        }.toMap()
      }
      t2sPolls = next
    }
  }

  val visibleRules = remember(report) { report.rules.filter(::shouldShowStudioRule) }
  val activeRules = remember(visibleRules) { visibleRules.count { it.active } }
  val groups = remember(visibleRules) { buildStudioGroups(visibleRules) }
  val vpnItems = remember(report) { report.vpn.filter { it.tun.isNotBlank() } }

  val primary = MaterialTheme.colorScheme.primary
  val tertiary = MaterialTheme.colorScheme.tertiary
  val vpnColor = Color(0xFF22C55E)
  val appListLabel = stringResource(R.string.construction_studio_app_list)
  val internetLabel = stringResource(R.string.construction_studio_internet)
  val appsWord = stringResource(R.string.construction_studio_apps)

  val graph = buildStudioGraph(
    groups = groups,
    vpnItems = vpnItems,
    proxyEndpoints = report.proxyEndpoints,
    dnscrypt = report.dnscrypt,
    t2sInstances = report.t2sInstances,
    t2sPolls = t2sPolls,
    appListLabel = appListLabel,
    internetLabel = internetLabel,
    appsWord = appsWord,
    primary = primary,
    tertiary = tertiary,
    vpnColor = vpnColor,
    programName = { id -> displayProgramName(programs, id) },
    onOpenGroupApps = { selectedGroup = it },
    onOpenGroupSettings = { group ->
      val routeProgramId = normalizeRouteProgramId(group.programId)
      val profile = group.profile
      if (!profile.isNullOrBlank()) onOpenProfile(routeProgramId, profile) else onOpenProgram(routeProgramId)
    },
    onOpenVpnApps = { selectedVpn = it },
    onOpenVpnSettings = { vpn ->
      val routeProgramId = normalizeRouteProgramId(vpn.ownerProgram)
      if (vpn.profile.isNotBlank()) onOpenProfile(routeProgramId, vpn.profile) else onOpenProgram(routeProgramId)
    },
    onConnectFrom = { connectFromId = it },
  )

  val anyActive = graph.edges.any { it.active }

  // One-time "draw-in" of routes when the map first builds (cards then lines).
  val buildProgress = remember { Animatable(0f) }
  val hasRealNodes = graph.nodes.any { it.kind != StudioNodeKind.INTERNET }
  LaunchedEffect(hasRealNodes) {
    if (hasRealNodes && buildProgress.value < 1f) {
      buildProgress.animateTo(1f, tween(600, easing = FastOutSlowInEasing))
    }
  }

  // Animated dash phase makes active routes look like flowing traffic.
  val flow = rememberInfiniteTransition(label = "flow")
  val phase by flow.animateFloat(
    initialValue = 0f,
    targetValue = 28f,
    animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Restart),
    label = "phase",
  )

  BoxWithConstraints(
    modifier = Modifier
      .fillMaxSize()
      .background(MaterialTheme.colorScheme.background)
      .clipToBounds()
      .pointerInput(Unit) {
        detectTransformGestures { centroid, panChange, zoomChange, _ ->
          // Finger gestures are instant (snapTo); zoom keeps the pinch point fixed.
          scope.launch {
            val old = scaleAnim.value
            val newScale = (old * zoomChange).coerceIn(0.4f, 2.6f)
            val factor = newScale / old
            scaleAnim.snapTo(newScale)
            panX.snapTo(centroid.x - (centroid.x - panX.value) * factor + panChange.x)
            panY.snapTo(centroid.y - (centroid.y - panY.value) * factor + panChange.y)
          }
        }
      },
  ) {
    val viewportW = constraints.maxWidth.toFloat()
    val viewportH = constraints.maxHeight.toFloat()
    // The map: one transformed surface holding every node and edge.
    Box(
      modifier = Modifier
        .graphicsLayer {
          scaleX = scaleAnim.value
          scaleY = scaleAnim.value
          translationX = panX.value
          translationY = panY.value
          transformOrigin = TransformOrigin(0f, 0f)
        }
        .size(graph.width.dp, graph.height.dp),
    ) {
      // Live nodes keep the original opening animation. Separate retained
      // states are used only for exiting nodes and edges so the normal visual
      // style is not dimmed by frequent traffic refreshes.
      val renderPos = remember { mutableStateMapOf<String, Offset>() }
      val lastNodes = remember { mutableStateMapOf<String, StudioNode>() }
      val knownNodeIds = remember { mutableStateMapOf<String, Boolean>() }
      val exitingNodes = remember { mutableStateMapOf<String, StudioExitingNodeState>() }
      val edgeStates = remember { mutableStateMapOf<String, StudioEdgeRenderState>() }

      val nodeAnimKey = remember(graph.nodes) { graph.nodes.map { "${it.id}|${it.x}|${it.y}|${it.w}|${it.h}|${it.title}|${it.subtitle}|${it.active}|${it.warn}" } }
      val edgeAnimKey = remember(graph.edges) { graph.edges.map { "${studioEdgeId(it)}|${it.active}" } }

      LaunchedEffect(nodeAnimKey) {
        val incomingIds = graph.nodes.map { it.id }.toSet()
        graph.nodes.forEach { node ->
          lastNodes[node.id] = node
          knownNodeIds[node.id] = true
          exitingNodes.remove(node.id)
        }
        val removed = knownNodeIds.keys.filter { it !in incomingIds }
        removed.forEach { id ->
          val oldNode = lastNodes[id] ?: return@forEach
          val drag = nodeOffsets[id] ?: Offset.Zero
          val lastPos = renderPos[id] ?: Offset(oldNode.x + drag.x, oldNode.y + drag.y)
          val exitNode = oldNode.copy(x = lastPos.x, y = lastPos.y, onClick = null, onPort = null)
          val state = StudioExitingNodeState(exitNode)
          exitingNodes[id] = state
          knownNodeIds.remove(id)
          lastNodes.remove(id)
          launch {
            // Links break first; then the orphan card fades away.
            delay(260)
            state.alpha.animateTo(0f, tween(240, easing = FastOutSlowInEasing))
            if (exitingNodes[id] === state) exitingNodes.remove(id)
          }
        }
      }

      LaunchedEffect(edgeAnimKey) {
        val incoming = graph.edges.associateBy(::studioEdgeId)
        incoming.forEach { (id, edge) ->
          val state = edgeStates[id]
          if (state == null) {
            val created = StudioEdgeRenderState(edge)
            edgeStates[id] = created
            // Keep current/live edges visible immediately. The first map opening
            // is still drawn by buildProgress, while removed edges use reveal for
            // smooth left-side break animation.
            created.exiting = false
          } else {
            state.edge = edge
            if (state.exiting) {
              state.exiting = false
              launch { state.reveal.animateTo(1f, tween(320, easing = FastOutSlowInEasing)) }
            }
          }
          val current = edgeStates[id] ?: return@forEach
          if (edge.active) {
            current.activeExiting = false
            launch { current.activeLevel.animateTo(1f, tween(220, easing = FastOutSlowInEasing)) }
            launch { current.activeReveal.animateTo(1f, tween(360, easing = FastOutSlowInEasing)) }
          } else {
            current.activeExiting = true
            launch {
              current.activeReveal.animateTo(0f, tween(320, easing = FastOutSlowInEasing))
              if (!current.edge.active) current.activeExiting = false
            }
            launch { current.activeLevel.animateTo(0f, tween(260, easing = FastOutSlowInEasing)) }
          }
        }
        val removed = edgeStates.keys.filter { it !in incoming.keys }
        removed.forEach { id ->
          val state = edgeStates[id] ?: return@forEach
          state.exiting = true
          launch {
            // The physical connection breaks from the left side.
            state.reveal.animateTo(0f, tween(330, easing = FastOutSlowInEasing))
            if (state.exiting && edgeStates[id] === state) edgeStates.remove(id)
          }
        }
      }

      val edgeNodeMap = (graph.nodes + exitingNodes.values.map { it.node }).associate { n ->
        val drag = nodeOffsets[n.id] ?: Offset.Zero
        n.id to n.copy(
          x = renderPos[n.id]?.x ?: (n.x + drag.x),
          y = renderPos[n.id]?.y ?: (n.y + drag.y),
        )
      }
      val renderedEdges = edgeStates.values.toList().map { state ->
        StudioRenderedEdge(
          edge = state.edge,
          reveal = state.reveal.value.coerceIn(0f, 1f),
          activeLevel = state.activeLevel.value.coerceIn(0f, 1f),
          activeReveal = state.activeReveal.value.coerceIn(0f, 1f),
          exiting = state.exiting,
          activeExiting = state.activeExiting,
        )
      }
      StudioEdgeCanvas(
        width = graph.width,
        height = graph.height,
        edges = renderedEdges,
        nodeMap = edgeNodeMap,
        phase = phase,
        buildProgress = buildProgress.value,
      )

      graph.nodes.forEach { node ->
        key(node.id) {
          val drag = nodeOffsets[node.id] ?: Offset.Zero
          // Animate only the layout base; the live drag delta stays instant so
          // the card never lags behind the finger.
          val animatedBase by animateOffsetAsState(
            targetValue = Offset(node.x, node.y),
            animationSpec = tween(380, easing = FastOutSlowInEasing),
            label = "nodePos",
          )
          val finalPos = Offset(animatedBase.x + drag.x, animatedBase.y + drag.y)
          LaunchedEffect(finalPos) { renderPos[node.id] = finalPos }

          // Build/appear: fade + scale-up, staggered left-to-right by column.
          val appear = remember { Animatable(0f) }
          LaunchedEffect(node.id) {
            val col = (node.x / COL_STEP).toInt().coerceAtLeast(0)
            delay(col * 70L)
            appear.animateTo(1f, tween(300, easing = FastOutSlowInEasing))
          }

          Box(
            modifier = Modifier
              .offset { IntOffset(finalPos.x.dp.roundToPx(), finalPos.y.dp.roundToPx()) }
              .graphicsLayer {
                alpha = appear.value
                val s = 0.8f + 0.2f * appear.value
                scaleX = s
                scaleY = s
              }
              .pointerInput(node.id) {
                // Dragging a card moves only that card (not the whole canvas);
                // consuming the gesture stops the parent pan/zoom from firing.
                detectDragGestures(
                  onDragEnd = {
                    val o = nodeOffsets[node.id]
                    if (o != null) layoutPrefs.edit().putString(node.id, "${o.x},${o.y}").apply()
                  },
                ) { change, dragAmount ->
                  change.consume()
                  val current = nodeOffsets[node.id] ?: Offset.Zero
                  nodeOffsets[node.id] = current + Offset(dragAmount.x.toDp().value, dragAmount.y.toDp().value)
                }
              },
          ) {
            StudioGraphNode(node)
          }
        }
      }

      exitingNodes.values.forEach { state ->
        val node = state.node
        key("exit:${node.id}") {
          Box(
            modifier = Modifier
              .offset { IntOffset(node.x.dp.roundToPx(), node.y.dp.roundToPx()) }
              .graphicsLayer {
                alpha = state.alpha.value
                val s = 0.86f + 0.14f * state.alpha.value
                scaleX = s
                scaleY = s
              },
          ) {
            StudioGraphNode(node)
          }
        }
      }
    }

    // Floating status bar (overlay, not part of the map).
    StudioTopBar(
      modifier = Modifier
        .align(Alignment.TopCenter)
        .padding(top = topContentPadding + 10.dp, start = 12.dp, end = 12.dp)
        .fillMaxWidth(),
      report = report,
      loading = loading,
      activeRules = activeRules,
      totalRules = visibleRules.size,
      vpnCount = report.vpn.size,
      warningCount = report.warnings.size,
      onToggleWarnings = { showWarnings = !showWarnings },
    )

    // Zoom / reset controls (overlay).
    StudioZoomControls(
      modifier = Modifier
        .align(Alignment.BottomEnd)
        .padding(end = 14.dp, bottom = bottomContentPadding + 18.dp),
      onZoomIn = {
        val old = scaleAnim.value
        val ns = (old * 1.2f).coerceAtMost(2.6f)
        val f = ns / old
        val cx = viewportW / 2f
        val cy = viewportH / 2f
        scope.launch { scaleAnim.animateTo(ns, transformTween) }
        scope.launch { panX.animateTo(cx - (cx - panX.value) * f, transformTween) }
        scope.launch { panY.animateTo(cy - (cy - panY.value) * f, transformTween) }
      },
      onZoomOut = {
        val old = scaleAnim.value
        val ns = (old / 1.2f).coerceAtLeast(0.4f)
        val f = ns / old
        val cx = viewportW / 2f
        val cy = viewportH / 2f
        scope.launch { scaleAnim.animateTo(ns, transformTween) }
        scope.launch { panX.animateTo(cx - (cx - panX.value) * f, transformTween) }
        scope.launch { panY.animateTo(cy - (cy - panY.value) * f, transformTween) }
      },
      onReset = {
        scope.launch { scaleAnim.animateTo(0.82f, transformTween) }
        scope.launch { panX.animateTo(0f, transformTween) }
        scope.launch { panY.animateTo(0f, transformTween) }
      },
    )

    // Search: open a list of cards and center the map on the chosen one.
    StudioSearchControl(
      modifier = Modifier
        .align(Alignment.BottomStart)
        .padding(start = 14.dp, bottom = bottomContentPadding + 18.dp),
      expanded = showSearch,
      nodes = graph.nodes.filter { it.kind != StudioNodeKind.INTERNET },
      onToggle = { showSearch = !showSearch },
      onPick = { node ->
        val o = nodeOffsets[node.id] ?: Offset.Zero
        val cx = with(density) { (node.x + o.x + node.w / 2f).dp.toPx() }
        val cy = with(density) { (node.y + o.y + node.h / 2f).dp.toPx() }
        val targetX = viewportW / 2f - cx * scaleAnim.value
        val targetY = viewportH / 2f - cy * scaleAnim.value
        val centerTween = tween<Float>(420, easing = FastOutSlowInEasing)
        scope.launch { panX.animateTo(targetX, centerTween) }
        scope.launch { panY.animateTo(targetY, centerTween) }
        showSearch = false
      },
    )

    if (graph.nodes.all { it.kind == StudioNodeKind.INTERNET } && !loading && !report.busy && !report.preparing) {
      StudioEmptyOverlay(modifier = Modifier.align(Alignment.Center))
    }

    val connectFrom = connectFromId?.let { id -> graph.nodes.find { it.id == id } }
    if (connectFrom != null) {
      val connectPort = connectFrom.id.substringAfter("t2s:", "").substringBefore(":").toIntOrNull()?.takeIf { it > 0 }
      val sourceT2sListenPort = connectPort?.let { webPort -> report.t2sInstances.firstOrNull { it.webPort == webPort }?.listenPort }
      val connectPoll = connectPort?.let { t2sPolls[it] }
      val sourceProtocol = connectPoll?.state?.instance?.proxyProtocol
      val connectedAddrs = connectPoll?.state?.backends?.map { it.addr }?.toSet().orEmpty()
      val connectCandidates = remember(constructionEndpoints, connectedAddrs, report.proxyEndpoints, sourceT2sListenPort, sourceProtocol) {
        mergeConstructionCandidates(constructionEndpoints, connectedAddrs, report.proxyEndpoints, sourceT2sListenPort, sourceProtocol)
      }

      fun finishT2sBackend(endpoint: ApiModels.ConstructionProxyEndpointCandidate, disconnect: Boolean) {
        val port = connectPort
        if (port == null) {
          connectFromId = null
          return
        }
        scope.launch {
          val latestPolls = withContext(Dispatchers.IO) {
            val client = T2sApiClient(rootManager, port)
            val host = endpoint.host.ifBlank { "127.0.0.1" }
            runCatching {
              if (disconnect) client.removeBackend(constructionEndpointAddress(endpoint))
              else client.addBackend(host, endpoint.port, protocol = sourceProtocol)
            }
            runCatching { client.recheckBackends() }
            if (!disconnect) {
              emptyMap()
            } else {
              report.t2sInstances
                .map { it.webPort }
                .filter { it > 0 }
                .distinct()
                .mapNotNull { wp -> runCatching { wp to T2sApiClient(rootManager, wp).poll() }.getOrNull() }
                .toMap()
            }
          }
          if (latestPolls.isNotEmpty()) t2sPolls = latestPolls
          // Disconnecting a backend from t2s must only remove it from this t2s instance.
          // Do not stop/kill the SOCKS owner process: the user may add it back later or
          // another route may still need the service/runtime state intact.
          connectFromId = null
          requestTraffic()
          requestConstructionEndpoints()
        }
      }

      StudioConnectSheet(
        from = connectFrom,
        candidates = connectCandidates,
        proxyEndpoints = report.proxyEndpoints,
        connectedAddrs = connectedAddrs,
        onDismiss = {
          connectFromId = null
        },
        onPick = { candidate ->
          val connected = constructionEndpointAddress(candidate) in connectedAddrs
          when {
            connected -> finishT2sBackend(candidate, disconnect = true)
            canAddConstructionEndpoint(candidate) -> finishT2sBackend(candidate, disconnect = false)
            else -> connectFromId = null
          }
        },
      )
    }

    if (showWarnings && report.warnings.isNotEmpty()) {
      StudioWarningsOverlay(
        warnings = report.warnings,
        modifier = Modifier
          .align(Alignment.BottomStart)
          .padding(start = 12.dp, end = 12.dp, bottom = bottomContentPadding + 18.dp),
        onClose = { showWarnings = false },
      )
    }
  }

  selectedGroup?.let { group ->
    StudioAppsBottomSheet(
      group = group,
      programName = displayProgramName(programs, group.programId),
      actions = actions,
      programs = programs,
      onSaved = { requestTraffic() },
      onDismiss = { selectedGroup = null },
    )
  }
  selectedVpn?.let { vpn ->
    VpnAppsBottomSheet(
      vpn = vpn,
      programName = displayProgramName(programs, vpn.ownerProgram),
      actions = actions,
      programs = programs,
      onSaved = { requestTraffic() },
      onDismiss = { selectedVpn = null },
    )
  }
}

// ---------------------------------------------------------------------------
// Layout: turn traffic routes into absolute node/edge coordinates (in dp).
// ---------------------------------------------------------------------------

private const val NODE_W = 204f
private const val NODE_H = 96f
private const val BACKEND_W = 188f
private const val BACKEND_H = 70f
private const val BACKEND_GAP = 12f
private const val COL_STEP = 312f
private const val BAND_GAP = 34f
private const val MARGIN_X = 28f
private const val MARGIN_TOP = 118f
private const val MARGIN_BOTTOM = 48f

private fun colX(index: Int): Float = MARGIN_X + index * COL_STEP

@Composable
private fun buildStudioGraph(
  groups: List<StudioAppGroup>,
  vpnItems: List<ApiModels.VpnTraffic>,
  proxyEndpoints: List<ApiModels.TrafficBackendPort>,
  dnscrypt: ApiModels.DnscryptLayer?,
  t2sInstances: List<ApiModels.TrafficT2sInstance>,
  t2sPolls: Map<Int, T2sPollResult>,
  appListLabel: String,
  internetLabel: String,
  appsWord: String,
  primary: Color,
  tertiary: Color,
  vpnColor: Color,
  programName: (String) -> String,
  onOpenGroupApps: (StudioAppGroup) -> Unit,
  onOpenGroupSettings: (StudioAppGroup) -> Unit,
  onOpenVpnApps: (ApiModels.VpnTraffic) -> Unit,
  onOpenVpnSettings: (ApiModels.VpnTraffic) -> Unit,
  onConnectFrom: (String) -> Unit,
): StudioGraph {
  val nodes = mutableListOf<StudioNode>()
  val edges = mutableListOf<StudioEdge>()
  val backendColor = Color(0xFFF59E0B)

  // Programs that actually route through t2s get a dedicated t2s card placed
  // right after the app list (apps -> t2s -> program -> backends -> internet).
  val t2sFronted = setOf("wireproxy", "myproxy", "operaproxy", "tor", "myprogram", "sing-box", "sing-box-lx", "hysteria2")
  fun usesT2s(programId: String): Boolean = normalizeRouteProgramId(programId) in t2sFronted

  val hasAnyBackend = groups.any { g -> g.rules.any { it.backendPorts.isNotEmpty() } } || vpnItems.any { it.proxyEndpoint != null }
  val hasWrappedBackend = groups.any { g -> g.rules.any { rule -> rule.backendPorts.any { it.wrappedPort != null } } }
  val hasT2s = groups.any { usesT2s(it.programId) }
  val dnscryptEnabled = dnscrypt?.enabled == true && dnscrypt.listenPort > 0
  val programCol = if (hasT2s) 2 else 1
  val backendCol = programCol + 1
  val wrapperCol = backendCol + 1
  val egressCol = (if (hasAnyBackend || hasT2s) { if (hasWrappedBackend) wrapperCol else backendCol } else programCol) + 1
  val dnsCol = egressCol
  val internetCol = if (dnscryptEnabled) egressCol + 1 else egressCol
  val internetEntryId = if (dnscryptEnabled) "dnscrypt" else "internet"
  val internetX = colX(internetCol)

  var cursorY = MARGIN_TOP
  var totalBytes = 0L
  var anyActive = false

  val addedBackendNodes = mutableSetOf<String>()
  val routeGroups = groups.groupBy { routeGroupKey(it) }.values.toList()
  val routeProgramNodeByKey = routeGroups.associate { routeGroup ->
    val g = routeGroup.first()
    wrappedProgramKey(normalizeRouteProgramId(g.programId), g.profile) to "prog:${routeGroupKey(g)}"
  }
  val t2sNodeByListenPort = routeGroups.mapNotNull { routeGroup ->
    val g = routeGroup.first()
    if (!usesT2s(g.programId)) return@mapNotNull null
    val rules = routeGroup.flatMap { it.rules }
    val ports = rules.mapNotNull { it.redirectPort }.distinct()
    val instance = findT2sInstanceForGroup(g.copy(rules = rules), ports, t2sInstances) ?: return@mapNotNull null
    if (instance.listenPort <= 0) return@mapNotNull null
    instance.listenPort to "t2s:${instance.webPort}:${routeGroupKey(g)}"
  }.toMap()
  val existingBackendNodeIds = groups
    .flatMap { group -> group.rules.flatMap { it.backendPorts } }
    .map { backendNodeId(it) }
    .toSet()

  routeGroups.forEach { routeGroup ->
    val group = routeGroup.first()
    val routeRules = routeGroup.flatMap { it.rules }
    val showT2s = usesT2s(group.programId)
    val routePorts = routeRules.mapNotNull { it.redirectPort }.distinct()
    val t2sInstance = if (showT2s) findT2sInstanceForGroup(group.copy(rules = routeRules), routePorts, t2sInstances) else null
    val t2sPoll = t2sInstance?.webPort?.let { t2sPolls[it] }
    val t2sBackendAddrs = t2sPoll?.state?.backends.orEmpty()
    val t2sBackendPorts = t2sBackendAddrs.mapNotNull { backendPortFromAddr(it.addr) }.distinct()
    val routeT2sListenPort = t2sInstance?.listenPort ?: 0
    val t2sCascadeByPort = t2sInstances
      .filter { it.listenPort > 0 && it.listenPort != routeT2sListenPort }
      .associateBy { it.listenPort }
    val ruleBackends = routeRules.flatMap { it.backendPorts }
    val allBackends = mergeBackendCards(ruleBackends, proxyEndpoints, t2sBackendPorts)
    val t2sBackendCards = allBackends.filter { backend -> t2sCascadeByPort.containsKey(backend.port) }
    val reusedT2sBackends = t2sBackendCards.filter { backend -> t2sNodeByListenPort.containsKey(backend.port) }.take(6)
    val cascadeBackends = t2sBackendCards.filterNot { backend -> t2sNodeByListenPort.containsKey(backend.port) }.take(6)
    val backends = allBackends.filterNot { backend -> t2sCascadeByPort.containsKey(backend.port) }.take(6)
    val wrappedNodes = backends
      .mapNotNull { wrappedBackendCard(it) }
      .filter { wrapped -> existingWrappedTargetNodeId(wrapped, routeProgramNodeByKey, existingBackendNodeIds, t2sNodeByListenPort, t2sCascadeByPort) == null }
      .distinctBy { wrappedBackendKey(it) }
      .take(4)
    val ruleBytes = routeRules.sumOf { it.bytes }
    val chainBytesOverride = t2sTrafficBytes(t2sPoll)
    val chainBytes = chainBytesOverride ?: ruleBytes
    val active = routeRules.any { it.active } || chainBytes > 0L
    if (active) anyActive = true
    val packets = routeRules.sumOf { it.packets }
    totalBytes += chainBytes
    val accent = semanticAccent(routeRules.firstOrNull()?.semantic.orEmpty())

    val appStackHeight = routeGroup.size * NODE_H + (routeGroup.size - 1).coerceAtLeast(0) * BACKEND_GAP
    val backendNodeCount = backends.size + cascadeBackends.size
    val backendsHeight = if (backendNodeCount == 0) 0f else backendNodeCount * BACKEND_H + (backendNodeCount - 1) * BACKEND_GAP
    val wrappedHeight = if (wrappedNodes.isEmpty()) 0f else wrappedNodes.size * BACKEND_H + (wrappedNodes.size - 1) * BACKEND_GAP
    val bandH = max(max(max(NODE_H, appStackHeight), backendsHeight), wrappedHeight)
    val centerY = cursorY + bandH / 2f
    val rowTopY = centerY - NODE_H / 2f

    val routeKey = routeGroupKey(group)
    val progId = "prog:$routeKey"
    val t2sId = "t2s:${t2sInstance?.webPort ?: 0}:$routeKey"
    val t2sColor = Color(0xFF06B6D4)
    val appStartY = centerY - appStackHeight / 2f

    routeGroup.forEachIndexed { index, appGroup ->
      val appId = "app:${appGroup.key}"
      val appY = appStartY + index * (NODE_H + BACKEND_GAP)
      val appCount = appGroup.rules.mapNotNull { it.uid }.distinct().size
      nodes += StudioNode(
        id = appId,
        x = colX(0), y = appY, w = NODE_W, h = NODE_H,
        title = appListShortTitle(appGroup),
        subtitle = if (appCount > 0) "$appCount $appsWord" else (appGroup.uidFile ?: appListLabel),
        icon = Icons.Filled.Apps, accent = primary, active = appGroup.rules.any { it.active },
        kind = StudioNodeKind.APP, onClick = { onOpenGroupApps(appGroup) },
        warn = appCount == 0,
      )
      if (showT2s) {
        edges += StudioEdge(appId, t2sId, t2sColor, active)
      } else {
        edges += StudioEdge(appId, progId, accent, active)
      }
    }

    if (showT2s) {
      // t2s is the advanced hub: rules are pulled from here toward the program/backends.
      val t2sPorts = routePorts.joinToString(",")
      nodes += StudioNode(
        id = t2sId,
        x = colX(1), y = rowTopY, w = NODE_W, h = NODE_H,
        title = "t2s",
        subtitle = t2sSubtitle(t2sPorts, t2sPoll, t2sInstance),
        icon = Icons.Filled.Hub, accent = t2sColor, active = active,
        // t2s is a routing hub, not a program: tapping it (or its port) opens the
        // "where to direct the connection" picker. It must NOT open program
        // settings — only the program card does that.
        kind = StudioNodeKind.PROGRAM, onClick = { onConnectFrom(t2sId) },
        onPort = { onConnectFrom(t2sId) },
      )
    }
    nodes += StudioNode(
      id = progId,
      x = colX(programCol), y = rowTopY, w = NODE_W, h = NODE_H,
      title = programNodeTitle(programName(group.programId), group.profile),
      subtitle = ruleSummary(routeRules, chainBytesOverride),
      icon = Icons.Filled.CallSplit, accent = accent, active = active,
      kind = StudioNodeKind.PROGRAM, onClick = { onOpenGroupSettings(group) },
      iconRes = programIconRes(normalizeRouteProgramId(group.programId)),
    )
    if (showT2s) {
      edges += StudioEdge(t2sId, progId, accent, active)
      if (shouldShowDirectFallback(t2sPoll)) {
        edges += StudioEdge(t2sId, internetEntryId, Color(0xFFF97316), hasDirectConnections(t2sPoll), StudioEdgeKind.DIRECT_FALLBACK)
      }
    }

    if (backendNodeCount == 0) {
      if (!showT2s) edges += StudioEdge(progId, internetEntryId, tertiary, active)
    } else {
      var by = centerY - backendsHeight / 2f
      reusedT2sBackends.forEach { backend ->
        val targetId = t2sNodeByListenPort[backend.port] ?: return@forEach
        val beActive = backendActive(t2sPoll, backend.port, active)
        edges += StudioEdge(if (showT2s) t2sId else progId, targetId, t2sColor, beActive)
      }
      cascadeBackends.forEach { backend ->
        val target = t2sCascadeByPort[backend.port] ?: return@forEach
        val cId = t2sCascadeNodeId(target, backend.port)
        val beActive = backendActive(t2sPoll, backend.port, active)
        if (addedBackendNodes.add(cId)) {
          nodes += StudioNode(
            id = cId,
            x = colX(backendCol), y = by, w = BACKEND_W, h = BACKEND_H,
            title = "t2s",
            subtitle = t2sCascadeSubtitle(target, backend.port),
            icon = Icons.Filled.Hub, accent = t2sColor, active = beActive,
            kind = StudioNodeKind.BACKEND, onClick = null,
          )
          by += BACKEND_H + BACKEND_GAP
        }
        edges += StudioEdge(if (showT2s) t2sId else progId, cId, t2sColor, beActive)
      }
      backends.forEach { backend ->
        val bId = backendNodeId(backend)
        if (addedBackendNodes.add(bId)) {
          nodes += StudioNode(
            id = bId,
            x = colX(backendCol), y = by, w = BACKEND_W, h = BACKEND_H,
            title = backend.label.ifBlank { "${backend.host ?: "127.0.0.1"}:${backend.port}" },
            subtitle = listOfNotNull(backend.programId, backend.profile, backend.server)
              .joinToString(" / ").ifBlank { "SOCKS5 ${backend.host ?: "127.0.0.1"}:${backend.port}" },
            icon = Icons.Filled.CallSplit, accent = backendColor, active = backendActive(t2sPoll, backend.port, active),
            kind = StudioNodeKind.BACKEND, onClick = null,
            iconRes = programIconRes(normalizeRouteProgramId(backend.programId.orEmpty())),
          )
          by += BACKEND_H + BACKEND_GAP
        }
        val beActive = backendActive(t2sPoll, backend.port, active)
        edges += StudioEdge(if (showT2s) t2sId else progId, bId, backendColor, beActive)
        val wrapped = wrappedBackendCard(backend)
        if (wrapped == null) {
          edges += StudioEdge(bId, internetEntryId, tertiary, beActive)
        }
      }
      if (wrappedNodes.isNotEmpty()) {
        var wy = centerY - wrappedHeight / 2f
        wrappedNodes.forEach { wrapped ->
          val nodeId = wrappedBackendNodeId(wrapped)
          val wrappedPort = wrapped.port
          if (addedBackendNodes.add(nodeId)) {
            nodes += StudioNode(
              id = nodeId,
              x = colX(wrapperCol), y = wy, w = BACKEND_W, h = BACKEND_H,
              title = wrapped.label.ifBlank { "SOCKS5 ${wrapped.host ?: "127.0.0.1"}:$wrappedPort" },
              subtitle = listOfNotNull(wrapped.programId, wrapped.profile, wrapped.server)
                .joinToString(" / ").ifBlank { "SOCKS5 ${wrapped.host ?: "127.0.0.1"}:$wrappedPort" },
              icon = Icons.Filled.CallSplit, accent = backendColor, active = active,
              kind = StudioNodeKind.BACKEND, onClick = null,
              iconRes = programIconRes(normalizeRouteProgramId(wrapped.programId.orEmpty())),
            )
            wy += BACKEND_H + BACKEND_GAP
          }
          edges += StudioEdge(nodeId, internetEntryId, tertiary, active)
        }
      }
      backends.forEach { backend ->
        val wrapped = wrappedBackendCard(backend) ?: return@forEach
        val targetId = existingWrappedTargetNodeId(wrapped, routeProgramNodeByKey, existingBackendNodeIds, t2sNodeByListenPort, t2sCascadeByPort) ?: wrappedBackendNodeId(wrapped)
        edges += StudioEdge(backendNodeId(backend), targetId, backendColor, backendActive(t2sPoll, backend.port, active))
      }
    }

    // Ignore unused locals warning for packets: surfaced via node subtitles.
    if (packets < 0L) anyActive = anyActive
    cursorY += bandH + BAND_GAP
  }

  vpnItems.forEach { vpn ->
    val active = vpn.totalBytes > 0L
    if (active) anyActive = true
    totalBytes += vpn.totalBytes
    val endpoint = vpn.proxyEndpoint
    val bandH = if (endpoint == null) NODE_H else max(NODE_H, BACKEND_H)
    val centerY = cursorY + bandH / 2f
    val rowTopY = centerY - NODE_H / 2f
    val key = "${vpn.ownerProgram}:${vpn.profile}:${vpn.tun}"
    val appId = "vpnapp:$key"
    val progId = "vpn:$key"
    nodes += StudioNode(
      id = appId,
      x = colX(0), y = rowTopY, w = NODE_W, h = NODE_H,
      title = vpnAppListTitle(vpn),
      subtitle = if (vpn.apps.isNotEmpty()) "${vpn.apps.size} $appsWord" else appListLabel,
      icon = Icons.Filled.Apps, accent = primary, active = active,
      kind = StudioNodeKind.APP, onClick = { onOpenVpnApps(vpn) },
    )
    nodes += StudioNode(
      id = progId,
      x = colX(programCol), y = rowTopY, w = NODE_W, h = NODE_H,
      title = "${programName(vpn.ownerProgram)} / ${vpn.profile}",
      subtitle = "netId ${vpn.netid} • ${vpn.tun} • ↓${formatBytes(vpn.rxBytes)} ↑${formatBytes(vpn.txBytes)}",
      icon = Icons.Filled.VpnKey, accent = vpnColor, active = active,
      kind = StudioNodeKind.VPN, onClick = { onOpenVpnSettings(vpn) },
      iconRes = programIconRes(normalizeRouteProgramId(vpn.ownerProgram)),
    )
    edges += StudioEdge(appId, progId, vpnColor, active)
    if (endpoint != null) {
      val bId = backendNodeId(endpoint)
      if (addedBackendNodes.add(bId)) {
        nodes += StudioNode(
          id = bId,
          x = colX(backendCol), y = centerY - BACKEND_H / 2f, w = BACKEND_W, h = BACKEND_H,
          title = endpoint.label.ifBlank { "${endpoint.host ?: "127.0.0.1"}:${endpoint.port}" },
          subtitle = listOfNotNull(endpoint.programId, endpoint.profile, endpoint.server)
            .joinToString(" / ").ifBlank { "Proxy ${endpoint.host ?: "127.0.0.1"}:${endpoint.port}" },
          icon = Icons.Filled.CallSplit, accent = backendColor, active = active,
          kind = StudioNodeKind.BACKEND, onClick = null,
          iconRes = programIconRes(normalizeRouteProgramId(endpoint.programId.orEmpty())),
        )
      }
      edges += StudioEdge(progId, bId, backendColor, active)
      edges += StudioEdge(bId, internetEntryId, tertiary, active)
    } else {
      edges += StudioEdge(progId, internetEntryId, tertiary, active)
    }
    cursorY += bandH + BAND_GAP
  }

  val contentBottom = (cursorY - BAND_GAP).coerceAtLeast(MARGIN_TOP + NODE_H)
  val internetY = MARGIN_TOP + (contentBottom - MARGIN_TOP) / 2f - NODE_H / 2f
  if (dnscryptEnabled) {
    nodes += StudioNode(
      id = "dnscrypt",
      x = colX(dnsCol), y = internetY, w = NODE_W, h = NODE_H,
      title = "DNSCrypt",
      subtitle = dnscrypt?.label?.ifBlank { "global DNS capture" } ?: "global DNS capture",
      icon = Icons.Filled.Hub, accent = Color(0xFF8B5CF6), active = anyActive,
      kind = StudioNodeKind.GLOBAL, onClick = null,
      iconRes = programIconRes("dnscrypt"),
    )
    edges += StudioEdge("dnscrypt", "internet", Color(0xFF8B5CF6), anyActive)
  }
  nodes += StudioNode(
    id = "internet",
    x = internetX, y = internetY, w = NODE_W, h = NODE_H,
    title = internetLabel,
    subtitle = formatBytes(totalBytes),
    icon = Icons.Filled.Cloud, accent = tertiary, active = anyActive,
    kind = StudioNodeKind.INTERNET, onClick = null,
  )

  val width = internetX + NODE_W + MARGIN_X
  val height = contentBottom + MARGIN_BOTTOM
  return StudioGraph(nodes = nodes, edges = edges, width = width, height = height)
}

private fun findT2sInstanceForGroup(
  group: StudioAppGroup,
  routePorts: List<Int>,
  instances: List<ApiModels.TrafficT2sInstance>,
): ApiModels.TrafficT2sInstance? {
  return instances.firstOrNull { it.listenPort in routePorts }
    ?: instances.firstOrNull { normalizeRouteProgramId(it.program) == normalizeRouteProgramId(group.programId) && (group.profile.isNullOrBlank() || it.profile == group.profile) }
}

private fun backendPortFromAddr(addr: String): Int? = addr.substringAfterLast(':', "").toIntOrNull()

private fun mergeBackendCards(
  ruleBackends: List<ApiModels.TrafficBackendPort>,
  proxyEndpoints: List<ApiModels.TrafficBackendPort>,
  t2sBackendPorts: List<Int>,
): List<ApiModels.TrafficBackendPort> {
  val byPort = LinkedHashMap<Int, ApiModels.TrafficBackendPort>()
  (ruleBackends + t2sBackendPorts.mapNotNull { port -> proxyEndpoints.firstOrNull { it.port == port } ?: ApiModels.TrafficBackendPort(port = port, label = "127.0.0.1:$port") }).forEach { backend ->
    if (backend.port > 0) byPort.putIfAbsent(backend.port, backend)
  }
  return byPort.values.toList()
}

private fun backendNodeId(backend: ApiModels.TrafficBackendPort): String {
  val p = normalizeRouteProgramId(backend.programId.orEmpty()).ifBlank { "port" }
  val profile = backend.profile.orEmpty().ifBlank { "default" }
  val server = backend.server.orEmpty().ifBlank { backend.port.toString() }
  val host = backend.host.orEmpty().ifBlank { "127.0.0.1" }
  return "backend:$p:$profile:$server:$host:${backend.port}"
}

private fun wrappedBackendCard(backend: ApiModels.TrafficBackendPort): ApiModels.TrafficBackendPort? {
  val port = backend.wrappedPort ?: return null
  if (port <= 0) return null
  val host = backend.wrappedHost?.ifBlank { null } ?: "127.0.0.1"
  return ApiModels.TrafficBackendPort(
    port = port,
    label = backend.wrappedLabel.orEmpty().ifBlank { "SOCKS5 $host:$port" },
    host = host,
    programId = backend.wrappedProgramId,
    profile = backend.wrappedProfile,
    server = backend.wrappedServer,
  )
}

private fun wrappedBackendKey(backend: ApiModels.TrafficBackendPort): String =
  listOf(normalizeLocalHost(backend.host), backend.port.toString(), normalizeRouteProgramId(backend.programId.orEmpty()), backend.profile.orEmpty(), backend.server.orEmpty()).joinToString("|")

private fun wrappedBackendNodeId(backend: ApiModels.TrafficBackendPort): String = "wrapped:${wrappedBackendKey(backend)}"

private fun normalizeLocalHost(host: String?): String = when (host.orEmpty().trim().lowercase()) {
  "", "127.0.0.1", "localhost", "::1", "0.0.0.0" -> "127.0.0.1"
  else -> host.orEmpty().trim().lowercase()
}

private fun wrappedProgramKey(programId: String?, profile: String?): String =
  listOf(normalizeRouteProgramId(programId.orEmpty()), profile.orEmpty()).joinToString("|")

private fun existingWrappedTargetNodeId(
  wrapped: ApiModels.TrafficBackendPort,
  routeProgramNodeByKey: Map<String, String>,
  existingBackendNodeIds: Set<String>,
  t2sNodeByListenPort: Map<Int, String>,
  t2sCascadeByPort: Map<Int, ApiModels.TrafficT2sInstance>,
): String? {
  t2sNodeByListenPort[wrapped.port]?.let { return it }
  t2sCascadeByPort[wrapped.port]?.let { return t2sCascadeNodeId(it, wrapped.port) }
  val program = normalizeRouteProgramId(wrapped.programId.orEmpty())
  if (program.isNotBlank()) {
    routeProgramNodeByKey[wrappedProgramKey(program, wrapped.profile)]?.let { return it }
  }
  val backendId = backendNodeId(wrapped)
  if (backendId in existingBackendNodeIds) return backendId
  return null
}

private fun t2sCascadeNodeId(instance: ApiModels.TrafficT2sInstance, port: Int): String =
  "t2s-cascade:${instance.webPort}:$port:${instance.instanceId}"

private fun t2sCascadeSubtitle(instance: ApiModels.TrafficT2sInstance, port: Int): String {
  val owner = listOf(instance.program, instance.profile).filter { it.isNotBlank() }.joinToString(" / ")
  val mode = instance.backendMode.ifBlank { "balance" }
  return listOf(owner.ifBlank { instance.scope.ifBlank { "cascade" } }, "in :$port", mode).joinToString(" • ")
}

private fun backendActive(poll: T2sPollResult?, port: Int, fallback: Boolean): Boolean {
  if (poll == null) return fallback
  return poll.state.backends.any { backendPortFromAddr(it.addr) == port && it.healthy }
}

private fun hasDirectConnections(poll: T2sPollResult?): Boolean = poll?.state?.connections?.any {
  it.mode.equals("direct", ignoreCase = true) || it.mode.equals("transparent", ignoreCase = true)
} == true

private fun shouldShowDirectFallback(poll: T2sPollResult?): Boolean {
  val state = poll?.state ?: return false
  val hasGreen = state.backends.any { it.healthy }
  return !hasGreen || hasDirectConnections(poll)
}

@Composable
private fun t2sSubtitle(ports: String, poll: T2sPollResult?, meta: ApiModels.TrafficT2sInstance?): String {
  val mode = poll?.state?.runtime?.backendMode?.ifBlank { meta?.backendMode.orEmpty() }.orEmpty().ifBlank { "balance" }
  val backends = poll?.state?.backends.orEmpty()
  val green = backends.count { it.healthy }
  val direct = hasDirectConnections(poll)
  val base = if (ports.isNotBlank()) {
    stringResource(R.string.construction_studio_t2s_port, ports)
  } else {
    stringResource(R.string.construction_studio_t2s_advanced_node)
  }
  return when {
    poll == null -> stringResource(R.string.construction_studio_t2s_mode_only, base, mode)
    backends.isEmpty() -> stringResource(R.string.construction_studio_t2s_no_backend, base)
    green == 0 -> stringResource(R.string.construction_studio_t2s_all_backend_red, base)
    direct -> stringResource(R.string.construction_studio_t2s_direct_active, base, green, backends.size)
    else -> stringResource(R.string.construction_studio_t2s_mode_green, base, mode, green, backends.size)
  }
}

private fun programColor(programId: String): Color = when (normalizeRouteProgramId(programId)) {
  "mihomo" -> Color(0xFF8B5CF6)
  "mieru" -> Color(0xFF14B8A6)
  "sing-box" -> Color(0xFF3B82F6)
  "sing-box-lx" -> Color(0xFF6366F1)
  "hysteria2" -> Color(0xFFFFBC00)
  "wireproxy" -> Color(0xFF22C55E)
  "tor" -> Color(0xFF7C3AED)
  "operaproxy" -> Color(0xFFEF4444)
  "myprogram" -> Color(0xFFF97316)
  else -> Color(0xFFF59E0B)
}

@Composable
private fun StudioEdgeCanvas(
  width: Float,
  height: Float,
  edges: List<StudioRenderedEdge>,
  nodeMap: Map<String, StudioNode>,
  phase: Float,
  buildProgress: Float,
) {
  val portRing = MaterialTheme.colorScheme.background
  Canvas(modifier = Modifier.size(width.dp, height.dp)) {
    edges.forEach { rendered ->
      val edge = rendered.edge
      val from = nodeMap[edge.fromId] ?: return@forEach
      val to = nodeMap[edge.toId] ?: return@forEach
      val sx = (from.x + from.w).dp.toPx()
      val sy = (from.y + from.h / 2f).dp.toPx()
      val ex = to.x.dp.toPx()
      val ey = (to.y + to.h / 2f).dp.toPx()
      // Always bow out horizontally so lines stay curved and route around cards
      // instead of collapsing into a straight line under them when cards are moved.
      val dx = max(abs(ex - sx) * 0.5f, 90f)
      val path = Path().apply {
        moveTo(sx, sy)
        cubicTo(sx + dx, sy, ex - dx, ey, ex, ey)
      }
      val grey = Color(0xFF64748B)
      val inactiveAlpha = if (edge.kind == StudioEdgeKind.DIRECT_FALLBACK) 0.86f else 0.78f
      val build = buildProgress.coerceIn(0f, 1f)
      val reveal = (rendered.reveal * build).coerceIn(0f, 1f)
      val measure = android.graphics.PathMeasure(path.asAndroidPath(), false)
      val baseSegment = android.graphics.Path()
      if (rendered.exiting) {
        // Connection removal breaks from the left side.
        measure.getSegment(measure.length * (1f - reveal), measure.length, baseSegment, true)
      } else {
        // Connection creation grows from the left side.
        measure.getSegment(0f, measure.length * reveal, baseSegment, true)
      }
      val baseColor = if (edge.kind == StudioEdgeKind.DIRECT_FALLBACK) edge.accent.copy(alpha = inactiveAlpha) else grey.copy(alpha = inactiveAlpha)
      drawPath(
        path = baseSegment.asComposePath(),
        color = baseColor,
        style = Stroke(
          width = if (edge.kind == StudioEdgeKind.DIRECT_FALLBACK) 3.8f else 3.2f,
          cap = StrokeCap.Round,
        ),
      )

      val activeLevel = rendered.activeLevel.coerceIn(0f, 1f)
      val activeReveal = (rendered.activeReveal * build).coerceIn(0f, 1f)
      if (activeLevel > 0.01f && activeReveal > 0.01f && reveal > 0.01f) {
        val activeSegment = android.graphics.Path()
        val lineEnd = measure.length * reveal
        if (rendered.exiting || rendered.activeExiting) {
          // Active dash overlay also breaks from the left.
          measure.getSegment(lineEnd * (1f - activeReveal), lineEnd, activeSegment, true)
        } else {
          // Active dash overlay appears from the left.
          measure.getSegment(0f, lineEnd * activeReveal, activeSegment, true)
        }
        drawPath(
          path = activeSegment.asComposePath(),
          color = edge.accent.copy(alpha = 0.92f * activeLevel),
          style = Stroke(
            width = lerpFloat(if (edge.kind == StudioEdgeKind.DIRECT_FALLBACK) 3.8f else 3.2f, 4.8f, activeLevel),
            cap = StrokeCap.Round,
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(14f, 14f), -phase),
          ),
        )
      }

      if (reveal >= 0.05f) {
        val portColor = if (activeLevel > 0.05f || edge.kind == StudioEdgeKind.DIRECT_FALLBACK) edge.accent else grey
        val portRadius = lerpFloat(6f, 7f, activeLevel)
        val portAlpha = reveal.coerceIn(0f, 1f)
        drawCircle(color = portRing.copy(alpha = portAlpha), radius = portRadius + 2.5f, center = Offset(sx, sy))
        drawCircle(color = portColor.copy(alpha = portAlpha), radius = portRadius, center = Offset(sx, sy))
        drawCircle(color = portRing.copy(alpha = portAlpha), radius = portRadius + 2.5f, center = Offset(ex, ey))
        drawCircle(color = portColor.copy(alpha = portAlpha), radius = portRadius, center = Offset(ex, ey))
      }
    }
  }
}

@Composable
private fun StudioGraphNode(node: StudioNode) {
  val shape = RoundedCornerShape(20.dp)
  // Active cards gently "breathe" via a pulsing border alpha.
  val pulseT = rememberInfiniteTransition(label = "pulse")
  val pulseAlpha by pulseT.animateFloat(
    initialValue = 0.42f,
    targetValue = 0.85f,
    animationSpec = infiniteRepeatable(tween(1100, easing = FastOutSlowInEasing), RepeatMode.Reverse),
    label = "pulseAlpha",
  )
  val border = BorderStroke(
    if (node.active) 1.5.dp else 1.dp,
    node.accent.copy(alpha = if (node.active) pulseAlpha else 0.26f),
  )
  val container = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f)
  val body: @Composable () -> Unit = {
    Row(
      modifier = Modifier.fillMaxSize().padding(12.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Surface(shape = RoundedCornerShape(14.dp), color = node.accent.copy(alpha = 0.16f), contentColor = node.accent) {
        if (node.iconRes != null) {
          Icon(painterResource(node.iconRes), contentDescription = null, modifier = Modifier.padding(8.dp).size(20.dp), tint = node.accent)
        } else {
          Icon(node.icon, contentDescription = null, modifier = Modifier.padding(8.dp).size(20.dp))
        }
      }
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(node.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(node.subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.62f), maxLines = 2, overflow = TextOverflow.Ellipsis)
      }
      if (node.warn) {
        Box(Modifier.size(18.dp).clip(CircleShape).background(Color(0xFFF59E0B)), contentAlignment = Alignment.Center) {
          Text("!", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = Color.Black)
        }
      } else if (node.active) {
        Box(Modifier.size(9.dp).clip(CircleShape).background(node.accent))
      }
    }
  }
  Box(modifier = Modifier.size(node.w.dp, node.h.dp)) {
    if (node.onClick != null) {
      Surface(modifier = Modifier.fillMaxSize(), shape = shape, color = container, border = border, onClick = node.onClick) { body() }
    } else {
      Surface(modifier = Modifier.fillMaxSize(), shape = shape, color = container, border = border) { body() }
    }
    if (node.onPort != null) {
      // Tappable output port (replaces drag-to-connect); sits on the right edge.
      Box(
        modifier = Modifier
          .align(Alignment.CenterEnd)
          .offset(x = 11.dp)
          .size(22.dp)
          .clip(CircleShape)
          .background(MaterialTheme.colorScheme.surface)
          .clickable(onClick = node.onPort),
        contentAlignment = Alignment.Center,
      ) {
        Box(Modifier.size(15.dp).clip(CircleShape).background(node.accent))
      }
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StudioConnectSheet(
  from: StudioNode,
  candidates: List<ApiModels.ConstructionProxyEndpointCandidate>,
  proxyEndpoints: List<ApiModels.TrafficBackendPort>,
  connectedAddrs: Set<String>,
  onDismiss: () -> Unit,
  onPick: (ApiModels.ConstructionProxyEndpointCandidate) -> Unit,
) {
  val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
  ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 18.dp)
        .padding(bottom = 24.dp)
        .verticalScroll(rememberScrollState()),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Text(stringResource(R.string.construction_studio_connect_picker_title, from.title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
      Text(
        stringResource(R.string.construction_studio_connect_picker_desc),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.66f),
      )
      if (candidates.isEmpty()) {
        Text(stringResource(R.string.construction_studio_connect_picker_empty), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
      }
      candidates.forEach { endpoint ->
        val connected = constructionEndpointAddress(endpoint) in connectedAddrs
        val accent = programColor(endpoint.programId)
        Surface(
          modifier = Modifier.fillMaxWidth(),
          shape = RoundedCornerShape(14.dp),
          color = if (connected) accent.copy(alpha = 0.14f) else if (!endpoint.running) Color(0xFFF97316).copy(alpha = 0.10f) else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
          border = if (connected) BorderStroke(1.dp, accent.copy(alpha = 0.55f)) else if (!endpoint.running) BorderStroke(1.dp, Color(0xFFF97316).copy(alpha = 0.45f)) else null,
          onClick = { onPick(endpoint) },
        ) {
          Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            Surface(shape = RoundedCornerShape(12.dp), color = accent.copy(alpha = 0.16f), contentColor = accent) {
              val iconRes = programIconRes(normalizeRouteProgramId(endpoint.programId))
              if (normalizeRouteProgramId(endpoint.programId) == "t2s") {
                Icon(Icons.Filled.Hub, contentDescription = null, modifier = Modifier.padding(7.dp).size(18.dp))
              } else if (iconRes != null) {
                Icon(painterResource(iconRes), contentDescription = null, modifier = Modifier.padding(7.dp).size(18.dp), tint = accent)
              } else {
                Icon(Icons.Filled.CallSplit, contentDescription = null, modifier = Modifier.padding(7.dp).size(18.dp))
              }
            }
            Column(Modifier.weight(1f)) {
              Text(constructionEndpointTitle(endpoint, proxyEndpoints), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
              Text(constructionEndpointSubtitle(endpoint, connected, proxyEndpoints), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f), maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (connected) {
              Box(Modifier.size(22.dp).clip(CircleShape).background(accent), contentAlignment = Alignment.Center) {
                Text("✓", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = Color.White)
              }
            }
          }
        }
      }
    }
  }
}

private fun constructionEndpointSupportsProtocol(kind: String, protocol: String?): Boolean =
  when (val normalized = kind.lowercase()) {
    "mixed" -> protocol == "socks5" || protocol == "http"
    "t2s" -> protocol == "socks5" // This is the input, not the instance's upstream.
    else -> protocol == normalized
  }

private fun constructionEndpointAddress(endpoint: ApiModels.ConstructionProxyEndpointCandidate): String {
  val host = endpoint.host.ifBlank { "127.0.0.1" }.removeSurrounding("[", "]")
  return if (':' in host) "[$host]:${endpoint.port}" else "$host:${endpoint.port}"
}

private fun isConfiguredH3Endpoint(endpoint: ApiModels.ConstructionProxyEndpointCandidate): Boolean =
  endpoint.programId == "myproxy" && endpoint.kind == "h3"

private fun canAddConstructionEndpoint(endpoint: ApiModels.ConstructionProxyEndpointCandidate): Boolean =
  endpoint.running || isConfiguredH3Endpoint(endpoint)

private fun mergeConstructionCandidates(
  candidates: List<ApiModels.ConstructionProxyEndpointCandidate>,
  connectedAddrs: Set<String>,
  proxyEndpoints: List<ApiModels.TrafficBackendPort>,
  sourceT2sListenPort: Int?,
  sourceProtocol: String?,
): List<ApiModels.ConstructionProxyEndpointCandidate> {
  val byAddr = LinkedHashMap<String, ApiModels.ConstructionProxyEndpointCandidate>()
  fun putBest(candidate: ApiModels.ConstructionProxyEndpointCandidate) {
    val key = constructionEndpointAddress(candidate)
    val prev = byAddr[key]
    if (prev == null || constructionCandidatePriority(candidate) < constructionCandidatePriority(prev)) {
      byAddr[key] = candidate
    }
  }
  candidates
    .asSequence()
    .filter { it.enabled }
    .filterNot { normalizeRouteProgramId(it.programId) == "t2s" && sourceT2sListenPort != null && it.port == sourceT2sListenPort }
    .filter { candidate ->
      constructionEndpointSupportsProtocol(candidate.kind, sourceProtocol) &&
        (canAddConstructionEndpoint(candidate) || constructionEndpointAddress(candidate) in connectedAddrs)
    }
    .forEach(::putBest)
  return byAddr.values
    .sortedWith(compareBy<ApiModels.ConstructionProxyEndpointCandidate> { !it.running }.thenBy { constructionEndpointTitle(it, proxyEndpoints) }.thenBy { it.port })
}

private fun constructionCandidatePriority(candidate: ApiModels.ConstructionProxyEndpointCandidate): Int {
  val program = normalizeRouteProgramId(candidate.programId)
  return when {
    candidate.running && program != "myproxy" -> 0
    candidate.running -> 1
    else -> 8
  }
}

private fun constructionEndpointTitle(
  endpoint: ApiModels.ConstructionProxyEndpointCandidate,
  proxyEndpoints: List<ApiModels.TrafficBackendPort>,
): String {
  if (normalizeRouteProgramId(endpoint.programId) == "t2s") {
    return endpoint.label.ifBlank { "t2s :${endpoint.port}" }
  }
  val resolved = resolveProxyEndpointForDisplay(endpoint, proxyEndpoints)
  val label = resolved?.label?.takeIf { it.isNotBlank() }
  if (label != null) return label
  return listOfNotNull(endpoint.profile, endpoint.server?.let(::constructionServerDisplayName))
    .joinToString(" / ")
    .ifBlank { endpoint.label.ifBlank { constructionEndpointAddress(endpoint) } }
}

@Composable
private fun constructionEndpointSubtitle(
  endpoint: ApiModels.ConstructionProxyEndpointCandidate,
  connected: Boolean,
  proxyEndpoints: List<ApiModels.TrafficBackendPort>,
): String {
  if (normalizeRouteProgramId(endpoint.programId) == "t2s") {
    val source = listOfNotNull(endpoint.server, endpoint.profile).joinToString(" / ").ifBlank { endpoint.kind }
    val parts = mutableListOf<String>()
    parts += "t2s cascade"
    if (source.isNotBlank()) parts += source
    parts += constructionEndpointAddress(endpoint)
    parts += when {
      connected -> stringResource(R.string.construction_studio_endpoint_status_connected)
      endpoint.running -> stringResource(R.string.construction_studio_endpoint_status_running)
      else -> stringResource(R.string.construction_studio_endpoint_status_unavailable)
    }
    return parts.joinToString(" • ")
  }
  val resolved = resolveProxyEndpointForDisplay(endpoint, proxyEndpoints)
  val source = listOfNotNull(endpoint.programId, endpoint.profile)
    .joinToString(" / ")
    .ifBlank { endpoint.kind }
  val endpointName = if (resolved != null && !sameEndpointIdentity(endpoint, resolved)) "via $source" else source
  val parts = mutableListOf<String>()
  parts += endpointName
  parts += constructionEndpointAddress(endpoint)
  parts += when {
    connected -> stringResource(R.string.construction_studio_endpoint_status_connected)
    endpoint.running -> stringResource(R.string.construction_studio_endpoint_status_running)
    isConfiguredH3Endpoint(endpoint) -> stringResource(R.string.construction_studio_endpoint_status_unverified)
    else -> stringResource(R.string.construction_studio_endpoint_status_unavailable)
  }
  return parts.joinToString(" • ")
}

private fun resolveProxyEndpointForDisplay(
  endpoint: ApiModels.ConstructionProxyEndpointCandidate,
  proxyEndpoints: List<ApiModels.TrafficBackendPort>,
): ApiModels.TrafficBackendPort? {
  if (proxyEndpoints.isEmpty()) return null
  return proxyEndpoints.firstOrNull { it.port == endpoint.port && !sameEndpointIdentity(endpoint, it) }
    ?: proxyEndpoints.firstOrNull { it.port == endpoint.port }
}

private fun sameEndpointIdentity(endpoint: ApiModels.ConstructionProxyEndpointCandidate, backend: ApiModels.TrafficBackendPort): Boolean {
  return normalizeRouteProgramId(endpoint.programId) == normalizeRouteProgramId(backend.programId.orEmpty()) &&
    endpoint.profile.orEmpty() == backend.profile.orEmpty() &&
    endpoint.server.orEmpty() == backend.server.orEmpty()
}

private fun constructionServerDisplayName(server: String): String = when (server) {
  "mixed_port" -> "Mixed"
  "socks5_port", "SocksPort" -> "SOCKS5"
  "upstream" -> "Upstream"
  "t2s_ports" -> "t2s port"
  else -> if (server.startsWith("opera-proxy-")) "Opera proxy ${server.removePrefix("opera-proxy-")}" else server
}

@Composable
private fun StudioTopBar(
  modifier: Modifier,
  report: ApiModels.TrafficReport,
  loading: Boolean,
  activeRules: Int,
  totalRules: Int,
  vpnCount: Int,
  warningCount: Int,
  onToggleWarnings: () -> Unit,
) {
  val busy = report.busy || report.preparing
  Surface(
    modifier = modifier,
    shape = RoundedCornerShape(22.dp),
    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.86f),
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.22f)),
  ) {
    Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f), contentColor = MaterialTheme.colorScheme.primary) {
          Icon(Icons.Filled.Timeline, contentDescription = null, modifier = Modifier.padding(8.dp).size(20.dp))
        }
        Text(
          stringResource(R.string.construction_studio_title),
          style = MaterialTheme.typography.titleMedium,
          fontWeight = FontWeight.Bold,
          modifier = Modifier.weight(1f),
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        if (loading || busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.5.dp)
        if (warningCount > 0) {
          Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f),
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
            onClick = onToggleWarnings,
          ) {
            Row(Modifier.padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
              Icon(Icons.Filled.Warning, contentDescription = null, modifier = Modifier.size(15.dp))
              Text(warningCount.toString(), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
            }
          }
        }
      }
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        StudioMetricPill(stringResource(R.string.construction_studio_rules), totalRules.toString())
        StudioMetricPill(stringResource(R.string.construction_studio_active), activeRules.toString())
        StudioMetricPill(stringResource(R.string.construction_studio_metric_vpn), vpnCount.toString())
      }
      val status = when {
        busy -> report.message.ifBlank { stringResource(R.string.construction_studio_preparing) }
        report.error.isNotBlank() -> report.error
        else -> stringResource(R.string.construction_studio_auto_refresh_hint)
      }
      Text(
        status,
        style = MaterialTheme.typography.labelSmall,
        color = if (busy) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.66f),
        fontWeight = if (busy) FontWeight.SemiBold else FontWeight.Normal,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
      )
    }
  }
}

@Composable
private fun StudioMetricPill(label: String, value: String) {
  Surface(
    shape = RoundedCornerShape(12.dp),
    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
  ) {
    Text(
      "$label: $value",
      modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
      style = MaterialTheme.typography.labelMedium,
      fontWeight = FontWeight.SemiBold,
    )
  }
}

@Composable
private fun StudioZoomControls(
  modifier: Modifier,
  onZoomIn: () -> Unit,
  onZoomOut: () -> Unit,
  onReset: () -> Unit,
) {
  Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
    StudioZoomButton("+", onZoomIn)
    StudioZoomButton("−", onZoomOut)
    StudioZoomButton("⤢", onReset)
  }
}

@Composable
private fun StudioZoomButton(symbol: String, onClick: () -> Unit) {
  Surface(
    shape = CircleShape,
    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.30f)),
    onClick = onClick,
  ) {
    Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
      Text(symbol, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
    }
  }
}

@Composable
private fun StudioSearchControl(
  modifier: Modifier,
  expanded: Boolean,
  nodes: List<StudioNode>,
  onToggle: () -> Unit,
  onPick: (StudioNode) -> Unit,
) {
  Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
    if (expanded) {
      Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)),
        modifier = Modifier.widthIn(max = 280.dp),
      ) {
        Column(
          Modifier.padding(8.dp).heightIn(max = 280.dp).verticalScroll(rememberScrollState()),
          verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          if (nodes.isEmpty()) {
            Text(
              stringResource(R.string.construction_studio_no_cards),
              modifier = Modifier.padding(8.dp),
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
            )
          } else {
            nodes.forEach { node ->
              Surface(
                shape = RoundedCornerShape(12.dp),
                color = Color.Transparent,
                onClick = { onPick(node) },
                modifier = Modifier.fillMaxWidth(),
              ) {
                Row(
                  Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                  Box(Modifier.size(8.dp).clip(CircleShape).background(node.accent))
                  Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(node.title, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(node.subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                  }
                }
              }
            }
          }
        }
      }
    }
    Surface(
      shape = CircleShape,
      color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
      border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.30f)),
      onClick = onToggle,
    ) {
      Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
        Icon(if (expanded) Icons.Filled.Close else Icons.Filled.Search, contentDescription = null)
      }
    }
  }
}

@Composable
private fun StudioEmptyOverlay(modifier: Modifier) {
  Surface(
    modifier = modifier.widthIn(max = 320.dp),
    shape = RoundedCornerShape(22.dp),
    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.86f),
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.2f)),
  ) {
    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
      Text(stringResource(R.string.construction_studio_empty_title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
      Text(stringResource(R.string.construction_studio_empty_desc), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.68f))
    }
  }
}

@Composable
private fun StudioWarningsOverlay(warnings: List<String>, modifier: Modifier, onClose: () -> Unit) {
  Surface(
    modifier = modifier.widthIn(max = 420.dp),
    shape = RoundedCornerShape(18.dp),
    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.92f),
    contentColor = MaterialTheme.colorScheme.onErrorContainer,
  ) {
    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(Icons.Filled.Warning, contentDescription = null, modifier = Modifier.size(18.dp))
        Text(stringResource(R.string.construction_studio_warnings), fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        Surface(shape = CircleShape, color = Color.Transparent, onClick = onClose) {
          Text("✕", modifier = Modifier.padding(6.dp), fontWeight = FontWeight.Bold)
        }
      }
      warnings.take(5).forEach { Text("• $it", style = MaterialTheme.typography.bodySmall) }
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StudioAppsBottomSheet(
  group: StudioAppGroup,
  programName: String,
  actions: ZdtdActions,
  programs: List<ApiModels.Program>,
  onSaved: () -> Unit,
  onDismiss: () -> Unit,
) {
  val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
  val byUid = remember(group) { group.rules.filter { it.uid != null }.groupBy { it.uid ?: 0 } }
  val iconCache = remember { mutableMapOf<String, ImageBitmap?>() }
  val listState = rememberLazyListState()
  var assignments by remember(group.key) { mutableStateOf<ApiModels.AppAssignmentsState?>(null) }
  var pickerTarget by remember(group.key) { mutableStateOf<ApiModels.AppAssignmentEntry?>(null) }
  var showSinglePicker by remember(group.key) { mutableStateOf(false) }
  var saving by remember { mutableStateOf(false) }
  var saveFailed by remember(group.key) { mutableStateOf(false) }
  var selectedPackages by remember(group.key) { mutableStateOf(groupPackages(group)) }
  val compact = rememberIsCompactWidth() || rememberIsShortHeight()

  LaunchedEffect(group.key) {
    actions.loadAppAssignments { data ->
      assignments = data ?: ApiModels.AppAssignmentsState()
      selectedPackages = editableAssignmentsForGroup(group, data)
        .flatMap { it.packages }
        .toSet()
        .ifEmpty { groupPackages(group) }
    }
  }

  val editableEntries = remember(assignments, group) { editableAssignmentsForGroup(group, assignments) }
  val editablePath = remember(assignments, group) { resolveEditableAppPath(group, assignments) }
  val singleEntry = editableEntries.singleOrNull()
  val singleEditPath = singleEntry?.path ?: editablePath
  val singleEditPackages = singleEntry?.packages ?: selectedPackages
  val canEdit = editableEntries.isNotEmpty() || !editablePath.isNullOrBlank()
  val activePickerPath = pickerTarget?.path ?: singleEditPath?.takeIf { showSinglePicker }
  val activePickerPackages = pickerTarget?.packages ?: singleEditPackages
  val activePickerTitle = pickerTarget?.let { appListTitle(group, studioSlotLabel(it.slot)) } ?: appListTitle(group)

  if (activePickerPath != null) {
    val targetPath = activePickerPath
    AppPickerSheet(
      title = stringResource(R.string.construction_studio_edit_list_title, activePickerTitle),
      path = targetPath,
      actions = actions,
      programs = programs,
      initialSelected = activePickerPackages,
      onDismiss = {
        pickerTarget = null
        showSinglePicker = false
      },
      onSave = { newSel, removalsByPath ->
        pickerTarget = null
        showSinglePicker = false
        saving = true
        saveFailed = false
        val payload = if (newSel.isEmpty()) "" else newSel.sorted().joinToString("\n", postfix = "\n")
        val done: (Boolean) -> Unit = { ok ->
          saving = false
          saveFailed = !ok
          if (ok) {
            selectedPackages = mergeSelectedPackagesAfterSave(editableEntries, targetPath, newSel).ifEmpty { newSel }
            onSaved()
          }
        }
        if (removalsByPath.isEmpty()) {
          actions.saveText(targetPath, payload, done)
        } else {
          actions.saveAppListResolvingConflicts(targetPath, payload, removalsByPath, done)
        }
      },
    )
  }

  ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
    LazyColumn(
      state = listState,
      modifier = Modifier
        .fillMaxWidth()
        .heightIn(max = if (rememberIsShortHeight()) 520.dp else 720.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
      contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
    ) {
      item(key = "header") {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            Column(Modifier.weight(1f)) {
              Text(appListTitle(group), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
              Text(programNodeTitle(programName, group.profile), color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.68f), maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            StudioEditAppsButton(
              compact = compact,
              enabled = canEdit && !saving && editableEntries.size <= 1,
              saving = saving,
              onClick = { showSinglePicker = true },
            )
          }
          if (saveFailed) {
            Text(stringResource(R.string.app_picker_save_failed), color = MaterialTheme.colorScheme.error)
          }
          if (editableEntries.size > 1) {
            Text(
              stringResource(R.string.construction_studio_choose_list_to_edit),
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.58f),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
              editableEntries.forEach { entry ->
                StudioAppListChip(
                  label = studioSlotLabel(entry.slot),
                  enabled = !saving,
                  onClick = { pickerTarget = entry },
                )
              }
            }
          } else if (!canEdit) {
            Text(
              stringResource(R.string.construction_studio_list_path_missing),
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.58f),
            )
          }
        }
      }
      if (byUid.isEmpty()) {
        item(key = "empty") {
          Text(stringResource(R.string.construction_studio_no_apps), color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.68f))
        }
      } else {
        items(byUid.toSortedMap().entries.toList(), key = { it.key }) { (uid, rules) ->
          AppTrafficRow(uid = uid, rules = rules, iconCache = iconCache)
        }
      }
    }
  }
}

@Composable
private fun StudioAppListChip(
  label: String,
  enabled: Boolean,
  onClick: () -> Unit,
) {
  val color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.primary.copy(alpha = 0.28f)
  Surface(
    shape = RoundedCornerShape(999.dp),
    color = color.copy(alpha = 0.14f),
    contentColor = color,
    border = BorderStroke(1.dp, color.copy(alpha = 0.34f)),
    onClick = { if (enabled) onClick() },
  ) {
    Text(
      label,
      modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
      style = MaterialTheme.typography.labelMedium,
      fontWeight = FontWeight.SemiBold,
    )
  }
}

@Composable
private fun StudioEditAppsButton(
  compact: Boolean,
  enabled: Boolean,
  saving: Boolean,
  onClick: () -> Unit,
) {
  val color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.primary.copy(alpha = 0.36f)
  Surface(
    shape = if (compact) CircleShape else RoundedCornerShape(14.dp),
    color = color,
    contentColor = MaterialTheme.colorScheme.onPrimary,
    onClick = { if (enabled) onClick() },
  ) {
    Row(
      modifier = Modifier.padding(horizontal = if (compact) 10.dp else 12.dp, vertical = 9.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
      Icon(Icons.Filled.Settings, contentDescription = null, modifier = Modifier.size(18.dp))
      if (!compact) Text(if (saving) "..." else stringResource(R.string.construction_studio_edit), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VpnAppsBottomSheet(
  vpn: ApiModels.VpnTraffic,
  programName: String,
  actions: ZdtdActions,
  programs: List<ApiModels.Program>,
  onSaved: () -> Unit,
  onDismiss: () -> Unit,
) {
  val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
  val iconCache = remember { mutableMapOf<String, ImageBitmap?>() }
  var showPicker by remember { mutableStateOf(false) }
  var saving by remember { mutableStateOf(false) }
  var saveFailed by remember(vpn.ownerProgram, vpn.profile, vpn.tun) { mutableStateOf(false) }
  var selectedPackages by remember(vpn.ownerProgram, vpn.profile, vpn.tun) { mutableStateOf(vpnPackages(vpn)) }
  val compact = rememberIsCompactWidth() || rememberIsShortHeight()
  val editablePath = remember(vpn.ownerProgram, vpn.profile) { deriveEditableVpnAppPath(vpn) }
  val canEdit = !editablePath.isNullOrBlank()

  if (showPicker && canEdit) {
    val targetPath = editablePath!!
    AppPickerSheet(
      title = stringResource(R.string.construction_studio_edit_list_title, programNodeTitle(programName, vpn.profile.takeIf { it.isNotBlank() })),
      path = targetPath,
      actions = actions,
      programs = programs,
      initialSelected = selectedPackages,
      onDismiss = { showPicker = false },
      onSave = { newSel, removalsByPath ->
        showPicker = false
        saving = true
        saveFailed = false
        val payload = if (newSel.isEmpty()) "" else newSel.sorted().joinToString("\n", postfix = "\n")
        val done: (Boolean) -> Unit = { ok ->
          saving = false
          saveFailed = !ok
          if (ok) {
            selectedPackages = newSel
            onSaved()
          }
        }
        if (removalsByPath.isEmpty()) {
          actions.saveText(targetPath, payload, done)
        } else {
          actions.saveAppListResolvingConflicts(targetPath, payload, removalsByPath, done)
        }
      },
    )
  }

  ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
    LazyColumn(
      modifier = Modifier
        .fillMaxWidth()
        .heightIn(max = if (rememberIsShortHeight()) 520.dp else 720.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
      contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
    ) {
      item(key = "header") {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            Text(
              programNodeTitle(programName, vpn.profile.takeIf { it.isNotBlank() }),
              style = MaterialTheme.typography.titleLarge,
              fontWeight = FontWeight.Bold,
              modifier = Modifier.weight(1f),
              maxLines = 2,
              overflow = TextOverflow.Ellipsis,
            )
            StudioEditAppsButton(
              compact = compact,
              enabled = canEdit && !saving,
              saving = saving,
              onClick = { showPicker = true },
            )
          }
          if (saveFailed) {
            Text(stringResource(R.string.app_picker_save_failed), color = MaterialTheme.colorScheme.error)
          }
          if (!canEdit) {
            Text(
              stringResource(R.string.construction_studio_vpn_list_path_missing),
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.58f),
            )
          }
        }
      }
      if (vpn.apps.isEmpty()) {
        item(key = "empty") {
          Text(stringResource(R.string.construction_studio_no_apps), color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.68f))
        }
      } else {
        items(vpn.apps.sortedBy { it.uid }, key = { it.uid }) { app ->
          VpnAppRow(app = app, iconCache = iconCache)
        }
      }
    }
  }
}

@Composable
private fun VpnAppRow(app: ApiModels.VpnApp, iconCache: MutableMap<String, ImageBitmap?>) {
  val packages = app.packages.ifEmpty { listOfNotNull(app.packageName) }
  Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.48f)).padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
    val firstPackage = packages.firstOrNull()
    if (firstPackage != null) AppIcon(packageName = firstPackage, cache = iconCache) else Surface(shape = CircleShape, color = Color(0xFF22C55E).copy(alpha = 0.16f)) { Text(app.uid.toString().takeLast(2), modifier = Modifier.padding(horizontal = 11.dp, vertical = 8.dp), fontWeight = FontWeight.Bold) }
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
      Text(firstPackage ?: "UID ${app.uid}", fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
      Text("UID ${app.uid}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.62f))
    }
  }
}

@Composable
private fun AppTrafficRow(uid: Int, rules: List<ApiModels.TrafficRuleCounter>, iconCache: MutableMap<String, ImageBitmap?>) {
  val packages = rules.flatMap { it.packages.ifEmpty { listOfNotNull(it.packageName) } }.distinct()
  val packets = rules.sumOf { it.packets }
  val bytes = rules.sumOf { it.bytes }
  val active = packets > 0 || bytes > 0
  Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.48f)).padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
    val firstPackage = packages.firstOrNull()
    if (firstPackage != null) AppIcon(packageName = firstPackage, cache = iconCache) else Surface(shape = CircleShape, color = semanticAccent(rules.firstOrNull()?.semantic.orEmpty()).copy(alpha = 0.16f)) { Text(uid.toString().takeLast(2), modifier = Modifier.padding(horizontal = 11.dp, vertical = 8.dp), fontWeight = FontWeight.Bold) }
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
      Text(firstPackage ?: "UID $uid", fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
      Text("UID $uid • ${rules.joinToString { it.proto ?: it.semantic }}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.62f), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    Column(horizontalAlignment = Alignment.End) {
      Text(formatPackets(packets), fontWeight = FontWeight.SemiBold, color = if (active) Color(0xFF22C55E) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.52f))
      Text(formatBytes(bytes), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.62f))
    }
  }
}

private fun shouldShowStudioRule(rule: ApiModels.TrafficRuleCounter): Boolean {
  if (!rule.actionCounter) return false
  val program = rule.programId.orEmpty().lowercase()
  val chain = rule.chain.uppercase()
  if (program == "blockedquic" || program == "proxyinfo") return false
  if (chain.contains("BLOCKEDQUIC") || chain.contains("PROXYINFO")) return false
  if (rule.semantic == "drop" || rule.semantic == "reject") return false
  return true
}

private fun buildStudioGroups(rules: List<ApiModels.TrafficRuleCounter>): List<StudioAppGroup> {
  return rules
    .filter { it.actionCounter && (it.programId != null || it.uidFile != null) }
    .groupBy { listOf(it.programId.orEmpty(), it.profile.orEmpty(), it.slot.orEmpty(), it.uidFile.orEmpty()).joinToString("|") }
    .map { (key, groupRules) ->
      val first = groupRules.first()
      val slots = groupRules.mapNotNull { it.slot?.trim()?.takeIf(String::isNotEmpty) }.distinct()
      val uidFiles = groupRules.mapNotNull { it.uidFile?.trim()?.takeIf(String::isNotEmpty) }.distinct()
      StudioAppGroup(
        key = key,
        programId = first.programId ?: "unknown",
        profile = first.profile,
        slot = slots.singleOrNull(),
        uidFile = uidFiles.singleOrNull(),
        rules = groupRules,
      )
    }
    .sortedWith(compareBy<StudioAppGroup> { it.programId }.thenBy { it.profile ?: "" })
}

private fun routeGroupKey(group: StudioAppGroup): String =
  listOf(normalizeRouteProgramId(group.programId), group.profile.orEmpty()).joinToString("|")

private fun groupPackages(group: StudioAppGroup): Set<String> =
  group.rules.flatMap { it.packages.ifEmpty { listOfNotNull(it.packageName) } }
    .map { it.trim() }
    .filter { it.isNotEmpty() }
    .toSet()

private fun groupSlots(group: StudioAppGroup): List<String> =
  group.rules.mapNotNull { it.slot?.trim()?.takeIf(String::isNotEmpty) }
    .distinct()

private fun groupUidFiles(group: StudioAppGroup): List<String> =
  group.rules.mapNotNull { it.uidFile?.trim()?.takeIf(String::isNotEmpty) }
    .distinct()

private fun hasMultipleAppLists(group: StudioAppGroup): Boolean =
  groupSlots(group).size > 1 || groupUidFiles(group).size > 1

private fun editableAssignmentsForGroup(group: StudioAppGroup, data: ApiModels.AppAssignmentsState?): List<ApiModels.AppAssignmentEntry> {
  val lists = data?.lists.orEmpty()
  if (lists.isEmpty()) return emptyList()
  val program = normalizeRouteProgramId(group.programId)
  val profile = group.profile.orEmpty()
  val slots = groupSlots(group).map { it.lowercase(Locale.ROOT) }.toSet()
  val uidFiles = groupUidFiles(group)
  return lists.filter { entry ->
    normalizeRouteProgramId(entry.programId) == program &&
      (profile.isBlank() || entry.profile.orEmpty() == profile) &&
      (
        (slots.isNotEmpty() && entry.slot.lowercase(Locale.ROOT) in slots) ||
          uidFiles.any { uidFile -> uidFile.endsWith("/" + entry.path.substringAfterLast('/')) || uidFile.contains(entry.path.substringAfter("working_folder/", entry.path)) }
      )
  }.ifEmpty {
    if (hasMultipleAppLists(group)) emptyList() else listOfNotNull(findAssignmentForGroup(group, data))
  }.distinctBy { it.path }
}

private fun mergeSelectedPackagesAfterSave(entries: List<ApiModels.AppAssignmentEntry>, targetPath: String, newSel: Set<String>): Set<String> =
  entries.flatMap { entry -> if (entry.path == targetPath) newSel else entry.packages }.toSet()

private fun resolveEditableAppPath(group: StudioAppGroup, data: ApiModels.AppAssignmentsState?): String? {
  if (hasMultipleAppLists(group)) return null
  return findAssignmentForGroup(group, data)?.path
    ?: deriveEditableAppPath(group)
    ?: group.uidFile?.let(::uidFileToEditableAppPath)
}

private fun findAssignmentForGroup(group: StudioAppGroup, data: ApiModels.AppAssignmentsState?): ApiModels.AppAssignmentEntry? {
  val lists = data?.lists.orEmpty()
  if (lists.isEmpty()) return null
  if (hasMultipleAppLists(group)) return null
  val program = normalizeRouteProgramId(group.programId)
  val profile = group.profile.orEmpty()
  val uidFile = group.uidFile.orEmpty()
  val expectedSlot = assignmentSlotForKind(appSlotKind(group))
  val sameProgram = lists.filter { entry ->
    normalizeRouteProgramId(entry.programId) == program &&
      (profile.isBlank() || entry.profile.orEmpty() == profile)
  }
  return sameProgram.firstOrNull { entry ->
    entry.slot.lowercase(Locale.ROOT) == expectedSlot
  } ?: lists.firstOrNull { entry ->
    uidFile.isNotBlank() && (uidFile.endsWith("/" + entry.path.substringAfterLast('/')) || uidFile.contains(entry.path.substringAfter("working_folder/", entry.path)))
  }
}

private fun deriveEditableAppPath(group: StudioAppGroup): String? {
  val program = normalizeRouteProgramId(group.programId)
  val profile = group.profile?.takeIf { it.isNotBlank() }
  val kind = appSlotKind(group)
  return when (program) {
    "tor" -> "/api/programs/tor/apps"
    "operaproxy" -> "/api/programs/operaproxy/apps/$kind"
    "urnetwork" -> "/api/programs/urnetwork/apps/$kind"
    "nfqws", "nfqws2", "dpitunnel" -> profile?.let { "/api/programs/$program/profiles/$it/apps/$kind" }
    "byedpi" -> profile?.let { "/api/programs/$program/profiles/$it/apps/user" }
    "sing-box", "sing-box-lx", "hysteria2", "wireproxy", "myproxy", "myprogram", "mihomo", "mieru", "openvpn", "amneziawg", "tun2socks", "myvpn" ->
      profile?.let { "/api/programs/$program/profiles/$it/apps/user" }
    else -> null
  }
}

private fun appSlotKind(group: StudioAppGroup): String {
  val slot = group.slot.orEmpty().lowercase(Locale.ROOT)
  val uidFile = group.uidFile.orEmpty().lowercase(Locale.ROOT)
  return when {
    slot == "mobile" || uidFile.endsWith("mobile_program") -> "mobile"
    slot == "wifi" || uidFile.endsWith("wifi_program") -> "wifi"
    else -> "user"
  }
}

private fun assignmentSlotForKind(kind: String): String = when (kind.lowercase(Locale.ROOT)) {
  "mobile" -> "mobile"
  "wifi" -> "wifi"
  else -> "common"
}

private fun deriveEditableVpnAppPath(vpn: ApiModels.VpnTraffic): String? {
  val program = normalizeRouteProgramId(vpn.ownerProgram)
  val profile = vpn.profile.takeIf { it.isNotBlank() }
  return when (program) {
    "mihomo", "mieru", "hysteria2", "openvpn", "amneziawg", "tun2socks", "myvpn", "sing-box", "sing-box-lx" ->
      profile?.let { "/api/programs/$program/profiles/$it/apps/user" }
    else -> null
  }
}

private fun vpnPackages(vpn: ApiModels.VpnTraffic): Set<String> =
  vpn.apps.flatMap { it.packages.ifEmpty { listOfNotNull(it.packageName) } }
    .map { it.trim() }
    .filter { it.isNotEmpty() }
    .toSet()

private fun uidFileToEditableAppPath(uidFile: String): String? {
  val marker = "working_folder/"
  val idx = uidFile.indexOf(marker)
  if (idx < 0) return null
  val rel = uidFile.substring(idx)
  return when {
    rel.endsWith("/apps_out/user") -> rel.removeSuffix("_out/user").plus("/user")
    rel.contains("/apps_out/") -> rel.replace("/apps_out/", "/apps/")
    rel.contains("/apps/") -> rel
    else -> null
  }
}

private fun displayProgramName(programs: List<ApiModels.Program>, id: String): String {
  val routeId = normalizeRouteProgramId(id)
  return programs.firstOrNull { it.id == routeId }?.name ?: toolDisplayName(routeId, id)
}

private fun normalizeRouteProgramId(id: String): String = when (id) {
  "singbox" -> "sing-box"
  "singbox-lx", "singbox_lx", "sing-box-lx" -> "sing-box-lx"
  "hysteria2" -> "hysteria2"
  else -> id
}

private fun appListTitle(group: StudioAppGroup): String {
  val slots = groupSlots(group)
  val slotLabel = when {
    slots.isEmpty() -> null
    slots.size == 1 -> slots.first()
    else -> slots.joinToString(" + ")
  }
  return listOfNotNull(group.programId, group.profile, slotLabel).joinToString(" / ").ifBlank { group.uidFile ?: "App list" }
}

private fun appListTitle(group: StudioAppGroup, slotLabel: String): String =
  listOfNotNull(group.programId, group.profile, slotLabel.takeIf { it.isNotBlank() }).joinToString(" / ").ifBlank { group.uidFile ?: "App list" }

@Composable
private fun studioSlotLabel(slot: String): String = when (slot.lowercase(Locale.ROOT)) {
  "common", "user" -> stringResource(R.string.apps_conflict_slot_common)
  "mobile" -> stringResource(R.string.apps_conflict_slot_mobile)
  "wifi" -> stringResource(R.string.apps_conflict_slot_wifi)
  else -> slot
}

private fun appListShortTitle(group: StudioAppGroup): String {
  val slots = groupSlots(group)
  return when {
    slots.isEmpty() -> stringResourceNameFallback(group.programId)
    slots.size == 1 -> slots.first()
    else -> slots.joinToString(" + ")
  }
}
private fun vpnAppListTitle(vpn: ApiModels.VpnTraffic): String {
  return when {
    vpn.profile.isNotBlank() -> vpn.profile
    vpn.ownerProgram.isNotBlank() -> stringResourceNameFallback(vpn.ownerProgram)
    else -> stringResourceNameFallback("")
  }
}
private fun stringResourceNameFallback(id: String): String = if (id.isBlank()) "App list" else id
private fun programNodeTitle(programName: String, profile: String?): String = if (profile.isNullOrBlank()) programName else "$programName / $profile"

private fun ruleSummary(rules: List<ApiModels.TrafficRuleCounter>, bytesOverride: Long? = null): String {
  val ports = rules.mapNotNull { it.redirectPort }.distinct().joinToString(",")
  val grouped = rules.groupBy { it.semantic }
  val totalRuleBytes = rules.sumOf { it.bytes }.coerceAtLeast(0L)
  val overrideBytes = bytesOverride?.coerceAtLeast(0L)
  val base = grouped.map { (semantic, rs) ->
    val packets = rs.sumOf { it.packets }
    val ruleBytes = rs.sumOf { it.bytes }.coerceAtLeast(0L)
    val bytes = overrideBytes?.let { total ->
      if (grouped.size == 1 || totalRuleBytes <= 0L) {
        total
      } else {
        ((total.toDouble() * ruleBytes.toDouble()) / totalRuleBytes.toDouble()).toLong()
      }
    } ?: ruleBytes
    "$semantic ${formatPackets(packets)} / ${formatBytes(bytes)}"
  }.joinToString(" • ")
  return if (ports.isNotBlank()) "$base • local:$ports" else base
}

private fun t2sTrafficBytes(poll: T2sPollResult?): Long? {
  val state = poll?.state ?: return null
  val bytes = state.bytesUp.coerceAtLeast(0L) + state.bytesDown.coerceAtLeast(0L)
  return bytes
}

private fun semanticAccent(semantic: String): Color = when (semantic) {
  "nfqueue" -> Color(0xFF8B5CF6)
  "nat_redirect", "dns_redirect" -> Color(0xFF06B6D4)
  "drop", "reject" -> Color(0xFFEF4444)
  "masquerade", "accept" -> Color(0xFF22C55E)
  else -> Color(0xFF64748B)
}

private fun formatPackets(value: Long): String {
  val safe = max(0L, value)
  return when {
    safe >= 1_000_000 -> "%.1fM pkt".format(safe / 1_000_000.0)
    safe >= 1_000 -> "%.1fK pkt".format(safe / 1_000.0)
    else -> "$safe pkt"
  }
}

private fun backendAddrMatches(addr: String, host: String, port: Int): Boolean {
  return addr == "$host:$port" || addr.endsWith(":$port")
}

private fun formatBytes(bytes: Long): String {
  val safe = max(0L, bytes).toDouble()
  val kb = 1024.0
  val mb = kb * 1024.0
  val gb = mb * 1024.0
  return when {
    safe >= gb -> "%.2f GB".format(safe / gb)
    safe >= mb -> "%.1f MB".format(safe / mb)
    safe >= kb -> "%.1f KB".format(safe / kb)
    else -> "${bytes.coerceAtLeast(0L)} B"
  }
}
