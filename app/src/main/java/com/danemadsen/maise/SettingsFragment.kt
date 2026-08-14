package com.danemadsen.maise

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import androidx.fragment.app.Fragment
import com.danemadsen.maise.databinding.FragmentSettingsBinding

const val PREFS_SETTINGS = "maise_settings"
const val PREF_SPEED_STEP = "tts_speed_step"

class SettingsFragment : Fragment() {

    private var _binding: FragmentSettingsBinding? = null
    private val binding get() = _binding!!

    private val speedSteps = listOf(0.01f, 0.05f, 0.10f, 0.25f)
    private val speedStepLabels = listOf("0.01", "0.05 (Default)", "0.10", "0.25")

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val prefs = requireContext().getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
        val currentStep = prefs.getFloat(PREF_SPEED_STEP, 0.05f)

        val adapter = ArrayAdapter(requireContext(), android.R.layout.simple_spinner_dropdown_item, speedStepLabels)
        binding.speedStepSpinner.adapter = adapter

        val selectedIndex = speedSteps.indexOfFirst { kotlin.math.abs(it - currentStep) < 0.001f }.takeIf { it >= 0 } ?: 1
        binding.speedStepSpinner.setSelection(selectedIndex)

        binding.speedStepSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val step = speedSteps[position]
                prefs.edit().putFloat(PREF_SPEED_STEP, step).apply()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        binding.openTtsSettingsButton.setOnClickListener {
            startActivity(Intent("com.android.settings.TTS_SETTINGS"))
        }

        binding.openImeSettingsButton.setOnClickListener {
            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        }

        binding.openAsrSettingsButton.setOnClickListener {
            val intent = Intent(Settings.ACTION_LOCALE_SETTINGS)
            if (intent.resolveActivity(requireContext().packageManager) != null) {
                startActivity(intent)
            } else {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            }
        }

        binding.reportButton.setOnClickListener {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/Mobile-Artificial-Intelligence/maise/issues")))
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
