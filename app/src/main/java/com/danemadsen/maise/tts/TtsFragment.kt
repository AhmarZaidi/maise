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
import android.widget.ArrayAdapter
import android.widget.SeekBar
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.danemadsen.maise.PREFS_SETTINGS
import com.danemadsen.maise.PREF_SPEED_STEP
import com.danemadsen.maise.R
import com.danemadsen.maise.databinding.FragmentTtsBinding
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
    private var playbackJob: Job? = null

    private var fullPcmBuffer: ShortArray? = null
    private var currentSamplePosition: Int = 0
    private var playbackState: PlaybackState = PlaybackState.IDLE
    private var isSeekingByUser: Boolean = false

    private var currentSpeed: Float = 1.0f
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

        val voiceLabels = ALL_VOICES.map { it.toString() }
        binding.voiceSpinner.adapter =
            ArrayAdapter(requireContext(), android.R.layout.simple_spinner_dropdown_item, voiceLabels)

        val savedVoiceId = prefs.getString(PREF_VOICE, DEFAULT_VOICE_ID) ?: DEFAULT_VOICE_ID
        val savedIndex = ALL_VOICES.indexOfFirst { it.id == savedVoiceId }.takeIf { it >= 0 } ?: 0
        binding.voiceSpinner.setSelection(savedIndex)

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
        binding.btnPlayPause.setOnClickListener { onPlayPauseClicked() }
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
        cachedText = null
        cachedVoiceId = null
        cachedSpeed = null
    }

    private fun onPlayPauseClicked() {
        when (playbackState) {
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
            PlaybackState.IDLE -> {
                startAudioPipeline()
            }
            PlaybackState.SYNTHESIZING -> {
                // Ignore click while generating
            }
        }
    }

    private fun startAudioPipeline() {
        val text = binding.inputText.text?.toString()?.trim()
        if (text.isNullOrEmpty()) { setStatus("Please enter some text."); return }

        val engine = tts ?: run { setStatus("Engine not ready yet."); return }
        val voiceInfo = ALL_VOICES[binding.voiceSpinner.selectedItemPosition]
        prefs.edit().putString(PREF_VOICE, voiceInfo.id).apply()

        // Check if we already have the synthesized audio cached
        if (text == cachedText && voiceInfo.id == cachedVoiceId && currentSpeed == cachedSpeed && fullPcmBuffer != null) {
            val buffer = fullPcmBuffer!!
            if (currentSamplePosition >= buffer.size) {
                currentSamplePosition = 0
            }
            startPlaybackLoop(buffer)
            return
        }

        // Otherwise synthesize from scratch
        playbackState = PlaybackState.SYNTHESIZING
        updatePlayButtonUI()
        setStatus("Synthesizing\u2026")

        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            try {
                val sentences = splitSentences(text)
                val pcmChunks = mutableListOf<ShortArray>()

                for (sentence in sentences) {
                    val pcm = engine.synthesize(sentence, voiceInfo.id, currentSpeed)
                    pcmChunks.add(pcm)
                }

                val totalSamples = pcmChunks.sumOf { it.size }
                val mergedBuffer = ShortArray(totalSamples)
                var offset = 0
                for (chunk in pcmChunks) {
                    System.arraycopy(chunk, 0, mergedBuffer, offset, chunk.size)
                    offset += chunk.size
                }

                cachedText = text
                cachedVoiceId = voiceInfo.id
                cachedSpeed = currentSpeed
                fullPcmBuffer = mergedBuffer
                currentSamplePosition = 0

                withContext(Dispatchers.Main) {
                    startPlaybackLoop(mergedBuffer)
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

    private fun startPlaybackLoop(buffer: ShortArray) {
        playbackJob?.cancel()
        ensureAudioTrack()

        playbackState = PlaybackState.PLAYING
        updatePlayButtonUI()
        setStatus("Playing\u2026")

        playbackJob = viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            audioTrack?.play()

            while (isActive && currentSamplePosition < buffer.size) {
                if (playbackState == PlaybackState.PAUSED) {
                    delay(50)
                    continue
                }

                val count = minOf(CHUNK_SIZE, buffer.size - currentSamplePosition)
                audioTrack?.write(buffer, currentSamplePosition, count)
                currentSamplePosition += count

                if (!isSeekingByUser) {
                    withContext(Dispatchers.Main) {
                        updateProgressDisplay(currentSamplePosition, buffer.size)
                    }
                }
            }

            if (currentSamplePosition >= buffer.size) {
                audioTrack?.stop()
                withContext(Dispatchers.Main) {
                    playbackState = PlaybackState.IDLE
                    currentSamplePosition = 0
                    updatePlayButtonUI()
                    updateProgressDisplay(0, buffer.size)
                    setStatus("Done")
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
        when (playbackState) {
            PlaybackState.PLAYING -> {
                b.btnPlayPause.text = "Pause"
                b.btnPlayPause.setIconResource(R.drawable.ic_pause)
                b.btnPlayPause.isEnabled = true
            }
            PlaybackState.PAUSED, PlaybackState.IDLE -> {
                b.btnPlayPause.text = "Play"
                b.btnPlayPause.setIconResource(R.drawable.ic_play)
                b.btnPlayPause.isEnabled = true
            }
            PlaybackState.SYNTHESIZING -> {
                b.btnPlayPause.text = "Synthesizing\u2026"
                b.btnPlayPause.setIconResource(R.drawable.ic_play)
                b.btnPlayPause.isEnabled = false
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
        playbackJob?.cancel()
        audioTrack?.stop()
        audioTrack?.release()
        audioTrack = null
        tts?.close()
        tts = null
        _binding = null
    }
}
