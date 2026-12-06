package com.carter.glasslauncher.check

import android.app.Instrumentation
import android.app.UiAutomation
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import com.carter.glasslauncher.ui.MainActivity
import com.carter.glasslauncher.service.HomeRedirectAccessibilityService
import com.carter.glasslauncher.util.AccessibilityHealer
import com.carter.glasslauncher.util.FireTvIntents
import com.carter.glasslauncher.data.HdmiLabelSync
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream

/** Uses the real isolated helper; never suppresses accessibility while testing it. */
class HomeBindingCheck : Instrumentation() {
    override fun onCreate(arguments:Bundle?){super.onCreate(arguments);start()}
    private fun shell(s:String)=getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        .executeShellCommand(s).use{FileInputStream(it.fileDescriptor).bufferedReader().readText()}
    private fun resumed():String=shell("dumpsys activity activities").lineSequence().firstOrNull{it.contains("mResumedActivity:")}.orEmpty()
    private fun await(message:String,ms:Long=12000,condition:()->Boolean){
        val until=SystemClock.elapsedRealtime()+ms
        while(SystemClock.elapsedRealtime()<until){if(condition())return;Thread.sleep(100)}
        error(message)
    }
    override fun onStart(){
        val report=JSONObject()
        try{
            val a=startActivitySync(Intent(targetContext,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            await("Home helper did not bind"){AccessibilityHealer.isBound(targetContext)}
            Thread.sleep(2000)
            val homePid=shell("pidof com.carter.glasslauncher:home").trim().toInt()
            check(homePid!=android.os.Process.myPid()){"Helper still shares the renderer process"}
            report.put("main_pid",android.os.Process.myPid()).put("helper_pid",homePid).put("isolated",true)
            val before=Settings.Secure.getString(targetContext.contentResolver,Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            repeat(24){
                runOnMainSync{check(!AccessibilityHealer.ensureEnabled(a)){"Healthy isolated helper was unnecessarily rebound"}}
                Thread.sleep(250)
            }
            check(before==Settings.Secure.getString(targetContext.contentResolver,Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES))
            check(shell("pidof com.carter.glasslauncher:home").trim().toInt()==homePid)
            report.put("healthy_binding_unchanged",true)
            // Guard against process-local preference caches keeping old input names.
            val f=File(targetContext.filesDir,"hdmi-tv-labels.json");val original=if(f.exists())f.readBytes()else null
            val originalName=HdmiLabelSync.name(targetContext,1)
            fun write(data:ByteArray){val af=android.util.AtomicFile(f);val stream=af.startWrite();try{stream.write(data);af.finishWrite(stream)}catch(t:Throwable){af.failWrite(stream);throw t}}
            try{
                write("{\"port_1\":\"First snapshot\"}".toByteArray());check(HdmiLabelSync.name(targetContext,1)=="First snapshot")
                write("{\"port_1\":\"Second snapshot\"}".toByteArray());check(HdmiLabelSync.name(targetContext,1)=="Second snapshot")
            }finally{if(original==null)android.util.AtomicFile(f).delete()else write(original)}
            check(HdmiLabelSync.name(targetContext,1)==originalName)
            report.put("input_labels_fresh_and_restored",true)
            runOnMainSync{FireTvIntents.openSettings(a)}
            await("Native Settings did not open"){resumed().contains("MainSettingsActivity")}
            runOnMainSync{AccessibilityHealer.checkForeground(a)};Thread.sleep(1000)
            check(resumed().contains("MainSettingsActivity")){"Home helper stole Settings"}
            report.put("settings_retains_foreground",true)
            runOnMainSync{a.startActivity(Intent(a,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))};Thread.sleep(700)
            runOnMainSync{
                HomeRedirectAccessibilityService.pauseRedirectFor(a,4500)
                a.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                    .setClassName("com.amazon.tv.launcher","com.amazon.tv.launcher.ui.HomeActivity_vNext")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            await("Native Home did not open during deliberate pause"){resumed().contains("com.amazon.tv.launcher/.ui.HomeActivity")}
            runOnMainSync{AccessibilityHealer.checkForeground(a)};Thread.sleep(800)
            check(resumed().contains("com.amazon.tv.launcher/.ui.HomeActivity")){"Deliberate TV Home pause was ignored"}
            report.put("original_home_pause_crosses_processes",true)
            Thread.sleep(4500)
            runOnMainSync{AccessibilityHealer.checkForeground(a)}
            await("Cross-process foreground check did not restore Home"){resumed().contains("com.carter.glasslauncher/.ui.MainActivity")}
            report.put("expired_pause_restores_home",true)
            check(AccessibilityHealer.isBound(a));check(shell("pidof com.carter.glasslauncher:home").trim().toInt()==homePid)
            report.put("helper_stayed_connected",true).put("passed",true)
        }catch(t:Throwable){report.put("passed",false).put("error",t.stackTraceToString())}
        File(targetContext.externalMediaDirs.first(),"home-binding-check.json").writeText(report.toString(2))
        finish(if(report.optBoolean("passed"))0 else 1,Bundle().apply{putString("report",report.toString())})
    }
}
