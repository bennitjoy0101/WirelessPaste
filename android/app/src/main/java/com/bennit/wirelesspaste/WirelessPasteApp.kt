package com.bennit.wirelesspaste

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate

/**
 * Theme.BlueClip extends Theme.MaterialComponents.DayNight, so any
 * Material attribute the app doesn't explicitly override in themes.xml
 * (colorSurface, colorOnSurface, the overflow popup menu background, the
 * default AlertDialog background/text colors used by the Clipboard/Mode/
 * Info dialogs and by SettingsActivity, etc.) falls back to Material's
 * built-in dark defaults whenever the *system* is in dark mode. Every
 * color the app *does* define (colors.xml) has no night variant and
 * stays light regardless -- so the two combine into dark-on-dark,
 * hard-to-read menus and dialogs when the phone is in dark mode.
 *
 * The whole app is built around a single light palette, so rather than
 * patch each dialog/menu individually, pin the whole process to light
 * mode once here. This doesn't change how the main screen looks (it was
 * already always light due to the hardcoded colors), it just stops the
 * overflow menu, its dialogs, and Settings from drifting into dark mode.
 */
class WirelessPasteApp : Application() {

    override fun onCreate() {
        super.onCreate()

        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)
    }
}
