package com.comfyremote.panel;

import org.json.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.*;
import okhttp3.mockwebserver.*;
import java.nio.file.Files;
import java.util.*;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
public class ParameterMetadataCacheTest {
    private android.content.Context app(){return RuntimeEnvironment.getApplication();}
    private JSONObject schema(String option)throws Exception{return new JSONObject().put("My Node",new JSONObject().put("input",new JSONObject().put("required",new JSONObject().put("engine",new JSONArray().put(new JSONArray().put(option).put(2).put(true))))));}
    private Set<String> names(){return Collections.singleton("My Node");}
    private MockResponse json(JSONObject info){return new MockResponse().setBody(info.toString());}
    @Test public void cachesOnlyRequestedInputsAndFreshOptionsAvoidRequests()throws Exception{
        try(MockWebServer s=new MockWebServer()){s.enqueue(json(schema("first")));s.start();String base=s.url("/").toString();
            ParameterMetadataCache.Snapshot a=ParameterMetadataCache.refresh(app(),base,names(),false,()->true);assertTrue(a.complete());assertTrue(a.fresh());assertEquals("/object_info/My%20Node",s.takeRequest().getPath());
            ParameterMetadataCache.Snapshot b=ParameterMetadataCache.refresh(app(),base,names(),false,()->true);assertEquals(a.info.toString(),b.info.toString());assertEquals(1,s.getRequestCount());
            JSONArray choices=b.info.getJSONObject("My Node").getJSONObject("input").getJSONObject("required").getJSONArray("engine").getJSONArray(0);assertEquals(2,choices.getInt(1));assertTrue(choices.getBoolean(2));
        }
    }
    @Test public void manualDetectionBypassesFreshCacheAndServerCachesAreIsolated()throws Exception{
        try(MockWebServer a=new MockWebServer();MockWebServer b=new MockWebServer()){a.enqueue(json(schema("old")));a.enqueue(json(schema("latest")));b.enqueue(json(schema("other")));a.start();b.start();String x=a.url("/").toString(),y=b.url("/").toString();
            ParameterMetadataCache.refresh(app(),x,names(),false,()->true);ParameterMetadataCache.refresh(app(),x,names(),true,()->true);ParameterMetadataCache.refresh(app(),y,names(),false,()->true);
            assertTrue(ParameterMetadataCache.load(app(),x,names()).info.toString().contains("latest"));assertFalse(ParameterMetadataCache.load(app(),x,names()).info.toString().contains("other"));assertEquals(2,a.getRequestCount());assertEquals(1,b.getRequestCount());}
    }
    @Test public void oldDefinitionsRefreshAndTransientFailureRetainsOfflineOptions()throws Exception{
        try(MockWebServer s=new MockWebServer()){s.enqueue(json(schema("kept")));s.start();String base=s.url("/").toString();ParameterMetadataCache.refresh(app(),base,names(),false,()->true);
            java.io.File file=ParameterMetadataCache.file(app(),base);JSONObject entries=new JSONObject(Files.readString(file.toPath()));entries.getJSONObject("My Node").put("at",1);Files.writeString(file.toPath(),entries.toString());
            assertFalse(ParameterMetadataCache.load(app(),base,names()).fresh());s.enqueue(new MockResponse().setResponseCode(503));s.enqueue(new MockResponse().setResponseCode(503));
            try{ParameterMetadataCache.refresh(app(),base,names(),false,()->true);fail();}catch(Exception expected){}
            assertTrue(ParameterMetadataCache.load(app(),base,names()).info.toString().contains("kept"));s.enqueue(json(schema("updated")));assertTrue(ParameterMetadataCache.refresh(app(),base,names(),false,()->true).info.toString().contains("updated"));}
    }
    @Test public void corruptDiskCacheRebuildsFromServerAndCancellationSendsNoRequests()throws Exception{
        try(MockWebServer s=new MockWebServer()){s.enqueue(json(schema("repaired")));s.start();String base=s.url("/").toString();Files.writeString(ParameterMetadataCache.file(app(),base).toPath(),"broken JSON");
            assertFalse(ParameterMetadataCache.load(app(),base,names()).complete());ParameterMetadataCache.refresh(app(),base,names(),false,()->false);assertEquals(0,s.getRequestCount());
            assertTrue(ParameterMetadataCache.refresh(app(),base,names(),false,()->true).complete());assertEquals(1,s.getRequestCount());}
    }
    @Test public void unsupportedClassRouteFallsBackToAggregateOnlyOnce()throws Exception{
        try(MockWebServer s=new MockWebServer()){s.enqueue(new MockResponse().setResponseCode(404));s.enqueue(new MockResponse().setResponseCode(404));s.enqueue(json(schema("legacy")));s.start();
            assertTrue(ParameterMetadataCache.refresh(app(),s.url("/").toString(),names(),false,()->true).complete());assertEquals(3,s.getRequestCount());assertEquals("/object_info/My%20Node",s.takeRequest().getPath());assertEquals("/api/object_info/My%20Node",s.takeRequest().getPath());assertEquals("/object_info",s.takeRequest().getPath());}
    }
    @Test public void unknownClassDoesNotEraseOldDefinitionOrClaimFreshCompletion()throws Exception{
        try(MockWebServer s=new MockWebServer()){s.enqueue(json(schema("keep")));s.enqueue(json(new JSONObject()));s.start();String base=s.url("/").toString();ParameterMetadataCache.refresh(app(),base,names(),false,()->true);
            java.io.File file=ParameterMetadataCache.file(app(),base);JSONObject entries=new JSONObject(Files.readString(file.toPath()));entries.getJSONObject("My Node").put("at",1);Files.writeString(file.toPath(),entries.toString());
            ParameterMetadataCache.Snapshot result=ParameterMetadataCache.refresh(app(),base,names(),true,()->true);assertTrue(result.complete());assertFalse(result.fresh());assertTrue(result.info.toString().contains("keep"));}
    }
}
