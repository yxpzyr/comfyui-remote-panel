package com.comfyremote.panel;

import android.app.Application;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.*;
import org.json.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.android.controller.ActivityController;
import okhttp3.mockwebserver.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
public class ParameterAutoloadRegressionTest {
    private Application app(){return RuntimeEnvironment.getApplication();}
    private Object field(Object object,String name)throws Exception{java.lang.reflect.Field f=object.getClass().getDeclaredField(name);f.setAccessible(true);return f.get(object);}
    private void set(Object object,String name,Object value)throws Exception{java.lang.reflect.Field f=object.getClass().getDeclaredField(name);f.setAccessible(true);f.set(object,value);}
    private Button button(View root,String name){
        if(root instanceof Button && name.equals(((Button)root).getText().toString()))return (Button)root;
        if(root instanceof ViewGroup)for(int i=0;i<((ViewGroup)root).getChildCount();i++){Button b=button(((ViewGroup)root).getChildAt(i),name);if(b!=null)return b;}return null;
    }
    private JSONObject info(String name,String option)throws Exception{
        return new JSONObject().put(name,new JSONObject().put("input",new JSONObject().put("required",new JSONObject()
                .put("engine",new JSONArray().put(new JSONArray().put(option).put("other")))
                .put("seed",new JSONArray().put("INT").put(new JSONObject().put("min",0).put("max",9999))))));
    }
    private WorkflowProfile profile(String name,String clazz,String option)throws Exception{
        return WorkflowProfile.create(name,new JSONObject().put("1",new JSONObject().put("class_type",clazz)
                .put("inputs",new JSONObject().put("engine",option).put("seed",123))),null);
    }
    private void install(WorkflowProfile... profiles){for(WorkflowProfile p:profiles)WorkflowStore.upsert(app(),p);WorkflowStore.setActiveId(app(),profiles[0].id);}
    private MockResponse json(JSONObject o){return new MockResponse().setHeader("Content-Type","application/json").setBody(o.toString());}
    private MockWebServer server(JSONObject schema)throws Exception{
        MockWebServer s=new MockWebServer();s.setDispatcher(new Dispatcher(){public MockResponse dispatch(RecordedRequest r){
            return r.getPath().startsWith("/object_info")?json(schema):new MockResponse().setResponseCode(404);
        }});s.start();app().getSharedPreferences("comfy_remote",0).edit().putString("server",s.url("/").toString()).commit();return s;
    }
    private void await(java.util.function.BooleanSupplier ready)throws Exception{
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        while(System.nanoTime()<end){Shadows.shadowOf(Looper.getMainLooper()).idle();if(ready.getAsBoolean())return;Thread.sleep(10);}
        assertTrue("automatic metadata should arrive without pressing re-detect",ready.getAsBoolean());
    }
    private boolean hasCombo(MainActivity a,String option){try{
        for(Object binding:(List<?>)field(a,"fieldBindings")){WorkflowUtils.FieldChoice f=(WorkflowUtils.FieldChoice)field(binding,"choice");if(f.inputName.equals("engine")&&f.options.contains(option))return true;}return false;
    }catch(Exception e){throw new RuntimeException(e);}}
    private void open(MainActivity a)throws Exception{((Button)field(a,"advancedToggleButton")).performClick();}
    @Test public void firstExpansionLoadsOptionsWithoutPressingConnectOrRedetect()throws Exception{
        try(MockWebServer s=server(info("AutoA","a"))){install(profile("自动A","AutoA","a"));ActivityController<MainActivity> c=Robolectric.buildActivity(MainActivity.class).setup();
            try{open(c.get());await(()->hasCombo(c.get(),"a"));assertTrue(s.getRequestCount()>0);}finally{c.pause().stop().destroy();}}
    }
    @Test public void switchingWithPanelAlreadyOpenLoadsNewWorkflowOptions()throws Exception{
        JSONObject schema=info("AutoA","a");schema.put("AutoB",info("AutoB","b").get("AutoB"));
        try(MockWebServer s=server(schema)){WorkflowProfile a=profile("自动A","AutoA","a"),b=profile("自动B","AutoB","b");install(a,b);
            ActivityController<MainActivity> c=Robolectric.buildActivity(MainActivity.class).setup();try{MainActivity activity=c.get();
                set(activity,"connectedServer",ComfyApiClient.normalizeBase(s.url("/").toString()));open(activity);await(()->hasCombo(activity,"a"));
                button((View)field(activity,"workflowStrip"),b.name).performClick();await(()->hasCombo(activity,"b"));
            }finally{c.pause().stop().destroy();}}
    }
    @Test public void slowOldWorkflowCannotSuppressNewRequestOrOverwriteNewOptions()throws Exception{
        CountDownLatch oldStarted=new CountDownLatch(1),release=new CountDownLatch(1);
        JSONObject old=info("SlowA","a"),next=info("FastB","b");
        try(MockWebServer s=server(old)){s.setDispatcher(new Dispatcher(){public MockResponse dispatch(RecordedRequest r){
            if(r.getPath().contains("SlowA")){oldStarted.countDown();try{release.await(5,TimeUnit.SECONDS);}catch(Exception ignored){}return json(old);}return json(next);
        }});WorkflowProfile a=profile("慢A","SlowA","a"),b=profile("快B","FastB","b");install(a,b);
            ActivityController<MainActivity> c=Robolectric.buildActivity(MainActivity.class).setup();try{MainActivity activity=c.get();open(activity);assertTrue(oldStarted.await(3,TimeUnit.SECONDS));
                button((View)field(activity,"workflowStrip"),b.name).performClick();await(()->hasCombo(activity,"b"));release.countDown();Thread.sleep(100);Shadows.shadowOf(Looper.getMainLooper()).idle();
                assertTrue(hasCombo(activity,"b"));assertFalse(hasCombo(activity,"a"));
            }finally{release.countDown();c.pause().stop().destroy();}}
    }
    @Test public void recreateUsesPersistedOptionsOfflineWithoutRefetchingFreshDefinitions()throws Exception{
        try(MockWebServer s=server(info("CachedA","cached"))){WorkflowProfile p=profile("离线缓存","CachedA","cached");install(p);
            ActivityController<MainActivity> c=Robolectric.buildActivity(MainActivity.class).setup();try{open(c.get());await(()->hasCombo(c.get(),"cached"));await(()->{try{return !(Boolean)field(c.get(),"parameterRefreshInFlight");}catch(Exception e){throw new RuntimeException(e);}});
                int requests=s.getRequestCount();s.setDispatcher(new Dispatcher(){public MockResponse dispatch(RecordedRequest r){return new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST);}});
                c.recreate();await(()->hasCombo(c.get(),"cached"));Thread.sleep(100);assertEquals("fresh disk cache avoids HTTP on restore",requests,s.getRequestCount());
            }finally{c.pause().stop().destroy();}}
    }
    @Test public void automaticCompletionPreservesTypedSeedAndExpandedNode()throws Exception{
        CountDownLatch started=new CountDownLatch(1),release=new CountDownLatch(1);JSONObject schema=info("EditA","a");
        try(MockWebServer s=server(schema)){s.setDispatcher(new Dispatcher(){public MockResponse dispatch(RecordedRequest r){started.countDown();try{release.await(5,TimeUnit.SECONDS);}catch(Exception ignored){}return json(schema);}});
            install(profile("编辑中补全","EditA","a"));ActivityController<MainActivity> c=Robolectric.buildActivity(MainActivity.class).setup();try{MainActivity a=c.get();open(a);assertTrue(started.await(3,TimeUnit.SECONDS));
                ((Set<String>)field(a,"expandedParameterNodes")).add("1");java.lang.reflect.Method rebuild=MainActivity.class.getDeclaredMethod("rebuildParameterControls");rebuild.setAccessible(true);rebuild.invoke(a);
                for(Object b:(List<?>)field(a,"fieldBindings")){WorkflowUtils.FieldChoice f=(WorkflowUtils.FieldChoice)field(b,"choice");if(f.inputName.equals("seed"))((EditText)field(b,"editView")).setText("-1");}
                release.countDown();await(()->hasCombo(a,"a"));
                assertEquals("-1",String.valueOf(((Map<?,?>)field(a,"transientParameterValues")).get(WorkflowProfile.overrideKey("1","seed"))));
                assertTrue(((Set<?>)field(a,"expandedParameterNodes")).contains("1"));assertFalse(WorkflowStore.loadById(app(),((WorkflowProfile)field(a,"activeProfile")).id).overrides.has(WorkflowProfile.overrideKey("1","seed")));
            }finally{release.countDown();c.pause().stop().destroy();}}
    }
    @Test public void changedServerOnSameWorkflowDoesNotAcceptOldServerResponse()throws Exception{
        CountDownLatch started=new CountDownLatch(1),release=new CountDownLatch(1);
        try(MockWebServer first=server(info("SameClass","old"));MockWebServer second=new MockWebServer()){
            first.setDispatcher(new Dispatcher(){public MockResponse dispatch(RecordedRequest r){started.countDown();try{release.await(5,TimeUnit.SECONDS);}catch(Exception ignored){}try{return json(info("SameClass","old"));}catch(Exception e){throw new RuntimeException(e);}}});
            second.setDispatcher(new Dispatcher(){public MockResponse dispatch(RecordedRequest r){try{return json(info("SameClass","new"));}catch(Exception e){throw new RuntimeException(e);}}});second.start();
            install(profile("换地址","SameClass","old"));ActivityController<MainActivity> c=Robolectric.buildActivity(MainActivity.class).setup();try{MainActivity a=c.get();open(a);assertTrue(started.await(3,TimeUnit.SECONDS));
                ((EditText)field(a,"addressEdit")).setText(second.url("/").toString());Shadows.shadowOf(Looper.getMainLooper()).idleFor(750,TimeUnit.MILLISECONDS);await(()->hasCombo(a,"new"));
                release.countDown();Thread.sleep(100);Shadows.shadowOf(Looper.getMainLooper()).idle();assertTrue(hasCombo(a,"new"));assertFalse(hasCombo(a,"old"));
            }finally{release.countDown();c.pause().stop().destroy();}}
    }
    @Test public void removedChoiceKeepsOriginalValueAndRequiresExplicitReplacement()throws Exception{
        try(MockWebServer s=server(info("RemovedA","available"))){install(profile("已删除选项","RemovedA","removed"));
            ActivityController<MainActivity> c=Robolectric.buildActivity(MainActivity.class).setup();try{MainActivity a=c.get();open(a);await(()->hasCombo(a,"available"));
                java.lang.reflect.Method lenient=null,strict=null;
                for(java.lang.reflect.Method m:MainActivity.class.getDeclaredMethods()){
                    if(m.getName().equals("readFieldValueLenient")){lenient=m;m.setAccessible(true);}if(m.getName().equals("readFieldValue")){strict=m;m.setAccessible(true);}
                }
                for(Object b:(List<?>)field(a,"fieldBindings"))if(((WorkflowUtils.FieldChoice)field(b,"choice")).inputName.equals("engine")){
                    assertEquals("removed",lenient.invoke(a,b));try{strict.invoke(a,b);fail();}catch(java.lang.reflect.InvocationTargetException expected){assertTrue(expected.getCause().getMessage().contains("不是当前 ComfyUI"));}
                }
                ((Set<String>)field(a,"expandedParameterNodes")).add("1");java.lang.reflect.Method rebuild=MainActivity.class.getDeclaredMethod("rebuildParameterControls");rebuild.setAccessible(true);rebuild.invoke(a);
                for(Object b:(List<?>)field(a,"fieldBindings"))if(((WorkflowUtils.FieldChoice)field(b,"choice")).inputName.equals("engine")){
                    assertTrue(((Spinner)field(b,"spinnerView")).getSelectedItem().toString().startsWith("removed（"));assertEquals("removed",lenient.invoke(a,b));
                }
            }finally{c.pause().stop().destroy();}}
    }
    @Test public void sameProfileVariantChangeLoadsItsOwnClassesWithPanelOpen()throws Exception{
        JSONObject schema=info("VariantA","a");schema.put("VariantB",info("VariantB","b").get("VariantB"));
        try(MockWebServer s=server(schema)){install(profile("合集参数","VariantA","a"));ActivityController<MainActivity> c=Robolectric.buildActivity(MainActivity.class).setup();try{MainActivity a=c.get();open(a);await(()->hasCombo(a,"a"));
                WorkflowProfile p=(WorkflowProfile)field(a,"activeProfile");p.activeVariantId="other";p.promptJson=profile("other","VariantB","b").promptJson;
                java.lang.reflect.Method rebuild=MainActivity.class.getDeclaredMethod("rebuildDynamicControls");rebuild.setAccessible(true);rebuild.invoke(a);await(()->hasCombo(a,"b"));assertFalse(hasCombo(a,"a"));
            }finally{c.pause().stop().destroy();}}
    }
}
