// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
/*
 * Freefall overlay port, MIT, Copyright (c) 2026 Freefall contributors.
 * https://github.com/walidboulanouar/freefall/tree/30085234f8fe4fee8a42e2bc31a25843f294ed7a
 * app/Sources/FreefallClient/UI/{Theme,BuddyViews,BuddyModel,Flight,Overlay}.swift
 * and app/Sources/FreefallApp/PopoverView.swift. Android touch and consent remain local.
 */
package ai.sol.next.canvas

import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import ai.sol.next.canvas.orbit.overviewStatus
import ai.sol.next.i18n.SolLabels
import ai.sol.next.skydive.SkydivePace
import ai.sol.next.skydive.SkyGlyph
import ai.sol.next.skydive.SkydiveControlPress
import ai.sol.next.skydive.skyPressMotion
import android.graphics.drawable.Drawable
import ai.sol.next.skydive.SkydiveControlStatus
import ai.sol.next.skydive.SkydiveLiveHead
import ai.sol.next.skydive.SkydiveLiveMark
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.SystemClock
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.view.*
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.inputmethod.EditorInfo
import android.widget.*
import androidx.core.widget.doAfterTextChanged
import kotlin.math.*

/** The external control surface never holds task text, screenshots or full pool snapshots. */
internal data class DockScreen(val key:String, val display:Int, val generation:Long, val number:Int, val status:String,
    val revision:Long=0L, val manual:Boolean=false, val active:Boolean=false,
    val guidance:Boolean=false, val shielded:Boolean=false, val waiting:Boolean=false) {
    fun matches(s:SlotView) = s.backendMode=="shell_vd" && s.id==key && display>0 &&
        s.displayId==display && s.previewEpoch==generation
}
internal fun dockScreens(slots:List<SlotView>) = slots.asSequence()
    .filter { it.backendMode=="shell_vd" && it.displayId>0 }.distinctBy { it.displayId }
    .take(4).map { DockScreen(it.id,it.displayId,it.previewEpoch,it.index,it.overviewStatus(),
        it.controlEpoch, it.humanTakeover, it.taskActive && (it.status=="running" || it.humanTakeover),
        it.acceptsGuidance && it.taskActive && it.status=="running" && !it.humanTakeover &&
            !it.waitingForConfirmation && !it.isSecureProtected,
        it.isSecureProtected,it.waitingForConfirmation) }.toList()

internal enum class DockStatusKind { NONE, PAUSED, ERROR }

internal data class DockState(
    val open:Boolean=false, val sharing:Boolean=false, val listening:Boolean=false,
    val working:Boolean=false, val control:Boolean=false, val confirm:Boolean=false,
    val speaking:Boolean=false, val status:String="", val answer:String="",
    val preparingVoice:Boolean=false, val marked:Bitmap?=null,
    val screens:List<DockScreen> = emptyList(), val grid:Boolean=false,
    val freefall:Boolean=false,
    val statusKind:DockStatusKind=DockStatusKind.NONE,
    val rawStatus:Boolean=false,
    val monitor:DockScreen?=null,
    val tracked:DockScreen?=null,
    val liveVoice:DockSkydiveState=DockSkydiveState(),
    val options:Boolean=false,
    val pace:SkydivePace=SkydivePace.FAST,
) {
    val voiceActive get()=listening || preparingVoice || liveVoice.active
    val canStartSkydive get()=open && !confirm && !control && !working && !sharing && !voiceActive &&
        !speaking && (!grid || monitor?.let { !it.manual && !it.waiting && !it.shielded }==true)
    val compactLabel get()=when {
        liveVoice.active -> SolLabels.show(when {
            liveVoice.speaking -> "正在说话"
            liveVoice.busy -> "正在操作"
            liveVoice.muted -> "已静音"
            liveVoice.listening -> "正在听"
            else -> "实时语音"
        })
        control -> SolLabels.show("接回控制")
        preparingVoice -> SolLabels.show("连接中")
        listening -> SolLabels.show("正在听")
        speaking -> SolLabels.show("朗读中")
        working -> SolLabels.show("思考中")
        sharing -> SolLabels.show("共享中")
        tracked!=null -> "${tracked.number} · ${SolLabels.show(tracked.status)}"
        answer.isNotBlank() -> SolLabels.show("查看回复")
        else -> ""
    }
}

internal fun DockState.liveStatus() = when {
    liveVoice.speaking || speaking -> SkydiveControlStatus.SPEAKING
    liveVoice.busy || control || tracked?.active == true -> SkydiveControlStatus.ACTING
    liveVoice.muted -> SkydiveControlStatus.MUTED
    liveVoice.listening || listening -> SkydiveControlStatus.LISTENING
    working -> SkydiveControlStatus.THINKING
    liveVoice.active || preparingVoice -> SkydiveControlStatus.STARTING
    else -> SkydiveControlStatus.READY
}

internal enum class DockAction { OPEN,FOLD,DISMISS,INPUT,VOICE,STOP,SEND,SHARE,CONTROL,SCREENS,CHAT,READ,TASK,
    FREEFALL,SKYDIVE,MUTE,HANGUP,LIVE_SEND,OPTIONS,CLEAR_INK,FAST,BALANCED,DELIBERATE }
internal enum class DockPhase { IDLE, LISTENING, THINKING, WORKING, WAITING, PAUSED, ERROR, DONE }
internal enum class DockVoiceMode { DICTATE, SHARE, STEER }

internal fun DockState.voiceMode(draft:CharSequence?) = when {
    confirm || !draft.isNullOrBlank() -> DockVoiceMode.DICTATE
    control -> DockVoiceMode.STEER
    allowsSpokenQuestion() -> DockVoiceMode.SHARE
    else -> DockVoiceMode.DICTATE
}

internal fun DockState.micLabel(draft:CharSequence?) = when {
    liveVoice.active -> SolLabels.show(if(liveVoice.muted)"取消静音" else "静音")
    preparingVoice -> SolLabels.show("取消连接")
    listening -> SolLabels.show("结束语音")
    voiceMode(draft) == DockVoiceMode.DICTATE -> SolLabels.show("听写")
    else -> SolLabels.show("实时语音")
}

internal val DockState.phase:DockPhase get() = when {
    liveVoice.active && liveVoice.busy -> DockPhase.WORKING
    liveVoice.active && liveVoice.muted -> DockPhase.PAUSED
    liveVoice.active && liveVoice.listening -> DockPhase.LISTENING
    liveVoice.active -> DockPhase.WORKING
    listening -> DockPhase.LISTENING
    monitor?.waiting==true -> DockPhase.WAITING
    monitor?.active==true -> DockPhase.WORKING
    control -> DockPhase.WORKING
    confirm || preparingVoice -> DockPhase.WAITING
    working -> DockPhase.THINKING
    speaking -> DockPhase.WORKING
    statusKind == DockStatusKind.PAUSED -> DockPhase.PAUSED
    statusKind == DockStatusKind.ERROR -> DockPhase.ERROR
    status.startsWith("已结束录音") || answer.startsWith("已停止接管") -> DockPhase.PAUSED
    listOf("未取得", "提问未完成", "无法", "系统限制", "系统未允许", "没有获得", "语音模型不可用", "主屏已变化",
        "共享的画面暂不可用", "朗读不可用", "语音暂不可用", "朗读暂不可用").any { status.startsWith(it) || answer.startsWith(it) } -> DockPhase.ERROR
    answer.isNotBlank() -> DockPhase.DONE
    else -> DockPhase.IDLE
}

internal val DockState.needsStop get() = control || sharing || voiceActive || working || speaking
internal val DockState.showScreenPicker get() = open && !control && !confirm
internal val DockState.showFreefall get() = !control && !confirm && !working && !voiceActive
// Compact mode contains only the launcher, a generic status and the stop target.
// The expanded panel can contain a draft or a screenshot, including while settling.
internal fun DockState.protectPanel(hasDraft: Boolean) = open && (monitor!=null || sharing || confirm || control ||
    answer.isNotEmpty() || marked != null || hasDraft || voiceActive || rawStatus)

internal val DockState.canSubmitFromKeyboard get() = !grid && !voiceActive && !(confirm && freefall)
internal val DockState.dockNotice:String get() = when {
    confirm && freefall -> SolLabels.show("点箭头后，当前屏幕画面会发给所选模型，AI 只操作当前应用。可能产生用量，可随时接回。")
    confirm -> SolLabels.show("确认后将结束共享，并允许 AI 操作整个手机主屏。输入指令后点箭头确认。")
    control && freefall -> SolLabels.show("正在操作当前应用 · 可随时接回")
    control -> SolLabels.show("正在操作主屏 · 可随时接回")
    status.isNotBlank() -> if (rawStatus) status else SolLabels.show(status)
    sharing -> SolLabels.show("共享中 · 提问时发送当前画面。输入框为空时，点麦克风开启实时语音。")
    else -> ""
}

private fun Context.px(dp:Int)=(resources.displayMetrics.density*dp).roundToInt()
private fun Context.isNight()=resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
    android.content.res.Configuration.UI_MODE_NIGHT_YES
private fun Int.opacity(alpha:Float)=(this and 0x00ffffff) or ((alpha.coerceIn(0f,1f)*255f).roundToInt() shl 24)

private class DockTheme(val dark:Boolean) {
    private fun tone(day:Int,night:Int)=Color.BLACK or if(dark) night else day
    val accent=tone(0x135cce,0x8ebdff)
    val hold=tone(0xf2a600,0xffbb2e)
    val muted=tone(0x89500a,0xffc66a)
    val cutaway=tone(0xb3213a,0xff8095)
    val landed=tone(0x1fa971,0x38c98b)
    val ink=tone(0x15171c,0xf3f4f7)
    val ink2=tone(0x5a606c,0xa4a9b5)
    val surface=tone(0xfdfefe,0x1d2128)
    val sunken=tone(0xf1f5fa,0x15191f)
    val hairline=tone(0x15171c,0xffffff).opacity(if(dark).09f else .1f)
    fun dot(state:DockPhase)=when(state){
        DockPhase.PAUSED,DockPhase.WAITING -> hold
        DockPhase.ERROR -> cutaway
        DockPhase.DONE -> landed
        else -> accent
    }
}

/**
 * Main thread only. Parent redraws must not fork a new animation loop or
 * push out the next pulse. A changed cadence replaces the outstanding tick.
 */
internal class DockGlyphPulse(
    private val post: (Runnable, Long) -> Boolean,
    private val remove: (Runnable) -> Unit,
    private val redraw: () -> Unit,
) : Runnable {
    private var interval = 0L

    fun schedule(delayMs: Long) {
        if (interval == delayMs) return
        cancel()
        if (delayMs > 0L && post(this, delayMs)) interval = delayMs
    }

    fun cancel() {
        if (interval == 0L) return
        interval = 0L
        remove(this)
    }

    override fun run() {
        if (interval == 0L) return
        interval = 0L
        redraw()
    }
}

/** Glyphs shared by the expanded controls and the compact status badge. */
private class DockGlyph(c:Context,kind:String):View(c) {
    var symbol=kind
        set(value){ if(field!=value){field=value;refreshIcon();invalidate()} }
    private val brush=Paint(Paint.ANTI_ALIAS_FLAG).apply {strokeCap=Paint.Cap.ROUND;strokeJoin=Paint.Join.ROUND}
    private var palette=DockTheme(context.isNight())
    private var icon:Drawable?=null
    init { refreshIcon() }

    // Static vectors change with the symbol or palette only, never on the animation clock.
    private fun refreshIcon(){
        val glyph=when(symbol){
            "mic" -> SkyGlyph.MIC
            "muted" -> SkyGlyph.MIC_OFF
            "send" -> SkyGlyph.ARROW_UP
            "stop" -> SkyGlyph.SQUARE
            "fold" -> SkyGlyph.CHEVRON_DOWN
            "more","less" -> SkyGlyph.ELLIPSIS
            else -> null
        }
        val color=when(symbol){
            "muted" -> palette.muted
            "stop" -> Color.WHITE
            "send" -> if(palette.dark)palette.sunken else Color.WHITE
            "fold","more" -> palette.ink2
            else -> palette.accent
        }
        val radius=when(symbol){
            "stop" -> 8
            "more","less" -> 12
            else -> 10
        }
        icon=glyph?.drawable(context,color)?.apply {
            setBounds(-radius,-radius,radius,radius)
        }
    }
    private var phase=DockPhase.IDLE
    private var readyIdle=false
    private var started=SystemClock.uptimeMillis()
    private val glow by lazy { RadialGradient(0f,0f,21f,
        intArrayOf(0x9a8dc5ff.toInt(),0x5478c2ff,0x0078c2ff),
        floatArrayOf(0f,.55f,1f),Shader.TileMode.CLAMP) }
    private val pearl by lazy { RadialGradient(-3.6f,-5f,17f,
        intArrayOf(0xfff6ffff.toInt(),0xffa6e6ff.toInt(),0xff5aa8ff.toInt(),0xff4378ed.toInt()),
        floatArrayOf(.02f,.31f,.7f,1f),Shader.TileMode.CLAMP) }
    fun bind(theme:DockTheme,state:DockPhase,ready:Boolean=false){
        if(phase==state && palette===theme && readyIdle==ready)return
        if(phase!=state)started=SystemClock.uptimeMillis()
        phase=state;readyIdle=ready
        val retint=palette.dark!=theme.dark
        palette=theme
        if(retint)refreshIcon()
        invalidate()
    }
    private fun paint(color:Int,width:Float=0f):Paint {
        brush.color=color
        brush.style=if(width==0f)Paint.Style.FILL else Paint.Style.STROKE
        brush.strokeWidth=width
        return brush
    }
    private val animationTick = DockGlyphPulse(
        post = { task, delay -> postDelayed(task, delay) },
        remove = { removeCallbacks(it) },
        redraw = { invalidate() },
    )
    override fun onVisibilityAggregated(isVisible:Boolean) {
        super.onVisibilityAggregated(isVisible)
        if(isVisible) invalidate() else animationTick.cancel()
    }
    override fun onDetachedFromWindow() {
        animationTick.cancel()
        super.onDetachedFromWindow()
    }
    override fun onDraw(c:Canvas){
        val d=min(width,height).toFloat()
        if(d<1f) return animationTick.cancel()
        c.translate(width*.5f,height*.5f)
        val motion=isShown && isAttachedToWindow && windowVisibility==VISIBLE && ValueAnimator.areAnimatorsEnabled()
        val time=(SystemClock.uptimeMillis()-started)/1000.0
        val p=palette
        if(symbol=="dot"){
            val pulse=phase==DockPhase.LISTENING && motion
            val tone=if(phase==DockPhase.IDLE && readyIdle)p.landed else p.dot(phase)
            c.drawCircle(0f,0f,d*.5f,paint(if(pulse)tone.opacity((.55+.45*cos(2*PI*time/1.2)).toFloat()) else tone))
            animationTick.schedule(if(pulse) 48L else 0L)
            return
        }
        var interval = 0L
        c.scale(d/44,d/44)
        when(symbol){
            "orb" -> {
                // Animate only this small glyph. No frame or microphone data is drawn here.
                val animate=motion && phase!=DockPhase.PAUSED && phase!=DockPhase.ERROR
                val active=phase==DockPhase.LISTENING || phase==DockPhase.WORKING || phase==DockPhase.THINKING
                val t=if(animate)time*(if(active)4.2 else 1.8) else 0.0
                val pulse=sin(t).toFloat()
                val size=1f + pulse*(if(active).09f else .035f)
                c.scale(size,size)
                c.drawCircle(0f,0f,21f,paint(Color.WHITE).apply { shader=glow })
                c.translate(cos(t*.71).toFloat()*1.3f,pulse*1.25f)
                c.drawCircle(0f,0f,10.7f,paint(Color.WHITE).apply { shader=pearl })
                brush.shader=null
                c.drawCircle(0f,0f,10.7f,paint(Color.WHITE.opacity(.78f),.8f))
                c.drawArc(-8.2f,-8.2f,8.2f,8.2f,202f+7f*pulse,55f,false,paint(Color.WHITE.opacity(.86f),1.7f))
                if(animate) interval = if(active) 34L else 76L
            }
            "mic","wave","muted" -> {
                val listening=symbol=="wave"
                val tint=if(symbol=="muted")p.muted else p.accent
                c.drawCircle(0f,0f,16f,paint(if(listening)tint else tint.opacity(.11f)))
                if(listening){
                    // The voice service exposes listening state, not microphone samples.
                    for(i in 0..3){
                        val h=if(motion)(3.5+2.4*sin(time*12+i*1.8)).toFloat() else if(i%2==0)2f else 5f
                        val x=-6f+4*i
                        c.drawLine(x,-h,x,h,paint(if(p.dark)p.sunken else Color.WHITE,1.9f))
                    }
                    if(motion) interval = 40L
                }
            }
            "stop" -> c.drawCircle(0f,0f,16f,paint(0xffd5233e.toInt()))
            "send" -> c.drawCircle(0f,0f,16f,paint(p.accent))
            "less" -> c.drawCircle(0f,0f,16f,paint(p.accent.opacity(.12f)))
        }
        animationTick.schedule(interval)
        icon?.draw(c)
    }
}

internal class MobileFloatView(
    context:Context,private val act:(DockAction)->Unit,private val select:(DockScreen)->Unit,
    private val drag:(View,MotionEvent)->Boolean,private val changed:()->Unit,
):FrameLayout(context) {
    private val full=ViewGroup.LayoutParams.MATCH_PARENT
    private val wrap=ViewGroup.LayoutParams.WRAP_CONTENT
    private var state=DockState()
    private var theme=DockTheme(context.isNight())
    private fun dp(n:Int)=context.px(n)
    private fun row()=LinearLayout(context).apply { gravity=Gravity.CENTER_VERTICAL }
    private fun column()=row().apply { orientation=LinearLayout.VERTICAL }
    private fun cell(w:Int,h:Int)=LinearLayout.LayoutParams(dp(w),dp(h))
    private fun weight(h:Int,f:Float=1f)=LinearLayout.LayoutParams(0,dp(h),f)
    private fun box(tone:Int,radius:Int,stroke:Int=theme.hairline)=GradientDrawable().apply {
        cornerRadius=dp(radius).toFloat();setColor(tone)
        setStroke(max(1,dp(1)/2),stroke)
    }
    private fun line(label:String,size:Float)=TextView(context).apply {
        text=label;textSize=size;setTextColor(theme.ink);gravity=Gravity.CENTER
        typeface=Typeface.create("sans-serif-medium",Typeface.NORMAL)
        setSingleLine(true);ellipsize=TextUtils.TruncateAt.END;includeFontPadding=false
    }
    private val buttonAccessibility=object:View.AccessibilityDelegate(){
        override fun onInitializeAccessibilityNodeInfo(host:View,info:AccessibilityNodeInfo){
            super.onInitializeAccessibilityNodeInfo(host,info)
            info.className=Button::class.java.name
        }
    }
    // View normally accepts a swipe that stays inside a wide button. Keep native pressed,
    // ripple and scroll handling, but turn a displaced release into CANCEL even on a round trip.
    private fun View.guardTap(callControl:Boolean=false,usesDraft:Boolean=false){
        isFocusable=true
        accessibilityDelegate=buttonAccessibility
        skyPressMotion()
        val tap=SkydiveControlPress(ViewConfiguration.get(context).scaledTouchSlop)
        var revision=0L
        setOnTouchListener { view,event ->
            when(event.actionMasked){
                MotionEvent.ACTION_DOWN -> {
                    if(callControl)pressingCallControl=state.liveVoice.active
                    revision=editorRevision
                    tap.begin(event.rawX,event.rawY)
                }
                MotionEvent.ACTION_MOVE -> tap.update(event)
                MotionEvent.ACTION_CANCEL -> tap.cancel()
                MotionEvent.ACTION_UP -> {
                    tap.update(event)
                    if(!tap.takeTap() || usesDraft && revision!=editorRevision){
                        val cancel=MotionEvent.obtain(event)
                        cancel.action=MotionEvent.ACTION_CANCEL
                        try { view.onTouchEvent(cancel) } finally { cancel.recycle() }
                        return@setOnTouchListener true
                    }
                }
            }
            false
        }
    }
    private fun View.press(action:DockAction){
        isClickable=true;isFocusable=true
        setOnClickListener {
            if(action!=DockAction.SKYDIVE || state.canStartSkydive)act(action)
        }
        if(action!=DockAction.OPEN && action!=DockAction.FOLD)
            guardTap(action==DockAction.STOP || action==DockAction.HANGUP,action==DockAction.VOICE)
    }
    private fun View.show(value:Boolean){visibility=if(value)VISIBLE else GONE}
    private fun TextView.fitLabel(minDp:Int=10){
        setHorizontallyScrolling(false)
        setAutoSizeTextTypeUniformWithConfiguration(dp(minDp),max(dp(minDp+1),textSize.roundToInt()),
            max(1,dp(1)/2),android.util.TypedValue.COMPLEX_UNIT_PX)
    }
    private fun action(label:String,a:DockAction)=line(label,12f).apply {
        // Let the user's font scale through wherever the label fits. On a 274 dp window
        // the segmented buttons have 57 dp each. Avoid hiding the last character or count.
        setPadding(dp(3),0,dp(3),0)
        fitLabel()
        background=RippleDrawable(android.content.res.ColorStateList.valueOf(theme.accent.opacity(.2f)),null,ColorDrawable(Color.WHITE))
        press(a)
    }
    var onNudge:((Int,Int)->Boolean)?=null
    private val handleAccessibility=object:View.AccessibilityDelegate(){
        override fun onInitializeAccessibilityNodeInfo(host:View,info:AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(host,info)
            info.className=Button::class.java.name
            info.addAction(AccessibilityAction.ACTION_SCROLL_LEFT)
            info.addAction(AccessibilityAction.ACTION_SCROLL_RIGHT)
            info.addAction(AccessibilityAction.ACTION_SCROLL_UP)
            info.addAction(AccessibilityAction.ACTION_SCROLL_DOWN)
        }
        override fun performAccessibilityAction(host:View,action:Int,args:android.os.Bundle?):Boolean =
            when(action) {
                AccessibilityAction.ACTION_SCROLL_LEFT.id -> onNudge?.invoke(-1,0)==true
                AccessibilityAction.ACTION_SCROLL_RIGHT.id -> onNudge?.invoke(1,0)==true
                AccessibilityAction.ACTION_SCROLL_UP.id -> onNudge?.invoke(0,-1)==true
                AccessibilityAction.ACTION_SCROLL_DOWN.id -> onNudge?.invoke(0,1)==true
                else -> super.performAccessibilityAction(host,action,args)
            }
    }
    private val compact=column().apply {gravity=Gravity.CENTER_HORIZONTAL}
    private val launcher=DockGlyph(context,"orb").apply {importantForAccessibility=IMPORTANT_FOR_ACCESSIBILITY_NO}
    private var handlePressed=false
    private val moveHandle=OnTouchListener { view,event ->
        if(event.actionMasked==MotionEvent.ACTION_DOWN)handlePressed=true
        drag(view,event)
    }
    private val badge=row().apply {
        elevation=dp(5).toFloat();setPadding(dp(3),0,dp(4),0)
        press(DockAction.OPEN)
        setOnTouchListener(moveHandle)
    }
    private val caption=line("",13f).apply {maxWidth=dp(114)}
    private val smallMute=DockGlyph(context,"mic").apply {press(DockAction.MUTE)}
    private var pressingCallControl=false
    private val smallStop=DockGlyph(context,"stop").apply {press(DockAction.STOP)}
    private val liveHead=SkydiveLiveHead(context).apply {
        press(DockAction.OPEN)
        setOnTouchListener(moveHandle)
        stop.press(DockAction.STOP)
        visibility=GONE
    }
    private val resting=SkydiveLiveMark(context).apply {
        press(DockAction.OPEN)
        setOnTouchListener(moveHandle)
        importantForAccessibility=IMPORTANT_FOR_ACCESSIBILITY_YES
        visibility=GONE
    }
    private val panel=column().apply {
        setPadding(dp(12),dp(2),dp(12),dp(10));elevation=dp(5).toFloat()
    }
    private val header=row().apply {
        press(DockAction.FOLD);setOnTouchListener(moveHandle)
        contentDescription=SolLabels.show("收起，拖动可移动")
    }
    private val title=line("Skydive",15f).apply {
        gravity=Gravity.START or Gravity.CENTER_VERTICAL
        setPadding(dp(4),0,0,0)
    }
    private val headerDot=DockGlyph(context,"orb")
    private val more=DockGlyph(context,"more").apply {press(DockAction.OPTIONS)}
    private val label=line("",11f).apply { maxWidth=dp(70);setPadding(dp(7),dp(3),dp(7),dp(3)) }
    private var labelTone:Int?=null
    private fun tintLabel(phase:DockPhase){
        val tone=when(phase){
            DockPhase.ERROR -> theme.cutaway
            DockPhase.PAUSED,DockPhase.WAITING -> if(theme.dark)theme.hold else 0xff864700.toInt()
            DockPhase.IDLE,DockPhase.DONE -> if(theme.dark)theme.landed else 0xff106949.toInt()
            else -> theme.accent
        }
        if(labelTone==tone)return
        labelTone=tone
        label.setTextColor(tone)
        label.background=box(tone.opacity(.10f),14,Color.TRANSPARENT)
    }
    private val fold=DockGlyph(context,"fold").apply {
        contentDescription=SolLabels.show("收起，拖动可移动");press(DockAction.FOLD);setOnTouchListener(moveHandle)
    }
    private val bar=row().apply {setPadding(0,0,dp(2),0)}
    private val mic=DockGlyph(context,"mic").apply {press(DockAction.VOICE)}
    private val send=DockGlyph(context,"send").apply {
        guardTap(usesDraft=true)
        setOnClickListener { submitEditor() }
    }
    private val stop=DockGlyph(context,"stop").apply {press(DockAction.STOP)}
    private val answer=line("",13.5f).apply {
        gravity=Gravity.START;setSingleLine(false);setTextIsSelectable(true)
        setPadding(dp(12),dp(9),dp(12),dp(9))
        typeface=Typeface.DEFAULT;ellipsize=null;setLineSpacing(dp(2).toFloat(),1f)
    }
    private val mark=ImageView(context).apply {
        scaleType=ImageView.ScaleType.FIT_CENTER;contentDescription=SolLabels.show("本次共享画面中的位置提示")
    }
    private val startLabel=line("",13f).apply {
        setSingleLine(false)
        maxLines=2
        compoundDrawablePadding=dp(8)
        importantForAccessibility=IMPORTANT_FOR_ACCESSIBILITY_NO
        fitLabel(11)
    }
    // One centred glyph and title, one full-width hit area and one TalkBack node.
    private val liveStart=row().apply {
        gravity=Gravity.CENTER
        setPadding(dp(6),0,dp(6),0)
        addView(startLabel,LinearLayout.LayoutParams(wrap,full))
        press(DockAction.SKYDIVE)
    }
    private val liveEnd=action("",DockAction.HANGUP).apply { compoundDrawablePadding=dp(4) }
    private val liveTarget=line("",12f).apply {
        gravity=Gravity.CENTER_VERTICAL or Gravity.START
        fitLabel()
    }
    private val liveSummary=line("",13f).apply {
        gravity=Gravity.CENTER_VERTICAL or Gravity.START
        setHorizontallyScrolling(false)
        accessibilityLiveRegion=ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val liveDetails=column().apply {
        setPaddingRelative(dp(8),dp(2),dp(4),dp(2))
        addView(liveTarget,LinearLayout.LayoutParams(full,wrap))
        addView(liveSummary,LinearLayout.LayoutParams(full,max(dp(21),liveSummary.lineHeight+dp(3))))
    }
    private val voiceStrip=row().apply {
        setPadding(dp(2),dp(2),dp(2),dp(2))
        addView(liveStart,LinearLayout.LayoutParams(full,dp(48)))
        addView(liveDetails,LinearLayout.LayoutParams(0,wrap,1f))
        addView(liveEnd,cell(96,48))
    }
    private fun destination(screen:DockScreen?) =
        if(screen==null)SolLabels.localized("虚拟屏","Screens") else "${SolLabels.show("屏")} ${screen.number}"

    /** Keep controls, editor, preview and drag geometry intact for speech updates. */
    fun updateVoiceText(next:DockState):Boolean {
        if(state==next)return true
        if(!next.showsVoiceText || !state.onlyVoiceText(next) || theme.dark!=context.isNight())return false
        if(next.liveVoice.active) {
            // One dedicated line: a long target can never crowd the current voice state out.
            liveSummary.text=next.liveVoice.statusText.ifBlank { next.compactLabel }
        } else {
            if(status.visibility!=VISIBLE || status.width<=0 || status.height<=0)return false
            status.text=next.status
            status.measure(MeasureSpec.makeMeasureSpec(status.width,MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0,MeasureSpec.UNSPECIFIED))
            if(status.measuredHeight!=status.height)return false
        }
        state=next
        return true
    }
    private fun updateVoiceStrip(s:DockState) {
        val voice=s.liveVoice
        val active=voice.active
        voiceStrip.show(active || s.canStartSkydive)
        if(!active && !s.canStartSkydive)return
        val target=if(active)voice.target else s.monitor
        val destination=destination(target)
        liveStart.show(!active)
        liveDetails.show(active)
        if(!active){
            startLabel.text="Skydive ${SolLabels.show("实时语音")} · $destination"
            liveStart.contentDescription=startLabel.text
            return
        }
        val mode=if(voice.session?.worker==true)SolLabels.show("虚拟屏任务") else "Skydive"
        liveTarget.text="$mode · $destination"
        liveSummary.text=voice.statusText.ifBlank { s.compactLabel }
        liveEnd.text=SolLabels.localized("结束会话","End call")
        liveEnd.contentDescription=liveEnd.text
        liveEnd.setTextColor(theme.cutaway)
    }
    private val grid=column()
    val live=DockLiveView(context).apply {
        isClickable=true
        guardTap()
        clipToOutline=true
        background=box(0xff141922.toInt(),14)
    }
    var onMonitor:((DockMonitorAction,DockScreen)->Unit)?=null
    private val monitorButtons=column()
    private val monitorCard=row().apply {
        setPadding(dp(5),dp(5),dp(5),dp(5))
        addView(live,weight(184,1.05f))
        addView(monitorButtons,weight(184,1f).apply { marginStart=dp(6) })
    }
    private fun updateMonitor(screen:DockScreen,previous:DockScreen?,retint:Boolean) {
        val summary="${SolLabels.show("屏")} ${screen.number} · ${SolLabels.show(if(screen.waiting)"等待确认" else screen.status)}"
        val openLabel=SolLabels.show("打开虚拟屏")
        live.contentDescription="$summary · $openLabel"
        // A progress update while a finger is on Stop must not detach its click target.
        if(previous!=null && previous.sameTarget(screen) && previous.active==screen.active &&
            !retint && lastGridLangSignature==currentGridLangSignature()) {
            (monitorButtons.getChildAt(0) as TextView).text=summary
            return
        }
        lastGridLangSignature=currentGridLangSignature()
        monitorButtons.removeAllViews()
        monitorButtons.gravity=Gravity.CENTER
        monitorCard.background=box(theme.sunken,17)
        live.setOnClickListener { select(screen) }
        monitorButtons.addView(line(summary,12f).apply {
            fitLabel()
            setTextColor(theme.ink)
            accessibilityLiveRegion=ACCESSIBILITY_LIVE_REGION_POLITE
        },LinearLayout.LayoutParams(full,dp(28)))
        fun button(label:String,tone:Int,click:()->Unit) {
            monitorButtons.addView(line(SolLabels.show(label),12f).apply {
                setSingleLine(false);maxLines=2;fitLabel()
                setTextColor(tone)
                guardTap()
                setOnClickListener { click() }
                background=RippleDrawable(android.content.res.ColorStateList.valueOf(tone.opacity(.14f)),
                    box(tone.opacity(.08f),11,Color.TRANSPARENT),null)
            },LinearLayout.LayoutParams(full,dp(48)).apply { topMargin=dp(4) })
        }
        if(screen.active && !screen.manual)button("接管",theme.accent){onMonitor?.invoke(DockMonitorAction.TAKE,screen)}
        else button("打开虚拟屏",theme.accent){select(screen)}
        if(screen.active && !state.liveVoice.active)button("停止任务",theme.cutaway){onMonitor?.invoke(DockMonitorAction.STOP,screen)}
        if(!state.liveVoice.active)button("返回列表",theme.ink2){onMonitor?.invoke(DockMonitorAction.BACK,screen)}
    }
    // Only the drag handle, handback and fold controls must stay pinned. On a
    // short landscape window even the notice and the action rows may need to scroll.
    private val body=column()
    private val scroll=ScrollView(context).apply { addView(body,LayoutParams(full,wrap)) }
    private val tools=column().apply {setPadding(dp(2),dp(2),dp(2),dp(2))}
    private val firstRow=row()
    private val secondRow=row()
    private val share=action("共享屏幕",DockAction.SHARE)
    private val control=action("接管主屏",DockAction.CONTROL)
    private val freefall=action("接管应用",DockAction.FREEFALL).apply {
        contentDescription="接管当前应用，点按后需确认"
    }
    private val screens=action("虚拟屏",DockAction.SCREENS)
    private val close=action("隐藏",DockAction.DISMISS)
    private val clearInk=action("清除标记",DockAction.CLEAR_INK)
    private val paceTitle=line("",12f).apply {gravity=Gravity.START or Gravity.CENTER_VERTICAL}
    private val quick=action("快速",DockAction.FAST)
    private val balanced=action("均衡",DockAction.BALANCED)
    private val careful=action("审慎",DockAction.DELIBERATE)
    private val paceRow=row().apply {
        addView(quick,weight(48));addView(balanced,weight(48));addView(careful,weight(48))
    }
    private val options=column().apply {
        setPadding(dp(5),dp(3),dp(5),dp(3))
        addView(paceTitle,LinearLayout.LayoutParams(full,dp(28)))
        addView(paceRow,LinearLayout.LayoutParams(full,wrap))
        addView(clearInk,LinearLayout.LayoutParams(full,dp(48)))
        addView(close,LinearLayout.LayoutParams(full,dp(48)))
    }
    private fun bindOptions(s:DockState) {
        val direct=s.liveVoice.session?.worker!=true
        val pace=direct && !s.sharing && !s.confirm && !s.control
        val canHide=!s.needsStop && !s.confirm && s.monitor==null
        val ink=s.liveVoice.active && direct
        more.show(pace || canHide || ink)
        more.symbol=if(s.options)"less" else "more"
        more.contentDescription=SolLabels.show(if(s.options)"收起更多操作" else "更多操作")
        more.isSelected=s.options
        options.show(s.options && (pace || canHide || ink))
        if(!s.options)return
        options.background=box(theme.sunken,16)
        paceTitle.show(pace);paceRow.show(pace)
        paceTitle.text=SolLabels.localized("操作节奏","Pace");paceTitle.setTextColor(theme.ink2)
        fun option(view:TextView,label:String,en:String,value:SkydivePace) {
            val selected=s.pace==value
            view.text=SolLabels.localized(label,en)
            view.isSelected=selected
            view.setTextColor(if(selected)theme.accent else theme.ink2)
            view.background=RippleDrawable(android.content.res.ColorStateList.valueOf(theme.accent.opacity(.16f)),
                box(if(selected)theme.surface else Color.TRANSPARENT,12,
                    if(selected)theme.accent.opacity(.35f) else Color.TRANSPARENT),null)
        }
        option(quick,"快速","Fast",SkydivePace.FAST)
        option(balanced,"均衡","Balanced",SkydivePace.BALANCED)
        option(careful,"审慎","Careful",SkydivePace.DELIBERATE)
        clearInk.show(ink);clearInk.text=SolLabels.localized("清除标记","Clear marks");clearInk.setTextColor(theme.accent)
        close.show(canHide);close.text=SolLabels.localized("隐藏悬浮窗","Hide overlay")
    }
    private val read=action("朗读",DockAction.READ)
    private val status=line("",12f).apply {
        gravity=Gravity.START;setSingleLine(false);ellipsize=null
        setPadding(dp(3),dp(6),dp(3),0)
        accessibilityLiveRegion=ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private var editorPrompt=""
    // The overlay has a fixed height between binds. Shorten only the placeholder when
    // necessary. The editor, its selection and its multiline input connection stay intact.
    private fun fitEditorPrompt(content:Int) {
        // Send is hidden whenever a hint can be visible.
        val room=(content-bar.paddingLeft-bar.paddingRight-mic.layoutParams.width-
            input.compoundPaddingLeft-input.compoundPaddingRight-dp(2)).coerceAtLeast(1)
        val shown=if(input.paint.measureText(editorPrompt)<=room)editorPrompt else {
            val compact=if(state.liveVoice.active || state.control || state.confirm || state.monitor!=null)
                SolLabels.localized("指令","Command") else SolLabels.localized("输入","Type")
            if(input.paint.measureText(compact)<=room)compact
            else TextUtils.ellipsize(SolLabels.localized("输入","Type"),input.paint,room.toFloat(),TextUtils.TruncateAt.END)
        }
        if(!TextUtils.equals(input.hint,shown))input.hint=shown
    }
    val input:EditText=object : EditText(context) {
        override fun onInitializeAccessibilityNodeInfo(info:AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            info.hintText=editorPrompt
            if(info.isShowingHintText)info.text=editorPrompt
        }
        override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
            super.onWindowFocusChanged(hasWindowFocus)
            if (hasWindowFocus) ai.sol.next.canvas.orbit.SolImeFocusHelper.onDockWindowFocused(this)
        }
        // TextView marks every multiline connection as no-action, even with ACTION_SEND.
        override fun onCreateInputConnection(outAttrs:EditorInfo):android.view.inputmethod.InputConnection? {
            val connection=super.onCreateInputConnection(outAttrs) ?: return null
            outAttrs.hintText=editorPrompt
            outAttrs.imeOptions=outAttrs.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION.inv()
            val owner=state.editorOwner()
            return object : android.view.inputmethod.InputConnectionWrapper(connection,false) {
                override fun performEditorAction(actionCode:Int):Boolean {
                    if(owner!=state.editorOwner())return true
                    return super.performEditorAction(actionCode)
                }
            }
        }
    }.apply {
        background=null;textSize=14f;typeface=Typeface.DEFAULT
        setPadding(0,0,dp(4),0);setSingleLine(false);maxLines=4;isVerticalScrollBarEnabled=true;gravity=Gravity.CENTER_VERTICAL
        importantForAutofill=IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            importantForContentCapture = IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        }
        filters=arrayOf(InputFilter.LengthFilter(200_000))
        inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        imeOptions=EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        // The first tap may only give EditText view focus. Android then skips performClick
        // and the overlay would stay FLAG_NOT_FOCUSABLE until a second tap.
        setOnTouchListener { view, event ->
            if (event.actionMasked == MotionEvent.ACTION_UP && !view.hasWindowFocus() &&
                event.x >= 0 && event.y >= 0 && event.x < view.width && event.y < view.height) {
                act(DockAction.INPUT)
            }
            false // Leave cursor placement, selection and accessibility click handling to EditText.
        }
        setOnClickListener {act(DockAction.INPUT)}
        setOnFocusChangeListener { _,_ -> updateField() }
        fun composing()=android.view.inputmethod.BaseInputConnection.getComposingSpanStart(text)>=0
        var pendingEnter:DockState?=null
        var pendingTextRevision=0L
        setOnKeyListener { _,key,event ->
            if(key!=KeyEvent.KEYCODE_ENTER && key!=KeyEvent.KEYCODE_NUMPAD_ENTER)return@setOnKeyListener false
            if(event.action==KeyEvent.ACTION_DOWN && event.repeatCount==0) {
                pendingEnter=state.takeIf { event.hasNoModifiers() && !composing() && it.canSubmitEditor }
                pendingTextRevision=editorRevision
            }
            val pressed=pendingEnter ?: return@setOnKeyListener false
            if(event.action==KeyEvent.ACTION_UP) {
                pendingEnter=null
                if(!event.isCanceled && event.hasNoModifiers() && !composing() && hasFocus() &&
                    pressed.sameControls(state) && pendingTextRevision==editorRevision && state.canSubmitEditor)submitEditor()
            }
            true
        }
        setOnEditorActionListener { _,id,event ->
            if(id!=EditorInfo.IME_ACTION_SEND || event!=null)return@setOnEditorActionListener false
            pendingEnter=null
            if(hasFocus() && state.canSubmitEditor && !composing())submitEditor()
            true
        }
        doAfterTextChanged {editorRevision++;send.show(canSend());updateMicLabel(it);changed()}
    }
    private fun updateMicLabel(text:CharSequence?) {
        val label=state.micLabel(text)
        if (mic.contentDescription!=label) mic.contentDescription=label
    }
    private fun submitEditor() {
        if(!state.open || !canSend() || !input.isShown)return
        if(state.liveVoice.active) act(DockAction.LIVE_SEND)
        else if(state.grid) {
            state.guideFromEditor()?.let { onMonitor?.invoke(DockMonitorAction.GUIDE,it) }
        } else if(state.monitor==null) act(DockAction.SEND)
    }
    private fun canSend():Boolean=!input.text.isNullOrBlank() && if(state.liveVoice.active)state.canSubmitEditor
        else !state.voiceActive && (!state.working || state.control) && (!state.grid || state.monitor?.guidance==true)
    private fun buttons(){
        send.show(canSend())
        updateMicLabel(input.text)
        liveEnd.show(state.liveVoice.active)
        stop.show(state.needsStop || state.monitor?.active==true)
        smallMute.show(state.liveVoice.active)
        smallMute.contentDescription=state.micLabel(null)
        smallStop.show(state.needsStop || state.tracked!=null)
        send.contentDescription=when {
            state.liveVoice.active -> SolLabels.show("发送到当前会话")
            state.monitor!=null -> "${SolLabels.localized("补充指令","Add a command")} · ${SolLabels.show("屏")} ${state.monitor?.number}"
            state.confirm && state.freefall -> SolLabels.show("确认仅接管当前应用")
            state.confirm -> SolLabels.show("确认接管")
            state.control -> SolLabels.localized("补充指令","Add a command")
            state.sharing -> SolLabels.show("发送提问")
            else -> SolLabels.show("带入对话")
        }
        val stopLabel=when {
            state.liveVoice.active -> SolLabels.show("停止当前任务")
            state.monitor?.active==true && !state.needsStop -> "${SolLabels.show("停止任务")} · ${SolLabels.show("屏")} ${state.monitor?.number}"
            state.tracked!=null && !state.needsStop -> "${SolLabels.show("停止任务")} · ${SolLabels.show("屏")} ${state.tracked?.number}"
            state.control -> SolLabels.show("立即接回控制权")
            state.sharing -> SolLabels.show("停止共享")
            state.preparingVoice -> SolLabels.show("取消连接")
            state.listening -> SolLabels.show("结束听写")
            else -> SolLabels.show("停止")
        }
        stop.contentDescription=stopLabel;smallStop.contentDescription=stopLabel;liveHead.stop.contentDescription=stopLabel
    }
    private fun updateField() {
        bar.background=box(theme.sunken,17,if(input.hasFocus())theme.accent.opacity(.6f) else theme.hairline)
    }
    private fun refreshTheme(){
        panel.background=box(theme.surface,25)
        badge.background=box(theme.surface,26)
        tools.background=box(theme.sunken,15)
        answer.background=box(theme.sunken,10)
        for(view in listOf(caption,title,answer,share,control,screens,read))view.setTextColor(theme.ink)
        for(view in listOf(status,close))view.setTextColor(theme.ink2)
        voiceStrip.background=box(theme.accent.opacity(.07f),17,theme.accent.opacity(.16f))
        startLabel.setTextColor(theme.accent)
        startLabel.setCompoundDrawablesRelative(SkyGlyph.AUDIO_LINES.drawable(context,theme.accent,20),null,null,null)
        liveStart.background=RippleDrawable(android.content.res.ColorStateList.valueOf(theme.accent.opacity(.14f)),
            null,box(Color.WHITE,15,Color.TRANSPARENT))
        liveTarget.setTextColor(theme.ink2)
        liveSummary.setTextColor(theme.ink)
        liveEnd.setCompoundDrawablesRelative(SkyGlyph.PHONE_OFF.drawable(context,theme.cutaway,16),null,null,null)
        liveEnd.background=RippleDrawable(android.content.res.ColorStateList.valueOf(theme.cutaway.opacity(.18f)),
            box(theme.cutaway.opacity(.09f),15,Color.TRANSPARENT),null)
        fun tile(view:TextView,glyph:SkyGlyph){
            view.setCompoundDrawablesRelative(null,glyph.drawable(context,theme.accent,18),null,null)
            val fill=StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_selected),box(theme.accent.opacity(.10f),12,theme.accent.opacity(.28f)))
                addState(intArrayOf(),box(Color.TRANSPARENT,12,Color.TRANSPARENT))
            }
            view.background=RippleDrawable(android.content.res.ColorStateList.valueOf(theme.accent.opacity(.18f)),
                fill,box(Color.WHITE,12,Color.TRANSPARENT))
            view.setSingleLine(false)
            view.maxLines=2
            view.setPadding(dp(2),dp(6),dp(2),dp(3))
            view.compoundDrawablePadding=dp(2)
        }
        tile(share,SkyGlyph.SCREEN_SHARE)
        tile(control,SkyGlyph.MOUSE_POINTER_2)
        tile(freefall,SkyGlyph.APP_WINDOW)
        tile(screens,SkyGlyph.SMARTPHONE)
        input.setTextColor(theme.ink);input.setHintTextColor(theme.ink2)
        input.textCursorDrawable=GradientDrawable().apply {setColor(theme.accent);setSize(dp(2),dp(15))}
        freefall.setTextColor(theme.ink)
        updateField()
    }
    init {
        setPadding(dp(6),dp(6),dp(6),dp(8))
        for(handle in listOf(badge,header,fold,liveHead,resting))handle.accessibilityDelegate=handleAccessibility
        for(decoration in listOf(title,headerDot,label,caption))
            decoration.importantForAccessibility=IMPORTANT_FOR_ACCESSIBILITY_NO
        badge.addView(launcher,cell(44,44))
        badge.addView(caption);badge.addView(smallMute,cell(48,48));badge.addView(smallStop,cell(48,48))
        compact.addView(badge,LinearLayout.LayoutParams(wrap,dp(50)))
        compact.addView(liveHead,LinearLayout.LayoutParams(wrap,wrap))
        compact.addView(resting,cell(54,54))
        addView(compact,LayoutParams(wrap,wrap,Gravity.CENTER_HORIZONTAL))
        header.addView(headerDot,cell(38,44));header.addView(title,weight(44));header.addView(label)
        header.addView(read,cell(48,48));header.addView(stop,cell(48,48))
        header.addView(more,cell(48,48));header.addView(fold,cell(48,48))
        panel.addView(header,LinearLayout.LayoutParams(full,dp(48)))
        bar.addView(mic,cell(48,48));bar.addView(input,weight(48));bar.addView(send,cell(48,48))
        body.addView(bar,LinearLayout.LayoutParams(full,dp(48)))
        body.addView(voiceStrip,LinearLayout.LayoutParams(full,wrap).apply {topMargin=dp(6)})
        body.addView(status,LinearLayout.LayoutParams(full,wrap))
        firstRow.addView(share,weight(58));firstRow.addView(control,weight(58))
        firstRow.addView(freefall,weight(58,1.1f));firstRow.addView(screens,weight(58))
        tools.addView(firstRow,LinearLayout.LayoutParams(full,wrap))
        tools.addView(secondRow,LinearLayout.LayoutParams(full,wrap))
        body.addView(tools,LinearLayout.LayoutParams(full,wrap).apply {topMargin=dp(8)})
        body.addView(options,LinearLayout.LayoutParams(full,wrap).apply {topMargin=dp(8)})
        body.addView(monitorCard,LinearLayout.LayoutParams(full,wrap).apply {topMargin=dp(8)})
        body.addView(grid,LinearLayout.LayoutParams(full,wrap).apply {topMargin=dp(8)})
        body.addView(mark,LinearLayout.LayoutParams(full,dp(158)).apply {topMargin=dp(8)})
        body.addView(answer,LinearLayout.LayoutParams(full,wrap).apply {topMargin=dp(8)})
        panel.addView(scroll,LinearLayout.LayoutParams(full,wrap))
        addView(panel,LayoutParams(full,wrap))
        refreshTheme()
        bind(state)
    }

    var onAreaChanged:(()->Unit)?=null
    private val checkArea=Runnable { if(isAttachedToWindow)onAreaChanged?.invoke() }
    private val legacyLayout=ViewTreeObserver.OnGlobalLayoutListener { queueAreaCheck() }
    private fun queueAreaCheck(){
        removeCallbacks(checkArea)
        postOnAnimation(checkArea)
    }
    override fun onAttachedToWindow(){
        super.onAttachedToWindow()
        if(Build.VERSION.SDK_INT<30)viewTreeObserver.addOnGlobalLayoutListener(legacyLayout)
        queueAreaCheck()
    }
    override fun onApplyWindowInsets(insets:WindowInsets):WindowInsets {
        queueAreaCheck()
        return super.onApplyWindowInsets(insets)
    }
    override fun onConfigurationChanged(newConfig:android.content.res.Configuration){
        super.onConfigurationChanged(newConfig)
        queueAreaCheck()
    }
    override fun onDetachedFromWindow(){
        removeCallbacks(checkArea)
        pressState=null
        pressingCallControl=false
        if(Build.VERSION.SDK_INT<30)viewTreeObserver.removeOnGlobalLayoutListener(legacyLayout)
        unregisterBack()
        super.onDetachedFromWindow()
    }

    var fullHeight:Int=0
        private set
    fun availableArea(windows:WindowManager):DockArea {
        fullHeight=0
        // An overlay's rootWindowInsets can be clipped to its own tiny rectangle.
        // Measure the window's parent frame, including any IME already on screen.
        if(Build.VERSION.SDK_INT>=30)runCatching {
            val metrics=windows.currentWindowMetrics
            val bounds=metrics.bounds
            val insets=metrics.windowInsets
            val bars=insets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            var ime=insets.getInsets(WindowInsets.Type.ime()).bottom
            if(ime==0 && rootWindowInsets?.isVisible(WindowInsets.Type.ime())==true){
                val visible=Rect()
                getWindowVisibleDisplayFrame(visible)
                if(!visible.isEmpty)ime=(bounds.bottom-visible.bottom).coerceAtLeast(0)
            }
            if(bounds.width()>0 && bounds.height()>0) {
                fullHeight=(bounds.height()-bars.top-bars.bottom).coerceAtLeast(1)
                return DockArea.fitted(bounds.width(),bounds.height(),bars.left,bars.top,bars.right,bars.bottom,ime)
            }
        }
        // API 29 delivers keyboard changes through global layout, before typed insets.
        if(isAttachedToWindow){
            val visible=Rect()
            getWindowVisibleDisplayFrame(visible)
            if(!visible.isEmpty)return DockArea(visible.width(),visible.height())
        }
        val size=resources.displayMetrics
        return DockArea(size.widthPixels.coerceAtLeast(1),size.heightPixels.coerceAtLeast(1))
    }

    // Use the requested text size, not the result of the last autosize pass. Otherwise
    // a second layout can flip from stacked to horizontal and back again.
    private val labelPaint=Paint(Paint.ANTI_ALIAS_FLAG)
    private fun TextView.requestedWidth():Float {
        labelPaint.set(paint)
        labelPaint.textSize=autoSizeMaxTextSize.toFloat()
        return labelPaint.measureText(text,0,text.length)
    }
    private fun fitActionRows(content:Int){
        val large=resources.configuration.fontScale>=1.3f
        if(tools.visibility==VISIBLE){
            val tiles=listOf(share,control,freefall,screens)
            val twoRows=secondRow.visibility==VISIBLE
            val room=(content-tools.paddingLeft-tools.paddingRight)/(if(twoRows)2 else 4)
            val multiline=large && twoRows && tiles.any { it.visibility==VISIBLE && it.requestedWidth()+dp(16)>room }
            val tileHeight=if(multiline)dp(32)+ceil(share.autoSizeMaxTextSize*2.5f).toInt() else dp(58)
            val pad=dp(if(multiline)8 else 2)
            for(tile in tiles){
                if(tile.layoutParams.height!=tileHeight)tile.layoutParams=tile.layoutParams.apply { height=tileHeight }
                if(tile.paddingLeft!=pad)tile.setPadding(pad,dp(6),pad,dp(3))
            }
        }
        if(options.visibility==VISIBLE && paceRow.visibility==VISIBLE){
            val choices=listOf(quick,balanced,careful)
            val room=(content-options.paddingLeft-options.paddingRight)/choices.size
            val vertical=large && choices.any { it.requestedWidth()+dp(16)>room }
            if(vertical!=(paceRow.orientation==LinearLayout.VERTICAL)){
                paceRow.orientation=if(vertical)LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
                for(choice in choices)choice.layoutParams=if(vertical)LinearLayout.LayoutParams(full,dp(48)) else weight(48)
            }
        }
    }

    fun measureWithin(area:DockArea){
        val w=min(dp(if(state.open)364 else 278),(area.width-dp(6)).coerceAtLeast(1))
        val short=area.height<dp(128)
        setPadding(dp(6),dp(if(short)2 else 6),dp(6),dp(if(short)2 else 8))
        if(state.open){
            val pad=dp(if(w<dp(220))6 else 12)
            panel.setPadding(pad,dp(2),pad,dp(if(short)2 else 10))
            val inside=w-paddingLeft-paddingRight-2*pad
            // Keep Stop and Fold in reach even on a very thin split screen while reading.
            val readInBody=inside<4*dp(48) && read.visibility==VISIBLE && stop.visibility==VISIBLE && more.visibility==VISIBLE
            if(readInBody!=(read.parent===body)){
                (read.parent as ViewGroup).removeView(read)
                if(readInBody)body.addView(read,body.indexOfChild(answer),LinearLayout.LayoutParams(full,dp(48)))
                else header.addView(read,header.indexOfChild(stop),cell(48,48))
            }
            val fixed=listOf(fold,stop,more,read).filter{it.visibility==VISIBLE && it.parent===header}.sumOf{it.layoutParams.width}
            // A landscape keyboard can leave less room than two rows. Keep
            // the fold and stop targets beside, instead of above, the editor.
            val beside=area.height<dp(108) && inside-fixed>=dp(158)
            val handle=fixed+dp(16)
            panel.orientation=if(beside)LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            val headerWidth=if(beside)handle else full
            if(header.layoutParams.width!=headerWidth){
                header.layoutParams=LinearLayout.LayoutParams(headerWidth,dp(48))
                scroll.layoutParams=if(beside)LinearLayout.LayoutParams(0,wrap,1f)
                    else LinearLayout.LayoutParams(full,wrap)
            }
            val content=if(beside)inside-handle else inside
            if(bar.visibility==VISIBLE)fitEditorPrompt(content)
            val stack=state.liveVoice.active && content<dp(218)
            if(stack!=(voiceStrip.orientation==LinearLayout.VERTICAL)){
                voiceStrip.orientation=if(stack)LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
                liveDetails.layoutParams=if(stack)LinearLayout.LayoutParams(full,wrap)
                    else LinearLayout.LayoutParams(0,wrap,1f)
                liveEnd.layoutParams=if(stack)cell(108,48).apply { gravity=Gravity.CENTER_HORIZONTAL } else cell(96,48)
            }
            val remaining=if(beside)0 else content-fixed
            headerDot.show(remaining>=dp(38))
            // Use actual glyph widths so large text never squeezes the title into an ellipsis.
            fun TextView.captionWidth()=ceil(paint.measureText(text,0,text.length)).toInt()+
                paddingLeft+paddingRight+dp(3)
            val space=remaining-dp(38)
            val titleWidth=title.captionWidth()
            val showTitle=space>=titleWidth
            title.visibility=if(showTitle)VISIBLE else INVISIBLE
            val badgeRoom=space-(if(showTitle)titleWidth+dp(4) else 0)
            label.show(label.text.isNotEmpty() && badgeRoom>=label.captionWidth())
            if(label.maxWidth!=badgeRoom.coerceAtLeast(1))label.maxWidth=badgeRoom.coerceAtLeast(1)
            val tileWidth=dp((64f*resources.configuration.fontScale.coerceIn(1f,1.45f)).roundToInt())
            val row=if(content<4*tileWidth)secondRow else firstRow
            if(freefall.parent!==row){
                for(button in listOf(freefall,screens)){
                    (button.parent as ViewGroup).removeView(button)
                    row.addView(button,weight(58,if(button===freefall)1.1f else 1f))
                }
            }
            secondRow.show(row===secondRow && (freefall.visibility==VISIBLE || screens.visibility==VISIBLE))
            fitActionRows(content)
        } else {
            val room=(w-paddingLeft-paddingRight).coerceAtLeast(1)
            val hasStop=state.needsStop || state.tracked!=null
            val showLive=(state.liveVoice.active || state.needsStop) && room>=liveHead.minimumWidth && area.height>=dp(118)
            val showResting=!hasStop && state.compactLabel.isBlank() && room>=dp(54) && area.height>=dp(62)
            liveHead.show(showLive)
            resting.show(showResting)
            badge.show(!showLive && !showResting)
            // Always reserve the Stop hit target. Thin split screens can unmute after expanding.
            val micShown=state.liveVoice.active && room>=dp(151)
            smallMute.show(micShown)
            val reserved=dp(7 + (if(hasStop)48 else 0) + (if(micShown)48 else 0))
            val side=(room-reserved).coerceIn(1,dp(44))
            if(launcher.layoutParams.width!=side)launcher.layoutParams=LinearLayout.LayoutParams(side,dp(44))
            val textRoom=room-reserved-side
            caption.show(textRoom>=dp(42))
            caption.maxWidth=textRoom.coerceIn(1,dp(114))
        }
        // Keep the last choice and hide control in view when the larger menu fits the display.
        val extra=if(state.open && options.visibility==VISIBLE && paceRow.visibility==VISIBLE &&
            paceRow.orientation==LinearLayout.VERTICAL)2*dp(48) else 0
        measure(MeasureSpec.makeMeasureSpec(w,if(state.open)MeasureSpec.EXACTLY else MeasureSpec.AT_MOST),
            MeasureSpec.makeMeasureSpec(min(area.height,dp(540)+extra),MeasureSpec.AT_MOST))
    }

    private var removeBackCallback:(()->Unit)?=null
    private fun unregisterBack(){
        removeBackCallback?.invoke()
        removeBackCallback=null
    }
    override fun onWindowFocusChanged(hasWindowFocus:Boolean){
        super.onWindowFocusChanged(hasWindowFocus)
        updateBackHandler()
    }
    private fun updateBackHandler(){
        if(!state.open || !isAttachedToWindow || !hasWindowFocus()){
            unregisterBack()
        } else if(Build.VERSION.SDK_INT>=33 && removeBackCallback==null){
            val dispatcher=findOnBackInvokedDispatcher() ?: return
            val callback=android.window.OnBackInvokedCallback {
                if(state.open && hasWindowFocus())act(DockAction.FOLD)
            }
            dispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_OVERLAY,callback)
            removeBackCallback={dispatcher.unregisterOnBackInvokedCallback(callback)}
        }
    }
    override fun dispatchKeyEventPreIme(event:KeyEvent):Boolean {
        if(state.open && (event.keyCode==KeyEvent.KEYCODE_BACK || event.keyCode==KeyEvent.KEYCODE_ESCAPE)){
            if(event.action==KeyEvent.ACTION_UP && !event.isCanceled)act(DockAction.FOLD)
            return true
        }
        return super.dispatchKeyEventPreIme(event)
    }
    private var editorRevision=0L
    var isDragging:()->Boolean={false}
    private var pressState:DockState?=null
    private var multiTouchCancelled=false
    override fun dispatchTouchEvent(ev:MotionEvent):Boolean {
        if(ev.actionMasked==MotionEvent.ACTION_DOWN) {
            multiTouchCancelled=false
            handlePressed=false
            pressingCallControl=false
            pressState=state
        }
        if(ev.actionMasked==MotionEvent.ACTION_CANCEL)pressingCallControl=false
        if(multiTouchCancelled && ev.actionMasked!=MotionEvent.ACTION_OUTSIDE)return true
        if(ev.actionMasked==MotionEvent.ACTION_POINTER_DOWN ||
            (ev.actionMasked==MotionEvent.ACTION_UP && pressState.cancelRelease(
                state,pressingCallControl,handlePressed && isDragging()))) {
            // Cancel before a ViewGroup can split a second finger onto Stop or Send.
            multiTouchCancelled=true
            pressingCallControl=false
            val cancel=MotionEvent.obtain(ev)
            cancel.action=MotionEvent.ACTION_CANCEL
            try { super.dispatchTouchEvent(cancel) } finally { cancel.recycle() }
            return true
        }
        if(ev.actionMasked==MotionEvent.ACTION_OUTSIDE && state.open){
            act(DockAction.FOLD);return true
        }
        return super.dispatchTouchEvent(ev)
    }
    private var lastGridLangSignature=""
    private fun currentGridLangSignature():String =
        "${SolLabels.show("屏")}|${SolLabels.show("进入对话")}|${SolLabels.show("虚拟屏任务")}"
    private fun fillGrid(s:DockState){
        lastGridLangSignature = currentGridLangSignature()
        grid.removeAllViews()
        for(item in s.screens)grid.addView(row().apply {
            background=box(theme.sunken,13,Color.TRANSPARENT)
            addView(line("${SolLabels.show("屏")} ${item.number}  ·  ${SolLabels.show(item.status)}",13f).apply {
                setSingleLine(false);maxLines=2;fitLabel()
                setOnClickListener{select(item)}
                guardTap()
            },weight(48,1.45f))
            if(!s.sharing && !s.working && !s.voiceActive && !s.speaking) {
                addView(line(SolLabels.show("预览"),13f).apply {
                    fitLabel()
                    setTextColor(theme.accent)
                    contentDescription="${SolLabels.show("预览")} · ${SolLabels.show("屏")} ${item.number}"
                    guardTap()
                    setOnClickListener{onMonitor?.invoke(DockMonitorAction.WATCH,item)}
                },weight(48))
            }
        },LinearLayout.LayoutParams(full,wrap).apply {bottomMargin=dp(4)})
        grid.addView(row().apply {
            addView(action(SolLabels.show("进入对话"),DockAction.CHAT),weight(48))
            addView(action(SolLabels.show("虚拟屏任务"),DockAction.TASK),weight(48))
        })
    }
    fun bind(s:DockState) {
        val before=state
        if(!before.acceptsControlPress(s,pressingCallControl)) {
            // View posts some clicks after UP. Discard them if the target has changed.
            cancelPendingInputEvents()
            editorRevision++
            pressState=null
            pressingCallControl=false
        }
        state=s
        if(before.open!=s.open)updateBackHandler()
        val night=context.isNight()
        val retint=theme.dark!=night
        if(retint){theme=DockTheme(night);refreshTheme()}
        val phase=s.phase
        val readyIdle=phase==DockPhase.IDLE && s.answer.isBlank()
        launcher.bind(theme,phase);headerDot.bind(theme,phase,ready=readyIdle)
        more.bind(theme,phase);smallMute.bind(theme,phase)
        smallMute.symbol=if(s.liveVoice.muted)"muted" else "mic"
        mic.bind(theme,phase);fold.bind(theme,phase);send.bind(theme,phase)
        stop.bind(theme,phase);smallStop.bind(theme,phase)
        val foldDesc=SolLabels.show("最小化，拖动可移动")
        fold.contentDescription=foldDesc
        mark.contentDescription=SolLabels.show("本次共享画面中的位置提示")
        compact.show(!s.open);panel.show(s.open)
        if(before.marked!==s.marked)mark.setImageBitmap(s.marked)
        buttons()
        if(!s.open){
            caption.text=s.compactLabel.ifBlank { "Skydive" }
            badge.contentDescription="${caption.text} · ${SolLabels.show("展开 codex go 悬浮窗，拖动可移动")}"
            liveHead.display(s.liveStatus(),s.liveVoice.muted)
            liveHead.contentDescription=badge.contentDescription
            resting.contentDescription=badge.contentDescription
            badge.accessibilityLiveRegion=ACCESSIBILITY_LIVE_REGION_POLITE
            caption.setPadding(0,0,if(s.needsStop || s.tracked!=null)0 else dp(10),0)
            return
        }
        bindOptions(s)
        updateVoiceStrip(s)
        val active=s.voiceActive||s.sharing||s.control||s.speaking
        val notice=s.dockNotice
        val labelText=when {
            s.liveVoice.active -> s.compactLabel
            s.preparingVoice -> SolLabels.show("连接中")
            s.listening -> SolLabels.show("正在听")
            s.control -> SolLabels.show("执行中")
            s.confirm -> SolLabels.show("等待确认")
            s.working -> SolLabels.show("思考中")
            s.speaking -> SolLabels.show("朗读中")
            phase==DockPhase.ERROR -> SolLabels.show("遇到问题")
            phase==DockPhase.PAUSED -> SolLabels.show("已停止")
            s.sharing -> SolLabels.show("共享中")
            s.answer.isNotBlank() -> SolLabels.show("已回复")
            else -> SolLabels.show("就绪")
        }
        label.text=labelText
        tintLabel(phase)
        editorPrompt=when {
            s.liveVoice.active -> SolLabels.show(if(s.liveVoice.busy || s.liveVoice.session?.worker==true)"补充或纠正指令" else "输入指令")
            s.control -> SolLabels.localized("补充指令","Add a command")
            s.confirm -> SolLabels.localized("输入要执行的操作","What should I do?")
            active -> SolLabels.localized("说话或打字","Speak or type")
            else -> SolLabels.localized("你想做什么？","What can I do?")
        }
        mic.symbol=when {
            s.liveVoice.active && s.liveVoice.muted -> "muted"
            s.liveVoice.active && !s.liveVoice.listening -> "mic"
            s.voiceActive -> "wave"
            else -> "mic"
        }
        share.text=if(s.sharing) SolLabels.show("停止共享") else SolLabels.localized("共享屏幕","Share screen")
        share.isSelected=s.sharing
        share.show(!s.control && !s.confirm)
        control.text=when {s.control->SolLabels.localized("立即接回","Take back");s.confirm->SolLabels.localized("取消接管","Cancel");else->SolLabels.localized("接管主屏","Control screen")}
        val handBack=s.confirm||s.control
        control.setTextColor(if(handBack)theme.cutaway else theme.ink)
        if(retint || !before.open || s.confirm!=before.confirm || s.control!=before.control) {
            val icon=when { s.control->SkyGlyph.CORNER_DOWN_LEFT; s.confirm->SkyGlyph.CIRCLE_X; else->SkyGlyph.MOUSE_POINTER_2 }
            control.setCompoundDrawablesRelative(null,icon.drawable(context,if(handBack)theme.cutaway else theme.accent,18),null,null)
        }
        freefall.text=SolLabels.localized("接管应用","Control app")
        freefall.contentDescription=SolLabels.localized("接管当前应用，点按后需确认","Control the current app after confirmation")
        freefall.show(s.showFreefall)
        screens.text=when {s.grid->SolLabels.show("收起");s.screens.isEmpty()->SolLabels.localized("虚拟屏","Screens");else->"${SolLabels.localized("虚拟屏","Screens")} ${s.screens.size}"}
        screens.isSelected=s.grid
        screens.contentDescription=if(s.grid)SolLabels.localized("收起虚拟屏列表","Collapse screen list") else screens.text
        screens.show(s.showScreenPicker)
        read.show(s.answer.isNotBlank()&&!s.confirm&&!s.control)
        read.text=if(s.speaking) SolLabels.show("停读") else SolLabels.show("朗读")
        if(before.answer!=s.answer || !before.open)answer.text=s.answer
        if(!before.open || before.answer!=s.answer || before.confirm!=s.confirm ||
            before.grid && !s.grid)scroll.scrollTo(0,0)
        val withResult=!s.confirm&&!s.control&&!s.grid&&!s.liveVoice.active
        answer.show(withResult&&s.answer.isNotBlank())
        mark.show(withResult&&s.marked!=null)
        status.maxLines=if(s.confirm)Int.MAX_VALUE else 3
        status.text=notice;status.show(notice.isNotEmpty())
        val screen=s.monitor
        monitorCard.show(s.showMonitor)
        tools.show(screen==null && !s.liveVoice.active &&
            (s.options || s.grid || s.sharing || s.confirm || s.control))
        bar.show(s.liveEditor || !s.liveVoice.active && (!s.grid || screen?.guidance==true || s.voiceActive))
        if(s.liveVoice.active){read.show(false);status.show(false)}
        if(screen!=null) {
            if(!s.voiceActive && !s.rawStatus && s.statusKind==DockStatusKind.NONE)status.show(false)
            val refresh=retint || before.liveVoice.active!=s.liveVoice.active
            if(before.monitor!=screen || refresh || lastGridLangSignature!=currentGridLangSignature())
                updateMonitor(screen,before.monitor,refresh)
            if(!s.liveVoice.active) {
                editorPrompt="${SolLabels.show("屏")} ${screen.number} · ${SolLabels.localized("补充指令","Add a command")}"
                label.text=SolLabels.show(if(screen.waiting)"等待确认" else screen.status)
            }
            read.show(false)
            close.show(false)
        }
        header.contentDescription="Skydive · ${label.text} · $foldDesc"
        if(before.monitor?.key!=screen?.key || before.options!=s.options ||
            before.liveVoice.session!==s.liveVoice.session)scroll.scrollTo(0,0)
        val showGrid=s.grid&&s.showScreenPicker&&screen==null&&!s.liveVoice.active
        grid.show(showGrid)
        val gridLangChanged = lastGridLangSignature != currentGridLangSignature()
        if(showGrid && (retint||gridLangChanged||!before.grid||before.screens!=s.screens||!before.open||
                before.monitor!=null || before.needsStop!=s.needsStop))fillGrid(s)
        if(!before.open && ValueAnimator.areAnimatorsEnabled() && !s.control){
            panel.animate().cancel();panel.alpha=.82f
            panel.animate().alpha(1f).setDuration(180).start()
        } else if(s.control || !ValueAnimator.areAnimatorsEnabled()){
            panel.animate().cancel();panel.alpha=1f
        }
    }
}
