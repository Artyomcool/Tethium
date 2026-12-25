package dev.tethium.host;

import dev.tethium.agent.*;
import dev.tethium.core.SessionStore;
import dev.tethium.json.Json;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.concurrent.*;
import java.util.function.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(25)
class InterruptTest {
    @TempDir Path root;
    /** "Now" goes into the turn in progress: nothing is stopped, no queue or automation is paused, the message is in the history. */
    @Test void nowDeliversIntoTheRunningTurnWithoutStoppingAnything() throws Exception {
        var steered=new LinkedBlockingQueue<String>();var finish=new CountDownLatch(1);var cancelled=new java.util.concurrent.atomic.AtomicInteger();
        var adapter=new AgentAdapter(){
            public Provider provider(){return Provider.CODEX;}
            public Result run(Request request,Consumer<Event> events,Cancellation cancel) throws Exception {
                cancel.onSteer(message->steered.add(message.text()));
                while(!cancel.isCancelled()&&finish.getCount()>0)Thread.sleep(10);
                if(cancel.isCancelled()){cancelled.incrementAndGet();return new Result("thread",Status.CANCELLED,"");}
                return new Result("thread",Status.COMPLETED,"done");
            }
        };
        try(var host=new HostService(root,adapter);var c=new HostClient(host.descriptor())) {
            String project=c.post("/projects",Json.object("path",root.toString())).path("id").asText();
            String parent=c.post("/sessions",Json.object("projectId",project)).path("id").asText();
            String child=c.post("/sessions",Json.object("projectId",project,"parentId",parent)).path("id").asText();
            c.post("/sessions/"+parent+"/run",Json.object("prompt","parent-work"));c.post("/sessions/"+child+"/run",Json.object("prompt","child-work"));
            await(()->session(c,parent).path("running").asBoolean()&&session(c,child).path("running").asBoolean());
            c.post("/sessions/"+parent+"/run",Json.object("prompt","later","separate",true));
            var command=Json.object("requestId","now-1","prompt","fix-now");
            var receipt=c.post("/sessions/"+parent+"/interrupt",command);
            assertEquals("running",receipt.path("delivered").asText(),receipt.toString());
            var delivered=steered.poll(5,TimeUnit.SECONDS);
            assertTrue(delivered.startsWith("fix-now")&&delivered.contains("Answer it in your reply text first"),delivered);
            assertEquals(receipt,c.post("/sessions/"+parent+"/interrupt",command),"a repeated request is not delivered twice");
            assertNull(steered.poll(200,TimeUnit.MILLISECONDS));
            assertTrue(session(c,parent).path("running").asBoolean());assertTrue(session(c,child).path("running").asBoolean());
            assertFalse(session(c,parent).path("queuePaused").asBoolean());assertFalse(session(c,child).path("queuePaused").asBoolean());
            assertEquals(1,session(c,parent).path("queued").asInt(),"the ordinary queue stays as it was");
            boolean recorded=false;for(var m:c.get("/state?session="+parent).path("conversation").path("messages"))recorded|=m.path("role").asText().equals("user")&&m.path("text").asText().endsWith("fix-now");
            assertTrue(recorded,"the delivered message is the user's message in the history");
            finish.countDown();await(()->!session(c,parent).path("running").asBoolean()&&!session(c,child).path("running").asBoolean());
            assertEquals(0,cancelled.get());
        }
    }
    /** The run's text before a "now" message is published above it and the rest follows below, nothing doubled. */
    @Test void nowSplitsTheRunTextAroundTheMessage() throws Exception {
        var steered=new LinkedBlockingQueue<String>();var finish=new CountDownLatch(1);
        var adapter=new AgentAdapter(){
            public Provider provider(){return Provider.CODEX;}
            public Result run(Request request,Consumer<Event> events,Cancellation cancel) throws Exception {
                cancel.onSteer(message->steered.add(message.text()));
                events.accept(new Event("text","BEFORE-PART",Json.object()));
                assertTrue(steered.poll(5,TimeUnit.SECONDS)!=null);
                events.accept(new Event("text"," AFTER-PART",Json.object()));
                assertTrue(finish.await(5,TimeUnit.SECONDS));
                return new Result("thread",Status.COMPLETED,"BEFORE-PART AFTER-PART");
            }
        };
        try(var host=new HostService(root,adapter);var c=new HostClient(host.descriptor())) {
            String project=c.post("/projects",Json.object("path",root.toString())).path("id").asText();
            String id=c.post("/sessions",Json.object("projectId",project)).path("id").asText();
            c.post("/sessions/"+id+"/run",Json.object("prompt","work"));
            await(()->session(c,id).path("running").asBoolean());Thread.sleep(300);
            assertEquals("running",c.post("/sessions/"+id+"/interrupt",Json.object("requestId","now-split","prompt","MID-MESSAGE")).path("delivered").asText());
            Thread.sleep(300);finish.countDown();await(()->!session(c,id).path("running").asBoolean());
            var texts=new java.util.ArrayList<String>();
            for(var m:c.get("/state?session="+id).path("conversation").path("messages"))if(!m.path("role").asText().equals("system"))texts.add(m.path("role").asText()+":"+m.path("text").asText().strip());
            int before=-1,mid=-1,after=-1;
            for(int i=0;i<texts.size();i++){String t=texts.get(i);if(t.startsWith("assistant:")&&t.contains("BEFORE-PART"))before=i;if(t.startsWith("user:")&&t.endsWith("MID-MESSAGE"))mid=i;if(t.startsWith("assistant:")&&t.contains("AFTER-PART"))after=i;}
            assertTrue(before>=0&&mid>before&&after>mid,texts.toString());
            assertFalse(texts.get(after).contains("BEFORE-PART"),"the part above the message is not repeated: "+texts);
        }
    }
    /** An executor that cannot take a message mid-turn gets it first, right after its turn, still without stopping it. */
    @Test void nowQueuesFirstWhenTheTurnCannotTakeIt() throws Exception {
        var starts=new LinkedBlockingQueue<String>();var finish=new Semaphore(0);var cancelled=new java.util.concurrent.atomic.AtomicInteger();
        var adapter=new AgentAdapter(){
            public Provider provider(){return Provider.CODEX;}
            public Result run(Request request,Consumer<Event> events,Cancellation cancel) throws Exception {
                starts.add(request.prompt());
                while(!cancel.isCancelled()&&!finish.tryAcquire(10,TimeUnit.MILLISECONDS)){}
                if(cancel.isCancelled()){cancelled.incrementAndGet();return new Result("thread",Status.CANCELLED,"");}
                return new Result("thread",Status.COMPLETED,"done");
            }
        };
        try(var host=new HostService(root,adapter);var c=new HostClient(host.descriptor())) {
            String project=c.post("/projects",Json.object("path",root.toString())).path("id").asText();
            String id=c.post("/sessions",Json.object("projectId",project)).path("id").asText();
            c.post("/sessions/"+id+"/run",Json.object("prompt","work"));assertTrue(starts.poll(5,TimeUnit.SECONDS).endsWith("work"));
            c.post("/sessions/"+id+"/run",Json.object("prompt","ordinary","separate",true));
            var receipt=c.post("/sessions/"+id+"/interrupt",Json.object("requestId","now-2","prompt","urgent"));
            assertFalse(receipt.has("delivered"),receipt.toString());
            assertNull(starts.poll(200,TimeUnit.MILLISECONDS),"the turn in progress is not stopped");
            finish.release();
            assertTrue(starts.poll(5,TimeUnit.SECONDS).endsWith("urgent"),"the urgent message goes before the ordinary queue");
            finish.release();assertTrue(starts.poll(5,TimeUnit.SECONDS).endsWith("ordinary"));
            finish.release();await(()->!session(c,id).path("running").asBoolean());
            assertEquals(0,cancelled.get());
        }
    }
    @Test void pendingQuestionRemainsMarkedAfterViewingAndClearsAfterAnswer() throws Exception {
        var adapter=new AgentAdapter(){
            public Provider provider(){return Provider.CODEX;}
            public Result run(Request r,Consumer<Event> events,Cancellation cancel)throws Exception{
                r.requests().handle("item/tool/requestUserInput",Json.object("questions",Json.MAPPER.createArrayNode()),cancel);
                return new Result("thread",Status.COMPLETED,"done");
            }
        };
        try(var host=new HostService(root,adapter);var c=new HostClient(host.descriptor())){
            String project=c.post("/projects",Json.object("path",root.toString())).path("id").asText();
            String id=c.post("/sessions",Json.object("projectId",project)).path("id").asText();c.post("/sessions/"+id+"/run",Json.object("prompt","ask"));
            await(()->session(c,id).path("attention").path("kind").asText().equals("question"));
            c.post("/sessions/"+id+"/seen",Json.object("version",0));assertEquals("question",session(c,id).path("attention").path("kind").asText());
            var request=c.get("/state?session="+id).path("conversation").path("requests").get(0);
            c.post("/answer",Json.object("id",request.path("id"),"answer",Json.object()));await(()->!session(c,id).path("running").asBoolean());
            assertEquals("finished",session(c,id).path("attention").path("kind").asText());
        }
    }
    private static JsonNode session(HostClient c,String id)throws Exception {for(var s:c.get("/state").path("sessions"))if(s.path("id").asText().equals(id))return s;throw new AssertionError();}
    private interface Check{boolean get()throws Exception;}
    private static void await(Check check)throws Exception {long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);while(System.nanoTime()<end){if(check.get())return;Thread.sleep(20);}throw new AssertionError("Timed out");}
}
