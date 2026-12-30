
package com.germani.nexus

import android.content.Context
import android.media.Ringtone
import android.media.RingtoneManager
import kotlinx.coroutines.delay

object DeviceActions {

    /**
     * Plays the phone's default ringtone for up to 10 seconds.
     * This function must only be called after the phone user
     * explicitly approves the Ring command.
     */
    suspend fun ringPhone(context: Context): Result<Unit> {
        return runCatching {
            val ringtoneUri = RingtoneManager.getDefaultUri(
                RingtoneManager.TYPE_RINGTONE
            ) ?: error("Default ringtone is not available")

            val ringtone: Ringtone =
                RingtoneManager.getRingtone(
                    context.applicationContext,
                    ringtoneUri
                ) ?: error("Could not load ringtone")

            try {
                ringtone.play()
                delay(10_000)
            } finally {
                ringtone.stop()
            }
        }
    }
}
