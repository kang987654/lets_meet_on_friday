package com.kosmos.app.platform.alarm

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.getSystemService
import com.kosmos.app.core.common.AppResult
import com.kosmos.app.core.logging.AppLogger
import com.kosmos.app.domain.memory.TaskRepository
import com.kosmos.app.domain.util.IsoDateTimeParser
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * [ReminderAlarmScheduler]
 * 리마인더의 AlarmManager 예약·취소·재부팅 복원을 담당합니다 (B1).
 *
 * ### Architecture Context
 * - **Layer**: App (Platform)
 * - **Dependencies**: Android [AlarmManager], [TaskRepository], [ReminderFireHandler]
 *
 * ### Key Flow
 * 1. [schedule] — 정확 알람 권한이 있으면 정각(setExactAndAllowWhileIdle), 없으면 ±10분
 *    창(setWindow)으로 자동 강등 (사용자 결정: 권한 없이도 동작은 유지)
 * 2. [cancel] — 같은 requestCode 의 PendingIntent 로 취소
 * 3. [restoreAll] — 미발화 리마인더를 전량 재등록. AlarmManager 는 재부팅에 살아남지 않는다.
 *    이미 지난 것은 즉시 1회 발화(놓친 알림을 무음 폐기하지 않는다)
 *
 * [WHY] 브리핑(WorkManager)과 달리 AlarmManager 인 이유: "3시에 알려줘"는 시점 정확도가
 * 정체성이다 — WorkManager 는 Doze 에서 수십 분 늦을 수 있다 (0.20.0 기각 근거의 재검토,
 * 사용자 결정 2026-08-28). 대가: 권한 2종 + 리시버 2개 + 재부팅 복원을 직접 진다.
 */
@Singleton
class ReminderAlarmScheduler @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val taskRepository: TaskRepository,
    private val fireHandler: ReminderFireHandler
) {
    fun schedule(taskId: String, triggerAtMs: Long) {
        val alarmManager = context.getSystemService<AlarmManager>() ?: return
        val pi = alarmIntent(taskId)
        val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            alarmManager.canScheduleExactAlarms()
        if (canExact) {
            // [WHY] 권한이 방금 회수되는 경합에서 SecurityException 이 날 수 있다 — 창 모드로 강등.
            runCatching {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
            }.onFailure {
                alarmManager.setWindow(AlarmManager.RTC_WAKEUP, triggerAtMs, INEXACT_WINDOW_MS, pi)
            }
        } else {
            alarmManager.setWindow(AlarmManager.RTC_WAKEUP, triggerAtMs, INEXACT_WINDOW_MS, pi)
        }
    }

    fun cancel(taskId: String) {
        val alarmManager = context.getSystemService<AlarmManager>() ?: return
        alarmManager.cancel(alarmIntent(taskId))
    }

    private val backupRestoredMarker: File
        get() = File(context.noBackupFilesDir, BACKUP_RESTORED_MARKER)

    /**
     * 백업 복원 직후 다음 앱 시작에서 지난 알림을 무음 발화 처리하도록 표시합니다.
     *
     * [WHY] 백업 복원은 DB 파일을 통째로 바꾸므로 재시작 시 알람을 다시 걸어야 하지만,
     * 오래된 백업에 남아 있던 지난 알림까지 한꺼번에 울리면 혼란스럽다(0.42.11 D1, GlanceWidgetRefresher 전례).
     */
    fun markBackupRestored() {
        runCatching { backupRestoredMarker.createNewFile() }
            .onFailure { AppLogger.w(TAG, "백업 복원 알림 표시 실패: ${it.message}") }
    }

    /**
     * 앱 시작 시 알림 예약을 복원합니다 — 강제 종료·업데이트 덮어쓰기·백업 복원 뒤에도 알람이 살아 있게 합니다.
     *
     * [WHY] 강제 종료는 AlarmManager 예약을 모두 지운다(0.42.11). 백업 복원 직후면 지난 알림은 무음 처리하고,
     * 일반 시작은 [CATCH_UP_WINDOW_MS](24시간) 이내에 놓친 알림만 1회 발화한다(D1).
     */
    suspend fun restoreOnAppStart(now: Long = System.currentTimeMillis()) {
        val fromBackup = backupRestoredMarker.exists() && backupRestoredMarker.delete()
        restoreAll(now = now, maxCatchUpMs = if (fromBackup) 0L else CATCH_UP_WINDOW_MS)
    }

    /**
     * 리마인더 알람 복원 — 미래는 재예약, 과거는 [maxCatchUpMs] 이내만 1회 발화하고 그 밖은 무음 발화 처리한다.
     *
     * [WHY] 24시간을 넘긴 옛 알림이나 백업 복원의 지난 알림을 뒤늦게 울리지 않되(0.42.11 D1),
     * 기본값([Long.MAX_VALUE])을 유지해 기존 호출부·단위 테스트 계약을 그대로 둔다.
     */
    suspend fun restoreAll(
        now: Long = System.currentTimeMillis(),
        maxCatchUpMs: Long = Long.MAX_VALUE
    ) {
        val reminders = when (val result = taskRepository.getActiveReminders()) {
            is AppResult.Success -> result.data
            is AppResult.Failure -> {
                AppLogger.w(TAG, "리마인더 복원 조회 실패 — 이번 복원은 건너뜀")
                return
            }
        }
        reminders.forEach { task ->
            val triggerAtMs = task.remindAtIso?.let { IsoDateTimeParser.toEpochMillis(it) }
                ?: return@forEach
            if (triggerAtMs > now) {
                schedule(task.id, triggerAtMs)
            } else if (maxCatchUpMs > 0L && (now - triggerAtMs) <= maxCatchUpMs) {
                fireHandler.fire(task.id, now)
            } else {
                taskRepository.markReminded(task.id, now)
            }
        }
    }

    private fun alarmIntent(taskId: String): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            // [WHY] requestCode 가 항목별로 달라야 리마인더 N건이 각자의 알람을 가진다 —
            // 고정 상수면 마지막 예약이 이전 것을 덮어쓴다 (기존 알림 전례와 갈라지는 지점).
            reminderStableId(taskId),
            Intent(context, ReminderAlarmReceiver::class.java)
                .putExtra(ReminderAlarmReceiver.EXTRA_TASK_ID, taskId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    internal companion object {
        const val TAG = "ReminderAlarmScheduler"
        const val BACKUP_RESTORED_MARKER = "reminder_backup_restored"

        // [WHY] 놓친 알림을 뒤늦게라도 알려 주는 상한(0.42.11 D1) — 24시간을 넘긴 것은 조용히 발화 처리만 한다.
        const val CATCH_UP_WINDOW_MS = 24L * 60 * 60 * 1000

        // [WHY] 정확 알람 권한이 없을 때의 발화 허용 창. 시스템 최소 창(약 10분) 수준 —
        // 더 줄여도 시스템이 늘린다.
        const val INEXACT_WINDOW_MS = 10L * 60 * 1000
    }
}

/**
 * 리마인더의 알람 requestCode·알림 ID 를 taskId 에서 파생합니다.
 *
 * [WHY] 최상위 비트를 세워 0x40000000 이상으로 만든다 — 고정 상수(알림 1001~1003,
 * PendingIntent 0·3·4)와 절대 겹치지 않고, taskId(UUID)가 같으면 항상 같은 값이라
 * 예약·취소·재예약이 같은 슬롯을 가리킨다.
 */
internal fun reminderStableId(taskId: String): Int =
    0x40000000 or (taskId.hashCode() and 0x3FFFFFFF)
