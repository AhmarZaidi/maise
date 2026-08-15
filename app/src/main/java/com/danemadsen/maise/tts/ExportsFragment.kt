package com.danemadsen.maise.tts

import android.app.AlertDialog
import android.content.Context
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.Build
import android.os.Bundle
import android.text.Spannable
import android.text.SpannableString
import android.text.style.BackgroundColorSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.danemadsen.maise.PREFS_SETTINGS
import com.danemadsen.maise.PREF_SPEED_STEP
import com.danemadsen.maise.R
import com.danemadsen.maise.databinding.FragmentExportsBinding
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

class ExportsFragment : Fragment() {

    private var _binding: FragmentExportsBinding? = null
    private val binding get() = _binding!!

    private lateinit var repository: VoiceNoteRepository
    private lateinit var adapter: ExportsAdapter
    private var currentOpenNote: ExportedVoiceNote? = null
    private var mediaPlayer: MediaPlayer? = null
    private var playbackMonitorJob: Job? = null

    private var detailSpeed: Float = 1.0f
    private var isDetailSeeking: Boolean = false
    private var lastHighlightIndex: Int = -1
    private var detailExportListener: ExportProgressListener? = null

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentExportsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        repository = VoiceNoteRepository(requireContext())

        adapter = ExportsAdapter(emptyList()) { note ->
            openNoteDetail(note)
        }

        binding.recyclerExports.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerExports.adapter = adapter

        binding.btnDetailBack.setOnClickListener {
            closeNoteDetail()
        }

        // Handle Android system back gesture when in detail view
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (binding.layoutVoiceNoteDetail.visibility == View.VISIBLE) {
                    closeNoteDetail()
                } else {
                    isEnabled = false
                    requireActivity().onBackPressed()
                }
            }
        })

        loadNotesList()
    }

    override fun onResume() {
        super.onResume()
        if (binding.layoutVoiceNoteDetail.visibility != View.VISIBLE) {
            loadNotesList()
        }
    }

    private fun loadNotesList() {
        val notes = repository.getAllNotes()
        adapter.updateData(notes)
        binding.layoutEmptyState.visibility = if (notes.isEmpty()) View.VISIBLE else View.GONE
        binding.recyclerExports.visibility = if (notes.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun openNoteDetail(note: ExportedVoiceNote) {
        currentOpenNote = note
        binding.layoutExportsList.visibility = View.GONE
        binding.layoutVoiceNoteDetail.visibility = View.VISIBLE

        binding.editDetailTitle.setText(note.title)
        binding.detailText.text = note.text
        clearDetailHighlight()

        // Auto-save title on focus lost or Done pressed
        binding.editDetailTitle.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                saveTitleChange()
            }
        }
        binding.editDetailTitle.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                saveTitleChange()
                binding.editDetailTitle.clearFocus()
                true
            } else false
        }

        // Export progress badge next to save button
        val exportManager = VoiceNoteExportManager.getInstance(requireContext())
        detailExportListener?.let { exportManager.removeListener(it) }

        val isThisNoteExporting = exportManager.isExporting && exportManager.currentExportId == note.id

        if (isThisNoteExporting) {
            binding.txtDetailExportProgress.visibility = View.VISIBLE
            binding.txtDetailExportProgress.text = "(${exportManager.currentProgressPercent}%)"

            val listener = object : ExportProgressListener {
                override fun onProgress(done: Int, total: Int, percent: Int) {
                    _binding?.let { b ->
                        if (currentOpenNote?.id == note.id) {
                            b.txtDetailExportProgress.visibility = View.VISIBLE
                            b.txtDetailExportProgress.text = "($percent%)"
                        }
                    }
                }

                override fun onComplete(note: ExportedVoiceNote) {
                    _binding?.let { b ->
                        if (currentOpenNote?.id == note.id) {
                            b.txtDetailExportProgress.visibility = View.GONE
                            currentOpenNote = note
                            initMediaPlayer(note)
                        }
                    }
                }

                override fun onError(error: String) {
                    _binding?.txtDetailExportProgress?.visibility = View.GONE
                }

                override fun onCancelled() {
                    _binding?.txtDetailExportProgress?.visibility = View.GONE
                }
            }
            detailExportListener = listener
            exportManager.addListener(listener)
        } else {
            binding.txtDetailExportProgress.visibility = View.GONE
        }

        // Save to Downloads button
        binding.btnDetailSaveToDownloads.setOnClickListener {
            val path = repository.saveToDownloads(note)
            if (path != null) {
                Snackbar.make(binding.root, "Saved to $path", Snackbar.LENGTH_LONG).show()
            } else {
                Toast.makeText(requireContext(), "Failed to save file", Toast.LENGTH_SHORT).show()
            }
        }

        // Delete button
        binding.btnDetailDelete.setOnClickListener {
            AlertDialog.Builder(requireContext())
                .setTitle("Delete Voice Note")
                .setMessage("Are you sure you want to delete '${note.title}'?")
                .setPositiveButton("Delete") { _, _ ->
                    repository.deleteNote(note.id)
                    closeNoteDetail()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        // Speed controls
        detailSpeed = 1.0f
        updateDetailSpeedDisplay()

        binding.btnDetailSpeedDown.setOnClickListener {
            val step = getSpeedStep()
            val newSpeed = maxOf(0.25f, ((detailSpeed - step) * 100).roundToInt() / 100f)
            if (newSpeed != detailSpeed) {
                detailSpeed = newSpeed
                updateDetailSpeedDisplay()
                applyPlayerSpeed()
            }
        }

        binding.btnDetailSpeedUp.setOnClickListener {
            val step = getSpeedStep()
            val newSpeed = minOf(3.00f, ((detailSpeed + step) * 100).roundToInt() / 100f)
            if (newSpeed != detailSpeed) {
                detailSpeed = newSpeed
                updateDetailSpeedDisplay()
                applyPlayerSpeed()
            }
        }

        // Initialize Media Player
        initMediaPlayer(note)

        // Transport controls
        binding.btnDetailPlayPause.setOnClickListener {
            togglePlayPause()
        }

        binding.btnDetailReplay5.setOnClickListener {
            val player = mediaPlayer ?: return@setOnClickListener
            val target = maxOf(0, player.currentPosition - 5000)
            player.seekTo(target)
            updateDetailProgressUI()
        }

        binding.btnDetailForward5.setOnClickListener {
            val player = mediaPlayer ?: return@setOnClickListener
            val target = minOf(player.duration, player.currentPosition + 5000)
            player.seekTo(target)
            updateDetailProgressUI()
        }

        binding.detailSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val player = mediaPlayer ?: return
                    val targetMs = (progress.toDouble() / (seekBar?.max ?: 1000) * player.duration).toInt()
                    binding.detailTimeText.text = "${formatMs(targetMs.toLong())} / ${formatMs(player.duration.toLong())}"
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isDetailSeeking = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isDetailSeeking = false
                val player = mediaPlayer ?: return
                val targetMs = ((seekBar?.progress ?: 0).toDouble() / (seekBar?.max ?: 1000) * player.duration).toInt()
                player.seekTo(targetMs)
                updateDetailProgressUI()
            }
        })
    }

    private fun initMediaPlayer(note: ExportedVoiceNote) {
        releaseMediaPlayer()
        val audioFile = repository.getAudioFile(note)
        if (!audioFile.exists()) {
            Toast.makeText(requireContext(), "Audio file not found", Toast.LENGTH_SHORT).show()
            return
        }

        try {
            mediaPlayer = MediaPlayer().apply {
                setDataSource(audioFile.absolutePath)
                prepare()
                setOnCompletionListener {
                    binding.btnDetailPlayPause.text = "Play"
                    binding.btnDetailPlayPause.setIconResource(R.drawable.ic_play)
                    binding.detailSeekBar.progress = 0
                    clearDetailHighlight()
                    updateDetailProgressUI()
                }
            }
            updateDetailProgressUI()
            updateDetailPlayButtonUI()
        } catch (e: Exception) {
            Toast.makeText(requireContext(), "Error opening audio: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun togglePlayPause() {
        val player = mediaPlayer ?: return
        if (player.isPlaying) {
            player.pause()
            updateDetailPlayButtonUI()
        } else {
            applyPlayerSpeed()
            player.start()
            updateDetailPlayButtonUI()
            startPlaybackMonitor()
        }
    }

    private fun applyPlayerSpeed() {
        val player = mediaPlayer ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                val params = player.playbackParams
                params.speed = detailSpeed
                player.playbackParams = params
            } catch (e: Exception) {
                // Ignore if not supported
            }
        }
    }

    private fun startPlaybackMonitor() {
        playbackMonitorJob?.cancel()
        playbackMonitorJob = viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Main) {
            while (isActive) {
                val player = mediaPlayer
                if (player != null && player.isPlaying) {
                    if (!isDetailSeeking) {
                        updateDetailProgressUI()
                        highlightDetailSpokenText(player.currentPosition.toLong())
                    }
                    delay(50)
                } else {
                    break
                }
            }
        }
    }

    private fun updateDetailProgressUI() {
        val player = mediaPlayer ?: return
        val duration = player.duration.toLong()
        val current = player.currentPosition.toLong()

        if (duration > 0) {
            val progress = ((current.toDouble() / duration) * binding.detailSeekBar.max).toInt()
            binding.detailSeekBar.progress = progress
            binding.detailTimeText.text = "${formatMs(current)} / ${formatMs(duration)}"
        } else {
            binding.detailSeekBar.progress = 0
            binding.detailTimeText.text = "00:00 / 00:00"
        }
    }

    private fun highlightDetailSpokenText(currentPosMs: Long) {
        val note = currentOpenNote ?: return
        val timingIdx = note.timings.indexOfFirst { currentPosMs in it.startMs..it.endMs }
        if (timingIdx == -1 || timingIdx == lastHighlightIndex) return

        lastHighlightIndex = timingIdx
        val timing = note.timings[timingIdx]
        val fullText = note.text

        val start = timing.startChar.coerceIn(0, fullText.length)
        val end = timing.endChar.coerceIn(0, fullText.length)

        val spannable = SpannableString(fullText)
        val highlightColor = ContextCompat.getColor(requireContext(), R.color.highlight_text_bg)

        if (start < end) {
            spannable.setSpan(
                BackgroundColorSpan(highlightColor),
                start,
                end,
                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            binding.detailText.text = spannable

            // Auto-scroll detail view
            val layout = binding.detailText.layout
            if (layout != null && start < fullText.length) {
                val line = layout.getLineForOffset(start)
                val lineTop = layout.getLineTop(line)
                val scrollY = binding.detailScrollView.scrollY
                val height = binding.detailScrollView.height
                if (lineTop < scrollY || lineTop > scrollY + height - 80) {
                    binding.detailScrollView.smoothScrollTo(0, maxOf(0, lineTop - 40))
                }
            }
        }
    }

    private fun clearDetailHighlight() {
        lastHighlightIndex = -1
        currentOpenNote?.let {
            binding.detailText.text = it.text
        }
    }

    private fun updateDetailPlayButtonUI() {
        val isPlaying = mediaPlayer?.isPlaying == true
        if (isPlaying) {
            binding.btnDetailPlayPause.text = "Pause"
            binding.btnDetailPlayPause.setIconResource(R.drawable.ic_pause)
        } else {
            binding.btnDetailPlayPause.text = "Play"
            binding.btnDetailPlayPause.setIconResource(R.drawable.ic_play)
        }
    }

    private fun updateDetailSpeedDisplay() {
        binding.detailSpeedText.text = String.format(Locale.US, "Speed: %.2fx", detailSpeed)
    }

    private fun saveTitleChange() {
        val note = currentOpenNote ?: return
        val newTitle = binding.editDetailTitle.text.toString().trim()
        if (newTitle.isNotEmpty() && newTitle != note.title) {
            note.title = newTitle
            repository.updateNoteTitle(note.id, newTitle)
        }
    }

    private fun closeNoteDetail() {
        detailExportListener?.let {
            VoiceNoteExportManager.getInstance(requireContext()).removeListener(it)
            detailExportListener = null
        }
        saveTitleChange()
        releaseMediaPlayer()
        currentOpenNote = null
        binding.layoutVoiceNoteDetail.visibility = View.GONE
        binding.layoutExportsList.visibility = View.VISIBLE
        loadNotesList()
    }

    private fun getSpeedStep(): Float {
        val settingsPrefs = requireContext().getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
        return settingsPrefs.getFloat(PREF_SPEED_STEP, 0.05f)
    }

    private fun formatMs(ms: Long): String {
        val totalSecs = ms / 1000
        val mins = totalSecs / 60
        val secs = totalSecs % 60
        return String.format(Locale.US, "%02d:%02d", mins, secs)
    }

    private fun releaseMediaPlayer() {
        playbackMonitorJob?.cancel()
        playbackMonitorJob = null
        mediaPlayer?.stop()
        mediaPlayer?.release()
        mediaPlayer = null
    }

    override fun onDestroyView() {
        super.onDestroyView()
        detailExportListener?.let {
            context?.let { ctx -> VoiceNoteExportManager.getInstance(ctx).removeListener(it) }
            detailExportListener = null
        }
        releaseMediaPlayer()
        _binding = null
    }
}
