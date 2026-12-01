package com.comfyremote.panel;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityNodeInfo;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.Assert.*;

/** Waits for the same foreground window a person would interact with. */
final class NativeUiReady {
    private NativeUiReady() {}
    static void focused(Instrumentation inst,Activity activity)throws Exception{
        long until=SystemClock.elapsedRealtime()+5000;String activePackage="";AtomicBoolean focused=new AtomicBoolean();
        while(SystemClock.elapsedRealtime()<until){
            inst.runOnMainSync(()->focused.set(activity.hasWindowFocus()&&activity.getWindow().getDecorView().isAttachedToWindow()));
            AccessibilityNodeInfo root=inst.getUiAutomation().getRootInActiveWindow();
            try{activePackage=root==null?"":String.valueOf(root.getPackageName());}
            finally{if(root!=null)root.recycle();}
            if(focused.get()&&activity.getPackageName().equals(activePackage)){
                CountDownLatch frame=new CountDownLatch(1);
                inst.runOnMainSync(()->activity.getWindow().getDecorView().postOnAnimation(frame::countDown));
                assertTrue("foreground frame rendered",frame.await(3,TimeUnit.SECONDS));
                inst.waitForIdleSync();return;
            }
            Thread.sleep(30);
        }
        fail("Expected app window focus; focused="+focused.get()+", active package="+activePackage);
    }
    static void dismissConnectionError(Instrumentation inst,Activity activity)throws Exception{
        long until=SystemClock.elapsedRealtime()+5000;boolean clicked=false;
        while(!clicked&&SystemClock.elapsedRealtime()<until){
            AccessibilityNodeInfo root=inst.getUiAutomation().getRootInActiveWindow();
            try{if(root!=null&&activity.getPackageName().contentEquals(root.getPackageName())){
                for(AccessibilityNodeInfo node:root.findAccessibilityNodeInfosByText("知道了")){
                    try{if(node.isClickable()&&node.performAction(AccessibilityNodeInfo.ACTION_CLICK)){clicked=true;break;}}
                    finally{node.recycle();}
                }
            }}finally{if(root!=null)root.recycle();}
            if(!clicked)Thread.sleep(30);
        }
        assertTrue("connection error acknowledged",clicked);focused(inst,activity);
    }
}
