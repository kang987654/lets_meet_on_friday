package com.kosmos.app.runtime.gemma

import android.content.Context
import com.kosmos.app.domain.modelrunner.ModelInfo
import com.kosmos.app.domain.modelrunner.ModelLoadState
import com.kosmos.app.runtime.metrics.RuntimeMetricsCollector
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * [GemmaModelRunnerWarmUpGuardTest]
 * 앱이 백그라운드일 때 [GemmaModelRunner.warmUp] 이 파일 탐색·엔진 초기화를 건너뜀을 고정합니다(0.42.11, AGENTS §2-⑥).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GemmaModelRunnerWarmUpGuardTest {

    @Test
    fun `백그라운드 상태에서는 warmUp 이 checkModelFile 과 초기화를 호출하지 않는다`() = runTest {
        val context: Context = mockk(relaxed = true)
        val fileFound = ModelLoadState.FileFound(
            ModelInfo("gemma-4", "/tmp/model.litertlm", "4-e4b", "int4", lastLoadedAt = 1L)
        )
        val runtimeManager: GemmaRuntimeManager = mockk(relaxed = true) {
            every { loadState } returns MutableStateFlow<ModelLoadState>(fileFound)
        }
        val metricsCollector: RuntimeMetricsCollector = mockk(relaxed = true)
        val runner = GemmaModelRunner(
            context = context,
            runtimeManager = runtimeManager,
            metricsCollector = metricsCollector,
            llmDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        runner.isForeground = { false }

        runner.warmUp()

        verify(exactly = 0) { runtimeManager.checkModelFile() }
        verify(exactly = 0) { runtimeManager.setInitializing() }
        verify(exactly = 0) { runtimeManager.setReady(any()) }
    }
}
