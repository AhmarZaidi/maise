package com.danemadsen.maise.tts

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.danemadsen.maise.databinding.ItemExportedNoteBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ExportsAdapter(
    private var notes: List<ExportedVoiceNote>,
    private val onNoteClicked: (ExportedVoiceNote) -> Unit
) : RecyclerView.Adapter<ExportsAdapter.ViewHolder>() {

    companion object {
        private val dateFormatThreadLocal = object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue(): SimpleDateFormat {
                return SimpleDateFormat("MMM d, yyyy • h:mm a", Locale.getDefault())
            }
        }
    }

    fun updateData(newNotes: List<ExportedVoiceNote>) {
        notes = newNotes
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemExportedNoteBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(notes[position])
    }

    override fun getItemCount(): Int = notes.size

    inner class ViewHolder(private val binding: ItemExportedNoteBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(note: ExportedVoiceNote) {
            binding.noteTitle.text = note.title

            val sdf = dateFormatThreadLocal.get() ?: SimpleDateFormat("MMM d, yyyy • h:mm a", Locale.getDefault())
            val dateStr = sdf.format(Date(note.createdAt))
            binding.noteSubtitle.text = "${note.voiceName} • $dateStr"

            val totalSecs = (note.durationMs / 1000).toInt()
            val mins = totalSecs / 60
            val secs = totalSecs % 60
            binding.noteDuration.text = String.format(Locale.US, "%02d:%02d", mins, secs)

            binding.root.setOnClickListener {
                onNoteClicked(note)
            }
        }
    }
}
