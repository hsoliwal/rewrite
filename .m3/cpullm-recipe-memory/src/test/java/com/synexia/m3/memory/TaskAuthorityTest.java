// SPDX-License-Identifier: Apache-2.0
package com.synexia.m3.memory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static com.synexia.m3.memory.TaskAuthority.State.*;
import static com.synexia.m3.memory.TaskMemory.Action.*;
import static com.synexia.m3.memory.RecipeMemory.Gate.PASS;

final class TaskAuthorityTest {
    private static final String TASK = Ledger.digest("stable task");
    private static final String CTX = "java21";
    private static final String BEFORE = "class A { String f(String x) { return x.trim(); } }";
    private static final String AFTER = BEFORE.replace("trim", "strip");
    private static final String INPUT = Ledger.digest(BEFORE);
    private static final byte[] RAW = "authority snapshot".getBytes(StandardCharsets.UTF_8);
    @TempDir Path store;

    private static TaskAuthority.Pin pin(long rev, long epoch, TaskAuthority.State state) {
        return new TaskAuthority.Pin("host", "venue", rev, epoch, Ledger.digest(RAW), state);
    }

    private String capture(TaskAuthority host, TaskAuthority.Pin pin) throws IOException {
        var b = host.binding(TASK,pin,CTX);
        var meta = new RecipePlan.Metadata("replace trim", Set.of("java"),"same-origin",b.context(),"");
        Path metadata = Files.write(store.resolve("meta.json"),Ledger.JSON.writeValueAsBytes(meta));
        Path source = Files.writeString(store.resolve("before.txt"),BEFORE);
        Path expected = Files.writeString(store.resolve("after.txt"),AFTER);
        var result = assertInstanceOf(EditCapture.Result.class,host.submit(TASK,pin,CTX,"task-capture",
                INPUT,metadata.toString(),source.toString(),expected.toString()));
        return result.id();
    }

    @Test
    void withdrawalSurvivesReopenAndCannotReusePreviouslyReviewedBytes() throws IOException {
        var active=pin(1,1,ACTIVE);
        var withdrawn=pin(1,2,WITHDRAWN);
        var newRevision=pin(2,3,ACTIVE);
        var host=new TaskAuthority(store);
        assertThrows(IOException.class,()->host.binding(TASK,active,CTX));
        host.publish(TASK,active,RAW);
        String old=capture(host,active);
        var memory=new RecipeMemory(store);
        memory.review(new RecipeMemory.Review(old,Ledger.digest("independent"),PASS,PASS,PASS,PASS,PASS));
        assertEquals(VERIFIED,host.resolve(TASK,active,CTX,INPUT,"unrelated").state());
        assertEquals(AFTER,host.replay(TASK,active,CTX,BEFORE).output());
        host.publish(TASK,withdrawn,RAW);
        var reopened=new TaskAuthority(store);
        assertThrows(IOException.class,()->reopened.resolve(TASK,active,CTX,INPUT,"unrelated"));
        assertThrows(IOException.class,()->reopened.replay(TASK,withdrawn,CTX,BEFORE));
        assertThrows(IllegalArgumentException.class,()->reopened.publish(TASK,active,RAW));
        assertEquals(false,reopened.asOf(TASK,active).get("authorized"));
        assertEquals(RecipeMemory.State.VERIFIED,memory.state(old));
        reopened.publish(TASK,newRevision,RAW);
        assertEquals(MISS,reopened.resolve(TASK,newRevision,CTX,INPUT,"unrelated").state());
        assertThrows(IllegalStateException.class,()->reopened.replay(TASK,newRevision,CTX,BEFORE));
        String fresh=capture(reopened,newRevision);
        assertNotEquals(old,fresh);
        assertEquals(CANDIDATE,reopened.resolve(TASK,newRevision,CTX,INPUT,"unrelated").state());
        assertThrows(IllegalStateException.class,()->reopened.replay(TASK,newRevision,CTX,BEFORE));
    }

    /** Child fixture terminates after the real task recovery receipt is committed. */
    public static void main(String[] args) throws IOException {
        Path store = Path.of(args[0]);
        var active = pin(1,1,ACTIVE);
        var b = new TaskAuthority(store).binding(TASK,active,CTX);
        var tasks = new TaskMemory(store, stage -> {
            if (stage == Recovery.Stage.PREPARED) Runtime.getRuntime().halt(73);
        });
        var meta = new RecipePlan.Metadata("replace trim",Set.of("java"),"same-origin",b.context(),"");
        tasks.submit(b.task(),b.context(),INPUT,
                writer -> new EditCapture(store).capture(meta,BEFORE,AFTER,writer));
        throw new AssertionError("missing interruption");
    }

    @Test
    void interruptedOldEpochCannotRecoverIntoNewAuthority() throws Exception {
        var active=pin(1,1,ACTIVE);
        var host=new TaskAuthority(store);
        host.publish(TASK,active,RAW);
        var bound=host.binding(TASK,active,CTX);
        String cp=System.getProperty("surefire.test.class.path",System.getProperty("java.class.path"));
        Path executable=Path.of(System.getProperty("java.home"),"bin","java");
        var child=new ProcessBuilder(executable.toString(),"-cp",cp,TaskAuthorityTest.class.getName(),
                store.toString()).inheritIO().start();
        try {
            assertTrue(child.waitFor(120,java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(73,child.exitValue());
        } finally {
            if(child.isAlive()) child.destroyForcibly();
        }
        Path pending=store.resolve("recovery").resolve(bound.task());
        assertEquals(1,Ledger.ids(pending).size());
        host.publish(TASK,pin(1,2,WITHDRAWN),RAW);
        var restarted=new TaskAuthority(store);
        assertThrows(IOException.class,()->restarted.resolve(TASK,active,CTX,INPUT,"irrelevant"));
        assertEquals(1,Ledger.ids(pending).size());
        var next=pin(2,3,ACTIVE);
        restarted.publish(TASK,next,RAW);
        assertEquals(MISS,restarted.resolve(TASK,next,CTX,INPUT,"irrelevant").state());
        assertEquals(1,Ledger.ids(pending).size());
        // Old recoverable evidence is retained, but only the legacy diagnostic path can inspect it.
        assertEquals(CANDIDATE,new TaskMemory(store).resolve(bound.task(),bound.context(),INPUT,"").state());
        assertEquals(0,Ledger.ids(pending).size());
        assertThrows(IllegalStateException.class,()->restarted.replay(TASK,next,CTX,BEFORE));
        assertThrows(IOException.class,()->restarted.replay(TASK,active,CTX,BEFORE));
    }

    @Test
    void scopeRollbackConflictAndBrokenHistoryRefuse() throws IOException {
        var first=pin(1,1,ACTIVE);
        var latest=pin(1,2,WITHDRAWN);
        var host=new TaskAuthority(store);
        assertThrows(IllegalArgumentException.class,()->host.publish(TASK,first,new byte[0]));
        String entry=host.publish(TASK,first,RAW);
        assertEquals(entry,host.publish(TASK,first,RAW));
        assertThrows(IllegalArgumentException.class,()->host.publish(TASK,pin(1,2,ACTIVE),RAW));
        assertThrows(IllegalArgumentException.class,()->host.publish(TASK,new TaskAuthority.Pin(
                "host","elsewhere",2,2,Ledger.digest(RAW),ACTIVE),RAW));
        host.publish(TASK,latest,RAW);
        assertThrows(IllegalArgumentException.class,()->host.publish(TASK,pin(1,3,ACTIVE),RAW));
        assertThrows(IOException.class,()->host.asOf(TASK,pin(7,9,ACTIVE)));
        // A missing predecessor must not turn a journal into a cache miss.
        Files.delete(store.resolve("authority").resolve(TASK).resolve(entry+".json"));
        assertThrows(IOException.class,()->new TaskAuthority(store).binding(TASK,latest,CTX));
    }
}
