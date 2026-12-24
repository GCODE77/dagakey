package com.glory.ev6lock

import kotlinx.coroutines.launch
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.bluetooth.BluetoothManager
import android.bluetooth.le.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.ParcelUuid

/**
 * 차량 디지털키 BLE 신호 감지 (기아 앱이 "디지털키"를 띄우는 그 신호).
 * CCC Digital Key 표준 차량은 서비스 UUID 0xFFF5로 광고한다.
 * 백그라운드 PendingIntent 스캔 → 앱이 꺼져 있어도 신호를 받으면 깨어남.
 */
object BleNear {
    val CCC_DK: ParcelUuid = ParcelUuid.fromString("0000fff5-0000-1000-8000-00805f9b34fb")

    /**
     * 신호 세기 → 대략 거리(m). 전파 감쇠 공식: 거리 = 10^((1m 세기 - 세기) / (10·n)).
     * n=2.5 (주차장·사람 몸·주머니를 고려한 실내 값). 오차 큼(±50%) — 표시·설정용 '대략' 값.
     */
    private const val N = 2.5
    fun meters(rssi: Int, ref1m: Int): Double = Math.pow(10.0, (ref1m - rssi) / (10 * N))
    fun rssiAt(m: Double, ref1m: Int): Int = (ref1m - 10 * N * Math.log10(m.coerceAtLeast(0.5))).toInt()
    fun dist(p: Prefs, rssi: Int): String {
        val m = meters(rssi, p.bleRef1m)
        return "세기 $rssi, 약 ${if (m < 10) "%.1f".format(m) else m.toInt().toString()}m"
    }

    // ── 신호 세기 평활화 ──
    // ★ 실측: 같은 초에 -93 → -72로 튀어 '멀어짐 확인'과 '다가옴'이 동시에 발생. 1회 값 대신 최근 값들의 중간값으로 판단
    private val samples = java.util.ArrayDeque<Pair<Long, Int>>()
    @Volatile var lastHeardAt = 0L
    /** 멀어진 뒤 가장 약했던 신호(중간값). 0=모름. 이보다 충분히 강해져야 '다가옴' */
    @Volatile var farMin = 0
    @Volatile var lastSchedLogAt = 0L
    @Volatile var lastTraceAt = 0L
    @Volatile var traceCount = 0
    @Volatile var reachedFor = 0L      // 이 '열린 시각'에 대해 차 옆(약 5m) 도착을 이미 처리함
    @Volatile var dwellStart = 0L      // 차 옆에 머물기 시작한 시각
    @Volatile var dwellDoneAt = 0L
    @Volatile var dwellCount = 0       // 같은 잠금에 대해 '머물면 열기'를 시도한 횟수
    @Volatile var dwellLockAt = 0L     // '머물면 열기'를 이미 실행한 '마지막 잠금 시각' — 같은 잠금에 대해 한 번만
    @Volatile var lastFarAt = 0L       // 마지막으로 차에서 멀리(약 12m+) 있던 시각 — 걸어서 다가온 건지(차 안에 계속 앉아 있는 게 아닌지) 구분

    /**
     * ★ 사용자 불편(12-13): 시동을 안 걸고 차 안에 앉아 있으면 오디오 연결(inCar)이 안 잡혀서 기아 앱이 계속 뜨고 새로고침함
     *   → 차 신호가 아주 세게(약 4m 안) 계속 들리면 '차 안/차 바로 옆'으로 보고 자동 잠금·알림 잠금을 하지 않음
     */
    fun nearCarNow(p: Prefs): Boolean {
        val s = smooth(10_000) ?: return false
        return s >= rssiAt(p.carNearM.toDouble(), p.bleRef1m)
    }
    @Volatile var strictUntil = 0L   // 오감지 직후엔 이 시각까지 '다가옴' 기준을 더 엄격하게
    @Synchronized private fun addSample(rssi: Int) {
        val now = System.currentTimeMillis()
        samples.addLast(now to rssi); lastHeardAt = now
        while (samples.isNotEmpty() && now - samples.first.first > 15_000) samples.pollFirst()
    }
    /** 최근 windowMs 안에 받은 신호의 중간값 (없으면 null) */
    @Synchronized fun smooth(windowMs: Long = 8_000): Int? {
        val now = System.currentTimeMillis()
        val l = samples.filter { now - it.first <= windowMs }.map { it.second }.sorted()
        return if (l.isEmpty()) null else l[l.size / 2]
    }
    /** 최근 windowMs 안에 기준(th) 이상인 신호가 몇 번 잡혔는지 */
    @Synchronized fun countAtLeast(th: Int, windowMs: Long = 8_000): Int {
        val now = System.currentTimeMillis()
        return samples.count { now - it.first <= windowMs && it.second >= th }
    }

    /**
     * 멀어짐 잠금용 거리 확인: 차에서 lockMeters 이상 멀어졌는가?
     * ★ 실측: 걸음 수만 보면 트렁크 쪽을 돌아다녀도 '멀어짐'으로 보고 잠가버림.
     * 반환: (잠가도 됨, 이유 글자)
     */
    fun farForLock(p: Prefs): Pair<Boolean, String> {
        val now = System.currentTimeMillis()
        val s = smooth(6_000)
        if (s == null) {
            // 차 신호가 안 들림: 감시를 켠 지 20초가 지났으면 '범위 밖(멀리)'으로 봄. 막 켠 직후엔 기다림
            val waited = now - maxOf(p.scanStartAt, lastHeardAt)
            return if (p.scanOn && waited < 20_000) false to "차 신호 확인 중" else true to "차 신호 안 들림(멀리)"
        }
        val th = rssiAt(p.lockMeters.toDouble(), p.bleRef1m)
        return (s <= th) to dist(p, s)
    }

    /**
     * 열기 타이밍 스스로 맞추기: 도착(차 바로 옆)했을 때 몇 초 전에 열렸는지(margin, 음수=도착 뒤에 열림)를 목표와 비교해
     * '열기 누르는 거리'를 조금씩(한 번에 최대 5m) 조절. 너무 일찍 열렸으면 거리를 줄이고, 기다렸으면 늘림.
     */
    fun tuneTiming(p: Prefs, marginSec: Double) {
        if (!p.tuneArmed) return
        p.tuneArmed = false; p.lateArrivalAt = 0
        // ★ 실측(12-07 16:13): 열린 뒤 2분 넘게 걸려 도착(132초 전으로 측정) → 중간에 멈췄다 온 경우라 학습에 쓰면 거리가 잘못 줄어듦 → 건너뜀
        if (marginSec > 60) { p.log("⏱ 열기 타이밍: 열린 뒤 ${Math.round(marginSec)}초 만에 도착(중간에 멈춘 듯) — 학습에 쓰지 않음"); return }
        val err = marginSec - p.timingTargetSec
        // ★ 실측(12-01 06:24): 한 번 '너무 일찍'이라고 거리를 12→9m로 줄였더니 다음엔 도착 뒤에야 열림
        //   → 늦으면 크게(+2~8m) 늘리고, 일찍 열린 건 4초 넘게 차이날 때만 최대 2m씩 천천히 줄임. 최소 10m
        val delta = if (err < 0) Math.round(-err * 1.2 + 2).toInt().coerceIn(2, 8)
                    else if (err >= 4) -Math.round(err * 0.3).toInt().coerceIn(1, 2) else 0
        val old = p.pressMeters
        val nw = if (p.timingAuto) (old + delta).coerceIn(10, maxOf(30, old)) else old
        val sec = Math.round(Math.abs(marginSec)).toInt()
        p.lastMarginSec = Math.round(marginSec).toInt().toString()
        val txt = if (marginSec >= 0) "도착 ${sec}초 전에 열림" else "도착 ${sec}초 뒤에 열림(기다림)"
        if (nw != old) { p.pressMeters = nw; p.log("⏱ 열기 타이밍: $txt (목표 ${p.timingTargetSec}초 전) → 열기 누르는 거리 ${old}→${nw}m") }
        else p.log("⏱ 열기 타이밍: $txt (목표 ${p.timingTargetSec}초 전)" + if (p.timingAuto) " — 거리 그대로" else "")
    }
    /** 도착한 뒤에야 디지털키로 열린 경우(기다림): 열린 시점에 늦은 만큼을 기록해 학습 */
    fun onDkPress(p: Prefs) {
        val now = System.currentTimeMillis()
        if (p.tuneArmed && p.lateArrivalAt > 0 && now - p.lateArrivalAt < 120_000) tuneTiming(p, -((now + 2500 - p.lateArrivalAt) / 1000.0))
        p.lateArrivalAt = 0
    }

    /** 차 신호를 받을 때마다 호출: 최근 세기·20초 최대값 기록 */
    fun remember(p: Prefs, rssi: Int) {
        addSample(rssi)
        val now = System.currentTimeMillis()
        if (now - p.lastRssiAt > 1500 || rssi != p.lastRssi) { p.lastRssi = rssi; p.lastRssiAt = now }
        if (now - p.nearMaxAt > 20_000 || rssi >= p.nearMax) { p.nearMax = rssi; p.nearMaxAt = now }
    }

    /**
     * 실제 사건으로 거리 자동 보정.
     *  - 탑승(차 오디오 연결): 직전 20초 최대 세기 = 차 문 앞 ≈ 1m
     *  - 차 옆에서 직접 열기/잠금 누름: 최근 15초 세기 ≈ 2m
     * 각 기록을 '1m 환산 세기'로 바꿔 최근 7개의 중간값을 기준으로 씀 (튀는 값 무시).
     */
    fun calibrate(p: Prefs, why: String) {
        val now = System.currentTimeMillis()
        val (rssi, m) = when (why) {
            "탑승" -> if (now - p.nearMaxAt < 25_000) p.nearMax to 1.0 else return
            else -> if (now - p.lastRssiAt < 15_000) p.lastRssi to 2.0 else return
        }
        // 멀리서 누른 것(현재 기준으로 5m 넘음)은 '차 옆'이 아니므로 보정에 안 씀
        if (why != "탑승" && meters(rssi, p.bleRef1m) > 5.0) return
        if (rssi < -95 || rssi > -30) return
        val ref = (rssi + 10 * N * Math.log10(m)).toInt()
        val list = (p.calSamples.split(",").mapNotNull { it.toIntOrNull() } + ref).takeLast(7)
        p.calSamples = list.joinToString(",")
        val s = list.sorted()
        // 짝수 개면 가운데 두 값의 평균 (예전엔 큰 쪽만 골라 한쪽으로 쏠림)
        val med = (if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2).coerceIn(-75, -40)
        val old = p.bleRef1m
        p.bleRef1m = med
        p.log("📏 거리 기록 ($why, 세기 $rssi ≈ ${m.toInt()}m) → 1m 기준 $old → $med (기록 ${list.size}개)")
    }

    private fun scanner(ctx: Context) = ctx.getSystemService(BluetoothManager::class.java).adapter?.bluetoothLeScanner

    private fun pi(ctx: Context) = PendingIntent.getBroadcast(
        ctx, 7, Intent(ctx, BleNearReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
    )

    /** 사용자가 설정에서 고른 차 신호가 있으면 그것, 없으면 표준 디지털키 신호(미등록 상태의 임시 대비) */
    private fun filters(p: Prefs): List<ScanFilter> =
        if (p.bleAddress.isNotBlank()) listOf(ScanFilter.Builder().setDeviceAddress(p.bleAddress).build())
        else listOf(ScanFilter.Builder().setServiceUuid(CCC_DK).build())

    /** 주차 후 감시 시작 (차에 다시 다가오는지) */
    @SuppressLint("MissingPermission")
    fun start(ctx: Context, quiet: Boolean = false, forLock: Boolean = false) {
        val p = Prefs(ctx)
        // 전체 꺼짐 / '다가가면 열기' 꺼짐 (단, 잠금 거리 확인용 검색은 '열기'가 꺼져 있어도 켬)
        if (!p.masterOn || (!p.approachUnlock && !(forLock && p.autoLock))) { stop(ctx); return }
        if (p.inCar) { stop(ctx); return }   // 차 안에서는 감시 안 함
        // 배터리 절약 ①: 집 와이파이에 연결돼 있으면 쉼 (집 안에 있으니 차에 다가갈 일 없음)
        // ★ 12-17: 잠금 거리 확인용(forLock)은 집·교회 와이파이에 붙어 있어도 신호를 들어야 함 (주차 후 실내로 들어가면 와이파이가 붙음)
        if (p.atHome && !forLock) { stop(ctx); if (!quiet) p.log("집 와이파이 연결 중 → 차 감시 쉼"); return }
        // 배터리 절약 ③: 30분 넘게 가만히 있어 '깊은 절전' 중이면 검색 안 함 (움직이면 PowerSaver가 해제하고 다시 켬)
        if (p.deepIdle && !forLock) { stop(ctx); return }
        // ★ 감시가 꺼져 있다가 새로 켜지는 경우만 시작 시각 기록 (20분 재시작·절전 전환은 이어지는 감시)
        if (!p.scanOn) { p.scanStartAt = System.currentTimeMillis(); p.scanOn = true }
        stopScan(ctx)
        // 배터리 절약 ②: 걷는 중이면 빠른 감시(균형), 오래 가만히 있으면 절전 감시
        val fast = !p.motionSave || p.bleActive
        val settings = ScanSettings.Builder()
            // ★ 화면이 꺼지면 안드로이드가 검색을 한 단계 느리게 돌림 → 움직이는 중엔 가장 빠른 모드로 시작해서 꺼져도 균형 이상 유지
            .setScanMode(if (!fast) ScanSettings.SCAN_MODE_LOW_POWER else if (p.motionSave) ScanSettings.SCAN_MODE_LOW_LATENCY else ScanSettings.SCAN_MODE_BALANCED)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
            .setNumOfMatches(ScanSettings.MATCH_NUM_ONE_ADVERTISEMENT)
            .setReportDelay(0)
            .build()
        try {
            scanner(ctx)?.startScan(filters(p), settings, pi(ctx))
            p.scanSince = System.currentTimeMillis(); p.scanSinceBal = fast   // 검색 시간 기록 시작 (배터리 사용 화면용)
            if (!quiet) p.log("차 접근 감시 시작 (${if (fast) "빠른" else "절전"} 감시)")
        }
        catch (e: Exception) { Prefs(ctx).log("BLE 감시 실패: ${e.message}") }
    }

    @SuppressLint("MissingPermission")
    fun stop(ctx: Context) { stopScan(ctx); Prefs(ctx).scanOn = false }
    @SuppressLint("MissingPermission")
    private fun stopScan(ctx: Context) {
        try { scanner(ctx)?.stopScan(pi(ctx)) } catch (_: Exception) {}
        // 켜 둔 시간을 오늘 기록에 더함 (날짜가 바뀌면 초기화)
        val p = Prefs(ctx)
        val today = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.KOREA).format(java.util.Date())
        if (p.scanDay != today) { p.scanDay = today; p.scanLowMs = 0; p.scanBalMs = 0 }
        if (p.scanSince > 0) {
            val ms = (System.currentTimeMillis() - p.scanSince).coerceIn(0, 6 * 3600_000L)
            if (p.scanSinceBal) p.scanBalMs += ms else p.scanLowMs += ms
            p.scanSince = 0
        }
    }

    /** 설정 화면용: 10초간 주변 신호 목록 수집 */
    @SuppressLint("MissingPermission")
    fun discover(ctx: Context, onResult: (List<String>) -> Unit) {
        val found = linkedMapOf<String, String>()
        val rssiOf = hashMapOf<String, Int>()
        val cb = object : ScanCallback() {
            override fun onScanResult(type: Int, r: ScanResult) {
                val uuids = r.scanRecord?.serviceUuids?.joinToString { it.uuid.toString().substring(4, 8) } ?: ""
                val mark = if (r.scanRecord?.serviceUuids?.contains(CCC_DK) == true) " ★디지털키" else ""
                rssiOf[r.device.address] = r.rssi
                found[r.device.address] = "${r.device.address} ${r.scanRecord?.deviceName ?: ""} 세기=${r.rssi} [$uuids]$mark"
            }
        }
        val s = scanner(ctx) ?: return onResult(listOf("블루투스 꺼짐"))
        s.startScan(cb)
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            s.stopScan(cb)
            onResult(found.entries.sortedByDescending { rssiOf[it.key] ?: -200 }.map { it.value })
        }, 10_000)
    }
}

/**
 * 20분마다 차 감시(블루투스 검색)를 새로 시작.
 * 안드로이드가 오래 켜진 검색을 '수동 모드'로 낮춰 다가가도 못 듣는 문제 방지.
 * 폰이 깊은 절전 중이어도 울리는 시스템 알람 사용.
 */
class BleRefreshReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val p = Prefs(ctx)
        PowerSaver.checkIdle()
        BleNear.start(ctx, quiet = true)
        // ★ 접근성이 꺼졌거나 '켜져 있는데 기기가 멈춰 둔' 상태면 알림 (6시간에 한 번) — 모르고 차에 갔다가 안 열리는 일 방지
        val en = (android.provider.Settings.Secure.getString(ctx.contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: "")
            .split(':').any { it.startsWith(ctx.packageName + "/") }
        if (p.masterOn && !KiaAutoService.isConnected) {
            if (System.currentTimeMillis() - p.lastAccWarnAt > 6 * 3600_000L) {
                p.lastAccWarnAt = System.currentTimeMillis()
                p.log(if (en) "⚠ 접근성이 켜져 있지만 멈춰 있음 → 껐다 켜야 함" else "⚠ 접근성이 꺼져 있음")
                Notifier.accProblem(ctx, en)
            }
        } else if (KiaAutoService.isConnected) Notifier.accOk(ctx)
        schedule(ctx)
    }
    companion object {
        fun schedule(ctx: Context) {
            val am = ctx.getSystemService(android.app.AlarmManager::class.java)
            val pi = PendingIntent.getBroadcast(ctx, 31, Intent(ctx, BleRefreshReceiver::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            am.setAndAllowWhileIdle(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP,
                android.os.SystemClock.elapsedRealtime() + 20 * 60_000, pi)
        }
    }
}

class BleNearReceiver : BroadcastReceiver() {
    /** 차 신호가 열기 거리 안인데 열지 않은 이유를 기록 (1분에 한 번) — "왜 안 열렸지?"를 기록으로 알 수 있게 */
    private fun skip(p: Prefs, now: Long, sm: Int, why: String) {
        if (now - p.lastIgnoreLogAt > 60_000) { p.lastIgnoreLogAt = now; p.log("차 신호 가까움 (${BleNear.dist(p, sm)})인데 열지 않음 — $why") }
    }

    override fun onReceive(ctx: Context, intent: Intent) {
        val results: List<ScanResult> =
            intent.getParcelableArrayListExtra(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT, ScanResult::class.java) ?: return
        val p = Prefs(ctx)
        val best = results.maxOfOrNull { it.rssi } ?: return
        val now = System.currentTimeMillis()
        BleNear.remember(p, best)                 // 신호 기록 (거리 표시·잠금 거리 확인·평활화)
        if (!p.masterOn) { BleNear.stop(ctx); return }
        KiaAutoService.instance?.checkWalkAway(BleNear.smooth(8_000) ?: best)
        if (!p.approachUnlock) return             // '다가가면 열기' 꺼짐 (이 검색은 잠금 거리 확인용으로만 씀)
        // 시간 설정: 쉬는 시간이거나 동작 시간 밖이면 다가가도 열지 않음
        if (Schedule.blocked(p, Schedule.OPEN)) {
            if (now - BleNear.lastSchedLogAt > 10 * 60_000) { BleNear.lastSchedLogAt = now; p.log("시간 설정(쉬는 시간·동작 시간 밖)이라 다가가도 열지 않음") }
            return
        }

        // ★ 사용자 요청(12-24): 멀리서 열렸는데 늦게 도착하면 차가 30초 만에 스스로 다시 잠겨 있음
        //   → 연 뒤 '처음으로' 차 옆(약 5m)에 온 때가 30초를 넘겼으면 한 번 더 열기 (연 것 하나에 1번, 10분 안. 30초 안에 왔으면 안 함)
        val dkAt = p.lastDkUnlockAt
        if (!p.inCar && dkAt > p.lastLockAt && dkAt > p.parkedAt && now - dkAt < 10 * 60_000L && BleNear.reachedFor != dkAt) {
            val near3 = BleNear.smooth(3_000) ?: best
            if (near3 >= BleNear.rssiAt(5.0, p.bleRef1m)) {
                if (now - dkAt <= 30_000L) { BleNear.reachedFor = dkAt; p.log("연 뒤 ${(now - dkAt) / 1000}초 만에 차 옆 도착 (${BleNear.dist(p, near3)}) → 30초 안이라 다시 열지 않음") }
                else if (!p.atHome && !p.braked && KiaAutoService.pendingAction.isBlank()) {
                    BleNear.reachedFor = dkAt; p.arrivedDone = true
                    p.log("연 뒤 ${(now - dkAt) / 1000}초 만에 차 옆 도착 (${BleNear.dist(p, near3)}) → 차가 스스로 다시 잠겼을 수 있어 한 번 더 열기")
                    KiaAutoService.approachMode = false; KiaAutoService.dkOnly = !p.arrivalRemote
                    Jobs.unlockNow(ctx, auto = true); return
                }
            }
        }

        // ★ 사용자 요청(12-12): 잠깐 다녀와서 잠겼는데 안 열릴 때 → 차 옆(약 5m)에 설정한 초만큼 머물면 열기
        //   마지막으로 잠근 뒤 디지털키로 연 적이 없을 때만(= 잠겨 있을 때) → 열려 있으면 다시 하지 않음
        //   ★ 12-13: 시동 안 걸고 차 안에 앉아 있으면 이게 2분마다 반복돼 기아 앱이 계속 떴음
        //     → ① 같은 잠금에 대해 한 번만 ② 최근 5분 안에 멀리서 걸어서 다가온 경우만 (계속 앉아 있는 건 제외) ③ 집 와이파이면 안 함
        val s8 = BleNear.smooth(8_000) ?: best
        if (s8 < BleNear.rssiAt(12.0, p.bleRef1m)) BleNear.lastFarAt = now
        if (p.dwellSec > 0 && !p.inCar && !p.atHome && !p.braked && KiaAutoService.pendingAction.isBlank() &&
            p.lastLockAt > p.lastDkUnlockAt && now - p.lastLockAt > 20_000 &&
            // ★ 12-19: 시도 횟수·간격을 설정으로 (같은 잠금에 대해 dwellTries번까지, 시도 사이 dwellGapSec초 이상 간격)
            (BleNear.dwellLockAt != p.lastLockAt || (BleNear.dwellCount < p.dwellTries && now - BleNear.dwellDoneAt > p.dwellGapSec * 1000L)) &&
            now - BleNear.lastFarAt < 5 * 60_000L) {
            val nearNow = BleNear.smooth(3_000) ?: best
            if (nearNow >= BleNear.rssiAt(5.0, p.bleRef1m)) {
                if (BleNear.dwellStart == 0L) BleNear.dwellStart = now
                else if (now - BleNear.dwellStart >= p.dwellSec * 1000L) {
                    if (BleNear.dwellLockAt != p.lastLockAt) BleNear.dwellCount = 0
                    BleNear.dwellCount++
                    BleNear.dwellStart = 0L; BleNear.dwellDoneAt = now; BleNear.dwellLockAt = p.lastLockAt
                    p.log("차 옆(${BleNear.dist(p, nearNow)})에 ${p.dwellSec}초 머묾 · 마지막 상태 잠김 → 열기 (${BleNear.dwellCount}/${p.dwellTries}번째)")
                    KiaAutoService.approachMode = false; KiaAutoService.dkOnly = !p.arrivalRemote
                    Jobs.unlockNow(ctx, auto = true); return
                }
            } else BleNear.dwellStart = 0L
        } else BleNear.dwellStart = 0L

        // ★ 실측: 같은 초에 -93 → -72로 튐 → 1회 값이 아니라 최근 8초 값들의 '중간값'으로 판단
        val sm = BleNear.smooth(8_000) ?: best
        // ★ 화면이 꺼져 있으면 안드로이드가 블루투스 검색을 느리게 돌려 신호를 늦게 받음(도착해서야 열림)
        //   → 화면 꺼짐일 땐 열기 거리를 설정값만큼 더 늘려서 더 일찍 시작
        val screenOff = !(ctx.getSystemService(android.os.PowerManager::class.java)?.isInteractive ?: true)
        // ★ 실측(12-10 06:26): 화면 켜짐 기준(43m)이 높아 차 신호가 -86에서 들려도 6초 뒤에야 감지 → 화면 켜짐도 꺼짐과 같은 거리로 일찍 감지
        val th0 = BleNear.rssiAt((p.unlockMeters + p.offBonusM).toDouble(), p.bleRef1m)
        val th = if (now < BleNear.strictUntil) th0 + 8 else th0

        // '멀리 갔었음' 판단: 감시가 켜진 상태에서 60초 넘게 신호가 안 들렸거나, 중간값이 아주 약하면(약 25m+)
        // ★ 실측 버그: 잠근 직후 감시를 새로 켜면 '마지막으로 본 시각'이 오래전이라 바로 '멀어짐' → 2초 뒤 열림.
        //   → 감시 시작 이후의 공백만 '멀리 갔음'으로 인정
        val prevSeen = maxOf(p.lastSeenAt, p.scanStartAt)
        // ★ 실측(11-24 17:34): '멀어짐 확인'(25m)이 '열기 거리'(30m)보다 가까워서, 하차 후 걸어서 멀어지는 중인데
        //   같은 초에 '멀어짐 확인' 직후 '다가옴'으로 판정돼 열려버림 → 멀어짐 기준은 열기 기준보다 6dB 더 약해야 인정
        val farRssi = minOf(BleNear.rssiAt(25.0, p.bleRef1m), th - 6)
        if (!p.farSinceLeave && (now - prevSeen > 60_000 || sm < farRssi)) {
            p.farSinceLeave = true
            BleNear.farMin = sm
            p.log("차에서 충분히 멀어짐 확인 (${BleNear.dist(p, sm)}) → 다가오면 열기 준비")
        }
        if (p.farSinceLeave) { if (BleNear.farMin == 0 || sm < BleNear.farMin) BleNear.farMin = sm } else BleNear.farMin = 0
        if (now - p.lastSeenAt > 5_000) p.lastSeenAt = now   // 기록은 5초에 한 번만
        // 분석용: 다가오는 동안 신호가 언제 얼마나 들어오는지 (3초에 한 줄, 한 번 접근에 최대 25줄)
        if (p.farSinceLeave && !p.inCar && now - BleNear.lastTraceAt > 3_000 && BleNear.traceCount < 25 &&
            sm >= BleNear.rssiAt(70.0, p.bleRef1m) && now - p.lastUnlockAt > 10 * 60_000) {
            BleNear.lastTraceAt = now; BleNear.traceCount++
            p.log("신호 추적: 지금 ${BleNear.dist(p, best)} · 중간값 ${BleNear.dist(p, sm)} (깨우기 기준 ${if (screenOff) "꺼짐" else "켜짐"} ${BleNear.dist(p, th)})")
        }
        // ★ 열기가 디지털키 연결만 기다리는 중인데 '원격 열기 거리' 안으로 왔으면 → 기다리지 않고 원격으로도 열기
        if (KiaAutoService.pendingAction == "unlock" && KiaAutoService.dkOnly && p.arrivalRemote && !p.inCar &&
            now - p.lastUnlockAt > 3_000 && now - p.lastUnlockAt < 10 * 60_000 && now > KiaAutoService.remoteBlockedUntil) {
            val rth = BleNear.rssiAt(p.remoteMeters.toDouble(), p.bleRef1m)
            if (sm >= rth || best >= rth + 6) {
                KiaAutoService.dkOnly = false; KiaAutoService.approachMode = false
                p.log("원격 열기 거리(약 ${p.remoteMeters}m) 안인데 디지털키가 아직 안 붙음 (${BleNear.dist(p, maxOf(sm, best))}) → 원격으로도 열기")
                KiaAutoService.instance?.nudge()
            }
        }
        // ★ 실측(12-04 06:23): 순간 신호 -69가 들어왔는데 8초 중간값이 기준(-81)을 넘길 때까지 3초 더 기다림 → 순간값이 기준보다 8dB 이상 세면 중간값을 기다리지 않음
        if (sm < th && best < th + 8) return   // 아직 멀다
        val smEff = if (sm < th) best else sm   // 순간값으로 통과한 경우엔 순간값을 기준으로 이후 판단
        // ★ 최소 2번 인식: 설정 거리 안 신호가 최근 8초에 2번 이상 잡혀야 '다가옴'
        //   (화면 꺼짐 중엔 신호가 드문드문 와서 12초로 넓히고, 기준보다 6dB 이상 세면 1번만 잡혀도 인정)
        // ★ 더 빨리: 기준보다 3dB만 세도 1번 인식으로 바로 통과 (기존 6dB) — 앱 띄우기를 1~3초 앞당김
        // ★ '다가오는 중'이어야 함: 멀어진 뒤 가장 약했던 때보다 5dB 이상 강해져야 (멀어지는 중·제자리 흔들림은 무시)
        val rise = if (BleNear.farMin == 0) 99 else smEff - BleNear.farMin
        // ★ 더 빨리(12-14): 멀어진 뒤 최저보다 10dB 이상 확 강해졌으면(12-14 06:23은 +22dB) 2번 인식을 기다리지 않고 1번으로 통과
        if (BleNear.countAtLeast(th, 12_000) < 2 && smEff < th + 3 && !(rise in 10..98 && best >= th)) return
        if (rise < 5) { skip(p, now, sm, "멀어진 뒤 최저보다 ${rise}dB만 강해짐 (다가오는 중 아님)"); return }
        // ★ 실측: 주행 중 차 신호가 세게 잡혀 '다가옴'으로 열기 실행 → 차 안이면 무시
        if (p.inCar) return
        if (p.braked) { skip(p, now, sm, if (p.paused) "일시정지 중" else "반복 안전장치로 자동 열기 쉬는 중"); return }   // ★ 12-23 21:09: 이유가 기록에 안 남아 원인을 알기 어려웠음
        // ★ 실측: 떠난 지 2.5분 만에 돌아왔는데 '3분 무시' 규칙 때문에 안 열림
        //   → 시간 대신 '실제로 멀리 갔다가 돌아오는지'로 판단 (내리자마자 다시 열리는 것도 방지)
        if (!p.farSinceLeave && now - p.lastLeftAt < 15 * 60_000) { skip(p, now, sm, "아직 충분히 멀리 가지 않았음"); return }
        // ★ 실측(11-25 16:45→16:50): 열고(16:45) 잠그고(16:46) 잠깐 멀리 갔다 와도 "연 지 10분 안"이라 도착 단계로만 처리돼 안 열림
        //   → 연 뒤에 잠갔다면(lastLockAt > lastUnlockAt) 그 제한을 풀고 새로 '다가옴'으로 판단
        val lockedAfterUnlock = p.lastLockAt > p.lastUnlockAt
        val sinceUnlock = if (lockedAfterUnlock) Long.MAX_VALUE / 4 else now - p.lastUnlockAt

        // ② 도착 단계: 멀리서 먼저 연 뒤 30초 지나면 차가 스스로 다시 잠김
        //   → 차 바로 옆(약 2m)에 도착하면 한 번 더 열기 (첫 감지 후 10분 안, 1회)
        //   ★ 이때까지 디지털키로 못 열었다면(연결 안 됨 등) 원격으로도 열기
        // 열기가 아직 디지털키 연결만 기다리는 중이면 25초를 안 기다리고 도착 판단 (빨리 도착했는데 연결 안 된 경우 원격으로 바로 열기 위해)
        val arrivalFrom = if (KiaAutoService.pendingAction == "unlock" && KiaAutoService.dkOnly) 6_000L else 25_000L
        if (sinceUnlock in arrivalFrom..10 * 60_000) {
            val arr = BleNear.rssiAt(p.arrivalMeters.toDouble(), p.bleRef1m)
            if (p.arrivedDone && sm >= arr) skip(p, now, sm, "도착 단계는 이미 처리함 (연 뒤 10분 안)")
            // ★ 도착 판단 지연 줄이기: 중간값·2번 인식을 기다리지 않고, 기준보다 6dB 이상 센 신호가 1번만 와도 바로 도착으로 처리
            if (!p.arrivedDone && (best >= arr + 6 || (sm >= arr && BleNear.countAtLeast(arr, 6_000) >= 2))) {
                p.arrivedDone = true
                val dkDone = p.lastDkUnlockAt >= p.lastUnlockAt   // 이번 접근에서 디지털키로 이미 열었는지
                val remote = !dkDone && p.arrivalRemote
                // ⏱ 이번 접근의 타이밍 측정: 디지털키로 이미 열었다면 도착 몇 초 전에 열렸는지, 아직이면 기다리는 중(열릴 때 기록)
                if (p.tuneArmed) { if (dkDone) BleNear.tuneTiming(p, (now - p.lastDkUnlockAt - 6000) / 1000.0) else p.lateArrivalAt = now }
                KiaAutoService.approachMode = false   // 도착했으니 기다리지 않고 바로 누름
                p.log("차 바로 옆 도착 (${BleNear.dist(p, sm)}, 기준 ${p.arrivalMeters}m) → " +
                    if (dkDone) "30초 자동잠금 대비 디지털키로 다시 열기"
                    else if (remote) "디지털키로 아직 못 열어서 원격으로도 열기" else "다시 열기")
                // ★ 12-24: 예전엔 여기서 신호 검색을 꺼서 45초 동안 차 옆에 왔는지 몰랐음 → 계속 들음 (타면 자동으로 꺼짐)
                // ★ 실측(12-11): 열어 놓고 안 타고(트렁크만 쓰고 등) 그냥 떠나면 잠그는 신호(차 오디오 끊김)가 없어 열린 채 남음
                //   → 도착 45초 뒤에도 안 탔으면 '멀어지면 잠금' 감시 시작
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    if (!p.inCar) {
                        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
                            val s = Steps.current(ctx); if (s != null) p.stepsAtPark = s
                            android.os.Handler(android.os.Looper.getMainLooper()).post { KiaAutoService.instance?.startLeaveWatch() }
                        }
                    }
                }, 45_000L)
                if (KiaAutoService.pendingAction != "unlock") { KiaAutoService.dkOnly = !remote; Jobs.unlockNow(ctx, auto = true) }
                // ★ 도착했는데 앞선 '열기'가 아직 디지털키 연결만 기다리는 중 → 원격 허용으로 바꿔 바로 원격 열기를 보냄 (예전엔 그냥 무시되어 옆에서 기다림)
                else if (remote && KiaAutoService.dkOnly && now > KiaAutoService.remoteBlockedUntil) { KiaAutoService.dkOnly = false; p.log("도착했는데 디지털키가 아직 안 붙음 → 대기 중인 열기를 원격으로도 보냄"); KiaAutoService.instance?.nudge() }
            }
            return
        }
        if (sinceUnlock < 25_000) return

        // ★ 실측: 교회 실내에서 가만히 있는데 신호가 들락날락해 열림/잠김 반복
        //   → '지금 걸어서 다가오는 중'일 때만 열기 (최근 30초에 8걸음 이상)
        val walking = PowerSaver.stepsInLast(30_000)
        if (walking >= 0 && walking < p.walkSteps) {
            if (now - p.lastIgnoreLogAt > 5 * 60_000) {
                p.lastIgnoreLogAt = now
                p.log("차 신호 (${BleNear.dist(p, sm)}) — 걷는 중이 아니라 열지 않음")
            }
            return
        }

        // ① 첫 감지: 설정 거리 안으로 걸어서 다가옴 → 열기 시작
        p.log("차 신호 감지 (${BleNear.dist(p, sm)}${if (rise < 99) ", 멀어진 뒤 최저 대비 +${rise}dB" else ""}) · 걷는 중 → 차에 다가옴, 열기 시작")
        if (p.noteAutoAndCheckBrake()) {
            p.log("⚠ 30분 안에 자동 동작이 너무 많음 → ${p.brakeMin}분간 자동 잠금·열기 멈춤 (오작동 방지)")
            Notifier.info(ctx, "자동 동작이 반복돼서 ${p.brakeMin}분간 자동 열기를 쉬어요")
            return
        }
        KiaAutoService.instance?.stopLeaveWatch()   // 다가오는 걸음을 멀어짐으로 오인 방지
        p.lastUnlockAt = now
        BleNear.traceCount = 0
        p.arrivedDone = false
        // 감시는 끄지 않음: 바로 옆 도착(②)을 한 번 더 잡기 위해 계속 들음 (시동 켜면 자동 중지)
        Jobs.cancelLock(ctx)
        // ⏱ 원격을 안 쓰는(디지털키 전용) 열기에서만: 디지털키가 붙어도 도착할 거리에 올 때까지 기다렸다가 누름 + 타이밍 학습
        KiaAutoService.approachMode = p.timingOn && !p.approachRemote
        p.tuneArmed = KiaAutoService.approachMode; p.lateArrivalAt = 0
        if (p.autoUnlock) { KiaAutoService.dkOnly = !p.approachRemote; Jobs.unlockNow(ctx, auto = true) } else Notifier.askUnlock(ctx)
    }
}
