package com.kosmos.app.feature.splash

import com.kosmos.app.domain.modelrunner.ModelInfo
import com.kosmos.app.domain.modelrunner.ModelLoadState
import com.kosmos.app.domain.modelrunner.ModelRunner
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

/**
 * [SplashViewModelTest]
 * close() 뒤 FileFound 가 방출돼도 스플래시 뷰모델이 백그라운드에서 스스로 warmUp 을 부르지 않음을 고정합니다(0.42.11).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SplashViewModelTest {

    private val testDispatcher = UnconfinedTestDispatcher()
    private val loadStateFlow = MutableStateFlow<ModelLoadState>(ModelLoadState.InitializingEngine)
    private val modelRunner: ModelRunner = mockk(relaxed = true) {
        every { loadState } returns loadStateFlow
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `close 뒤 FileFound 가 방출돼도 뷰모델은 스스로 warmUp 을 호출하지 않는다`() = runTest {
        SplashViewModel(modelRunner)

        loadStateFlow.value = ModelLoadState.FileFound(
            ModelInfo("gemma-4", "/tmp/model.litertlm", "4-e4b", "int4", lastLoadedAt = 1L)
        )
        loadStateFlow.value = ModelLoadState.FileFound(
            ModelInfo("gemma-4", "/tmp/model.litertlm", "4-e4b", "int4", lastLoadedAt = 2L)
        )

        coVerify(exactly = 0) { modelRunner.warmUp() }
    }

    @Test
    fun `명시적 warmUp 과 retry 는 modelRunner warmUp 을 호출한다`() = runTest {
        val viewModel = SplashViewModel(modelRunner)

        viewModel.warmUp()
        viewModel.retry()

        coVerify(exactly = 2) { modelRunner.warmUp() }
    }
}
