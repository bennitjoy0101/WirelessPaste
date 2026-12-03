package com.bennit.wirelesspaste

import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar

/**
 * Lets the user configure app preferences. Currently just the Bluetooth
 * discovery scan duration, but structured to grow (e.g. once more
 * connection modes are added).
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var toolbar: Toolbar
    private lateinit var scanDurationSeekBar: SeekBar
    private lateinit var scanDurationValueText: TextView

    private lateinit var prefs: SharedPreferences

    companion object {

        const val PREFS_NAME = "wireless_paste_prefs"
        const val KEY_SCAN_DURATION_SECONDS = "scan_duration_seconds"

        const val DEFAULT_SCAN_DURATION_SECONDS = 10
        const val MIN_SCAN_DURATION_SECONDS = 5
        const val MAX_SCAN_DURATION_SECONDS = 60

        /**
         * Convenience for other components (e.g. MainActivity) to read the
         * current scan duration without duplicating the preference logic.
         */
        fun getScanDurationSeconds(context: Context): Int {

            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

            return prefs.getInt(KEY_SCAN_DURATION_SECONDS, DEFAULT_SCAN_DURATION_SECONDS)
                .coerceIn(MIN_SCAN_DURATION_SECONDS, MAX_SCAN_DURATION_SECONDS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {

        super.onCreate(savedInstanceState)

        setContentView(R.layout.activity_settings)

        prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        bindViews()

        setupToolbar()

        setupScanDurationControl()
    }

    private fun bindViews() {

        toolbar = findViewById(R.id.settingsToolbar)

        scanDurationSeekBar = findViewById(R.id.scanDurationSeekBar)

        scanDurationValueText = findViewById(R.id.scanDurationValueText)
    }

    private fun setupToolbar() {

        toolbar.setNavigationOnClickListener { finish() }
    }

    private fun setupScanDurationControl() {

        // SeekBar progress 0 maps to MIN_SCAN_DURATION_SECONDS, so its max
        // is the size of the [MIN, MAX] range.
        scanDurationSeekBar.max = MAX_SCAN_DURATION_SECONDS - MIN_SCAN_DURATION_SECONDS

        val currentSeconds = getScanDurationSeconds(this)

        scanDurationSeekBar.progress = currentSeconds - MIN_SCAN_DURATION_SECONDS

        scanDurationValueText.text = "${currentSeconds}s"

        scanDurationSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {

            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {

                val seconds = progress + MIN_SCAN_DURATION_SECONDS

                scanDurationValueText.text = "${seconds}s"
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) = Unit

            override fun onStopTrackingTouch(seekBar: SeekBar) {

                val seconds = seekBar.progress + MIN_SCAN_DURATION_SECONDS

                prefs.edit()
                    .putInt(KEY_SCAN_DURATION_SECONDS, seconds)
                    .apply()
            }
        })
    }
}
