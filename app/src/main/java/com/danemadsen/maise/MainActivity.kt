package com.danemadsen.maise

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.View
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.danemadsen.maise.asr.MaiseAsrService
import com.danemadsen.maise.asr.MaiseKeepAliveService
import com.danemadsen.maise.databinding.ActivityMainBinding
import com.google.android.material.tabs.TabLayoutMediator

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    private val requestRecordAudio = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* result ignored */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        binding.viewPager.adapter = MainPagerAdapter(this)
        binding.viewPager.offscreenPageLimit = 2

        // Tab order: TTS (0), ASR (1), Library (2)
        TabLayoutMediator(binding.tabLayout, binding.viewPager) { tab, position ->
            tab.text = when (position) {
                0 -> "TTS"
                1 -> "ASR"
                else -> "Library"
            }
        }.attach()

        // Top right settings icon button
        binding.btnTopSettings.setOnClickListener {
            openSettings()
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (binding.settingsOverlayContainer.visibility == View.VISIBLE) {
                    closeSettings()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        // Prompt for microphone access on first launch
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED) {
            requestRecordAudio.launch(Manifest.permission.RECORD_AUDIO)
        }

        // Keep-alive service: DATA_SYNC foreground
        startService(Intent(this, MaiseKeepAliveService::class.java))

        // Pre-start ASR service
        startService(Intent(this, MaiseAsrService::class.java))

        handleTabIntent(intent)
    }

    fun openSettings() {
        val fragment = SettingsFragment()
        supportFragmentManager.beginTransaction()
            .setCustomAnimations(android.R.anim.fade_in, android.R.anim.fade_out)
            .replace(R.id.settingsOverlayContainer, fragment)
            .commit()
        binding.settingsOverlayContainer.visibility = View.VISIBLE
    }

    fun closeSettings() {
        binding.settingsOverlayContainer.visibility = View.GONE
        val fragment = supportFragmentManager.findFragmentById(R.id.settingsOverlayContainer)
        if (fragment != null) {
            supportFragmentManager.beginTransaction().remove(fragment).commit()
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        handleTabIntent(intent)
    }

    private fun handleTabIntent(intent: Intent?) {
        val targetTab = intent?.getIntExtra("open_tab", -1) ?: -1
        if (targetTab in 0..2) {
            binding.viewPager.currentItem = targetTab
        } else if (targetTab == 3) {
            openSettings()
        }
    }
}
