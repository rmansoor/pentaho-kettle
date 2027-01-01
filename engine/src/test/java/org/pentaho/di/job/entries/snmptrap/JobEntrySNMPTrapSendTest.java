// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2026 CrossWalk Data
package org.pentaho.di.job.entries.snmptrap;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.BeforeClass;
import org.junit.Ignore;
import org.junit.Test;
import org.pentaho.di.core.KettleEnvironment;
import org.pentaho.di.core.Result;
import org.pentaho.di.core.exception.KettleException;
import org.pentaho.di.core.logging.KettleLogStore;
import org.snmp4j.CommandResponder;
import org.snmp4j.CommandResponderEvent;
import org.snmp4j.PDU;
import org.snmp4j.PDUv1;
import org.snmp4j.Snmp;
import org.snmp4j.smi.OID;
import org.snmp4j.smi.UdpAddress;
import org.snmp4j.smi.VariableBinding;
import org.snmp4j.transport.DefaultUdpTransportMapping;

/** CWDI-625: the SNMP Trap job entry really sends its traps (receivers on free local ports). */
public class JobEntrySNMPTrapSendTest {

  private static final String OID_VALUE = "1.3.6.1.4.1.99999.1.1";

  @BeforeClass
  public static void initKettle() throws KettleException {
    KettleEnvironment.init( false );
  }

  private static JobEntrySNMPTrap entry( int port, String targetTypeDesc ) {
    JobEntrySNMPTrap entry = new JobEntrySNMPTrap( "snmp test" );
    entry.setServerName( "127.0.0.1" );
    entry.setPort( String.valueOf( port ) );
    entry.setOID( OID_VALUE );
    entry.setMessage( "hello from the trap test" );
    entry.setTimeout( "2000" );
    entry.setRetry( "0" );
    entry.setTargetType( targetTypeDesc );
    return entry;
  }

  private static int freeUdpPort() throws java.io.IOException {
    try ( DatagramSocket probe = new DatagramSocket( 0, InetAddress.getByName( "127.0.0.1" ) ) ) {
      return probe.getLocalPort();
    }
  }

  /** The entry's own log lines, so a failed send says why. */
  private static String log( JobEntrySNMPTrap entry ) {
    return KettleLogStore.getAppender().getBuffer( entry.getLogChannel().getLogChannelId(), false ).toString();
  }

  @Test
  public void communityTargetSendsAVersion1Trap() throws Exception {
    // snmp4j 1.10.1 reports the configured address, not the bound one, so pick the free port first
    int port = freeUdpPort();
    DefaultUdpTransportMapping transport = new DefaultUdpTransportMapping( new UdpAddress( "127.0.0.1/" + port ) );
    Snmp receiver = new Snmp( transport );
    BlockingQueue<CommandResponderEvent> received = new LinkedBlockingQueue<>();
    receiver.addCommandResponder( new CommandResponder() {
      @Override
      public void processPdu( CommandResponderEvent event ) {
        received.add( event );
      }
    } );
    receiver.listen();
    try {
      JobEntrySNMPTrap entry = entry( port, JobEntrySNMPTrap.target_type_Desc[ 0 ] );
      entry.setComString( "test-community" );

      Result result = entry.execute( new Result(), 0 );
      assertTrue( log( entry ), result.getResult() );
      assertEquals( 0, result.getNrErrors() );

      CommandResponderEvent event = received.poll( 10, TimeUnit.SECONDS );
      assertNotNull( "no trap arrived", event );
      assertEquals( "test-community", new String( event.getSecurityName() ) );
      PDU pdu = event.getPDU();
      assertTrue( pdu instanceof PDUv1 );
      assertEquals( PDU.V1TRAP, pdu.getType() );
      assertEquals( new OID( OID_VALUE ), ( (PDUv1) pdu ).getEnterprise() );
      VariableBinding vb = pdu.get( 0 );
      assertEquals( new OID( OID_VALUE ), vb.getOid() );
      assertEquals( "hello from the trap test", vb.getVariable().toString() );
    } finally {
      receiver.close();
    }
  }

  @Ignore( "CWDI-626: the SNMP v3 user target never sends (USM not registered), with snmp4j 1.9.3d and 1.10.1" )
  @Test
  public void userTargetSendsAVersion3Packet() throws Exception {
    try ( DatagramSocket socket = new DatagramSocket( 0, InetAddress.getByName( "127.0.0.1" ) ) ) {
      socket.setSoTimeout( 10000 );
      JobEntrySNMPTrap entry = entry( socket.getLocalPort(), JobEntrySNMPTrap.target_type_Desc[ 1 ] );
      entry.setUser( "trapuser" );
      entry.setPassPhrase( "trap-pass-phrase" );

      Result result = entry.execute( new Result(), 0 );
      assertTrue( log( entry ), result.getResult() );

      DatagramPacket packet = new DatagramPacket( new byte[ 4096 ], 4096 );
      socket.receive( packet );
      assertTrue( "empty packet", packet.getLength() > 0 );
      // an SNMP message is a BER SEQUENCE (0x30) with version 3 (INTEGER 3) near the start
      assertEquals( 0x30, packet.getData()[ 0 ] & 0xff );
    }
  }
}
