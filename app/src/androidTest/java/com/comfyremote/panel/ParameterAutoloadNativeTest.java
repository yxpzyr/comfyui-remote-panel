package com.comfyremote.panel;

import android.app.Instrumentation;
import android.content.*;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.*;
import android.widget.*;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.json.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import okhttp3.mockwebserver.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import static org.junit.Assert.*;

/** No schema injection or manual re-detection: exercise the normal parameter loading path. */
@RunWith(AndroidJUnit4.class)
public class ParameterAutoloadNativeTest {
    private Instrumentation inst(){return InstrumentationRegistry.getInstrumentation();}
    private Context app(){return inst().getTargetContext();}
    private Object field(Object o,String name)throws Exception{java.lang.reflect.Field f=o.getClass().getDeclaredField(name);f.setAccessible(true);return f.get(o);}
    private Button button(View root,String name){
        if(root instanceof Button&&name.equals(((Button)root).getText().toString()))return (Button)root;
        if(root instanceof ViewGroup)for(int i=0;i<((ViewGroup)root).getChildCount();i++){Button b=button(((ViewGroup)root).getChildAt(i),name);if(b!=null)return b;}return null;
    }
    private JSONObject schema(String type,String option)throws Exception{return new JSONObject().put(type,new JSONObject().put("input",new JSONObject().put("required",new JSONObject()
            .put("engine",new JSONArray().put(new JSONArray().put(option).put("other"))).put("seed",new JSONArray().put("INT").put(new JSONObject().put("min",0).put("max",9999))))));}
    private WorkflowProfile profile(String name,String type,String option)throws Exception{return WorkflowProfile.create(name,new JSONObject().put("1",new JSONObject().put("class_type",type)
            .put("inputs",new JSONObject().put("engine",option).put("seed",123))),null);}
    private void await(java.util.function.BooleanSupplier ready)throws Exception{long until=SystemClock.elapsedRealtime()+7000;while(!ready.getAsBoolean()&&SystemClock.elapsedRealtime()<until)Thread.sleep(25);assertTrue(ready.getAsBoolean());}
    private void awaitCombo(MainActivity a,String option)throws Exception{
        AtomicBoolean ready=new AtomicBoolean();await(()->{inst().runOnMainSync(()->{try{
            for(Object b:(List<?>)field(a,"fieldBindings")){WorkflowUtils.FieldChoice f=(WorkflowUtils.FieldChoice)field(b,"choice");if(f.inputName.equals("engine")&&f.options.contains(option))ready.set(true);}
        }catch(Exception e){throw new RuntimeException(e);}});return ready.get();});inst().waitForIdleSync();
    }
    private void tap(MainActivity a,View target)throws Exception{
        NativeUiReady.focused(inst(),a);
        inst().runOnMainSync(()->{try{
            ScrollView scroll=(ScrollView)field(a,"mainScroll");scroll.scrollTo(0,0);
            if(target.getParent() instanceof LinearLayout&&target.getParent().getParent() instanceof HorizontalScrollView)
                ((HorizontalScrollView)target.getParent().getParent()).scrollTo(target.getLeft(),0);
            target.requestRectangleOnScreen(new Rect(0,0,target.getWidth(),target.getHeight()),true);
        }catch(Exception e){throw new RuntimeException(e);}});inst().waitForIdleSync();NativeUiReady.focused(inst(),a);
        Rect rect=new Rect();inst().runOnMainSync(()->assertTrue(target.getGlobalVisibleRect(rect)));
        long now=SystemClock.uptimeMillis();MotionEvent down=MotionEvent.obtain(now,now,MotionEvent.ACTION_DOWN,rect.centerX(),rect.centerY(),0),up=MotionEvent.obtain(now,now+70,MotionEvent.ACTION_UP,rect.centerX(),rect.centerY(),0);
        down.setSource(InputDevice.SOURCE_TOUCHSCREEN);up.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        try{inst().sendPointerSync(down);inst().sendPointerSync(up);}finally{down.recycle();up.recycle();}inst().waitForIdleSync();
    }
    private MainActivity launch(){return (MainActivity)inst().startActivitySync(new Intent(app(),MainActivity.class).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK));}
    @Test public void touchExpandAndSwitchAutomaticallyLoadOptionsThenRelaunchUsesOfflineCache()throws Exception{
        String previous=WorkflowStore.getActiveId(app());SharedPreferences prefs=app().getSharedPreferences("comfy_remote",0);String previousServer=prefs.getString("server","8188");
        List<String> paths=new java.util.concurrent.CopyOnWriteArrayList<>();
        try(MockWebServer s=new MockWebServer()){
            JSONObject aSchema=schema("NativeAutoA","a"),bSchema=schema("NativeAutoB","b");
            s.setDispatcher(new Dispatcher(){public MockResponse dispatch(RecordedRequest r){paths.add(r.getPath());return new MockResponse().setHeader("Content-Type","application/json").setBody((r.getPath().contains("NativeAutoB")?bSchema:aSchema).toString());}});s.start();prefs.edit().putString("server",s.url("/").toString()).commit();
            WorkflowProfile a=profile("参数触摸A","NativeAutoA","a"),b=profile("参数触摸B","NativeAutoB","b");WorkflowStore.upsert(app(),a);WorkflowStore.upsert(app(),b);WorkflowStore.setActiveId(app(),a.id);
            MainActivity activity=launch();try{
                tap(activity,(View)field(activity,"advancedToggleButton"));awaitCombo(activity,"a");
                AtomicReference<Button> shortcut=new AtomicReference<>();inst().runOnMainSync(()->{try{shortcut.set(button((View)field(activity,"workflowStrip"),b.name));assertNotNull(shortcut.get());}catch(Exception e){throw new RuntimeException(e);}});
                tap(activity,shortcut.get());awaitCombo(activity,"b");assertEquals(b.id,WorkflowStore.getActiveId(app()));
                inst().runOnMainSync(activity::finish);inst().waitForIdleSync();Thread.sleep(100);int before=paths.size();
                s.setDispatcher(new Dispatcher(){public MockResponse dispatch(RecordedRequest r){paths.add(r.getPath());return new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST);}});
                MainActivity reopened=launch();try{tap(reopened,(View)field(reopened,"advancedToggleButton"));awaitCombo(reopened,"b");Thread.sleep(200);assertEquals("fresh cache requires no network on relaunch",before,paths.size());}
                finally{inst().runOnMainSync(reopened::finish);}
                assertTrue(paths.contains("/object_info/NativeAutoA"));assertTrue(paths.contains("/object_info/NativeAutoB"));assertFalse(paths.contains("/object_info"));
                android.util.Log.i("ParameterAutoload","real_touch=true automatic_expand=true automatic_switch=true offline_cache=true aggregate_requests=0");
            }finally{if(!activity.isFinishing())inst().runOnMainSync(activity::finish);}
        }finally{WorkflowStore.setActiveId(app(),previous);prefs.edit().putString("server",previousServer).commit();}
    }
}
