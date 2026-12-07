package com.kosmos.app.feature.splash

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kosmos.app.domain.modelrunner.ModelLoadState
import com.kosmos.app.domain.modelrunner.ModelRunner
import com.kosmos.app.domain.startup.StartupProgress
import com.kosmos.app.domain.startup.StartupStage
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * 시작 화면 — 엔진 상태와 엔진 Ready 뒤의 시작 단계(0.41.7 M2)를 화면에 내린다.
 */
@HiltViewModel
class SplashViewModel @Inject constructor(
    private val modelRunner: ModelRunner,
    startupProgress: StartupProgress = StartupProgress.NONE
) : ViewModel() {
    val loadState: StateFlow<ModelLoadState> = modelRunner.loadState

    /** 엔진 Ready 뒤 채팅을 열기 전의 단계 — [StartupStage.running] 이면 아직 채팅으로 가지 않는다. */
    val startupStage: StateFlow<StartupStage> = startupProgress.stage

    // [WHY] init 에서 loadState 를 무조건 구독하지 않는다 — 앱을 내리면 close()→FileFound 가 방출돼
    // 백그라운드에서 3.6GB 모델을 다시 올리는 구멍이 생겼다(0.42.11, AGENTS §2-⑥).
    // 화면이 보일 때(STARTED)의 자동 로드는 SplashScreen 의 LaunchedEffect 와 ModelWarmUpObserver 가 맡는다.
    fun warmUp() {
        viewModelScope.launch {
            modelRunner.warmUp()
        }
    }

    fun retry() = warmUp()
}
