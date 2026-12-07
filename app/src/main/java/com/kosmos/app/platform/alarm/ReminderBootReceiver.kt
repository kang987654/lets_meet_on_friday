package com.kosmos.app.platform.alarm

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import com.kosmos.app.core.logging.AppLogger
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * [ReminderBootReceiver]
 * 재부팅 후 리마인더 알람을 복원합니다 (B1).
 *
 * ### Architecture Context
 * - **Layer**: App (Platform)
 * - **Dependencies**: [ReminderAlarmScheduler]
 *
 * [WHY] AlarmManager 예약은 재부팅에 살아남지 않는다 — WorkManager(브리핑)와 달리
 * BOOT_COMPLETED 복원을 직접 진다. 이것이 정확 알람을 택한 대가의 일부다.
 */
@AndroidEntryPoint
class ReminderBootReceiver : BroadcastReceiver() {

    @Inject lateinit var scheduler: ReminderAlarmScheduler

    override fun onReceive(context: Context, intent: Intent) {
        if (!isRestoreAction(intent.action)) return
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                scheduler.restoreAll(maxCatchUpMs = ReminderAlarmScheduler.CATCH_UP_WINDOW_MS)
            } catch (e: Exception) {
                AppLogger.e(TAG, "리마인더 알람 복원 실패 (${intent.action})", e)
            } finally {
                pendingResult.finish()
            }
        }
    }

    internal companion object {
        const val TAG = "ReminderBootReceiver"

        // [WHY] 재부팅 외에도 정확 알람 권한을 나중에 켰을 때 기존 느슨한 예약을 정각 알람으로 다시 건다(0.42.11).
        fun isRestoreAction(action: String?): Boolean =
            action == Intent.ACTION_BOOT_COMPLETED ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    action == AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED)
    }
}
