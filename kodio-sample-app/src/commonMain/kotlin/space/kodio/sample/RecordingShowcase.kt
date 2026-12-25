package space.kodio.sample

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import space.kodio.compose.AudioWaveform
import space.kodio.compose.RecorderState
import space.kodio.compose.WaveformStyle
import space.kodio.compose.rememberPlayerState
import space.kodio.compose.rememberRecorderState
import space.kodio.core.InputProcessing
import space.kodio.core.AudioDevice
import space.kodio.core.AudioQuality
import space.kodio.core.AudioRecording
import space.kodio.core.Kodio
import space.kodio.core.listInputDevices
import space.kodio.core.security.AudioPermissionManager
import space.kodio.sample.icons.SampleIcons

/** Grace before treating unsettled permission as "Needs permission" in the showcase UI. */
private const val PermissionUiGraceMs = 250L

@Composable
fun RecordingShowcase() {
    var recordings by remember { mutableStateOf(listOf<AudioRecording>()) }
    var selectedRecordings by remember { mutableStateOf<Set<AudioRecording>>(emptySet()) }
    var selectedQuality by remember { mutableStateOf(AudioQuality.Default) }
    var rawInput by remember { mutableStateOf(false) }
    var inputDevices by remember { mutableStateOf<List<AudioDevice.Input>>(emptyList()) }
    var selectedInputDevice by remember { mutableStateOf<AudioDevice.Input?>(null) }
    var stitchError by remember { mutableStateOf<String?>(null) }

    val recorderState = rememberRecorderState(
        quality = selectedQuality,
        device = selectedInputDevice,
        inputProcessing = if (rawInput) InputProcessing.Raw else InputProcessing.PlatformDefault,
        onRecordingComplete = { recording ->
            // Newest first so the session list shows the latest take at the top.
            recordings = listOf(recording) + recordings
        },
    )

    // enumerateDevices only returns labeled IDs after mic permission; refresh on grant.
    LaunchedEffect(recorderState.permissionState) {
        if (recorderState.permissionState == AudioPermissionManager.State.Granted) {
            inputDevices = Kodio.listInputDevices()
            // Drop a stale selection if the device disappeared after re-enumeration.
            val selected = selectedInputDevice
            if (selected != null && inputDevices.none { it.id == selected.id }) {
                selectedInputDevice = null
            }
        } else {
            inputDevices = emptyList()
            selectedInputDevice = null
        }
    }

    val scope = rememberCoroutineScope()
    val recorderActive = recorderState.isRecording || recorderState.isPaused

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .padding(
                horizontal = SampleDimens.ScreenPaddingH,
                vertical = SampleDimens.ScreenPaddingV,
            ),
    ) {
        val wide = maxWidth >= SampleDimens.WideBreakpoint

        if (wide) {
            Row(
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(SampleDimens.SectionGap),
                ) {
                    SampleScreenHeader(
                        title = "Recording",
                        subtitle = "Capture from an input device into AudioRecording buffers.",
                    )
                    CaptureControls(
                        recorderState = recorderState,
                        inputDevices = inputDevices,
                        selectedInputDevice = selectedInputDevice,
                        onSelectDevice = { selectedInputDevice = it },
                        selectedQuality = selectedQuality,
                        onSelectQuality = { selectedQuality = it },
                        rawInput = rawInput,
                        onRawInputChange = { rawInput = it },
                        recorderActive = recorderActive,
                    )
                }
                Column(
                    modifier = Modifier
                        .weight(1.15f)
                        .fillMaxHeight(),
                ) {
                    RecordingsPanel(
                        recordings = recordings,
                        selectedRecordings = selectedRecordings,
                        stitchError = stitchError,
                        onSelectedChange = { recording, selected ->
                            selectedRecordings = if (selected) {
                                selectedRecordings + recording
                            } else {
                                selectedRecordings - recording
                            }
                        },
                        onStitch = {
                            val source = recordings.filter { it in selectedRecordings }
                            if (source.size < 2) return@RecordingsPanel
                            scope.launch {
                                stitchError = null
                                try {
                                    val stitched = AudioRecording.concat(source)
                                    recordings = listOf(stitched) + recordings
                                    selectedRecordings = emptySet()
                                } catch (e: Exception) {
                                    stitchError = e.message ?: e::class.simpleName
                                }
                            }
                        },
                        onSave = { recording ->
                            scope.launch { saveWavFile(recording.asAudioFlow()) }
                        },
                        onDelete = { recording ->
                            recordings = recordings - recording
                            selectedRecordings = selectedRecordings - recording
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(SampleDimens.SectionGap),
            ) {
                item {
                    SampleScreenHeader(
                        title = "Recording",
                        subtitle = "Capture from an input device into AudioRecording buffers.",
                    )
                }
                item {
                    CaptureControls(
                        recorderState = recorderState,
                        inputDevices = inputDevices,
                        selectedInputDevice = selectedInputDevice,
                        onSelectDevice = { selectedInputDevice = it },
                        selectedQuality = selectedQuality,
                        onSelectQuality = { selectedQuality = it },
                        rawInput = rawInput,
                        onRawInputChange = { rawInput = it },
                        recorderActive = recorderActive,
                    )
                }
                item {
                    RecordingsPanel(
                        recordings = recordings,
                        selectedRecordings = selectedRecordings,
                        stitchError = stitchError,
                        onSelectedChange = { recording, selected ->
                            selectedRecordings = if (selected) {
                                selectedRecordings + recording
                            } else {
                                selectedRecordings - recording
                            }
                        },
                        onStitch = {
                            val source = recordings.filter { it in selectedRecordings }
                            if (source.size < 2) return@RecordingsPanel
                            scope.launch {
                                stitchError = null
                                try {
                                    val stitched = AudioRecording.concat(source)
                                    recordings = listOf(stitched) + recordings
                                    selectedRecordings = emptySet()
                                } catch (e: Exception) {
                                    stitchError = e.message ?: e::class.simpleName
                                }
                            }
                        },
                        onSave = { recording ->
                            scope.launch { saveWavFile(recording.asAudioFlow()) }
                        },
                        onDelete = { recording ->
                            recordings = recordings - recording
                            selectedRecordings = selectedRecordings - recording
                        },
                        modifier = Modifier.fillMaxWidth(),
                        embedded = true,
                    )
                }
            }
        }
    }
}

@Composable
private fun CaptureControls(
    recorderState: RecorderState,
    inputDevices: List<AudioDevice.Input>,
    selectedInputDevice: AudioDevice.Input?,
    onSelectDevice: (AudioDevice.Input?) -> Unit,
    selectedQuality: AudioQuality,
    onSelectQuality: (AudioQuality) -> Unit,
    rawInput: Boolean,
    onRawInputChange: (Boolean) -> Unit,
    recorderActive: Boolean,
) {
    // Debounce "needs permission" UI so brief Unknown/re-init after quality change
    // does not flash the red pill or Grant button.
    var showPermissionUi by remember { mutableStateOf(false) }
    LaunchedEffect(recorderState, recorderState.needsPermission) {
        if (!recorderState.needsPermission) {
            showPermissionUi = false
            return@LaunchedEffect
        }
        delay(PermissionUiGraceMs)
        showPermissionUi = recorderState.needsPermission
    }

    val statusLabel = when {
        showPermissionUi -> "Needs permission"
        recorderState.isPaused -> "Paused"
        recorderState.isRecording -> "Recording"
        recorderState.error != null -> "Error"
        else -> "Idle"
    }
    val statusError = recorderState.error != null || showPermissionUi
    val statusActive = recorderState.isRecording || recorderState.isPaused

    SamplePanel {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SamplePanelLabel("Capture", modifier = Modifier.weight(1f))
            SampleStatusPill(
                text = statusLabel,
                emphasized = statusActive && !statusError,
                isError = statusError,
            )
            if (!showPermissionUi && recorderState.error == null) {
                SampleStatusPill(text = selectedQuality.name)
            }
        }

        recorderState.error?.message?.let { message ->
            SampleErrorBanner(message)
        }

        // Only while permission is actually missing (debounced above, so a brief
        // Unknown during re-init doesn't flash it in and out).
        if (showPermissionUi) {
            Button(onClick = { recorderState.requestPermission() }) {
                Text("Grant permission")
            }
        }

        // Device + quality attached to the transport controls (one cluster).
        Surface(
            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.4f),
            shape = RoundedCornerShape(8.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CompactDeviceField(
                    devices = inputDevices,
                    selected = selectedInputDevice,
                    onSelect = onSelectDevice,
                    enabled = !recorderActive,
                    needsPermission = showPermissionUi,
                )
                CompactQualityRow(
                    selected = selectedQuality,
                    onSelect = onSelectQuality,
                    enabled = !recorderActive,
                )
                // InputProcessing.Raw only changes anything on web (native capture is
                // already unprocessed), so only offer it there.
                if (platformKind == PlatformKind.Web) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = rawInput,
                            onCheckedChange = onRawInputChange,
                            enabled = !recorderActive,
                        )
                        Column {
                            Text("Raw input", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "Turns off the browser's echo cancellation, noise suppression and auto gain. Quieter.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    when {
                        recorderState.isPaused -> Button(
                            onClick = { recorderState.resume() },
                            enabled = !recorderState.needsPermission,
                        ) {
                            Icon(SampleIcons.Mic, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Resume")
                        }
                        recorderState.isRecording -> Button(
                            onClick = { recorderState.pause() },
                            enabled = !recorderState.needsPermission,
                        ) {
                            Icon(SampleIcons.Pause, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Pause")
                        }
                        else -> Button(
                            onClick = { recorderState.start() },
                            enabled = !recorderState.needsPermission,
                        ) {
                            Icon(SampleIcons.Mic, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Record")
                        }
                    }

                    if (recorderState.isRecording || recorderState.isPaused) {
                        OutlinedButton(
                            onClick = { recorderState.stop() },
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = MaterialTheme.colorScheme.error,
                            ),
                        ) {
                            Icon(SampleIcons.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Stop")
                        }
                    }
                }
            }
        }

        if (recorderState.isRecording || recorderState.isPaused) {
            AudioWaveform(
                amplitudes = recorderState.liveAmplitudes,
                style = WaveformStyle.Mirrored(),
                colors = sampleWaveformColors(),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(64.dp),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CompactDeviceField(
    devices: List<AudioDevice.Input>,
    selected: AudioDevice.Input?,
    onSelect: (AudioDevice.Input?) -> Unit,
    enabled: Boolean,
    needsPermission: Boolean,
) {
    var expanded by remember { mutableStateOf(false) }
    val canPickDevices = enabled && !needsPermission
    val displayValue = when {
        needsPermission -> "Grant permission to list devices"
        selected != null -> selected.name
        else -> "System default"
    }

    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { if (canPickDevices) expanded = it },
    ) {
        OutlinedTextField(
            value = displayValue,
            onValueChange = {},
            readOnly = true,
            enabled = canPickDevices,
            label = { Text("Input") },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
            supportingText = if (needsPermission) {
                { Text("Microphone access is required before devices can be listed.") }
            } else null,
            modifier = Modifier
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                .fillMaxWidth(),
            singleLine = true,
            textStyle = MaterialTheme.typography.bodySmall,
        )
        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            DropdownMenuItem(
                text = { Text("System default") },
                onClick = {
                    onSelect(null)
                    expanded = false
                },
            )
            devices.forEach { device ->
                DropdownMenuItem(
                    text = { Text(device.name) },
                    onClick = {
                        onSelect(device)
                        expanded = false
                    },
                )
            }
        }
    }
}

@Composable
private fun CompactQualityRow(
    selected: AudioQuality,
    onSelect: (AudioQuality) -> Unit,
    enabled: Boolean,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = "Quality · ${selected.format.label}",
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            AudioQuality.entries.forEachIndexed { index, quality ->
                SegmentedButton(
                    selected = quality == selected,
                    onClick = { onSelect(quality) },
                    enabled = enabled,
                    shape = SegmentedButtonDefaults.itemShape(
                        index = index,
                        count = AudioQuality.entries.size,
                    ),
                    // The selected fill already marks the choice; a checkmark clips
                    // the labels on phone-width screens.
                    icon = {},
                ) {
                    Text(quality.name, maxLines = 1, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@Composable
private fun RecordingsPanel(
    recordings: List<AudioRecording>,
    selectedRecordings: Set<AudioRecording>,
    stitchError: String?,
    onSelectedChange: (AudioRecording, Boolean) -> Unit,
    onStitch: () -> Unit,
    onSave: (AudioRecording) -> Unit,
    onDelete: (AudioRecording) -> Unit,
    modifier: Modifier = Modifier,
    embedded: Boolean = false,
) {
    SamplePanel(modifier = modifier, fillMaxHeight = !embedded) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column {
                SamplePanelLabel("Session")
                Text(
                    "${recordings.size} recording${if (recordings.size == 1) "" else "s"}",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(
                enabled = selectedRecordings.size >= 2,
                onClick = onStitch,
            ) {
                Text("Stitch (${selectedRecordings.size})")
            }
        }

        stitchError?.let { SampleErrorBanner(it) }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        if (recordings.isEmpty()) {
            Text(
                "Recordings appear here after you stop capture.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 12.dp),
            )
        } else if (embedded) {
            recordings.forEachIndexed { index, recording ->
                RecordingItem(
                    recording = recording,
                    number = recordings.size - index,
                    isSelected = recording in selectedRecordings,
                    onSelectedChange = { onSelectedChange(recording, it) },
                    onSave = { onSave(recording) },
                    onDelete = { onDelete(recording) },
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f, fill = true),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                itemsIndexed(recordings) { index, recording ->
                    RecordingItem(
                        recording = recording,
                        number = recordings.size - index,
                        isSelected = recording in selectedRecordings,
                        onSelectedChange = { onSelectedChange(recording, it) },
                        onSave = { onSave(recording) },
                        onDelete = { onDelete(recording) },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun <T : AudioDevice> DeviceSelector(
    label: String,
    devices: List<T>,
    selected: T?,
    onSelect: (T?) -> Unit,
    enabled: Boolean = true,
) {
    var expanded by remember { mutableStateOf(false) }

    SamplePanel {
        SamplePanelLabel(label)
        ExposedDropdownMenuBox(
            expanded = expanded,
            onExpandedChange = { if (enabled) expanded = it },
        ) {
            OutlinedTextField(
                value = selected?.name ?: "System default",
                onValueChange = {},
                readOnly = true,
                enabled = enabled,
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
                modifier = Modifier
                    .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                    .fillMaxWidth(),
                singleLine = true,
            )
            ExposedDropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
            ) {
                DropdownMenuItem(
                    text = { Text("System default") },
                    onClick = {
                        onSelect(null)
                        expanded = false
                    },
                )
                devices.forEach { device ->
                    DropdownMenuItem(
                        text = { Text(device.name) },
                        onClick = {
                            onSelect(device)
                            expanded = false
                        },
                    )
                }
            }
        }
    }
}

/**
 * One take in the session list: play/pause, a two-line summary that never wraps
 * per character on narrow screens, stitch selection, and an overflow menu.
 */
@Composable
private fun RecordingItem(
    recording: AudioRecording,
    number: Int,
    isSelected: Boolean,
    onSelectedChange: (Boolean) -> Unit,
    onSave: () -> Unit,
    onDelete: () -> Unit,
) {
    val playerState = rememberPlayerState(recording)
    var menuOpen by remember { mutableStateOf(false) }
    val showProgress = playerState.isPlaying || playerState.isPaused

    Surface(
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.55f),
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(start = 10.dp, end = 2.dp, top = 8.dp, bottom = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                FilledIconButton(
                    onClick = { playerState.toggle() },
                    modifier = Modifier.size(40.dp),
                ) {
                    Icon(
                        imageVector = if (playerState.isPlaying) SampleIcons.Pause else SampleIcons.PlayArrow,
                        contentDescription = if (playerState.isPlaying) "Pause take $number" else "Play take $number",
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Take $number · ${formatDurationShort(recording.calculatedDuration)}",
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${recording.format.rateAndChannels} · ${formatFileSize(recording.sizeInBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Checkbox(
                    checked = isSelected,
                    onCheckedChange = onSelectedChange,
                    modifier = Modifier.semantics { contentDescription = "Select take $number for stitching" },
                )
                Box {
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(SampleIcons.MoreVert, contentDescription = "More actions for take $number")
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text("Save as WAV") },
                            onClick = {
                                menuOpen = false
                                onSave()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Delete", color = MaterialTheme.colorScheme.error) },
                            leadingIcon = {
                                Icon(
                                    SampleIcons.Delete,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                )
                            },
                            onClick = {
                                menuOpen = false
                                onDelete()
                            },
                        )
                    }
                }
            }
            if (showProgress) {
                LinearProgressIndicator(
                    progress = { playerState.progress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 52.dp, end = 10.dp, top = 6.dp),
                )
            }
        }
    }
}
