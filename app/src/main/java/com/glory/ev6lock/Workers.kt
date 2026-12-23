package com.glory.ev6lock

import android.content.Context
import androidx.work.*
import java.util.concurrent.TimeUnit

/**
 * 잠금 작업.
 * - 블루투스 끊긴 뒤 걸음 수가 기준 미만이면 "아직 차 안/옆" → 1분 뒤 다시 확인 (최대 60분)
 * - 걸어서 떠났으면 문 상태 확인 → 열려 있을 때만 잠금
 * - force=true(재잠금, 수동)면 걸음 확인 생략
 */
class LockWorker(ctx: Context, ps: WorkerParameters) : CoroutineWorker(ctx, ps) {
    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val p = Prefs(ctx)
        val force = inputData.getBoolean("force", false)

        // ★ 실측: 주행 중(차 오디오 연결)에 자동 잠금이 실행된 사례 → 차 안이면 자동 잠금 안 함
        if (!force && (!p.masterOn || !p.autoLock || p.lockBraked)) { p.log("자동 잠금 꺼짐 → 예비 잠금 취소"); return Result.success() }
        if (!force && p.inCar) { p.log("차 안/주행 중 → 자동 잠금 취소"); return Result.success() }
        if (!force && Schedule.blocked(p, Schedule.LOCK)) { p.log("시간 설정(쉬는 시간·동작 시간 밖)이라 자동 잠금 안 함"); return Result.success() }
        // ★ 실측: 이미 잠갔는데 예비 잠금이 1시간 동안 '아직 차 근처'를 반복하다 또 잠금 → 하차 이후 잠갔으면 종료
        if (!force && p.lastLockAt >= p.parkedAt) { p.log("이미 잠금 완료 — 예비 잠금 종료"); return Result.success() }
        // 다가와서 연 뒤라면 자동 잠금 하지 않음
        if (!force && p.lastUnlockAt > p.parkedAt) { p.log("하차 후 다시 열었음 — 예비 잠금 종료"); return Result.success() }

        if (!force && p.stepsAtPark >= 0) {
            val now = Steps.current(ctx)
            // ★ 실측: 걸음 센서가 응답을 못 주면(null) '걸어서 떠남'으로 오판해 잠갔음 → 0걸음으로 취급
            val walked = if (now != null) now - p.stepsAtPark else 0f
            val elapsedMin = (System.currentTimeMillis() - p.parkedAt) / 60000
            // ★ 실측(11-25 19:36~20:12): 두 번째 하차 때 걸음 기준점이 새로 잡혀 걸음이 5에서 안 늘고,
            //   잠금 실패 뒤 36분 동안 1분마다 "아직 차 근처"만 반복 → 신호가 안 들리거나 약하면(=멀리 있음) 걸음과 상관없이 진행
            BleNear.start(ctx, quiet = true, forLock = true)
            val farNow = BleNear.farForLock(p)
            if (walked < p.stepThreshold && elapsedMin < 60 && !farNow.first) {
                if (elapsedMin % 5L == 0L) p.log("아직 차 근처 (걸음 ${walked.toInt()}, ${farNow.second}) -> 1분 뒤 재확인 (${elapsedMin}분째)")
                Jobs.scheduleLock(ctx, 1)
                return Result.success()
            }
        }

        // ★ 실측: 걸음 수만으로 예비 잠금이 실행돼 트렁크 쪽에 있는데도 잠김 → 신호 세기로 정말 멀어졌는지 확인
        if (!force) {
            val elapsedMin2 = (System.currentTimeMillis() - p.parkedAt) / 60000
            if (System.currentTimeMillis() < p.lockHoldUntil && elapsedMin2 < 40) {
                p.log("트렁크 사용 중 — 예비 잠금 2분 뒤 재확인"); Jobs.scheduleLock(ctx, 2); return Result.success()
            }
            BleNear.start(ctx, quiet = true, forLock = true)
            val (far, why) = BleNear.farForLock(p)
            if (!far && elapsedMin2 < 40) {
                p.log("아직 차 가까이 ($why) → 예비 잠금 2분 뒤 재확인"); Jobs.scheduleLock(ctx, 2); return Result.success()
            }
            // ★ 실측(12-03 16:41): 트렁크 쪽 신호(-61, 약 7m로 환산)만으로 예비 잠금이 실행됨 → 차 신호가 아직 들리는 거리면 '지금 걷는 중'일 때만 잠금
            //   (신호가 아예 안 들릴 만큼 멀면 걸음과 상관없이 통과)
            if (BleNear.smooth(6_000) != null && elapsedMin2 < 40) {
                val recent = PowerSaver.stepsInLast(30_000)
                if (recent in 0 until minOf(p.walkSteps, p.stepThreshold)) {
                    p.log("차 신호가 들리는데 걷는 중이 아님 (최근 30초 ${recent}걸음) → 예비 잠금 1분 뒤 재확인"); Jobs.scheduleLock(ctx, 1); return Result.success()
                }
            }
            KiaAutoService.dkOnly = !p.leaveRemote
        }

        return try {
            val api = KiaApi.get(p)
            if (api.doorState() == DoorState.LOCKED) {
                p.log("이미 잠겨 있음 -> 아무것도 안 함")
            } else {
                api.lock()
                p.log("열려 있어서 잠금")
                // 완료 알림은 기아 앱에서 실제로 버튼을 누른 뒤 서비스가 띄움 (여기서 띄우면 실패해도 '잠갔다'고 나옴)
            }
            // 걸어서 떠난 상태 → 이제부터 디지털키 신호로 "다시 다가오는지" 감시
            if (p.approachUnlock) { p.lastLeftAt = System.currentTimeMillis(); BleNear.start(ctx) }
            Result.success()
        } catch (e: Exception) {
            p.log("잠금 실패: ${e.message}")
            if (runAttemptCount < 3) Result.retry() else {
                Notifier.info(ctx, "자동 잠금 실패 - 직접 확인하세요")
                Result.failure()
            }
        }
    }
}

class UnlockWorker(ctx: Context, ps: WorkerParameters) : CoroutineWorker(ctx, ps) {
    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val p = Prefs(ctx)
        return try {
            val api = KiaApi.get(p)
            if (api.doorState() != DoorState.UNLOCKED) api.unlock()
            p.lastUnlockAt = System.currentTimeMillis()
            p.log("열기 요청 보냄")
            // 완료 알림은 실제로 누른 뒤 서비스가 띄움
            // 재잠금은 기본 꺼짐. 켜두면 N분 안에 탑승 안 할 때만 다시 잠금
            if (p.autoRelock) Jobs.scheduleLock(ctx, p.relockMin, force = true)
            Result.success()
        } catch (e: Exception) {
            p.log("열기 실패: ${e.message}")
            Notifier.info(ctx, "문 열기 실패")
            Result.failure()
        }
    }
}

object Jobs {
    // ★ 인터넷 제약 없음: 지하주차장처럼 데이터가 안 터지는 곳에서도 디지털키로 바로 실행되어야 함

    fun scheduleLock(ctx: Context, delayMin: Int, force: Boolean = false) = WorkManager.getInstance(ctx).enqueueUniqueWork(
        "lock", ExistingWorkPolicy.REPLACE,
        OneTimeWorkRequestBuilder<LockWorker>()
            .setInitialDelay(delayMin.toLong(), TimeUnit.MINUTES)
            .setInputData(workDataOf("force" to force))
            .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
            .build()
    )

    fun cancelLock(ctx: Context) = WorkManager.getInstance(ctx).cancelUniqueWork("lock")

    fun unlockNow(ctx: Context, auto: Boolean = false) {
        val p = Prefs(ctx)
        // ★ 실측(12-23 19:02:00): 트렁크를 누른 1초 뒤 '도착 → 다시 열기'가 끼어들어 트렁크가 취소됨
        if (auto && KiaAutoService.holdForTrunk()) return
        // ★ 더 빨리(12-13): 접근성 서비스가 살아 있으면 WorkManager를 거치지 않고 바로 요청 (스케줄 대기 지연 제거)
        if (KiaAutoService.isConnected && !p.demoMode) {
            if (KiaAutoService.pendingAction == "unlock") return   // 이미 열기 진행 중 (기존 KEEP 동작과 동일)
            p.lastUnlockAt = System.currentTimeMillis()
            p.log("열기 요청 보냄")
            if (p.autoRelock) scheduleLock(ctx, p.relockMin, force = true)
            KiaAutoService.request("unlock", p.kiaPin)
            return
        }
        WorkManager.getInstance(ctx).enqueueUniqueWork(
            "unlock", ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<UnlockWorker>().build()
        )
    }
}
