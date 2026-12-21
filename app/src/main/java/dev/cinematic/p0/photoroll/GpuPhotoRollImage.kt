package dev.cinematic.p0.photoroll

import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.IntSize
import androidx.compose.foundation.layout.*
import dev.cinematic.p0.DevelopCaption
import androidx.compose.ui.graphics.Color
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.*
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import dev.cinematic.p0.CaptureDesign
import dev.cinematic.p0.gpu.preview.GpuPreviewSurface
import dev.cinematic.p0.photoedit.PhotoEditValues

/** Matches the existing stable-caption/Fit image region. AS_SHOT is already physically oriented. */
@Composable internal fun GpuPhotoRollImage(session: GpuPhotoRollSession, values: PhotoEditValues,
    comparing: Boolean, enabled: Boolean, onComparisonChange: (Boolean) -> Unit, modifier: Modifier = Modifier,
    updating: Boolean = false, initialGuide: InitialPreviewFrame? = null, header: (@Composable (Boolean) -> Unit)? = null,
    faceFrames: DevelopFaceFrames? = null, imageSize: IntSize? = null,
    zoom: DevelopPreviewZoom = DevelopPreviewZoom.Identity, onZoomChange: (DevelopPreviewZoom) -> Unit = {},
    allowLongPress: Boolean = true) {
    var holding by remember(session, enabled) { mutableStateOf(false) }
    val currentAllowLongPress by rememberUpdatedState(allowLongPress)
    val before = enabled && (holding || comparing)
    val caption = initialGuide?.let { initialGuideCaption(it) }
        ?: developCaption(before, updating)
    val zoomEnabled = developZoomEnabled(enabled, initialGuide != null, imageSize)
    // Magnification is display-only (GPU present stage); the initial guide image is never magnified.
    val shownZoom = if (zoomEnabled) zoom else DevelopPreviewZoom.Identity
    SideEffect { session.submit(values, before, shownZoom.toPresentView()) }
    Column(modifier.background(CaptureDesign.Ink)) {
        if (header != null) header(before) else DevelopCaption(caption, Modifier.fillMaxWidth())
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            var fixedHeight by remember(session, constraints.maxWidth) { mutableIntStateOf(constraints.maxHeight) }
            val surfaceHeight = maxOf(fixedHeight, constraints.maxHeight)
            SideEffect {
                fixedHeight = surfaceHeight
                session.renderer.setPresentationHeight(constraints.maxHeight)
            }
            val viewport = Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
            // Gestures run outside composition: read the latest values without restarting the detectors.
            // Several gesture callbacks may arrive before the next recomposition, so the zoom they build on
            // is updated synchronously as well as from composition.
            val latestZoom = remember { java.util.concurrent.atomic.AtomicReference(shownZoom) }
            SideEffect { latestZoom.set(shownZoom) }
            val updateZoom: (DevelopPreviewZoom) -> Unit = remember(latestZoom) { { next -> latestZoom.set(next) } }
            val currentViewport by rememberUpdatedState(viewport)
            val currentImage by rememberUpdatedState(imageSize)
            val currentOnZoomChange by rememberUpdatedState(onZoomChange)
            val currentZoomEnabled by rememberUpdatedState(zoomEnabled)
            // A changed region keeps the magnified image covering it.
            LaunchedEffect(viewport, imageSize, zoomEnabled) {
                val image = imageSize ?: return@LaunchedEffect
                if (!zoomEnabled) return@LaunchedEffect
                val zoomNow = latestZoom.get()
                val clamped = zoomNow.clamped(viewport, image)
                if (clamped != zoomNow) { updateZoom(clamped); currentOnZoomChange(clamped) }
            }
            val transformState = rememberTransformableState { centroid: Offset, zoomChange: Float, panChange: Offset, _: Float ->
                val image = currentImage
                if (currentZoomEnabled && image != null) {
                    val next = latestZoom.get().transform(centroid, panChange, zoomChange, currentViewport, image)
                    updateZoom(next); currentOnZoomChange(next)
                }
            }
            // Native surface stays large; the hit-test overlay below stays in the visible region.
            Layout(content = { GpuPreviewSurface(session.renderer, Modifier.fillMaxSize()) },
                modifier = Modifier.fillMaxSize()) { measurables, bounds ->
                val surface = measurables.single().measure(Constraints.fixed(bounds.maxWidth, surfaceHeight))
                layout(bounds.maxWidth, bounds.maxHeight) { surface.place(0, 0) }
            }
            initialGuide?.let { guide ->
                Image(guide.bitmap.asImageBitmap(), guide.label,
                    Modifier.fillMaxSize().background(Color.Black), contentScale = ContentScale.Fit)
            }
            // SurfaceView is below Compose; the same press/release and accessibility operations
            // remain in the Compose hit-test tree above it.
            // Pinch (and, while magnified, one-finger pan) is consumed only by transformable; at Fit a
            // one-finger drag stays unconsumed for the page scroll. While held for comparison it is off.
            Box(Modifier.fillMaxSize().pointerInput(session, enabled) {
                if (enabled) detectTapGestures(onLongPress = { if (currentAllowLongPress) holding = true }, onPress = {
                    try { tryAwaitRelease() } finally { holding = false }
                }, onDoubleTap = { at ->
                    val image = currentImage
                    if (currentZoomEnabled && image != null) {
                        val next = latestZoom.get().toggled(at, currentViewport, image)
                        updateZoom(next); currentOnZoomChange(next)
                    }
                })
            }.transformable(transformState, canPan = { latestZoom.get().zoomed }, enabled = zoomEnabled && !holding)
                .semantics {
                contentDescription = "現像結果（表示用）"
                stateDescription = listOfNotNull(caption.body, developZoomSpoken(shownZoom)).joinToString(" · ")
                if (enabled) customActions = listOfNotNull(CustomAccessibilityAction(
                    if (before) "現像結果へ戻す" else "RAWの基準表示に切り替える") {
                    onComparisonChange(!before); true
                }, if (zoomEnabled) CustomAccessibilityAction(if (shownZoom.zoomed) "拡大を戻す" else "拡大する（2倍）") {
                    val image = imageSize ?: return@CustomAccessibilityAction false
                    val next = latestZoom.get().toggled(Offset(viewport.width * .5f, viewport.height * .5f), viewport, image)
                    updateZoom(next); onZoomChange(next); true
                } else null)
            })
            // Same visible region and Fit as present.frag (rotation 0). Placed after the hit-test overlay:
            // above it for drawing and accessibility (an earlier sibling is dropped from the accessibility
            // tree where the overlay covers it), while touch passes through to the overlay below because
            // neither the frames nor the label has pointerInput.
            if (initialGuide == null) faceFrames?.let {
                DevelopFaceFrameOverlay(it, constraints.maxWidth, constraints.maxHeight, shownZoom)
            }
            // Display-only and never rotated: the magnification is of the preview, not the original at 100 %.
            developZoomLabel(shownZoom)?.let { label ->
                Text(label, Modifier.align(Alignment.TopEnd).padding(8.dp).background(CaptureDesign.Scrim)
                    .padding(horizontal = 8.dp, vertical = 4.dp), style = CaptureDesign.Explanation, color = CaptureDesign.Text)
            }
        }
    }
}
