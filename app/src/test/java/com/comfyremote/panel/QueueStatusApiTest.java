package com.comfyremote.panel;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import okhttp3.mockwebserver.*;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
public class QueueStatusApiTest {
    @Test public void compactJobStatusDoesNotRequestWholeQueueOrMedia()throws Exception{
        try(MockWebServer s=new MockWebServer()){s.enqueue(new MockResponse().setBody("{\"id\":\"p\",\"status\":\"in_progress\",\"ignored_payload\":\""+new String(new char[1_000_000]).replace((char)0, 'x')+"\"}"));s.start();assertEquals(ComfyApiClient.QUEUE_RUNNING,new ComfyApiClient(s.url("/").toString()).getExecutionState("p"));assertEquals(1,s.getRequestCount());assertEquals("/api/jobs/p",s.takeRequest().getPath());}
    }
    @Test public void unsupportedSummaryRouteUsesSharedQueueCacheWithoutReprobingEachTask()throws Exception{
        try(MockWebServer s=new MockWebServer()){s.enqueue(new MockResponse().setResponseCode(404));s.enqueue(new MockResponse().setBody("{\"queue_running\":[[0,\"a\",{\"graph\":\""+new String(new char[1_000_000]).replace((char)0, 'x')+"\"},{}]],\"queue_pending\":[[1,\"b\",{},{}]]}"));s.start();ComfyApiClient api=new ComfyApiClient(s.url("/").toString());assertEquals(ComfyApiClient.QUEUE_RUNNING,api.getExecutionState("a"));assertEquals(ComfyApiClient.QUEUE_PENDING,api.getExecutionState("b"));assertEquals(2,s.getRequestCount());}
    }
    @Test public void mismatchedTaskIdIsAnErrorRatherThanEvidenceOfCompletion()throws Exception{
        try(MockWebServer s=new MockWebServer()){s.enqueue(new MockResponse().setBody("{\"id\":\"other\",\"status\":\"completed\"}"));s.start();try{new ComfyApiClient(s.url("/").toString()).getExecutionState("expected");fail();}catch(java.io.IOException expected){assertTrue(expected.getMessage().contains("编号不匹配"));}}
    }
    @Test public void jobStatusEnumMapsPendingAndTerminalStates()throws Exception{
        try(MockWebServer s=new MockWebServer()){s.start();ComfyApiClient api=new ComfyApiClient(s.url("/").toString());for(String status:new String[]{"pending","completed","failed","cancelled"}){s.enqueue(new MockResponse().setBody("{\"id\":\"p\",\"status\":\""+status+"\"}"));assertEquals(status,api.getExecutionState("p"));}}
    }
    @Test public void missingOldJobDoesNotDisableCompactStatusForOtherTasks()throws Exception{
        try(MockWebServer s=new MockWebServer()){s.enqueue(new MockResponse().setResponseCode(404).setBody("{\"error\":\"Job not found\"}"));s.enqueue(new MockResponse().setBody("{\"id\":\"live\",\"status\":\"in_progress\"}"));s.start();ComfyApiClient api=new ComfyApiClient(s.url("/").toString());assertEquals(ComfyApiClient.QUEUE_UNKNOWN,api.getExecutionState("old"));assertEquals(ComfyApiClient.QUEUE_RUNNING,api.getExecutionState("live"));assertEquals(2,s.getRequestCount());}
    }
}
