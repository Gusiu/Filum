package pl.wspa.filum.app.work

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import pl.wspa.filum.app.FilumApplication

/**
 * The "Stop" action in the notification of a running cycle.
 *
 * Not exported: its one sender is the notification's PendingIntent, which the system sends on
 * this application's behalf.
 */
class StopCycleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        (context.applicationContext as FilumApplication).container.cycleStop.request()
    }
}
