package com.wangzan101.mika.channel

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.util.Log

/**
 * 通道自恢复作业（2026-12-14 锁屏测试轮实测补）：覆盖安装后 App 进程被杀，
 * MY_PACKAGE_REPLACED 接收器里 startForegroundService 在 HyperOS 上被后台
 * 启动限制拦下（广播已派发、服务没起来），通道静默中断到手动打开 App。
 * 接收器/服务 start() 失败时排一个加急作业：作业执行上下文可拉前台服务，
 * 作业里再启动两服务；仍失败则指数退避重排。守护进程侧另有 shell 身份
 * 看门狗兜底（MikaCtl watchdog），两层互为备份。
 */
class ChannelRecoverJobService : JobService() {

    override fun onStartJob(params: JobParameters?): Boolean {
        Thread {
            var ok = true
            try {
                if (ChannelConfig.isEnabled(this)) {
                    Log.i(LTAG, "recover job: starting channel services")
                    TsnetService.start(this, fromRecover = true)
                    BootstrapService.start(this, fromRecover = true)
                } else {
                    Log.i(LTAG, "recover job: channel disabled, skip")
                }
            } catch (t: Throwable) {
                ok = false
                Log.w(LTAG, "recover job failed: ${t.javaClass.simpleName}: ${t.message}")
            }
            jobFinished(params, !ok)
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean = true

    companion object {
        private const val LTAG = "MikaRecover"
        private const val JOB_ID = 9401

        fun schedule(ctx: Context) {
            try {
                val js = ctx.getSystemService(JobScheduler::class.java) ?: return
                val builder = JobInfo.Builder(
                    JOB_ID,
                    ComponentName(ctx, ChannelRecoverJobService::class.java)
                )
                    .setBackoffCriteria(30_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    builder.setExpedited(true)
                } else {
                    builder.setMinimumLatency(0L).setOverrideDeadline(30_000L)
                }
                val r = js.schedule(builder.build())
                Log.i(LTAG, "recover job scheduled result=$r")
            } catch (t: Throwable) {
                Log.w(LTAG, "schedule recover job failed: ${t.message}")
            }
        }
    }
}
