package com.wangzan101.mika.channel

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

/**
 * 无线调试配对码输入（阶段 3）：Shizuku 式通知 RemoteInput。
 *
 * 为什么走通知：系统无线调试配对对话框切后台即停配对服务，用户在设置页看到
 * 6 位码后必须在不切走对话框的情况下输码——通知栏输入不抢前台，对话框保持。
 * 触发入口已锁死：BootstrapService 改签名权限，本接收器 exported=false，
 * 只有本 App 发出的 PendingIntent 能到达。
 */
class PairInputReceiver : BroadcastReceiver() {

    override fun onReceive(ctx: Context, intent: Intent) {
        val code = RemoteInput.getResultsFromIntent(intent)
            ?.getCharSequence(KEY_CODE)?.toString()?.trim().orEmpty()
        Log.i("MikaBootstrap", "pair code via notification remoteinput len=${code.length}")
        if (code.length == 6 && code.all { it.isDigit() }) {
            BootstrapService.startPair(ctx, code, null, -1)
        }
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm?.cancel(NOTIF_ID)
    }

    companion object {
        private const val KEY_CODE = "pairing_code"
        private const val NOTIF_ID = 9303
        private const val CHANNEL_ID = "tartop_channel"

        /** 发「输入配对码」通知：用户在系统无线调试配对对话框看到码后在此输入。 */
        fun postPairNotification(ctx: Context) {
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "挞控通道", NotificationManager.IMPORTANCE_DEFAULT)
                )
            }
            val intent = Intent(ctx, PairInputReceiver::class.java)
            val pi = PendingIntent.getBroadcast(
                ctx, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
            val remoteInput = RemoteInput.Builder(KEY_CODE)
                .setLabel("输入 6 位配对码")
                .build()
            val action = Notification.Action.Builder(null, "输入配对码", pi)
                .addRemoteInput(remoteInput)
                .build()
            val notif = Notification.Builder(ctx, CHANNEL_ID)
                .setContentTitle("挞控需要配对")
                .setContentText("在无线调试配对对话框看到 6 位码后，点此输入（不要切走对话框）")
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .addAction(action)
                .setAutoCancel(false)
                .build()
            nm.notify(NOTIF_ID, notif)
        }
    }
}
