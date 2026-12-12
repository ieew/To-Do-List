package com.todo.android.core.sync

import android.content.Context
import android.util.Log
import androidx.hilt.work.HiltWorker
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.todo.android.core.data.di.AppScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 后台兜底检查。
 *
 * 移动端不承诺后台准点（系统会冻结进程、限制后台网络），所以真正的准点责任留给
 * 前台每分钟的检查；WorkManager 周期任务只负责「App 长时间没被打开时也别彻底停摆」。
 * 系统最小周期是 15 分钟，这里就用最小值。
 *
 * 失败返回 `Result.retry()`，由 WorkManager 自己做指数退避；用例内部的退避
 * （[com.todo.android.core.domain.ScheduleBackoff]）则负责压住前台高频检查。
 */
@HiltWorker
class RecurrenceScheduleWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val runner: DeviceScheduleRunner,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val report = runner.run(ScheduleTriggerSource.BACKGROUND)
        Log.i(TAG, "后台兜底：${report.message}")
        // 只有「网络/服务端暂时不可用」才值得让系统稍后重试；
        // 业务拒绝与退避期由检查点和退避时间自己控制。
        return if (report.retryableFailure) Result.retry() else Result.success()
    }

    companion object {
        const val TAG = "RecurrenceSchedule"
        const val WORK_NAME = "todo-recurrence-device-schedule"
    }
}

/**
 * 本机调度的两个入口。
 *
 * - [scheduleBackground]：注册 WorkManager 周期任务（15 分钟兜底）；
 * - [startForegroundChecks]：绑定进程生命周期，App 可见时每分钟检查一次，
 *   进入后台立即停止——前台不做无谓唤醒，也不留常驻协程。
 *
 * 两个入口都是幂等的，重复调用不会叠加任务/观察者。
 */
@Singleton
class RecurrenceScheduleScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    @AppScope private val scope: CoroutineScope,
    private val runner: DeviceScheduleRunner,
) {
    @Volatile
    private var foregroundJob: Job? = null

    @Volatile
    private var observing: Boolean = false

    private val lifecycleObserver = object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) = startTicker()

        override fun onStop(owner: LifecycleOwner) = stopTicker()
    }

    /**
     * 周期兜底。与同步 Worker 一样**不加 `NetworkType.CONNECTED` 约束**：
     * 模拟器/内网常只有 PARTIAL_CONNECTIVITY，加了约束会让 Worker 永不执行。
     */
    fun scheduleBackground(intervalMinutes: Long = BACKGROUND_INTERVAL_MINUTES) {
        val request = PeriodicWorkRequestBuilder<RecurrenceScheduleWorker>(
            intervalMinutes.coerceAtLeast(MIN_INTERVAL_MINUTES),
            TimeUnit.MINUTES,
        )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context)
            .enqueueUniquePeriodicWork(
                RecurrenceScheduleWorker.WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request,
            )
    }

    /** 绑定进程生命周期：可见时起定时器，不可见时停。幂等。 */
    fun startForegroundChecks() {
        if (observing) return
        observing = true
        // ProcessLifecycleOwner 在 Application.onCreate 之后可用；调用点在任何
        // Activity 首帧之后，因此不会踩到「还没初始化」的边界。
        ProcessLifecycleOwner.get().lifecycle.addObserver(lifecycleObserver)
    }

    /** 取消前台定时器（登出/停用时调用）。 */
    fun stopForegroundChecks() {
        stopTicker()
        if (observing) {
            ProcessLifecycleOwner.get().lifecycle.removeObserver(lifecycleObserver)
            observing = false
        }
    }

    private fun startTicker() {
        if (foregroundJob?.isActive == true) return
        foregroundJob = scope.launch {
            while (isActive) {
                // 单个周期出任何意外都不该让前台检查彻底停摆，因此就地记录并继续。
                runCatching { runner.run(ScheduleTriggerSource.FOREGROUND) }
                    .onSuccess { Log.i(TAG, "前台检查：${it.message}") }
                    .onFailure { Log.w(TAG, "前台检查异常，下一分钟重试", it) }
                delay(FOREGROUND_INTERVAL_MS)
            }
        }
    }

    private fun stopTicker() {
        foregroundJob?.cancel()
        foregroundJob = null
    }

    companion object {
        const val TAG = "RecurrenceSchedule"

        /** 系统允许的周期任务最小间隔。 */
        const val MIN_INTERVAL_MINUTES = 15L

        /** 后台兜底周期：取系统允许的最小值。 */
        const val BACKGROUND_INTERVAL_MINUTES = MIN_INTERVAL_MINUTES

        /** 前台检查间隔：每分钟一次，与「分钟级」精度对齐。 */
        const val FOREGROUND_INTERVAL_MS = 60_000L
    }
}
