package org.witness.proofmode.camera.fragments

import android.Manifest
import android.content.Intent
import android.view.Surface
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.compose.CameraXViewfinder
import androidx.camera.core.ImageCapture
import androidx.camera.viewfinder.compose.MutableCoordinateTransformer
import androidx.compose.foundation.Image
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.geometry.takeOrElse
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import androidx.constraintlayout.compose.ConstraintLayout
import androidx.constraintlayout.compose.Dimension
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.witness.proofmode.camera.R
import org.witness.proofmode.camera.utils.flashModeToIconRes
import java.util.UUID
import kotlin.math.abs

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PhotoCamera(modifier: Modifier = Modifier, cameraViewModel: CameraViewModel = viewModel(),
                lifecycleOwner: LifecycleOwner = LocalLifecycleOwner.current,
                onNavigateToVideo: () -> Unit,
                onNavigateToPreview: () -> Unit,
                onClose:()-> Unit = {}) {

    val context = LocalContext.current
    val proModeDescription = stringResource(R.string.pro_mode_description)
    val thumbPreviewUri by cameraViewModel.thumbPreviewUri.collectAsStateWithLifecycle()
    val surfaceRequest by cameraViewModel.surfaceRequest.collectAsStateWithLifecycle()
    var showGridLines:Boolean by remember {
        mutableStateOf(false)
    }

    val settingsSheetState = rememberModalBottomSheetState()
    val scope = rememberCoroutineScope()
    var showBSettingsBottomSheet by remember { mutableStateOf(false) }
    var showNoteDialog by remember { mutableStateOf(false) }
    val previewAlpha by cameraViewModel.previewAlpha.collectAsStateWithLifecycle()
    val locationEnabled by cameraViewModel.locationEnabled.collectAsStateWithLifecycle()
    val requestLocationPermission by cameraViewModel.requestLocationPermission.collectAsStateWithLifecycle()
    val shutterFlashTrigger by cameraViewModel.shutterFlashTrigger.collectAsStateWithLifecycle()

    val locationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val granted = results[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                results[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        cameraViewModel.setLocationEnabled(granted)
    }
    LaunchedEffect(requestLocationPermission) {
        if (requestLocationPermission > 0) {
            locationPermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                )
            )
        }
    }
    val shutterAlpha = remember { Animatable(0f) }
    LaunchedEffect(shutterFlashTrigger) {
        if (shutterFlashTrigger > 0) {
            shutterAlpha.snapTo(0.85f)
            shutterAlpha.animateTo(0f, animationSpec = tween(durationMillis = 220))
        }
    }

    val exposureState by cameraViewModel.exposureState.collectAsStateWithLifecycle()
    val exposureIndex by cameraViewModel.exposureIndex.collectAsStateWithLifecycle()
    val proMode by cameraViewModel.proMode.collectAsStateWithLifecycle()
    val deviceRotation by cameraViewModel.deviceRotation.collectAsStateWithLifecycle()
    val flashMode by cameraViewModel.flashMode.collectAsStateWithLifecycle()
    var showFlashModes by remember { mutableStateOf(false) }
    val ultraHdrOn by cameraViewModel.ultraHdr.collectAsStateWithLifecycle()
    // Still-capture framing & compression presets, surfaced in the settings sheet below.
    val photoAspectRatio by cameraViewModel.photoAspectRatio.collectAsStateWithLifecycle()
    val photoQuality by cameraViewModel.photoQuality.collectAsStateWithLifecycle()
    val photoFormat by cameraViewModel.photoFormat.collectAsStateWithLifecycle()
    val rawSupported by cameraViewModel.rawSupported.collectAsStateWithLifecycle()
    val rawActive by cameraViewModel.rawActive.collectAsStateWithLifecycle()
    // Portrait display aspect (width / height, ≤ 1) for the chosen ratio: the sensor
    // rational is landscape, so invert it for the locked-portrait viewfinder window.
    // 4:3 → 3:4 (0.75), 16:9 → 9:16 (0.5625), 1:1 → 1.0.
    // A DNG is always the full (4:3) sensor, so RAW overrides the chosen framing.
    val capturedAspect = if (rawActive) PhotoAspectRatio.RATIO_4_3 else photoAspectRatio
    val previewAspect = remember(capturedAspect) {
        val n = capturedAspect.rational.numerator.toFloat()
        val d = capturedAspect.rational.denominator.toFloat()
        minOf(n, d) / maxOf(n, d)
    }
    var autofocusRequest by remember {
        mutableStateOf(UUID.randomUUID() to Offset.Unspecified)
    }
    val autoRequestId = autofocusRequest.first
    // Show autofocus indicator only if the offset is specified
    val showAutoFocusIndicator = autofocusRequest.second.isSpecified

    // Ensure that initial coordinates for each auto focus request are cached
    val autofocusCoordinates = remember(autoRequestId) {
        autofocusRequest.second
    }

    // Exposure rides alongside focus: tapping to focus reveals the left-edge slider,
    // and any touch of it restarts the auto-hide timer via a bumped nudge counter.
    var showExposureSlider by remember { mutableStateOf(false) }
    var exposureNudge by remember { mutableIntStateOf(0) }

    var countDownState:CountDownState by remember { mutableStateOf(CountDownState.Idle) }
    val cameraDelay by cameraViewModel.cameraDelay.collectAsStateWithLifecycle()

    // Queue hiding the request for each unique autofocus tap
    if (showAutoFocusIndicator){
        LaunchedEffect(autoRequestId) {
            delay(1000)
            // Clear the offset to finish the request and hide the indicator
            autofocusRequest = autoRequestId to Offset.Unspecified
        }
    }

    LaunchedEffect(showExposureSlider, exposureNudge) {
        if (showExposureSlider) {
            delay(ExposureSliderTimeoutMs)
            showExposureSlider = false
        }
    }

    //var zoomScale by remember { mutableStateOf(1f) }

    surfaceRequest?.let { newRequest->

        val coordinateTransformer = remember {
            MutableCoordinateTransformer()
        }

        Scaffold(modifier = modifier.fillMaxSize()){ paddingValues->
                ConstraintLayout(modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black)) {
                    val (viewFinder, topScrim, topBAr, cancelButton, countDownStateView, bottomBg, captureButton, cameraSwitcher, galleryPreview, cameraText,
                        flashModeRow, logo, crLogo, proControls) = createRefs()
                    // The viewfinder sits in a full-screen box and is itself sized to the
                    // selected portrait aspect (3:4 / 9:16 / 1:1), so switching ratios visibly
                    // resizes the preview window. ContentScale.Crop then fills that box with
                    // the same center-crop the shared ViewPort writes to the JPEG (WYSIWYG).
                    Box(modifier = Modifier
                        .padding(paddingValues)
                        .constrainAs(viewFinder) {
                            top.linkTo(parent.top)
                            start.linkTo(parent.start)
                            end.linkTo(parent.end)
                            bottom.linkTo(parent.bottom)
                        }
                        .fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                    // Keep preview, tap targets, and the AF ring in one sized box so
                    // tap Offset is in the same coordinate space as the ring overlay.
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(previewAspect)
                    ) {
                        CameraXViewfinder(
                            surfaceRequest = newRequest,
                            contentScale = ContentScale.Crop,
                            coordinateTransformer = coordinateTransformer,
                            modifier = Modifier
                                .fillMaxSize()
                                .pointerInput(cameraViewModel, coordinateTransformer) {
                                    awaitEachGesture {
                                        // requireUnconsumed: overlays drawn on top of the
                                        // viewfinder (the exposure slider) are hit-tested
                                        // too, and claim the down when the touch is theirs.
                                        val firstDown = awaitFirstDown(requireUnconsumed = true)

                                        var drag = Offset.Zero
                                        var pastTouchSlop = false
                                        val touchSlop = viewConfiguration.touchSlop
                                        var previousPinchDistance = 0f
                                        var isZooming = false

                                        do {
                                            val event = awaitPointerEvent()
                                            val pressed = event.changes.filter { it.pressed }

                                            if (pressed.size >= 2) {
                                                val currentDistance =
                                                    (pressed[0].position - pressed[1].position).getDistance()

                                                if (!isZooming) {
                                                    isZooming = true
                                                    previousPinchDistance = currentDistance
                                                    drag = Offset.Zero
                                                    pastTouchSlop = false
                                                } else if (previousPinchDistance > 0f && currentDistance > 0f) {
                                                    val zoomDelta = currentDistance / previousPinchDistance
                                                    cameraViewModel.pinchZoom(zoomDelta)
                                                    previousPinchDistance = currentDistance
                                                }
                                                pressed.forEach { it.consume() }
                                            } else if (pressed.size == 1 && !isZooming) {
                                                val pointer = pressed[0]
                                                if (pointer.id == firstDown.id) {
                                                    drag += pointer.positionChange()
                                                    if (!pastTouchSlop && abs(drag.x) > touchSlop) {
                                                        pastTouchSlop = true
                                                    }
                                                    if (pastTouchSlop) {
                                                        pointer.consume()
                                                    }
                                                }
                                            }
                                        } while (event.changes.any { it.pressed })

                                        if (!isZooming) {
                                            if (pastTouchSlop && abs(drag.x) > abs(drag.y)) {
                                                if (drag.x < 0) {
                                                    if (countDownState == CountDownState.Running) {
                                                        countDownState = CountDownState.Cancelled
                                                        onNavigateToVideo()
                                                    } else {
                                                        onNavigateToVideo()
                                                    }
                                                }
                                            } else if (!pastTouchSlop && drag.getDistance() < touchSlop) {
                                                val tapCoordinates = firstDown.position
                                                with(coordinateTransformer) {
                                                    cameraViewModel.tapToFocus(tapCoordinates.transform())
                                                }
                                                autofocusRequest = UUID.randomUUID() to tapCoordinates
                                                showExposureSlider = true
                                                exposureNudge++
                                            }
                                        }
                                    }
                                }
                                .alpha(previewAlpha)
                        )

                        // Rule-of-thirds overlay, drawn over the same aspect-ratio region as
                        // the preview so the lines land inside the framed image rather than
                        // the letterbox margins on 1:1 / 16:9.
                        if (showGridLines) {
                            Canvas(modifier = Modifier.fillMaxSize()) {
                                val gridColor = Color.White.copy(alpha = 0.5f)
                                val stroke = 1.dp.toPx()
                                for (i in 1..2) {
                                    val x = size.width * i / 3f
                                    drawLine(gridColor, Offset(x, 0f), Offset(x, size.height), stroke)
                                    val y = size.height * i / 3f
                                    drawLine(gridColor, Offset(0f, y), Offset(size.width, y), stroke)
                                }
                            }
                        }

                        AnimatedVisibility(
                            visible = showAutoFocusIndicator,
                            enter = fadeIn(),
                            exit = fadeOut(),
                            modifier = Modifier
                                .offset { autofocusCoordinates.takeOrElse { Offset.Zero }.round() }
                                .offset((-24).dp, (-24).dp)
                        ) {
                            Spacer(
                                modifier = Modifier
                                    .border(1.5.dp, AccentGreen, CircleShape)
                                    .size(48.dp)
                                    .shadow(elevation = 8.dp)
                            )
                        }

                        // Exposure lives over the preview rather than in the top bar, so it
                        // is adjusted while looking at the scene it affects.
                        AnimatedVisibility(
                            // In Pro mode exposure compensation lives in the Pro bar instead.
                            visible = showExposureSlider && !proMode,
                            enter = fadeIn(),
                            exit = fadeOut(),
                            modifier = Modifier
                                .align(Alignment.CenterStart)
                                .padding(start = 8.dp)
                        ) {
                            ExposureSlider(
                                exposureState = exposureState,
                                index = exposureIndex,
                                onIndexChange = { cameraViewModel.updateExposureCompensation(it) },
                                onInteraction = { exposureNudge++ }
                            )
                        }
                    }
                    } // end centered viewfinder host box

                    if (shutterAlpha.value > 0f) {
                        Box(
                            modifier = Modifier
                                .padding(paddingValues)
                                .fillMaxSize()
                                .background(Color.Black.copy(alpha = shutterAlpha.value))
                        )
                    }

                    // Subtle top scrim so the controls stay legible over any scene
                    Box(modifier = Modifier
                        .fillMaxWidth()
                        .height(140.dp)
                        .constrainAs(topScrim) {
                            top.linkTo(parent.top)
                            start.linkTo(parent.start)
                            end.linkTo(parent.end)
                        }
                        .background(topScrimBrush)
                    )

                    LocationPrompt(
                        locationEnabled = locationEnabled,
                        visible = !showFlashModes && countDownState != CountDownState.Running,
                        modifier = Modifier.constrainAs(createRef()) {
                            top.linkTo(parent.top, margin = LocationPromptTopMargin)
                            start.linkTo(parent.start)
                            end.linkTo(parent.end)
                        }
                    )

                    AnimatedVisibility(visible = !showFlashModes && countDownState != CountDownState.Running,
                        modifier = Modifier
                            .fillMaxWidth()
                            .constrainAs(topBAr) {
                                top.linkTo(parent.top, margin = 60.dp)
                                start.linkTo(parent.start)
                                end.linkTo(parent.end)
                            }){
                        Row(modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp),
                            horizontalArrangement = Arrangement.SpaceEvenly) {
                            IconButton(onClick = { cameraViewModel.toggleLocationEnabled() }) {
                                Icon(
                                    imageVector = ImageVector.vectorResource(R.drawable.ic_location),
                                    tint = if (locationEnabled) AccentGreen else InactiveWhite,
                                    contentDescription = stringResource(R.string.toggle_location_description)
                                )
                            }
                            IconButton(onClick = {
                                scope.launch {
                                    showBSettingsBottomSheet = !showBSettingsBottomSheet
                                }
                            }) {
                                Icon(Icons.Outlined.Settings, contentDescription = null, tint = Color.White)
                            }
                            IconButton(onClick = {
                                showGridLines = !showGridLines
                            })
                            {
                                Icon(imageVector = if (showGridLines) ImageVector.vectorResource(R.drawable.ic_grid_off)
                                else ImageVector.vectorResource(R.drawable.ic_grid_on) ,
                                    tint = Color.White,contentDescription = if (showGridLines) stringResource(
                                        R.string.grid_lines_hide_description
                                    ) else stringResource(R.string.show_grid_lines_description)
                                )
                            }
                            IconButton(onClick = {
                                showFlashModes = true

                            }) {
                                Icon(imageVector = flashModeToIconRes(flashMode),
                                    tint = Color.White,contentDescription = stringResource(R.string.change_flash_mode_content_description)
                                )
                            }

                            IconButton(onClick = { cameraViewModel.setProMode(!proMode) }) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_manual_mode),
                                    tint = if (proMode) AccentGreen else Color.White,
                                    contentDescription = proModeDescription
                                )
                            }

                            IconButton(onClick = {
                                showNoteDialog = true
                            }) {
                                Icon(ImageVector.vectorResource(R.drawable.ic_note) , tint = Color.White,contentDescription = stringResource(
                                    R.string.edit_note
                                )
                                )
                            }
                        }
                    }

                    AnimatedVisibility(visible = showFlashModes,
                        modifier = Modifier.constrainAs(flashModeRow){
                            top.linkTo(parent.top, margin = 60.dp)
                            start.linkTo(parent.start)
                            end.linkTo(parent.end)

                        }){
                        Row(modifier = Modifier
                            .fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceEvenly) {
                            IconButton(onClick = {
                                cameraViewModel.toggleFlashMode(ImageCapture.FLASH_MODE_OFF,lifecycleOwner)
                                showFlashModes = false
                            }) {
                                Icon(
                                    ImageVector.vectorResource(R.drawable.ic_flash_off) ,
                                    tint = if (flashMode == ImageCapture.FLASH_MODE_OFF) AccentGreen else Color.White,
                                    contentDescription = stringResource(R.string.turn_off_flash_description)
                                )

                            }
                            IconButton(onClick = {
                                cameraViewModel.toggleFlashMode(ImageCapture.FLASH_MODE_AUTO,lifecycleOwner)
                                showFlashModes = false
                            }) {
                                Icon(
                                    ImageVector.vectorResource(R.drawable.ic_flash_auto) ,
                                    tint = if (flashMode == ImageCapture.FLASH_MODE_AUTO) AccentGreen else Color.White,
                                    contentDescription = stringResource(R.string.turn_flash_on_auto_description)
                                )

                            }

                            IconButton(onClick = {
                                cameraViewModel.toggleFlashMode(ImageCapture.FLASH_MODE_ON,lifecycleOwner)
                                showFlashModes = false
                            }) {
                                Icon(
                                    ImageVector.vectorResource(R.drawable.ic_flash_on) ,
                                    tint = if (flashMode == ImageCapture.FLASH_MODE_ON) AccentGreen else Color.White,
                                    contentDescription = stringResource(R.string.turn_flash_on_description)
                                )

                            }
                        }
                    }

                    Box(modifier = Modifier
                        .fillMaxWidth()
                        .height(dimensionResource(R.dimen.transparent_view_height))
                        .constrainAs(bottomBg) {
                            bottom.linkTo(parent.bottom)
                            start.linkTo(parent.start)
                            end.linkTo(parent.end)

                        }
                        .background(bottomScrimBrush)
                    )

                    Image(
                        painter = painterResource(R.drawable.proofmoderound),
                        contentDescription = "ProofMode settings",
                        alpha = 0.5f,
                        modifier = Modifier
                            .size(36.dp)
                            .constrainAs(logo) {
                                start.linkTo(parent.start, margin = 12.dp)
                                bottom.linkTo(parent.bottom, margin = 36.dp)
                            }
                            .clickable {
                                context.startActivity(
                                    Intent().setClassName(
                                        context, "org.witness.proofmode.SettingsActivity"
                                    )
                                )
                            }
                    )

                    Image(
                        painter = painterResource(R.drawable.crlogo),
                        contentDescription = "Content Credentials signing settings",
                        alpha = 0.5f,
                        modifier = Modifier
                            .size(36.dp)
                            .constrainAs(crLogo) {
                                end.linkTo(parent.end, margin = 12.dp)
                                bottom.linkTo(parent.bottom, margin = 36.dp)
                            }
                            .clickable {
                                context.startActivity(
                                    Intent().setClassName(
                                        context, "org.witness.proofmode.SigningSettingsActivity"
                                    )
                                )
                            }
                    )

                    AnimatedVisibility(modifier = Modifier.constrainAs(captureButton) {
                        top.linkTo(bottomBg.top)
                        bottom.linkTo(bottomBg.bottom)
                        start.linkTo(bottomBg.start)
                        end.linkTo(bottomBg.end)
                        verticalBias = 0.2f
                    }, visible = countDownState == CountDownState.Idle || countDownState == CountDownState.Completed){
                        ShutterButton(
                            onClick = {
                                if (cameraDelay == CameraDelay.Zero) {
                                    cameraViewModel.captureImage()
                                } else {
                                    countDownState = CountDownState.Running
                                }
                            },
                            label = if (cameraDelay != CameraDelay.Zero) "${cameraDelay.value}" else null
                        )
                    }

                    // Pro bar: floats just above the shutter. Its slider opens underneath
                    // it, so the bar is pushed up rather than the slider covering the shutter.
                    // The activity is locked to portrait, so when the phone is held in
                    // landscape the bar is turned to read upright and moved to whichever
                    // long edge is now physically at the bottom.
                    val proLandscape = deviceRotation == Surface.ROTATION_90 ||
                            deviceRotation == Surface.ROTATION_270
                    // ROTATION_90: left edge down, so "up" for the reader is screen-right.
                    val proOnStartEdge = deviceRotation == Surface.ROTATION_90
                    AnimatedVisibility(
                        visible = proMode && (countDownState == CountDownState.Idle || countDownState == CountDownState.Completed),
                        enter = fadeIn(),
                        exit = fadeOut(),
                        modifier = Modifier
                            .constrainAs(proControls) {
                                if (proLandscape) {
                                    // Run between the top bar and the shutter row.
                                    top.linkTo(parent.top, margin = 116.dp)
                                    bottom.linkTo(bottomBg.top)
                                    height = Dimension.fillToConstraints
                                    if (proOnStartEdge) start.linkTo(parent.start, margin = 8.dp)
                                    else end.linkTo(parent.end, margin = 8.dp)
                                } else {
                                    bottom.linkTo(captureButton.top, margin = 12.dp)
                                    start.linkTo(parent.start, margin = 12.dp)
                                    end.linkTo(parent.end, margin = 12.dp)
                                    width = Dimension.fillToConstraints
                                }
                            }
                    ) {
                        ProControls(
                            pro = cameraViewModel.pro,
                            exposureState = exposureState,
                            exposureIndex = exposureIndex,
                            onExposureIndexChange = { cameraViewModel.updateExposureCompensation(it) },
                            modifier = if (proLandscape)
                                Modifier.quarterTurn(clockwise = proOnStartEdge).fillMaxWidth()
                            else
                                Modifier.fillMaxWidth()
                        )
                    }

                    AnimatedVisibility(modifier = Modifier .constrainAs(galleryPreview) {
                        top.linkTo(captureButton.top)
                        bottom.linkTo(captureButton.bottom)
                        end.linkTo(captureButton.start)
                        start.linkTo(parent.start)
                    }, visible = countDownState == CountDownState.Idle || countDownState == CountDownState.Completed){
                        Box(
                            modifier = Modifier.secondaryControl()
                        ) {
                            AnimatedContent(
                                targetState = thumbPreviewUri,
                                transitionSpec = {
                                    fadeIn() togetherWith fadeOut()
                                },
                                modifier = Modifier.matchParentSize()
                            ) { media ->
                                if (media != null) {
                                    ItemPreview(modifier = Modifier
                                        .matchParentSize()
                                        .clickable {
                                            onClose()
                                        }, media = media)
                                } else {
                                    Icon(
                                        imageVector = ImageVector.vectorResource(R.drawable.ic_no_picture) ,
                                        contentDescription = "No media",
                                        tint = Color.Gray,
                                        modifier = Modifier
                                            .align(Alignment.Center)
                                    )
                                }
                            }
                        }
                    }

                    AnimatedVisibility(
                        modifier = Modifier.constrainAs(cameraSwitcher) {
                            top.linkTo(captureButton.top)
                            bottom.linkTo(captureButton.bottom)
                            start.linkTo(captureButton.end)
                            end.linkTo(parent.end)
                        }, visible = countDownState == CountDownState.Idle || countDownState == CountDownState.Completed) {
                        IconButton(onClick = {
                            scope.launch {
                                cameraViewModel.switchLensFacing(lifecycleOwner,CameraMode.IMAGE)
                            }

                        },
                            modifier = Modifier.secondaryControl()
                        ) {
                            Icon(imageVector = ImageVector.vectorResource(R.drawable.ic_switch),
                                tint = Color.White,
                                contentDescription = null)
                        }
                    }

                    AnimatedVisibility(modifier = Modifier
                        .constrainAs(cancelButton) {

                            bottom.linkTo(bottomBg.top, margin = 16.dp)
                            start.linkTo(bottomBg.start)
                            end.linkTo(bottomBg.end)


                        }
                        .shadow(8.dp, CircleShape), visible = countDownState == CountDownState.Running) {
                        IconButton(onClick = {
                            countDownState = CountDownState.Cancelled
                        }, modifier = Modifier.secondaryControl(64.dp)
                        ) {
                            Icon(Icons.Filled.Close, tint = Color.White, contentDescription = null)
                        }
                    }

                    AnimatedVisibility(
                        visible = countDownState == CountDownState.Idle || countDownState == CountDownState.Completed,
                        modifier = Modifier.constrainAs(cameraText) {
                            start.linkTo(parent.start)
                            end.linkTo(parent.end)
                            top.linkTo(captureButton.bottom, margin = 8.dp)
                        }
                    ) {
                        CameraModeToggle(
                            selectedMode = CameraModeSelection.PHOTO,
                            onModeSelected = { mode ->
                                if (mode == CameraModeSelection.VIDEO) {
                                    onNavigateToVideo()
                                }
                            }
                        )
                    }

                    CountDownTimerUI(
                        modifier = Modifier.constrainAs(countDownStateView){
                            top.linkTo(parent.top)
                            bottom.linkTo(parent.bottom)
                            start.linkTo(parent.start)
                            end.linkTo(parent.end)

                        },
                        initialDelay = cameraDelay.value, countDownState = countDownState,
                        onStateChange = {countDownState = it}) {
                        cameraViewModel.captureImage()
                        countDownState = CountDownState.Idle // reset the UI
                    }



                }

            if (showBSettingsBottomSheet){
                ModalBottomSheet(onDismissRequest = {
                    showBSettingsBottomSheet = false
                }, sheetState = settingsSheetState) {

                    Text(
                        "Camera Settings",
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                        modifier = Modifier.padding(horizontal = 16.dp)
                    )
                    Spacer(modifier = Modifier.height(16.dp))

                    Row(modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Box(modifier = Modifier.weight(1f)){
                            Column{
                                Text(stringResource(R.string.ultra_hdr), style = MaterialTheme.typography.bodyLarge)
                                Text(text = stringResource(R.string.ultra_hdr_description,ultraHdrOn.description), style = MaterialTheme.typography.bodySmall)
                            }

                        }

                        Switch(checked = ultraHdrOn == UltraHDRAvailabilityState.ON, onCheckedChange = {
                            scope.launch {
                                cameraViewModel.toggleUltraHdr(lifecycleOwner)
                            }
                        })


                    }

                    // File format. Only offered when the bound camera can capture RAW; the
                    // saved choice is kept (and reapplied) across lenses that can't.
                    if (rawSupported) {
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(stringResource(R.string.photo_format), style = MaterialTheme.typography.bodyLarge)
                                Text(
                                    if (rawActive) stringResource(R.string.photo_format_raw_description)
                                    else photoFormat.label,
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                            PhotoFormat.entries.forEach { formatOption ->
                                val isSelectedFormat = photoFormat == formatOption
                                Box(modifier = Modifier
                                    .padding(start = 6.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (isSelectedFormat) AccentGreen else Color.White.copy(alpha = 0.1f))
                                    .clickable {
                                        scope.launch {
                                            cameraViewModel.changePhotoFormat(formatOption, lifecycleOwner)
                                        }
                                    }
                                    .padding(horizontal = 14.dp, vertical = 8.dp)
                                ) {
                                    Text(
                                        formatOption.label,
                                        color = if (isSelectedFormat) CameraBlack else Color.White,
                                        style = MaterialTheme.typography.labelLarge
                                    )
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    // Aspect-ratio selector. changeAspectRatio() rebinds the preview +
                    // ImageCapture under one shared ViewPort, so what you frame is what
                    // gets written (1:1 is a genuine square crop, not a letterbox).
                    // RAW ignores both framing and JPEG compression, so these rows are
                    // shown dimmed and inert while it is active.
                    Row(modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp)
                        .alpha(if (rawActive) 0.4f else 1f),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text("Aspect ratio", style = MaterialTheme.typography.bodyLarge)
                            Text(capturedAspect.label, style = MaterialTheme.typography.bodySmall)
                        }
                        Spacer(Modifier.weight(1f))
                        PhotoAspectRatio.entries.forEach { ratioOption ->
                            val isSelectedRatio = capturedAspect == ratioOption
                            Box(modifier = Modifier
                                .padding(start = 6.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (isSelectedRatio) AccentGreen else Color.White.copy(alpha = 0.1f))
                                .clickable(enabled = !rawActive) {
                                    // changeAspectRatio is suspend (it dims the preview
                                    // across the rebind), so it has to run in the scope.
                                    scope.launch {
                                        cameraViewModel.changeAspectRatio(ratioOption, lifecycleOwner)
                                    }
                                }
                                .padding(horizontal = 14.dp, vertical = 8.dp)
                            ) {
                                Text(
                                    ratioOption.label,
                                    color = if (isSelectedRatio) CameraBlack else Color.White,
                                    style = MaterialTheme.typography.labelLarge
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    // Resolution / quality picker. These are JPEG compression presets
                    // (High = 100, Standard = 85) — they trade file size, not pixel
                    // dimensions. changePhotoQuality() rebinds so the new jpegQuality
                    // takes effect on the next capture.
                    Row(modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp)
                        .alpha(if (rawActive) 0.4f else 1f),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text("Resolution", style = MaterialTheme.typography.bodyLarge)
                            Text(photoQuality.label, style = MaterialTheme.typography.bodySmall)
                        }
                        Spacer(Modifier.weight(1f))
                        PhotoQuality.entries.forEach { qualityOption ->
                            val isSelectedQuality = photoQuality == qualityOption
                            Box(modifier = Modifier
                                .padding(start = 6.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (isSelectedQuality) AccentGreen else Color.White.copy(alpha = 0.1f))
                                .clickable(enabled = !rawActive) {
                                    cameraViewModel.changePhotoQuality(qualityOption, lifecycleOwner)
                                }
                                .padding(horizontal = 14.dp, vertical = 8.dp)
                            ) {
                                Text(
                                    qualityOption.label,
                                    color = if (isSelectedQuality) CameraBlack else Color.White,
                                    style = MaterialTheme.typography.labelLarge
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    Row (modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ){
                            Column {
                                Text(stringResource(R.string.timer),style = MaterialTheme.typography.bodyLarge)
                                Text(cameraDelay.toSecondsString())
                            }

                        Spacer(Modifier.weight(1f))
                        CameraDelay.entries.forEach { theDelay->
                            IconButton(onClick = {
                                cameraViewModel.updateCameraDelay(theDelay)
                            }, modifier = Modifier
                                .size(36.dp)
                                .background(Color.White.copy(alpha = 0.1f), CircleShape)
                                .clip(CircleShape)
                            ){
                                Icon(
                                    theDelay.toVectorIcon(),
                                    contentDescription = "${theDelay.value} seconds delay",
                                    tint = if (cameraDelay == theDelay) AccentGreen else Color.White,
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))

                        }
                    }

                    Spacer(modifier = Modifier.height(40.dp))

                }
            }

        }
    }

    if (showNoteDialog) {
        NoteDialog(onDismiss = { showNoteDialog = false })
    }
}

