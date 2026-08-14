package com.danemadsen.maise.tts

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.SeekBar
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.danemadsen.maise.PREFS_SETTINGS
import com.danemadsen.maise.PREF_SPEED_STEP
import com.danemadsen.maise.R
import com.danemadsen.maise.databinding.FragmentTtsBinding
import com.google.android.material.chip.Chip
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
    SYNTHESIZING,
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

    private val pcmBufferLock = Any()
    private var fullPcmBuffer: ShortArray? = null
    private var isSynthesisComplete: Boolean = false
    private var currentSamplePosition: Int = 0
    private var playbackState: PlaybackState = PlaybackState.IDLE
    private var isSeekingByUser: Boolean = false

    private var currentSpeed: Float = 1.0f
    private var selectedVoiceId: String = DEFAULT_VOICE_ID
    private var cachedText: String? = null
    private var cachedVoiceId: String? = null
    private var cachedSpeed: Float? = null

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

        setStatus("Loading models\u2026")
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            try {
                tts = KokoroTTS(requireContext().applicationContext)
                withContext(Dispatchers.Main) { setStatus("Ready") }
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
            if (playbackState != PlaybackState.SYNTHESIZING) {
                binding.btnClearText.visibility = if (hasText) View.VISIBLE else View.GONE
            }
            val current = it?.toString()?.trim()
            if (current != cachedText && playbackState != PlaybackState.SYNTHESIZING) {
                invalidateAudioCache()
            }
        }

        binding.btnClearText.setOnClickListener {
            binding.inputText.text?.clear()
        }

        binding.btnSpeedDown.setOnClickListener {
            val step = getSpeedStep()
            currentSpeed = ((currentSpeed - step) * 100).roundToInt() / 100f
            currentSpeed = maxOf(0.25f, currentSpeed)
            prefs.edit().putFloat(PREF_SPEED, currentSpeed).apply()
            updateSpeedDisplay()
            invalidateAudioCache()
        }

        binding.btnSpeedUp.setOnClickListener {
            val step = getSpeedStep()
            currentSpeed = ((currentSpeed + step) * 100).roundToInt() / 100f
            currentSpeed = minOf(3.00f, currentSpeed)
            prefs.edit().putFloat(PREF_SPEED, currentSpeed).apply()
            updateSpeedDisplay()
            invalidateAudioCache()
        }

        binding.audioSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val buffer = fullPcmBuffer ?: return
                    val targetSample = (progress.toDouble() / (seekBar?.max ?: 1000) * buffer.size).toInt()
                    binding.timeText.text = "${formatTime(targetSample)} / ${formatTime(buffer.size)}"
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isSeekingByUser = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isSeekingByUser = false
                val buffer = fullPcmBuffer ?: return
                val targetSample = ((seekBar?.progress ?: 0).toDouble() / (seekBar?.max ?: 1000) * buffer.size)
                    .toInt().coerceIn(0, buffer.size)
                seekToSample(targetSample)
            }
        })

        binding.btnReplay5.setOnClickListener { seekBySeconds(-5) }
        binding.btnForward5.setOnClickListener { seekBySeconds(5) }
        binding.btnPlayPause.setOnClickListener { onMainActionButtonClicked() }

        updatePlayButtonUI()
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
                    invalidateAudioCache()
                }
            }

            chipGroup.addView(chip)
        }

        // Scroll to the selected chip on initial layout
        selectedChip?.let { chip ->
            binding.voiceScrollView.post {
                binding.voiceScrollView.smoothScrollTo(chip.left - 40, 0)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updateSpeedDisplay()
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
        }
        cachedText = null
        cachedVoiceId = null
        cachedSpeed = null
        fullPcmBuffer = null
        currentSamplePosition = 0
        isSynthesisComplete = false
        playbackState = PlaybackState.IDLE
        updatePlayButtonUI()
        updateProgressDisplay(0, 0)
    }

    private fun onMainActionButtonClicked() {
        when (playbackState) {
            PlaybackState.IDLE -> {
                startSynthesisAndPlayback()
            }
            PlaybackState.SYNTHESIZING -> {
                synthesisJob?.cancel()
                synthesisJob = null
                playbackJob?.cancel()
                audioTrack?.stop()
                audioTrack?.flush()
                playbackState = PlaybackState.IDLE
                updatePlayButtonUI()
                setStatus("Synthesis stopped")
            }
            PlaybackState.PLAYING -> {
                playbackState = PlaybackState.PAUSED
                audioTrack?.pause()
                updatePlayButtonUI()
                setStatus("Paused")
            }
            PlaybackState.PAUSED -> {
                playbackState = PlaybackState.PLAYING
                audioTrack?.play()
                updatePlayButtonUI()
                setStatus("Playing\u2026")
            }
        }
    }

    private fun startSynthesisAndPlayback() {
        val text = binding.inputText.text?.toString()?.trim()
        if (text.isNullOrEmpty()) {
            setStatus("Please enter some text.")
            return
        }

        val engine = tts ?: run {
            setStatus("Engine not ready yet.")
            return
        }

        val voiceId = selectedVoiceId
        prefs.edit().putString(PREF_VOICE, voiceId).apply()

        // If audio is already synthesized and cached, simply play it
        if (text == cachedText && voiceId == cachedVoiceId && currentSpeed == cachedSpeed && fullPcmBuffer != null && isSynthesisComplete) {
            val buffer = fullPcmBuffer!!
            if (currentSamplePosition >= buffer.size) {
                currentSamplePosition = 0
            }
            startPlaybackLoop()
            return
        }

        synthesisJob?.cancel()
        playbackJob?.cancel()
        fullPcmBuffer = null
        currentSamplePosition = 0
        isSynthesisComplete = false

        playbackState = PlaybackState.SYNTHESIZING
        updatePlayButtonUI()

        synthesisJob = viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            try {
                val sentences = splitSentences(text)
                val totalSentences = sentences.size

                withContext(Dispatchers.Main) {
                    setStatus("Synthesizing\u2026 (0/$totalSentences)")
                }

                for ((index, sentence) in sentences.withIndex()) {
                    if (!isActive) return@launch

                    val chunkPcm = engine.synthesize(sentence, voiceId, currentSpeed)
                    if (!isActive) return@launch

                    synchronized(pcmBufferLock) {
                        val old = fullPcmBuffer
                        if (old == null) {
                            fullPcmBuffer = chunkPcm
                        } else {
                            val merged = ShortArray(old.size + chunkPcm.size)
                            System.arraycopy(old, 0, merged, 0, old.size)
                            System.arraycopy(chunkPcm, 0, merged, old.size, chunkPcm.size)
                            fullPcmBuffer = merged
                        }
                    }

                    // Start streaming audio playback immediately after the first chunk is synthesized
                    if (index == 0) {
                        withContext(Dispatchers.Main) {
                            if (playbackState == PlaybackState.SYNTHESIZING) {
                                startPlaybackLoop()
                            }
                        }
                    }

                    withContext(Dispatchers.Main) {
                        if (playbackState == PlaybackState.PLAYING) {
                            if (index + 1 == totalSentences) {
                                setStatus("Playing\u2026")
                            } else {
                                setStatus("Playing\u2026 (${index + 1}/$totalSentences)")
                            }
                        } else if (playbackState == PlaybackState.SYNTHESIZING) {
                            setStatus("Synthesizing\u2026 (${index + 1}/$totalSentences)")
                        }
                    }
                }

                isSynthesisComplete = true
                cachedText = text
                cachedVoiceId = voiceId
                cachedSpeed = currentSpeed

                withContext(Dispatchers.Main) {
                    if (playbackState == PlaybackState.PLAYING) {
                        setStatus("Playing\u2026")
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    playbackState = PlaybackState.IDLE
                    updatePlayButtonUI()
                    setStatus("Error: ${e.message}")
                }
            }
        }
    }

    private fun startPlaybackLoop() {
        playbackJob?.cancel()
        ensureAudioTrack()

        playbackState = PlaybackState.PLAYING
        updatePlayButtonUI()

        playbackJob = viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            audioTrack?.play()

            while (isActive) {
                if (playbackState == PlaybackState.PAUSED) {
                    delay(50)
                    continue
                }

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
                        currentSamplePosition = 0
                        updatePlayButtonUI()
                        updateProgressDisplay(0, bufferSize)
                        setStatus("Done")
                    }
                    break
                } else {
                    // Waiting for the next chunk from background synthesizer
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
            audioTrack?.play()
        }
        updateProgressDisplay(currentSamplePosition, buffer.size)
    }

    private fun seekBySeconds(seconds: Int) {
        val buffer = fullPcmBuffer ?: return
        val deltaSamples = seconds * SAMPLE_RATE
        val target = (currentSamplePosition + deltaSamples).coerceIn(0, buffer.size)
        seekToSample(target)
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

    private fun updatePlayButtonUI() {
        val b = _binding ?: return
        val isSynthesizing = (playbackState == PlaybackState.SYNTHESIZING)

        // Input and Clear button state
        b.inputText.isEnabled = !isSynthesizing
        b.btnClearText.isEnabled = !isSynthesizing
        b.btnClearText.visibility = if (!isSynthesizing && !b.inputText.text.isNullOrEmpty()) View.VISIBLE else View.GONE

        // Scrub bar and time labels
        b.audioSeekBar.isEnabled = !isSynthesizing
        b.audioSeekBar.alpha = if (isSynthesizing) 0.35f else 1.0f
        b.timeText.alpha = if (isSynthesizing) 0.35f else 1.0f

        // Controls and adjustments
        b.btnReplay5.isEnabled = !isSynthesizing
        b.btnForward5.isEnabled = !isSynthesizing
        b.btnSpeedDown.isEnabled = !isSynthesizing
        b.btnSpeedUp.isEnabled = !isSynthesizing

        // Voice chips
        for (i in 0 until b.voiceChipGroup.childCount) {
            b.voiceChipGroup.getChildAt(i).isEnabled = !isSynthesizing
        }

        // Action button text and icon
        when (playbackState) {
            PlaybackState.IDLE -> {
                b.btnPlayPause.text = "Synthesize"
                b.btnPlayPause.setIconResource(R.drawable.ic_synthesize)
                b.btnPlayPause.isEnabled = true
            }
            PlaybackState.SYNTHESIZING -> {
                b.btnPlayPause.text = "Stop"
                b.btnPlayPause.setIconResource(R.drawable.ic_stop)
                b.btnPlayPause.isEnabled = true
            }
            PlaybackState.PLAYING -> {
                b.btnPlayPause.text = "Pause"
                b.btnPlayPause.setIconResource(R.drawable.ic_pause)
                b.btnPlayPause.isEnabled = true
            }
            PlaybackState.PAUSED -> {
                b.btnPlayPause.text = "Play"
                b.btnPlayPause.setIconResource(R.drawable.ic_play)
                b.btnPlayPause.isEnabled = true
            }
        }
    }

    private fun updateProgressDisplay(currentSample: Int, totalSamples: Int) {
        val b = _binding ?: return
        if (totalSamples > 0) {
            val progress = ((currentSample.toDouble() / totalSamples) * b.audioSeekBar.max).toInt()
            b.audioSeekBar.progress = progress
            b.timeText.text = "${formatTime(currentSample)} / ${formatTime(totalSamples)}"
        } else {
            b.audioSeekBar.progress = 0
            b.timeText.text = "00:00 / 00:00"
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
        synthesisJob?.cancel()
        playbackJob?.cancel()
        audioTrack?.stop()
        audioTrack?.release()
        audioTrack = null
        tts?.close()
        tts = null
        _binding = null
    }
}
