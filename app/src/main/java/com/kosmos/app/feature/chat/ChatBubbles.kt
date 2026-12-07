package com.kosmos.app.feature.chat

import com.kosmos.app.feature.splash.splashAnchor
import com.kosmos.app.ui.component.appearOnce
import com.kosmos.app.ui.component.pressScale
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import com.kosmos.app.R
import com.kosmos.app.ui.theme.KosmosShapes
import com.kosmos.app.ui.theme.KosmosTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import com.halilibo.richtext.commonmark.CommonmarkAstNodeParser
import com.halilibo.richtext.markdown.BasicMarkdown
import com.halilibo.richtext.markdown.node.AstCode
import com.halilibo.richtext.markdown.node.AstHardLineBreak
import com.halilibo.richtext.markdown.node.AstImage
import com.halilibo.richtext.markdown.node.AstNode
import com.halilibo.richtext.markdown.node.AstNodeLinks
import com.halilibo.richtext.markdown.node.AstSoftLineBreak
import com.halilibo.richtext.markdown.node.AstText
import com.halilibo.richtext.ui.RichTextScope
import com.halilibo.richtext.ui.material3.RichText
import com.kosmos.app.assistant.orchestrator.AttachedDocumentBlock
import com.kosmos.app.ui.component.kosmosSurface

import android.net.Uri
import androidx.compose.ui.platform.LocalContext
import com.kosmos.app.domain.model.InputType
import com.kosmos.app.domain.model.MessageResult
import com.kosmos.app.feature.chat.result.ChatChip
import com.kosmos.app.feature.chat.result.Evidence
import com.kosmos.app.feature.chat.result.ResultCardState
import com.kosmos.app.feature.chat.result.ResultRow
import com.kosmos.app.feature.splash.SplashAnchor
import com.kosmos.app.ui.component.IconSize
import com.kosmos.app.ui.component.KosmosIcon
import com.kosmos.app.ui.component.TwinkleStars
// [WHY] ChatScreen.kt(1,200여 줄, 12개 컴포저블 동거)를 응집 단위로 분리했다
// (2026-08-15, MVP 감사 refactor-ui) — 순수 이동이며 동작 변경이 없다. 이 파일: 말풍선·구분선·타이핑 표시·첨부 썸네일.

@Composable
internal fun DateSeparator(label: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .height(1.dp)
                .background(KosmosTheme.colors.border)
        )
        Text(
            text = label,
            color = KosmosTheme.colors.textMuted,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 12.dp)
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .height(1.dp)
                .background(KosmosTheme.colors.border)
        )
    }
}
@Composable
fun ChatBubbleUser(
    text: String,
    inputType: InputType = InputType.TEXT,
    onLongPress: () -> Unit = {}
) {
    // [WHY] 첨부 문서는 모델 입력용 구분자째 저장된다 — 원문 대신 접힌 칩으로 그리고 눌러서 펼친다(0.36.0 D6).
    val attachedBody = remember(text) { AttachedDocumentBlock.bodyOrNull(text) }
    var expanded by remember(text) { mutableStateOf(false) }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End
    ) {
        Box(
            modifier = Modifier
                .widthIn(max = 280.dp)
                .splashAnchor(SplashAnchor.BUBBLE)
                .combinedClickable(onClick = { if (attachedBody != null) expanded = !expanded }, onLongClick = onLongPress)
                .background(
                    brush = androidx.compose.ui.graphics.Brush.linearGradient(
                        colors = listOf(KosmosTheme.colors.brandContainer, KosmosTheme.colors.brandContainerEnd)
                    ),
                    shape = UserBubbleShape
                )
                .border(width = 1.dp, color = KosmosTheme.colors.brand.copy(alpha = 0.25f), shape = UserBubbleShape)
                .padding(horizontal = 14.dp, vertical = 12.dp)
        ) {
            Column {
                val inputLabel = when (inputType) {
                    InputType.IMAGE -> R.drawable.ic_ph_image to stringResource(R.string.chat_bubble_attached_image)
                    InputType.VOICE -> R.drawable.ic_ph_microphone to stringResource(R.string.chat_bubble_voice_message)
                    else -> null
                }
                inputLabel?.let { (icon, label) ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        KosmosIcon(icon, contentDescription = null, size = IconSize.inline, tint = KosmosTheme.colors.textMuted, modifier = Modifier.padding(end = 4.dp))
                        Text(text = label, color = KosmosTheme.colors.textMuted, style = MaterialTheme.typography.bodySmall)
                    }
                    Spacer(modifier = Modifier.size(4.dp))
                }
                if (attachedBody != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        KosmosIcon(R.drawable.ic_ph_paperclip, contentDescription = null, size = IconSize.inline, tint = KosmosTheme.colors.textSecondary)
                        Text(
                            text = stringResource(R.string.chat_bubble_attached_doc_chars, attachedBody.length),
                            color = KosmosTheme.colors.textSecondary,
                            style = MaterialTheme.typography.bodySmall
                        )
                        KosmosIcon(
                            if (expanded) R.drawable.ic_ph_caret_up else R.drawable.ic_ph_caret_down,
                            contentDescription = stringResource(if (expanded) R.string.common_collapse else R.string.common_expand),
                            size = IconSize.inline,
                            tint = KosmosTheme.colors.textSecondary
                        )
                    }
                    if (expanded) {
                        Spacer(modifier = Modifier.size(6.dp))
                        Text(text = attachedBody, color = KosmosTheme.colors.textPrimary, style = MaterialTheme.typography.bodySmall)
                    }
                } else {
                    Text(
                        text = text,
                        color = KosmosTheme.colors.textPrimary,
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        }
    }
}
@Composable
fun ChatBubbleAssistant(
    text: String,
    thinkingProcess: String? = null,
    searchUsed: Boolean = false,
    // [WHY] 회수 칩(🧠, 시안 A′ P3 투명성): 이 답변이 과거 에피소드 기억을 참고했음을 표시한다.
    // 기본값 null = 미렌더 — E2E(단독 compose)와 기존 버블 어서션이 그대로 유지된다.
    recallChipLabel: String? = null,
    onRecallChipClick: () -> Unit = {},
    onLongPress: () -> Unit = {},
    // [WHY] 말풍선 재생 버튼(0.29.0 D3) — null 이면 미렌더. 스트리밍 중 말풍선·E2E 단독 compose 는 기본값 그대로.
    isSpeaking: Boolean = false,
    onToggleSpeak: (() -> Unit)? = null,
    // [WHY] 결과 행(0.38.2) — 카드 안 문장 아래. null 이면 글만(옛 메시지·스트리밍·E2E 단독 compose).
    result: ResultCardState? = null,
    onResultClick: (() -> Unit)? = null,
    // [WHY] 상황 칩(0.38.2 M6) — 마지막 비서 답에만 화면이 넘긴다. 읽기 버튼 아래.
    chips: List<ChatChip> = emptyList(),
    onChipClick: (ChatChip) -> Unit = {},
    // [WHY] 방금 생긴 답의 결과 행만 아래에서 올라오며 나타난다(0.38.4 M4) — 스크롤로 다시 보일 때는 움직이지 않는다. 기본 false(E2E 단독 compose 그대로).
    animateResult: Boolean = false
) {
    var isThinkingExpanded by remember { mutableStateOf(false) }
    // [WHY] 지난 대화만 근거인 기억 카드는 카드 자체가 그 대화를 연다 — 제목을 대화 이름으로 두고 안의 "지난 대화:" 줄은 뺀다.
    // 카드·안쪽 줄·행동 칩이 모두 같은 대화로 가는 길이었다(0.38.6 M3 사용자 지적).
    val episodeOnly = result?.kind == MessageResult.Kind.MEMORY_RECALL &&
        result.evidence.firstOrNull()?.kind == Evidence.Kind.CONVERSATION
    // [WHY] 라벨까지 "지난 대화"로, 제목과 같은 말을 하던 근거 줄 "지난 대화에서 찾았어요"는 뺀다(0.38.6 M6 점검 P1).
    val card = if (episodeOnly && recallChipLabel != null) {
        result.copy(label = stringResource(R.string.chat_bubble_past_chat), title = recallChipLabel, evidence = emptyList())
    } else result
    val recallInCard = recallChipLabel != null && result?.kind == MessageResult.Kind.MEMORY_RECALL && !episodeOnly

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Start
    ) {
        Column(
            // [WHY] 결과 행이 있으면 넓힌다 — 값·이름·날짜가 280dp 에서는 꺾였다(0.38.2 M3 렌더). 글만 있는 답은 그대로.
            modifier = Modifier.widthIn(max = if (card != null) 340.dp else 280.dp)
        ) {
            if (thinkingProcess != null) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .kosmosSurface(
                            backgroundColor = KosmosTheme.colors.surfaceSunk,
                            shape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp, bottomStart = 0.dp, bottomEnd = 0.dp)
                        )
                        .clickable(role = androidx.compose.ui.semantics.Role.Button) { isThinkingExpanded = !isThinkingExpanded }
                        .padding(horizontal = 14.dp, vertical = 8.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        KosmosIcon(R.drawable.ic_ph_lightbulb, contentDescription = null, size = IconSize.inline, tint = KosmosTheme.colors.textSecondary, modifier = Modifier.padding(end = 6.dp))
                        Text(
                            text = stringResource(if (isThinkingExpanded) R.string.chat_bubble_thinking_hide else R.string.chat_bubble_thinking_show),
                            color = KosmosTheme.colors.textSecondary,
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                }
                
                if (isThinkingExpanded) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .kosmosSurface(
                                backgroundColor = KosmosTheme.colors.surface,
                                shape = RoundedCornerShape(0.dp)
                            )
                            .padding(horizontal = 14.dp, vertical = 10.dp)
                    ) {
                        Text(
                            text = thinkingProcess,
                            color = KosmosTheme.colors.textMuted,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }

            val shape = if (thinkingProcess != null) {
                RoundedCornerShape(topStart = 0.dp, topEnd = 0.dp, bottomStart = 4.dp, bottomEnd = 18.dp)
            } else {
                RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp, bottomStart = 4.dp, bottomEnd = 18.dp)
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .splashAnchor(SplashAnchor.BUBBLE)
                    .kosmosSurface(shape = shape)
                    .combinedClickable(onClick = {}, onLongClick = onLongPress)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                CompositionLocalProvider(
                    androidx.compose.material3.LocalContentColor provides KosmosTheme.colors.textPrimary
                ) {
                    ProvideTextStyle(
                        value = MaterialTheme.typography.bodyLarge.copy(color = KosmosTheme.colors.textPrimary)
                    ) {
                        RichText {
                            SyncMarkdown(text)
                        }
                    }
                }
                if (card != null) {
                    Box(Modifier.appearOnce(animateResult)) { ResultRow(card, onClick = onResultClick) }
                    if (card.evidence.isNotEmpty()) {
                        androidx.compose.material3.HorizontalDivider(color = KosmosTheme.colors.border)
                        card.evidence.forEachIndexed { index, line ->
                            EvidenceLine(line)
                            // [WHY] 회수 칩을 근거 줄로 접는다 — 카드 밖 칩과 근거 줄이 같은 "어디서 찾았나"를 두 번 말했다(사용자 지적, 0.38.2 M3).
                            if (index == 0 && recallInCard) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable(
                                            role = androidx.compose.ui.semantics.Role.Button,
                                            onClickLabel = stringResource(R.string.chat_bubble_open_conversation_cd),
                                            onClick = onRecallChipClick
                                        )
                                        .padding(vertical = 2.dp)
                                ) {
                                    KosmosIcon(R.drawable.ic_ph_chat_text, contentDescription = null, size = 16.dp, tint = KosmosTheme.colors.brandText, modifier = Modifier.padding(end = 8.dp))
                                    Text(
                                        stringResource(R.string.chat_bubble_past_chat_with_label, recallChipLabel),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = KosmosTheme.colors.brandText,
                                        // 큰 글자에서 날짜가 말줄임에 잘렸다(0.38.6 M6 점검) — 두 줄까지. 끝 화살표는 따로 그려 혼자 넘어가지 않는다.
                                        maxLines = 2,
                                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    KosmosIcon(R.drawable.ic_ph_caret_right, contentDescription = null, size = 16.dp, tint = KosmosTheme.colors.brandText)
                                }
                            }
                        }
                    }
                }
            }

            // [WHY] 이 답변이 네트워크로 나갔는지를 사용자가 볼 수 있어야 한다. 프라이버시
            // 우선 원칙에서 웹 검색은 토글로 명시 허용하는 동작이므로, 실제로 쓰인 턴을
            // 표시하지 않으면 토글의 의미가 절반만 남는다.
            if (searchUsed) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 14.dp, top = 4.dp)) {
                    KosmosIcon(R.drawable.ic_ph_globe, contentDescription = null, size = 16.dp, tint = KosmosTheme.colors.textMuted, modifier = Modifier.padding(end = 4.dp))
                    Text(
                        text = stringResource(R.string.chat_bubble_wiki_referenced),
                        color = KosmosTheme.colors.textMuted,
                        style = MaterialTheme.typography.labelSmall
                    )
                }
            }

            // 회수 칩 — searchUsed 표기와 같은 원칙: 답변의 출처(기억)를 보이게 한다. 기억 카드가 있으면 카드 근거 줄로 들어간다.
            if (recallChipLabel != null && !recallInCard && !episodeOnly) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .padding(start = 14.dp, top = 4.dp)
                        .minimumInteractiveComponentSize()
                        .kosmosSurface(shape = KosmosShapes.full)
                        .clickable(role = androidx.compose.ui.semantics.Role.Button, onClick = onRecallChipClick)
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    KosmosIcon(R.drawable.ic_ph_clock_counter_clockwise, contentDescription = null, size = 16.dp, tint = KosmosTheme.colors.textSecondary, modifier = Modifier.padding(end = 4.dp))
                    Text(
                        text = stringResource(R.string.chat_bubble_past_chat_with_label, recallChipLabel),
                        color = KosmosTheme.colors.textSecondary,
                        style = MaterialTheme.typography.labelSmall
                    )
                }
            }

            if (onToggleSpeak != null) {
                // [WHY] 보이는 크기는 36 — 답마다 붙어 48 이면 대화가 위아래로 늘어진다(0.38.3 사용자 지적). 누르는 영역은 Compose 가 48 까지 넓힌다(minimumTouchTargetSize).
                IconButton(onClick = onToggleSpeak, modifier = Modifier.size(36.dp)) {
                    Icon(
                        painter = painterResource(id = if (isSpeaking) R.drawable.ic_ph_stop_fill else R.drawable.ic_ph_speaker_high),
                        contentDescription = stringResource(if (isSpeaking) R.string.chat_bubble_stop_reading_cd else R.string.chat_bubble_read_aloud_cd),
                        // 답마다 반복되는 아이콘이라 한 단계 옅게 — 읽는 중일 때만 진하게(impeccable 점검 P3).
                        tint = if (isSpeaking) KosmosTheme.colors.brandText else KosmosTheme.colors.textMuted.copy(alpha = 0.6f),
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            if (chips.isNotEmpty()) {
                ChatChipRow(chips, onChipClick, Modifier.padding(top = 4.dp))
            }
        }
    }
}
/**
 * 기억 카드의 근거 한 줄 — 아이콘으로 출처 종류를 보이고, 메모와 다른 값이 있었다는 줄은 옅은 주의 면으로 따로 띄운다(0.38.2 M7b).
 */
@Composable
private fun EvidenceLine(line: Evidence) {
    val colors = KosmosTheme.colors
    val conflict = line.kind == Evidence.Kind.CONFLICT
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = if (conflict) {
            Modifier.fillMaxWidth().background(colors.warningText.copy(alpha = 0.10f), KosmosShapes.sm).padding(horizontal = 10.dp, vertical = 8.dp)
        } else Modifier
    ) {
        val icon = when (line.kind) {
            Evidence.Kind.NOTE -> R.drawable.ic_ph_note
            Evidence.Kind.CONVERSATION -> R.drawable.ic_ph_chat_text
            Evidence.Kind.CONFLICT -> R.drawable.ic_ph_warning_circle
            Evidence.Kind.DOCUMENT -> R.drawable.ic_ph_file_text
        }
        KosmosIcon(icon, contentDescription = null, size = 16.dp, tint = if (conflict) colors.warningText else colors.textMuted, modifier = Modifier.padding(end = 8.dp))
        Text(line.text, style = MaterialTheme.typography.labelMedium, color = if (conflict) colors.textPrimary else colors.textSecondary)
    }
}

/**
 * 상황 칩 줄(0.38.2 M6) — 알약 모양 면, 진한 하늘 글자. 넘치면 다음 줄로.
 */
@Composable
private fun ChatChipRow(
    chips: List<ChatChip>,
    onChipClick: (ChatChip) -> Unit,
    modifier: Modifier = Modifier
) {
    androidx.compose.foundation.layout.FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        chips.forEach { chip ->
            val source = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .pressScale(source)
                    .clip(KosmosShapes.full)
                    .kosmosSurface(shape = KosmosShapes.full)
                    .clickable(interactionSource = source, indication = androidx.compose.material3.ripple(), role = androidx.compose.ui.semantics.Role.Button) { onChipClick(chip) }
                    .padding(start = if (chip.icon != null) 12.dp else 14.dp, end = 14.dp, top = 8.dp, bottom = 8.dp)
            ) {
                chip.icon?.let {
                    KosmosIcon(it, contentDescription = null, size = 16.dp, tint = KosmosTheme.colors.brandText, modifier = Modifier.padding(end = 6.dp))
                }
                Text(text = chip.label, color = KosmosTheme.colors.brandText, style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
fun TypingIndicator() {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Start
    ) {
        // [WHY] 응답 대기도 비서 카드와 같은 모양(받은 쪽 아래 모서리 4) — 곧 그 자리에 답 카드가 온다(0.38.2 M7).
        Box(
            modifier = Modifier
                .kosmosSurface(shape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp, bottomStart = 4.dp, bottomEnd = 18.dp))
        ) {
            TwinkleStars()
        }
    }
}
/**
 * 첨부 이미지 썸네일 (C-4).
 * [WHY] 외부 이미지 로딩 라이브러리를 추가하지 않고, `inSampleSize` 다운샘플 디코딩을
 * IO 디스패처에서 수행해 메인 스레드 부담과 메모리 사용을 함께 억제한다.
 */
@Composable
internal fun AttachmentThumbnail(uri: Uri, sizeDp: Int = 48) {
    val context = LocalContext.current
    val density = androidx.compose.ui.platform.LocalDensity.current
    val targetPx = remember(sizeDp) { with(density) { sizeDp.dp.roundToPx() } }

    val bitmap by androidx.compose.runtime.produceState<android.graphics.Bitmap?>(null, uri, targetPx) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                context.contentResolver.openInputStream(uri)?.use {
                    android.graphics.BitmapFactory.decodeStream(it, null, bounds)
                }
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= targetPx && bounds.outHeight / (sample * 2) >= targetPx) {
                    sample *= 2
                }
                val options = android.graphics.BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = android.graphics.Bitmap.Config.RGB_565
                }
                context.contentResolver.openInputStream(uri)?.use {
                    android.graphics.BitmapFactory.decodeStream(it, null, options)
                }
            }.getOrNull()
        }
    }

    Box(
        modifier = Modifier
            .size(sizeDp.dp)
            .clip(KosmosShapes.sm)
            .background(KosmosTheme.colors.surfaceSunk)
    ) {
        bitmap?.let {
            androidx.compose.foundation.Image(
                bitmap = it.asImageBitmap(),
                contentDescription = stringResource(R.string.chat_bubble_attached_image_cd),
                contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}

/** 사용자 말풍선 모양 — 오른쪽 아래 모서리만 뾰족하다. */
private val UserBubbleShape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp, bottomEnd = 4.dp, bottomStart = 18.dp)

/**
 * 마크다운을 **같은 프레임에** 파싱해 그립니다 — 라이브러리의 `Markdown` 은 `produceState(null)` 로 파싱해 첫 프레임이 비어 있다.
 *
 * [WHY] 긴 답 말풍선이 처음 그려질 때 169px(빈 말풍선)였다가 다음 프레임에 4,500px 로 커져, 원문 이동이 정렬한 뒤 reverseLayout 목록이
 * 바닥 기준으로 자리를 지키며 목표를 화면 위로 밀어냈다(0.41.11 휴대폰 단계 로그). 파싱은 어차피 메인 스레드(produceState 도 같은 디스패처)라 비용은 같다.
 */
@Composable
internal fun RichTextScope.SyncMarkdown(content: String) {
    val parser = remember { CommonmarkAstNodeParser() }
    val ast = remember(content) { stripMarkdownImages(parser.parse(content)) }
    BasicMarkdown(astNode = ast)
}

/**
 * 마크다운 AST 에서 이미지 노드([AstImage])를 대체 글자([AstText])로 치환합니다.
 *
 * [WHY] 모델 답에 `![x](https://...)` 가 들어 있으면 화면에 그리는 순간 외부 요청이 나갈 수 있다(0.42.11, ADR-040).
 * 빌드 의존성에서 Coil 네트워크 모듈을 빼는 구조 차단과 함께, 빈 128dp 상자가 남지 않도록 AST 에서도 이미지를 걷어낸다.
 */
internal fun stripMarkdownImages(root: AstNode): AstNode {
    fun collectPlainText(node: AstNode, out: StringBuilder) {
        when (val type = node.type) {
            is AstText -> out.append(type.literal)
            is AstCode -> out.append(type.literal)
            is AstSoftLineBreak, is AstHardLineBreak -> out.append(' ')
            else -> Unit
        }
        var child = node.links.firstChild
        while (child != null) {
            collectPlainText(child, out)
            child = child.links.next
        }
    }

    fun cloneWithoutImages(src: AstNode, parent: AstNode?): AstNode {
        val type = src.type
        if (type is AstImage) {
            val alt = StringBuilder().also { collectPlainText(src, it) }.toString().trim()
            val label = alt.ifEmpty { type.title.trim() }
            return AstNode(AstText(label), AstNodeLinks(parent = parent))
        }
        val copy = AstNode(type, AstNodeLinks(parent = parent))
        var prev: AstNode? = null
        var child = src.links.firstChild
        while (child != null) {
            val childCopy = cloneWithoutImages(child, copy)
            if (prev == null) {
                copy.links.firstChild = childCopy
            } else {
                prev.links.next = childCopy
                childCopy.links.previous = prev
            }
            prev = childCopy
            child = child.links.next
        }
        copy.links.lastChild = prev
        return copy
    }

    return cloneWithoutImages(root, null)
}
