package com.glory.ev6lock

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.launch

/**
 * 기아 공식 앱(com.kia.oneapp.kr)을 사람 대신 조작하는 접근성 서비스.
 *
 * 실제 테스트에서 드러난 문제와 대응:
 *  1) 폰이 주머니에서 잠겨 있으면 기아 앱 화면이 잠금화면 뒤에 숨어 아무것도 못 누름
 *     → 화면을 켜고, 잠겨 있으면 "잠금 해제하면 바로 처리" 알림을 띄운 뒤
 *       사용자가 잠금을 푸는 순간(USER_PRESENT) 자동으로 이어서 처리
 *  2) 삼성 '오동작 방지 필터' 같은 덮개 창이 맨 위에 오면 활성창이 기아 앱이 아님
 *     → 모든 창 중에서 기아 앱 창을 직접 찾아 조작
 *  3) 디지털키 버튼 줄이 2페이지(경적/트렁크)로 넘어가 있으면 잠금 버튼이 없음
 *     → 1페이지로 되돌리는 스와이프 후 다시 찾기
 *  4) '열기/닫기'(트렁크) 같은 버튼을 잘못 누를 위험 → 정확히 '잠금'/'잠금 해제'만 누름
 */
class KiaAutoService : AccessibilityService() {

    companion object {
        private const val KIA = "com.kia.oneapp.kr"
        @Volatile var instance: KiaAutoService? = null
        /** 지금 수행할 동작: "", "lock", "unlock", "learn" */
        @Volatile var pendingAction: String = ""
        @Volatile var pin: String = ""
        /** 자동 열기: 디지털키가 붙을 때만 열고 원격은 보내지 않음 (멀리서 열리는 사고 방지) */
        /** 접근(자동 열기) 중인지 — 디지털키가 붙어도 도착 타이밍(열기 누르는 거리)까지 기다림 */
        @Volatile var approachMode: Boolean = false
        @Volatile var dkOnly: Boolean = false
        @Volatile var reqAt = 0L
        @Volatile var remoteBlockedUntil = 0L   // 기아 앱이 '이전 원격 요청' 창을 띄운 직후엔 이 시각까지 원격으로 바꾸지 않음

        /** 백그라운드 경로(자동 잠금/열기): 서비스가 화면을 켜고 기아 앱을 띄움 */
        fun request(action: String, pin: String) {
            // ★ 실측(12-03 16:42): 잠금 확인 중에 멀어짐 감시가 잠금을 또 요청해 화면·잠금이 겹침 → 이미 잠금 진행 중이면 무시
            if (action == "lock" && pendingAction == "lock" && instance != null) { Prefs(instance!!.applicationContext).log("잠금이 이미 진행 중 — 같은 요청은 무시"); return }
            // ★ 실측(12-23 19:02): 트렁크를 연달아 누르면 앞 동작이 처음부터 다시 시작돼 꾹 누르기가 끊기거나 요청이 사라짐 → 진행 중이면 이어서 진행
            if (action == "trunk" && instance?.trunkRepeat() == true) return
            this.pin = pin
            if (action == "unlock") instance?.stopLeaveWatch()
            instance?.ctrlRetry = 0
            pendingAction = action
            reqAt = System.currentTimeMillis()
            instance?.kick()
        }
        /** 앱 화면에서 누른 경우: 실행은 호출자가, 처리는 서비스가 */
        fun arm(action: String, pin: String) {
            this.pin = pin
            pendingAction = action
            instance?.resetTries()
        }
        val isConnected get() = instance != null
        /** 트렁크 진행 중에 들어온 '자동 열기'는 트렁크가 끝난 뒤 이어서 (트렁크를 가로채지 않게). 미뤘으면 true */
        fun holdForTrunk(): Boolean {
            val s = instance ?: return false
            if (pendingAction != "trunk") return false
            s.unlockAfterTrunk = true; s.unlockAfterDkOnly = dkOnly
            s.p.log("트렁크 동작 중 → 자동 열기는 트렁크가 끝난 뒤 이어서")
            return true
        }
    }

    private val h = Handler(Looper.getMainLooper())
    private lateinit var p: Prefs
    private var learnStart = 0L
    private var lastSig = ""
    private var actionStart = 0L
    private var ticking = false
    private var waitingUnlock = false
    private var swipedBack = 0
    private var pressed = false
    private var runId = 0                    // 동작 하나마다 새 번호 → 이전 동작의 '완료' 예약이 새 동작을 지우지 못하게
    private var unlockAfterTrunk = false
    private var unlockAfterDkOnly = false
    private var trunkLostAt = 0L
    private var trunkRetry = 0
    private var swipeAt = 0L
    private var homeTapAt = 0L
    private var popupTries = 0
    private var popupAt = 0L
    private var remoteSent = false

    private val controlTick = object : Runnable {
        override fun run() {
            if (isControl()) {
                process()
                if (isControl()) h.postDelayed(this, 700) else ticking = false
            } else ticking = false
        }
    }
    private fun ensureTicker() { if (!ticking) { ticking = true; h.postDelayed(controlTick, 700) } }

    /** 사용자가 폰 잠금을 푸는 순간 → 미뤄둔 동작 이어서 */
    private val userPresent = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            // ★ 사용자 요청(12-13): 집 와이파이 연결 중엔 폰 잠금을 풀어도 기아 앱을 띄우지 않음 (미뤄둔 동작은 취소)
            if (homeBlocks() && (deferred || waitingUnlock) && isControl()) {
                p.log("집 와이파이 연결 중 → 폰 잠금을 풀어도 기아 앱 안 띄움, 미뤄둔 ${actionName()} 취소"); done(); return
            }
            if (deferred) { resumeDeferred(); return }
            // ★ 미리 켜두기로 띄운 기아 앱이 잠금 화면 뒤에 남아 있다가 지문 해제 직후 튀어나오는 것 방지 → 홈으로 돌려놓음
            // ★ 실측(12-14 아침): 새벽에 집 와이파이가 끊겼다 붙는 것(03:41·04:13·04:42)을 외출로 보고 기아 앱을 미리 띄움 → 잠금 화면 뒤에 남아 있다가
            //   90분 뒤 아침에 폰 잠금을 풀자 튀어나옴. 예전엔 '60분 안'일 때만 홈으로 돌려놓아서 그 뒤엔 소용없었고 기록도 한 번도 안 남음
            //   → 시간 제한 없이(12시간), 풀리자마자 0.15초 간격으로 여러 번 확인해서 홈으로 돌려놓음
            if (prewarmHomePending && i.action == Intent.ACTION_USER_PRESENT) {
                prewarmHomePending = false
                if (pendingAction.isBlank() && System.currentTimeMillis() - prewarmAt < 12 * 3600_000L) {
                    for (d in longArrayOf(150, 450, 900, 1500)) h.postDelayed({
                        if (pendingAction.isBlank() && !prewarmReturned && kiaRoot() != null) {
                            prewarmReturned = true
                            performGlobalAction(GLOBAL_ACTION_HOME); p.log("잠금 푼 직후 미리 켜둔 기아 앱이 보여서 홈 화면으로 돌려놓음")
                        }
                    }, d)
                    prewarmReturned = false
                }
            }
            if (waitingUnlock && (isControl())) {
                waitingUnlock = false
                p.log("폰 잠금 해제됨 → ${actionName()} 이어서 진행")
                launchKia()
            }
        }
    }

    private fun learnFile(line: String) {
        for (dir in listOfNotNull(filesDir, try { getExternalFilesDir(null) } catch (_: Exception) { null })) {
            try { java.io.File(dir, "learn.txt").appendText(line + "\n") } catch (_: Exception) {}
        }
    }

    /** 화면의 모든 요소(글자·그림 설명·상태·눌림·위치)를 한 줄씩 — 문 잠김 같은 '그림'이 어떤 이름표를 갖는지 확인용 */
    private fun dumpNodes(n: AccessibilityNodeInfo?, depth: Int, out: MutableList<String>) {
        if (n == null || out.size >= 260) return
        val r = android.graphics.Rect(); n.getBoundsInScreen(r)
        val txt = n.text?.toString()?.take(30)
        val d = n.contentDescription?.toString()?.take(40)
        val id = n.viewIdResourceName?.substringAfterLast('/')
        val st = if (android.os.Build.VERSION.SDK_INT >= 30) n.stateDescription?.toString() else null
        val flags = buildString {
            if (n.isClickable) append('C'); if (n.isChecked) append('K'); if (n.isSelected) append('S')
            if (!n.isEnabled) append('D'); if (n.isVisibleToUser) append('V')
        }
        val cls = n.className?.toString()?.substringAfterLast('.') ?: "?"
        // 이름표가 있거나 눌리는 것, 그림(Image*)은 이름표가 없어도 기록
        if (txt != null || d != null || id != null || st != null || n.isClickable || cls.contains("Image"))
            out.add("${"  ".repeat(minOf(depth, 8))}$cls t=$txt d=$d id=$id st=$st f=$flags [${r.left},${r.top},${r.right},${r.bottom}]")
        for (i in 0 until n.childCount) dumpNodes(n.getChild(i), depth + 1, out)
    }

    override fun onServiceConnected() {
        p = Prefs(applicationContext)
        instance = this
        registerReceiver(userPresent, IntentFilter().apply {
            addAction(Intent.ACTION_USER_PRESENT); addAction(Intent.ACTION_SCREEN_ON)
        })
        p.log("접근성 서비스 연결됨")
        // 폰 재부팅/앱 업데이트 후에도 차 접근 감시가 항상 켜져 있도록
        if (p.approachUnlock) BleNear.start(applicationContext)
        // ★ 실측: 안드로이드는 30분 넘게 켜진 블루투스 검색을 '수동 모드'로 낮춤 → 3시간 뒤 다가가도 감지 못함
        //   → 20분마다 검색을 새로 시작해 항상 '능동 모드' 유지 (차 안에서는 쉼)
        BleRefreshReceiver.schedule(applicationContext)
        PowerSaver.start(applicationContext)   // 배터리 절약 (집 와이파이 / 가만히 있을 때)
    }

    override fun onDestroy() {
        try { unregisterReceiver(userPresent) } catch (_: Exception) {}
        instance = null
    }

    override fun onInterrupt() {}

    /** ★ 실측(12-07 16:48): 잠금 확인 중 디지털키가 끊김 = 방금 누른 디지털키 잠금이 안 먹었을 가능성 → 20초 기다리지 않고 바로 다시(원격) 시도 */
    fun dkDroppedDuringVerify() {
        if (!lockVerifying) return
        val now = System.currentTimeMillis()
        if (now - lvStart < 20_000L) { lvStart = now - 20_000L; p.log("잠금 확인 중 디지털키가 끊김 → 기다리지 않고 바로 확인·재시도") }
    }

    /** 상태가 바뀐 걸 알리고 바로 다시 판단 */
    fun nudge() { h.removeCallbacks(processRunnable); h.postDelayed(processRunnable, 100) }

    fun resetTries() {
        runId++; trunkLostAt = 0L; trunkRetry = 0; popupTries = 0; unlockAfterTrunk = false
        learnStart = 0L; lastSig = ""; actionStart = 0L; swipedBack = 0; pressed = false; remoteSent = false
        backDone = false; homeTries = 0; launchedAt = System.currentTimeMillis(); dkTaps = 0; dkTapAt = 0L
        h.postDelayed({ process() }, 1200)
        if (isControl()) ensureTicker()
    }

    private fun done() { if (pendingAction.isNotBlank()) Notifier.clearWorking(applicationContext); pendingAction = ""; lockVerifying = false; lockPressTries = 0;dkOnly = false; approachMode = false; arrivalWait = false; arrivalWaitLogged = false; backCount = 0; relaunch = 0; ctrlRetry = 0; busyCount = 0; busyUntil = 0L; hintCount = 0; lastHint = ""; verifyStart = 0L; doorSeen = null; refreshedAt = 0L; verifyRefreshed = false; actionStart = 0L; ticking = false; waitingUnlock = false; pressed = false; launchedAt = 0L; homeTries = 0; remoteSent = false; backDone = false; deferred = false; diagDone = false; dkTaps = 0; dkTapAt = 0L }

    @Suppress("DEPRECATION")
    private fun wakeScreen() {
        try {
            val pm = getSystemService(PowerManager::class.java)
            pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "dagakey:wake"
            ).acquire(40_000)   // 기아 앱 조작 끝날 때까지 화면 유지
        } catch (_: Exception) {}
    }

    /** 자동 동작 시작: 화면을 켜고(징검다리 화면) 잠겨 있으면 해제를 요청 → 풀리면 기아 앱 */
    fun kick() {
        if (pendingAction.isBlank()) return
        runId++; trunkLostAt = 0L; trunkRetry = 0; popupTries = 0; unlockAfterTrunk = false
        actionStart = 0L; swipedBack = 0; pressed = false; homeTries = 0; remoteSent = false; dkTaps = 0; dkTapAt = 0L; relaunch = 0; verifyStart = 0L; doorSeen = null; refreshedAt = 0L; verifyRefreshed = false; backCount = 0
        lockVerifying = false; lockPressTries = 0; lvOpenSeen = false
        wakeScreen()
        val km = getSystemService(KeyguardManager::class.java)
        // ★ 사용자 요청(12-13): 집 와이파이 연결 중이면 폰이 잠겨 있을 때 잠금 해제를 기다렸다가 기아 앱을 띄우지 않음
        //   (예전엔 잠금 해제를 요청하고 기다리다가, 나중에 폰 잠금을 풀 때 기아 앱이 튀어나옴)
        if (km.isKeyguardLocked && homeBlocks()) { p.log("집 와이파이 연결 중 + 폰 잠김 → ${actionName()} 안 함 (잠금 풀 때 기아 앱 안 띄움)"); done(); return }
        if (km.isKeyguardLocked) {
            waitingUnlock = true
            p.log("폰이 잠겨 있음 → 화면 켜고 잠금 해제 요청 (얼굴/지문)")
            Notifier.askUnlockPhone(applicationContext, actionName())
            h.postDelayed({ if (waitingUnlock) { p.log("폰 잠금 해제 안 됨 — ${actionName()} 취소"); done() } }, 120_000)
        } else { p.log("화면 켜고 기아 앱 실행 → ${actionName()}"); if (pendingAction == "lock" || pendingAction == "unlock") Notifier.working(applicationContext, actionName()) }
        // ★ 더 빨리(12-13): 화면이 이미 켜져 있고 잠금도 풀려 있으면 징검다리 화면을 거치지 않고 바로 기아 앱 실행
        if (!km.isKeyguardLocked && getSystemService(PowerManager::class.java).isInteractive) { launchKia(); return }
        try {
            startActivity(Intent(this, WakeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            p.log("징검다리 화면 실패(${e.message}) → 기아 앱 직접 실행")
            if (!km.isKeyguardLocked) launchKia()
        }
    }

    /**
     * 외출 때(집·회사 와이파이 끊김) 기아 앱을 미리 띄워 둠 — 화면이 꺼져 있을 때만(폰을 쓰는 중엔 안 건드림).
     * 앱이 이미 메모리에 있으면 차에 도착해서 열 때 새로 뜨는 시간(실측 중간값 약 9초)이 1~2초로 줄어듦.
     * 띄운 뒤 '홈' 탭으로 맞춰 두고, 10초 뒤 홈 화면(런처)으로 돌려놓음.
     */
    fun prewarm() {
        if (pendingAction.isNotBlank()) return
        val now = System.currentTimeMillis()
        if (now - p.lastPrewarmAt < 10 * 60_000) return
        val pm = getSystemService(PowerManager::class.java)
        if (pm.isInteractive) { p.log("기아 앱 미리 켜두기 건너뜀 — 폰을 쓰는 중"); return }
        val i = packageManager.getLaunchIntentForPackage(KIA) ?: return
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        try { startActivity(i) } catch (e: Exception) { p.log("기아 앱 미리 켜두기 실패: ${e.message}"); return }
        p.lastPrewarmAt = now
        p.log("기아 앱 미리 켜두기 (외출 감지 · 화면은 켜지 않음)")
        h.postDelayed({ prewarmHome() }, 3_500)
        prewarmHomePending = true; prewarmAt = now
        h.postDelayed({
            if (pendingAction.isBlank()) {
                prewarmHome(); performGlobalAction(GLOBAL_ACTION_HOME)
                // 폰이 잠겨 있으면 '홈 버튼'이 먹지 않아 기아 앱이 잠금 화면 뒤에 남음 → 나중에 지문으로 풀 때 갑자기 기아 앱이 튀어나옴 → 그땐 풀린 직후 홈으로 돌려놓음
                val km = getSystemService(KeyguardManager::class.java)
                if (!km.isKeyguardLocked) prewarmHomePending = false
            }
        }, 10_000)
    }
    private fun prewarmHome() {
        if (pendingAction.isNotBlank()) return
        val root = kiaRoot() ?: run { p.log("미리 켜두기: 기아 화면이 안 보임(화면 꺼짐)"); return }
        if (findExact(root, setOf("잠금해제", "잠금", "디지털키", "디지털키연결됨", "디지털키연결하기"), visibleOnly = true) != null) { p.log("미리 켜두기: 이미 홈 화면"); return }
        findExact(root, setOf("홈"), visibleOnly = true)?.let { clickOrTap(it); p.log("미리 켜두기: 홈 탭으로 맞춤") }
    }

    /** WakeActivity가 기아 앱을 띄운 직후 호출 */
    fun onKiaLaunched() {
        waitingUnlock = false
        actionStart = 0L; launchedAt = System.currentTimeMillis()
        h.postDelayed({ process() }, 600)   // 앱이 뜨는 도중에도 화면 이벤트(700ms)가 오면 바로 처리 → 첫 확인을 앞당김
        ensureTicker()
    }
    private var launchedAt = 0L
    private var homeTries = 0
    private var relaunch = 0
    private var ctrlRetry = 0
    private var busyCount = 0          // 기아 '이전 원격 요청이 아직 처리 중' 창을 만난 횟수
    private var busyUntil = 0L         // 이 시각까지 기다렸다가 다시 시도
    private var busyHandledAt = 0L
    private var arrivalWait = false     // 디지털키는 붙었지만 도착 거리에 올 때까지 기다리는 중
    private var arrivalWaitLogged = false
    private var backCount = 0
    private var backAt = 0L
    private var hintCount = 0
    private var learnDumps = 0
    // ── 문 상태 읽기(제어탭) ──
    private var lockVerifying = false         // 디지털키로 잠근 뒤 제어탭에서 실제로 잠겼는지 확인 중
    private var lockPressTries = 0            // 디지털키 잠금 버튼을 누른 횟수 (안 잠기면 최대 3번까지)
    private var lvStart = 0L
    private var lvOpenSeen = false            // 잠금을 누르고 새로고침한 뒤에도 '열림'을 봤는지
    private var lockUnsure = 0                // '열림'을 본 채 확인이 끊겨 다시 확인하기로 한 횟수 (타거나 잠김 확인되면 0)
    fun resetLockUnsure() { lockUnsure = 0 }

    /**
     * ★ 실측(12-24 16:39): 잠금을 눌렀는데 제어탭은 '열림'이었고, 기아 앱이 화면에서 사라지자 '완료'로 처리해 차가 열린 채 남음
     *   → '열림'을 봤으면 완료로 치지 않고 1분 뒤부터 다시 확인·잠금 (최대 2번, 그래도 안 되면 알림)
     * 돌려주는 값: true면 여기서 처리함(완료 처리 금지)
     */
    private fun endUnsureLock(why: String): Boolean {
        if (!lvOpenSeen) return false
        stopLeaveWatch(); lvOpenSeen = false
        if (lockUnsure >= 2) {
            p.log("⚠ $why · 마지막으로 본 상태가 '열림' → 다시 확인도 2번 다 씀, 실패로 알림")
            p.lastLockAt = System.currentTimeMillis()   // 더 반복해서 기아 앱을 띄우지 않게
            failFinal("lock"); launchedAt = 0L
            return true
        }
        lockUnsure++
        p.log("$why · 마지막으로 본 상태가 '열림' → 완료로 치지 않고 1분 뒤 다시 확인·잠금 ($lockUnsure/2)")
        Notifier.info(applicationContext, "아직 '열림'으로 보여요. 1분 뒤 다시 잠가 볼게요")
        done(); launchedAt = 0L
        h.postDelayed({ if (!p.inCar && p.needsLock && pendingAction.isBlank()) startLeaveWatch() }, 60_000)
        Jobs.scheduleLock(applicationContext, 2)       // 신호가 안 들릴 만큼 이미 멀리 갔을 때 대비
        return true
    }
    private var lvTabAt = 0L
    private var verifyStart = 0L              // 제어탭 버튼을 누른 시각 (상태가 바뀌는지 확인 중)
    private var doorSeen: DoorState? = null   // 마지막으로 본 문 상태
    private var doorSeenAt = 0L               // 그 상태를 처음 본 시각 (3초 이상 같아야 믿음)
    private var refreshedAt = 0L              // 제어탭을 아래로 당겨 새로고침한 시각 (0=아직 안 함)
    private var verifyRefreshed = false       // 버튼 누른 뒤 상태 확인 중 새로고침을 이미 했는지

    private fun firstNode(n: AccessibilityNodeInfo?, pred: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (n == null) return null
        if (pred(n)) return n
        for (i in 0 until n.childCount) firstNode(n.getChild(i), pred)?.let { return it }
        return null
    }

    /**
     * 제어탭 '문' 타일에서 문 상태 읽기 (실측: 11-24 23:04 화면 학습)
     *  - 버튼 글자가 '잠금 해제' → 지금 잠김 / '잠금' → 지금 열림 (버튼은 "누르면 할 동작"을 보여줌)
     * 제어탭이 아니면 null. 반환: (상태, 그 버튼 노드)
     */
    private fun readDoorTile(root: AccessibilityNodeInfo?): Pair<DoorState, AccessibilityNodeInfo>? {
        if (!p.doorCheck) return null   // 설정에서 끔 → 예전 방식
        val label = firstNode(root) { it.isVisibleToUser && it.text?.toString()?.replace(" ", "") == "문" } ?: return null
        var c: AccessibilityNodeInfo? = label.parent
        var depth = 0
        while (c != null && depth < 3) {
            firstNode(c) { it.isVisibleToUser && it.text?.toString()?.replace(" ", "") == "잠금해제" }?.let { return DoorState.LOCKED to it }
            firstNode(c) { it.isVisibleToUser && it.text?.toString()?.replace(" ", "") == "잠금" }?.let { return DoorState.UNLOCKED to it }
            c = c.parent; depth++
        }
        return null
    }

    /** 제어탭은 '아래로 당겨야' 새로고침됨 (사용자 확인) — 화면 위쪽에서 아래로 천천히 끌기 */
    private fun pullToRefresh(): Boolean {
        val dm = resources.displayMetrics
        val x = dm.widthPixels * 0.5f
        val path = Path().apply { moveTo(x, dm.heightPixels * 0.28f); lineTo(x, dm.heightPixels * 0.68f) }
        return dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, 700)).build(), null, null)
    }

    /** 원하는 상태가 이미 되어 있어 버튼을 누를 필요가 없을 때 */
    private fun finishAlready(what: String) {
        val act = pendingAction
        p.log("문이 이미 $what (제어탭 확인) → ${actionName()} 불필요")
        if (act == "lock") { p.lastLockAt = System.currentTimeMillis(); stopLeaveWatch(); lockUnsure = 0; Notifier.lockOk(applicationContext) }
        else if (act == "unlock") p.lastDkUnlockAt = System.currentTimeMillis()   // 이미 열려 있으니 도착 단계 원격 보조 불필요
        Notifier.info(applicationContext, "문이 이미 $what")
        done()
    }
    /** 제어탭 버튼을 누른 뒤 상태가 실제로 바뀐 것을 확인 */
    private fun finishVerified() {
        if (pendingAction == "lock") { p.lastLockAt = System.currentTimeMillis(); stopLeaveWatch(); lockUnsure = 0; Notifier.lockOk(applicationContext) }
        p.log("${actionName()} 완료 (제어탭에서 상태 확인됨)")
        Notifier.info(applicationContext, "${actionName()} 했습니다 [원격·상태 확인됨]")
        done()
    }
    private fun failFinal(act: String) {
        done()
        if (act == "lock") { p.log("⚠ 잠금 실패 — 알림으로 알림"); Notifier.lockFailed(applicationContext) }
        else if (act == "unlock") Notifier.info(applicationContext, "열기에 실패했어요 — 직접 확인해 주세요")
    }
    private var lastHint = ""

    private fun launchKia() {
        p.log("기아 앱 실행 → ${actionName()}")
        val i = packageManager.getLaunchIntentForPackage(KIA)
        if (i == null) { p.log("기아 앱을 찾을 수 없음"); done(); return }
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        startActivity(i)
        onKiaLaunched()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.packageName == KIA && event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
            // ★ 실측(12-02 19:38): '문이 잠기지 않았습니다' 알림이 왔는데 반응 없음 → event.text가 비어 있을 수 있어 알림 자체(제목·내용)를 직접 읽음
            val n = event.parcelableData as? android.app.Notification
            val ex = n?.extras
            val parts = listOfNotNull(ex?.getCharSequence(android.app.Notification.EXTRA_TITLE), ex?.getCharSequence(android.app.Notification.EXTRA_TEXT),
                ex?.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT), n?.tickerText) + (event.text ?: emptyList())
            onKiaNotification(parts.joinToString(" ")); return
        }
        if (pendingAction.isBlank()) return
        if (event?.packageName != KIA) return
        h.removeCallbacks(processRunnable)
        h.postDelayed(processRunnable, 120)
    }

    /** 기아 '차량상태알림: 시동은 꺼져있으나 문이 잠기지 않았습니다' 알림 → 잠금 시도 */
    private fun onKiaNotification(text: String) {
        val p = Prefs(applicationContext)
        val now = System.currentTimeMillis()
        p.log("기아 알림 수신: ${text.take(90).ifBlank { "(내용 없음)" }}")
        if (!text.replace(" ", "").contains("잠기지않")) return
        val why = when {
            !p.alertLock || !p.masterOn -> "설정 꺼짐"
            p.inCar -> "차 안(오디오 연결)이라 무시"
            p.atHome -> "집 와이파이 연결 중"
            // ★ 12-13: 시동 없이 차 안에 앉아 있으면 이 알림이 계속 오고, 그때마다 잠금 시도(기아 앱 실행·새로고침)가 반복됐음
            BleNear.nearCarNow(p) -> "차 안/차 바로 옆(신호 매우 강함)이라 무시"
            pendingAction.isNotBlank() -> "다른 동작 진행 중"
            now - p.alertLockAt < 10 * 60_000 -> "10분 안에 이미 시도함"
            now - p.lastUnlockAt < 3 * 60_000 -> "방금 열어서(3분 안) 무시"
            else -> ""
        }
        if (why.isNotEmpty()) { p.log("알림으로 잠금 안 함 — $why"); return }
        p.alertLockAt = now
        val delay = p.alertDelaySec
        if (delay <= 0) { runAlertLock(p, now); return }
        p.log("'문이 잠기지 않았다' 알림 → ${if (delay >= 60 && delay % 60 == 0) "${delay / 60}분" else "${delay}초"} 뒤 잠금 시도")
        h.postDelayed({ runAlertLock(p, now) }, delay * 1000L)
    }

    private fun runAlertLock(p: Prefs, notifiedAt: Long) {
        val now = System.currentTimeMillis()
        val why = when {
            !p.alertLock || !p.masterOn -> "설정 꺼짐"
            p.inCar -> "그 사이 차에 탐"
            p.atHome -> "집 와이파이 연결 중"
            BleNear.nearCarNow(p) -> "차 안/차 바로 옆(신호 매우 강함)"
            p.lastLockAt > notifiedAt -> "그 사이 이미 잠금"
            p.lastUnlockAt > notifiedAt -> "그 사이 열었음"
            pendingAction.isNotBlank() -> "다른 동작 진행 중"
            else -> ""
        }
        if (why.isNotEmpty()) { p.log("알림 잠금 취소 — $why"); return }
        if (p.noteAutoAndCheckBrake()) { p.log("⚠ 30분 안에 자동 동작이 너무 많음 → ${p.brakeMin}분간 자동 잠금·열기 멈춤 (오작동 방지)"); return }
        p.log("'문이 잠기지 않았다' 알림 → 잠금 시도")
        dkOnly = false   // 디지털키가 안 붙어 있으면 원격으로
        Jobs.scheduleLock(applicationContext, 0, force = true)
    }

    /**
     * 집 와이파이 때문에 기아 앱을 띄우지 않을지.
     * ★ 예외(12-17): 방금 차에서 내려 '잠그는 중'이면 막지 않음 — 주차하고 바로 실내(교회·회사)로 들어가 와이파이가 붙으면 집 와이파이로 등록돼 있을 때
     *   잠금이 취소·보류돼 차가 열린 채 남았음. 내린 뒤 40분 안의 잠금은 와이파이와 상관없이 진행.
     */
    private fun homeBlocks(): Boolean {
        if (!p.atHome) return false
        val justParked = pendingAction == "lock" && p.lastLockAt < p.parkedAt && System.currentTimeMillis() - p.parkedAt < 40 * 60_000L
        return !justParked
    }

    private val processRunnable = Runnable { process() }

    private fun isControl() = pendingAction == "lock" || pendingAction == "unlock" || pendingAction == "trunk"

    private fun actionName() = when (pendingAction) {
        "lock" -> "잠금"; "unlock" -> "열기"; "trunk" -> "트렁크 열기/닫기"; "learn" -> "학습"; else -> pendingAction
    }

    /** 덮개 창(오동작 방지 필터 등)이 있어도 기아 앱 창을 직접 찾음 */
    private fun kiaRoot(): AccessibilityNodeInfo? {
        rootInActiveWindow?.let { if (it.packageName == KIA) return it }
        try {
            for (w in windows) {
                val r = w.root ?: continue
                if (r.packageName == KIA) return r
            }
        } catch (_: Exception) {}
        return null
    }

    /**
     * ★ 실측(캡처): 디지털키가 저절로 안 붙으면 홈에 '디지털 키 연결하기 >' 버튼이 뜨고 눌러야 연결됨.
     * → 보이면 자동으로 누름 (8초 간격, 최대 3번)
     */
    private var dkTaps = 0
    private var dkTapAt = 0L
    private fun tryConnectDk(root: AccessibilityNodeInfo) {
        val maxTaps = if (pendingAction == "unlock" && approachMode) p.retryMax else 3
        if (dkTaps >= maxTaps || System.currentTimeMillis() - dkTapAt < 8000) return
        val btn = findExact(root, setOf("디지털키연결하기"), visibleOnly = true) ?: return
        dkTaps++; dkTapAt = System.currentTimeMillis()
        val ok = clickOrTap(btn)
        p.log("'디지털 키 연결하기' 누름 (${if (ok) "성공" else "실패"}, ${dkTaps}번째)")
    }

    /** 진단: 기아 앱이 안 보일 때 지금 화면 상태를 기록 (주머니 속 화면 꺼짐인지, 다른 앱이 덮었는지 등) */
    private fun diagnoseScreen() {
        val pm = getSystemService(PowerManager::class.java)
        val km = getSystemService(KeyguardManager::class.java)
        val pk = try { windows.mapNotNull { it.root?.packageName?.toString() }.distinct().joinToString(", ") } catch (_: Exception) { "?" }
        p.log("진단: 화면 ${if (pm.isInteractive) "켜짐" else "꺼짐"} · 잠금 ${if (km.isKeyguardLocked) "걸림" else "풀림"} · 보이는 앱 [$pk]")
    }

    /**
     * ★ 실측: 주머니 속에서는 화면이 바로 꺼져 기아 앱이 안 보임 → 예전엔 30초 뒤 포기.
     * 이제는 포기하지 않고 '폰 화면이 켜지는 순간'(엘리베이터에서 폰 꺼낼 때 등) 이어서 마무리.
     */
    private var deferred = false
    @Volatile private var prewarmHomePending = false
    @Volatile private var prewarmReturned = false
    private var prewarmAt = 0L
    private fun deferUntilScreen() {
        if (deferred) return
        if (homeBlocks()) { p.log("집 와이파이 연결 중 → 주머니 속 ${actionName()} 미뤄두지 않고 취소 (잠금 풀 때 기아 앱 안 띄움)"); done(); return }
        // ★ 실측(12-11 18:36~19:38): 다가가기 열기가 주머니 속에서 못 끝나자 화면이 켜질 때마다 1시간 동안 되살아남(집에서도) → 요청 5분 뒤엔 포기
        if (pendingAction == "unlock" && approachMode && System.currentTimeMillis() - reqAt > 5 * 60_000L) {
            p.log("열기 요청 후 5분 넘음 → 포기 (주머니 속에서 못 끝냄)"); done(); return
        }
        deferred = true; launchedAt = 0L; actionStart = 0L; ticking = false
        val what = actionName()
        p.log("주머니 속이라 기아 앱이 안 보임 → 폰 화면을 켜면 바로 $what 마무리 (15분간 대기)")
        Notifier.askUnlockPhone(applicationContext, what)
        // 폰 잠금(지문·PIN)은 다른 앱이 풀 수 없음 → '잠금 해제 유지(몸에 지니고 있을 때)' 안내 (하루 1번)
        val now = System.currentTimeMillis()
        if (now - p.lastPocketFailAt > 24 * 3600_000L) Notifier.pocketTip(applicationContext)
        p.lastPocketFailAt = now
        // 다가가서 열기(디지털키 전용)는 오래 기다리면 엉뚱한 때 기아 앱이 튀어나옴 → 3분만 대기
        val waitMin = if (pendingAction == "unlock" && approachMode) 3 else 15
        h.postDelayed({ if (deferred) { p.log("${waitMin}분 지나 $what 대기 종료"); done() } }, waitMin * 60_000L)
    }
    private fun resumeDeferred() {
        if (!deferred || !isControl()) return
        // ★ 사용자 불편(12-12): 폰 잠금을 풀 때마다 기아 앱이 튀어나옴 → 열기·트렁크는 '지금 차 옆'일 때만 이어서, 아니면 취소
        if (pendingAction != "lock") {
            val near = System.currentTimeMillis() - p.lastRssiAt < 30_000 && p.lastRssi >= BleNear.rssiAt(p.remoteMeters.toDouble(), p.bleRef1m)
            if (!near) { p.log("화면 켜짐 — 차 근처가 아니라 미뤄둔 ${actionName()} 취소 (기아 앱 안 띄움)"); done(); return }
        }
        // ★ 12-13: 잠금은 차 바로 옆(약 4m 안)·차 안에서는 이어서 하지 않음 (시동 없이 차 안에 앉아 있을 때 폰을 쓸 때마다 기아 앱이 뜨던 문제)
        if (pendingAction == "lock" && BleNear.nearCarNow(p)) { p.log("화면 켜짐 — 차 바로 옆/차 안이라 미뤄둔 잠금 취소 (기아 앱 안 띄움)"); done(); return }
        deferred = false
        p.log("화면 켜짐 → ${actionName()} 이어서 진행")
        pressed = false; homeTries = 0; backDone = false; remoteSent = false
        try { startActivity(Intent(this, WakeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) { launchKia() }
    }

    private fun process() {
        if (pendingAction.isBlank() || waitingUnlock || deferred) return
        if (pendingAction == "trunk" && pressed) return   // 꾹 누르는 중 — 다른 조작이 끼어들면 누르기가 끊김
        val root = kiaRoot() ?: run {
            // ★ 실측(12-23 19:01:58): 트렁크 도중 기아 앱이 화면에서 사라지면 다시 띄우지 않고 가만히 있었음 → 3초 안 보이면 다시 실행 (최대 2번)
            if (pendingAction == "trunk") {
                val t = System.currentTimeMillis()
                if (trunkLostAt == 0L) trunkLostAt = t
                if (t - trunkLostAt > 3_000 && relaunch < 2) {
                    relaunch++; trunkLostAt = 0L
                    p.log("트렁크: 기아 앱이 안 보여서 다시 실행 ($relaunch/2)")
                    wakeScreen(); launchedAt = t; launchKia(); return
                }
            }
            if (isControl()) {
                if (launchedAt == 0L) launchedAt = System.currentTimeMillis()
                val waited = System.currentTimeMillis() - launchedAt
                if (waited in 5_000..6_500) diagnoseScreen()
                // ★ 실측: 화면이 켜져 있는데 기아 앱이 안 뜨고 30초 뒤 포기(주머니 대기)로 넘어감
                //   → 10초 지나도 안 보이면 두 번까지 다시 실행해 봄
                // ★ 실측(11-26 17:36, 11-27 17:24): 주머니 속에서 화면이 다시 꺼져 기아 앱이 사라질 때 10초씩 기다려 3~4번 반복(40초↑)
                //   → 화면이 꺼진 게 확인되면 2.5초 만에 바로 다시 켜고 실행 (최대 6번)
                val scrOff = !(getSystemService(PowerManager::class.java)?.isInteractive ?: true)
                // ★ 실측(12-16 19:08): 잠금 버튼은 이미 눌렀고 상태 확인만 남았는데, 폰으로 다른 앱(팀즈)을 쓰는 중에 기아 앱을 4번이나 다시 띄워 화면을 뺏음
                //   → 잠금 확인 중엔 다시 띄우기 1번까지만
                val maxRe = if (pendingAction == "unlock" && approachMode) p.retryMax else if (lockVerifying) 1 else 6
                if (waited >= (if (scrOff) 2_500 else 10_000) && relaunch < maxRe && pendingAction != "trunk") {
                    relaunch++
                    p.log("기아 앱이 안 떠서 다시 실행 ($relaunch/$maxRe)${if (scrOff) " — 화면 꺼짐" else ""} — 화면도 다시 켬")
                    wakeScreen()   // ★ 실측(11-25 19:00): 주머니 속에서 화면이 다시 꺼져 기아 앱이 사라짐 → 다시 실행할 때마다 화면 켜기도 다시
                    launchedAt = System.currentTimeMillis()   // ★ 실측(11-25 20:25:39): 같은 초에 (1/2)(2/2)가 연달아 올라감 → 바로 기준 시각 갱신
                    try { startActivity(Intent(this, WakeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    catch (_: Exception) { launchKia() }
                    return
                }
                if (waited > 30_000) {
                    if (pendingAction == "trunk") {
                        p.log("기아 앱 화면이 30초간 안 보임 — 트렁크 중단")
                        Notifier.info(applicationContext, "트렁크 실패 — 폰 화면을 켜고 다시 시도해 주세요")
                        done(); launchedAt = 0L; runUnlockAfterTrunk()
                    } else if (lockVerifying) {
                        if (endUnsureLock("잠금 확인 중 기아 앱이 안 보임")) return
                        // 잠금 버튼은 이미 눌렀음 — 확인만 남았는데 기아 앱이 안 보임 → 더 붙잡지 않고 완료 처리
                        p.log("잠금 확인 중 기아 앱이 안 보임 → 버튼은 눌렀으므로 완료로 처리 (폰을 쓰는 중이면 방해하지 않음)")
                        lockVerifying = false; p.lastLockAt = System.currentTimeMillis(); stopLeaveWatch()
                        Notifier.info(applicationContext, "잠금 했습니다 [디지털키 · 상태 확인 못 함]"); done(); launchedAt = 0L
                    } else deferUntilScreen()
                } else if (waited / 1000 % 10 == 0L) p.log("기아 앱 화면 기다리는 중… (${waited / 1000}초)")
            }
            return
        }
        trunkLostAt = 0L
        val allText = collectText(root)

        // ★ 문이 잠겼는지/열렸는지 기아 앱이 글자로 보여주는지 알아보기 위해, 문·잠금 관련 글자를 기록 (화면이 바뀔 때마다, 한 동작에 최대 4번)
        if (isControl() && hintCount < 4) {
            val hint = allText.map { it.trim() }.filter { s ->
                s.length in 2..40 && (s.contains("잠김") || s.contains("잠금") || s.contains("열림") || s.contains("닫힘") || s.contains("도어") ||
                    s.contains("문 ") || s.contains("트렁크") || s.contains("디지털") || s.contains("원격"))
            }.distinct().take(16).joinToString(" | ")
            if (hint.isNotEmpty() && hint != lastHint) { lastHint = hint; hintCount++; p.log("기아 화면 문·잠금 글자: $hint") }
        }

        // ★ 실측(11-25 19:35 잠금 실패, 20:12 열기 실패): 기아 앱이 "이전에 요청한 원격 서비스가 완료되지 않았습니다. 잠시 후 다시 실행해 주세요." 창을 띄움
        //   → 예전엔 이 창을 못 닫고 재시도만 반복했음. 이제: 창을 닫고, 잠시 기다렸다가 다시 (최대 5번)
        if (isControl() && allText.any { it.replace(" ", "").contains("이전에요청한원격서비스가완료되지") }) {
            handleBusyDialog(root, allText); return
        }

        // ★ 실측(12-02 12:17, 사무실 4층): "차량과의 거리가 멀어 근거리 원격제어가 불가능합니다. 10m 이내…" 안내창이 뜨는데도
        //   앱을 다시 띄우고 '연결하기'를 반복해 점심시간 내내 다른 화면을 가림 → 확인을 눌러 닫고 이번 열기는 중단
        if (isControl() && allText.any { val t = it.replace(" ", ""); t.contains("근거리원격제어가") || t.contains("10m이내의거리") }) {
            findExact(root, setOf("확인"), visibleOnly = true)?.let { clickOrTap(it) }
            if (pendingAction == "unlock" && approachMode) {
                BleNear.strictUntil = System.currentTimeMillis() + 30 * 60_000L
                p.log("기아 앱이 '차량과 거리가 멀어 근거리 제어 불가'라고 안내 → 확인을 눌러 닫고 이번 열기 중단 (30분간 다가옴 기준 강화)")
                done()
            } else p.log("기아 앱 '거리가 멀다' 안내창 → 확인으로 닫음")
            return
        }

        // ★ 사용자 요청(12-16 16:33): 기아 앱이 '충전 서비스를 이용해보세요' 안내 팝업을 띄우면 버튼이 가려져 열기가 40초 넘게 멈췄음 → X(닫기)를 눌러 닫고 계속
        if (isControl() && closePromoPopup(root, allText)) return

        if (pendingAction != "learn" && allText.any { it.contains("USB") && it.contains("디버깅") }) {
            p.log("기아 앱이 USB 디버깅 차단 화면을 띄움 → USB 디버깅을 끄세요"); done(); return
        }

        when (pendingAction) {
            "learn" -> learn(root, allText)
            "lock", "unlock" -> { ensureTicker(); doControl(root, allText) }
            "trunk" -> { ensureTicker(); doTrunk(root, allText) }
        }
    }

    private var promoReq = 0L
    private var promoTries = 0
    private var promoAt = 0L
    private var promoDumped = false

    /**
     * 기아 앱 '충전 서비스를 이용해보세요' 안내 팝업을 닫음. 팝업이 없으면 false.
     * 순서: ① 이름이 '닫기/close/X'인 버튼 ② 팝업 글자 위쪽의 이름 없는 작은 아이콘 버튼(X) ③ 뒤로가기. 한 동작에 최대 4번.
     */
    private fun closePromoPopup(root: AccessibilityNodeInfo, allText: List<String>): Boolean {
        val label = firstNode(root) {
            val t = it.text?.toString()?.replace(" ", "") ?: ""
            it.isVisibleToUser && t.contains("충전서비스") && t.contains("이용해보세요")
        } ?: return false
        val now = System.currentTimeMillis()
        if (promoReq != reqAt) { promoReq = reqAt; promoTries = 0 }
        if (now - promoAt < 1_500L) return true        // 방금 눌렀음 — 사라지길 기다림
        if (promoTries >= 4) return false              // 4번 해도 안 닫히면 포기하고 원래 흐름으로
        promoTries++; promoAt = now
        // 처음 한 번은 화면 구조를 기록 (X 버튼 모양을 나중에 확인하려고)
        if (!promoDumped) { promoDumped = true; val nodes = mutableListOf<String>(); dumpNodes(root, 0, nodes); nodes.take(60).forEach { p.log("[팝업] $it") } }
        val closeNames = setOf("닫기", "close", "Close", "CLOSE", "X", "x", "×", "✕", "✖", "팝업닫기", "창닫기")
        val named = findExact(root, closeNames, visibleOnly = true)
        if (named != null && clickOrTap(named)) { p.log("기아 앱 '충전 서비스' 안내 팝업 → 닫기 버튼 누름 ($promoTries/4)"); return true }
        // 이름 없는 작은 아이콘 버튼: 팝업 글자 위쪽에서 가장 가까운 것
        val lr = Rect(); label.getBoundsInScreen(lr)
        val maxSide = resources.displayMetrics.widthPixels * 0.22f
        var best: AccessibilityNodeInfo? = null; var bestD = Float.MAX_VALUE
        fun scan(n: AccessibilityNodeInfo?) {
            if (n == null) return
            if (n.isVisibleToUser && n.isClickable && (n.text?.toString().isNullOrBlank())) {
                val r = Rect(); n.getBoundsInScreen(r)
                if (r.width() in 1..maxSide.toInt() && r.height() in 1..maxSide.toInt() && r.centerY() <= lr.centerY()) {
                    val d = Math.abs(r.centerY() - lr.top).toFloat() + Math.abs(r.centerX() - lr.centerX()) * 0.3f
                    if (d < bestD) { bestD = d; best = n }
                }
            }
            for (i in 0 until n.childCount) scan(n.getChild(i))
        }
        scan(root)
        val b = best
        if (b != null && clickOrTap(b)) { p.log("기아 앱 '충전 서비스' 안내 팝업 → 위쪽 X 아이콘 누름 ($promoTries/4)"); return true }
        performGlobalAction(GLOBAL_ACTION_BACK)
        p.log("기아 앱 '충전 서비스' 안내 팝업 → X를 못 찾아 뒤로가기 ($promoTries/4)")
        return true
    }

    /** 기아 앱의 '이전 원격 요청이 아직 처리 중' 창: 닫고 기다렸다가 다시. 5번 넘으면 실패 처리 */
    private fun handleBusyDialog(root: AccessibilityNodeInfo, allText: List<String>) {
        val now = System.currentTimeMillis()
        if (now - busyHandledAt < 3_000) return          // 방금 닫는 중
        busyHandledAt = now
        busyCount++
        val act = pendingAction
        if (busyCount > 5) { p.log("기아 원격 요청이 계속 처리 중 — ${actionName()} 포기"); failFinal(act); return }
        // ★ 실측(12-10 06:26): 열기 때 이 창이 뜨면 8초 동안 모든 동작(디지털키 연결 포함)이 멈춰 옆에 가서야 열림
        //   → 열기는 원격이 필요 없으니 창만 닫고 1.5초 뒤 바로 디지털키 연결 계속
        val waitMs = if (act == "unlock") 1_500L else if (busyCount == 1) 8_000L else 12_000L
        p.log("기아: 이전 원격 요청이 아직 처리 중 → 창 닫고 ${waitMs / 1000}초 뒤 다시 ($busyCount/5)")
        // 창 안의 '닫기'만 누름: 화면에 글자가 거의 없을 때만(제어탭의 '창문 닫기' 타일과 헷갈리지 않게)
        val vis = collectVisibleText(root).distinct()
        if (vis.size <= 6) findExact(root, setOf("닫기"), visibleOnly = true)?.let { clickOrTap(it) }
        busyUntil = now + waitMs
        // ★ 실측(11-25 21:18): 기아 앱이 시작하자마자 이 창을 띄움(앱 쪽에 끝나지 않은 원격 요청이 남은 상태) → 열기는 이후 원격을 더 보내지 말고 디지털키만 기다림
        if (act == "unlock") remoteBlockedUntil = now + 25_000L
        if (act == "unlock" && !dkOnly) { dkOnly = true; p.log("열기는 이후 원격을 보내지 않고 디지털키만 사용") }
        actionStart = if (actionStart == 0L) 0L else actionStart + waitMs   // 기다린 시간만큼 전체 제한 시간도 늘림
        pressed = false; verifyStart = 0L
    }

    private fun learn(root: AccessibilityNodeInfo, allText: List<String>) {
        if (learnStart == 0L) {
            learnStart = System.currentTimeMillis(); lastSig = ""; learnDumps = 0
            learnFile("================ 학습 시작 ${java.util.Date()} ================")
            p.log("학습 중… 기아 앱에서 차량 화면까지 이동하세요 (90초간 기록)")
            h.postDelayed({
                if (pendingAction == "learn") {
                    pendingAction = ""; learnStart = 0L
                    p.log("학습 끝 (learn.txt 저장됨)")
                    learnFile("================ 학습 끝 ================")
                }
            }, 90_000)
        }
        val texts = allText.distinct()
        val nodes = mutableListOf<String>(); dumpNodes(root, 0, nodes)
        val sig = texts.take(10).joinToString("¶") + "#" + nodes.joinToString("").hashCode()
        if (sig != lastSig && learnDumps < 25) {
            lastSig = sig; learnDumps++
            learnFile("[구조 ${nodes.size}개]"); nodes.forEach { learnFile(it) }
            p.log("[학습] 화면 구조 ${nodes.size}개 기록 (${learnDumps}/25)")
            learnFile("\n--- 화면 ---")
            learnFile("[글자] " + texts.take(80).joinToString(" | "))
            p.log("[학습] 화면 글자: " + texts.take(40).joinToString(" | "))   // 앱 기록에도 남겨 USB로 바로 읽을 수 있게
            learnFile("[버튼] " + collectClickable(root).distinct().take(50).joinToString(" | "))
        }
    }

    private fun doControl(root: AccessibilityNodeInfo, allText: List<String>) {
        if (pressed) return   // 이미 한 번 눌렀음 — 연타 방지 (완료 처리 대기)
        if (actionStart == 0L) actionStart = System.currentTimeMillis()
        val elapsed = System.currentTimeMillis() - actionStart
        if (System.currentTimeMillis() < busyUntil) return   // 기아 '이전 요청 처리 중' 창을 닫은 뒤 잠시 기다리는 중
        if (lockVerifying) { verifyLockStep(root); return }  // 디지털키로 잠근 뒤 실제로 잠겼는지 확인 중
        // ── 제어탭 버튼을 누른 뒤: 문 상태가 실제로 바뀌는지 확인 (최대 15초, 안 바뀌면 다시 누름 2번까지) ──
        if (verifyStart > 0L) {
            val st = readDoorTile(root)?.first
            if (st == (if (pendingAction == "lock") DoorState.LOCKED else DoorState.UNLOCKED)) { finishVerified(); return }
            if (System.currentTimeMillis() - verifyStart > p.verifyRefreshSec * 1000L && !verifyRefreshed) {
                verifyRefreshed = true; p.log("상태가 아직 안 바뀌어 새로고침(아래로 당김)"); pullToRefresh()
            }
            if (System.currentTimeMillis() - verifyStart > p.verifyTimeoutSec * 1000L) {
                verifyStart = 0L; verifyRefreshed = false
                if (ctrlRetry < 2) { ctrlRetry++; p.log("상태가 안 바뀜 — ${actionName()} 다시 누름 ($ctrlRetry/2)") }
                else { failFinal(pendingAction); return }
            }
            return
        }
        // 원격을 먼저 보낸 열기는 걸어오는 시간을 고려해 오래 기다림
        val limitMs = if (remoteSent) 100_000 else if (dkOnly) 70_000 else if (pendingAction == "lock") 65_000 else 40_000   // 잠금은 25초 뒤 제어탭 확인·원격 잠금 시간까지 포함
        if (arrivalWait && (elapsed > limitMs || elapsed > 55_000)) {   // 디지털키는 붙었는데 도착 거리까지 안 옴 → 실패가 아니라 그냥 열지 않음
            // 건물 안에서 신호만 새어 온 '오감지'로 보고, 30분간은 기준을 8dB 더 엄격하게
            BleNear.strictUntil = System.currentTimeMillis() + 30 * 60_000L
            p.log("도착 타이밍 대기 — 가까이 오지 않아 열지 않음 (오감지로 보고 30분간 다가옴 기준 강화)"); done(); return
        }
        if (elapsed > limitMs) {
            // ★ 실패하기 전에 현재 문 상태부터 확인: 이미 원하는 상태면 실패가 아님 (11-24 17:36은 이미 잠겨 있었던 것으로 보임)
            //   제어탭은 아래로 당겨야 최신이 되므로, 아직 안 당겼으면 당기고 8초 더 기다림
            val nowMs = System.currentTimeMillis()
            readDoorTile(root)?.let { (st, _) ->
                if (refreshedAt == 0L) {
                    refreshedAt = nowMs; p.log("시간 초과 직전 — 제어탭 새로고침 후 상태 확인"); pullToRefresh()
                    actionStart = nowMs - limitMs + 8_000; return
                }
                if (nowMs - refreshedAt >= p.refreshWaitSec * 1000L) {
                    if (pendingAction == "lock" && st == DoorState.LOCKED) { finishAlready("잠겨 있음"); return }
                    if (pendingAction == "unlock" && st == DoorState.UNLOCKED) { finishAlready("열려 있음"); return }
                }
            }
            // ★ 실측(11-24 17:36): 잠금이 '버튼을 못 찾음'으로 조용히 끝나 차가 열린 채 남음
            //   → 그때 화면 글자를 기록(원인 분석), 기아 앱을 새로 띄워 2번까지 다시 시도, 끝내 실패하면 알림
            val vis = collectVisibleText(root).distinct().take(25).joinToString(" | ")
            p.log("시간 초과 — ${actionName()} (버튼을 못 찾음) · 화면: $vis")
            val act = pendingAction
            if (ctrlRetry < 2) {
                ctrlRetry++
                p.log("${actionName()} 다시 시도 ($ctrlRetry/2) — 기아 앱을 새로 띄움")
                val keepDk = dkOnly
                kick()
                dkOnly = keepDk
                return
            }
            done()
            if (act == "lock") { p.log("⚠ 잠금 실패 — 알림으로 알림"); Notifier.lockFailed(applicationContext) }
            else if (act == "unlock") Notifier.info(applicationContext, "열기에 실패했어요 — 직접 확인해 주세요")
            return
        }

        val wantLock = pendingAction == "lock"
        val norm = allText.map { it.replace(" ", "") }
        val dkConnected = norm.any { it.contains("디지털키연결됨") }

        // ── 제어탭의 '문' 타일이 보이면 문 상태를 읽어서 판단 ──
        //   ★ 실측(11-24 17:36): 차가 이미 잠겨 있으면 제어탭엔 '잠금 해제'만 보여 '잠금' 버튼을 못 찾고 실패로 끝났음
        val door = readDoorTile(root)
        if (door != null) {
            val (st, btn) = door
            val nowMs = System.currentTimeMillis()
            // ★ 제어탭은 '아래로 당겨야' 새로고침됨 → 처음 보이면 먼저 당겨서 최신 상태로 (오래된 값에 속지 않기)
            //   ★ 실측(12-09 07:33·20:03): 열기 때 새로고침을 하면 곧바로 "이전 원격 요청이 완료되지 않았습니다" 창이 떠서 8초 넘게 지연
            //     → 열기는 문 상태를 안 보고 바로 홈으로 가서 디지털키부터 연결 (이미 열려 있어도 무해)
            if (!wantLock) { goHome(root); return }
            if (refreshedAt == 0L) {
                refreshedAt = nowMs; doorSeen = null
                p.log("제어탭 새로고침 (아래로 당김) — 최신 문 상태 확인")
                pullToRefresh()
                return
            }
            if (st != doorSeen) { doorSeen = st; doorSeenAt = nowMs; p.log("문 상태(제어탭): ${if (st == DoorState.LOCKED) "잠김" else "열림"}") }
            // 당긴 뒤 설정한 시간이 지났고, 같은 상태가 설정한 시간 이상 보일 때만 '이미 됐음'으로 판단
            val trusted = nowMs - doorSeenAt >= p.doorStableSec * 1000L && nowMs - refreshedAt >= p.refreshWaitSec * 1000L
            if (wantLock && st == DoorState.LOCKED) { if (trusted) finishAlready("잠겨 있음"); return }
            if (!wantLock && st == DoorState.UNLOCKED) { if (trusted) finishAlready("열려 있음"); return }
            //   ★ 실측(11-25 19:35): 제어탭 원격 버튼을 먼저 눌렀다가 "이전 원격 요청 처리 중" 창에 막혀 잠금 실패 (그때 디지털키는 아직 연결돼 있었음)
            //   → 홈 탭의 디지털키 버튼을 먼저 쓰고, 25초 안에 안 되면 그때 제어탭 원격 버튼을 마지막 수단으로
            if (wantLock && !dkOnly && elapsed > 25_000) {   // 열려 있고 잠가야 함 + 원격 허용 → (홈 방법이 안 될 때) 제어탭 버튼을 누르고 상태 확인
                if (clickOrTap(btn)) { verifyStart = System.currentTimeMillis(); verifyRefreshed = false; p.log("잠금 버튼 누름 (제어탭, 원격) — 상태 확인 중") }
                return
            }
            goHome(root); return    // 디지털키로 열기·디지털키 전용 잠금은 홈 탭에서
        }

        // ★ 기아 앱은 '마지막에 보던 화면'(예: 제어 > EV 충전)으로 열림 → 잠금 버튼과 디지털키는 '홈' 탭에만 있음
        val onHome = findExact(root, setOf("잠금해제", "잠금", "디지털키", "디지털키연결됨", "디지털키연결하기"), visibleOnly = true) != null
        if (!onHome) { goHome(root); return }

        // 이미 원하는 동작이 요청되어 있으면 끝
        if (wantLock && norm.any { it.contains("잠금을요청") }) { p.log("잠금 요청 확인됨"); done(); return }

        // ── 열기: ① 원격으로 먼저 열기 요청(느리니까 미리) → ② 디지털키가 붙으면 한 번 더 '잠금 해제' ──
        if (!wantLock) {
            if (!dkConnected && dkOnly) {
                // 자동 열기(디지털키 전용): 원격은 보내지 않고 디지털키가 붙을 때까지만 기다림
                if (elapsed / 1000 % 5 == 0L) p.log("디지털키 연결 대기중… (${elapsed / 1000}초, 원격 안 보냄)")
                tryConnectDk(root)
                if (elapsed >= 60_000) {
                    p.log("디지털키 연결 안 됨 — 차가 아직 멀어서 열지 않음 (자동 열기는 디지털키로만)")
                    done()
                }
                return
            }
            if (!dkConnected) {
                if (!remoteSent) {
                    val n = findExact(root, setOf("잠금해제"), visibleOnly = true)
                    if (n != null && clickOrTap(n)) {
                        remoteSent = true
                        p.log("① 원격 열기 먼저 보냄 → 디지털키 연결되면 한 번 더 누름")
                    }
                } else if (elapsed / 1000 % 5 == 0L) p.log("디지털키 연결 대기중… (${elapsed / 1000}초)")
                tryConnectDk(root)
                // ★ 원격 열기는 30초 안 만지면 차가 다시 잠금 → 디지털키가 붙을 때까지 최대 90초 기다렸다 한 번 더 열기
                if (elapsed >= (if (remoteSent) 90_000 else 30_000)) {
                    p.log(if (remoteSent) "디지털키 연결 안 됨 — 원격 열기만 보냄" else "열기 버튼을 못 찾음")
                    if (remoteSent) Notifier.info(applicationContext, "열기 요청 보냄 [원격]")
                    done()
                }
                return
            }
            // ⏱ 도착 타이밍: 디지털키가 붙어도(보통 10~30m) 열기는 '열기 누르는 거리'까지 기다림
            //   → 도착 몇 초 전에 탁 열림. 차도 오래 열려 있지 않음(30초 뒤 저절로 다시 잠기는 일도 줄어듦)
            if (dkOnly && approachMode && p.timingOn) {
                // ★ 실측(11-30 12:20/12:32 사무실 4층): 신호 값이 없으면 '가깝다'로 보고 열어버렸음 → 값이 없으면 '아직 멀다'로 취급
                val nowMs2 = System.currentTimeMillis()
                // 최근 4초 중간값(반응 빠르게) → 없으면 8초 → 없으면 마지막 값
                val smNow = BleNear.smooth(4_000) ?: BleNear.smooth(8_000) ?: (if (nowMs2 - p.lastRssiAt < 15_000) p.lastRssi else null)
                if (smNow == null || smNow < BleNear.rssiAt(p.pressMeters.toDouble(), p.bleRef1m)) {
                    arrivalWait = true
                    if (!arrivalWaitLogged) { arrivalWaitLogged = true; p.log("디지털키 연결됨 — 도착 타이밍 대기 (약 ${p.pressMeters}m 안에서 열기, 지금 ${if (smNow == null) "신호 없음" else BleNear.dist(p, smNow)})") }
                    return
                }
            }
            arrivalWait = false
            // 디지털키 연결됨 → 디지털키로 '잠금 해제'
            val n = findExact(root, setOf("잠금해제"), visibleOnly = true) ?: run {
                if (swipedBack < 3 && norm.any { it == "HOLD" || it.contains("열기/닫기") || it == "끄기" }) {
                    swipedBack++; p.log("버튼줄 2페이지 → 1페이지로 넘김"); swipeRow(root)
                }
                return
            }
            val ok = clickOrTap(n)
            if (ok) { pressed = true; p.lastDkUnlockAt = System.currentTimeMillis(); BleNear.onDkPress(p) }   // 도착 단계에서 원격 보조 여부 판단용
            p.log("② 디지털키로 열기 누름 (${if (ok) "성공" else "실패"})${if (remoteSent) " — 원격도 이미 보냄" else ""}")
            val run = runId
            if (ok) h.postDelayed({
                if (run == runId && pendingAction == "unlock") { p.log("열기 완료"); Notifier.info(applicationContext, "문을 열었습니다 [디지털키]"); done() }
            }, 2500)
            return
        }

        // 자동 잠금(디지털키 전용 설정): 디지털키가 붙을 때만 잠금
        if (wantLock && dkOnly && !dkConnected) {
            tryConnectDk(root)
            if (elapsed >= 40_000) { p.log("디지털키 연결 안 됨 — 원격 잠금 꺼짐 설정이라 잠그지 않음"); Notifier.info(applicationContext, "디지털키가 연결 안 돼 잠그지 못했어요"); done() }
            return
        }
        val node = if (wantLock) findExact(root, setOf("잠금"), visibleOnly = true)
                   else findExact(root, setOf("잠금해제"), visibleOnly = true)
        if (node == null) {
            // 디지털키 버튼줄이 2페이지(경적/트렁크)에 있으면 1페이지로 되돌림
            if (swipedBack < 3 && norm.any { it == "HOLD" || it.contains("열기/닫기") || it == "끄기" }) {
                swipedBack++
                p.log("버튼줄 2페이지 → 1페이지로 넘김")
                swipeRow(root)
            }
            // ★ 실측(12-05 11:44): 디지털키가 안 붙었고 홈의 원격 버튼이 낡은 값('잠금 해제'만 보임)이라 '잠금'을 못 찾아 3번 시도 끝에 잠금 실패(차는 열린 채 1시간 이상)
            //   → ① 디지털키 연결을 계속 시도 ② 25초 지나도 안 되면 제어탭으로 가서 최신 문 상태를 읽고 원격으로 잠금
            if (wantLock && !dkConnected) {
                tryConnectDk(root)
                if (!dkOnly && elapsed > 25_000) {
                    val tab = findExact(root, setOf("제어"), visibleOnly = true)
                    val nowT = System.currentTimeMillis()
                    if (tab != null && nowT - lvTabAt > 3_000) { lvTabAt = nowT; clickOrTap(tab); p.log("홈에 '잠금' 버튼이 없음(낡은 상태) → 제어탭에서 문 상태 확인·원격 잠금") }
                }
            }
            return
        }
        val ok = clickOrTap(node)
        if (ok) pressed = true
        val via = when { wantLock -> if (dkConnected) "디지털키" else "원격"; dkConnected -> "디지털키"; else -> "원격(디지털키 연결 안 됨)" }
        p.log("${actionName()} 버튼 누름 (${if (ok) "성공" else "실패"}) [$via]")
        val run = runId
        if (ok) h.postDelayed({
            if (run == runId && pendingAction == (if (wantLock) "lock" else "unlock")) {
                // ★ 실측(12-02 19:35): 디지털키 잠금 버튼을 누르고 2초 뒤 '완료'로 끝냈는데 차는 실제로 안 잠겨 있었음
                //   → 제어탭에서 문 상태를 읽어 확인, 안 잠겼으면 다시 잠금 (최대 3번)
                if (wantLock && dkConnected && p.doorCheck && p.lockVerify && lockPressTries < 3) { startLockVerify(); return@postDelayed }
                if (wantLock) { p.lastLockAt = System.currentTimeMillis(); stopLeaveWatch() }
                p.log("${actionName()} 완료"); Notifier.info(applicationContext, "${actionName()} 했습니다 [$via]"); done()
            }
        }, 2500)
    }

    private fun startLockVerify() {
        lockPressTries++
        lockVerifying = true; lvStart = System.currentTimeMillis(); lvTabAt = 0L
        refreshedAt = 0L; doorSeen = null; verifyStart = 0L
        pressed = false
        p.log("잠금 확인 시작 — 제어탭에서 실제로 잠겼는지 봄 ($lockPressTries/3)")
        process()
    }

    /** 디지털키 잠금 뒤: 제어탭 '문' 타일을 아래로 당겨 새로고침한 뒤 읽음 → 잠김이면 완료, 열림이면 다시 잠금 */
    private fun verifyLockStep(root: AccessibilityNodeInfo) {
        val now = System.currentTimeMillis()
        val door = readDoorTile(root)
        if (door == null) {
            // 제어탭이 아님 → '제어' 탭으로 이동
            val tab = findExact(root, setOf("제어"), visibleOnly = true)
            if (tab != null && now - lvTabAt > 2_000) { lvTabAt = now; clickOrTap(tab); p.log("잠금 확인: 제어탭으로 이동") }
            if (now - lvStart > 20_000) {
                if (endUnsureLock("잠금 확인: 문 상태를 더 읽지 못함")) return
                p.log("잠금 확인: 문 상태를 읽지 못함 → 버튼은 눌렀으므로 완료로 처리")
                lockVerifying = false
                p.lastLockAt = now; stopLeaveWatch()
                Notifier.info(applicationContext, "잠금 했습니다 [디지털키 · 상태 확인 못 함]"); done()
            }
            return
        }
        val st = door.first
        if (refreshedAt == 0L) { refreshedAt = now; doorSeen = null; p.log("잠금 확인: 제어탭 새로고침"); pullToRefresh(); return }
        if (st != doorSeen) { doorSeen = st; doorSeenAt = now; p.log("잠금 확인: 문 상태 ${if (st == DoorState.LOCKED) "잠김" else "열림"}") }
        val refreshAged = now - refreshedAt >= 1_500L
        // ★ 누르기 전엔 '열림'이었으므로, 새로고침 뒤 '잠김'이 한 번이라도 보이면 잠긴 것 (걸음 중 화면이 깜빡여도 바로 인정)
        if (st == DoorState.LOCKED && refreshAged) {
            lockVerifying = false
            findExact(root, setOf("홈"), visibleOnly = true)?.let { clickOrTap(it) }   // 다음에 앱이 홈에서 열리도록
            finishVerified(); return
        }
        // ★ 실측(12-03 16:42): 디지털키 명령도 기아 서버에 '요청'으로 잡혀 10~20초간 '이전 요청 처리 중'이고 제어탭 상태도 늦게 바뀜
        //   → 누른 뒤 20초 안에는 '열림'이어도 다시 누르지 않고 기다리며 7초마다 새로고침 (연달아 눌러 3번 잠그던 문제)
        if (st == DoorState.UNLOCKED) {
            if (refreshAged) lvOpenSeen = true
            if (now - lvStart < 20_000L) {
                if (now - refreshedAt > 7_000L) { refreshedAt = now; doorSeen = null; p.log("잠금 확인: 아직 열림 표시 — 서버 반영을 기다리며 새로고침"); pullToRefresh() }
                return
            }
            if (now - doorSeenAt >= p.doorStableSec * 1000L && refreshAged) {
                lockVerifying = false
                // ★ 12-16 19:08: 차 바로 옆(주차장·실내 포함)으로 돌아와 있으면 문을 열어둔 걸 수 있음 → 다시 잠그며 새로고침을 반복하지 않고 끝냄
                if (BleNear.nearCarNow(p)) {
                    p.log("잠금 확인: 아직 열림이지만 차 바로 옆(${p.carNearM}m 안)이라 다시 잠그지 않고 끝냄")
                    stopLeaveWatch(); done(); return
                }
                if (lockPressTries >= 3) {
                    p.log("⚠ 잠금 확인: 3번 눌렀는데도 열려 있음 → 실패"); failFinal("lock"); return
                }
                p.log("잠금 확인: 20초 넘게 열려 있음 → 다시 잠금 시도")
                actionStart = now; pressed = false; refreshedAt = 0L; doorSeen = null; swipedBack = 0
                process(); return
            }
            if (now - refreshedAt > 7_000L) { refreshedAt = now; pullToRefresh() }
            return
        }
        if (now - lvStart > 45_000) {
            if (endUnsureLock("잠금 확인: 시간 초과")) return
            p.log("잠금 확인: 시간 초과 → 눌렀으므로 완료로 처리")
            lockVerifying = false; p.lastLockAt = now; stopLeaveWatch(); done()
        }
    }

    /**
     * 트렁크 열기/닫기: 홈 탭 → 디지털키 연결 대기 → 버튼줄 2페이지로 넘김 → 'HOLD 열기/닫기'를 3초간 꾹 누름.
     * (기아 앱에서 이 버튼은 눌린 채로 유지해야 동작 / 디지털키가 연결돼야 보이는 버튼)
     */
    private fun doTrunk(root: AccessibilityNodeInfo, allText: List<String>) {
        if (pressed) return
        if (actionStart == 0L) actionStart = System.currentTimeMillis()
        val elapsed = System.currentTimeMillis() - actionStart
        if (elapsed > 45_000) {
            p.log("트렁크: 시간 초과 (디지털키 연결 안 됨 또는 버튼 못 찾음)")
            Notifier.info(applicationContext, "트렁크 실패 — 차 가까이에서 다시 시도해 주세요"); done(); runUnlockAfterTrunk(); return
        }
        val norm = allText.map { it.replace(" ", "") }
        val onHome = findExact(root, setOf("잠금해제", "잠금", "디지털키", "디지털키연결됨", "디지털키연결하기", "열기/닫기"), visibleOnly = true) != null
        if (!onHome) { goHome(root); return }
        if (!norm.any { it.contains("디지털키연결됨") }) {
            if (elapsed / 1000 % 5 == 0L) p.log("트렁크: 디지털키 연결 대기중… (${elapsed / 1000}초)")
            tryConnectDk(root)
            return
        }
        val btn = findExact(root, setOf("열기/닫기"), visibleOnly = true)
        if (btn == null) {
            // 넘기는 중에 또 넘기지 않도록 1초 간격
            val t = System.currentTimeMillis()
            if (swipedBack < 5 && t - swipeAt > 1_000) { swipeAt = t; swipedBack++; p.log("트렁크: 버튼줄 2페이지로 넘김"); swipeRow(root, forward = true) }
            return
        }
        // 버튼(아이콘) 위치를 3초간 꾹 누르기
        val r = Rect(); btn.getBoundsInScreen(r)
        var target: AccessibilityNodeInfo = btn; var c: AccessibilityNodeInfo? = btn
        val half = resources.displayMetrics.widthPixels / 2
        while (c != null) {
            val cr = Rect(); c.getBoundsInScreen(cr)
            if ((c.isClickable || c.isLongClickable) && cr.width() < half) { target = c; break }
            c = c.parent
        }
        val tr = Rect(); target.getBoundsInScreen(tr)
        val x = tr.exactCenterX(); val y = if (target === btn) r.top - r.height() * 0.8f else tr.exactCenterY()
        val path = Path().apply { moveTo(x, y) }
        pressed = true
        val run = runId; val pressAt = System.currentTimeMillis()
        // ★ 실측: 이전 버전은 '터치 제스처 권한'이 없어서 꾹 누르기가 조용히 실패했음 (capabilities=1)
        //   → 서비스 설정에 canPerformGestures 추가. 결과를 반드시 기록.
        val started = dispatchGesture(
            // ★ 실측: 3.5초면 트렁크가 닫히다가 멈춤 → 6초간 누름
            GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, 6000)).build(),
            object : GestureResultCallback() {
                // ★ 실측(12-23): '7초 뒤 끝내기' 예약 때문에 다 누른 직후의 다음 누름(닫기)이 지워짐 → 누르기가 끝나는 순간 바로 마무리
                override fun onCompleted(g: GestureDescription?) { p.log("트렁크: 6초 꾹 누르기 끝남"); finishTrunk(run, true) }
                override fun onCancelled(g: GestureDescription?) {
                    val held = System.currentTimeMillis() - pressAt
                    p.log("트렁크: 꾹 누르기가 ${held / 1000.0}초 만에 끊김 (화면이 바뀌었거나 다른 터치)")
                    // 거의 못 눌렀으면 다시. 오래 눌렀다면 트렁크가 이미 움직였을 수 있어 자동으로 또 누르지 않음(반대로 움직일 수 있음)
                    if (run == runId && pendingAction == "trunk" && held < 1_000 && trunkRetry < 2) {
                        trunkRetry++; p.log("트렁크: 다시 누르기 ($trunkRetry/2)")
                        h.postDelayed({ if (run == runId && pendingAction == "trunk") { pressed = false; process() } }, 700)
                    } else finishTrunk(run, false)
                }
            }, null
        )
        p.log("트렁크: '열기/닫기' 6초 꾹 누름 시작 (${if (started) "성공" else "실패 — 터치 권한 없음"})")
        if (started) { toast("트렁크 버튼을 누르는 중… 6초간 화면을 만지지 마세요"); return }
        // 보조: 길게 누르기 동작
        var lc: AccessibilityNodeInfo? = btn; var ok = false
        while (lc != null && !ok) { if (lc.isLongClickable) ok = lc.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK); lc = lc.parent }
        p.log("트렁크: 길게 누르기 대체 ${if (ok) "성공" else "실패"}")
        finishTrunk(run, false)
    }

    private fun toast(t: String) { try { android.widget.Toast.makeText(applicationContext, t, android.widget.Toast.LENGTH_LONG).show() } catch (_: Exception) {} }

    /** 트렁크 진행 중에 또 눌렀을 때. true = 진행 중인 동작을 그대로 이어감 */
    private fun trunkRepeat(): Boolean {
        if (pendingAction != "trunk" || waitingUnlock || deferred) return false
        if (pressed) {
            p.log("트렁크: 이미 누르는 중 — 이번 누름은 무시")
            toast("트렁크가 움직이는 중이에요. 멈춘 뒤 다시 누르세요"); return true
        }
        p.log("트렁크: 준비 중에 또 누름 → 처음부터 다시 하지 않고 이어서 진행")
        toast("트렁크 준비 중이에요. 잠시만 기다려 주세요")
        if (kiaRoot() == null) { trunkLostAt = 0L; launchedAt = System.currentTimeMillis(); launchKia() } else nudge()
        return true
    }

    private fun finishTrunk(run: Int, full: Boolean) {
        if (run != runId || pendingAction != "trunk") return
        Notifier.trunkDone(applicationContext, full)
        done()
        runUnlockAfterTrunk()
        // ★ 트렁크만 쓰고 타지 않고 떠나도 잠기도록: 45초 뒤에도 안 탔으면 '멀어지면 잠금' 감시 시작
        h.postDelayed({
            if (!p.inCar) {
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
                    val s = Steps.current(applicationContext); if (s != null) p.stepsAtPark = s
                    h.post { startLeaveWatch() }
                }
            }
        }, 45_000L)
    }

    /** 트렁크 때문에 미뤄둔 자동 열기 이어서 (그 사이 탔거나 다른 동작을 눌렀으면 안 함) */
    private fun runUnlockAfterTrunk() {
        if (!unlockAfterTrunk) return
        unlockAfterTrunk = false
        val dk = unlockAfterDkOnly
        h.postDelayed({
            if (pendingAction.isBlank() && !p.inCar && !p.braked) { dkOnly = dk; approachMode = false; p.log("트렁크 끝남 → 미뤄둔 열기 진행"); Jobs.unlockNow(applicationContext) }
        }, 1_500L)
    }

    /**
     * 홈 탭으로 이동. ★ 실측: 기아 앱이 뜨는 중(스플래시)에 뒤로가기를 4번 눌러버림
     * → 앱이 뜬 뒤 2.5초는 기다리고, '홈' 탭을 누르는 게 우선, 뒤로가기는 6초 지나서 딱 1번만
     */
    private var backDone = false
    private var diagDone = false
    private fun goHome(root: AccessibilityNodeInfo) {
        val since = System.currentTimeMillis() - (if (launchedAt > 0) launchedAt else actionStart)
        if (since < 900) return   // ★ 더 빨리(12-13): 기아 앱이 뜬 뒤 홈 탭을 누르기까지 기다리던 2.5초 → 1.2초
        if (!diagDone) {
            diagDone = true
            val vis = collectVisibleText(root).distinct().take(15).joinToString(" | ")
            p.log("진단: 홈이 아님 — 보이는 글자: $vis")
        }
        // 기아 앱 공지/광고 팝업이 홈을 가리는 경우 닫기 (트렁크·충전구 '닫기'와 헷갈리지 않게 문구로만)
        val popup = findExact(root, setOf("오늘하루보지않기", "다시보지않기", "오늘그만보기", "오늘하루그만보기", "다음에"), visibleOnly = true)
        if (popup != null) {
            // ★ 실측(12-19 12:39~12:41): '원격 공조 중에 스마트 키 없이…' 창에서 '다시 보지 않기'만 100초 동안 반복해 눌러 열기 실패
            //   (체크만 되고 창은 안 닫힘) → 한 번 누른 뒤에도 남아 있으면 '확인/닫기', 그래도 남으면 뒤로가기
            val t = System.currentTimeMillis()
            if (t - popupAt < 1_200 || popupTries >= 8) return
            popupAt = t; popupTries++
            val okBtn = findExact(root, setOf("확인"), visibleOnly = true)
                ?: if (collectVisibleText(root).distinct().size <= 8) findExact(root, setOf("닫기"), visibleOnly = true) else null
            when {
                popupTries == 1 -> { p.log("기아 앱 팝업 닫기"); clickOrTap(popup) }
                okBtn != null && popupTries <= 4 -> { p.log("기아 앱 팝업이 남아 있음 → 확인/닫기 누름 ($popupTries)"); clickOrTap(okBtn) }
                else -> { p.log("기아 앱 팝업이 남아 있음 → 뒤로가기 ($popupTries)"); performGlobalAction(GLOBAL_ACTION_BACK) }
            }
            return
        }
        if (homeTries >= 6) return
        val home = findExact(root, setOf("홈"), visibleOnly = true)
        if (home != null) {
            val t = System.currentTimeMillis()
            if (t - homeTapAt < 1_000) return   // 화면이 바뀌는 중에 연달아 눌러 6번을 다 써버리지 않게
            homeTapAt = t
            homeTries++
            p.log("기아 앱이 다른 화면에 있음 → '홈' 탭으로 이동")
            clickOrTap(home)
        } else if (since > 4000) {
            // ★ 실측(11-27 17:21~26): 기아 앱이 지도 '맛집 검색 → 장소 상세'에 남아 있어 뒤로가기 1번으로 못 나와 잠금이 4번 시간 초과
            //   → 홈 탭이 보일 때까지 2.5초 간격으로 최대 6번. 로딩 중이거나 글자가 거의 없는 화면(로딩)에서는 누르지 않음(앱이 꺼질 수 있음)
            val vis = collectVisibleText(root).distinct()
            val loading = vis.size < 3 || vis.any { it.contains("로딩") }
            val nowMs = System.currentTimeMillis()
            if (!loading && backCount < 6 && nowMs - backAt > 2_500) {
                backCount++; backAt = nowMs
                p.log("홈 탭이 안 보임 → 뒤로가기 ($backCount/6)")
                performGlobalAction(GLOBAL_ACTION_BACK)
            }
        }
    }

    /**
     * 하차 후 '멀어짐' 실시간 감시: 4초마다 걸음 수 확인 → 기준 걸음 넘는 순간 바로 잠금.
     * (예전: 무조건 2분 기다린 뒤 확인 → 늦게 잠김)
     */
    private var leaveWatching = false
    @Volatile private var testNoDist = false
    fun startLeaveWatch() {
        if (leaveWatching) return
        if (!p.masterOn || !p.autoLock) return
        if (p.lockBraked) { p.log("자동 동작 잠시 멈춤 중 — 멀어짐 감시 생략"); return }
        // ★ 실측: 이미 잠근 뒤 디지털키 모듈이 끊기면서 감시가 또 시작 → 1시간 뒤 차로 '다가가는' 걸음을
        //   '멀어짐'으로 보고 잠가버림. 최근 15분 안에 잠갔으면 시작하지 않음.
        // (그 뒤 다시 열었다면 — 잠깐 나갔다 돌아온 경우 — 잠금 감시를 해야 함)
        if (System.currentTimeMillis() - p.lastLockAt < 15 * 60_000 && p.lastLockAt > maxOf(p.lastUnlockAt, p.lastDkUnlockAt)) { p.log("이미 잠금 완료 — 멀어짐 감시 생략"); return }
        leaveWatching = true
        val startAt = System.currentTimeMillis()
        p.log("하차 감지 → 걸어서 ${p.lockMeters}m 이상 멀어지면 바로 잠금 (실시간 감시)")
        // ★ 거리 확인을 위해 차 신호 검색을 바로 켬 (걸음 수만으로 잠그면 트렁크 쪽을 돌 때도 잠김)
        BleNear.start(applicationContext, quiet = true, forLock = true)
        var lastWaitLog = 0L
        val loop = object : Runnable {
            override fun run() {
                val self = this
                if (!leaveWatching) return
                if (p.inCar) { p.log("다시 탑승 → 잠금 감시 중단"); leaveWatching = false; return }
                // 10분 안에 안 떠났으면 감시 종료 (오래 남아 있다가 나중에 '다가오는 걸음'을 오인하는 것 방지)
                if (System.currentTimeMillis() - startAt > p.leaveWatchMin * 60_000L) { p.log("${p.leaveWatchMin}분간 안 멀어짐 → 멀어짐 감시 종료 (예비 잠금이 이어서 확인)"); leaveWatching = false; return }
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
                    val now = Steps.current(applicationContext)
                    val walked = if (now != null && p.stepsAtPark >= 0) now - p.stepsAtPark else 0f
                    h.post {
                        if (!leaveWatching) return@post
                        // ★ 실측: 실내에서 조금씩 움직인 걸음이 10분 동안 쌓여 '멀어짐'으로 잠김
                        //   → 누적 걸음 + '지금 걷는 중'(최근 30초에 6걸음 이상)일 때만
                        val recent = PowerSaver.stepsInLast(30_000)
                        val walkingNow = recent < 0 || recent >= minOf(p.walkSteps, p.stepThreshold)
                        if (walked >= p.stepThreshold && walkingNow) {
                            // ★ 트렁크를 쓰는 중이면 잠그지 않고 계속 기다림
                            val nowMs = System.currentTimeMillis()
                            if (nowMs < p.lockHoldUntil) {
                                if (nowMs - lastWaitLog > 60_000) { lastWaitLog = nowMs; p.log("트렁크 사용 중 — 자동 잠금 보류") }
                                h.postDelayed(self, 4000); return@post
                            }
                            // ★ 걸음 수만으로는 차 주변을 돌아도 '멀어짐'이 됨 → 신호 세기로 정말 멀어졌는지 확인
                            val (far, why) = if (testNoDist) true to "테스트" else BleNear.farForLock(p)
                            if (!far) {
                                if (nowMs - lastWaitLog > 30_000) { lastWaitLog = nowMs; p.log("${walked.toInt()}걸음 걸었지만 아직 차 가까이 ($why) → ${p.lockMeters}m 이상 멀어질 때까지 기다림") }
                                h.postDelayed(self, 4000); return@post
                            }
                            testNoDist = false
                            leaveWatching = false
                            if (p.noteAutoAndCheckBrake()) {
                                // ★ 실측(12-23 21:02): 정상적으로 타고 내렸는데 안전장치가 걸려 하차 잠금까지 막힘(차가 열린 채 남음)
                                //   → 열어 둔 뒤 떠나는 '마지막 잠금'은 막지 않고, 자동 열기만 쉼
                                val must = p.needsLock
                                p.log("⚠ 30분 안에 자동 동작이 너무 많음 → ${p.brakeMin}분간 자동 열기 멈춤 (오작동 방지)" + if (must) " · 열린 차라서 이번 잠금은 진행" else "")
                                Notifier.info(applicationContext, "자동 동작이 반복돼서 ${p.brakeMin}분간 자동 열기를 쉬어요")
                                if (!must) return@post
                            }
                            p.log("${walked.toInt()}걸음 · 거리 확인 완료 → 바로 잠금")
                            Jobs.cancelLock(applicationContext)          // 예비 예약 취소
                            p.lastLeftAt = System.currentTimeMillis()
                            dkOnly = !p.leaveRemote
                            request("lock", pin)
                            h.postDelayed({ BleNear.start(applicationContext) }, 3000)
                        } else h.postDelayed(self, 4000)
                    }
                }
            }
        }
        h.postDelayed(loop, 3000)
    }

    /**
     * ★ 사용자 요청(12-11): 기아 앱·키로 직접 열었거나 트렁크를 수동으로 열고 그냥 떠나도 잠기게.
     * 차 바로 옆(약 6m 안)에 있다가 → 걸어서 잠금 거리 밖으로 멀어지면 잠금 (이미 잠겨 있으면 기아 앱이 '잠겨 있음'으로 끝냄)
     */
    private var nearSeenAt = 0L
    fun checkWalkAway(sm: Int) {
        if (!p.masterOn || !p.autoLock || p.inCar || p.lockBraked) return
        val now = System.currentTimeMillis()
        // 방금 잠근 직후(1분)의 '차 옆' 신호는 멀어지는 중이라 무시 — 그 뒤 다시 다가와 머문 경우만 인정
        if (sm >= BleNear.rssiAt(6.0, p.bleRef1m)) { if (now - p.lastLockAt > 60_000L) nearSeenAt = now; return }
        if (nearSeenAt == 0L) return
        if (now - nearSeenAt > 15 * 60_000L) { nearSeenAt = 0L; return }
        if (now - nearSeenAt < 20_000L) return
        if (p.lastLockAt >= nearSeenAt) { nearSeenAt = 0L; return }
        if (leaveWatching || pendingAction.isNotBlank() || now < p.lockHoldUntil) return
        if (Schedule.blocked(p, Schedule.LOCK)) return
        if (!BleNear.farForLock(p).first) return
        val recent = PowerSaver.stepsInLast(30_000)
        if (recent in 0 until minOf(p.walkSteps, p.stepThreshold)) return
        nearSeenAt = 0L
        p.log("차 가까이 있다가 걸어서 멀어짐 (${BleNear.dist(p, sm)}) — 직접 열었을 수도 있어서 잠금 확인")
        dkOnly = !p.leaveRemote
        request("lock", pin)
    }
    fun stopLeaveWatch() { leaveWatching = false }

    /** 알림의 '닫기': 지금 하던 자동 동작(대기 중 포함) 취소 + 기아 앱이 떠 있으면 홈으로 */
    fun userStop(why: String) {
        val had = pendingAction.isNotBlank()
        if (had) { p.log("$why → ${actionName()} 취소"); h.removeCallbacks(controlTick); done() }
        stopLeaveWatch()
        if (kiaRoot() != null) performGlobalAction(GLOBAL_ACTION_HOME)
    }

    /** ★ 실측(11-25 20:27 탑승 → 20:29 대기 중이던 '열기'가 되살아나 주행 중 실행됨) → 탑승하면 대기 중이던 자동 잠금/열기는 취소 */
    fun cancelPending(why: String) {
        if (pendingAction == "lock" || pendingAction == "unlock") {
            p.log("${why} → 대기 중이던 ${actionName()} 취소")
            h.removeCallbacks(controlTick); done()
        }
    }

    /** 테스트: 이미 기준 걸음만큼 걸은 것처럼 만들어 '멀어지면 바로 잠금' 동작 확인 */
    fun testLeaveWatch() {
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
            val now = Steps.current(applicationContext) ?: run { p.log("테스트 실패: 걸음 센서 응답 없음"); return@launch }
            p.stepsAtPark = now - p.stepThreshold
            testNoDist = true   // 테스트는 거리 확인 건너뜀
            p.log("── 멀어짐 잠금 테스트 (가상으로 ${p.stepThreshold}걸음 걸은 상태) ──")
            h.post { startLeaveWatch() }
        }
    }

    /** 자가 진단: 터치(꾹 누르기) 권한, 걸음 센서, 차 안 여부를 실제로 확인해 기록 */
    fun selfTest() {
        p.log("── 자가 진단 시작 ──")
        p.log("차 안/주행 중 표시: ${if (p.inCar) "예" else "아니오"}")
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
            val s = Steps.current(applicationContext)
            p.log("걸음 센서: ${s?.let { "정상 (누적 ${it.toInt()}걸음)" } ?: "응답 없음"}")
        }
        val w = resources.displayMetrics.widthPixels.toFloat()
        val path = Path().apply { moveTo(w * 0.5f, resources.displayMetrics.heightPixels * 0.06f) }
        val t0 = System.currentTimeMillis()
        val started = dispatchGesture(
            GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, 6000)).build(),
            object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) {
                    p.log("꾹 누르기 테스트: 통과 (${System.currentTimeMillis() - t0}ms 동안 누름)")
                }
                override fun onCancelled(g: GestureDescription?) { p.log("꾹 누르기 테스트: 중간에 끊김") }
            }, null
        )
        p.log("터치 제스처 권한: ${if (started) "있음" else "없음 ✕ (트렁크 불가)"}")
    }

    /** 공백 무시하고 글자가 정확히 일치하는 노드만 ('열기/닫기' 같은 다른 버튼 방지) */
    private fun findExact(n: AccessibilityNodeInfo?, targets: Set<String>, visibleOnly: Boolean = false): AccessibilityNodeInfo? {
        if (n == null) return null
        val t = (n.text ?: n.contentDescription)?.toString()?.replace(" ", "")?.trim() ?: ""
        if (t in targets && (!visibleOnly || n.isVisibleToUser)) return n
        for (i in 0 until n.childCount) { val r = findExact(n.getChild(i), targets, visibleOnly); if (r != null) return r }
        return null
    }

    /** 디지털키 버튼줄을 넘김: forward=false → 1페이지(잠금), true → 2페이지(트렁크) */
    private fun swipeRow(root: AccessibilityNodeInfo, forward: Boolean = false) {
        val anchor = findExact(root, setOf("켜기", "끄기", "열기/닫기", "잠금", "잠금해제"), visibleOnly = true) ?: return
        var c: AccessibilityNodeInfo? = anchor
        val act = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        while (c != null) {
            if (c.isScrollable && c.performAction(act)) return
            c = c.parent
        }
        val r = Rect(); anchor.getBoundsInScreen(r)
        val y = r.exactCenterY()
        val w = resources.displayMetrics.widthPixels.toFloat()
        val path = if (forward) Path().apply { moveTo(w * 0.85f, y); lineTo(w * 0.15f, y) }
                   else Path().apply { moveTo(w * 0.15f, y); lineTo(w * 0.85f, y) }
        dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, 300)).build(), null, null)
    }

    private fun clickOrTap(node: AccessibilityNodeInfo): Boolean {
        var c: AccessibilityNodeInfo? = node
        while (c != null) {
            if (c.isClickable && c.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            c = c.parent
        }
        val r = Rect(); node.getBoundsInScreen(r)
        if (r.width() <= 0 || r.height() <= 0) return false
        // 글자 바로 위(아이콘)를 탭
        val path = Path().apply { moveTo(r.exactCenterX(), r.top - r.height() * 0.8f) }
        return dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, 60)).build(), null, null)
    }

    // ── 노드 탐색 도우미 ──
    private fun collectVisibleText(n: AccessibilityNodeInfo?, out: MutableList<String> = mutableListOf()): List<String> {
        if (n == null) return out
        if (n.isVisibleToUser) (n.text ?: n.contentDescription)?.toString()?.trim()?.let { if (it.isNotEmpty()) out.add(it) }
        for (i in 0 until n.childCount) collectVisibleText(n.getChild(i), out)
        return out
    }
    private fun collectText(n: AccessibilityNodeInfo?, out: MutableList<String> = mutableListOf()): List<String> {
        if (n == null) return out
        n.text?.toString()?.trim()?.let { if (it.isNotEmpty()) out.add(it) }
        n.contentDescription?.toString()?.trim()?.let { if (it.isNotEmpty()) out.add(it) }
        for (i in 0 until n.childCount) collectText(n.getChild(i), out)
        return out
    }

    private fun collectClickable(n: AccessibilityNodeInfo?, out: MutableList<String> = mutableListOf()): List<String> {
        if (n == null) return out
        if (n.isClickable) (n.text ?: n.contentDescription)?.toString()?.trim()?.let { if (it.isNotEmpty()) out.add(it) }
        for (i in 0 until n.childCount) collectClickable(n.getChild(i), out)
        return out
    }
}
