package dev.rupom.lanremote.host

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.NotificationCompat
import dev.rupom.lanremote.R

/** Shows Android's casting question, for phones without direct control. */
class ConsentActivity : ComponentActivity() {
    private val question = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        result.data?.takeIf { result.resultCode == RESULT_OK }?.let { HostService.start(this, HostService.GRANT, it) }
        finish()
    }
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        getSystemService(NotificationManager::class.java).cancel(NOTE)
        if (state != null) return
        val manager = getSystemService(MediaProjectionManager::class.java)
        question.launch(if (Build.VERSION.SDK_INT >= 34) manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            else manager.createScreenCaptureIntent())
    }

    companion object {
        const val NOTE = 418

        /** Opens by itself when Android allows it, and otherwise waits in the notification shade. */
        fun ask(context: Context) {
            val intent = Intent(context, ConsentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            // Android lets an app with a bound accessibility service open a screen from the background.
            if (GestureService.available && runCatching { context.startActivity(intent) }.isSuccess) return
            if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel("phone_consent", "Screen requests", NotificationManager.IMPORTANCE_HIGH))
            manager.notify(NOTE, NotificationCompat.Builder(context, "phone_consent").setSmallIcon(R.drawable.ic_link_pc)
                .setContentTitle("A computer is waiting").setContentText("Tap to let it show this screen.").setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH).setTimeoutAfter(60_000)
                .setContentIntent(PendingIntent.getActivity(context, 4, intent, PendingIntent.FLAG_IMMUTABLE)).build())
        }
    }
}
