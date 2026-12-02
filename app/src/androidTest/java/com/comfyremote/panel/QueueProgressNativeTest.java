package com.comfyremote.panel;

import android.app.Instrumentation;
import android.content.*;
import android.os.SystemClock;
import android.view.*;
import android.widget.*;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import okhttp3.*;
import okhttp3.mockwebserver.*;
import okhttp3.mockwebserver.Dispatcher;
import org.json.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class QueueProgressNativeTest {
    private Instrumentation inst(){return InstrumentationRegistry.getInstrumentation();}
    private Context app(){return inst().getTargetContext();}
    private void await(java.util.function.BooleanSupplier ready)throws Exception{long until=SystemClock.elapsedRealtime()+12000;while(!ready.getAsBoolean()&&SystemClock.elapsedRealtime()<until)Thread.sleep(30);assertTrue("queue did not reflect server state",ready.getAsBoolean());}
    private boolean contains(View root,String text){if(root instanceof TextView&&((TextView)root).getText().toString().contains(text))return true;if(root instanceof ViewGroup)for(int i=0;i<((ViewGroup)root).getChildCount();i++)if(contains(((ViewGroup)root).getChildAt(i),text))return true;return false;}
    private void awaitLabel(QueueActivity activity,String text)throws Exception{AtomicBoolean result=new AtomicBoolean();await(()->{inst().runOnMainSync(()->result.set(contains(activity.getWindow().getDecorView(),text)));return result.get();});}
    private String message(String type,String id,String node,int value,int max)throws Exception{return new JSONObject().put("type",type).put("data",new JSONObject().put("prompt_id",id).put("node",node).put("value",value).put("max",max)).toString();}
    private QueueActivity launch(){return (QueueActivity)inst().startActivitySync(new Intent(app(),QueueActivity.class).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK));}
    @Test public void liveQueueUsesRawStepProgressAcrossNodesAndReopenThenConfirmsCompletion()throws Exception{
        String id="native-progress-"+UUID.randomUUID();AtomicReference<WebSocket> ws=new AtomicReference<>();AtomicReference<String> state=new AtomicReference<>("pending");List<String> paths=new CopyOnWriteArrayList<>();
        try(MockWebServer s=new MockWebServer()){
            s.setDispatcher(new Dispatcher(){public MockResponse dispatch(RecordedRequest r){paths.add(r.getPath());
                if(r.getPath().startsWith("/ws"))return new MockResponse().withWebSocketUpgrade(new WebSocketListener(){public void onOpen(WebSocket socket,Response response){ws.set(socket);}});
                if(r.getPath().startsWith("/api/jobs/"))return json("{\"id\":\""+id+"\",\"status\":\""+state.get()+"\"}");
                if(r.getPath().startsWith("/history/"))return json("completed".equals(state.get())?"{\""+id+"\":{\"status\":{\"completed\":true,\"status_str\":\"success\"},\"outputs\":{}}}":"{}");
                if(r.getPath().startsWith("/history?"))return json("{}");return new MockResponse().setResponseCode(404);
            }private MockResponse json(String text){return new MockResponse().setHeader("Content-Type","application/json").setBody(text);}});s.start();
            JobRecord j=JobRecord.create("wf-progress","真实进度回归","","",s.url("/").toString(),"");JobStore.add(app(),j);JobStore.attachPrompt(app(),j.localId,id,"native-client-"+UUID.randomUUID());
            QueueActivity activity=launch();try{
                await(()->ws.get()!=null);awaitLabel(activity,"正在电脑端排队");state.set("in_progress");await(()->JobRecord.RUNNING.equals(JobStore.find(app(),j.localId).status));
                ws.get().send(message("progress",id,"A",6,20));await(()->JobStore.find(app(),j.localId).progressPercent==30);awaitLabel(activity,"6 / 20 · 30%");
                inst().runOnMainSync(()->assertFalse(contains(activity.getWindow().getDecorView(),"总体进度")));
                ws.get().send(message("progress",id,"A",20,20));await(()->JobStore.find(app(),j.localId).progressPercent==100);assertEquals(JobRecord.RUNNING,JobStore.find(app(),j.localId).status);
                ws.get().send(message("executing",id,"B",0,0));ws.get().send(message("progress",id,"B",1,20));await(()->JobStore.find(app(),j.localId).progressPercent==5);awaitLabel(activity,"1 / 20 · 5%");
                inst().runOnMainSync(activity::finish);inst().waitForIdleSync();QueueActivity reopened=launch();try{
                    awaitLabel(reopened,"1 / 20 · 5%");state.set("completed");await(()->JobRecord.COMPLETED.equals(JobStore.find(app(),j.localId).status));awaitLabel(reopened,"任务已完成 · 100%");
                }finally{inst().runOnMainSync(reopened::finish);}
                assertTrue(paths.stream().anyMatch(p->p.startsWith("/api/jobs/")));assertFalse(paths.contains("/queue"));assertFalse(paths.stream().anyMatch(p->p.startsWith("/view")));
                android.util.Log.i("QueueProgressTruth","websocket=true raw_ratio=30 next_node=5 node_100_not_task_done=true reopen=true server_completion=true whole_queue_requests=0");
            }finally{if(!activity.isFinishing())inst().runOnMainSync(activity::finish);if(!JobStore.find(app(),j.localId).isTerminal())JobStore.updateStatus(app(),j.localId,JobRecord.CANCELLED,"test cleanup",-1);}
        }
    }
}
