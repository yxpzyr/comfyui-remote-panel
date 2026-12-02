package com.comfyremote.panel;

import android.app.Application;
import android.os.Looper;
import android.widget.*;
import android.view.*;
import org.json.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.*;
import okhttp3.*;
import okhttp3.mockwebserver.*;
import okhttp3.mockwebserver.Dispatcher;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
public class QueueProgressTruthTest {
    private Application app(){return RuntimeEnvironment.getApplication();}
    private JobRecord job(String prompt,String server){JobRecord j=JobRecord.create("wf","queue-test","","",server,"");JobStore.add(app(),j);JobStore.attachPrompt(app(),j.localId,prompt,"c-"+UUID.randomUUID());return JobStore.find(app(),j.localId);}
    private void start(JobRecord j)throws Exception{Method m=GenerationManager.class.getDeclaredMethod("startProgressSocket",android.content.Context.class,String.class,String.class,String.class,String.class);m.setAccessible(true);m.invoke(null,app(),j.localId,j.promptId,j.clientId,j.server);}
    private void close(JobRecord j)throws Exception{Method m=GenerationManager.class.getDeclaredMethod("closeSocket",String.class);m.setAccessible(true);m.invoke(null,j.promptId);}
    private void await(java.util.function.BooleanSupplier ready)throws Exception{long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);while(System.nanoTime()<until){Shadows.shadowOf(Looper.getMainLooper()).idle();if(ready.getAsBoolean())return;Thread.sleep(10);}assertTrue("expected server state was not reflected",ready.getAsBoolean());}
    private MockResponse json(String s){return new MockResponse().setBody(s).setHeader("Content-Type","application/json");}
    private String msg(String type,String prompt,String node,int value,int max)throws Exception{return new JSONObject().put("type",type).put("data",new JSONObject().put("prompt_id",prompt).put("node",node).put("value",value).put("max",max)).toString();}
    @Test public void websocketReportsActualNodeRatioAndResetsForNextNode()throws Exception{
        AtomicReference<WebSocket> ws=new AtomicReference<>();
        try(MockWebServer s=new MockWebServer()){s.enqueue(new MockResponse().withWebSocketUpgrade(new WebSocketListener(){public void onOpen(WebSocket socket,Response r){ws.set(socket);}}));s.start();JobRecord j=job("ratio-"+UUID.randomUUID(),s.url("/").toString());start(j);
            try{await(()->ws.get()!=null);ws.get().send(msg("progress",j.promptId,"samplerA",6,20));await(()->JobStore.find(app(),j.localId).progressPercent==30);
                assertEquals("node",JobStore.find(app(),j.localId).progressScope);assertEquals(6,JobStore.find(app(),j.localId).progressValue,0);
                ws.get().send(msg("progress",j.promptId,"samplerA",20,20));await(()->JobStore.find(app(),j.localId).progressPercent==100);assertEquals(JobRecord.RUNNING,JobStore.find(app(),j.localId).status);
                ws.get().send(msg("executing",j.promptId,"samplerB",0,0));ws.get().send(msg("progress",j.promptId,"samplerB",1,20));await(()->JobStore.find(app(),j.localId).progressPercent==5);
                assertEquals("samplerB",JobStore.find(app(),j.localId).currentNode);
            }finally{close(j);}}
    }
    @Test public void queueCardNeverLabelsNodeProgressAsWholeTaskProgress()throws Exception{
        JobRecord j=job("card", "8188");JobStore.updateProgress(app(),j.localId,50,"1","sampling");j=JobStore.find(app(),j.localId);
        QueueActivity activity=Robolectric.buildActivity(QueueActivity.class).create().get();
        Method card=QueueActivity.class.getDeclaredMethod("jobCard",JobRecord.class,Integer.class,LinearLayout.class);card.setAccessible(true);View view=(View)card.invoke(activity,j,null,null);
        List<String> labels=new ArrayList<>();labels(view,labels);assertTrue(labels.toString(),labels.stream().noneMatch(x->x.contains("总体进度")));assertTrue(labels.toString(),labels.stream().anyMatch(x->x.contains("当前阶段进度")&&x.contains("50%")));
        activity.finish();
    }
    private void labels(View v,List<String> out){if(v instanceof TextView)out.add(((TextView)v).getText().toString());if(v instanceof ViewGroup)for(int i=0;i<((ViewGroup)v).getChildCount();i++)labels(((ViewGroup)v).getChildAt(i),out);}
    @Test public void openSocketDoesNotPreventReconciliationOfAlreadyRunningTask()throws Exception{
        AtomicReference<WebSocket> ws=new AtomicReference<>();AtomicInteger stateCalls=new AtomicInteger();
        try(MockWebServer s=new MockWebServer()){s.setDispatcher(new Dispatcher(){public MockResponse dispatch(RecordedRequest r){
            if(r.getPath().startsWith("/ws"))return new MockResponse().withWebSocketUpgrade(new WebSocketListener(){public void onOpen(WebSocket socket,Response response){ws.set(socket);}});
            if(r.getPath().startsWith("/api/jobs/")){stateCalls.incrementAndGet();return json("{\"id\":\"reconnected\",\"status\":\"in_progress\"}");}
            if(r.getPath().startsWith("/history"))return json("{}");if(r.getPath().startsWith("/queue"))return json("{\"queue_running\":[[0,\"reconnected\",{},{}]],\"queue_pending\":[]}");return new MockResponse().setResponseCode(404);
        }});s.start();JobRecord j=job("reconnected",s.url("/").toString());start(j);try{await(()->ws.get()!=null);GenerationManager.monitorPrompt(app(),j.server,j.localId,j.promptId);await(()->JobRecord.RUNNING.equals(JobStore.find(app(),j.localId).status));assertTrue(stateCalls.get()>0);}finally{JobStore.updateStatus(app(),j.localId,JobRecord.CANCELLED,"test ended",-1);close(j);}}
    }
    @Test public void modernProgressStateUsesRunningLeafAndPreservesFractionalValues()throws Exception{
        AtomicReference<WebSocket> ws=new AtomicReference<>();try(MockWebServer s=new MockWebServer()){s.enqueue(new MockResponse().withWebSocketUpgrade(new WebSocketListener(){public void onOpen(WebSocket socket,Response r){ws.set(socket);}}));s.start();JobRecord j=job("state",s.url("/").toString());start(j);try{await(()->ws.get()!=null);
            JSONObject nodes=new JSONObject().put("old",new JSONObject().put("state","finished").put("value",20).put("max",20)).put("parent",new JSONObject().put("state","running").put("value",1).put("max",1))
                    .put("leaf",new JSONObject().put("state","running").put("parent_node_id","parent").put("value",1.5).put("max",10));
            ws.get().send(new JSONObject().put("type","progress_state").put("data",new JSONObject().put("prompt_id",j.promptId).put("nodes",nodes)).toString());await(()->JobStore.find(app(),j.localId).progressPercent==15);
            assertEquals("leaf",JobStore.find(app(),j.localId).currentNode);assertEquals(1.5,JobStore.find(app(),j.localId).progressValue,0);
        }finally{close(j);}}}
    @Test public void unscopedOrOtherTaskProgressCannotChangeThisTask()throws Exception{
        AtomicReference<WebSocket> ws=new AtomicReference<>();try(MockWebServer s=new MockWebServer()){s.enqueue(new MockResponse().withWebSocketUpgrade(new WebSocketListener(){public void onOpen(WebSocket socket,Response r){ws.set(socket);}}));s.start();JobRecord j=job("expected",s.url("/").toString());start(j);try{await(()->ws.get()!=null);
            ws.get().send(msg("progress","other","1",9,10));ws.get().send(msg("progress","","1",9,10));Thread.sleep(150);assertEquals(JobRecord.QUEUED,JobStore.find(app(),j.localId).status);assertEquals(0,JobStore.find(app(),j.localId).progressPercent);
            ws.get().send(msg("progress",j.promptId,"1",2,10));await(()->JobStore.find(app(),j.localId).progressPercent==20);
        }finally{close(j);}}}
    @Test public void throttlingFlushesTheLastUpdateAndDoesNotReviveEndedExecution()throws Exception{
        AtomicReference<WebSocket> ws=new AtomicReference<>();try(MockWebServer s=new MockWebServer()){s.enqueue(new MockResponse().withWebSocketUpgrade(new WebSocketListener(){public void onOpen(WebSocket socket,Response r){ws.set(socket);}}));s.start();JobRecord j=job("trailing",s.url("/").toString());start(j);try{await(()->ws.get()!=null);
            for(int v=1;v<=8;v++)ws.get().send(msg("progress",j.promptId,"1",v,10));await(()->JobStore.find(app(),j.localId).progressPercent==80);
            ws.get().send(msg("progress",j.promptId,"1",9,10));ws.get().send(new JSONObject().put("type","execution_success").put("data",new JSONObject().put("prompt_id",j.promptId)).toString());await(()->JobRecord.SYNCING.equals(JobStore.find(app(),j.localId).status));Thread.sleep(400);assertEquals(JobRecord.SYNCING,JobStore.find(app(),j.localId).status);
        }finally{close(j);}}}
    @Test public void serverCompletionWithoutMediaDoesNotWaitForInventedNinetyFivePercent()throws Exception{
        try(MockWebServer s=new MockWebServer()){s.setDispatcher(new Dispatcher(){public MockResponse dispatch(RecordedRequest r){if(r.getPath().startsWith("/api/jobs/"))return json("{\"id\":\"done-empty\",\"status\":\"completed\"}");if(r.getPath().startsWith("/history/done-empty"))return json("{\"done-empty\":{\"status\":{\"completed\":true,\"status_str\":\"success\"},\"outputs\":{}}}");if(r.getPath().startsWith("/history?"))return json("{}");return new MockResponse().setResponseCode(404);}});s.start();JobRecord j=job("done-empty",s.url("/").toString());GenerationManager.monitorPrompt(app(),j.server,j.localId,j.promptId);await(()->JobRecord.COMPLETED.equals(JobStore.find(app(),j.localId).status));assertEquals(100,JobStore.find(app(),j.localId).progressPercent);}
    }
    @Test public void legacySyntheticProgressAndNetworkUncertaintyDoNotBecomeNearCompletion()throws Exception{
        JobRecord old=job("legacy","8188");JSONObject raw=old.toJson().put("status",JobRecord.RUNNING).put("progress_percent",92);raw.remove("progress_scope");raw.remove("progress_max");JobRecord migrated=JobRecord.fromJson(raw);assertTrue(ProgressDisplay.forJob(migrated).indeterminate);
        JobStore.updateStatus(app(),old.localId,JobRecord.SYNCING,"sync",-1);assertEquals(0,JobStore.find(app(),old.localId).progressPercent);
        JobStore.updateStatus(app(),old.localId,JobRecord.VERIFYING,"connection lost",-1);assertTrue(ProgressDisplay.forJob(JobStore.find(app(),old.localId)).indeterminate);
    }
}
