package org.stohncoin.wallet.core

import android.content.Context
import androidx.core.content.edit

/** User preferences for sending payments. */
object SendSettings {
    const val PREFS = "stohn_send_settings"
    internal const val KEY_RBF = "rbf_enabled"

    /** True unless the user turned replaceable (RBF) transactions off. */
    fun isRbfEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_RBF, true)

    fun setRbfEnabled(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit(commit = true) { putBoolean(KEY_RBF, enabled) }
    }
}
