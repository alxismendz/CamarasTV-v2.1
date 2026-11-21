package org.camarastv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Al encender el TV box: reanuda la grabación y, si se pidió, abre la app. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        RecordingService.startIfNeeded(ctx)
        if (AppSettings(ctx).autostartApp) {
            try {
                ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Exception) {
            }
        }
    }
}
