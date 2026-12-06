package com.carter.glasslauncher.check

import android.app.Instrumentation
import android.content.Intent
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.view.FrameMetrics
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.LinearLayoutManager
import com.carter.glasslauncher.R
import com.carter.glasslauncher.gl.GlassRenderer
import com.carter.glasslauncher.ui.*
import com.carter.glasslauncher.ui.view.SegmentedNav
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream

/** Real SurfaceFlinger presentation timestamps; production rendering, no debug quality switches. */
class FpsAuditCheck : Instrumentation() {
    private var cardsOnly=false
    private var visualOnly=false
    private var motionOnly=false
    private fun read(o:Any,n:String):Any? = o.javaClass.getDeclaredField(n).apply{isAccessible=true}.get(o)
    private fun shell(s:String)=getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).executeShellCommand(s).use{FileInputStream(it.fileDescriptor).bufferedReader().readText()}
    override fun onCreate(arguments:Bundle?){
        super.onCreate(arguments)
        val phase=arguments?.getString("phase")
        visualOnly=phase=="visual"
        cardsOnly=visualOnly || phase=="cards"
        motionOnly=phase=="motion"
        start()
    }
    override fun onStart(){
        val result=JSONObject();val runs=JSONArray()
        val thread=HandlerThread("FpsAuditMetrics").apply{start()}
        var cleanup:(()->Unit)?=null
        try{
            val a=startActivitySync(Intent(targetContext,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            runOnMainSync{a.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)}
            Thread.sleep(5000)
            val browser=read(a,"streamingBrowser") as StreamingBrowserController
            val player=read(a,"musicPlayer") as MusicPlayerController
            val observer=read(a,"musicObserver") as MusicPlaybackObserver
            val music=MainActivity::class.java.getDeclaredMethod("onMusicPlayback",MusicPlaybackObserver.Playing::class.java).apply{isAccessible=true}
            val ui=ArrayList<Double>();var dropped=0
            val listener=Window.OnFrameMetricsAvailableListener{_,f,d->synchronized(ui){ui.add(f.getMetric(FrameMetrics.TOTAL_DURATION)/1e6);dropped+=d}}
            runOnMainSync{a.window.addOnFrameMetricsAvailableListener(listener,Handler(thread.looper))}
            cleanup={runOnMainSync{browser.javaClass.getDeclaredField("paused").apply{isAccessible=true}.setBoolean(browser,false);browser.close();player.close();music.invoke(a,null);observer.start{music.invoke(a,it)};a.window.removeOnFrameMetricsAvailableListener(listener);a.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)}}
            // Resolve the two actual buffer layers; window container names have a prefix.
            val all=shell("dumpsys SurfaceFlinger --list").lineSequence().toList()
            val gl=all.first{it.startsWith("SurfaceView - com.carter.glasslauncher/com.carter.glasslauncher.ui.MainActivity#")}.trim()
            val native=all.first{it.startsWith("com.carter.glasslauncher/com.carter.glasslauncher.ui.MainActivity#")}.trim()
            val timingScript=File(targetContext.externalMediaDirs.first(),"fps-latency.sh")
            // executeShellCommand splits arguments without a shell. A script preserves the
            // layer names' spaces, and needs no persistent launcher permission or setup.
            check(!native.contains("'") && !gl.contains("'"))
            timingScript.writeText("if [ \"${'$'}1\" = native ]; then\n    dumpsys SurfaceFlinger --latency '$native'\nelse\n    dumpsys SurfaceFlinger --latency '$gl'\nfi\n")
            result.put("gl_layer",gl).put("native_layer",native).put("music_fixture","Playing metadata; no audio source; real wave renderer")
            fun measure(name:String,ms:Long,action:()->Unit){
                shell("dumpsys SurfaceFlinger --latency-clear")
                synchronized(ui){ui.clear();dropped=0}
                val began=System.nanoTime();action();Thread.sleep(ms);val ended=System.nanoTime()
                val run=JSONObject().put("scene",name).put("window_ms",(ended-began)/1e6)
                for((label,layer) in listOf("gl" to gl,"native" to native)){
                    val raw=shell("sh ${timingScript.absolutePath} $label")
                    val times=raw.lineSequence().map{it.trim().split(Regex("\\s+"))}.filter{it.size==3}
                        .mapNotNull{it[1].toLongOrNull()}.filter{it in began..ended && it<Long.MAX_VALUE}.distinct().sorted().toList()
                    run.put(label,JSONObject().put("present_ns",JSONArray(times)).put("intervals_ms",JSONArray(times.zipWithNext{l,r->(r-l)/1e6}))
                        .put("first_present_ms",times.firstOrNull()?.let{(it-began)/1e6}).put("raw",raw))
                }
                synchronized(ui){run.put("ui_work_ms",JSONArray(ui)).put("metrics_callbacks_dropped",dropped)}
                runs.put(run);Thread.sleep(160)
            }
            runOnMainSync{browser.close()};Thread.sleep(1000)
            if(!motionOnly){
            val dock=a.findViewById<RecyclerView>(R.id.dock_row)
            fun dockStart(pos:Int){runOnMainSync{(dock.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(0,0)};Thread.sleep(200);runOnMainSync{dock.findViewHolderForAdapterPosition(pos)?.itemView?.requestFocus()};Thread.sleep(300)}
            if(!cardsOnly){dockStart(0)
            repeat(4){i->measure("dock_focus",300){sendKeyDownUpSync(if(i%2==0)KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT)}}
            if((dock.adapter?.itemCount?:0)>5)repeat(4){dockStart(4);measure("dock_page",650){sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)}}
            }
            if(!visualOnly){repeat(2){runOnMainSync{browser.open()};Thread.sleep(950);runOnMainSync{browser.close()};Thread.sleep(850)}
            repeat(4){measure("entertainment_open",850){runOnMainSync{browser.open()}};measure("entertainment_close",800){runOnMainSync{browser.close()}}}
            }
            runOnMainSync{browser.open()};Thread.sleep(1500)
            val hero=read(browser,"attachedHero")
            result.put("hero_available",hero!=null)
            if(hero!=null){
                val action=read(hero,"action") as View
                repeat(if(visualOnly)0 else if(cardsOnly)12 else 4){runOnMainSync{action.requestFocus()};Thread.sleep(180);measure("hero_wheel",600){sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)}}
            }
            if(cardsOnly && hero!=null){
                // Compare the same frozen native cards with/without the temporary texture cache.
                runOnMainSync{
                    browser.javaClass.getDeclaredField("paused").apply{isAccessible=true}.setBoolean(browser,true)
                    browser.javaClass.getDeclaredMethod("stopHeroRotation").apply{isAccessible=true}.invoke(browser)
                    hero.javaClass.getDeclaredMethod("finishMotion").apply{isAccessible=true}.invoke(hero)
                }
                @Suppress("UNCHECKED_CAST") val cards=read(hero,"allCards") as List<Any>
                val views=cards.map{read(it,"frame") as View}
                runOnMainSync{check(views.all{it.layerType==View.LAYER_TYPE_NONE}){"Hero retained a hardware cache after settling"}}
                for(pose in 0..1){
                    if(pose==1)runOnMainSync{views.forEachIndexed{i,v->if(v.alpha>0f){v.translationX+=v.width*.12f;v.rotationY+=8f;v.scaleX*=.96f;v.scaleY*=.96f}}}
                    for(layer in listOf(View.LAYER_TYPE_NONE,View.LAYER_TYPE_HARDWARE)){
                        runOnMainSync{views.forEach{it.setLayerType(layer,null)}};Thread.sleep(200)
                        getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).takeScreenshot()?.let{b->File(targetContext.externalMediaDirs.first(),"hero-cache-$pose-$layer.png").outputStream().use{b.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)};b.recycle()}
                    }
                    runOnMainSync{views.forEach{it.setLayerType(View.LAYER_TYPE_NONE,null)}}
                }
                runOnMainSync{hero.javaClass.getDeclaredMethod("finishMotion").apply{isAccessible=true}.invoke(hero)}
                result.put("hero_caches_released",true)
            }
            if(!visualOnly){val content=read(browser,"content") as RecyclerView
            fun rows(v:View):List<RecyclerView> = (if(v is RecyclerView && (v.layoutManager as? LinearLayoutManager)?.orientation==RecyclerView.HORIZONTAL)listOf(v)else emptyList()) + if(v is ViewGroup)(0 until v.childCount).flatMap{rows(v.getChildAt(it))}else emptyList()
            runOnMainSync{(content.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(2,0)};Thread.sleep(800)
            var row:RecyclerView?=null
            runOnMainSync{row=rows(content).firstOrNull{(it.adapter?.itemCount?:0)>3}}
            result.put("row_available",row!=null)
            row?.let{r->repeat(4){i->measure("title_row",600){runOnMainSync{r.smoothScrollBy(if(i%2==0)600 else -600,0,null,350)}}}}
            }
            }
            if(motionOnly){
                val inputs=read(a,"inputMorph") as InputMorphController
                runOnMainSync{inputs.open()};Thread.sleep(850)
                runOnMainSync{inputs.close(restoreNavFocus=false)};Thread.sleep(850)
                repeat(4){
                    measure("inputs_open",800){runOnMainSync{inputs.open()}}
                    measure("inputs_close",800){runOnMainSync{inputs.close(restoreNavFocus=false)}}
                }
            }
            if(!cardsOnly){
            runOnMainSync{browser.close()};Thread.sleep(800)
            val nav=a.findViewById<SegmentedNav>(R.id.nav)
            val island=read(a,"musicIsland") as MusicIslandController
            val renderer=read(a,"glassRenderer") as GlassRenderer
            runOnMainSync{
                observer.stop()
                island.stop()
                nav.setMusicSurfaceVisible(true)
                music.invoke(a,MusicPlaybackObserver.Playing("test.fps","FPS audit preview","Temporary fixture",null,true,PlaybackState.ACTION_PLAY_PAUSE))
            }
            var waveReady=false
            repeat(60){if(!waveReady){Thread.sleep(100);runOnMainSync{waveReady=island.hasMusicNavigation && renderer.musicWave.amount>0f}}}
            check(waveReady){"Synthetic music never reached the settled wave"}
            repeat(3){measure("music_wave",1500){}}
            repeat(2){runOnMainSync{player.open()};Thread.sleep(1500);runOnMainSync{player.close()};Thread.sleep(1400)}
            repeat(4){measure("player_open",1250){runOnMainSync{player.open()}};measure("player_close",1250){runOnMainSync{player.close()}}}
            runOnMainSync{player.open()};Thread.sleep(1500)
            repeat(3){measure("expanded_music",1500){}}
            runOnMainSync{player.close();music.invoke(a,null)};Thread.sleep(1500)
            repeat(2){measure("home_idle",1500){}}
            }
            if(!visualOnly){check(runs.length()>=16)
            val expected=when{
                cardsOnly->listOf("entertainment_open","entertainment_close","hero_wheel","title_row")
                motionOnly->listOf("inputs_open","inputs_close","player_open","player_close","music_wave","expanded_music")
                else->listOf("dock_focus","dock_page","entertainment_open","entertainment_close","hero_wheel","title_row","music_wave","expanded_music")
            }
            val glScenes=setOf("inputs_open","inputs_close","player_open","player_close","music_wave","expanded_music")
            for(name in expected){
                val samples=(0 until runs.length()).map{runs.getJSONObject(it)}.filter{it.getString("scene")==name}.sumOf{it.getJSONObject(if(name in glScenes)"gl" else "native").getJSONArray("present_ns").length()}
                check(samples>=8){"Missing presentation samples for $name: $samples"}
            }
            }
            result.put("passed",true)
        }catch(t:Throwable){result.put("passed",false).put("error",t.stackTraceToString())}
        finally{runCatching{cleanup?.invoke()};thread.quitSafely()}
        result.put("runs",runs)
        File(targetContext.externalMediaDirs.first(),"fps-audit.json").writeText(result.toString(2))
        finish(if(result.optBoolean("passed"))0 else 1,Bundle().apply{putString("report",result.optString("error","FPS audit captured ${runs.length()} scenes"))})
    }
}
