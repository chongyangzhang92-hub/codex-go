// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import java.io.File
import kotlinx.coroutines.delay

/** A turn-based feedback loop. The rules process has no device interface.
 * Only a unique, observed legal reply advances the position. */
internal class OfflineMatch(
    private val binary:File,
    private val request:OfflineBoardRequest,
    private val cpuFirst:Boolean,
    private val active:()->Boolean,
    private val frame:()->GridImage?,
    private val tap:suspend (OfflineGrid,GridImage,Int)->Boolean,
    private val outcome:suspend ()->String?,
) {
    companion object {
        // Verified positions with no legal reply are terminal even when the
        // result is drawn as a short animation. No assumptions about scoring.
        internal fun terminalByRules(positionObserved: Boolean, legal: Set<String>, plies: Int) =
            positionObserved && plies > 0 && legal.isEmpty()
    }

    private val history=mutableListOf<String>()
    private var issued=0
    private var stage="初始化"
    data class Result(val finished:Boolean,val detail:String)
    private fun result(reason:String,finished:Boolean=false)=Result(finished,
        "离线对局"+(if(finished) "结束" else "暂停，禁止补点或重开")+"。$reason。已核对 ${history.size} 个半回合，已送出 $issued 次单击。记录 "+history.joinToString(" "))
    private fun now()=System.nanoTime()/1_000_000
    private suspend fun waitFrame(ms:Long, accept:(GridImage)->Boolean):GridImage? {
        val deadline=now()+ms
        while (active() && now()<deadline) {
            val f=frame()
            if (f!=null && accept(f)) return f
            delay(48)
        }
        return null
    }
    private suspend fun stable(grid:OfflineGrid,first:GridImage):GridImage? {
        var prior=first
        repeat(9) {
            delay(68)
            if (!active()) return null
            val next=frame() ?: return@repeat
            if (grid.same(prior,next)) return next
            prior=next
        }
        return null
    }
    // A lifting animation can produce a plausible highlight for just one
    // sample. Wait for two agreeing, stationary observations without input.
    private suspend fun selection(grid: OfflineGrid, base: GridImage, source: Int, expected: String): GridImage? {
        var previous: GridImage? = null
        return waitFrame(2300) { current ->
            val valid = grid.selected(base, current, source, expected)
            val prior = previous
            previous = if (valid) current else null
            valid && prior != null && grid.same(prior, current, source)
        }
    }

    // Result sheets can become readable several frames after the last
    // position. Only observe while waiting for a stable on-screen result.
    private suspend fun endSheet(): String? {
        val until=now()+3500
        var previous:String?=null
        while(active() && now()<until) {
            val label=outcome()
            if(label!=null && label==previous) return label
            previous=label
            delay(185)
        }
        return null
    }

    suspend fun play():Result = try {
        OfflineUci(binary,request.variant).use { execute(it) }
    } catch(e:kotlinx.coroutines.CancellationException) {
        throw e
    } catch(e:Exception) {
        result("$stage 无法核实 (${e.javaClass.simpleName})")
    }
    private suspend fun execute(engine:OfflineUci):Result {
        // Stop starting a move early enough to settle any in-flight input.
        val latestStart=now()+255_000L
        val start=GridPosition.parse(engine.start()) ?: return result("未知规则")
        stage="校准"
        val first=waitFrame(2300) { OfflineGrid.fit(it,start,request.firstColor,request.secondColor,cpuFirst)!=null }
            ?: return result("未能确认网格")
        val grid=OfflineGrid.fit(first,start,request.firstColor,request.secondColor,cpuFirst) ?: return result("布局变化")
        var pos=start
        var pending:GridPosition.Move?=null
        var lastIssued=0L
        while(active() && history.size<256) {
            if (pos.first==cpuFirst) {
                stage="核对回应"
                val legal=engine.legal()
                val until=now()+if(legal.isEmpty()) 2200 else 7200
                var changed=false
                var reply:GridPosition.Move?=null
                while (now()<until && active()) {
                    delay(76)
                    val current=frame() ?: continue
                    val read=grid.read(current) ?: continue
                    if (read==pos.sides) {
                        if (pending!=null && !changed) {
                            val settled=stable(grid,current)
                            if(settled!=null && grid.read(settled)==pos.sides) changed=true
                            if(settled!=null && !changed) {
                                val fast=grid.read(settled)?.let { pos.match(it,legal) }
                                if(fast!=null) { reply=fast;break }
                            }
                        }
                        if (legal.isEmpty() && changed) break
                        continue
                    }
                    val move=pos.match(read,legal) ?: continue
                    val steady=stable(grid,current) ?: continue
                    if (grid.read(steady)!=read) continue
                    reply=move
                    break
                }
                if(!active()) return result("会话或窗口已变化")
                if (pending!=null && (changed || reply!=null)) {
                    history.add(pending.code)
                    pending=null
                }
                if (reply==null) {
                    if (terminalByRules(changed, legal, history.size))
                        return result("已核实终局，对手已无合法走法",true)
                    val end=endSheet()
                    if (end!=null && (changed || legal.isEmpty() && lastIssued>0L)) {
                        if(pending!=null) history.add(pending.code)
                        return result(end,true)
                    }
                    return result(if(changed) "已落子，未确认对手回应或终局" else "未确认盘面变化或终局")
                }
                val expected=pos.after(reply)
                pos=GridPosition.parse(engine.advance(reply.code)) ?: return result("回应无法确认")
                if (pos.sides!=expected) return result("复合着法未验证")
                history.add(reply.code)
                if(pos.first==cpuFirst) return result("回合未切换")
            }
            if (history.size>=256 || now()>=latestStart || !active())
                return result("已核实当前局面，达到操作边界")
            stage="确认己方"
            val code=engine.best()
            if (code==null) {
                // Reaching our turn requires a unique, stationary legal reply.
                if (active() && terminalByRules(history.isNotEmpty(), engine.legal(), history.size))
                    return result("已核实终局，己方已无合法走法",true)
                delay(800)
                val end=if(active()) endSheet() else null
                return if (end!=null) result(end,true) else result("无可用走法，待核实结果")
            }
            val move=pos.move(code) ?: return result("走法需要额外选择")
            val next=GridPosition.parse(engine.advance(code)) ?: return result("着法无法核实")
            if(next.first==pos.first || pos.after(move)!=next.sides) return result("复合着法未验证")
            val live=waitFrame(1800) { grid.read(it)==pos.sides } ?: return result("当前布局与预期不一致")
            val base=stable(grid,live) ?: return result("盘面仍在变化")
            if (grid.read(base)!=pos.sides) return result("回应已变化")
            if (!active() || !tap(grid,base,move.from)) return result("未确认选子投递")
            issued++
            stage="选中"
            val selected=selection(grid,base,move.from,pos.sides)
                ?: return result(if (active()) "未连续确认唯一选中状态" else "选中后会话或窗口已变化")
            if (!active()) return result("落子前会话或窗口已变化")
            stage="目标"
            if (!tap(grid,selected,move.to)) return result("未确认落子投递")
            issued++
            lastIssued=now()
            pending=move
            pos=next
        }
        return result("会话中断或达到回合上限")
    }
}
