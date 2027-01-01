// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.SolNextApp
import ai.sol.next.skydive.SolOfficialSkydiveService
import ai.sol.next.skydive.SolOfficialSkydiveState
import ai.sol.next.skydive.SolUniversalSkydiveService
import ai.sol.next.skydive.SolUniversalSkydiveState
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import ai.sol.next.i18n.solTr
import ai.sol.next.skydive.SkydiveControlStatus
import ai.sol.next.skydive.SkydiveLiveHead
import android.view.KeyEvent
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlin.math.roundToInt

private enum class LiveTool { TYPE, LISTEN, MUTED, END, FOLD, SEND, ERASE }

@Composable
private fun VoiceTool(
    icon: LiveTool, label: String, tint: Color, active: Boolean = false, action: () -> Unit,
) {
    IconButton(onClick = action, modifier = Modifier.size(48.dp).semantics { contentDescription = label }) {
        Box(Modifier.size(34.dp).clip(CircleShape)
            .background(if (active) tint.copy(alpha = .13f) else Color.Transparent),
            contentAlignment = Alignment.Center) {
            Canvas(Modifier.size(22.dp)) {
                val u = size.width / 24f
                val stroke = Stroke(1.8f*u, cap = StrokeCap.Round)
                fun line(x: Float,y: Float,x2: Float,y2: Float) =
                    drawLine(tint, Offset(x*u,y*u), Offset(x2*u,y2*u), stroke.width, cap = StrokeCap.Round)
                fun rect(x: Float,y: Float,w: Float,h: Float,r: Float) =
                    drawRoundRect(tint,Offset(u*x,u*y),Size(u*w,u*h),
                        androidx.compose.ui.geometry.CornerRadius(r*u,r*u),style = stroke)
                when(icon) {
                    LiveTool.LISTEN, LiveTool.MUTED -> {
                        rect(9f,2f,6f,13f,3f)
                        drawArc(tint,0f,180f,false,Offset(5*u,4*u),Size(14*u,15*u),style=stroke)
                        line(12f,19f,12f,22f)
                        if(icon == LiveTool.MUTED) line(3f,3f,21f,21f)
                    }
                    LiveTool.TYPE -> {
                        rect(1.5f,4.5f,21f,15f,3f)
                        for(y in listOf(9f,12.5f)) for (i in 0..4)
                            drawCircle(tint,.95f*u,Offset((5.2f+i*3.4f)*u,y*u))
                        line(8f,16f,16f,16f)
                    }
                    LiveTool.FOLD -> { line(6f,6f,18f,18f); line(18f,6f,6f,18f) }
                    LiveTool.END -> {
                        drawArc(tint,202f,136f,false,Offset(2*u,7*u),Size(20*u,21*u),style=Stroke(3.5f*u,cap=StrokeCap.Round))
                        line(3f,13f,6f,12f);line(18f,12f,21f,13f)
                    }
                    LiveTool.SEND -> { line(12f,4f,12f,20f);line(5f,11f,12f,4f);line(19f,11f,12f,4f) }
                    LiveTool.ERASE -> {
                        line(3f,14f,13f,4f);line(13f,4f,21f,12f);line(21f,12f,13f,20f)
                        line(3f,14f,9f,20f);line(9f,20f,21f,20f);line(8f,9f,16f,17f)
                    }
                }
            }
        }
    }
}

/** Same control size and artwork as the independent system window. The text field is a
 * live steering input. It never rewrites the conversation editor or its attachments. */
@Composable
internal fun LiveVoiceControls(
    status: SkydiveControlStatus,
    dark: Boolean,
    muted: Boolean,
    caption: String,
    notice: String = "",
    onStop: () -> Unit,
    onEnd: () -> Unit,
    onMute: (() -> Boolean)? = null,
    onSend: ((String) -> Boolean)? = null,
    onClear: (() -> Boolean)? = null,
    onEditing: (Boolean) -> Unit = {},
    extra: (@Composable RowScope.() -> Unit)? = null,
) {
    var expanded by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf("") }
    var side by remember { mutableFloatStateOf(0f) }
    var shift by remember { mutableFloatStateOf(0f) }
    val ink = if(dark) Color(0xfff4f6fa) else Color(0xff15161a)
    val card = if(dark) Color(0xf826282e) else Color(0xf9fbfbfd)
    val blue = if(dark) Color(0xff91c8ff) else Color(0xff0969df)
    val red = if(dark) Color(0xffff8885) else Color(0xffcf302e)
    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = remember { FocusRequester() }
    val cannotMute = solTr("当前语音服务无法暂停收音，可点挂断结束语音","This voice service can’t mute. End the call to stop listening.")
    val cannotSend = solTr("会话暂不可用，已保留文字","Session unavailable. Text kept.")
    val lastStopped by rememberUpdatedState(onStop)
    val lastEdit by rememberUpdatedState(onEditing)
    fun write(value: Boolean) {
        editing = value
        lastEdit(value)
        if (!value) keyboard?.hide()
    }
    fun fold() {
        if(editing) write(false)
        expanded=false
    }
    fun send() {
        if(draft.isBlank()) return
        if(onSend?.invoke(draft) == true) { draft = ""; fold() }
        else Toast.makeText(context,cannotSend,Toast.LENGTH_SHORT).show()
    }
    DisposableEffect(Unit) { onDispose { lastEdit(false) } }
    BackHandler(enabled=expanded) { if (editing) write(false) else fold() }
    val showTools by rememberUpdatedState<() -> Unit>({ if(expanded) fold() else expanded = true })
    val windowSize = remember { mutableIntStateOf(0) }
    BoxWithConstraints(Modifier.fillMaxWidth().statusBarsPadding().padding(top=6.dp),
        contentAlignment=Alignment.TopCenter) {
        val density=LocalDensity.current
        val room = ((constraints.maxWidth-windowSize.intValue) / 2f - with(density){8.dp.toPx()}).coerceAtLeast(0f)
        val move by rememberUpdatedState<(Float,Boolean) -> Unit>({ delta, end ->
            if(end) {
                if(room>0f && delta!=0f) {
                    val x=(side * room + delta) / room
                    side=when { x < -.5f -> -1f; x > .5f -> 1f;else -> 0f }
                }
                shift=0f
            } else shift=delta
        })
        val openDesc=solTr("查看通话控制，拖动可移动", "Show controls or drag to move")
        val label=if(status==SkydiveControlStatus.LISTENING && !muted)
            solTr("正在聆听","Listening") else solTr(status.spoken,status.label)
        val stopLabel=when(status) {
            SkydiveControlStatus.ACTING,SkydiveControlStatus.THINKING -> solTr("停止任务","Stop task")
            SkydiveControlStatus.SPEAKING -> solTr("停止朗读","Stop reading")
            else -> solTr("停止","Stop")
        }
        AndroidView(factory={ host ->
            SkydiveLiveHead(host).apply {
                setOnClickListener { showTools() }
                stop.setOnClickListener { lastStopped() }
                addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
                    windowSize.intValue=right-left
                }
                gestures { dx, end -> move(dx,end) }
            }
        }, update={ head ->
            head.contentDescription="$label · $openDesc"
            head.stop.contentDescription=stopLabel
            head.display(status,muted)
        }, modifier=Modifier.wrapContentSize().offset {
            IntOffset((side * room + shift).coerceIn(-room,room).roundToInt(),0)
        })
        if (expanded) {
            Surface(shape = RoundedCornerShape(24.dp),color=card,contentColor=ink,
                shadowElevation=6.dp, modifier=Modifier.padding(top=91.dp,start=10.dp,end=10.dp)
                    .widthIn(max=356.dp)) {
                Column(horizontalAlignment=Alignment.CenterHorizontally,modifier=Modifier.padding(4.dp)) {
                    if (caption.isNotBlank()) Text(caption,fontSize=13.sp,lineHeight=18.sp,
                        color=ink.copy(alpha=.85f), maxLines=2, overflow=TextOverflow.Ellipsis,
                        modifier=Modifier.padding(horizontal=12.dp,vertical=6.dp))
                    if (extra!=null) Row(verticalAlignment=Alignment.CenterVertically,
                        horizontalArrangement=Arrangement.Center, content=extra)
                    Row(verticalAlignment=Alignment.CenterVertically) {
                        if (onSend!=null) VoiceTool(LiveTool.TYPE, solTr("打字","Type"), if(editing) blue else ink,editing) { write(!editing) }
                        if (onMute!=null) VoiceTool(if(muted) LiveTool.MUTED else LiveTool.LISTEN,
                            if(muted) solTr("开麦","Unmute") else solTr("静音","Mute"),if(muted) red else ink,muted) {
                            if (!onMute()) Toast.makeText(context,cannotMute,Toast.LENGTH_SHORT).show()
                        }
                        if (onClear!=null) VoiceTool(LiveTool.ERASE,solTr("清除标注","Clear marks"),ink) { onClear() }
                        VoiceTool(LiveTool.END,solTr("结束通话","End voice"),red,true,onEnd)
                        VoiceTool(LiveTool.FOLD,solTr("最小化","Minimize"),ink) { fold() }
                    }
                    if(editing) {
                        LaunchedEffect(Unit) { focus.requestFocus(); keyboard?.show() }
                        Row(Modifier.padding(4.dp).clip(RoundedCornerShape(19.dp)).background(ink.copy(alpha=.06f))
                            .padding(start=12.dp),verticalAlignment=Alignment.CenterVertically) {
                            BasicTextField(value=draft,onValueChange={if(it.length<=2000)draft=it},
                                singleLine=true, keyboardOptions=KeyboardOptions(imeAction=ImeAction.Send),
                                keyboardActions=KeyboardActions(onSend={send()}),
                                textStyle=TextStyle(fontSize=16.sp,color=ink),cursorBrush=SolidColor(blue),
                                modifier=Modifier.weight(1f).focusRequester(focus).onPreviewKeyEvent {
                                    val key=it.nativeKeyEvent
                                    if (key.action == KeyEvent.ACTION_DOWN && key.keyCode == KeyEvent.KEYCODE_ESCAPE) {
                                        write(false); true
                                    } else false
                                },decorationBox={ inner ->
                                    Box { if(draft.isEmpty()) Text(solTr("补充指令","Type a message"),fontSize=15.sp,color=ink.copy(alpha=.53f))
                                        inner() }
                                })
                            VoiceTool(LiveTool.SEND,solTr("发送","Send"),if(draft.isBlank())ink.copy(alpha=.38f) else blue) { send() }
                        }
                    }
                }
            }
        } else if(notice.isNotBlank()) {
            Surface(onClick={expanded=true},color=card,contentColor=ink,shadowElevation=2.dp,
                modifier=Modifier.padding(top=93.dp,start=14.dp,end=14.dp).widthIn(max=308.dp),shape=RoundedCornerShape(16.dp)) {
                Text(notice,fontSize=13.sp,lineHeight=18.sp,maxLines=3,overflow=TextOverflow.Ellipsis,
                    modifier=Modifier.padding(vertical=8.dp,horizontal=14.dp))
            }
        }
    }
}

private data class LiveStatus(
    val caption: String, val muted: Boolean, val voice: Boolean, val session: String?,
    val phase: SkydiveControlStatus,
)

private fun SolOfficialSkydiveState.summary() = LiveStatus(statusText, muted, voiceMode, activeSlotId,
    when {
        connecting -> SkydiveControlStatus.STARTING
        !voiceMode -> SkydiveControlStatus.ACTING
        muted -> SkydiveControlStatus.MUTED
        else -> SkydiveControlStatus.LISTENING
    })

private fun SolUniversalSkydiveState.summary() = LiveStatus(statusText, muted, voiceMode, activeSlotId,
    SkydiveControlStatus.resolve(voiceMode, muted, busy, voicePhase))

/** A level update only invalidates the waveform. Don't redraw the editor on every microphone frame. */
@Composable
internal fun LiveScreenVoiceControls(
    app: SolNextApp, official: Boolean, dark: Boolean, extra: @Composable RowScope.() -> Unit,
) {
    val updates = remember(official) {
        if (official) SolOfficialSkydiveService.state.map { it.summary() }.distinctUntilChanged()
        else SolUniversalSkydiveService.state.map { it.summary() }.distinctUntilChanged()
    }
    val status by updates.collectAsState(initial = if (official)
        SolOfficialSkydiveService.state.value.summary() else SolUniversalSkydiveService.state.value.summary())
    val peer = if (official) SolOfficialSkydiveService.active else null
    val local = if (!official) SolUniversalSkydiveService.active else null
    val current = {
        if (official) peer != null && SolOfficialSkydiveService.active === peer &&
            SolOfficialSkydiveService.state.value.activeSlotId == status.session
        else local != null && SolUniversalSkydiveService.active === local &&
            SolUniversalSkydiveService.state.value.activeSlotId == status.session
    }
    key(official, peer, local, status.session) {
        LiveVoiceControls(
            status = status.phase, dark = dark, muted = status.muted, caption = status.caption,
            onStop = {
                if (current()) {
                    if (official) peer?.stopCurrentTask() else local?.stopCurrentTask()
                }
            },
            onEnd = {
                if (official && peer === SolOfficialSkydiveService.active) SolOfficialSkydiveService.stop(app)
                if (!official && local === SolUniversalSkydiveService.active) SolUniversalSkydiveService.stop(app)
            },
            onMute = if (status.voice) ({
                val ready = current()
                if (ready) {
                    if (official) SolOfficialSkydiveService.setMuted(!SolOfficialSkydiveService.state.value.muted)
                    else SolUniversalSkydiveService.setMuted(!SolUniversalSkydiveService.state.value.muted)
                }
                ready
            }) else null,
            onSend = { text ->
                current() && (if (official) peer?.submitLiveText(text) else local?.submitLiveText(text)) == true
            },
            onClear = {
                current() && (if (official) peer?.clearLiveInk() else local?.clearLiveInk()) == true
            },
            extra = extra,
        )
    }
}
