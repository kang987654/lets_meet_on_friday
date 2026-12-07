package com.kosmos.app.runtime.gemma

import android.content.Context
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ActivationDataType
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.SpeculativeDecodingConfig
import android.util.Log
import com.kosmos.app.core.common.AppError
import com.kosmos.app.core.common.AppResult
import com.kosmos.app.core.common.Constants
import com.kosmos.app.core.common.runCatchingCancellable
import com.kosmos.app.domain.model.ChatMessage
import com.kosmos.app.domain.modelrunner.ConversationResetEvent
import com.kosmos.app.domain.modelrunner.ModelLoadState
import com.kosmos.app.domain.modelrunner.ModelRunner
import com.kosmos.app.domain.modelrunner.ChatPrompt
import com.kosmos.app.domain.modelrunner.ModelToolCall
import com.kosmos.app.domain.modelrunner.ModelTurn
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import javax.inject.Inject
import javax.inject.Singleton
import com.kosmos.app.di.LLMDispatcher
import com.kosmos.app.runtime.metrics.RuntimeMetricsCollector
import com.kosmos.app.BuildConfig

/**
 * 엔진 설정을 조립합니다. 챗·비전은 넘겨받은 백엔드를 쓰고 **오디오는 CPU 고정**입니다.
 *
 * [WHY] 순수 함수로 꺼내 둔다 — 인라인일 때 `audioBackend` 누락을 어떤 테스트도 잡지 못했다(음성 테스트는 ModelRunner 를
 * 목으로 가려 바로 그 설정을 검증하지 못했다). 이제 설정 자체를 단언할 수 있다.
 *
 * [WHY] 오디오는 **CPU 여야 한다** — GPU 면 엔진 생성이 실패한다(exp23). 비전은 양쪽 다 되므로 넘겨받은 백엔드를 쓴다.
 * `cacheDir` 은 CPU 폴백에도 넘긴다(아니면 폴백 기기가 매번 커널 캐시를 다시 만든다). `maxNumTokens`·`maxNumImages` 를
 * 명시하는 이유는 [Constants.ENGINE_MAX_TOKENS]·[Constants.MAX_IMAGES_PER_TURN].
 *
 * [WHY] GPU 는 텍스트 디코더 활성화를 **FP32** 로 — 기본 FP16 은 문맥이 깊어지면 숫자를 깨뜨린다(ADR-021, 기기 대조군 2,300토큰부터
 * 깨짐). FP32 는 기기 2,966토큰까지 온전, 비용은 생성 −5%·긴 입력 처리 +4~5초·PSS +0.6GB(ADR-029). CPU 는 기본값을 쓴다.
 */
internal fun buildEngineConfig(
    modelPath: String,
    backend: Backend,
    cacheDir: String
): EngineConfig = EngineConfig(
    modelPath = modelPath,
    backend = backend,
    visionBackend = backend,
    audioBackend = Backend.CPU(),
    maxNumTokens = Constants.ENGINE_MAX_TOKENS,
    maxNumImages = Constants.MAX_IMAGES_PER_TURN,
    cacheDir = cacheDir,
    activationDataType = if (backend is Backend.GPU) ActivationDataType.FLOAT32 else null
)

/**
 * [GemmaModelRunner]
 * Google Edge LiteRT-LM을 사용하여 온디바이스 Gemma 모델(LLM)을 실행하는 런타임 클래스입니다.
 *
 * ### Architecture Context
 * - **Layer**: Runtime / Infra
 * - **Dependencies**: [GemmaRuntimeManager], [RuntimeMetricsCollector], LiteRT Engine
 *
 * ### Key Flow
 * 1. [warmUp] 만 엔진을 초기화한다(GPU → 실패 시 CPU). 실패는 [ModelLoadState.Error] 로 내린다.
 * 2. 턴마다 뮤텍스 안에서 준비 상태를 재확인하고, [decideConversation] 판정으로 대화를 재사용/재생성
 * 3. 입력(텍스트·이미지·오디오)을 보내 스트리밍 또는 단일 추론, 무활동 감시로 행을 끊는다
 * 4. 추론 전후 발열 게이트·메트릭 기록 — 진단 로그는 [RuntimeDiagnostics], 설정 조립은 ConversationPolicy.kt
 */
@Singleton
class GemmaModelRunner @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val runtimeManager: GemmaRuntimeManager,
    private val metricsCollector: RuntimeMetricsCollector,
    @LLMDispatcher private val llmDispatcher: CoroutineDispatcher
) : ModelRunner {

    companion object {
        // [WHY] 방출 지점(getOrCreateConversation)이 suspend 가 아니라 tryEmit 이 수신자 유무와
        // 무관하게 성공할 여유가 필요하다. 넘쳐 유실되면 catch-up 이 DB 상태로 복원한다.
        private const val RESET_EVENT_BUFFER = 16

        // [WHY] 무활동 감시의 점검 주기. 타임아웃(INFERENCE_INACTIVITY_TIMEOUT_MS)보다 충분히
        // 짧기만 하면 되고, 짧을수록 Default 디스패처를 자주 깨운다.
        private const val WATCHDOG_TICK_MS = 1_000L

        // [WHY] 0 이어도 한 토큰을 쓰고 멈췄다(exp66d) — 같은 동작이면 의도가 드러나는 1.
        private const val PREFILL_ONLY_TOKENS = 1
    }

    override val loadState: StateFlow<ModelLoadState> = runtimeManager.loadState

    private val _conversationResets =
        MutableSharedFlow<ConversationResetEvent>(extraBufferCapacity = RESET_EVENT_BUFFER)
    override val conversationResets: SharedFlow<ConversationResetEvent> = _conversationResets

    private var engine: Engine? = null
    private var conversation: Conversation? = null
    // [WHY] 엔진을 올릴 때 한 번 정한다 — GPU 엔진만 값이 있다([MtpMode.resolve], 0.41.1). 엔진과 수명이 같다.
    private var speculative: SpeculativeDecodingConfig? = null
    // 엔진을 올린 시각 — 폭주 진단 기록에 "올린 뒤 얼마나 지났나"를 남긴다(0.42.4).
    @Volatile private var engineReadyAt: Long = 0L
    private var cachedKey: ConversationKey? = null

    // [WHY] 화면에서 고친 사실(알림 미룸 등)은 DB 히스토리에만 있다 — 살아 있는 대화를 재사용하면 모델이 옛 값을 안다(0.38.2 M4, 사용자 결정).
    // 다음 사용자 턴에서 한 번 다시 만든다. 툴 회신 턴은 그대로 이어 간다(턴 중간에 문맥을 바꾸면 회신이 엉뚱한 대화로 간다).
    @Volatile private var conversationStale = false
    private val deferRestoreDepth = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var pendingConversationRestore = false

    override fun invalidateConversation() {
        conversationStale = true
        pendingConversationRestore = false
    }

    // [WHY] 툴 회신 직전(같은 턴 안)에 부른다 — 턴 사이에 대화가 바뀌지 않으므로 생성 잠금 없이 읽는다. 다시 만들 대화(stale)는 지금 KV 가 아니다.
    override suspend fun currentKvTokens(): Int? =
        if (conversationStale) null else conversation?.let { c -> runCatching { c.getTokenCount() }.getOrNull() }

    override fun beginDeferRestore() {
        deferRestoreDepth.incrementAndGet()
    }

    // [WHY] 복원 자체는 여기서 하지 않는다(0.41.7 M3) — 묶음이 끝까지 돌았으면 신호만 보내 대화 미리 준비가 입력이 멎은 뒤 되살린다.
    // 취소·중단된 묶음은 신호를 보내지 않지만 표시는 남아, 다음 미리 준비나 다음 채팅 턴이 치른다.
    override suspend fun endDeferRestore(restore: Boolean) {
        val depth = deferRestoreDepth.decrementAndGet().coerceAtLeast(0)
        if (depth > 0) return
        if (restore && pendingConversationRestore && !conversationStale && loadState.value is ModelLoadState.Ready) {
            _conversationRestoreNeeded.tryEmit(Unit)
        }
    }

    private val _conversationRestoreNeeded = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    override val conversationRestoreNeeded: Flow<Unit> = _conversationRestoreNeeded

    // [WHY] 지금 send 중인 대화(캐시 채팅이든 oneShot 이든)와 사용자 취소. cancel() 은 뮤텍스 밖에서 불린다.
    private val cancellation = TurnCancellation<Conversation> { it.cancelProcess() }

    override fun clearPendingCancel() = cancellation.clearPending()

    // [WHY] llmDispatcher(limitedParallelism(1))는 suspension point에서 코루틴이 교차될 수 있어
    // 단독으로는 상호배제가 아니다. 엔진/대화 수명주기(초기화·생성·해제)는 뮤텍스로 직렬화한다.
    private val lifecycleMutex = Mutex()
    private val closeScope = CoroutineScope(SupervisorJob() + llmDispatcher)

    // [WHY] 감시는 llmDispatcher 에 둘 수 없다 — limitedParallelism(1)이라 네이티브 호출이
    // 그 스레드를 점유하면(정확히 우리가 감시하려는 상황) 감시 코루틴이 영영 실행되지 않는다.
    private val watchdogScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * 추론 무활동 감시 — [Constants.INFERENCE_INACTIVITY_TIMEOUT_MS] 동안 토큰이 오지 않으면
     * `cancelProcess()` 로 생성을 끊습니다.
     *
     * [WHY] 타임아웃 기준의 근거는 [Constants.INFERENCE_INACTIVITY_TIMEOUT_MS].
     *
     * [WHY] `withTimeout` 이 아니라 감시 + `cancelProcess` 인 이유: 블로킹 JNI 호출은 코루틴
     * 취소에 협조하지 않아 `withTimeout` 은 그 스레드를 풀지 못한다. `cancelProcess` 는 취소
     * 버튼이 쓰는 네이티브 자체의 중단 경로라(뮤텍스도 잡지 않는다) 행 중인 생성을 실제로
     * 끊을 수 있는 유일한 수단이다.
     *
     * [WHY] 사용자 취소와의 구분: 둘 다 cancelProcess 로 끝나지만 `timedOut` 은 이 감시만
     * 세우므로, 사용자 취소는 지금처럼 부분 응답 보존으로, 타임아웃은 오류+재시도로 갈린다.
     */
    private inner class InferenceWatchdog(conversation: Conversation) {
        private val lastActivity = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
        @Volatile
        var timedOut = false
            private set
        private val job = watchdogScope.launch {
            while (true) {
                delay(WATCHDOG_TICK_MS)
                val idleMs = System.currentTimeMillis() - lastActivity.get()
                if (idleMs > Constants.INFERENCE_INACTIVITY_TIMEOUT_MS) {
                    timedOut = true
                    Log.w("GemmaModelRunner", "추론 무활동 ${idleMs}ms — cancelProcess 로 중단")
                    runCatching { conversation.cancelProcess() }
                    break
                }
            }
        }

        fun beat() = lastActivity.set(System.currentTimeMillis())
        fun stop() = job.cancel()
    }

    override suspend fun generate(
        prompt: ChatPrompt,
        onToken: ((String) -> Unit)?
    ): AppResult<ModelTurn> = runTurn(prompt, onToken, "추론 중 알 수 없는 오류 발생") {
        emptyList()
    }

    override suspend fun generateWithImage(
        prompt: ChatPrompt,
        imageBytes: ByteArray,
        onToken: ((String) -> Unit)?
    ): AppResult<ModelTurn> = runTurn(prompt, onToken, "멀티모달 추론 중 오류 발생") {
        // [WHY] 이미지를 텍스트보다 앞에 넣는다 — 마지막 토큰이 텍스트여야 응답 품질이 안정적이다.
        listOf(
            Content.ImageBytes(imageBytes),
            Content.Text(prompt.currentInput)
        )
    }

    /**
     * [WHY] `currentInput` 이 비어 있으면 **텍스트 파트를 아예 붙이지 않는다.** 전사에 지시 문장을 함께 보내면 무음
     * 오디오에서 모델이 그 지시문을 그대로 되읊고, 앱은 그것을 사용자 메시지로 저장해 답한다(exp16, PRD EC3). 되읊을
     * 대상을 없애면 무음은 빈 결과가 된다.
     */
    override suspend fun generateWithAudio(
        prompt: ChatPrompt,
        audioPath: String,
        onToken: ((String) -> Unit)?
    ): AppResult<ModelTurn> = runTurn(prompt, onToken, "음성 추론 중 오류 발생") {
        buildList {
            add(Content.AudioFile(audioPath))
            if (prompt.currentInput.isNotBlank()) {
                add(Content.Text(prompt.currentInput))
            }
        }
    }

    /**
     * 세 진입점(텍스트/이미지/오디오)의 공통 추론 흐름입니다.
     *
     * @param extraContents 비어 있으면 [ChatPrompt.currentInput] 을 텍스트로 보낸다.
     */
    private suspend fun runTurn(
        prompt: ChatPrompt,
        onToken: ((String) -> Unit)?,
        failureMessage: String,
        extraContents: () -> List<Content>
    ): AppResult<ModelTurn> = withContext(llmDispatcher) {
        if (loadState.value !is ModelLoadState.Ready) {
            return@withContext AppResult.Failure(AppError.ModelNotReady("Model is not ready"))
        }

        try {
            lifecycleMutex.withLock {
                // [WHY] 상태 검사를 뮤텍스 **안에서** 다시 한다 — 밖에서 Ready 를 본 뒤 기다리는 사이 close()(onStop)가
                // 엔진을 해제할 수 있다. 여기서 다시 로드하면 백그라운드 3.6GB 로드다(AGENTS §2-⑥). 초기화는 warmUp 만.
                val readyEngine = engine
                if (loadState.value !is ModelLoadState.Ready || readyEngine == null) {
                    return@withLock AppResult.Failure(AppError.ModelNotReady("Engine released"))
                }

                // [WHY] 임계 발열(≥48°C) 시 추론을 진행하면서 감사 로그만 남기던 문제 수정 —
                // 사전 조건 실패면 실제로 추론을 중단하고 오류를 반환한다.
                val preconditionResult = metricsCollector.checkPreconditions()
                if (preconditionResult is AppResult.Failure) {
                    return@withLock AppResult.Failure(preconditionResult.error)
                }
                // [WHY] 턴 사이에 누른 중지 — 이 채팅 턴을 시작하지 않고 빈 부분 응답으로 끝낸다. 툴 회신 턴이면 KV 에 회신 없는
                // 호출이 남으므로 캐시 대화도 버린다(다음 턴은 DB 히스토리로 다시 만든다).
                if (!prompt.oneShot && cancellation.consumePending()) {
                    discardCachedConversation()
                    return@withLock AppResult.Success(ModelTurn("", emptyList()))
                }
                if (!prompt.oneShot) pendingConversationRestore = false
                metricsCollector.handleCooldownIfNecessary()
                metricsCollector.recordStart()
                val startTime = System.currentTimeMillis()

                val currentConversation = getOrCreateConversation(readyEngine, prompt)
                // [WHY] 채팅 턴의 첫 send 가 대화 상태를 다시 올린다 — 미뤄 둔 복원은 이제 필요 없다(0.41.7 M3).
                if (!prompt.oneShot) pendingConversationRestore = false
                val outgoing = buildMessage(prompt, extraContents())
                cancellation.begin(currentConversation)
                var userCancelled = false
                var turnFailed = true

                // [WHY] 툴 회신 턴은 재생성이 금지된 턴이라(0.8.5 가드) 어떤 예산 검사도 거치지
                // 않고 KV 에 얹힌다 — 초과가 일어난다면 바로 이 지점이다. 직전 값을 남겨야
                // 턴 종료 값과의 델타로 "툴 응답 + 생성이 실제로 몇 토큰을 먹었는지"가 나온다.
                if (prompt.toolResponse != null) RuntimeDiagnostics.logKvUsage("툴 회신 직전", currentConversation)

                val watchdog = InferenceWatchdog(currentConversation)

                // [WHY] 부수 계산용 임시 대화는 여기서 반드시 닫는다. 캐시하지 않으므로 이
                // 시점을 놓치면 네이티브 자원이 그대로 샌다.
                try {
                if (onToken != null) {
                    val finalResponse = StringBuilder()
                    val toolCalls = mutableListOf<ModelToolCall>()
                    var error: Throwable? = null
                    // [WHY] 네이티브가 토큰 하나당 메시지 하나를 보내므로, 이 수가 곧 생성 토큰
                    // 수다. 상단 상태 표시의 tok/s 가 여기서 나온다 (ADR-015).
                    var tokenCount = 0

                    try {
                        // [WHY] **토큰 유실 방지.** `sendMessageAsync` 는 callbackFlow 인데 네이티브 콜백이 `trySend` 의
                        // 반환값을 버린다(0.14.0 바이트코드 확인). 기본 용량 64 가 차면 토큰이 예외도 로그도 없이 사라져
                        // 글자가 빠진다("2015년 10월" → "205년 10"). 무한 버퍼를 끼워 네이티브 채널이 넘치지 않게 한다.
                        currentConversation.sendMessageAsync(outgoing, thinkingConfig = THINKING_OFF)
                            .buffer(kotlinx.coroutines.channels.Channel.UNLIMITED)
                            .collect { message ->
                                yield() // CPU 점유율 양보 (UI 스레드 기아 방지)
                                watchdog.beat()
                                collectToolCalls(message, toolCalls)
                                val token = message.textContent()
                                if (token.isNotEmpty()) {
                                    onToken.invoke(token)
                                    finalResponse.append(token)
                                    tokenCount++
                                }
                            }
                    } catch (e: Exception) {
                        // [WHY] **이 코루틴 자신이 취소된 경우만** 되던진다. 사용자 취소는
                        // cancelProcess 로 네이티브 스트림을 끊는 것이라(부분 응답 보존, ChatViewModel
                        // .cancelGeneration) 그 끝남이 어떤 예외로 오든 여기서 흡수해야 한다 —
                        // 반면 viewModelScope 취소 같은 진짜 코루틴 취소를 Failure 로 바꾸면 호출자가
                        // 취소된 줄 모르고 오류 말풍선을 DB 에 쓴다.
                        currentCoroutineContext().ensureActive()
                        error = e
                    }
                    userCancelled = cancellation.end(currentConversation)

                    metricsCollector.recordEnd(System.currentTimeMillis() - startTime, tokenCount)
                    if (!prompt.oneShot) RuntimeDiagnostics.logKvUsage("턴 종료", currentConversation)
                    RuntimeDiagnostics.logBenchmark(prompt, currentConversation)

                    // [WHY] 타임아웃 판정이 스트리밍 오류보다 먼저다 — cancelProcess 가 수집을
                    // 예외로 끝낼 수 있는데, 그 예외를 일반 추론 오류로 보고하면 "다시 시도해
                    // 주세요" 대신 원인 불명의 실패로 보인다.
                    if (watchdog.timedOut) {
                        AppResult.Failure(AppError.ModelInferenceTimeout(System.currentTimeMillis() - startTime))
                    } else if (userCancelled) {
                        // [WHY] 사용자 취소는 네이티브가 CANCELLED 예외로 끝내든 조용히 끝내든 받은 만큼을 답으로 남긴다.
                        // 끊긴 툴 호출은 인자가 덜 왔을 수 있어 버린다.
                        turnFailed = false
                        AppResult.Success(ModelTurn(finalResponse.toString(), emptyList()))
                    } else if (error != null) {
                        AppResult.Failure(AppError.ModelInferenceError(error.message ?: "스트리밍 중 에러 발생"))
                    } else {
                        turnFailed = false
                        // [WHY] 비스트리밍과 달리 빈 결과를 실패로 바꾸지 않는다 — 사용자 취소가
                        // 첫 토큰 전에 끊으면 정상적으로 빈 부분 응답이 되고, 그 처리(빈 말풍선을
                        // 안 남김)는 BaseAgent 의 몫이다.
                        val text = finalResponse.toString()
                        RuntimeDiagnostics.logTurn(prompt, text, toolCalls)
                        AppResult.Success(ModelTurn(text, toolCalls))
                    }
                } else {
                    // [WHY] runCatching 인 이유 — 감시가 cancelProcess 를 부르면 이 블로킹 호출이
                    // 예외로 끝날 수 있고, 그것을 바깥 catch 로 흘리면 Timeout 이 아니라 일반
                    // 추론 오류로 둔갑한다. 비스트리밍은 토큰 신호가 없어 무활동 = 총시간이다.
                    val sendResult = runCatching {
                        currentConversation.sendMessage(outgoing, thinkingConfig = THINKING_OFF, maxOutputToken = prompt.maxOutputTokens)
                    }
                    userCancelled = cancellation.end(currentConversation)
                    if (watchdog.timedOut) {
                        metricsCollector.recordEnd(System.currentTimeMillis() - startTime)
                        return@withLock AppResult.Failure(
                            AppError.ModelInferenceTimeout(System.currentTimeMillis() - startTime)
                        )
                    }
                    val message = sendResult.getOrThrow()
                    val toolCalls = mutableListOf<ModelToolCall>()
                    collectToolCalls(message, toolCalls)
                    val messageText = message.textContent()

                    metricsCollector.recordEnd(System.currentTimeMillis() - startTime)
                    if (!prompt.oneShot) RuntimeDiagnostics.logKvUsage("턴 종료", currentConversation)
                    RuntimeDiagnostics.logBenchmark(prompt, currentConversation)

                    // [WHY] 출력 상한에 닿은 채팅 밖 추론은 실패로 — 정상 출력의 몇 배라 닿았다면 폭주다([OneShotLimits], 0.42.4). 그 순간의 상태를 남긴다.
                    val cap = prompt.maxOutputTokens
                    val decoded = RuntimeDiagnostics.decodedTokens(currentConversation)
                    if (cap != null && decoded != null && decoded >= cap - 1) {
                        RuntimeDiagnostics.recordRunaway(context, prompt, currentConversation, speculative?.toString(), System.currentTimeMillis() - engineReadyAt, messageText)
                        return@withLock AppResult.Failure(AppError.ModelInferenceError("출력이 상한(${cap}토큰)에 닿았어요"))
                    }

                    // [WHY] 텍스트가 비어도 툴 호출만 온 턴은 정상이다 — 모델이 말 없이 곧바로
                    // 툴을 부르는 경우가 흔하다. 둘 다 비었을 때만 실패로 본다.
                    if (messageText.isNotEmpty() || toolCalls.isNotEmpty()) {
                        turnFailed = false
                        RuntimeDiagnostics.logTurn(prompt, messageText, toolCalls)
                        AppResult.Success(ModelTurn(messageText, toolCalls))
                    } else {
                        AppResult.Failure(AppError.ModelInferenceError("답이 비어 있어요(글자·툴 호출 없음)"))
                    }
                }
                } finally {
                    watchdog.stop()
                    cancellation.end(currentConversation)
                    if (prompt.oneShot) {
                        runCatching { currentConversation.close() }
                        // [WHY] 부수 대화를 돌리면 엔진이 채팅 대화 상태를 다시 올리는 비용이 그 대화의 첫 호출에 붙는다(exp65: PC 1.1초,
                        // 실기기 3.3~3.5초 — 0.39.0 M1). 다음 사용자 턴에서 치르지 않게 미리 되살려 두되, **지금 바로 하지 않는다** —
                        // 입력과 상관없이 GPU 를 3초 넘게 붙잡아 입력이 멈췄다(0.41.7 M0). 표시만 남기고 신호를 보내면 대화 미리 준비가
                        // 입력이 멎은 뒤 [prepareConversation] 에서 되살린다(0.41.7 M3). deferRestore 묶음 안이면 묶음 끝에 한 번만 신호.
                        if (!conversationStale && conversation != null) {
                            pendingConversationRestore = true
                            if (deferRestoreDepth.get() == 0) _conversationRestoreNeeded.tryEmit(Unit)
                        }
                    } else if (turnFailed || userCancelled || watchdog.timedOut) {
                        // [WHY] 취소를 맞은 대화는 이후 send 가 전부 즉시 "Task cancelled" 다(exp57 A, 0.38.6 M0 실기기 결함).
                        // 실패한 대화도 네이티브 상태를 알 수 없다 — 다음 턴은 DB 히스토리로 새로 만든다.
                        discardCachedConversation()
                    }
                }
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            AppResult.Failure(AppError.ModelInferenceError("$failureMessage: ${e.message}"))
        }
    }

    override suspend fun prepareConversation(prompt: ChatPrompt) = withContext(llmDispatcher) {
        if (prompt.oneShot || loadState.value !is ModelLoadState.Ready) return@withContext
        try {
            lifecycleMutex.withLock {
                // [WHY] 새 요청이 시작됐으면(호출자가 이 코루틴을 취소) 손대지 않는다 — 툴 호출과 그 회신 사이에 대화를 바꾸면 회신이
                // 엉뚱한 대화로 간다(0.8.5). 잠금을 바로 얻는 경로는 취소를 보지 않으므로 여기서 본다.
                currentCoroutineContext().ensureActive()
                val readyEngine = engine
                if (loadState.value !is ModelLoadState.Ready || readyEngine == null) return@withLock
                // [WHY] 발열 한도면 미리 하지 않는다 — 다음 턴이 지금처럼 만든다.
                if (metricsCollector.checkPreconditions() is AppResult.Failure) return@withLock
                val last = prompt.history.lastOrNull()?.takeIf { it.role == ChatMessage.Role.ASSISTANT }
                val before = conversation
                // [WHY] 마지막 비서 답을 빼고 만든 뒤 모델 메시지로 보낸다 — 대화 생성은 문법 준비뿐이고 히스토리는 첫 send 에서 읽히므로(exp66b),
                // 이 send 가 프리필을 지금 치른다. 출력 상한 1 이라 한 토큰 쓰고 멈춘다(그 한 토큰은 KV 에 남는다 — 회귀 세트로 확인, exp66d·e).
                val built = getOrCreateConversation(readyEngine, if (last != null) prompt.copy(history = prompt.history.dropLast(1)) else prompt)
                if (built === before) {
                    // [WHY] 그대로 쓸 대화인데 부수 추론(oneShot)이 엔진을 썼으면 지금 대화 상태를 되살린다 — 다음 질문이 3초 넘게 치르지 않게.
                    // 미리 준비는 입력이 멎은 뒤에만 돌므로 이 GPU 일도 입력과 겹치지 않는다(0.41.7 M3, 예전에는 oneShot 직후 바로 했다).
                    if (pendingConversationRestore) {
                        runCatching { built.getTokenCount() }
                        pendingConversationRestore = false
                        Log.d("GemmaModelRunner", "대화 복원(미리 준비)")
                    }
                    return@withLock
                }
                pendingConversationRestore = false
                if (last == null) return@withLock
                cancellation.begin(built)
                val sent = runCatching {
                    built.sendMessage(Message.model(Contents.of(Content.Text(last.content))), thinkingConfig = THINKING_OFF, maxOutputToken = PREFILL_ONLY_TOKENS)
                }
                // [WHY] 실패·중지 맞은 대화는 상태를 알 수 없다 — 버리면 다음 턴이 지금처럼 DB 기록으로 만든다.
                if (cancellation.end(built) || sent.isFailure) discardCachedConversation()
                else Log.d("GemmaModelRunner", "대화 미리 준비: 히스토리 ${prompt.history.size}개")
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            Log.w("GemmaModelRunner", "대화 미리 준비 실패 — 다음 턴이 만든다: ${e.message}")
        }
    }

    private fun Message.textContent(): String =
        contents.contents
            .filterIsInstance<Content.Text>()
            .joinToString("") { it.text }

    private fun buildMessage(
        prompt: ChatPrompt,
        extras: List<Content>
    ): Message {
        // [WHY] 툴 실행 결과는 사용자 발화가 아니라 **TOOL 역할 메시지**로 보내야 모델 템플릿의
        // 역할과 맞는다. Contents 오버로드는 무조건 Message.user 로 감싸므로(바이트코드 확인)
        // 여기서 직접 Message.tool 로 감싼다 — 공식 문서의 수동 툴 호출 예제와 같은 형태다.
        prompt.toolResponse?.let { response ->
            return Message.tool(
                Contents.of(
                    Content.ToolResponse(response.name, response.resultJson)
                )
            )
        }
        if (extras.isNotEmpty()) {
            return Message.user(Contents.of(*extras.toTypedArray()))
        }
        return Message.user(
            Contents.of(Content.Text(prompt.currentInput))
        )
    }

    /**
     * [WHY] 스트리밍 중 같은 툴 호출이 여러 메시지에 걸쳐 반복 노출될 수 있으므로 이름+인자로
     * 중복을 제거한다.
     */
    private fun collectToolCalls(
        message: Message,
        into: MutableList<ModelToolCall>
    ) {
        message.toolCalls.forEach { call ->
            val mapped = ModelToolCall(
                name = KosmosToolDeclarations.canonicalName(call.name),
                // [WHY] 인자 키도 선언과 같은 snake_case 로 도착한다(start_time 등). executor 는
                // camelCase 를 읽으므로 여기서 되돌리지 않으면 인자가 통째로 유실된다.
                args = call.arguments.mapKeys { (key, _) -> KosmosToolDeclarations.camelArgName(key) }
            )
            if (into.none { it.name == mapped.name && it.args == mapped.args }) {
                into += mapped
            }
        }
    }

    override suspend fun cancel() {
        // [WHY] cancelProcess는 진행 중 스트리밍을 중단시키기 위한 호출이므로 뮤텍스를 잡지 않는다
        // (생성 본문이 뮤텍스를 보유 중이어도 취소가 가능해야 함).
        // [WHY] 지금 돌고 있는 대화만 끊는다(oneShot 음성 전사 포함). 쉬는 캐시 대화를 끊으면 아무것도 멈추지 않는다(exp57 B).
        cancellation.requestCancel()
    }

    /** [WHY] 뮤텍스 안에서만 부른다. 닫기 전에 비우는 이유는 [getOrCreateConversation] 과 같다. */
    private fun discardCachedConversation() {
        val existing = conversation
        conversation = null
        cachedKey = null
        pendingConversationRestore = false
        existing?.let { runCatching { it.close() } }
    }

    override fun close() {
        // [WHY] 메인 스레드에서 네이티브 close를 직접 부르면 진행 중 추론과 경합(use-after-free)하고
        // blocking으로 ANR 위험이 있다. 진행 중 생성에 취소를 요청한 뒤, LLM 디스패처에서
        // 뮤텍스로 직렬화하여(현재 생성 종료 후) 해제한다.
        runCatching { cancellation.activeConversation()?.cancelProcess() }
        closeScope.launch {
            lifecycleMutex.withLock {
                runCatching { conversation?.close() }
                conversation = null
                runCatching { engine?.close() }
                engine = null
                cachedKey = null
                pendingConversationRestore = false
                // [WHY] 해제 직후 상태를 사실(파일은 있고 엔진은 없음 = FileFound)로 되돌린다 — Ready 로 두면 재진입한
                // 스플래시가 warmUp 을 건너뛰어 "엔진 준비 중"이 영원히 멈춘다.
                runtimeManager.checkModelFile()
            }
        }
    }

    // [WHY] 백그라운드에서 모델을 로드하지 않는다(AGENTS §2-⑥, 0.42.11).
    // 단위 테스트에서 전경/백그라운드를 제어할 수 있도록 교체 가능한 판정으로 둔다.
    internal var isForeground: () -> Boolean = {
        runCatching {
            ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        }.getOrDefault(true)
    }

    override suspend fun warmUp() {
        if (!isForeground()) return
        runtimeManager.checkModelFile() // Re-check file existence in case user just added it
        val currentState = runtimeManager.loadState.value
        if (currentState is ModelLoadState.FileFound) {
            runtimeManager.setInitializing()
            // [WHY] Dispatchers.IO에서 초기화하면 llmDispatcher의 첫 generate와 이중 초기화 경합이
            // 발생해 Engine이 누수된다. 동일 디스패처 + 뮤텍스로 직렬화한다.
            // [WHY] 실패는 예외가 아니라 상태(ModelLoadState.Error)로 내린다 — 호출자(lifecycleScope)로 새면 앱이 죽고
            // 스플래시의 "다시 시도" 경로가 성립하지 않는다.
            val initialized = runCatchingCancellable {
                withContext(llmDispatcher) {
                    lifecycleMutex.withLock {
                        // [WHY] 뮤텍스 대기 사이 백그라운드로 내려갔을 수 있다 — 로드하지 않고 FileFound 로 되돌린다(0.42.11).
                        if (!isForeground()) {
                            runtimeManager.checkModelFile()
                            return@withLock
                        }
                        ensureInferenceInitialized(currentState.modelInfo.modelPath)
                        // [WHY] 초기화 도중 백그라운드로 내려갔다면 Ready 를 방출하지 않고 즉시 해제한다(§2-⑥).
                        if (!isForeground()) {
                            runCatching { conversation?.close() }
                            conversation = null
                            runCatching { engine?.close() }
                            engine = null
                            cachedKey = null
                            pendingConversationRestore = false
                            runtimeManager.checkModelFile()
                            return@withLock
                        }
                        // [WHY] setReady 를 뮤텍스 안에서 호출한다 — 뮤텍스 밖이면 close() 의 checkModelFile() 과 경합해
                        // 엔진이 null 인데 상태만 Ready 로 남을 수 있다(0.42.11).
                        if (engine != null) {
                            runtimeManager.setReady(currentState.modelInfo)
                        }
                    }
                }
            }
            initialized.onFailure { e ->
                Log.e("GemmaModelRunner", "Engine initialization failed on every backend", e)
                runtimeManager.setError(AppError.ModelLoadFailed("엔진 초기화 실패: ${e.message}"))
            }
        }
    }

    @OptIn(com.google.ai.edge.litertlm.ExperimentalApi::class)
    private fun ensureInferenceInitialized(modelPath: String) {
        if (engine == null) {
            // [WHY] 네이티브 로그는 기본 억제라 제약 디코딩 문법 실패 같은 결정적 진단이 남지 않는다 — 디버그 빌드만 INFO 로
            // 연다(릴리스는 토큰 단위 INFO 가 필요한 로그를 밀어낸다).
            val severity = if (BuildConfig.DEBUG) {
                com.google.ai.edge.litertlm.LogSeverity.INFO
            } else {
                com.google.ai.edge.litertlm.LogSeverity.ERROR
            }
            runCatching { Engine.setNativeMinLogSeverity(severity) }
            val cacheDir = context.cacheDir.absolutePath
            // [WHY] 에뮬레이터는 PC GPU 로 초기화·프리필까지 되지만 토큰 샘플러가 OpenCL 을 찾다 생성에서 매번 실패한다(런타임에 샘플러
            // 백엔드 설정은 없다) — 초기화 실패에만 걸리는 아래 CPU 폴백이 구제하지 못하므로 처음부터 CPU 로 간다(0.39.0 M2, CHANGELOG 0.20.2).
            // [WHY] 턴마다 첫 토큰 시간·프리필/디코드 속도를 진단 로그로 — MTP 모드별 휴대폰 실측(0.41.1 M2)의 근거. 디버그만.
            runCatching { ExperimentalFlags.enableBenchmark = BuildConfig.DEBUG }
            speculative = null
            if (runningOnEmulator) {
                engine = Engine(buildEngineConfig(modelPath, Backend.CPU(), cacheDir)).also { it.initialize() }
                Log.d("GemmaModelRunner", "Engine initialized with CPU backend (emulator)")
                return
            }
            var gpuEngine: Engine? = null
            try {
                gpuEngine = Engine(buildEngineConfig(modelPath, Backend.GPU(), cacheDir))
                gpuEngine.initialize()
                engine = gpuEngine
                val mtp = MtpMode.resolve(gpu = true, debug = BuildConfig.DEBUG, debugDir = context.getExternalFilesDir(null))
                speculative = mtp?.toConfig()
                engineReadyAt = System.currentTimeMillis()
                Log.d("GemmaModelRunner", "Engine initialized with GPU backend (mtp=$mtp)")
            } catch (e: Exception) {
                Log.e("GemmaModelRunner", "Failed to initialize GPU backend, falling back to CPU", e)
                // [WHY] 초기화에 실패한 GPU 엔진도 네이티브 핸들을 쥐고 있을 수 있다 — 버리기 전에 닫는다.
                runCatching { gpuEngine?.close() }
                val fallbackEngine = Engine(buildEngineConfig(modelPath, Backend.CPU(), cacheDir))
                fallbackEngine.initialize()
                engine = fallbackEngine
                Log.d("GemmaModelRunner", "Engine initialized with CPU backend")
            }
        }
    }

    // [WHY] ExperimentalFlags(제약 디코딩 전역 플래그)가 @ExperimentalApi 다 — 툴 호출 형식 강제에
    // 필수라 감수한다. 버전 상향마다 존재 여부를 컴파일이 검증해 준다.
    @OptIn(com.google.ai.edge.litertlm.ExperimentalApi::class)
    private fun getOrCreateConversation(currentEngine: Engine, prompt: ChatPrompt): Conversation {
        // [WHY] 부수 계산(음성 전사, 일정 요약)은 시스템 지시와 sessionId 가 채팅과 다르므로,
        // 캐시된 대화에 섞으면 재사용 판정이 깨져 채팅 전체가 다시 프리필된다(ADR-010).
        // 캐시를 **건드리지 않고** 임시 대화를 만들어 돌려준다 — 호출자가 닫는다.
        if (prompt.oneShot) return currentEngine.createConversation(oneShotConversationConfig(prompt, speculative))

        val existing = conversation
        val stale = conversationStale && prompt.toolResponse == null
        if (stale) conversationStale = false
        // [WHY] 키를 비워 넘기면 재생성(리셋 사유 없음 — 주제가 끝난 사건이 아니라 에피소드 경계가 아니다).
        var observedTokens: Int? = null
        val decision = decideConversation(cachedKey.takeIf { existing != null && !stale }, prompt) {
            val tokens = existing?.getTokenCount() ?: 0
            RuntimeDiagnostics.warnIfOverCeiling(tokens)
            observedTokens = tokens
            tokens
        }
        if (decision is ConversationDecision.Reuse && existing != null) return existing

        // [WHY] 리셋 이벤트를 밖으로 낸다 (ADR-022 — 예산 리셋이 에피소드 경계 후보).
        // tryEmit — 이 함수는 suspend 가 아니고, 수신자가 없거나 느려도 리셋 자체를 막으면 안 된다.
        (decision as? ConversationDecision.Recreate)?.resetReason?.let { reason ->
            _conversationResets.tryEmit(ConversationResetEvent(prompt.sessionId, reason))
        }

        // [WHY] 닫기 **전에** 캐시를 비운다 — close 뒤 생성이 던지면 필드가 닫힌 네이티브 객체를 가리켜 다음 턴이 그것을
        // 재사용한다(use-after-free).
        conversation = null
        cachedKey = null
        existing?.let { runCatching { it.close() } }

        // [WHY] 이 플래그가 툴 스키마로부터 FST 문법을 만들어 모델 출력을 호출 구문으로 강제한다.
        // 근거는 **우리 실측**이다 — 선언만으로는 4B 모델이 호출 형식을 지키지 못해 `toolCalls` 가
        // 비었다(0.8.0 실기기). 켠 상태에서 자릿수가 깨지지 않는 것도 확인했다(exp15·exp22 36/36).
        // `ConversationConfig` 필드가 아니라 생성 시점에만 읽히는 전역이다.
        ExperimentalFlags.enableConversationConstrainedDecoding = prompt.enabledTools.isNotEmpty()
        val createStartedAt = System.currentTimeMillis()
        val newConversation = try {
            currentEngine.createConversation(chatConversationConfig(prompt, speculative))
        } finally {
            ExperimentalFlags.enableConversationConstrainedDecoding = false
        }
        val cause = when {
            existing == null -> "first"
            stale -> "stale"
            else -> (decision as? ConversationDecision.Recreate)?.resetReason?.name ?: "session"
        }
        RuntimeDiagnostics.logConversationCreated(prompt, newConversation, cause, observedTokens, System.currentTimeMillis() - createStartedAt)
        conversation = newConversation
        cachedKey = ConversationKey.of(prompt)
        return newConversation
    }
}
