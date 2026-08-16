package com.danemadsen.maise.tts

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Bundle
import android.text.Spannable
import android.text.style.BackgroundColorSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.SeekBar
import android.widget.Toast
import androidx.appcompat.widget.TooltipCompat
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.viewpager2.widget.ViewPager2
import com.danemadsen.maise.PREFS_SETTINGS
import com.danemadsen.maise.PREF_SPEED_STEP
import com.danemadsen.maise.R
import com.danemadsen.maise.databinding.FragmentTtsBinding
import com.google.android.material.chip.Chip
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

private const val PREFS_NAME = "maise_tts_prefs"
private const val PREF_VOICE = "selected_voice"
private const val PREF_SPEED = "selected_speed"
private const val CHUNK_SIZE = 2400 // 100ms of audio at 24kHz

enum class PlaybackState {
    IDLE,
    PLAYING,
    PAUSED
}

class TtsFragment : Fragment() {

    private var _binding: FragmentTtsBinding? = null
    private val binding get() = _binding!!

    private lateinit var prefs: SharedPreferences
    private var tts: KokoroTTS? = null
    private var audioTrack: AudioTrack? = null
    private var synthesisJob: Job? = null
    private var playbackJob: Job? = null
    private var mediaSessionHelper: TtsMediaSessionHelper? = null
    private var exportManager: VoiceNoteExportManager? = null
    private var ttsExportListener: ExportProgressListener? = null

    private val pcmBufferLock = Any()
    private var activeChunks: List<TextChunk> = emptyList()
    private var fullPcmBuffer: ShortArray? = null
    private var isSynthesisComplete: Boolean = false
    private var currentSamplePosition: Int = 0
    private var playbackState: PlaybackState = PlaybackState.IDLE
    private var isSeekingByUser: Boolean = false

    private var currentSpeed: Float = 1.0f
    private var selectedVoiceId: String = DEFAULT_VOICE_ID
    private var cachedText: String? = null
    private var lastHighlightedChunkIndex: Int = -1

    private val isSynthesizingActive: Boolean
        get() = synthesisJob?.isActive == true

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentTtsBinding.inflate(inflater, container, false)
        return binding.root
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        prefs = requireContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        selectedVoiceId = prefs.getString(PREF_VOICE, DEFAULT_VOICE_ID) ?: DEFAULT_VOICE_ID
        setupVoiceChips()

        currentSpeed = prefs.getFloat(PREF_SPEED, 1.0f)
        updateSpeedDisplay()

        // Initialize Android System Media Session & Notification Helper
        setupMediaSession()

        // Initialize persistent VoiceNoteExportManager singleton
        val manager = VoiceNoteExportManager.getInstance(requireContext())
        exportManager = manager
        attachExportListeners(manager)

        // Request notification permission on Android 13+ if needed
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(requireContext(), android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                @Suppress("DEPRECATION")
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }

        setStatus("Loading models\u2026")
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            try {
                val engine = KokoroHolder.getInstance(requireContext().applicationContext)
                tts = engine
                withContext(Dispatchers.Main) {
                    if (playbackState == PlaybackState.IDLE && exportManager?.isExporting != true) {
                        setStatus("Ready")
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { setStatus("Error loading models: ${e.message}") }
            }
        }

        binding.inputText.setOnTouchListener { v, event ->
            if (v.canScrollVertically(1) || v.canScrollVertically(-1)) {
                v.parent.requestDisallowInterceptTouchEvent(true)
                if ((event.action and android.view.MotionEvent.ACTION_MASK) == android.view.MotionEvent.ACTION_UP) {
                    v.parent.requestDisallowInterceptTouchEvent(false)
                }
            }
            false
        }

        binding.inputText.doAfterTextChanged {
            val hasText = !it.isNullOrEmpty()
            val isLocked = (playbackState == PlaybackState.PLAYING || exportManager?.isExporting == true)
            if (!isLocked) {
                binding.btnClearText.visibility = if (hasText) View.VISIBLE else View.GONE
            }
            val current = it?.toString()?.trim()
            if (current != cachedText) {
                invalidateAudioCache()
            }
        }

        binding.btnClearText.setOnClickListener {
            val isLocked = (playbackState == PlaybackState.PLAYING || exportManager?.isExporting == true)
            if (!isLocked) {
                binding.inputText.text?.clear()
                clearTextHighlight()
            }
        }

        binding.btnSpeedDown.setOnClickListener {
            val step = getSpeedStep()
            val newSpeed = maxOf(0.25f, ((currentSpeed - step) * 100).roundToInt() / 100f)
            if (newSpeed != currentSpeed) {
                currentSpeed = newSpeed
                prefs.edit().putFloat(PREF_SPEED, currentSpeed).apply()
                updateSpeedDisplay()
                onMidStreamParameterChanged()
            }
        }

        binding.btnSpeedUp.setOnClickListener {
            val step = getSpeedStep()
            val newSpeed = minOf(3.00f, ((currentSpeed + step) * 100).roundToInt() / 100f)
            if (newSpeed != currentSpeed) {
                currentSpeed = newSpeed
                prefs.edit().putFloat(PREF_SPEED, currentSpeed).apply()
                updateSpeedDisplay()
                onMidStreamParameterChanged()
            }
        }

        binding.audioWaveformSeekBar.onProgressChanged = { progress, fromUser ->
            if (fromUser) {
                val buffer = fullPcmBuffer
                if (buffer != null && buffer.isNotEmpty()) {
                    val targetSample = (progress.toDouble() / binding.audioWaveformSeekBar.max * buffer.size).toInt()
                    binding.currentTimeText.text = formatTime(targetSample)
                }
            }
        }

        binding.audioWaveformSeekBar.onStartTrackingTouch = {
            isSeekingByUser = true
        }

        binding.audioWaveformSeekBar.onStopTrackingTouch = { progress ->
            isSeekingByUser = false
            val buffer = fullPcmBuffer
            if (buffer != null && buffer.isNotEmpty()) {
                val targetSample = ((progress.toDouble() / binding.audioWaveformSeekBar.max) * buffer.size)
                    .toInt().coerceIn(0, buffer.size)
                seekToSample(targetSample)
            }
        }

        binding.btnReplay5.setOnClickListener { seekBySeconds(-5) }
        binding.btnForward5.setOnClickListener { seekBySeconds(5) }

        // Main Play / Pause button
        binding.btnPlayPause.setOnClickListener { onMainPlayPauseClicked() }

        // Dedicated bottom-right circular synthesis button
        binding.btnSynthesisControl.setOnClickListener { onSynthesisControlClicked() }

        // Export button (runs independently in parallel with live playback)
        binding.btnExport.setOnClickListener { onExportButtonClicked() }

        updateUI()
    }

    private fun setupMediaSession() {
        mediaSessionHelper = TtsMediaSessionHelper(
            context = requireContext().applicationContext,
            onPlayRequested = {
                viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Main) {
                    if (playbackState == PlaybackState.PAUSED || playbackState == PlaybackState.IDLE) {
                        onMainPlayPauseClicked()
                    }
                }
            },
            onPauseRequested = {
                viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Main) {
                    if (playbackState == PlaybackState.PLAYING) {
                        onMainPlayPauseClicked()
                    }
                }
            },
            onRewindRequested = {
                viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Main) {
                    seekBySeconds(-5)
                }
            },
            onForwardRequested = {
                viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Main) {
                    seekBySeconds(5)
                }
            },
            onSeekRequested = { posMs ->
                viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Main) {
                    val targetSample = (posMs * SAMPLE_RATE / 1000).toInt()
                    seekToSample(targetSample)
                }
            }
        )
    }

    private fun setupVoiceChips() {
        val chipGroup = binding.voiceChipGroup
        chipGroup.removeAllViews()

        val bgColors = ContextCompat.getColorStateList(requireContext(), R.color.chip_bg_state_list)
        val textColors = ContextCompat.getColorStateList(requireContext(), R.color.chip_text_state_list)

        var selectedChip: Chip? = null

        for (voice in ALL_VOICES) {
            val chip = Chip(requireContext()).apply {
                id = View.generateViewId()
                text = voice.displayName
                isCheckable = true
                isClickable = true
                chipBackgroundColor = bgColors
                setTextColor(textColors)
                shapeAppearanceModel = shapeAppearanceModel.toBuilder()
                    .setAllCornerSizes(resources.displayMetrics.density * 16)
                    .build()
                chipStrokeWidth = 0f
                isCheckedIconVisible = false
                tag = voice.id
            }

            if (voice.id == selectedVoiceId) {
                chip.isChecked = true
                selectedChip = chip
            }

            chip.setOnClickListener {
                if (selectedVoiceId != voice.id) {
                    selectedVoiceId = voice.id
                    prefs.edit().putString(PREF_VOICE, voice.id).apply()
                    tts?.prewarmVoice(voice.id)
                    onMidStreamParameterChanged()
                }
            }

            chipGroup.addView(chip)
        }

        selectedChip?.let { chip ->
            binding.voiceScrollView.post {
                binding.voiceScrollView.smoothScrollTo(chip.left - 40, 0)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updateSpeedDisplay()
        updateUI()
    }

    private fun getSpeedStep(): Float {
        val settingsPrefs = requireContext().getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
        return settingsPrefs.getFloat(PREF_SPEED_STEP, 0.05f)
    }

    private fun updateSpeedDisplay() {
        _binding?.speedText?.text = String.format(Locale.US, "Speed: %.2fx", currentSpeed)
    }

    private fun invalidateAudioCache() {
        if (playbackState == PlaybackState.PLAYING || playbackState == PlaybackState.PAUSED) {
            playbackJob?.cancel()
            audioTrack?.stop()
            audioTrack?.flush()
        }
        synthesisJob?.cancel()
        synthesisJob = null
        cachedText = null
        activeChunks = emptyList()
        fullPcmBuffer = null
        currentSamplePosition = 0
        isSynthesisComplete = false
        playbackState = PlaybackState.IDLE
        clearTextHighlight()
        mediaSessionHelper?.dismiss()
        updateUI()
        updateProgressDisplay(0, 0)
    }

    /**
     * Handles dynamic speed or voice switching mid-stream:
     * Retains chunks up to current playback, invalidates subsequent chunks,
     * and resumes background synthesis from the next chunk forward with new parameters.
     */
    private fun onMidStreamParameterChanged() {
        if (playbackState == PlaybackState.IDLE) {
            return
        }

        val engine = tts ?: return
        val currentIdx = getCurrentChunkIndex()
        val startIndex = (currentIdx + 1).coerceAtMost(activeChunks.size)

        synchronized(pcmBufferLock) {
            for (i in startIndex until activeChunks.size) {
                activeChunks[i].pcm = null
                activeChunks[i].voiceId = null
                activeChunks[i].speed = null
            }
            rebuildPcmBufferFromChunks()
        }

        synthesisJob?.cancel()
        if (startIndex < activeChunks.size) {
            isSynthesisComplete = false
            startSynthesisWorker(startIndex, engine)
        }
        updateUI()
    }

    private fun getCurrentChunkIndex(): Int {
        val pos = currentSamplePosition
        for (i in activeChunks.indices) {
            val chunk = activeChunks[i]
            if (pos in chunk.startSample until chunk.endSample) {
                return i
            }
        }
        return activeChunks.indexOfLast { it.pcm != null }.takeIf { it >= 0 } ?: 0
    }

    private fun rebuildPcmBufferFromChunks() {
        var total = 0
        for (chunk in activeChunks) {
            chunk.startSample = total
            val size = chunk.pcm?.size ?: 0
            chunk.endSample = total + size
            total += size
        }

        if (total == 0) {
            fullPcmBuffer = null
            return
        }

        val merged = ShortArray(total)
        var offset = 0
        for (chunk in activeChunks) {
            val pcm = chunk.pcm ?: continue
            System.arraycopy(pcm, 0, merged, offset, pcm.size)
            offset += pcm.size
        }
        fullPcmBuffer = merged
        _binding?.audioWaveformSeekBar?.loadWaveformFromPcm(merged)
    }

    /**
     * Main Center Action Button: Pure Play / Pause Toggle.
     */
    private fun onMainPlayPauseClicked() {
        when (playbackState) {
            PlaybackState.PLAYING -> {
                playbackState = PlaybackState.PAUSED
                playbackJob?.cancel()
                playbackJob = null
                audioTrack?.pause()
                updateUI()
                setStatus("Paused")
                syncMediaSession()
            }
            PlaybackState.PAUSED -> {
                playbackState = PlaybackState.PLAYING
                updateUI()
                setStatus("Playing\u2026")

                val engine = tts
                if (engine != null && !isSynthesisComplete && !isSynthesizingActive) {
                    val currentIdx = getCurrentChunkIndex()
                    val firstUnfinished = activeChunks.indexOfFirst { it.pcm == null }
                    val startIdx = if (firstUnfinished != -1) firstUnfinished else currentIdx
                    startSynthesisWorker(startIdx, engine)
                }
                startPlaybackLoop()
                syncMediaSession()
            }
            PlaybackState.IDLE -> {
                val text = binding.inputText.text?.toString()?.trim()
                if (text.isNullOrEmpty()) {
                    setStatus("Please enter some text.")
                    return
                }

                val engine = tts ?: run {
                    setStatus("Engine not ready yet.")
                    return
                }

                prefs.edit().putString(PREF_VOICE, selectedVoiceId).apply()

                if (text == cachedText && fullPcmBuffer != null && isSynthesisComplete) {
                    if (currentSamplePosition >= (fullPcmBuffer?.size ?: 0)) {
                        currentSamplePosition = 0
                    }
                    playbackState = PlaybackState.PLAYING
                    updateUI()
                    startPlaybackLoop()
                    syncMediaSession()
                    return
                }

                synthesisJob?.cancel()
                playbackJob?.cancel()
                cachedText = text
                activeChunks = createTextChunks(text)
                fullPcmBuffer = null
                currentSamplePosition = 0
                isSynthesisComplete = false
                lastHighlightedChunkIndex = -1

                playbackState = PlaybackState.PLAYING
                updateUI()
                setStatus("Synthesizing\u2026")

                startSynthesisWorker(0, engine)
                syncMediaSession()
            }
        }
    }

    /**
     * Dedicated bottom-right circular button: Manual synthesis start/stop/pause.
     */
    private fun onSynthesisControlClicked() {
        if (isSynthesizingActive) {
            synthesisJob?.cancel()
            synthesisJob = null
            updateUI()
            if (playbackState == PlaybackState.PLAYING) {
                setStatus("Playing\u2026 (Synthesis paused)")
            } else {
                setStatus("Synthesis paused")
            }
        } else {
            val text = binding.inputText.text?.toString()?.trim()
            if (text.isNullOrEmpty()) {
                setStatus("Please enter some text.")
                return
            }

            val engine = tts ?: run {
                setStatus("Engine not ready yet.")
                return
            }

            if (text != cachedText || activeChunks.isEmpty()) {
                cachedText = text
                activeChunks = createTextChunks(text)
                fullPcmBuffer = null
                currentSamplePosition = 0
                isSynthesisComplete = false
            }

            val nextUnfinished = activeChunks.indexOfFirst { it.pcm == null }.takeIf { it >= 0 } ?: 0
            if (nextUnfinished < activeChunks.size) {
                isSynthesisComplete = false
                startSynthesisWorker(nextUnfinished, engine)
                updateUI()
                if (playbackState != PlaybackState.PLAYING) {
                    setStatus("Synthesizing\u2026 ($nextUnfinished/${activeChunks.size})")
                }
            }
        }
    }

    /**
     * Independent parallel export feature:
     * Synthesizes the full audio note in background while allowing live playback.
     */
    private fun attachExportListeners(manager: VoiceNoteExportManager) {
        ttsExportListener?.let { manager.removeListener(it) }

        val listener = object : ExportProgressListener {
            override fun onProgress(done: Int, total: Int, percent: Int) {
                _binding?.let { b ->
                    val density = b.root.resources.displayMetrics.density
                    b.btnExport.text = "($percent%)"
                    b.btnExport.setIconResource(R.drawable.ic_clear)
                    b.btnExport.iconPadding = (4 * density).toInt()
                    val lp = b.btnExport.layoutParams
                    if (lp != null && lp.width != ViewGroup.LayoutParams.WRAP_CONTENT) {
                        lp.width = ViewGroup.LayoutParams.WRAP_CONTENT
                        b.btnExport.layoutParams = lp
                    }
                    val padH = (8 * density).toInt()
                    b.btnExport.setPadding(padH, 0, padH, 0)
                    TooltipCompat.setTooltipText(b.btnExport, "Cancel Export")
                }
            }

            override fun onComplete(note: ExportedVoiceNote) {
                _binding?.let { b ->
                    val density = b.root.resources.displayMetrics.density
                    b.btnExport.text = ""
                    b.btnExport.setIconResource(R.drawable.ic_export)
                    b.btnExport.iconPadding = 0
                    val lp = b.btnExport.layoutParams
                    if (lp != null) {
                        lp.width = (32 * density).toInt()
                        b.btnExport.layoutParams = lp
                    }
                    b.btnExport.setPadding(0, 0, 0, 0)
                    TooltipCompat.setTooltipText(b.btnExport, "Export Voice Note")
                }
                updateUI()
                val root = _binding?.root ?: return
                Snackbar.make(root, "Exported: ${note.title}", Snackbar.LENGTH_LONG)
                    .setAction("View") {
                        val pager = activity?.findViewById<ViewPager2>(R.id.viewPager)
                        pager?.currentItem = 2
                    }
                    .show()
            }

            override fun onError(error: String) {
                _binding?.let { b ->
                    val density = b.root.resources.displayMetrics.density
                    b.btnExport.text = ""
                    b.btnExport.setIconResource(R.drawable.ic_export)
                    b.btnExport.iconPadding = 0
                    val lp = b.btnExport.layoutParams
                    if (lp != null) {
                        lp.width = (32 * density).toInt()
                        b.btnExport.layoutParams = lp
                    }
                    b.btnExport.setPadding(0, 0, 0, 0)
                    TooltipCompat.setTooltipText(b.btnExport, "Export Voice Note")
                }
                updateUI()
                context?.let { ctx ->
                    Toast.makeText(ctx, "Export failed: $error", Toast.LENGTH_LONG).show()
                }
            }

            override fun onCancelled() {
                _binding?.let { b ->
                    val density = b.root.resources.displayMetrics.density
                    b.btnExport.text = ""
                    b.btnExport.setIconResource(R.drawable.ic_export)
                    b.btnExport.iconPadding = 0
                    val lp = b.btnExport.layoutParams
                    if (lp != null) {
                        lp.width = (32 * density).toInt()
                        b.btnExport.layoutParams = lp
                    }
                    b.btnExport.setPadding(0, 0, 0, 0)
                    TooltipCompat.setTooltipText(b.btnExport, "Export Voice Note")
                }
                updateUI()
            }
        }
        ttsExportListener = listener
        manager.addListener(listener)
    }

    private fun onExportButtonClicked() {
        val manager = exportManager ?: return

        if (manager.isExporting) {
            manager.cancelExport()
            updateUI()
            Toast.makeText(requireContext(), "Export cancelled", Toast.LENGTH_SHORT).show()
            return
        }

        val text = binding.inputText.text?.toString()?.trim()
        if (text.isNullOrEmpty()) {
            Toast.makeText(requireContext(), "Please enter text to export", Toast.LENGTH_SHORT).show()
            return
        }

        val engine = tts ?: run {
            Toast.makeText(requireContext(), "Engine not ready yet", Toast.LENGTH_SHORT).show()
            return
        }

        attachExportListeners(manager)
        updateUI()

        manager.startExport(
            text = text,
            voiceId = selectedVoiceId,
            speed = currentSpeed,
            ttsEngine = engine
        )
        updateUI()
    }

    private fun startSynthesisWorker(startIndex: Int, engine: KokoroTTS) {
        val totalChunks = activeChunks.size
        synthesisJob = viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            try {
                for (index in startIndex until totalChunks) {
                    if (!isActive) return@launch
                    val chunk = activeChunks[index]

                    val chunkPcm = engine.synthesize(chunk.text, selectedVoiceId, currentSpeed)
                    if (!isActive) return@launch

                    synchronized(pcmBufferLock) {
                        chunk.pcm = chunkPcm
                        chunk.voiceId = selectedVoiceId
                        chunk.speed = currentSpeed
                        rebuildPcmBufferFromChunks()
                    }

                    // On chunk 0 completion, start playback loop if user requested playback
                    if (index == 0 && playbackState == PlaybackState.PLAYING) {
                        withContext(Dispatchers.Main) {
                            startPlaybackLoop()
                            syncMediaSession()
                        }
                    }

                    withContext(Dispatchers.Main) {
                        updateUI()
                        if (playbackState == PlaybackState.PLAYING) {
                            if (index + 1 == totalChunks) {
                                setStatus("Playing\u2026")
                            } else {
                                setStatus("Playing\u2026 (${index + 1}/$totalChunks)")
                            }
                        } else {
                            setStatus("Synthesizing\u2026 (${index + 1}/$totalChunks)")
                        }
                    }
                }

                isSynthesisComplete = true
                withContext(Dispatchers.Main) {
                    updateUI()
                    syncMediaSession()
                    if (playbackState == PlaybackState.PLAYING) {
                        setStatus("Playing\u2026")
                    } else if (playbackState == PlaybackState.IDLE) {
                        setStatus("Synthesis complete. Ready to play.")
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    updateUI()
                    setStatus("Synthesis Error: ${e.message}")
                }
            }
        }
    }

    private fun startPlaybackLoop() {
        playbackJob?.cancel()
        ensureAudioTrack()

        playbackJob = viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            audioTrack?.play()

            while (isActive && playbackState == PlaybackState.PLAYING) {
                val buffer: ShortArray?
                synchronized(pcmBufferLock) {
                    buffer = fullPcmBuffer
                }
                val bufferSize = buffer?.size ?: 0

                if (buffer != null && currentSamplePosition < bufferSize) {
                    val count = minOf(CHUNK_SIZE, bufferSize - currentSamplePosition)
                    audioTrack?.write(buffer, currentSamplePosition, count)
                    currentSamplePosition += count

                    if (!isSeekingByUser) {
                        withContext(Dispatchers.Main) {
                            updateProgressDisplay(currentSamplePosition, bufferSize)
                        }
                    }
                } else if (isSynthesisComplete && currentSamplePosition >= bufferSize && bufferSize > 0) {
                    audioTrack?.stop()
                    withContext(Dispatchers.Main) {
                        playbackState = PlaybackState.PAUSED
                        playbackJob = null
                        currentSamplePosition = 0
                        clearTextHighlight()
                        mediaSessionHelper?.dismiss()
                        updateUI()
                        updateProgressDisplay(0, bufferSize)
                        setStatus("Done")
                    }
                    break
                } else {
                    delay(30)
                }
            }
        }
    }

    private fun seekToSample(sampleIndex: Int) {
        val buffer = fullPcmBuffer ?: return
        currentSamplePosition = sampleIndex.coerceIn(0, buffer.size)
        audioTrack?.pause()
        audioTrack?.flush()
        if (playbackState == PlaybackState.PLAYING) {
            startPlaybackLoop()
        }
        updateProgressDisplay(currentSamplePosition, buffer.size)
        syncMediaSession()
    }

    private fun seekBySeconds(seconds: Int) {
        val buffer = fullPcmBuffer ?: return
        val deltaSamples = seconds * SAMPLE_RATE
        val target = (currentSamplePosition + deltaSamples).coerceIn(0, buffer.size)
        seekToSample(target)
    }

    private fun syncMediaSession() {
        val voiceName = ALL_VOICES.find { it.id == selectedVoiceId }?.name ?: "Kokoro"
        val textPreview = cachedText?.take(60) ?: binding.inputText.text?.take(60)?.toString() ?: "Text-to-Speech"
        val currentPosMs = (currentSamplePosition.toLong() * 1000L / SAMPLE_RATE)
        val totalDurationMs = ((fullPcmBuffer?.size ?: 0).toLong() * 1000L / SAMPLE_RATE)

        if (playbackState == PlaybackState.PLAYING || playbackState == PlaybackState.PAUSED) {
            mediaSessionHelper?.updatePlaybackState(
                isPlaying = (playbackState == PlaybackState.PLAYING),
                currentPosMs = currentPosMs,
                totalDurationMs = totalDurationMs,
                textPreview = textPreview,
                voiceName = voiceName
            )
        } else {
            mediaSessionHelper?.dismiss()
        }
    }

    private fun ensureAudioTrack() {
        if (audioTrack == null) {
            val minBuf = AudioTrack.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            audioTrack = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 4)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }
    }

    private fun updateUI() {
        val b = _binding ?: return
        val isExporting = exportManager?.isExporting == true
        val isInputLocked = (playbackState == PlaybackState.PLAYING || isExporting)

        // Lock/unlock input editing & clear button
        b.inputText.isFocusable = !isInputLocked
        b.inputText.isFocusableInTouchMode = !isInputLocked
        b.inputText.isCursorVisible = !isInputLocked

        b.btnClearText.isEnabled = !isInputLocked
        b.btnClearText.visibility = if (!isInputLocked && !b.inputText.text.isNullOrEmpty()) View.VISIBLE else View.GONE

        // Main Center Play / Pause button
        when (playbackState) {
            PlaybackState.PLAYING -> {
                b.btnPlayPause.setIconResource(R.drawable.ic_pause)
            }
            PlaybackState.PAUSED, PlaybackState.IDLE -> {
                b.btnPlayPause.setIconResource(R.drawable.ic_play)
            }
        }

        // Dedicated bottom-right circular synthesis button & tooltip
        if (isSynthesizingActive) {
            b.btnSynthesisControl.setIconResource(R.drawable.ic_stop)
            TooltipCompat.setTooltipText(b.btnSynthesisControl, "Pause / Stop Synthesis")
        } else {
            b.btnSynthesisControl.setIconResource(R.drawable.ic_synthesize)
            TooltipCompat.setTooltipText(b.btnSynthesisControl, "Synthesize / Resume Synthesis")
        }

        // Export button state
        if (!isExporting) {
            b.btnExport.text = ""
            b.btnExport.setIconResource(R.drawable.ic_export)
            b.btnExport.iconPadding = 0
            b.btnExport.layoutParams = b.btnExport.layoutParams.apply {
                width = (32 * resources.displayMetrics.density).toInt()
            }
            b.btnExport.setPadding(0, 0, 0, 0)
            TooltipCompat.setTooltipText(b.btnExport, "Export Voice Note")
        } else {
            val percent = exportManager?.currentProgressPercent ?: 0
            b.btnExport.text = "($percent%)"
            b.btnExport.setIconResource(R.drawable.ic_clear)
            b.btnExport.iconPadding = (4 * resources.displayMetrics.density).toInt()
            b.btnExport.layoutParams = b.btnExport.layoutParams.apply {
                width = ViewGroup.LayoutParams.WRAP_CONTENT
            }
            val padH = (8 * resources.displayMetrics.density).toInt()
            b.btnExport.setPadding(padH, 0, padH, 0)
            TooltipCompat.setTooltipText(b.btnExport, "Cancel Export")
        }
    }

    private fun updateProgressDisplay(currentSample: Int, totalSamples: Int) {
        val b = _binding ?: return
        if (totalSamples > 0) {
            val progress = ((currentSample.toDouble() / totalSamples) * b.audioWaveformSeekBar.max).toInt()
            b.audioWaveformSeekBar.progress = progress
            b.currentTimeText.text = formatTime(currentSample)
            b.totalTimeText.text = formatTime(totalSamples)
            highlightSpokenText(currentSample)
        } else {
            b.audioWaveformSeekBar.progress = 0
            b.currentTimeText.text = "00:00"
            b.totalTimeText.text = "00:00"
            clearTextHighlight()
        }
    }

    /**
     * Highlights the sentence chunk currently being spoken and auto-scrolls
     * the text input box so the user always sees what is being voiced.
     */
    private fun highlightSpokenText(samplePos: Int) {
        val b = _binding ?: return
        val chunkIdx = activeChunks.indexOfFirst { samplePos in it.startSample until it.endSample }
        if (chunkIdx == -1 || chunkIdx == lastHighlightedChunkIndex) return

        lastHighlightedChunkIndex = chunkIdx
        val chunk = activeChunks[chunkIdx]
        val editable = b.inputText.text ?: return

        val highlightColor = ContextCompat.getColor(requireContext(), R.color.highlight_text_bg)
        val start = chunk.startCharIndex.coerceIn(0, editable.length)
        val end = chunk.endCharIndex.coerceIn(0, editable.length)

        val oldSpans = editable.getSpans(0, editable.length, BackgroundColorSpan::class.java)
        for (span in oldSpans) {
            editable.removeSpan(span)
        }

        if (start < end) {
            editable.setSpan(
                BackgroundColorSpan(highlightColor),
                start,
                end,
                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )

            // Auto-scroll input view if the highlighted line is out of visible bounds
            val layout = b.inputText.layout
            if (layout != null && start < editable.length) {
                val line = layout.getLineForOffset(start)
                val lineTop = layout.getLineTop(line)
                val scrollY = b.inputText.scrollY
                val visibleHeight = b.inputText.height - b.inputText.paddingTop - b.inputText.paddingBottom
                if (lineTop < scrollY || lineTop > scrollY + visibleHeight - 60) {
                    b.inputText.scrollTo(0, maxOf(0, lineTop - 40))
                }
            }
        }
    }

    private fun clearTextHighlight() {
        val b = _binding ?: return
        lastHighlightedChunkIndex = -1
        val editable = b.inputText.text ?: return
        val oldSpans = editable.getSpans(0, editable.length, BackgroundColorSpan::class.java)
        for (span in oldSpans) {
            editable.removeSpan(span)
        }
    }

    private fun formatTime(sampleCount: Int): String {
        val totalSeconds = sampleCount / SAMPLE_RATE
        val minutes = totalSeconds / 60
        val seconds = totalSeconds % 60
        return String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }

    private fun setStatus(msg: String) { _binding?.statusText?.text = msg }

    override fun onDestroyView() {
        super.onDestroyView()
        ttsExportListener?.let {
            exportManager?.removeListener(it)
            ttsExportListener = null
        }
        exportManager = null
        synthesisJob?.cancel()
        synthesisJob = null
        playbackJob?.cancel()
        playbackJob = null
        try {
            audioTrack?.stop()
            audioTrack?.release()
        } catch (e: Exception) {
            // Safe ignore
        }
        audioTrack = null
        try {
            mediaSessionHelper?.release()
        } catch (e: Exception) {
            // Safe ignore
        }
        mediaSessionHelper = null
        tts = null
        _binding = null
    }
}
