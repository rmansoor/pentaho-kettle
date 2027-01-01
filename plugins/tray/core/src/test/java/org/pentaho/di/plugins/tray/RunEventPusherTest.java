/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.plugins.tray;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.apache.http.impl.client.CloseableHttpClient;
import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.pentaho.di.core.logging.KettleLogStore;
import org.pentaho.di.core.logging.LogChannel;
import org.pentaho.di.core.util.HttpClientManager;

import com.fasterxml.jackson.databind.JsonNode;

/** {@link RunEventPusher} against a stub Tray (CWDI-209): what a push carries, and how a run's stream ends. */
public class RunEventPusherTest {

  static final String JOB_ID = "6f1c2d7e-0001-4a1b-8c2d-000000000209";
  static final String PATH = "/api/v1/runs/" + JOB_ID + "/events";
  static final String TOKEN = "test-registration-token";
  static final String SECRET = "worker-secret-0123456789";

  StubTray tray;
  ScheduledExecutorService executor;
  RunEventPusher pusher;
  volatile String secret = SECRET;

  @BeforeClass
  public static void logStore() {
    KettleLogStore.init();
  }

  @Before
  public void setUp() throws Exception {
    tray = new StubTray();
    executor = Executors.newSingleThreadScheduledExecutor();
    CloseableHttpClient http = HttpClientManager.getInstance().createBuilder()
      .setConnectionTimeout( 2000 ).setSocketTimeout( 2000 ).build();
    pusher = new RunEventPusher( tray.url(), TOKEN, JOB_ID, "w1", "carte-1", () -> secret,
      TrayCallGuard.SYSTEM_CLOCK, new LogChannel( "test" ), http, executor );
  }

  @After
  public void tearDown() {
    pusher.close();
    executor.shutdownNow();
    tray.close();
  }

  /**
   * The same vector is in Tray's PushSignaturesTest, and was computed independently in Python (which also reproduces
   * CWDI-217's): what this worker signs, Tray must accept, byte for byte.
   */
  @Test
  public void aPushIsSignedAsTrayChecksIt() {
    byte[] body = ( "{\"workerId\":\"w1\",\"carteId\":\"carte-1\",\"events\":[{\"kind\":\"status\","
      + "\"at\":1765500000000,\"data\":{\"state\":\"running\"}}]}" ).getBytes( StandardCharsets.UTF_8 );
    assertEquals( "v1 t=1765500000,n=nonce-000000000002,s=bLHE1VFTai4R2sRjykQ9bYm_sgWh_CWVTFpDdN5RPXA",
      TraySignature.sign( TraySignature.key( SECRET ), "POST", PATH, 1_765_500_000L, "nonce-000000000002", body ) );
  }

  @Test
  public void aPushCarriesTheRegistrationTokenAndTheWorkersSignatureOverItsBody() {
    pusher.enqueue( "status", RunEventAttacher.run(), Map.of( "state", "running" ) );
    pusher.enqueue( "log", RunEventAttacher.run(), Map.of( "message", "starting" ) );
    pusher.flush();

    List<StubTray.Request> pushes = pushes();
    assertEquals( 1, pushes.size() );
    StubTray.Request req = pushes.get( 0 );
    assertEquals( PATH, req.path );
    assertEquals( "Bearer " + TOKEN, req.authorization );
    assertNull( "the secret itself is never sent", req.secret );
    // Checked the way Tray checks it: the same key, over the method, the path and the exact body bytes.
    assertNull( new TraySignature().verify( req.signature, SECRET, "POST", PATH, req.raw,
      TrayCallGuard.SYSTEM_CLOCK.getAsLong() ) );
    assertEquals( "w1", req.body.path( "workerId" ).asText() );
    assertEquals( "carte-1", req.body.path( "carteId" ).asText() );
    assertEquals( List.of( "status", "log" ), kinds( req ) );
  }

  @Test
  public void everyPushHasAFreshNonce() {
    pusher.enqueue( "status", null, Map.of() );
    pusher.flush();
    pusher.enqueue( "status", null, Map.of() );
    pusher.flush();
    List<StubTray.Request> pushes = pushes();
    assertEquals( 2, pushes.size() );
    assertFalse( pushes.get( 0 ).signature.equals( pushes.get( 1 ).signature ) );
  }

  @Test
  public void rowsAndAnEndQueuedByHandAreNotSent() {
    pusher.enqueue( "rows", null, Map.of( "rows", "[[1,2]]" ) );
    pusher.enqueue( "end", null, Map.of( "state", "finished" ) );
    pusher.flush();
    assertTrue( pushes().isEmpty() );
  }

  @Test
  public void finishSendsTheEndAndStopsThePushersThread() throws Exception {
    pusher.enqueue( "status", RunEventAttacher.run(), Map.of( "state", "running" ) );
    pusher.finish( "finished" );
    pusher.finish( "failed" ); // only the first counts

    assertTrue( StubTray.await( () -> pusher.isClosed(), 5000 ) );
    assertTrue( executor.awaitTermination( 5, TimeUnit.SECONDS ) );
    List<String> kinds = pushes().stream().flatMap( r -> kinds( r ).stream() ).collect( Collectors.toList() );
    assertEquals( List.of( "status", "end" ), kinds );
    JsonNode end = pushes().get( pushes().size() - 1 ).body.path( "events" ).get( kinds.size() - 1 );
    assertEquals( "finished", end.path( "data" ).path( "state" ).asText() );

    pusher.enqueue( "log", null, Map.of( "message", "after the end" ) );
    assertEquals( "nothing is sent after the end", 1, pushes().size() );
  }

  @Test
  public void logLinesGoInPushesUnderTrayLimitAndTheEndAfterTheLastOfThem() throws Exception {
    pusher.enqueue( "status", RunEventAttacher.run(), Map.of( "state", "running" ) );
    String text = "x".repeat( 10_000 );
    int prev = 0;
    for ( int nr = 1; nr <= 300; nr++ ) {
      assertTrue( pusher.offerLine( Map.of( "nr", nr, "prev", prev, "text", text ) ) );
      prev = nr;
    }
    pusher.finish( "finished", Map.of( "lastLine", 300 ) );

    assertTrue( StubTray.await( () -> pusher.isClosed(), 10_000 ) );
    assertTrue( "more than one push", pushes().size() > 1 );
    for ( StubTray.Request r : pushes() ) {
      assertTrue( "under Tray's 1 MiB", r.raw.length < 1024 * 1024 );
    }
    List<String> kinds = pushes().stream().flatMap( r -> kinds( r ).stream() ).collect( Collectors.toList() );
    assertEquals( 302, kinds.size() );
    assertEquals( "end", kinds.get( kinds.size() - 1 ) );
    assertEquals( 300, kinds.stream().filter( "logline"::equals ).count() );
    JsonNode end = pushes().get( pushes().size() - 1 ).body.path( "events" );
    assertEquals( 300, end.get( end.size() - 1 ).path( "data" ).path( "lastLine" ).asInt() );
  }

  @Test
  public void aPushHasAtMostTheEventsTrayTakesAndManyLinesGoInOneFlush() throws Exception {
    for ( int i = 0; i < 300; i++ ) {
      pusher.enqueue( "log", RunEventAttacher.run(), Map.of( "message", "live " + i ) );
    }
    for ( int nr = 1; nr <= 3000; nr++ ) {
      assertTrue( pusher.offerLine( Map.of( "nr", nr, "prev", nr - 1, "text", "l" ) ) );
    }
    pusher.flush();

    assertTrue( "one flush sends the lines in several pushes", pushes().size() >= 7 );
    int events = 0;
    for ( StubTray.Request r : pushes() ) {
      assertTrue( "Tray takes at most 500 events a push", r.body.path( "events" ).size() <= RunEventPusher.MAX_EVENTS );
      events += r.body.path( "events" ).size();
    }
    assertEquals( 3300, events );
  }

  @Test
  public void aFullLineQueueRefusesALineInsteadOfWaiting() {
    for ( int i = 0; i < RunEventPusher.MAX_LINES; i++ ) {
      assertTrue( pusher.offerLine( Map.of( "nr", i + 1, "prev", i, "text", "l" ) ) );
    }
    assertFalse( pusher.offerLine( Map.of( "nr", 0, "prev", 0, "text", "one too many" ) ) );
  }

  @Test
  public void withoutASecretNothingIsSent() {
    secret = null;
    pusher.enqueue( "status", null, Map.of() );
    pusher.flush();
    assertTrue( pushes().isEmpty() );
  }

  @Test
  public void aRefusedOrUnreachableTrayDoesntBreakTheRun() {
    tray.onEvents = r -> new StubTray.Reply( 401, "{\"error\":\"unauthorized\",\"message\":\"the signature doesn't match\"}" );
    pusher.enqueue( "status", null, Map.of() );
    pusher.flush(); // logs, doesn't throw
    RunEventPusher unreachable = new RunEventPusher( "http://127.0.0.1:1", TOKEN, JOB_ID, "w1", "carte-1", () -> SECRET,
      TrayCallGuard.SYSTEM_CLOCK, new LogChannel( "test" ), HttpClientManager.getInstance().createBuilder()
        .setConnectionTimeout( 500 ).setSocketTimeout( 500 ).build(), executor );
    unreachable.enqueue( "status", null, Map.of() );
    unreachable.flush(); // logs, doesn't throw
    unreachable.close();
  }

  private List<StubTray.Request> pushes() {
    return tray.requests.stream().filter( r -> "POST".equals( r.method ) && r.path.endsWith( "/events" ) )
      .collect( Collectors.toList() );
  }

  private static List<String> kinds( StubTray.Request r ) {
    java.util.List<String> out = new java.util.ArrayList<>();
    r.body.path( "events" ).forEach( e -> out.add( e.path( "kind" ).asText() ) );
    return out;
  }
}
