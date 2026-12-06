package com.langsense.app.ui

import android.app.Activity
import android.view.inputmethod.InputMethodManager

/**
 * 배지 길게 누르기 → 입력기 선택 창. 시스템은 입력 포커스를 가진 창의 앱만 선택 창을 띄우게 한다(Android 9+
 * canShowInputMethodPicker — 아니면 예외 없이 조용히 무시). 배지 창은 포커스를 못 받으므로, 투명한 이 화면이 잠깐
 * 포커스를 받아 선택 창을 띄운 뒤 닫힌다.
 *
 * 닫는 때는 기기마다 다르다(2026-12 확인):
 * - AOSP(에뮬레이터 API 36): 선택 창이 포커스를 가져가고, 그동안 이 화면을 닫으면 선택 창도 닫힌다 → 포커스가 돌아올 때 닫는다.
 * - One UI 9(S25+): 선택 창이 떠도 이 화면은 포커스를 잃었다는 알림을 받지 못해, 기다리면 투명한 화면이 남아 화면이 멈춘 것처럼
 *   보였다. 대신 이 화면을 닫아도 선택 창은 남는다 → 잠깐 뒤에도 포커스를 잃지 않았으면 바로 닫는다.
 */
class ImePickerActivity : Activity() {
    private var shown = false
    private var lostFocus = false

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) {
            if (shown) lostFocus = true
            return
        }
        if (!shown) {
            shown = true
            // 포커스 알림이 입력기 서비스에 닿은 뒤에 불러야 한다(같은 프레임에 부르면 아직 포커스 앱이 아니라 무시됨).
            // 한계: 고정 지연 — 확장: 무시되는 기기가 나오면 지연을 늘리거나 재시도.
            window.decorView.postDelayed({
                if (runCatching { (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showInputMethodPicker() }.isFailure) {
                    finish()
                    return@postDelayed
                }
                // 한계: 포커스 알림을 이만큼만 기다린다 — 확장: 더 늦게 알리는 기기가 나오면 늘린다.
                window.decorView.postDelayed({ if (!lostFocus) finish() }, FOCUS_WAIT_MS)
            }, PICKER_DELAY_MS)
        } else {
            finish() // 선택 창이 닫혀 포커스가 돌아왔다(AOSP).
        }
    }

    private companion object {
        const val PICKER_DELAY_MS = 100L
        const val FOCUS_WAIT_MS = 500L
    }
}
