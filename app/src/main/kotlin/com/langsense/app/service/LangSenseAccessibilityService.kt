package com.langsense.app.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import com.langsense.app.R
import com.langsense.app.overlay.OverlayManager
import com.langsense.app.overlay.QuickMenuItem
import com.langsense.app.ui.ImePickerActivity
import com.langsense.app.ui.MainActivity
import com.langsense.app.ui.SettingsActivity
import com.langsense.app.util.HardwareKeyboardDetector
import com.langsense.app.util.ImeLocaleParser
import com.langsense.app.util.InputStats
import com.langsense.app.util.KeyTriggerDiagnostics
import com.langsense.app.util.Prefs

/**
 * kIkI 접근성 서비스 — 모든 감지의 진입점. (클래스명은 식별자라 LangSenseAccessibilityService 유지)
 *
 * - onAccessibilityEvent: 윈도우 상태 변경(언어 전환) / 텍스트 선택(한영타)
 * - onKeyEvent: 포커스 없는 키 입력 카운트 + 전환 원인 진단(추가 기능 3, 기본 OFF) (절대 소비하지 않음)
 *
 * ### 생존성 원칙
 * 접근성 서비스에서 uncaught exception 이 나면 프로세스가 죽고, 시스템 재바인드에만 의존하게 된다
 * (일부 ROM 은 이때 접근성 토글을 꺼버려 사용자가 수동으로 다시 켜야 한다). 그리고 재초기화
 * ([initialize]) 도중 예외가 나면 `initialized=false` 로 굳어 "살아있지만 완전 무반응"이 된다.
 * 그래서 모든 시스템 콜백과 백그라운드 작업은 [guarded] 로 감싸고(감지 1회를 잃는 편이 훨씬 싸다),
 * 초기화 실패는 잠시 뒤 자동 재시도한다.
 *
 * ### 저사양 원칙
 * 서비스 설정(구독 이벤트/플래그)은 정적 XML 이 아니라 [syncServiceInfo] 가 **켜진 기능만큼만**
 * 런타임에 좁힌다 — 예컨대 포커스 경고를 끈 사용자는 키 필터(키당 Binder 동기 왕복 2회)와
 * 텍스트 변경 이벤트를 아예 받지 않는다. 노드 IPC 는 이벤트당 최대 1회, 포커스 조회는 짧게 캐시.
 *
 * 보안 원칙: 키스트로크/화면 내용을 수집·저장·전송하지 않으며 모든 처리는 온디바이스 로컬.
 */
class LangSenseAccessibilityService : AccessibilityService(),
    SharedPreferences.OnSharedPreferenceChangeListener {

    private lateinit var prefs: Prefs
    private lateinit var overlay: OverlayManager
    private lateinit var imeDetector: ImeStateDetector
    private lateinit var keyMonitor: KeyEventMonitor
    private lateinit var selectionMonitor: TextSelectionMonitor

    /** 외장(하드웨어) 키보드 연결 감지 — "터치 키보드 제외" 옵션이 켜져 있을 때만 존재(추가 기능 2). */
    private var keyboardDetector: HardwareKeyboardDetector? = null

    private var currentLang: String = ImeLocaleParser.UNKNOWN
    private var initialized = false

    /** [initialize] 실패 시 재시도 횟수(연결당 리셋). */
    private var initAttempt = 0
    private val initRetry = Runnable { initialize() }

    /**
     * 편집칸에 글자가 실제로 들어간 마지막 시각(uptime). text/selection 변경 이벤트가 편집 노드에서
     * 올 때(메인 스레드) 갱신한다. 포커스 없는 키 입력 경고의 오발동(입력은 되는데 경고가 뜨는 문제)을
     * 막는 데 쓴다. 갱신은 메인 스레드에서만 하지만, 경고 지연 검증이 키 평가(백그라운드) 스레드에서
     * 이 값을 다시 읽으므로 64비트 torn read 방지를 위해 @Volatile 로 둔다.
     */
    @Volatile
    private var lastEditableActivityAt = 0L

    /**
     * 편집 여부를 마지막으로 **확인한** 시각(메인 전용). 결과와 무관하게 갱신한다 — 과거엔 편집 노드일
     * 때만 갱신해서, 비편집 TextView 가 텍스트를 계속 바꾸는 화면(시계·채팅·재생 시간)에서는
     * 300ms 가드가 영영 통과되지 않아 이벤트마다 노드 IPC 가 돌았다.
     */
    private var lastEditCheckAt = 0L

    /**
     * 포커스 없는 키 입력 평가(접근성 노드 IPC)를 처리하는 백그라운드 스레드 (Bug 1).
     * onKeyEvent 가 도는 메인 스레드에서 무거운 조회를 빼내 키 디스패치가 막히지 않게 한다.
     * 포커스 경고가 켜져 있을 때만 존재한다([syncKeyEvalThread]).
     *
     * 평가 스레드에서도 [keyEvalHandler] 를 읽으므로(scheduleVerify) @Volatile — 메인에서
     * cleanup 이 null 을 쓰는 동안 stale 참조를 보지 않게 한다.
     */
    @Volatile
    private var keyEvalThread: HandlerThread? = null

    @Volatile
    private var keyEvalHandler: Handler? = null

    /** 메인 스레드 예약용(윈도우 변경 디바운스, 초기화 재시도 등). */
    private val mainHandler = Handler(Looper.getMainLooper())

    /** [scheduleSoftKeyboardRecheck] 재평가 예약이 이미 걸려 있는지. */
    private var softKeyboardRecheckPending = false
    private val softKeyboardRecheck = Runnable {
        softKeyboardRecheckPending = false
        guarded("softKeyboardRecheck") { refreshSoftKeyboardState() }
    }

    /** 배지 재부착을 마지막으로 시도한 시각(uptime) — [retryBadgeIfMissing] 간격 제한. */
    private var lastBadgeRetryAt = 0L

    /**
     * 포커스 조회 결과 캐시(평가 스레드 전용, 값 자체는 @Volatile 로 두어 cleanup 리셋이 보이게).
     * 연타 시 키마다 `rootInActiveWindow`+`findFocus`(+실패 시 전체 윈도우 순회) IPC 가 돌던 것을
     * [FOCUS_PROBE_CACHE_MS] 안에서는 재사용한다. 지연 검증은 캐시를 거치지 않는다(오경고 고정 방지).
     */
    @Volatile
    private var lastFocusProbeAt = 0L

    @Volatile
    private var lastFocusProbeResult = false

    // ---- KeyEventMonitor 에 1회 주입하는 콜백들(키마다 람다를 만들지 않기 위해 필드로) ----
    private val cachedFocusProbe: () -> Boolean = {
        val now = SystemClock.uptimeMillis()
        if (now - lastFocusProbeAt < FOCUS_PROBE_CACHE_MS) {
            lastFocusProbeResult
        } else {
            val r = hasActiveEditableFocus() || hasAnyEditableFocus()
            lastFocusProbeResult = r
            lastFocusProbeAt = now
            r
        }
    }
    private val freshFocusProbe: () -> Boolean = { hasActiveEditableFocus() || hasAnyEditableFocus() }
    private val scheduleVerify: (() -> Unit) -> Unit = { action ->
        keyEvalHandler?.postDelayed({ guarded("verify") { action() } }, KeyEventMonitor.WARN_VERIFY_DELAY_MS)
    }
    private val recheckRecentEditableActivity: () -> Boolean = {
        SystemClock.uptimeMillis() - lastEditableActivityAt < RECENT_INPUT_MS
    }

    /**
     * 전환 원인 진단(추가 기능 3, 기본 OFF) 링 버퍼 — [KeyTriggerDiagnostics] 문서 참조.
     * `onKeyEvent` (메인/디스패치 스레드)에서만 쓰고 언어 전환 시점에만 읽으므로 동기화 불필요.
     */
    private val diagKeyCodes = IntArray(KeyTriggerDiagnostics.BUFFER_SIZE)
    private val diagKeyAtUptime = LongArray(KeyTriggerDiagnostics.BUFFER_SIZE)
    private var diagKeyWriteIndex = 0

    // ---------------------------------------------------------------------
    // 생명주기
    // ---------------------------------------------------------------------

    override fun onServiceConnected() {
        super.onServiceConnected()
        initAttempt = 0
        initialize()
    }

    /**
     * 초기화(멱등). onServiceConnected 는 같은 인스턴스에서 다시 호출될 수 있다(설정 변경/재바인드) —
     * 정리 없이 재초기화하면 BroadcastReceiver/ContentObserver 가 중복 등록되어 한 번의 한/영 전환에
     * 여러 detector 가 각각 발동하므로 먼저 이전 상태를 정리한다.
     *
     * 실패하면 부분 상태를 해제하고 [INIT_RETRY_MS] 뒤 최대 [INIT_MAX_RETRY] 회 재시도한다 — 재시도
     * 예약은 반드시 [cleanup] **뒤**에 한다(cleanup 이 mainHandler 콜백을 전부 지운다).
     */
    private fun initialize() {
        mainHandler.removeCallbacks(initRetry) // 시스템 재호출과 예약 재시도의 중복 방지
        if (initialized) cleanup()
        try {
            prefs = Prefs(this)
            overlay = OverlayManager(this, prefs)
            imeDetector = ImeStateDetector(this) { lang -> onLanguageChanged(lang) }
            keyMonitor = KeyEventMonitor(
                enabledProvider = { prefs.noFocusEnabled },
                thresholdProvider = { prefs.noFocusThreshold },
                focusProbe = cachedFocusProbe,
                verifyProbe = freshFocusProbe,
                scheduleVerify = scheduleVerify,
                recheckRecentEditableActivity = recheckRecentEditableActivity,
                // 400ms 지연 검증 사이 끈 앱으로 넘어갔을 수 있어 띄우는 순간 다시 본다.
                onWarn = { if (featuresEnabled()) overlay.showNoFocusWarning(getString(R.string.overlay_no_focus)) }
            )
            selectionMonitor = TextSelectionMonitor(
                confidencePercentProvider = { prefs.replaceConfidence },
                exceptionWordsProvider = { prefs.typoExceptionWords },
            ) { node, fullText, selStart, selEnd, converted ->
                overlay.showReplaceChip(node, fullText, selStart, selEnd, converted)
            }
            overlay.setQuickMenuItems(buildQuickMenuItems())
            overlay.setBadgeTapHandler(::handleBadgeTap)
            overlay.setBadgeLongPressHandler(::handleBadgeLongPress)
            overlay.setChipOutcomeListener { original, converted, outcome, auto -> prefs.recordChipOutcome(original, converted, outcome, auto) }
            typingSpeedOn = prefs.typingSpeedEnabled
            syncKeyEvalThread()
            syncKeyboardDetector()
            prefs.register(this)
            // 리스너 등록 + 현재 언어 캐시(플래시 없이)
            currentLang = imeDetector.start()
            syncServiceInfo()
            initialized = true
        } catch (t: Throwable) {
            Log.w(TAG, "init failed (attempt=$initAttempt): ${t.javaClass.simpleName}: ${t.message}")
            cleanup()
            if (initAttempt < INIT_MAX_RETRY) {
                initAttempt++
                mainHandler.postDelayed(initRetry, INIT_RETRY_MS)
            }
            return
        }
        // 초기 소프트 키보드 표시 상태 반영 후 배지 표시. 여기서의 실패는 "서비스 동작 불가"가
        // 아니므로 재시도 대상이 아니다(다음 이벤트에서 자연 복구).
        guarded("post-init") {
            refreshSoftKeyboardState()
            blockedApps = prefs.blockedApps
            refreshBlockedApp() // 끈 앱이 이미 앞에 있는 채로 연결된 경우(창 변화 이벤트가 아직 없다)
            refreshBadge()
            overlay.prewarmQuickMenu()
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        cleanup()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        cleanup()
        super.onDestroy()
    }

    private fun cleanup() {
        if (::prefs.isInitialized) runCatching { flushTyping() }
        initialized = false
        mainHandler.removeCallbacksAndMessages(null)
        softKeyboardRecheckPending = false
        if (::prefs.isInitialized) runCatching { prefs.unregister(this) }
        if (::imeDetector.isInitialized) runCatching { imeDetector.stop() }
        runCatching { keyboardDetector?.stop() }
        keyboardDetector = null
        if (::overlay.isInitialized) runCatching { overlay.removeAll() }
        stopKeyEvalThread()
        // 다음 초기화가 이전 세션의 판정을 물려받지 않게 상태 리셋.
        softKeyboardVisible = false
        lastBadgeRetryAt = 0L
        lastEditableActivityAt = 0L
        lastEditCheckAt = 0L
        lastFocusProbeAt = 0L
        lastFocusProbeResult = false
        diagKeyWriteIndex = 0
        lastScreenPkg = null // 끊긴 사이 앱이 바뀌었을 수 있다 — 다시 연결되면 앞 화면을 새로 읽는다
        screenChangedAt = 0L
        inBlockedApp = false
        ownUiFront = false
    }

    /**
     * 예외 격리. 시스템 콜백/핸들러 작업 안에서 새는 예외는 프로세스를 죽이므로 로그로 바꾼다.
     * (감지 1회 유실 < 서비스 사망)
     */
    private inline fun guarded(tag: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            Log.w(TAG, "$tag failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    // ---------------------------------------------------------------------
    // 런타임 서비스 설정 — 켜진 기능만큼만 구독(저사양 핵심)
    // ---------------------------------------------------------------------

    /**
     * 구독 이벤트/플래그를 현재 설정에 맞춰 좁힌다. XML(`accessibility_service_config.xml`)은 최대
     * 집합이고 `can*` 능력만 고정하며, 실제 구독은 여기서 결정한다.
     *
     * - `TYPE_WINDOW_STATE_CHANGED`: 언어 전환 감지의 백스톱/삼성 팝업 — 항상.
     * - `TYPE_WINDOWS_CHANGED` + `FLAG_RETRIEVE_INTERACTIVE_WINDOWS`: 터치 키보드 제외 ON 이거나 끈 앱이 있을 때만
     *   (이 이벤트는 시스템 전역의 창 생성/소멸마다 와서 초당 수십 건이다).
     * - `TYPE_VIEW_TEXT_SELECTION_CHANGED`: 한영타 교체 또는 포커스 경고(입력 실착 근거) ON 일 때.
     * - `TYPE_VIEW_TEXT_CHANGED` + `FLAG_REQUEST_FILTER_KEY_EVENTS`(+윈도우 순회 플래그): 포커스 경고
     *   또는 전환 원인 진단(추가 기능 3) 이 ON 일 때만 — 키 필터는 모든 키가 포커스 앱으로 가기
     *   전에 이 서비스 메인 스레드를 동기로 경유하게 하므로(키당 Binder 왕복 2회) 둘 다 꺼진
     *   사용자에겐 순수 낭비다.
     */
    private fun syncServiceInfo() {
        val info = serviceInfo ?: run { Log.w(TAG, "serviceInfo unavailable"); return }
        val noFocus = prefs.noFocusEnabled
        val replace = prefs.replaceEnabled
        val excl = prefs.excludeTouchKeyboard
        val diag = prefs.diagnosticKeyLoggingEnabled
        val block = prefs.blockedApps.isNotEmpty() // 분할 화면에서 누르는 쪽이 바뀌는 것도 봐야 한다

        var types = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        if (excl || block) types = types or AccessibilityEvent.TYPE_WINDOWS_CHANGED
        if (replace || noFocus) types = types or AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED
        // 타수 측정: 터치 키보드 입력은 물리 키 이벤트가 아니라 글자 변경 이벤트로만 보인다(2026-10).
        if (noFocus || prefs.typingSpeedEnabled) types = types or AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED

        val managed = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
            AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
        var flags = info.flags and managed.inv() // 시스템이 붙인 다른 비트는 보존
        // 진단: 전환 순간 터치 키보드가 떠 있었는지 보려면 창 목록이 필요하다(TYPE_WINDOWS_CHANGED 구독은 안 함)
        if (noFocus || excl || diag || block) flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        if (noFocus || diag || prefs.typingSpeedEnabled) flags = flags or AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS

        if (info.eventTypes == types && info.flags == flags &&
            info.notificationTimeout == NOTIFICATION_TIMEOUT_MS
        ) return
        info.eventTypes = types
        info.flags = flags
        info.notificationTimeout = NOTIFICATION_TIMEOUT_MS
        runCatching { serviceInfo = info }
            .onFailure { Log.w(TAG, "setServiceInfo failed: ${it.javaClass.simpleName}") }
    }

    /** 포커스 경고가 켜져 있을 때만 키 평가 스레드를 유지한다(OS 스레드 1개 + 큐). */
    private fun syncKeyEvalThread() {
        val want = prefs.noFocusEnabled
        if (want && keyEvalThread == null) startKeyEvalThread()
        else if (!want && keyEvalThread != null) stopKeyEvalThread()
    }

    private fun startKeyEvalThread() {
        val t = HandlerThread("kIkI-keyeval")
        // 백스톱: HandlerThread 는 Runnable 이 던지면 루퍼만 죽고 큐는 살아남아(post 는 계속 true)
        // 조용히 기능이 멎는다. 1차 방어는 post 람다의 guarded 이고, 그래도 죽으면 메인에서 재생성.
        t.setUncaughtExceptionHandler { th, e ->
            Log.w(TAG, "keyeval thread died: ${e.javaClass.simpleName}: ${e.message}")
            mainHandler.post {
                if (initialized && keyEvalThread === th) {
                    stopKeyEvalThread()
                    if (prefs.noFocusEnabled) startKeyEvalThread()
                }
            }
        }
        t.start()
        keyEvalThread = t
        keyEvalHandler = Handler(t.looper)
    }

    private fun stopKeyEvalThread() {
        keyEvalHandler?.removeCallbacksAndMessages(null)
        keyEvalThread?.quitSafely()
        keyEvalThread = null
        keyEvalHandler = null
        // 예약돼 있던 지연 검증이 버려지면 verifyPending 이 true 로 남아 이후 경고가 영영 안 뜬다.
        if (::keyMonitor.isInitialized) keyMonitor.reset()
    }

    /**
     * 외장 키보드 감지기는 "터치 키보드 제외" 또는 "외장 키보드 연결 알림" 옵션이 하나라도 켜져
     * 있을 때만 필요하다(둘 다 OFF 면 결과가 하는 일이 없어 순수 오버헤드).
     */
    private fun syncKeyboardDetector() {
        val want = prefs.excludeTouchKeyboard || prefs.keyboardConnectNotify
        if (want && keyboardDetector == null) {
            keyboardDetector = HardwareKeyboardDetector(this) { onKeyboardPresenceChanged() }
                .also { it.start() }
        } else if (!want && keyboardDetector != null) {
            runCatching { keyboardDetector?.stop() }
            keyboardDetector = null
        }
    }

    // ---------------------------------------------------------------------
    // 터치 키보드 제외 (추가 기능 2)
    // ---------------------------------------------------------------------

    /** 소프트 키보드(IME 창)가 현재 화면에 떠 있는지 캐시. "터치 키보드 제외" 게이트 기준(추가 기능 2). */
    private var softKeyboardVisible = false

    /**
     * 기능 활성 여부 (추가 기능 2).
     * "터치 키보드 제외"가 꺼져 있으면 항상 활성(기존 동작). 켜져 있으면 **소프트 키보드(터치 입력)가
     * 떠 있지 않을 때만** 활성 — 즉 외장 키보드로 입력 중(소프트 키보드 숨김)이면 활성, 화면 터치
     * 키보드를 쓰는 동안(소프트 키보드 표시)이면 플래시/배지/경고/교체를 모두 끈다.
     *
     * 'HW 키보드 연결 여부'가 아니라 '소프트 키보드 표시 여부'로 판정하는 이유: 외장 키보드를 상시
     * 연결해 두는 사용자는 연결 기준이면 늘 활성이라 터치 입력 시 꺼지지 않는다(기존 미작동 원인).
     */
    private fun featuresEnabled(): Boolean =
        !inBlockedApp && (!prefs.excludeTouchKeyboard || !softKeyboardVisible)

    /** 앞 화면이 "이 앱에서는 끄기" 목록의 앱인지(앱별 끄기, 2026-12). 화면이 바뀔 때만 다시 잰다. 키 평가 스레드도 읽는다. */
    @Volatile private var inBlockedApp = false

    /** kIkI 자기 화면(설정·온보딩)이 앞인가 — 끈 앱에서 곧장 설정으로 와도 배지가 보이게. 다른 앱 화면이 오면 풀린다. */
    private var ownUiFront = false

    /** 끄기 목록 사본 — 창 이벤트마다 설정에서 집합을 복사하지 않게 초기화·설정 변경 때만 읽는다. */
    private var blockedApps: Set<String> = emptySet()

    /**
     * @param front 방금 알게 된 앞 화면(창 상태 변화·한/영 전환·분할 화면에서 누르는 쪽이 바뀔 때). kIkI 자기 화면이면
     * [ownUiFront] — 키보드 팝업·시스템 UI 는 앞 화면을 바꾸지 않는다.
     */
    private fun refreshBlockedApp(front: String? = null) {
        if (front == packageName) ownUiFront = true else if (front != null && isScreenPkg(front)) ownUiFront = false
        if (blockedApps.isEmpty() && !inBlockedApp) return // 목록이 비면 앞 화면을 읽을 필요도 없다
        val pkg = front?.takeIf { isScreenPkg(it) }
            // 서비스 연결 직후엔 창 변화 이벤트가 아직 없어 앞 화면을 모른다 — 알게 될 때까지 직접 읽는다(노드 조회 1회).
            ?: lastScreenPkg ?: frontPackage()?.takeIf { isScreenPkg(it) }?.also { lastScreenPkg = it }
        val now = !ownUiFront && pkg in blockedApps
        if (now == inBlockedApp) return
        inBlockedApp = now
        refreshBadge()
    }

    /**
     * 전환 원인 진단(추가 기능 3)을 지금 기록해야 하는지. 하위 옵션([Prefs.diagnosticPausedByTouchKeyboardExclude],
     * 기본 OFF)을 켜면 터치 키보드가 떠 있는 동안의 전환은 기록하지 않는다. ⚠️ 예전엔 이 옵션이 "터치 키보드 제외"
     * 기능이 켜져 있을 때만 먹혀서, 진단 화면에서 켜도 아무 효과가 없었다(2026-10 S25+ 제보). 전환 1회당 창 목록 조회 1회.
     */
    private fun diagnosticActive(): Boolean =
        prefs.diagnosticKeyLoggingEnabled &&
            !(prefs.diagnosticPausedByTouchKeyboardExclude && computeSoftKeyboardVisible())

    /** IME 창 높이 측정 재사용 버퍼(메인 스레드 전용 — windows 콜백/이벤트가 모두 메인). */
    private val imeBoundsBuf = android.graphics.Rect()

    /**
     * 접근성 윈도우에 "실제 화면 터치 키보드(IME 입력뷰)"가 떠 있으면 표시 중으로 본다.
     *
     * ⚠️ 단순히 `TYPE_INPUT_METHOD` 창의 **존재**만으로 판정하면 안 된다. 외장 키보드 사용자가
     * '하드웨어 키보드 툴바'(클립보드/추천 strip)를 켜 두면 이 **얇은 툴바도 TYPE_INPUT_METHOD 창**이라
     * 외장 키보드로 입력 중인데도 "터치 키보드 켜짐"으로 오인해 기능 전체가 꺼졌다(사용자 보고 버그).
     * 그래서 IME 창의 **면적**(화면 전체 대비 비율 [IME_KEYBOARD_MIN_SCREEN_AREA_FRACTION] 이상)으로
     * 구분한다 — 툴바는 얇은 띠(한 자릿수 %), 실제 키보드는 플로팅/분리형이어도 면적이 크다.
     */
    private fun computeSoftKeyboardVisible(): Boolean = runCatching {
        val screenH = resources.displayMetrics.heightPixels
        val screenW = resources.displayMetrics.widthPixels
        if (screenH <= 0 || screenW <= 0) return@runCatching false
        val minAreaPx = screenH.toLong() * screenW.toLong() * IME_KEYBOARD_MIN_SCREEN_AREA_FRACTION
        val windowList = windows
        try {
            windowList.any { w ->
                if (w?.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD) return@any false
                w.getBoundsInScreen(imeBoundsBuf)
                imeBoundsBuf.width().toLong() * imeBoundsBuf.height().toLong() >= minAreaPx
            }
        } finally {
            // AccessibilityWindowInfo 도 API 33 미만에서 recycle 대상(누수 방지).
            windowList.forEach { runCatching { it?.recycle() } }
        }
    }.getOrDefault(false)

    /**
     * 소프트 키보드 표시 상태를 갱신하고, 바뀌면 배지 표시를 다시 평가.
     * 기능 OFF(기본)면 비싼 windows 순회를 하지 않아 일반 사용자에겐 부하가 없다.
     */
    private fun refreshSoftKeyboardState() {
        if (!initialized) return
        if (!prefs.excludeTouchKeyboard) {
            if (softKeyboardVisible) { softKeyboardVisible = false; refreshBadge() }
            return
        }
        val now = computeSoftKeyboardVisible()
        if (now != softKeyboardVisible) {
            softKeyboardVisible = now
            refreshBadge()
        }
    }

    /**
     * 윈도우 변경 폭주를 흡수하는 디바운스 재평가. 옵션 OFF 면 예약조차 하지 않는다.
     * `TYPE_WINDOW_STATE_CHANGED`/`TYPE_WINDOWS_CHANGED` 양쪽 다 이 경로를 탄다 — 과거엔 전자가
     * 디바운스 없이 매번 전체 윈도우 IPC 를 돌았다.
     */
    private fun scheduleSoftKeyboardRecheck() {
        if (!prefs.excludeTouchKeyboard) return
        if (softKeyboardRecheckPending) return
        softKeyboardRecheckPending = true
        mainHandler.postDelayed(softKeyboardRecheck, WINDOWS_CHANGED_DEBOUNCE_MS)
    }

    /**
     * 외장 키보드 연결/해제 시: 소프트 키보드 표시 상태가 함께 바뀌므로 재평가(추가 기능 2).
     * "외장 키보드 연결 알림" 옵션이 켜져 있으면 토스트로도 안내한다(2026-09 추가) — 블루투스
     * 키보드 배터리가 나가 연결이 끊긴 걸 모르고 계속 입력해 한영타가 반복되는 상황을 조기에
     * 알아챌 수 있게. "터치 키보드 제외"가 꺼져 있어도 이 알림만으로 감지기가 살아있을 수
     * 있으므로 [refreshSoftKeyboardState] 호출은 항상 안전(그 함수 자체가 옵션 OFF 를 가드).
     */
    private fun onKeyboardPresenceChanged() {
        if (!initialized) return
        guarded("keyboardPresence") {
            refreshSoftKeyboardState()
            if (prefs.keyboardConnectNotify) {
                val connected = keyboardDetector?.isConnected ?: return@guarded
                toastMsg(getString(if (connected) R.string.keyboard_connected_toast else R.string.keyboard_disconnected_toast))
            }
        }
    }

    // ---------------------------------------------------------------------
    // 배지 / 메뉴
    // ---------------------------------------------------------------------

    /** 배지 표시/숨김을 배지 설정과 기능 활성 여부에 따라 일관되게 반영. */
    private fun refreshBadge() {
        val on = featuresEnabled()
        if (!on) overlay.hideChip() // 기능이 꺼지면(끈 앱·터치 키보드) 앞 화면에 남은 "교체?" 칩도 거둔다
        if (prefs.badgeEnabled && on) overlay.showBadge(currentLang)
        else overlay.hideBadge()
    }

    /**
     * 배지가 떠 있어야 하는데 창 추가에 실패한 상태면 다시 시도한다.
     *
     * 접근성을 먼저 켜고 오버레이 권한을 나중에 준 경우, 최초 [refreshBadge] 의 addView 가
     * 권한 없음으로 조용히 실패하고 이후 배지를 다시 붙일 트리거가 없어 "한/영을 실제로 전환하거나
     * 회전하기 전까지 배지가 영영 안 뜨는" 상태가 된다. 창 전환 때마다 값싼 확인(플래그 비교)만
     * 하고, 실제로 빠졌을 때만 재시도한다.
     */
    private fun retryBadgeIfMissing() {
        if (!prefs.badgeEnabled || !featuresEnabled()) return
        if (overlay.hasBadge()) return
        // 권한이 계속 없으면 창 전환마다 addView 가 실패하므로 재시도 간격을 둔다.
        val now = SystemClock.uptimeMillis()
        if (now - lastBadgeRetryAt < BADGE_RETRY_INTERVAL_MS) return
        lastBadgeRetryAt = now
        refreshBadge()
    }

    /**
     * 퀵메뉴 액션 풀(9개)의 레지스트리(id → 항목). 실행 로직은 서비스 안에서만 접근 가능한 메서드를
     * 부르므로(launchActivity/toggle/refreshBadge) 여기 둔다. [buildQuickMenuItems] 가 사용자가
     * 고른 것만(최대 5개) 저장된 순서로 재배열하고, [handleBadgeTap] 이 배지 탭 직접 실행 시 id 로
     * 찾아 쓴다. 토글 값은 탭 시점에 prefs 에서 읽으므로 한 번만 구성해도 항상 현재 상태로 동작한다.
     * `isActive` 를 넘긴 항목은 메뉴에서 현재 ON 이면 오브 테두리로 강조된다.
     */
    private fun quickMenuActionRegistry(): Map<String, QuickMenuItem> = linkedMapOf(
        Prefs.ACTION_OPEN_APP to QuickMenuItem(Prefs.ACTION_OPEN_APP, getString(R.string.quick_app)) {
            launchActivity(MainActivity::class.java)
        },
        Prefs.ACTION_OPEN_SETTINGS to QuickMenuItem(Prefs.ACTION_OPEN_SETTINGS, getString(R.string.quick_settings)) {
            launchActivity(SettingsActivity::class.java)
        },
        Prefs.ACTION_TOGGLE_FLASH to QuickMenuItem(
            Prefs.ACTION_TOGGLE_FLASH, getString(R.string.quick_flash),
            isActive = { prefs.flashEnabled }
        ) {
            toggle(R.string.quick_flash, prefs.flashEnabled) { prefs.flashEnabled = it }
        },
        Prefs.ACTION_TOGGLE_REPLACE to QuickMenuItem(
            Prefs.ACTION_TOGGLE_REPLACE, getString(R.string.quick_replace),
            isActive = { prefs.replaceEnabled }
        ) {
            toggle(R.string.quick_replace, prefs.replaceEnabled) { prefs.replaceEnabled = it }
        },
        Prefs.ACTION_HIDE_BADGE to QuickMenuItem(Prefs.ACTION_HIDE_BADGE, getString(R.string.quick_badge)) {
            prefs.badgeEnabled = false
            // 설정 리스너 타이밍과 무관하게 즉시 배지를 숨긴다(이중 안전 — 숨기기 직후 미반영 방지).
            refreshBadge()
            toastMsg(getString(R.string.quick_badge_hidden))
        },
        Prefs.ACTION_TOGGLE_NOFOCUS to QuickMenuItem(
            Prefs.ACTION_TOGGLE_NOFOCUS, getString(R.string.quick_nofocus),
            isActive = { prefs.noFocusEnabled }
        ) {
            toggle(R.string.quick_nofocus, prefs.noFocusEnabled) { prefs.noFocusEnabled = it }
        },
        Prefs.ACTION_TOGGLE_TOUCHKB to QuickMenuItem(
            Prefs.ACTION_TOGGLE_TOUCHKB, getString(R.string.quick_touchkb),
            isActive = { prefs.excludeTouchKeyboard }
        ) {
            toggle(R.string.quick_touchkb, prefs.excludeTouchKeyboard) { prefs.excludeTouchKeyboard = it }
        },
        Prefs.ACTION_TOGGLE_LOWSPEC to QuickMenuItem(
            Prefs.ACTION_TOGGLE_LOWSPEC, getString(R.string.quick_lowspec),
            // radialReduceMotion 의 getter 는 사용자가 명시하지 않았을 때 자동판정값도 돌려주므로,
            // toggle() 이 "현재 유효값의 반대"를 그대로 setter 에 저장 — 자동판정 상태에서도 탭
            // 한 번에 사용자 명시값으로 전환된다(요구사항 그대로).
            isActive = { prefs.radialReduceMotion }
        ) {
            toggle(R.string.quick_lowspec, prefs.radialReduceMotion) { prefs.radialReduceMotion = it }
        },
        Prefs.ACTION_CYCLE_BADGE_SIZE to QuickMenuItem(
            Prefs.ACTION_CYCLE_BADGE_SIZE, getString(R.string.quick_badge_size)
        ) {
            val next = (prefs.badgeSize + 1) % 3
            prefs.badgeSize = next
            refreshBadge()
            toastMsg("${getString(R.string.quick_badge_size)} ${getString(badgeSizeLabelRes(next))}")
        }
    )

    private fun badgeSizeLabelRes(size: Int): Int = when (size) {
        0 -> R.string.settings_badge_size_small
        2 -> R.string.settings_badge_size_large
        else -> R.string.settings_badge_size_medium
    }

    /** 사용자가 고른 것만(최대 [Prefs.MAX_QUICK_MENU_ITEMS]개), [Prefs.quickMenuOrder] 순서로. */
    private fun buildQuickMenuItems(): List<QuickMenuItem> {
        val registry = quickMenuActionRegistry()
        return prefs.quickMenuOrder.mapNotNull { registry[it] }
    }

    /**
     * 배지 탭 디스패치(추가 기능: 배지 탭 동작 커스터마이즈). 탭마다 [Prefs.badgeTapAction] 을
     * 새로 읽어 최신 설정을 반영한다(설정 화면에서 바꾼 직후 다음 탭부터 바로 적용 — 기존 퀵메뉴
     * 토글 항목들과 동일한 "탭 시점에 읽기" 원칙). "menu"(기본)가 아니면 그 액션을 메뉴 없이 즉시
     * 실행하고, 알 수 없는 값이면(레지스트리 축소 등 미래 변경 대비 방어) 메뉴 열기로 폴백한다.
     */
    private fun handleBadgeTap() {
        val action = prefs.badgeTapAction
        if (action != Prefs.BADGE_TAP_MENU) {
            quickMenuActionRegistry()[action]?.let {
                overlay.pulseBadge()
                it.onClick()
                return
            }
        }
        overlay.toggleQuickMenu()
    }

    /**
     * 배지 롱프레스: 입력기 선택 창을 즉시 연다(추가 기능, 2026-09). 배지는 "지금 언어가 뭔지
     * 보여주기만" 했는데, 여기에 빠른 진입점을 추가했다.
     *
     * ⚠️ 실제로 시도했던 "즉시 자동 전환"은 안드로이드에 그런 API가 없어 포기했다:
     * `InputMethodManager.switchToNextInputMethod(token, onlyCurrentIme)` 가 유일한 후보인데
     * deprecated 이고, 그 `token` 은 **IME(InputMethodService) 자신에게만** 발급되는 것이라
     * 일반 앱은 물론 접근성 서비스도 호출할 수 없다(공식 문서/External Keyboard Helper 류
     * 유사 앱도 전부 이 한계를 그대로 인정하고 선택 다이얼로그만 띄운다). 그래서 실현 가능한
     * `InputMethodManager.showInputMethodPicker()` 로 타협했다 — 한 번 더 탭해야 하지만,
     * 키보드에서 전환 키를 찾을 필요 없이 배지에서 바로 진입할 수 있다.
     */
    private fun handleBadgeLongPress() {
        // 서비스에서 직접 부르면 다른 앱 위에선 시스템이 조용히 무시한다(포커스 창의 앱만 허용) — 투명 화면을 거친다.
        runCatching {
            startActivity(Intent(this, ImePickerActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION))
        }.onFailure { toastMsg(getString(R.string.badge_long_press_switch_failed)) }
    }

    private fun launchActivity(cls: Class<*>) {
        runCatching {
            startActivity(Intent(this, cls).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure {
            // 백그라운드 액티비티 실행 제한 등으로 실패하면 아무 반응이 없어 "메뉴가 먹통"으로
            // 보인다. 최소한 실패를 알린다.
            toastMsg(getString(R.string.quick_launch_failed))
        }
    }

    /** 기능 ON/OFF 토글 + 새 상태를 토스트로 안내. */
    private fun toggle(labelRes: Int, current: Boolean, set: (Boolean) -> Unit) {
        val next = !current
        set(next)
        val state = getString(if (next) R.string.quick_state_on else R.string.quick_state_off)
        toastMsg("${getString(labelRes)} $state")
    }

    private fun toastMsg(msg: String) {
        runCatching { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
    }

    /** 시스템 화면(지문 창 등)이 바꾼 마지막 자동 전환 시각과 그 직전 언어 — 되돌림까지 자동 전환으로 묶는다. */
    private var autoSwitchAt = 0L
    private var langBeforeAuto: String? = null

    private fun onLanguageChanged(lang: String) {
        val prev = currentLang
        currentLang = lang
        // 시스템 화면이 바꾼 전환인지(2026-10, S25+: 지문 창이 뜨면 삼성 키보드가 영어로 바꿨다가 닫히면 되돌린다 —
        // 사용자가 한 전환이 아닌데 파랑·빨강이 번쩍였다). 전환 1회당 루트 노드 조회 1회.
        val front = frontPackage()
        val now = SystemClock.uptimeMillis()
        val auto = KeyTriggerDiagnostics.isAutoSwitch(front, lang, now, autoSwitchAt, langBeforeAuto, screenChangedAt)
        if (KeyTriggerDiagnostics.isSystemAuthScreen(front)) {
            if (langBeforeAuto == null) langBeforeAuto = prev
            autoSwitchAt = now
        } else {
            langBeforeAuto = null // 되돌림을 썼거나 사용자가 다른 전환을 했다
        }
        // 전환 원인 진단(추가 기능 3): 기본은 featuresEnabled() 게이트와 무관하게 항상 캡처한다
        // ("왜 전환됐는지"는 오버레이 표시 여부와 별개의 관심사) — 단, 하위 옵션을 켠 사용자는
        // 터치 키보드가 떠 있는 동안 진단도 함께 멈춘다([diagnosticActive] 참조).
        if (diagnosticActive()) captureDiagnosticTrigger(front, auto, if (screenChangedAt > 0L) now - screenChangedAt else -1L)
        if (!auto) prefs.recordSwitch() // 입력 통계(꺼져 있으면 아무것도 안 함) — 시스템이 한 전환은 세지 않는다
        refreshBlockedApp(front) // 이미 읽은 앞 화면으로 다시 맞춘다(노드 조회 추가 없음)
        // 터치 키보드 제외 ON + 소프트 키보드 표시 중 → 플래시/배지 모두 비활성(추가 기능 2).
        if (!featuresEnabled()) return
        overlay.updateBadge(lang)
        if (auto) {
            if (prefs.flashAutoSwitch) overlay.showFlash(lang) // 기본은 조용히(배지만 실제 언어로)
            return
        }
        overlay.showFlash(lang)
        if (lang == ImeLocaleParser.KO && prefs.replaceEnabled && prefs.switchSuggestEnabled) {
            guarded("switchSuggestion") { trySwitchSuggestion() }
        }
    }

    /** 마지막으로 앞에 뜬 화면의 패키지와 바뀐 시각(uptime) — "화면이 바꾼 전환" 판정용([KeyTriggerDiagnostics.SCREEN_SWITCH_MS]). */
    private var lastScreenPkg: String? = null
    private var screenChangedAt = 0L

    /** 창 상태 변화마다(노드 조회 없음). 키보드·언어 팝업과 이 앱의 창은 화면 변화로 치지 않는다 — 사용자의 전환에도 뜨기 때문. */
    private fun noteScreenChange(pkg: String?) {
        if (pkg == null || !isScreenPkg(pkg) || pkg == lastScreenPkg) return
        lastScreenPkg = pkg
        screenChangedAt = SystemClock.uptimeMillis()
    }

    private fun isScreenPkg(pkg: String) = pkg != packageName && pkg != SYSTEM_UI_PKG && !ImeLocaleParser.isPopupPackage(pkg)

    /** 맨 앞 화면의 앱 패키지(노드 조회 1회). 못 읽으면 null. */
    private fun frontPackage(): String? {
        val root = runCatching { rootInActiveWindow }.getOrNull() ?: return null
        return try {
            runCatching { root.packageName?.toString() }.getOrNull()
        } finally {
            runCatching { root.recycle() }
        }
    }

    /**
     * 한/영 전환 직후 제안(2026-10, Feature 4 보강): 영문으로 치다가 한글로 바꾼 순간, 입력 포커스가 있는 편집칸의
     * 커서 바로 앞 영문 덩어리가 한영타면 "교체?" 칩을 띄운다. 글자를 선택하거나 바꾸지 않는다 — 사용자는 그대로 이어서
     * 치면 되고, 칩을 늦게 눌러도 [OverlayManager] 가 최신 글자를 다시 읽어 그 덩어리가 그대로 있을 때만 바꾼다.
     * 읽는 범위: 전환 1회당 포커스 노드 조회 1회(IPC) + 그 칸의 글자. 저장·전송하지 않고, 비밀번호 칸·안내 문구는 읽지 않는다.
     */
    private fun trySwitchSuggestion() {
        val node = runCatching { findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull() ?: return
        var transferred = false
        try {
            if (!runCatching { node.isEditable }.getOrDefault(false)) return
            if (runCatching { node.isPassword }.getOrDefault(true)) return
            if (runCatching { node.isShowingHintText }.getOrDefault(true)) return
            val start = runCatching { node.textSelectionStart }.getOrDefault(-1)
            val end = runCatching { node.textSelectionEnd }.getOrDefault(-1)
            if (start < 0 || start != end) return // 선택 중이면 드래그 경로의 몫
            val text = runCatching { node.text }.getOrNull() ?: return
            if (end > text.length) return
            val inputType = runCatching { node.inputType }.getOrDefault(0)
            val suggestion = TextSelectionMonitor.switchSuggestion(
                text, end, prefs.replaceConfidence / 100f, prefs.typoExceptionWords,
                autocap = TextSelectionMonitor.mayAutocap(true, inputType),
            ) ?: return
            // 입력 통계 학습: 자동 제안을 여러 번 무시하고 한 번도 교체하지 않은 덩어리는 그만 묻는다(드래그 선택엔 적용 안 함)
            if (prefs.isSuggestionSuppressed(text.subSequence(suggestion.start, suggestion.end).toString())) return
            overlay.showReplaceChip(
                node, text.toString(), suggestion.start, suggestion.end, suggestion.converted,
                timeoutMs = OverlayManager.SWITCH_CHIP_TIMEOUT_MS, autoSuggest = true,
            )
            transferred = true
        } finally {
            if (!transferred) runCatching { node.recycle() }
        }
    }

    // ── 타수 측정(입력 통계, 기본 OFF) — 키 개수와 치던 시간만 센다(어떤 키인지는 기록하지 않음) ──
    private var typingSpeedOn = false
    private var typingKeys = 0
    private var typingMs = 0L
    private var lastTypingKeyAt = 0L
    /** 마지막 물리 글자 키 시각 — 그 키가 만든 글자 변경 이벤트를 터치 입력으로 두 번 세지 않게. */
    private var lastPhysicalTypingAt = 0L
    private var typingFlushScheduled = false

    /** 디스패치 스레드에서 정수 더하기만 하고, 저장은 [TYPING_FLUSH_MS] 마다 한 번(키마다 디스크에 쓰지 않게). */
    private fun countTypingKey() {
        val now = SystemClock.uptimeMillis()
        typingMs += InputStats.typingGap(lastTypingKeyAt, now)
        lastTypingKeyAt = now
        typingKeys++
        if (!typingFlushScheduled) {
            typingFlushScheduled = true
            mainHandler.postDelayed({ guarded("typingFlush") { flushTyping() } }, TYPING_FLUSH_MS)
        }
    }

    private fun flushTyping() {
        typingFlushScheduled = false
        if (typingKeys > 0) prefs.addTyping(typingKeys, typingMs)
        typingKeys = 0
        typingMs = 0L
    }

    /** [diagKeyCodes]/[diagKeyAtUptime] 링 버퍼에 키 다운 1건을 기록(디스패치 스레드, 배열 쓰기만). */
    private fun recordDiagnosticKeyPress(keyCode: Int) {
        val size = diagKeyCodes.size   // 배열 길이를 진실로 — 상수와 어긋날 여지를 없앤다
        diagKeyCodes[diagKeyWriteIndex] = keyCode
        diagKeyAtUptime[diagKeyWriteIndex] = SystemClock.uptimeMillis()
        diagKeyWriteIndex = (diagKeyWriteIndex + 1) % size
    }

    /**
     * 언어 전환이 감지된 시점의 최근 키 조합을 [Prefs.recordSwitchTrigger] 로 이력에 남긴다(최신이
     * 맨 앞, 최대 [Prefs.MAX_SWITCH_TRIGGER_HISTORY]건 — 2026-09: 마지막 1건만 남기던 걸 이력으로
     * 확장, 전환이 반복될 때 후보를 나란히 비교할 수 있게). 감지된 키가 없으면(시스템이 이 서비스
     * 보다 먼저 키를 가로챘거나, 키 없이 소프트웨어적으로 전환된 경우 등) **빈 문자열을 그대로
     * 기록한다** — "빈 결과"도 유의미한 진단 정보이지만, 그 뜻을 사람이 읽을 안내 문구로 바꾸는 건
     * 데이터가 아니라 화면(`SettingsActivity.refreshDiagnosticResult`)의 몫이다. 여기서 문구까지
     * 박아 넣으면 "값이 없다"와 "값이 이 특정 문장이다"를 구분할 수 없어, 나중에 문구를 다듬거나
     * 다른 화면에서 다르게 보여주고 싶을 때 저장된 과거 값까지 꼬인다.
     */
    private fun captureDiagnosticTrigger(front: String?, auto: Boolean, sinceScreenMs: Long) {
        val names = KeyTriggerDiagnostics.recentKeyNames(
            diagKeyCodes, diagKeyAtUptime, diagKeyWriteIndex, SystemClock.uptimeMillis()
        ) { code -> KeyEvent.keyCodeToString(code).removePrefix("KEYCODE_") }
        val ctx = KeyTriggerDiagnostics.SwitchContext(
            basis = imeDetector.lastEmitBasis,
            touchKeyboard = computeSoftKeyboardVisible(),
            front = front,
            auto = auto,
            sinceScreenMs = sinceScreenMs,
        )
        prefs.recordSwitchTrigger(KeyTriggerDiagnostics.describe(names) ?: "", ctx.encode())
    }


    // ---------------------------------------------------------------------
    // 접근성 이벤트
    // ---------------------------------------------------------------------

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        if (!initialized) return
        guarded("onAccessibilityEvent") {
            when (event.eventType) {
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                    val pkg = event.packageName?.toString()
                    noteScreenChange(pkg)
                    // 이 앱의 오버레이 창(배지·플래시·칩)은 앞 화면이 아니다 — 설정·온보딩 화면만 넘긴다.
                    refreshBlockedApp(pkg.takeUnless { it == packageName && event.className?.startsWith("$packageName.ui.") != true })
                    imeDetector.onWindowStateChanged(event)
                    scheduleSoftKeyboardRecheck()
                    retryBadgeIfMissing()
                }
                // 소프트 키보드(IME) 창의 등장/소멸은 주로 이 이벤트로 온다(옵션 ON 일 때만 구독).
                AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                    scheduleSoftKeyboardRecheck()
                    // 분할 화면·창 모드: 다른 쪽 앱을 누르면 앞 앱이 바뀌어도 창 상태 변화 이벤트가 없다 — 누르는 창이 바뀔
                    // 때만(같은 쪽을 계속 누를 땐 안 옴) 앞 화면을 읽어 다시 맞춘다(노드 조회 1회).
                    if (blockedApps.isNotEmpty() && event.windowChanges and AccessibilityEvent.WINDOWS_CHANGE_ACTIVE != 0) {
                        frontPackage()?.let { if (isScreenPkg(it)) lastScreenPkg = it; refreshBlockedApp(it) }
                    }
                }
                AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED -> onSelectionChanged(event)
                // 글자가 실제 편집칸에 들어갔다는 가장 직접적인 신호(포커스 경고 오발동 방지용).
                AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                    val now = SystemClock.uptimeMillis()
                    // 터치 키보드 타수: 바뀐 글자 "수"만 본다(내용은 읽지 않음). 물리 키가 방금 눌렸으면 그 키의 메아리라 세지 않는다.
                    if (typingSpeedOn && now - lastPhysicalTypingAt > PHYSICAL_KEY_ECHO_MS &&
                        InputStats.isTouchKeystroke(event.addedCount, event.removedCount)
                    ) countTypingKey()
                    if (prefs.noFocusEnabled && shouldCheckEditable(now)) {
                        val node = runCatching { event.source }.getOrNull() ?: return@guarded
                        try {
                            markEditableActivity(node, now)
                        } finally {
                            runCatching { node.recycle() }
                        }
                    }
                }
                // 그 외 이벤트 타입은 구독하지 않으므로 명시적으로 무시(SwitchIntDef 경고 해소).
                else -> {}
            }
        }
    }

    /**
     * 선택 변경: 입력 실착 확인과 한영타 판정이 **같은 소스 노드**를 쓴다(노드 IPC 이벤트당 1회).
     * 한영타로 판정되면 [TextSelectionMonitor] 가 노드 소유권을 칩으로 넘기므로 여기서 recycle 하지 않는다.
     */
    private fun onSelectionChanged(event: AccessibilityEvent) {
        val now = SystemClock.uptimeMillis()
        val needMark = shouldCheckEditable(now)
        // 터치 키보드 제외 ON + 소프트 키보드 표시 중 → 한영타 교체 비활성(추가 기능 2).
        val needSel = prefs.replaceEnabled && featuresEnabled()
        if (!needMark && !needSel) return
        val node = runCatching { event.source }.getOrNull() ?: return
        var transferred = false
        try {
            if (needMark) markEditableActivity(node, now)
            if (needSel) transferred = selectionMonitor.onSelectionChanged(node)
        } finally {
            if (!transferred) runCatching { node.recycle() }
        }
    }

    /**
     * 편집 여부 확인(노드 IPC)이 필요한지. 포커스 경고가 꺼져 있으면 노드 접근조차 하지 않고,
     * 켜져 있어도 [EDIT_RECHECK_MS] 안에 이미 확인했으면 생략한다 — 결과와 무관하게 시각을 갱신해
     * 비편집 TextView 스트림에서도 IPC 가 300ms 당 1회로 상한된다.
     */
    private fun shouldCheckEditable(now: Long): Boolean {
        if (!prefs.noFocusEnabled || !featuresEnabled()) return false // 경고가 꺼진 동안(끈 앱·터치 키보드)엔 노드를 안 본다
        if (now - lastEditCheckAt < EDIT_RECHECK_MS) return false
        lastEditCheckAt = now
        return true
    }

    /** 소스 노드가 편집 가능하면 "최근 입력 실착" 시각을 갱신(텍스트 내용은 읽지 않음). */
    private fun markEditableActivity(node: AccessibilityNodeInfo, now: Long) {
        if (runCatching { node.isEditable }.getOrDefault(false)) lastEditableActivityAt = now
    }

    // ---------------------------------------------------------------------
    // 키 이벤트 (Feature 3)
    // ---------------------------------------------------------------------

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        val e = event ?: return false
        if (!initialized) return false
        guarded("onKeyEvent") {
            // 전환 원인 진단(추가 기능 3, 기본 OFF): 아래 isTypingCandidate 는 Shift/Ctrl/Alt 같은
            // 모디파이어 키를 걸러내지만, 진단은 그 모디파이어야말로 필요하므로(One UI 단축키는
            // 대개 모디파이어+문자키 조합) 독립적으로 먼저 기록한다. 배열 쓰기 1회라 저비용.
            // repeatCount > 0(키를 누르고 있어 반복 발생)은 기록하지 않는다 — 안 그러면 아무 키나
            // 길게 누르고 있는 것만으로 짧은 링 버퍼가 반복 이벤트로 가득 차, 그 직후 실제 전환을
            // 일으킨 키가 밀려나 사라진다(2026-09 발견).
            // 하위 옵션(터치 키보드 중 진단 끄기)은 기록 시점(onLanguageChanged)에서만 본다 — 키마다 창 목록 IPC 를 하지 않게.
            if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0 && prefs.diagnosticKeyLoggingEnabled) {
                recordDiagnosticKeyPress(e.keyCode)
            }
            // (Bug 1) 메인(디스패치) 스레드에서는 키 이벤트 속성만 보는 저비용 판정만 동기로 하고 즉시
            // 반환한다. 무거운 포커스 조회(노드 트리 IPC)는 백그라운드 스레드로 넘긴다.
            if (!keyMonitor.isTypingCandidate(e)) return false
            if (typingSpeedOn) {
                lastPhysicalTypingAt = SystemClock.uptimeMillis()
                countTypingKey()
            }
            // 터치 키보드 제외 ON + 소프트 키보드 표시 중 → 포커스 없는 키 입력 경고 비활성(추가 기능 2).
            if (!featuresEnabled()) return false
            // 최근 입력 실착 여부는 메인 스레드에서 저렴하게 스냅샷(타임스탬프 비교)해 백그라운드로 전달.
            val recent = SystemClock.uptimeMillis() - lastEditableActivityAt < RECENT_INPUT_MS
            keyEvalHandler?.post {
                guarded("keyEval") { keyMonitor.handleCandidate(recentEditableActivity = recent) }
            }
        }
        return false // 키 이벤트는 절대 소비하지 않는다
    }

    /**
     * 1차(저비용): 활성 윈도우의 편집 가능한 입력 포커스만 확인. 평가 스레드(HandlerThread)에서
     * 돌므로 여기서 새는 예외는 곧 프로세스 사망이다 — 노드 접근/회수 전부 보호한다.
     */
    private fun hasActiveEditableFocus(): Boolean {
        val root = runCatching { rootInActiveWindow }.getOrNull() ?: return false
        var focus: AccessibilityNodeInfo? = null
        return try {
            focus = runCatching { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
            runCatching { focus?.isEditable == true }.getOrDefault(false)
        } finally {
            // findFocus 가 루트 자신을 돌려주는 경우 이중 recycle 방지.
            if (focus != null && focus !== root) runCatching { focus.recycle() }
            runCatching { root.recycle() }
        }
    }

    /**
     * 2차(백업): 전체 윈도우를 순회해 편집 포커스를 탐색(멀티윈도우/IME 분리 대응).
     * 활성 윈도우가 잠시 비어있을 때 일시적 null 오판을 막기 위한 것으로, 1차가 실패할 때만 호출된다.
     * 회차마다 윈도우/루트/포커스 노드를 try/finally 로 회수해, 중간 예외에도 남은 객체가 누수되지 않는다.
     */
    private fun hasAnyEditableFocus(): Boolean {
        val list = runCatching { windows }.getOrNull() ?: return false
        var found = false
        for (w in list) {
            val win = w ?: continue
            try {
                if (found) continue
                val root = runCatching { win.root }.getOrNull() ?: continue
                try {
                    val node = runCatching { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
                        ?: continue
                    try {
                        if (runCatching { node.isEditable }.getOrDefault(false)) found = true
                    } finally {
                        if (node !== root) runCatching { node.recycle() }
                    }
                } finally {
                    runCatching { root.recycle() }
                }
            } finally {
                runCatching { win.recycle() }
            }
        }
        return found
    }

    override fun onInterrupt() { /* no-op */ }

    // ---------------------------------------------------------------------
    // 기타 시스템 콜백
    // ---------------------------------------------------------------------

    /**
     * 외장 키보드 연결/해제는 보통 [HardwareKeyboardDetector] 의 InputDeviceListener 가 잡지만,
     * 도킹/구성 변경 등 일부 경로에서 키보드 구성이 바뀔 수 있어 백스톱으로 한 번 더 확인한다(추가 기능 2).
     */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!initialized) return
        guarded("onConfigurationChanged") {
            keyboardDetector?.recheck()
            refreshSoftKeyboardState()
            // 회전/화면 크기 변경으로 배지가 새 화면 밖에 남지 않게 보정(화면 밖이면 복구 불가).
            overlay.onScreenChanged()
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (!initialized) return
        // 메모리 압박이면 유휴 캐시(래디얼 메뉴 WebView)를 먼저 내놓는다.
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            guarded("onTrimMemory") { overlay.trimQuickMenuCache() }
        }
    }

    override fun onSharedPreferenceChanged(sp: SharedPreferences?, key: String?) {
        if (!initialized) return
        guarded("onSharedPreferenceChanged") {
            when (key) {
                Prefs.KEY_BADGE_ENABLED -> refreshBadge()
                Prefs.KEY_NOFOCUS_ENABLED -> {
                    syncServiceInfo()
                    syncKeyEvalThread()
                }
                Prefs.KEY_REPLACE_ENABLED -> syncServiceInfo()
                Prefs.KEY_QUICK_MENU_ORDER -> {
                    overlay.setQuickMenuItems(buildQuickMenuItems())
                    // 유휴 캐시된 메뉴 WebView(QUICK_MENU_CACHE_MS=20s)가 옛 순서의 items 를 생성자
                    // val 로 들고 있으므로, 비우지 않으면 순서를 바꾼 직후에도 다음 탭이 스테일 순서로
                    // 열린다.
                    overlay.trimQuickMenuCache()
                }
                // KEY_BADGE_TAP_ACTION 은 handleBadgeTap() 이 탭마다 즉시 읽으므로 별도 처리 불필요.
                // "터치 키보드 제외"를 켜면 현재 소프트 키보드 표시 상태를 즉시 계산해 반영(추가 기능 2).
                Prefs.KEY_EXCLUDE_TOUCH_KEYBOARD -> {
                    syncServiceInfo()
                    syncKeyboardDetector()
                    refreshSoftKeyboardState()
                    refreshBadge()
                    // 윈도우 추적 플래그를 막 켠 직후엔 시스템이 창 목록을 비동기로 채우므로 한 번 더.
                    scheduleSoftKeyboardRecheck()
                }
                Prefs.KEY_BLOCKED_APPS -> { blockedApps = prefs.blockedApps; syncServiceInfo(); refreshBlockedApp() }
                // 감지기 생성/해제 여부만 바뀐다("터치 키보드 제외"와 무관한 독립 옵션).
                Prefs.KEY_KEYBOARD_CONNECT_NOTIFY -> syncKeyboardDetector()
                // 전환 원인 진단(추가 기능 3) 토글 — 키 필터 구독 여부만 바뀐다.
                Prefs.KEY_DIAGNOSTIC_KEY_LOGGING -> syncServiceInfo()
                // 타수 측정(입력 통계) — 키 필터 구독 여부가 바뀐다. 끄는 순간까지 센 것은 저장.
                Prefs.KEY_TYPING_SPEED -> {
                    typingSpeedOn = prefs.typingSpeedEnabled
                    if (!typingSpeedOn) flushTyping()
                    syncServiceInfo()
                }
                // 배지 크기/색/불투명도는 표시 중인 배지에 즉시 재적용(꺼져 있으면 다음 표시 때 반영).
                // ⚠️ 불투명도 키를 빠뜨리면 슬라이더를 움직여도 떠 있는 배지가 다음 언어 전환까지
                // 그대로여서 "설정이 안 먹는다"로 보인다(플래시는 발동 때마다 prefs 를 다시 읽어 불필요).
                Prefs.KEY_BADGE_SIZE, Prefs.KEY_BADGE_BG_COLOR, Prefs.KEY_BADGE_TEXT_COLOR,
                Prefs.KEY_BADGE_BG_OPACITY -> {
                    if (prefs.badgeEnabled && featuresEnabled()) overlay.updateBadge(currentLang)
                }
                // 그 외 설정(플래시 색/속도/횟수, 임계값 등)은 사용 시점에 prefs 에서 즉시 읽으므로 별도 처리 불필요.
            }
        }
    }

    companion object {
        private const val TAG = "kIkI"

        /** 초기화 실패 시 재시도 간격(ms)과 최대 횟수(연결당). */
        private const val INIT_RETRY_MS = 2000L
        private const val INIT_MAX_RETRY = 3

        /**
         * 같은 타입 이벤트를 합쳐 전달하는 최소 간격(ms). XML 의 50 → 100: 타입당 최대 전달률이
         * 초당 20건에서 10건으로 준다. 언어 전환 감지는 이미 150ms 합치기 창이 있어 체감 무변화.
         */
        private const val NOTIFICATION_TIMEOUT_MS = 100L

        /** 타수 측정 값을 저장하는 간격(키마다 쓰지 않는다). */
        private const val TYPING_FLUSH_MS = 30_000L
        /** 물리 키 뒤 이 시간 안의 글자 변경은 그 키의 결과로 본다(저사양 기기의 이벤트 지연 포함). */
        private const val PHYSICAL_KEY_ECHO_MS = 500L
        /** 알림창·볼륨 같은 시스템 UI 는 입력칸을 바꾸지 않으므로 화면 변화로 치지 않는다. */
        private const val SYSTEM_UI_PKG = "com.android.systemui"

        /**
         * 직전 입력 실착으로 "포커스 있음"을 인정하는 시간(ms). 타이핑 중 편집 이벤트 간격을 넉넉히
         * 덮어 오경고를 막되, 입력칸을 떠난 뒤에는 곧 경고가 정상 동작하도록 너무 길지 않게 둔다.
         */
        private const val RECENT_INPUT_MS = 1200L

        /**
         * (Bug 1) 편집 활동 재확인 간격(ms). 이 시간 안에 이미 확인했으면 글자마다 다시
         * `isEditable`(노드 IPC)을 보지 않는다. [RECENT_INPUT_MS] 보다 짧아 "최근 입력 실착" 판정은
         * 그대로 유지하면서 연타 시 IPC 폭주만 줄인다.
         */
        private const val EDIT_RECHECK_MS = 300L

        /** 포커스 조회 결과 캐시 시간(ms). 연타 시 키당 노드 IPC 를 초당 ~7회로 상한. */
        private const val FOCUS_PROBE_CACHE_MS = 150L

        /**
         * IME 창을 '실제 화면 터치 키보드'로 인정하는 최소 면적(화면 전체 면적 대비 비율).
         * 외장 키보드 툴바(전체 폭 × 얇은 높이, 면적 비율 한 자릿수 %)와 실제 터치 키보드(One UI
         * 플로팅/분리형처럼 작아도 가로·세로 모두 상당 부분을 차지해 면적 비율은 15%+) 사이에
         * 여백을 두어 가른다.
         */
        private const val IME_KEYBOARD_MIN_SCREEN_AREA_FRACTION = 0.1f

        /**
         * 윈도우 변경 재평가 디바운스(ms). 이 이벤트는 시스템 전역의 창 생성/소멸마다(팝업·토스트·
         * 다이얼로그·알림 shade …) 오므로, 매번 전체 윈도우 IPC 를 메인 스레드에서 돌면 "터치 키보드
         * 제외" 옵션 사용자에게 체감 지연이 생긴다.
         */
        private const val WINDOWS_CHANGED_DEBOUNCE_MS = 150L

        /**
         * 배지 창 재부착 재시도 최소 간격(ms). 오버레이 권한을 접근성보다 나중에 준 경우를
         * 스스로 복구하되, 권한이 끝내 없을 때 창 전환마다 실패 호출을 반복하지 않게 한다.
         */
        private const val BADGE_RETRY_INTERVAL_MS = 2000L
    }
}
